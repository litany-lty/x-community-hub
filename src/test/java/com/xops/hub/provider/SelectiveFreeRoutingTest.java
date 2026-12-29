package com.xops.hub.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import com.xops.hub.config.XOpsProperties;
import com.xops.hub.model.AuthorIdentity;
import com.xops.hub.model.RawSnapshotModels.RawTweet;
import com.xops.hub.model.RawSnapshotModels.TweetKind;
import com.xops.hub.model.RawSnapshotModels.XUserSummary;
import com.xops.hub.service.CommunityHubService;
import com.xops.hub.store.AccountStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(15)
class SelectiveFreeRoutingTest {
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    @TempDir
    Path temp;

    @Test
    void unaffectedEndpointsWorkViaFreeFxTwitterWithBlankKeyAndPreserveExistingGraph() throws Exception {
        AtomicInteger paidHits = new AtomicInteger();
        AtomicInteger freeHits = new AtomicInteger();
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);

        HttpServer paidServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        paidServer.createContext("/", ex -> {
            paidHits.incrementAndGet();
            ex.sendResponseHeaders(500, -1);
            ex.close();
        });
        paidServer.start();

        HttpServer freeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        freeServer.createContext("/", ex -> {
            freeHits.incrementAndGet();
            String path = ex.getRequestURI().getPath();
            ObjectNode body = MAPPER.createObjectNode().put("code", 200);
            if (path.equals("/2/profile/alice")) {
                body.set("user", freeUser("1001", "alice", 320, 80));
            } else if (path.equals("/2/profile/alice/statuses")) {
                body.putObject("cursor").put("bottom", "");
                ArrayNode statuses = body.putArray("results");
                statuses.add(freeStatus("9001", "1001", "alice", now.minusSeconds(600)));
            } else if (path.equals("/2/search")) {
                body.putObject("cursor").put("bottom", "");
                body.putArray("results");
            } else if (path.equals("/2/status/9001")) {
                body.set("status", freeStatus("9001", "1001", "alice", now.minusSeconds(600)));
            }
            byte[] bytes = MAPPER.writeValueAsBytes(body);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        freeServer.start();

        XOpsProperties props = new XOpsProperties();
        props.setTwitterapiIoKey(""); // Explicitly blank key!
        props.setTwitterapiIoBaseUrl("http://127.0.0.1:" + paidServer.getAddress().getPort());
        props.setFxtwitterEnabled(true);
        props.setFxtwitterBaseUrl("http://127.0.0.1:" + freeServer.getAddress().getPort() + "/2");
        props.setDiskCacheDir(temp.resolve("cache").toString());

        SharedApiExecutor pool = new SharedApiExecutor(props);
        try {
            TwitterApiIoProvider provider = new TwitterApiIoProvider(props, MAPPER, pool);

            // 1. resolvePublicAuthor & fetchPublicUserSummaryQuietly
            XUserSummary resolved = provider.resolvePublicAuthor("alice");
            assertThat(resolved.id()).isEqualTo("1001");
            assertThat(provider.fetchPublicUserSummaryQuietly("alice")).isNotNull();

            // 2. observeOwner & observePost
            ObjectNode ownerObs = provider.observeOwner("1001", "alice");
            assertThat(ownerObs.path("followers").asLong()).isEqualTo(320L);
            ObjectNode postObs = provider.observePost("1001", "9001");
            assertThat(postObs.path("views").asLong()).isEqualTo(1500L);
            assertThat(postObs.path("likes").asLong()).isEqualTo(42L);

            // 3. fetchTextPostsPage (SourceCollector / style sampling)
            var postPage = provider.fetchTextPostsPage("alice", "1001", "", 20, Instant.now().plusSeconds(10));
            assertThat(postPage.posts()).hasSize(1);

            // 4. syncStoreByHours preserves previously stored follow graph when key is blank!
            XUserSummary self = new XUserSummary("1001", "alice", "Alice", "", "", false, 320, 80, 10, "");
            XUserSummary friend = new XUserSummary("2002", "bob", "Bob", "", "", false, 100, 50, 5, "");
            AccountStore.GraphUpdate existingGraph = new AccountStore.GraphUpdate(
                    List.of(friend), List.of(friend), Set.of("bob"), false, false, false, false,
                    List.of(), Map.of(), Map.of("2002", 0), Map.of("2002", 0));
            AccountStore.StoredAccount seeded = AccountStore.merge(
                    null, self, now.minusSeconds(7200), List.of(), List.of(), List.of(), List.of(), existingGraph, Map.of());

            var synced = provider.syncStoreByHours("alice", seeded, 24, true, true, null, "1001");
            assertThat(synced.store().tweets()).extracting(AccountStore.StoredTweet::id).contains("9001");
            assertThat(AccountStore.followingUsers(synced.store())).extracting(XUserSummary::username).containsExactly("bob");
            assertThat(paidHits.get()).isZero();
            assertThat(freeHits.get()).isGreaterThan(0);
        } finally {
            pool.shutdown();
            paidServer.stop(0);
            freeServer.stop(0);
        }
    }

    @Test
    void rankedFreeOnlySyncRetriesProfileOutageAndCompletesWithoutAnOptionalGraph() throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        AtomicBoolean profileOutage = new AtomicBoolean(true);
        AtomicBoolean searchOutage = new AtomicBoolean(false);
        AtomicInteger paidHits = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            ObjectNode body = MAPPER.createObjectNode().put("code", 200);
            int status = 200;
            if (path.equals("/2/profile/alice")) {
                if (profileOutage.get()) status = 503;
                else body.set("user", freeUser("1001", "alice", 320, 80));
            } else if (path.equals("/2/profile/alice/statuses")) {
                body.putObject("cursor").put("bottom", "");
                body.putArray("results").add(freeStatus("9001", "1001", "alice", now.minusSeconds(300)).put("quotes", 0));
            } else if (path.equals("/2/search")) {
                if (searchOutage.get()) status = 503;
                body.putObject("cursor").put("bottom", "");
                body.putArray("results");
            } else if (path.startsWith("/twitter/")) {
                paidHits.incrementAndGet();
                status = 500;
            }
            byte[] bytes = MAPPER.writeValueAsBytes(body.put("code", status));
            ex.sendResponseHeaders(status, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        XOpsProperties props = new XOpsProperties();
        props.setDefaultProvider("TWITTERAPI_IO");
        props.setTop50AutoSyncEnabled(true);
        props.setTwitterapiIoKey("synthetic-owner-key");
        props.setTwitterapiIoBaseUrl(base);
        props.setFxtwitterEnabled(true);
        props.setFxtwitterBaseUrl(base + "/2");
        props.setDiskCacheDir(temp.toString());
        var pool = new SharedApiExecutor(props);
        var provider = new TwitterApiIoProvider(props, MAPPER, pool);
        var hub = new CommunityHubService(props, new DemoXDataProvider(), provider, null, MAPPER);
        var clock = org.mockito.Mockito.mock(java.time.Clock.class);
        var millis = new AtomicLong(System.currentTimeMillis());
        org.mockito.Mockito.when(clock.millis()).thenAnswer(call -> millis.get());
        var gate = new PaidCapabilityGate(clock);
        hub.setPaidCapabilityGate(gate);
        try {
            var peer = new XUserSummary("1001", "alice", "Synthetic peer", "", "", false, 320, 80, 10, "");
            var author = new XUserSummary(AuthorIdentity.ARCHIVE_ACCOUNT_ID, "owner", "Synthetic owner", "", "", false, 0, 0, 1, "");
            var reply = new RawTweet("reply1", "reply", now.minusSeconds(60), TweetKind.REPLY, peer.username(), peer,
                    List.of(peer.username()), false, false, 1, 0, 0, 0, 0, false, "thread1", "thread1");
            var coverage = List.of(new long[]{now.minusSeconds(86400L * 30).getEpochSecond(), now.getEpochSecond()});
            AccountStore.write(temp.resolve("users/by-id/" + author.id() + "/store_v1.json.gz"),
                    AccountStore.merge(null, author, now, List.of(reply), List.of(), coverage, coverage, null), MAPPER);
            Path peerFile = temp.resolve("users/by-id/1001/store_v1.json.gz");
            var seed = AccountStore.merge(null, peer, now.minusSeconds(7200), List.of(), List.of(), List.of(), List.of(), null);
            AccountStore.write(peerFile, seed, MAPPER);

            assertThat(hub.runTop50AutoSyncNow()).isZero();
            assertThat(gate.allRetrySnapshots().values()).singleElement().satisfies(row -> {
                assertThat(row.state()).isEqualTo(PaidCapabilityGate.RetryState.PENDING);
                assertThat(row.lastError()).contains("503");
            });
            assertThat(hub.analyzeStoredAccountBundle("alice", "1001").accessPolicy().accumulatedDays()).isZero();
            profileOutage.set(false);
            millis.addAndGet(PaidCapabilityGate.RETRY_INTERVAL_MS + 1);
            gate.runDueRetries();
            var saved = AccountStore.read(peerFile, MAPPER);
            assertThat(saved.reportCompletedAt()).isGreaterThanOrEqualTo(saved.dailyRefreshStartedAt());
            assertThat(saved.graphRefreshFailed()).isTrue();
            assertThat(saved.followersTruncated()).isTrue();
            assertThat(saved.hasGraph()).isFalse();
            assertThat(saved.tweets()).singleElement().satisfies(tweet -> assertThat(tweet.unavailableMetrics()).isEmpty());
            var report = hub.analyzeStoredAccountBundle("alice", "1001");
            assertThat(report.dailyCacheStatus().lastCompletedAt()).isNotNull();
            assertThat(report.dailyCacheStatus().pendingMetricPosts()).isZero();
            assertThat(report.accessPolicy().accumulatedDays()).isOne();
            assertThat(hub.runTop50AutoSyncNow()).isZero();

            searchOutage.set(true);
            ObjectNode preProofSnapshot = MAPPER.valueToTree(saved);
            preProofSnapshot.remove(List.of("cp", "dc"));
            var oldOfficial = MAPPER.treeToValue(preProofSnapshot, AccountStore.StoredAccount.class);
            var switched = PaidCapabilityGate.withCaller("alice", "1001",
                    () -> provider.syncStoreByHours("alice", oldOfficial, 24, true, true, null, "1001"));
            assertThat(switched.dailyDataComplete()).isFalse();
            assertThat(switched.store().inboundCoverage()).isEmpty();
            assertThat(switched.store().tweets()).extracting(AccountStore.StoredTweet::id).contains("9001");
            assertThat(switched.store().dailyRefreshedAt()).isZero();

            var partial = PaidCapabilityGate.withCaller("alice", "1001",
                    () -> provider.syncStoreByHours("alice", null, 24, true, true, null, "1001"));
            assertThat(partial.dailyDataComplete()).isFalse();
            assertThat(partial.store().dailyRefreshedAt()).isZero();
            assertThat(paidHits).hasValue(0);
        } finally {
            hub.stopBackgroundRefreshes();
            pool.shutdown();
            server.stop(0);
        }
    }

    @Test
    void pureFreeEndpointsDoNotFallbackToPaidInNonLocalModeWhileAffectedEndpointsKeepPaidSupport() throws Exception {
        AtomicInteger paidFollowHits = new AtomicInteger();
        AtomicInteger freeFailHits = new AtomicInteger();

        HttpServer paidServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        paidServer.createContext("/twitter/user/mentions", ex -> {
            paidFollowHits.incrementAndGet();
            ObjectNode root = MAPPER.createObjectNode().put("has_next_page", false);
            root.putArray("tweets");
            byte[] bytes = MAPPER.writeValueAsBytes(root);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        paidServer.start();

        HttpServer freeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        freeServer.createContext("/2/profile/alice", ex -> {
            ObjectNode body = MAPPER.createObjectNode().put("code", 200);
            body.set("user", freeUser("1001", "alice", 10, 5));
            byte[] bytes = MAPPER.writeValueAsBytes(body);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        freeServer.createContext("/2/status/404999", ex -> {
            freeFailHits.incrementAndGet();
            byte[] bytes = "{\"code\":404,\"message\":\"Not found\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(404, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        freeServer.start();

        XOpsProperties props = new XOpsProperties();
        props.setTwitterapiIoKey("valid-test-key");
        // Affected endpoint (`fetchInboundTextPage` -> `/twitter/user/mentions`) uses paidServer
        props.setTwitterapiIoBaseUrl("http://127.0.0.1:" + paidServer.getAddress().getPort());
        props.setFxtwitterEnabled(true);
        props.setFxtwitterBaseUrl("http://127.0.0.1:" + freeServer.getAddress().getPort() + "/2");
        props.setDiskCacheDir(temp.resolve("cache2").toString());

        SharedApiExecutor pool = new SharedApiExecutor(props);
        try {
            TwitterApiIoProvider provider = new TwitterApiIoProvider(props, MAPPER, pool);
            var mentions = provider.fetchInboundTextPage("alice", "1001", "", 20, Instant.now().plusSeconds(10));
            assertThat(mentions.exhausted()).isTrue();
            assertThat(paidFollowHits.get()).isEqualTo(1); // Affected endpoint still calls TwitterAPI.io!
        } finally {
            pool.shutdown();
            paidServer.stop(0);
            freeServer.stop(0);
        }
    }

    @Test
    void paidSwitchOffNeverCallsTwitterApiIoEvenWithConfiguredKeyAndUnavailableFreeSearch() throws Exception {
        AtomicInteger paidHits = new AtomicInteger();
        HttpServer paidServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        paidServer.createContext("/", ex -> {
            paidHits.incrementAndGet();
            ObjectNode root = MAPPER.createObjectNode().put("has_next_page", false);
            root.putArray("tweets");
            byte[] bytes = MAPPER.writeValueAsBytes(root);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        paidServer.start();

        HttpServer freeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        freeServer.createContext("/2/search", ex -> {
            byte[] err = "{\"code\":503,\"message\":\"search unavailable\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(503, err.length);
            ex.getResponseBody().write(err);
            ex.close();
        });
        freeServer.start();

        XOpsProperties props = new XOpsProperties();
        props.setTwitterapiIoKey("valid-test-key");
        props.setTwitterapiIoPaidEnabled(false);
        props.setTwitterapiIoBaseUrl("http://127.0.0.1:" + paidServer.getAddress().getPort());
        props.setFxtwitterEnabled(true);
        props.setFxtwitterBaseUrl("http://127.0.0.1:" + freeServer.getAddress().getPort() + "/2");
        props.setDiskCacheDir(temp.resolve("cache-paid-off").toString());
        assertThat(props.hasTwitterApiIoKey()).isFalse();

        SharedApiExecutor pool = new SharedApiExecutor(props);
        try {
            TwitterApiIoProvider provider = new TwitterApiIoProvider(props, MAPPER, pool);
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    provider.fetchInboundTextPage("alice", "1001", "", 20, Instant.now().plusSeconds(10)))
                    .isInstanceOf(XDataProviderException.class);
            assertThat(paidHits.get()).isZero();
        } finally {
            pool.shutdown();
            paidServer.stop(0);
            freeServer.stop(0);
        }
    }

    @Test
    void metricFailureDoesNotAbortConcurrentStreamPaginationAndMissingMetricVerifiesViaPaidWhenConfigured() throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        AtomicInteger searchPageCalls = new AtomicInteger();
        AtomicInteger paidMetricCalls = new AtomicInteger();

        AtomicBoolean failPaidMetrics = new AtomicBoolean(false);
        HttpServer paidServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        paidServer.createContext("/twitter/tweets", ex -> {
            paidMetricCalls.incrementAndGet();
            if (failPaidMetrics.get()) {
                ex.sendResponseHeaders(500, -1);
                ex.close();
                return;
            }
            ObjectNode root = MAPPER.createObjectNode();
            root.putArray("tweets"); // confirms deleted-9099 was deleted
            byte[] bytes = MAPPER.writeValueAsBytes(root);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        paidServer.createContext("/twitter/tweet/advanced_search", ex -> {
            String query = ex.getRequestURI().getQuery();
            boolean secondPage = query != null && query.contains("cursor=page-2");
            searchPageCalls.incrementAndGet();
            try {
                Thread.sleep(80);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            ObjectNode root = MAPPER.createObjectNode();
            ArrayNode rows = root.putArray("tweets");
            if (query != null && query.contains("from:alice") && !query.contains("-from:alice")) {
                if (!secondPage) {
                    rows.add(paidPost("9101", "1001", "alice", now.minusSeconds(1200)));
                    root.put("has_next_page", true).put("next_cursor", "page-2");
                } else {
                    rows.add(paidPost("9102", "1001", "alice", now.minusSeconds(95_000)));
                    root.put("has_next_page", false);
                }
            } else {
                root.put("has_next_page", false);
            }
            byte[] bytes = MAPPER.writeValueAsBytes(root);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        paidServer.createContext("/twitter/user/mentions", ex -> {
            ObjectNode root = MAPPER.createObjectNode().put("has_next_page", false);
            root.putArray("tweets");
            byte[] bytes = MAPPER.writeValueAsBytes(root);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        paidServer.start();

        HttpServer freeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        freeServer.createContext("/2/profile/alice", ex -> {
            ObjectNode body = MAPPER.createObjectNode().put("code", 200);
            body.set("user", freeUser("1001", "alice", 0, 0));
            byte[] bytes = MAPPER.writeValueAsBytes(body);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        freeServer.createContext("/2/status/9099", ex -> {
            byte[] bytes = "{\"code\":404,\"message\":\"Not found\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(404, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        freeServer.createContext("/2/search", ex -> {
            byte[] bytes = "{\"code\":503,\"message\":\"search unavailable\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(503, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        freeServer.start();

        XOpsProperties props = new XOpsProperties();
        props.setTwitterapiIoKey("");
        props.setTwitterapiIoBaseUrl("http://127.0.0.1:" + paidServer.getAddress().getPort());
        props.setFxtwitterEnabled(true);
        props.setFxtwitterBaseUrl("http://127.0.0.1:" + freeServer.getAddress().getPort() + "/2");
        props.setDiskCacheDir(temp.resolve("cache3").toString());
        props.setSplitInboundSearchQueries(false);

        SharedApiExecutor pool = new SharedApiExecutor(props);
        try {
            XUserSummary self = new XUserSummary("1001", "alice", "Alice", "", "", false, 0, 0, 10, "");
            var staleTweet = new AccountStore.StoredTweet("9099", now.minusSeconds(1800).getEpochSecond(), 'P',
                    "deleted post", null, List.of(), 0, new long[]{10, 1, 0, 0, 0}, null, null,
                    now.minusSeconds(7200).getEpochSecond(), now.minusSeconds(7200).getEpochSecond(), Set.of(), true);
            var seeded = new AccountStore.StoredAccount(AccountStore.VERSION, self, now.minusSeconds(7200).getEpochSecond(),
                    Map.of(), List.of(staleTweet), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                    now.minusSeconds(3600).getEpochSecond(), false, false, false, List.of(), Map.of(), 0, 0);

            // 1) Fast-failing metric batch (404 + paid 500) must NOT abort concurrent multi-page stream pagination!
            props.setTwitterapiIoKey("valid-test-key");
            failPaidMetrics.set(true);
            TwitterApiIoProvider provider = new TwitterApiIoProvider(props, MAPPER, pool);
            var degradedMetricRun = provider.syncStoreByHours("alice", seeded, 24, true, true, null, "1001");
            long from24First = degradedMetricRun.store().syncedAt() - 86_400L;
            assertThat(AccountStore.missingRanges(degradedMetricRun.store().tweetCoverage(), from24First, degradedMetricRun.store().syncedAt())).isEmpty();
            assertThat(AccountStore.missingRanges(degradedMetricRun.store().inboundCoverage(), from24First, degradedMetricRun.store().syncedAt())).isEmpty();
            assertThat(degradedMetricRun.store().tweets()).extracting(AccountStore.StoredTweet::id)
                    .contains("9101", "9102", "9099");

            // 2) Normal paid verification of missing free ID prunes deleted tweet and completes daily refresh cleanly
            failPaidMetrics.set(false);
            var synced = provider.syncStoreByHours("alice", seeded, 24, true, true, null, "1001");
            long from24 = synced.store().syncedAt() - 86_400L;
            assertThat(AccountStore.missingRanges(synced.store().tweetCoverage(), from24, synced.store().syncedAt())).isEmpty();
            assertThat(AccountStore.missingRanges(synced.store().inboundCoverage(), from24, synced.store().syncedAt())).isEmpty();
            assertThat(synced.store().tweets()).extracting(AccountStore.StoredTweet::id)
                    .contains("9101", "9102")
                    .doesNotContain("9099");
            assertThat(paidMetricCalls.get()).isEqualTo(2);
            assertThat(synced.dailyDataComplete()).isTrue();
        } finally {
            pool.shutdown();
            paidServer.stop(0);
            freeServer.stop(0);
        }
    }

    private static ObjectNode paidPost(String id, String authorId, String handle, Instant createdAt) {
        ObjectNode node = MAPPER.createObjectNode()
                .put("id", id)
                .put("text", "post " + id)
                .put("createdAt", createdAt.toString())
                .put("conversationId", id)
                .put("viewCount", 100)
                .put("likeCount", 5)
                .put("replyCount", 1)
                .put("retweetCount", 0)
                .put("quoteCount", 0)
                .put("bookmarkCount", 2);
        node.putObject("author").put("id", authorId).put("userName", handle).put("name", "Alice");
        return node;
    }

    private static ObjectNode freeUser(String id, String screenName, int followers, int following) {
        return MAPPER.createObjectNode()
                .put("type", "profile")
                .put("id", id)
                .put("screen_name", screenName)
                .put("name", "Alice")
                .put("avatar_url", "")
                .put("description", "bio")
                .put("followers", followers)
                .put("following", following)
                .put("statuses", 10);
    }

    private static ObjectNode freeStatus(String id, String authorId, String screenName, Instant createdAt) {
        ObjectNode node = MAPPER.createObjectNode()
                .put("type", "status")
                .put("id", id)
                .put("text", "Deep technical insight on distributed systems")
                .put("created_at", createdAt.toString())
                .put("created_timestamp", createdAt.getEpochSecond())
                .put("views", 1500)
                .put("likes", 42)
                .put("replies", 5)
                .put("reposts", 8)
                .put("bookmarks", 11);
        node.set("author", freeUser(authorId, screenName, 320, 80));
        return node;
    }

    @Test
    void transientTimeline404RetriesOnFreeAndPersistentFailureFallsBackOnlyForPrivilegedOwner() throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        AtomicInteger freeTimelineHits = new AtomicInteger();
        AtomicInteger paidTimelineHits = new AtomicInteger();
        AtomicBoolean alwaysFailFree = new AtomicBoolean(false);

        HttpServer paidServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        paidServer.createContext("/twitter/user/last_tweets", ex -> {
            paidTimelineHits.incrementAndGet();
            ObjectNode root = MAPPER.createObjectNode().put("has_next_page", false);
            root.putArray("tweets").add(paidPost("9502", "1001", "alice", now.minusSeconds(120)));
            byte[] bytes = MAPPER.writeValueAsBytes(root);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        paidServer.start();

        HttpServer freeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        freeServer.createContext("/2/profile/alice/statuses", ex -> {
            int hit = freeTimelineHits.incrementAndGet();
            if (alwaysFailFree.get() || hit == 1) {
                byte[] bogus404 = "{\"code\":404,\"results\":[],\"cursor\":{\"top\":null,\"bottom\":null}}"
                        .getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(404, bogus404.length);
                ex.getResponseBody().write(bogus404);
                ex.close();
                return;
            }
            ObjectNode body = MAPPER.createObjectNode().put("code", 200);
            body.putObject("cursor").put("bottom", "");
            body.putArray("results").add(freeStatus("9501", "1001", "alice", now.minusSeconds(90)));
            byte[] bytes = MAPPER.writeValueAsBytes(body);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        freeServer.start();

        XOpsProperties props = new XOpsProperties();
        props.setTwitterapiIoKey("valid-test-key");
        props.setTwitterapiIoBaseUrl("http://127.0.0.1:" + paidServer.getAddress().getPort());
        props.setFxtwitterEnabled(true);
        props.setFxtwitterBaseUrl("http://127.0.0.1:" + freeServer.getAddress().getPort() + "/2");
        props.setDiskCacheDir(temp.resolve("cache-404").toString());

        SharedApiExecutor pool = new SharedApiExecutor(props);
        try {
            TwitterApiIoProvider provider = new TwitterApiIoProvider(props, MAPPER, pool);

            // 1. Transient bogus 404 recovers via inline free retry without hitting paid API
            var recoveredPage = PaidCapabilityGate.withCaller("elidlicom", "mon-1", true, () ->
                    provider.fetchTextPostsPage("alice", "1001", "", 20, Instant.now().plusSeconds(10)));
            assertThat(recoveredPage.posts()).extracting(TwitterApiIoProvider.TextPost::id).containsExactly("9501");
            assertThat(freeTimelineHits.get()).isEqualTo(2);
            assertThat(paidTimelineHits.get()).isZero();

            // 2. Persistent free 404 falls back to paid TwitterAPI.io for privileged owner @elidlicom
            alwaysFailFree.set(true);
            freeTimelineHits.set(0);
            var fallbackPage = PaidCapabilityGate.withCaller("elidlicom", "mon-2", true, () ->
                    provider.fetchTextPostsPage("alice", "1001", "", 20, Instant.now().plusSeconds(10)));
            assertThat(fallbackPage.posts()).extracting(TwitterApiIoProvider.TextPost::id).containsExactly("9502");
            assertThat(freeTimelineHits.get()).isEqualTo(3);
            assertThat(paidTimelineHits.get()).isEqualTo(1);
        } finally {
            pool.shutdown();
            paidServer.stop(0);
            freeServer.stop(0);
        }
    }

    @Test
    void pureFreeInboundUsesFxTwitterSearchAndNeverSpendsPaidQuotaEvenForPrivilegedCaller() throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        AtomicInteger paidHits = new AtomicInteger();
        AtomicInteger freeSearchHits = new AtomicInteger();
        AtomicBoolean failSearch503 = new AtomicBoolean(false);

        HttpServer paidServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        paidServer.createContext("/twitter/user/mentions", ex -> {
            paidHits.incrementAndGet();
            ex.sendResponseHeaders(500, -1);
            ex.close();
        });
        paidServer.start();

        HttpServer freeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        freeServer.createContext("/2/profile/alice", ex -> {
            ObjectNode body = MAPPER.createObjectNode().put("code", 200);
            body.set("user", freeUser("1001", "alice", 320, 80));
            byte[] bytes = MAPPER.writeValueAsBytes(body);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        freeServer.createContext("/2/search", ex -> {
            freeSearchHits.incrementAndGet();
            if (failSearch503.get()) {
                byte[] err = "{\"code\":503,\"message\":\"search unavailable\"}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(503, err.length);
                ex.getResponseBody().write(err);
                ex.close();
                return;
            }
            String rawQuery = ex.getRequestURI().getRawQuery();
            boolean page2 = rawQuery != null && rawQuery.contains("cursor=c2");
            ObjectNode body = MAPPER.createObjectNode().put("code", 200);
            body.putObject("cursor").put("bottom", page2 ? "" : "c2");
            ArrayNode results = body.putArray("results");
            ObjectNode reply = freeStatus(page2 ? "9802" : "9801", "2002", "bob",
                    page2 ? now.minusSeconds(300) : now.minusSeconds(60));
            reply.putObject("replying_to").put("status", "9001").put("screen_name", "alice");
            results.add(reply);
            byte[] bytes = MAPPER.writeValueAsBytes(body);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        freeServer.start();

        XOpsProperties props = new XOpsProperties();
        props.setTwitterapiIoKey("valid-test-key");
        props.setTwitterapiIoBaseUrl("http://127.0.0.1:" + paidServer.getAddress().getPort());
        props.setFxtwitterEnabled(true);
        props.setFxtwitterBaseUrl("http://127.0.0.1:" + freeServer.getAddress().getPort() + "/2");
        props.setDiskCacheDir(temp.resolve("cache-free-inbound").toString());

        SharedApiExecutor pool = new SharedApiExecutor(props);
        try {
            TwitterApiIoProvider provider = new TwitterApiIoProvider(props, MAPPER, pool);
            assertThat(provider.isFreeInboundConfigured()).isTrue();
            assertThat(provider.canReadInboundForFree("")).isTrue();

            // 1. Page 1 + Page 2 paginate via fx: cursor with 0 paid hits even under privileged caller
            var page1 = PaidCapabilityGate.withCaller("elidlicom", "hist-1", true, () ->
                    provider.fetchInboundTextPage("alice", "1001", "", 20, Instant.now().plusSeconds(10), true));
            assertThat(page1.exhausted()).isFalse();
            assertThat(page1.nextCursor()).isEqualTo("fx:c2");
            assertThat(page1.interactions()).extracting(TwitterApiIoProvider.TextInteraction::id).containsExactly("9801");

            var page2 = PaidCapabilityGate.withCaller("elidlicom", "hist-2", true, () ->
                    provider.fetchInboundTextPage("alice", "1001", page1.nextCursor(), 20, Instant.now().plusSeconds(10), true));
            assertThat(page2.exhausted()).isTrue();
            assertThat(page2.interactions()).extracting(TwitterApiIoProvider.TextInteraction::id).containsExactly("9802");
            assertThat(paidHits.get()).isZero();

            // 2. When free search trips 503 circuit, pureFree throws cleanly and NEVER falls back to paid API
            failSearch503.set(true);
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    PaidCapabilityGate.withCaller("elidlicom", "hist-3", true, () ->
                            provider.fetchInboundTextPage("alice", "1001", "", 20, Instant.now().plusSeconds(10), true)))
                    .isInstanceOf(XDataProviderException.class);
            assertThat(paidHits.get()).isZero();
            assertThat(provider.canReadInboundForFree("")).isFalse();
        } finally {
            pool.shutdown();
            paidServer.stop(0);
            freeServer.stop(0);
        }
    }

    @Test
    void elidlicomPureFreeHistoryTimelineInboundAndSilentStepNeverSpendPaidQuota() throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        AtomicInteger paidHits = new AtomicInteger();
        AtomicInteger freeHits = new AtomicInteger();
        AtomicBoolean failFree503 = new AtomicBoolean(false);

        HttpServer paidServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        paidServer.createContext("/", ex -> {
            paidHits.incrementAndGet();
            ex.sendResponseHeaders(500, -1);
            ex.close();
        });
        paidServer.start();

        HttpServer freeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        freeServer.createContext("/", ex -> {
            freeHits.incrementAndGet();
            if (failFree503.get()) {
                byte[] err = "{\"code\":503,\"message\":\"upstream busy\"}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(503, err.length);
                ex.getResponseBody().write(err);
                ex.close();
                return;
            }
            String path = ex.getRequestURI().getPath();
            ObjectNode body = MAPPER.createObjectNode().put("code", 200);
            if (path.equals("/2/profile/elidlicom")) {
                body.set("user", freeUser("2095392916734976000", "elidlicom", 650, 450));
            } else if (path.equals("/2/profile/elidlicom/statuses")) {
                body.putObject("cursor").put("bottom", "");
                body.putArray("results").add(freeStatus("9901", "2095392916734976000", "elidlicom", now.minusSeconds(120)));
            } else if (path.equals("/2/search")) {
                body.putObject("cursor").put("bottom", "");
                ArrayNode results = body.putArray("results");
                ObjectNode reply = freeStatus("9902", "2002", "bob", now.minusSeconds(90));
                reply.putObject("replying_to").put("status", "9901").put("screen_name", "elidlicom");
                results.add(reply);
            }
            byte[] bytes = MAPPER.writeValueAsBytes(body);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        freeServer.start();

        XOpsProperties props = new XOpsProperties();
        props.setTwitterapiIoKey("valid-test-key");
        props.setTwitterapiIoBaseUrl("http://127.0.0.1:" + paidServer.getAddress().getPort());
        props.setFxtwitterEnabled(true);
        props.setFxtwitterBaseUrl("http://127.0.0.1:" + freeServer.getAddress().getPort() + "/2");
        props.setDiskCacheDir(temp.resolve("cache-elidlicom-free").toString());

        SharedApiExecutor pool = new SharedApiExecutor(props);
        try {
            TwitterApiIoProvider provider = new TwitterApiIoProvider(props, MAPPER, pool);

            var tl = PaidCapabilityGate.withCaller("elidlicom", "2095392916734976000", true, () ->
                    provider.fetchHistoryPostsPage("elidlicom", "2095392916734976000", "", 20, Instant.now().plusSeconds(10), true));
            assertThat(tl.posts()).extracting(TwitterApiIoProvider.TextPost::id).containsExactly("9901");

            var in = PaidCapabilityGate.withCaller("elidlicom", "2095392916734976000", true, () ->
                    provider.fetchInboundTextPage("elidlicom", "2095392916734976000", "", 20, Instant.now().plusSeconds(10), true));
            assertThat(in.interactions()).extracting(TwitterApiIoProvider.TextInteraction::id).containsExactly("9902");

            var silentOk = PaidCapabilityGate.withCaller("elidlicom", "2095392916734976000", true, () ->
                    provider.syncStoreSilentHistoryStep("elidlicom", null, 2, "2095392916734976000", true));
            assertThat(silentOk.progressed()).isTrue();
            assertThat(paidHits.get()).isZero();
            assertThat(freeHits.get()).isGreaterThan(0);

            // When free endpoints fail with 503, pureFree never falls back to paid TwitterAPI.io
            failFree503.set(true);
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    PaidCapabilityGate.withCaller("elidlicom", "2095392916734976000", true, () ->
                            provider.fetchHistoryPostsPage("elidlicom", "2095392916734976000", "", 20, Instant.now().plusSeconds(10), true)))
                    .isInstanceOf(XDataProviderException.class);
            var silentFail = PaidCapabilityGate.withCaller("elidlicom", "2095392916734976000", true, () ->
                    provider.syncStoreSilentHistoryStep("elidlicom", null, 2, "2095392916734976000", true));
            assertThat(silentFail.degraded()).isTrue();
            assertThat(silentFail.progressed()).isFalse();
            assertThat(paidHits.get()).isZero();
        } finally {
            pool.shutdown();
            paidServer.stop(0);
            freeServer.stop(0);
        }
    }

    @Test
    void freeFollowGraphPaginatesViaFxTwitterRetriesTransient404AndNeverCallsPaidRelations() throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        AtomicInteger paidHits = new AtomicInteger();
        AtomicInteger followerAttempts = new AtomicInteger();

        HttpServer paidServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        paidServer.createContext("/", ex -> {
            paidHits.incrementAndGet();
            ex.sendResponseHeaders(500, -1);
            ex.close();
        });
        paidServer.start();

        HttpServer freeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        freeServer.createContext("/2/", ex -> {
            String path = ex.getRequestURI().getPath();
            String rawQuery = ex.getRequestURI().getRawQuery();
            ObjectNode body = MAPPER.createObjectNode().put("code", 200);
            if (path.equals("/2/profile/alice")) {
                body.set("user", freeUser("1001", "alice", 3, 2));
            } else if (path.equals("/2/profile/alice/following")) {
                boolean page2 = rawQuery != null && rawQuery.contains("cursor=100%7C200");
                body.putObject("cursor").put("bottom", page2 ? "0|999" : "100|200");
                ArrayNode results = body.putArray("results");
                if (!page2) {
                    ObjectNode fg1 = freeUser("2001", "fg_new", 50, 10);
                    fg1.withObject("/verification").put("verified", true).put("type", "individual");
                    results.add(fg1);
                } else {
                    results.add(freeUser("2002", "fg_old", 30, 5));
                }
            } else if (path.equals("/2/profile/alice/followers")) {
                if (followerAttempts.incrementAndGet() == 1) {
                    byte[] err = "{\"code\":404,\"results\":[],\"cursor\":{\"top\":null,\"bottom\":null}}"
                            .getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().set("Content-Type", "application/json");
                    ex.sendResponseHeaders(404, err.length);
                    ex.getResponseBody().write(err);
                    ex.close();
                    return;
                }
                body.putObject("cursor").put("bottom", "0|888");
                ArrayNode results = body.putArray("results");
                results.add(freeUser("3001", "fan_one", 12, 4));
                results.add(freeUser("3002", "fan_two", 8, 2));
            } else if (path.equals("/2/profile/alice/statuses")) {
                body.putObject("cursor").put("bottom", "");
                body.putArray("results").add(freeStatus("9101", "1001", "alice", now.minusSeconds(60)));
            } else if (path.equals("/2/search")) {
                body.putObject("cursor").put("bottom", "");
                body.putArray("results");
            } else {
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return;
            }
            byte[] bytes = MAPPER.writeValueAsBytes(body);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        freeServer.start();

        XOpsProperties props = new XOpsProperties();
        props.setTwitterapiIoKey("valid-test-key");
        props.setTwitterapiIoPaidEnabled(false);
        props.setTwitterapiIoBaseUrl("http://127.0.0.1:" + paidServer.getAddress().getPort());
        props.setFxtwitterEnabled(true);
        props.setFxtwitterBaseUrl("http://127.0.0.1:" + freeServer.getAddress().getPort() + "/2");
        props.setDiskCacheDir(temp.resolve("cache-free-graph").toString());

        SharedApiExecutor pool = new SharedApiExecutor(props);
        try {
            TwitterApiIoProvider provider = new TwitterApiIoProvider(props, MAPPER, pool);
            var outcome = provider.syncStoreByHours("alice", null, 24, false, true, null, "1001");
            var store = outcome.store();
            assertThat(paidHits.get()).isZero();
            assertThat(followerAttempts.get()).isEqualTo(2);
            assertThat(store.hasGraph()).isTrue();
            assertThat(store.graphRefreshFailed()).isFalse();
            assertThat(store.followings()).containsExactly("fg_new", "fg_old");
            assertThat(store.followingsTruncated()).isFalse();
            assertThat(store.followers()).containsExactly("fan_one", "fan_two");
            assertThat(store.followersTruncated()).isTrue();
            assertThat(store.users().get("fg_new").verified()).isTrue();

            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    provider.continueRelationships("alice", store, "1001"))
                    .isInstanceOf(XDataProviderException.class)
                    .hasMessageContaining("已停用付费接口");
            assertThat(paidHits.get()).isZero();
        } finally {
            pool.shutdown();
            paidServer.stop(0);
            freeServer.stop(0);
        }
    }

    @Test
    void syndicationConfirmsDeletedTombstonesForFreeWhilePreservingLiveAndProtectedTweets() throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        Instant created = now.minusSeconds(3600);
        AtomicInteger paidHits = new AtomicInteger();
        AtomicInteger syndHits = new AtomicInteger();

        HttpServer paidServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        paidServer.createContext("/", ex -> {
            paidHits.incrementAndGet();
            ex.sendResponseHeaders(500, -1);
            ex.close();
        });
        paidServer.start();

        HttpServer freeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        freeServer.createContext("/2/", ex -> {
            String path = ex.getRequestURI().getPath();
            ObjectNode body = MAPPER.createObjectNode().put("code", 200);
            if (path.equals("/2/profile/alice")) {
                body.set("user", freeUser("1001", "alice", 0, 0));
            } else if (path.equals("/2/profile/alice/statuses")) {
                body.putObject("cursor").put("bottom", "");
                body.putArray("results");
            } else if (path.equals("/2/search")) {
                body.putObject("cursor").put("bottom", "");
                body.putArray("results");
            } else if (path.equals("/2/status/101")) {
                body.set("status", freeStatus("101", "1001", "alice", created).put("likes", 99).put("quotes", 0));
            } else if (path.equals("/2/status/102") || path.equals("/2/status/103") || path.equals("/2/status/104")) {
                byte[] err = "{\"code\":404,\"message\":\"NOT_FOUND\"}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(404, err.length);
                ex.getResponseBody().write(err);
                ex.close();
                return;
            } else {
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return;
            }
            byte[] bytes = MAPPER.writeValueAsBytes(body);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        freeServer.start();

        HttpServer syndServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        syndServer.createContext("/tweet-result", ex -> {
            syndHits.incrementAndGet();
            String q = ex.getRequestURI().getRawQuery();
            String json;
            if (q != null && q.contains("id=102")) {
                json = "{\"__typename\":\"TweetTombstone\",\"tombstone\":{\"text\":{\"text\":\"This post was deleted by the post author. Learn more\"}}}";
            } else if (q != null && q.contains("id=103")) {
                json = "{\"__typename\":\"TweetTombstone\",\"tombstone\":{\"text\":{\"text\":\"You're unable to view this Post because this account owner limits who can view their Posts.\"}}}";
            } else if (q != null && q.contains("id=104")) {
                json = "{\"__typename\":\"Tweet\",\"id_str\":\"104\",\"text\":\"still alive\"}";
            } else {
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return;
            }
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        syndServer.start();

        XOpsProperties props = new XOpsProperties();
        props.setTwitterapiIoKey("valid-test-key");
        props.setTwitterapiIoPaidEnabled(false);
        props.setTwitterapiIoBaseUrl("http://127.0.0.1:" + paidServer.getAddress().getPort());
        props.setFxtwitterEnabled(true);
        props.setFxtwitterBaseUrl("http://127.0.0.1:" + freeServer.getAddress().getPort() + "/2");
        props.setSyndicationEnabled(true);
        props.setSyndicationBaseUrl("http://127.0.0.1:" + syndServer.getAddress().getPort());
        props.setDiskCacheDir(temp.resolve("cache-syndication").toString());

        SharedApiExecutor pool = new SharedApiExecutor(props);
        try {
            TwitterApiIoProvider provider = new TwitterApiIoProvider(props, MAPPER, pool);
            var owner = new XUserSummary("1001", "alice", "Alice", "", "", false, 0, 0, 10, "");
            var cov = List.of(new long[]{now.minusSeconds(86400L * 30).getEpochSecond(), now.minusSeconds(60).getEpochSecond()});
            var graph = new AccountStore.GraphUpdate(List.of(), List.of(), Set.of(), false, false, false, false);
            var seedTweets = List.of(
                    new RawTweet("101", "live", created, TweetKind.POST, null, null, List.of(), false, false, 10, 1, 0, 0, 0),
                    new RawTweet("102", "deleted", created.minusSeconds(1), TweetKind.POST, null, null, List.of(), false, false, 10, 1, 0, 0, 0),
                    new RawTweet("103", "protected", created.minusSeconds(2), TweetKind.POST, null, null, List.of(), false, false, 10, 1, 0, 0, 0),
                    new RawTweet("104", "still-alive", created.minusSeconds(3), TweetKind.POST, null, null, List.of(), false, false, 10, 1, 0, 0, 0)
            );
            var existing = AccountStore.merge(null, owner, now.minusSeconds(60), seedTweets, List.of(), cov, cov, graph);

            var outcome = provider.syncStoreByHours("alice", existing, 24, true, true, null, "1001");
            assertThat(paidHits.get()).isZero();
            assertThat(syndHits.get()).isEqualTo(3);
            assertThat(outcome.store().tweets()).extracting(AccountStore.StoredTweet::id)
                    .containsExactlyInAnyOrder("101", "103", "104");
            assertThat(outcome.store().tweets().stream().filter(t -> t.id().equals("101")).findFirst().orElseThrow().stats()[1])
                    .isEqualTo(99);
            assertThat(outcome.degraded()).isTrue();

            // When all missing IDs are confirmed deleted by Syndication, even with paid enabled: 0 paid hits & complete!
            props.setTwitterapiIoPaidEnabled(true);
            var existingOnlyDeleted = AccountStore.merge(null, owner, now.minusSeconds(60),
                    List.of(seedTweets.get(0), seedTweets.get(1)), List.of(), cov, cov, graph);
            var clean = provider.syncStoreByHours("alice", existingOnlyDeleted, 24, true, true, null, "1001");
            assertThat(paidHits.get()).isZero();
            assertThat(clean.store().tweets()).extracting(AccountStore.StoredTweet::id).containsExactly("101");
            assertThat(clean.degraded()).isFalse();
            assertThat(clean.dailyDataComplete()).isTrue();
        } finally {
            pool.shutdown();
            paidServer.stop(0);
            freeServer.stop(0);
            syndServer.stop(0);
        }
    }

    @Test
    void freeExhaustedGraphUsesCachedUserIdAndExposesNonMutualsWithGhostDelta() throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        AtomicInteger paidHits = new AtomicInteger();
        java.util.List<String> requestedPaths = new java.util.concurrent.CopyOnWriteArrayList<>();

        HttpServer paidServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        paidServer.createContext("/", ex -> {
            paidHits.incrementAndGet();
            ex.sendResponseHeaders(500, -1);
            ex.close();
        });
        paidServer.start();

        HttpServer freeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        freeServer.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            requestedPaths.add(path);
            ObjectNode body = MAPPER.createObjectNode().put("code", 200);
            if (path.equals("/2/profile/alice")) {
                body.set("user", freeUser("1001", "alice", 5, 3));
            } else if (path.equals("/2/profile/id:1001/following")) {
                body.putObject("cursor").put("bottom", "0|1");
                ArrayNode rows = body.putArray("results");
                rows.add(freeUser("2001", "mutual_peer", 50, 20));
                rows.add(freeUser("2002", "not_back_peer", 30, 10));
            } else if (path.equals("/2/profile/id:1001/followers")) {
                body.putObject("cursor").put("bottom", "0|2");
                ArrayNode rows = body.putArray("results");
                rows.add(freeUser("2001", "mutual_peer", 50, 20));
                rows.add(freeUser("3001", "fan_one", 12, 4));
                rows.add(freeUser("3002", "fan_two", 8, 2));
                rows.add(freeUser("3003", "fan_three", 5, 1));
            } else if (path.equals("/2/profile/id:1001/statuses")) {
                body.putObject("cursor").put("bottom", "");
                body.putArray("results").add(freeStatus("9101", "1001", "alice", now.minusSeconds(60)));
            } else if (path.equals("/2/search")) {
                byte[] err = "{\"code\":503,\"message\":\"search unavailable\"}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(503, err.length);
                ex.getResponseBody().write(err);
                ex.close();
                return;
            } else {
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return;
            }
            byte[] bytes = MAPPER.writeValueAsBytes(body);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        freeServer.start();

        XOpsProperties props = new XOpsProperties();
        props.setTwitterapiIoKey("valid-test-key");
        props.setTwitterapiIoPaidEnabled(false);
        props.setTwitterapiIoBaseUrl("http://127.0.0.1:" + paidServer.getAddress().getPort());
        props.setFxtwitterEnabled(true);
        props.setFxtwitterBaseUrl("http://127.0.0.1:" + freeServer.getAddress().getPort() + "/2");
        props.setDiskCacheDir(temp.resolve("cache-free-id-graph").toString());

        SharedApiExecutor pool = new SharedApiExecutor(props);
        try {
            TwitterApiIoProvider provider = new TwitterApiIoProvider(props, MAPPER, pool);
            provider.enableLoopbackIdSelectorForTest();
            var outcome = provider.syncStoreByHours("alice", null, 24, true, true, null, "1001");
            var store = outcome.store();
            assertThat(paidHits.get()).isZero();
            assertThat(requestedPaths).contains(
                    "/2/profile/id:1001/following",
                    "/2/profile/id:1001/followers",
                    "/2/profile/id:1001/statuses");
            assertThat(store.graphRefreshFailed()).isFalse();
            assertThat(store.followersListExhausted()).isTrue();
            assertThat(store.followingsListExhausted()).isTrue();

            var snapshot = TwitterApiIoProvider.snapshotOf(store, "", outcome.degraded());
            var report = new com.xops.hub.service.CommunityAnalyticsEngine().analyze(
                    snapshot, com.xops.hub.service.CommunityAnalyticsEngine.ReportPeriod.HOURS_24,
                    true, java.time.ZoneId.of("Asia/Shanghai"), false, 300, now.plusSeconds(300));
            var audit = report.followAudit();
            assertThat(audit.notFollowingBackList()).extracting(i -> i.user().username()).containsExactly("not_back_peer");
            assertThat(audit.fansNotFollowedBackList()).extracting(i -> i.user().username())
                    .containsExactlyInAnyOrder("fan_one", "fan_two", "fan_three");
            assertThat(audit.unknownFollowBackCount()).isZero();
            assertThat(audit.unknownFollowingCount()).isZero();
            assertThat(audit.followBackRateComplete()).isTrue();
            assertThat(audit.followBackRateLabel()).contains("50.0%", "可见名单已拉全");
        } finally {
            pool.shutdown();
            paidServer.stop(0);
            freeServer.stop(0);
        }
    }

    @Test
    void freeNativeTimelineHealsInteriorCoverageGapAndRetriesTransientProfile404WhenSearchUnavailable() throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        AtomicInteger paidHits = new AtomicInteger();
        AtomicInteger profileCalls = new AtomicInteger();

        HttpServer paidServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        paidServer.createContext("/", ex -> {
            paidHits.incrementAndGet();
            ex.sendResponseHeaders(500, -1);
            ex.close();
        });
        paidServer.start();

        HttpServer freeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        freeServer.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            ObjectNode body = MAPPER.createObjectNode().put("code", 200);
            if (path.equals("/2/profile/alice")) {
                if (profileCalls.incrementAndGet() == 1) {
                    byte[] err = "{\"code\":404,\"results\":[]}".getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().set("Content-Type", "application/json");
                    ex.sendResponseHeaders(404, err.length);
                    ex.getResponseBody().write(err);
                    ex.close();
                    return;
                }
                body.set("user", freeUser("1001", "alice", 0, 0));
            } else if (path.equals("/2/profile/alice/statuses")) {
                body.putObject("cursor").put("bottom", "");
                ArrayNode rows = body.putArray("results");
                rows.add(freeStatus("9203", "1001", "alice", now.minusSeconds(120)));
                rows.add(freeStatus("9202", "1001", "alice", now.minusSeconds(5 * 3600 + 1800)));
                rows.add(freeStatus("9201", "1001", "alice", now.minusSeconds(10 * 3600)));
            } else if (path.equals("/2/search")) {
                byte[] err = "{\"code\":503,\"message\":\"X/Twitter search is unavailable\"}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(503, err.length);
                ex.getResponseBody().write(err);
                ex.close();
                return;
            } else {
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return;
            }
            byte[] bytes = MAPPER.writeValueAsBytes(body);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        freeServer.start();

        XOpsProperties props = new XOpsProperties();
        props.setTwitterapiIoKey("valid-test-key");
        props.setTwitterapiIoPaidEnabled(false);
        props.setTwitterapiIoBaseUrl("http://127.0.0.1:" + paidServer.getAddress().getPort());
        props.setFxtwitterEnabled(true);
        props.setFxtwitterBaseUrl("http://127.0.0.1:" + freeServer.getAddress().getPort() + "/2");
        props.setDiskCacheDir(temp.resolve("cache-gap-heal").toString());

        SharedApiExecutor pool = new SharedApiExecutor(props);
        try {
            TwitterApiIoProvider provider = new TwitterApiIoProvider(props, MAPPER, pool);
            // Trip search circuit first so timeline fallback sees search unavailable
            XUserSummary self = new XUserSummary("1001", "alice", "Alice", "", "", false, 0, 0, 10, "");
            long tNow = now.getEpochSecond();
            List<long[]> gappedTc = List.of(
                    new long[]{tNow - 30 * 3600L, tNow - 6 * 3600L},
                    new long[]{tNow - 5 * 3600L, tNow - 600L}
            );
            AccountStore.StoredAccount seeded = AccountStore.merge(
                    null, self, now.minusSeconds(600), List.of(), List.of(), gappedTc, List.of(),
                    new AccountStore.GraphUpdate(List.of(), List.of(), Set.of(), false, false, false, false));

            // First sync trips search circuit (503) and heals the interior gap via /statuses on the next/same pass
            var first = provider.syncStoreByHours("alice", seeded, 24, true, true, null, "1001");
            assertThat(profileCalls.get()).isEqualTo(2);
            var second = provider.syncStoreByHours("alice", first.store(), 24, false, true, null, "1001");
            assertThat(paidHits.get()).isZero();
            assertThat(AccountStore.missingRanges(second.store().tweetCoverage(),
                    second.store().syncedAt() - 86_400L, second.store().syncedAt())).isEmpty();
            assertThat(second.store().tweets()).extracting(AccountStore.StoredTweet::id).contains("9202", "9203");
        } finally {
            pool.shutdown();
            paidServer.stop(0);
            freeServer.stop(0);
        }
    }

    @Test
    void silentRefreshSavesTimelineContextAndConversationRepliesWhileSearchIsOffline() throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        String owner = AuthorIdentity.ARCHIVE_ACCOUNT_ID;
        var post = freeStatus("9501", owner, "elidlicom", now.minusSeconds(600)).put("replies", 2);
        var context = freeStatus("9502", "2002", "alice", now.minusSeconds(400));
        context.putObject("replying_to").put("status", "9501").put("screen_name", "elidlicom");
        var reply = freeStatus("9503", "2003", "bob", now.minusSeconds(300));
        reply.putObject("replying_to").put("status", "9501").put("screen_name", "elidlicom");
        var unrelated = freeStatus("9504", "2004", "carol", now.minusSeconds(200));
        var parent = freeStatus("9505", "2005", "dale", now.minusSeconds(7900));
        parent.putObject("replying_to").put("status", "9499").put("screen_name", "elidlicom");
        var mention = freeStatus("9506", "2006", "eve", now.minusSeconds(150));
        mention.putObject("raw_text").put("text", "@elidlicom hello").putArray("facets")
                .addObject().put("type", "mention").put("id", owner).put("original", "elidlicom");
        var differentId = unrelated.deepCopy().put("id", "9507").set("raw_text", mention.path("raw_text").deepCopy());
        ((ObjectNode) differentId.path("raw_text").path("facets").get(0)).put("id", "999");
        AtomicInteger searches = new AtomicInteger();
        AtomicInteger conversations = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            ObjectNode body = MAPPER.createObjectNode().put("code", 200);
            switch (ex.getRequestURI().getPath()) {
                case "/2/profile/elidlicom" -> body.set("user", freeUser(owner, "elidlicom", 0, 0));
                case "/2/search" -> {
                    searches.incrementAndGet();
                    body.put("code", 503).put("message", "search unavailable");
                }
                case "/2/profile/elidlicom/statuses" -> {
                    body.putObject("cursor").put("bottom", "");
                    body.putArray("results").add(post).add(context).add(unrelated);
                }
                case "/2/conversation/9501" -> {
                    conversations.incrementAndGet();
                    body.set("status", post);
                    body.putArray("replies").add(reply).add(unrelated).add(mention).add(differentId);
                }
                case "/2/status/9505" -> body.set("status", parent);
                default -> body.put("code", 404);
            }
            byte[] bytes = MAPPER.writeValueAsBytes(body);
            ex.sendResponseHeaders(body.path("code").intValue(), bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.start();
        var props = new XOpsProperties();
        props.setFxtwitterEnabled(true);
        props.setTwitterapiIoPaidEnabled(false);
        props.setHourlyUpstreamApiBudget(0);
        props.setTwitterapiIoBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        props.setFxtwitterBaseUrl(props.getTwitterapiIoBaseUrl() + "/2");
        props.setDiskCacheDir(temp.toString());
        SharedApiExecutor pool = new SharedApiExecutor(props);
        try {
            var provider = new TwitterApiIoProvider(props, MAPPER, pool);
            var self = new XUserSummary(owner, "elidlicom", "Owner", "", "", false, 0, 0, 10, "");
            var peer = new XUserSummary("2005", "dale", "Dale", "", "", false, 1, 1, 1, "");
            var child = new RawTweet("9508", "reply", now.minusSeconds(7500), TweetKind.REPLY, peer.username(), peer,
                    List.of(), false, false, 1, 0, 0, 0, 0, false, "9499", "9505");
            var stale = AccountStore.merge(null, self, now.minusSeconds(7200), List.of(child), List.of(), List.of(), List.of(), null);
            var first = provider.syncStoreSilentHistoryStep("elidlicom", stale, 3, owner, true);
            assertThat(provider.isFreeSearchCircuitOpen()).isTrue();
            assertThat(first.store().inbound()).extracting(AccountStore.StoredInbound::id)
                    .containsExactlyInAnyOrder("9502", "9503", "9505", "9506");
            assertThat(first.store().inboundCoverage()).isEmpty();
            assertThat(first.degraded()).isTrue();
            int probes = searches.get();
            var next = provider.syncStoreSilentHistoryStep("elidlicom", first.store(), 3, owner, true, true);
            assertThat(next.store().inbound()).hasSize(4);
            assertThat(searches.get()).isEqualTo(probes);
            assertThat(conversations.get()).isEqualTo(1);
        } finally {
            pool.shutdown();
            server.stop(0);
        }
    }

    @Test
    void freeConversationFallbackRecoversInboundRepliesAndAvoidsFalseBudget429WhenSearchReturns503() throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        String ownerId = AuthorIdentity.ARCHIVE_ACCOUNT_ID;
        AtomicBoolean followersTransient503 = new AtomicBoolean(true);
        var conversationStarted = new CountDownLatch(1);
        var recoveredBeforeGraph = new AtomicBoolean();

        HttpServer freeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var handlers = Executors.newFixedThreadPool(6);
        freeServer.setExecutor(handlers);
        freeServer.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            String rawQuery = ex.getRequestURI().getRawQuery();
            ObjectNode body = MAPPER.createObjectNode().put("code", 200);
            if (path.equals("/2/profile/elidlicom") || path.equals("/2/profile/id:" + ownerId)) {
                body.set("user", freeUser(ownerId, "elidlicom", 2, 1));
            } else if (path.equals("/2/profile/elidlicom/following") || path.equals("/2/profile/id:" + ownerId + "/following")) {
                body.putObject("cursor").put("bottom", "");
                body.putArray("results").add(freeUser("2001", "peer_a", 50, 20));
            } else if (path.equals("/2/profile/elidlicom/followers") || path.equals("/2/profile/id:" + ownerId + "/followers")) {
                if (followersTransient503.get()) {
                    try {
                        if (conversationStarted.await(4, TimeUnit.SECONDS)) recoveredBeforeGraph.set(true);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    byte[] err = "{\"code\":503,\"message\":\"temporary upstream timeout\"}".getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().set("Content-Type", "application/json");
                    ex.sendResponseHeaders(503, err.length);
                    ex.getResponseBody().write(err);
                    ex.close();
                    return;
                }
                body.putObject("cursor").put("bottom", "");
                ArrayNode rows = body.putArray("results");
                rows.add(freeUser("2001", "peer_a", 50, 20));
                rows.add(freeUser("2002", "peer_b", 30, 10));
            } else if (path.equals("/2/profile/elidlicom/statuses") || path.equals("/2/profile/id:" + ownerId + "/statuses")) {
                body.putObject("cursor").put("bottom", "");
                ArrayNode rows = body.putArray("results");
                // Root post by owner with 2 incoming replies
                rows.add(freeStatus("9301", ownerId, "elidlicom", now.minusSeconds(1800)).put("replies", 2));
                if (rawQuery != null && rawQuery.contains("with_replies=true")) {
                    // Outbound comment by owner on peer_out's post 8800, which received 1 reply back
                    rows.add(freeStatus("8800", "2003", "peer_out", now.minusSeconds(1500)).put("replies", 3));
                    ObjectNode myOutReply = freeStatus("9304", ownerId, "elidlicom", now.minusSeconds(1200)).put("replies", 1);
                    myOutReply.putObject("replying_to").put("screen_name", "peer_out").put("status", "8800");
                    rows.add(myOutReply);
                }
            } else if (path.startsWith("/2/status/")) {
                String sid = path.substring("/2/status/".length());
                body.set("status", freeStatus(sid, ownerId, "elidlicom", now.minusSeconds(1800)).put("replies", 2));
            } else if (path.equals("/2/thread/8800") || path.equals("/2/thread/9304")) {
                ObjectNode root8800 = freeStatus("8800", "2003", "peer_out", now.minusSeconds(1500)).put("replies", 3);
                root8800.putNull("replying_to");
                body.set("status", root8800);
                body.putArray("thread").add(root8800.deepCopy());
            } else if (path.equals("/2/conversation/9301")) {
                conversationStarted.countDown();
                ObjectNode focal = freeStatus("9301", ownerId, "elidlicom", now.minusSeconds(1800)).put("replies", 2);
                focal.putNull("replying_to");
                body.set("status", focal);
                body.putArray("thread").add(focal.deepCopy());
                // Even if FxTwitter sets non-empty bottom cursor at end, page 2 is empty
                if (rawQuery != null && rawQuery.contains("cursor=")) {
                    body.putObject("cursor").put("bottom", "end-cursor-2");
                    body.putArray("replies");
                } else {
                    body.putObject("cursor").put("bottom", "page-1-cursor");
                    ArrayNode replies = body.putArray("replies");
                    ObjectNode r1 = freeStatus("9401", "2001", "peer_a", now.minusSeconds(900)).put("replies", 1);
                    r1.putObject("replying_to").put("screen_name", "elidlicom").put("status", "9301");
                    replies.add(r1);
                    ObjectNode mySub = freeStatus("9402", ownerId, "elidlicom", now.minusSeconds(800)).put("replies", 1);
                    mySub.putObject("replying_to").put("screen_name", "peer_a").put("status", "9401");
                    replies.add(mySub);
                    ObjectNode r2 = freeStatus("9403", "2002", "peer_b", now.minusSeconds(700)).put("replies", 0);
                    r2.putObject("replying_to").put("screen_name", "elidlicom").put("status", "9402");
                    replies.add(r2);
                }
            } else if (path.equals("/2/conversation/9304")) {
                ObjectNode root8800 = freeStatus("8800", "2003", "peer_out", now.minusSeconds(1500)).put("replies", 3);
                root8800.putNull("replying_to");
                ObjectNode myOutReply = freeStatus("9304", ownerId, "elidlicom", now.minusSeconds(1200)).put("replies", 1);
                myOutReply.putObject("replying_to").put("screen_name", "peer_out").put("status", "8800");
                body.set("status", myOutReply);
                ArrayNode thread = body.putArray("thread");
                thread.add(root8800);
                thread.add(myOutReply.deepCopy());
                body.putObject("cursor").put("bottom", "");
                ArrayNode replies = body.putArray("replies");
                ObjectNode backReply = freeStatus("9404", "2003", "peer_out", now.minusSeconds(600)).put("replies", 0);
                backReply.putObject("replying_to").put("screen_name", "elidlicom").put("status", "9304");
                replies.add(backReply);
            } else if (path.equals("/2/search")) {
                byte[] err = "{\"code\":503,\"message\":\"X/Twitter search is unavailable due to current API limitations.\"}"
                        .getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(503, err.length);
                ex.getResponseBody().write(err);
                ex.close();
                return;
            } else {
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return;
            }
            byte[] bytes = MAPPER.writeValueAsBytes(body);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        freeServer.start();

        XOpsProperties props = new XOpsProperties();
        props.setDefaultProvider("TWITTERAPI_IO");
        props.setTwitterapiIoKey("configured-but-disabled-key");
        props.setTwitterapiIoPaidEnabled(false);
        props.setTwitterapiIoBaseUrl("https://api.twitterapi.io");
        // Exhaust paid budget cap to verify pure-free retries never fail with false 429 BUDGET_REACHED_MESSAGE
        props.setHourlyUpstreamApiBudget(0);
        props.setFxtwitterEnabled(true);
        props.setFxtwitterBaseUrl("http://127.0.0.1:" + freeServer.getAddress().getPort() + "/2");
        props.setDiskCacheDir(temp.resolve("cache-conv-fallback").toString());

        SharedApiExecutor pool = new SharedApiExecutor(props);
        var clock = org.mockito.Mockito.mock(java.time.Clock.class);
        var millis = new AtomicLong(System.currentTimeMillis());
        org.mockito.Mockito.when(clock.millis()).thenAnswer(call -> millis.get());
        PaidCapabilityGate gate = new PaidCapabilityGate(clock);
        TwitterApiIoProvider provider = new TwitterApiIoProvider(props, MAPPER, pool);
        CommunityHubService hub = new CommunityHubService(props, new DemoXDataProvider(), provider, null, MAPPER);
        hub.setPaidCapabilityGate(gate);
        try {
            var firstBundle = hub.analyzeWorkspaceBundle(
                    "elidlicom", com.xops.hub.service.CommunityAnalyticsEngine.ReportPeriod.HOURS_24,
                    "TWITTERAPI_IO", false, "127.0.0.1", ownerId, false);
            assertThat(firstBundle.hours24().interactions().totalInboundActions()).isEqualTo(2);
            assertThat(recoveredBeforeGraph).isTrue();
            assertThat(firstBundle.hours24().interactions().peerStats())
                    .extracting(p -> p.peer().username())
                    .contains("peer_a", "peer_b", "peer_out");

            // Now heal followers 503 and run scheduled free retry — must NOT hit 429 paid budget error and must heal graph
            followersTransient503.set(false);
            millis.addAndGet(PaidCapabilityGate.RETRY_INTERVAL_MS + 1);
            gate.runDueRetries();
            assertThat(gate.allRetrySnapshots().values())
                    .allSatisfy(row -> assertThat(row.state()).isEqualTo(PaidCapabilityGate.RetryState.SUCCEEDED));

            var refreshedBundle = hub.analyzeWorkspaceBundle(
                    "elidlicom", com.xops.hub.service.CommunityAnalyticsEngine.ReportPeriod.HOURS_24,
                    "TWITTERAPI_IO", false, "127.0.0.1", ownerId, false);
            assertThat(refreshedBundle.hours24().bannerNotice()).doesNotContain("外部调用预算已达保护上限");
            var inter = refreshedBundle.hours24().interactions();
            assertThat(inter.totalInboundActions()).isEqualTo(2);
            assertThat(inter.totalOutboundActions()).isEqualTo(1);
            var peerB = inter.peerStats().stream().filter(p -> p.peer().username().equals("peer_b")).findFirst().orElseThrow();
            assertThat(peerB.peerRepliesToMe()).isEqualTo(1);
            assertThat(peerB.unrepliedInMyPostCount()).isEqualTo(1);
            var peerOut = inter.peerStats().stream().filter(p -> p.peer().username().equals("peer_out")).findFirst().orElseThrow();
            assertThat(peerOut.myRepliesToPeer()).isEqualTo(1);
            assertThat(peerOut.peerInThreadRepliesOnTheirPost()).isEqualTo(1);
        } finally {
            hub.stopBackgroundRefreshes();
            pool.shutdown();
            freeServer.stop(0);
            handlers.shutdownNow();
        }
    }
}
