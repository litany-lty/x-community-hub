package com.xops.hub;

import static com.xops.hub.model.AuthorIdentity.ARCHIVE_ACCOUNT_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sun.net.httpserver.HttpServer;
import com.xops.hub.config.XOpsProperties;
import com.xops.hub.model.RawSnapshotModels.XUserSummary;
import com.xops.hub.provider.DemoXDataProvider;
import com.xops.hub.provider.OfficialXApiV2Provider;
import com.xops.hub.provider.PaidCapabilityGate;
import com.xops.hub.provider.PaidCapabilityGate.RetryState;
import com.xops.hub.provider.SharedApiExecutor;
import com.xops.hub.provider.TwitterApiIoProvider;
import com.xops.hub.provider.UpstreamBudgetGuard;
import com.xops.hub.provider.XDataProviderException;
import com.xops.hub.service.CommunityAnalyticsEngine.ReportPeriod;
import com.xops.hub.service.CommunityHubService;
import com.xops.hub.store.AccountStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

@Timeout(30)
class PostDeployRegressionFixTest {

    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private static final class MutableClock extends Clock {
        private final AtomicLong epochMs;
        private final ZoneId zone;

        MutableClock(long initialEpochMs, ZoneId zone) {
            this.epochMs = new AtomicLong(initialEpochMs);
            this.zone = zone;
        }

        void advanceMillis(long deltaMs) {
            epochMs.addAndGet(deltaMs);
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(epochMs.get(), zone);
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(epochMs.get());
        }
    }

    @Test
    void degradedWorkspaceSyncStopsAfterThreeRetriesAndNeverResetsSearchCircuitOrSilentHistory(@TempDir Path dir) throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        AtomicInteger freeSearchHits = new AtomicInteger();
        AtomicInteger paidSearchHits = new AtomicInteger();

        HttpServer freeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        freeServer.setExecutor(Executors.newCachedThreadPool());
        freeServer.createContext("/2", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.endsWith("/search")) {
                freeSearchHits.incrementAndGet();
                byte[] err = "{\"code\":503,\"message\":\"search unavailable\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(503, err.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(err);
                }
                return;
            }
            ObjectNode resp = mapper.createObjectNode().put("code", 200);
            if (path.endsWith("/profile/elidlicom") || path.endsWith("/profile/id:" + ARCHIVE_ACCOUNT_ID)) {
                resp.set("user", fxUser(ARCHIVE_ACCOUNT_ID, "elidlicom", 10, 10, 1));
            } else if (path.contains("/statuses")) {
                ArrayNode results = resp.putArray("results");
                results.add(fxStatus("990001", ARCHIVE_ACCOUNT_ID, "elidlicom", "hello", now.minusSeconds(120).getEpochSecond()));
                resp.putObject("cursor").putNull("bottom");
            } else {
                resp.putArray("results");
            }
            byte[] bytes = mapper.writeValueAsBytes(resp);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        freeServer.start();

        HttpServer paidServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        paidServer.setExecutor(Executors.newCachedThreadPool());
        paidServer.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.contains("advanced_search") || path.contains("mentions")) {
                paidSearchHits.incrementAndGet();
                byte[] err = "{\"status\":\"error\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(503, err.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(err);
                }
                return;
            }
            byte[] ok = "{\"status\":\"success\",\"tweets\":[],\"has_next_page\":false}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (var out = exchange.getResponseBody()) {
                out.write(ok);
            }
        });
        paidServer.start();

        XOpsProperties props = new XOpsProperties();
        props.setDiskCacheDir(dir.toString());
        props.setFxtwitterEnabled(true);
        props.setFxtwitterBaseUrl("http://127.0.0.1:" + freeServer.getAddress().getPort() + "/2");
        props.setTwitterapiIoBaseUrl("http://127.0.0.1:" + paidServer.getAddress().getPort());
        props.setTwitterapiIoKey("synthetic-key");
        props.setTop50AutoSyncEnabled(false);
        props.setTop10SilentHistoryEnabled(false);

        SharedApiExecutor pool = new SharedApiExecutor(props);
        MutableClock clock = new MutableClock(now.toEpochMilli(), ZoneOffset.UTC);
        PaidCapabilityGate gate = new PaidCapabilityGate(clock);
        UpstreamBudgetGuard budget = new UpstreamBudgetGuard(props, false);
        ReflectionTestUtils.setField(budget, "clock", clock);
        TwitterApiIoProvider provider = new TwitterApiIoProvider(props, mapper, pool, budget);
        CommunityHubService hub = new CommunityHubService(
                props, new DemoXDataProvider(), provider, new OfficialXApiV2Provider(props, mapper, pool, budget), mapper);
        ReflectionTestUtils.setField(hub, "paidCapabilityGate", gate);

        try {
            XUserSummary owner = new XUserSummary(ARCHIVE_ACCOUNT_ID, "elidlicom", "Owner", "", "", true, 10, 10, 1, "2020");
            AccountStore.StoredAccount seed = AccountStore.merge(
                    null, owner, now.minus(Duration.ofHours(2)), List.of(), List.of(),
                    List.of(new long[]{now.minus(Duration.ofDays(2)).getEpochSecond(), now.minus(Duration.ofHours(2)).getEpochSecond()}),
                    List.of(new long[]{now.minus(Duration.ofDays(2)).getEpochSecond(), now.minus(Duration.ofHours(2)).getEpochSecond()}),
                    new AccountStore.GraphUpdate(List.of(), List.of(), Set.of(), false, false, false, false), Map.of());
            AccountStore.write(dir.resolve("users/by-id/" + ARCHIVE_ACCOUNT_ID + "/store_v" + AccountStore.VERSION + ".json.gz"), seed, mapper);

            // Seed a silent-history retry that must NOT be wiped by scheduled workspace retries
            gate.scheduleIdempotentRetry("silent-history:elidlicom", "fxtwitter_free_read", "elidlicom", ARCHIVE_ACCOUNT_ID,
                    "seed", () -> {}, false, false);

            // Explicit user refresh degrades because inbound search fails
            hub.analyzeWorkspaceBundle("elidlicom", ReportPeriod.HOURS_24, "TWITTERAPI_IO", true, "127.0.0.1", ARCHIVE_ACCOUNT_ID, false);
            assertThat(provider.isFreeSearchCircuitOpen()).isTrue();
            int searchHitsAfterInitial = freeSearchHits.get();
            assertThat(searchHitsAfterInitial).isGreaterThan(0);

            List<String> initialKeys = gate.allRetrySnapshots().keySet().stream()
                    .filter(k -> k.startsWith("workspace-sync:elidlicom:")).toList();
            assertThat(initialKeys).hasSize(1);
            String retryKey = initialKeys.get(0);

            // Put silent-history back after the explicit user refresh cleared it, then run 5 scheduled retry intervals
            gate.scheduleIdempotentRetry("silent-history:elidlicom", "fxtwitter_free_read", "elidlicom", ARCHIVE_ACCOUNT_ID,
                    "pending-before-retry", () -> { throw new RuntimeException("still pending"); }, false, false);
            clock.advanceMillis(PaidCapabilityGate.RETRY_INTERVAL_MS);
            gate.runDueRetries(); // attempt 1
            assertThat(gate.getRetrySnapshot("silent-history:elidlicom").retryCount()).isEqualTo(1);
            assertThat(gate.getRetrySnapshot(retryKey).retryCount()).isEqualTo(1);
            assertThat(freeSearchHits.get()).as("scheduled retry must not reset 30m free search circuit").isEqualTo(searchHitsAfterInitial);

            for (int i = 2; i <= 5; i++) {
                clock.advanceMillis(PaidCapabilityGate.RETRY_INTERVAL_MS);
                gate.runDueRetries();
            }

            List<String> keysAfterRetries = gate.allRetrySnapshots().keySet().stream()
                    .filter(k -> k.startsWith("workspace-sync:elidlicom:")).toList();
            assertThat(keysAfterRetries).containsExactly(retryKey);
            assertThat(gate.getRetrySnapshot(retryKey).state()).isEqualTo(RetryState.EXHAUSTED);
            assertThat(gate.getRetrySnapshot(retryKey).retryCount()).isEqualTo(PaidCapabilityGate.MAX_IDEMPOTENT_RETRIES);
            assertThat(freeSearchHits.get()).isEqualTo(searchHitsAfterInitial);
            assertThat(gate.getRetrySnapshot("silent-history:elidlicom").state()).isEqualTo(RetryState.EXHAUSTED);
        } finally {
            hub.stopBackgroundRefreshes();
            pool.shutdown();
            freeServer.stop(0);
            paidServer.stop(0);
        }
    }

    @Test
    void scheduledWorkspaceRetryProtectsFinalMonthlyBudgetHeadroomForOAuthAndPublishing(@TempDir Path dir) throws Exception {
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        AtomicInteger paidHits = new AtomicInteger();

        HttpServer paidServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        paidServer.createContext("/", exchange -> {
            paidHits.incrementAndGet();
            byte[] err = "{\"status\":\"error\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(503, err.length);
            try (var out = exchange.getResponseBody()) {
                out.write(err);
            }
        });
        paidServer.start();

        XOpsProperties props = new XOpsProperties();
        props.setDiskCacheDir(dir.toString());
        props.setFxtwitterEnabled(false);
        props.setTwitterapiIoBaseUrl("http://127.0.0.1:" + paidServer.getAddress().getPort());
        props.setTwitterapiIoKey("synthetic-key");
        // Monthly budget $0.11 -> 90% background threshold is $0.099 (99,000 micros), leaving >= $0.011 for interactive/OAuth.
        props.setMonthlyUpstreamUsdBudget("0.11");
        props.setDailyUpstreamUsdBudget("1.00");
        props.setHourlyUpstreamUsdBudget("1.00");
        props.setTop50AutoSyncEnabled(false);
        props.setTop10SilentHistoryEnabled(false);

        SharedApiExecutor pool = new SharedApiExecutor(props);
        MutableClock clock = new MutableClock(now.toEpochMilli(), ZoneOffset.UTC);
        PaidCapabilityGate gate = new PaidCapabilityGate(clock);
        UpstreamBudgetGuard budget = new UpstreamBudgetGuard(props, true);
        ReflectionTestUtils.setField(budget, "clock", clock);
        TwitterApiIoProvider provider = new TwitterApiIoProvider(props, mapper, pool, budget);
        CommunityHubService hub = new CommunityHubService(
                props, new DemoXDataProvider(), provider, new OfficialXApiV2Provider(props, mapper, pool, budget), mapper);
        ReflectionTestUtils.setField(hub, "paidCapabilityGate", gate);

        try {
            XUserSummary owner = new XUserSummary(ARCHIVE_ACCOUNT_ID, "elidlicom", "Owner", "", "", true, 0, 0, 1, "2020");
            AccountStore.StoredAccount seed = AccountStore.merge(
                    null, owner, now.minus(Duration.ofHours(2)), List.of(), List.of(),
                    List.of(new long[]{now.minus(Duration.ofDays(2)).getEpochSecond(), now.minus(Duration.ofHours(2)).getEpochSecond()}),
                    List.of(new long[]{now.minus(Duration.ofDays(2)).getEpochSecond(), now.minus(Duration.ofHours(2)).getEpochSecond()}),
                    new AccountStore.GraphUpdate(List.of(), List.of(), Set.of(), false, false, false, false), Map.of());
            AccountStore.write(dir.resolve("users/by-id/" + ARCHIVE_ACCOUNT_ID + "/store_v" + AccountStore.VERSION + ".json.gz"), seed, mapper);

            // Spend $0.09 (6 x 15,000 micros), reaching 90% monthly cap; $0.01 remains for OAuth/user actions.
            PaidCapabilityGate.runWithCaller("elidlicom", ARCHIVE_ACCOUNT_ID, true, () -> {
                for (int i = 0; i < 6; i++) {
                    budget.acquirePermit(props.getTwitterapiIoBaseUrl() + "/twitter/user/last_tweets?userName=elidlicom", "twitterapi_io_read");
                }
            });
            assertThat(provider.isBackgroundPaidBudgetExhausted()).isTrue();
            assertThat(budget.canAfford("http://127.0.0.1:9999/2/users/me", "x_oauth_user_me")).isTrue();

            // Register a scheduled workspace retry (simulating a previously failed sync)
            String retryKey = "workspace-sync:elidlicom:" + LocalDate.ofInstant(now, ZoneId.of("Asia/Shanghai"));
            hub.analyzeWorkspaceBundle("elidlicom", ReportPeriod.HOURS_24, "TWITTERAPI_IO", true, "127.0.0.1", ARCHIVE_ACCOUNT_ID, false);
            int hitsAfterExplicit = paidHits.get();
            assertThat(gate.getRetrySnapshot(retryKey)).isNotNull();

            // Scheduled retries must NOT send paid requests past the 90% background cap
            clock.advanceMillis(PaidCapabilityGate.RETRY_INTERVAL_MS);
            gate.runDueRetries();
            assertThat(paidHits.get()).isEqualTo(hitsAfterExplicit);
            assertThat(budget.canAfford("http://127.0.0.1:9999/2/users/me", "x_oauth_user_me")).isTrue();
        } finally {
            hub.stopBackgroundRefreshes();
            pool.shutdown();
            paidServer.stop(0);
        }
    }

    @Test
    void budgetGuardComputesExactWindowResetTimestampsAndPermanentZeroBlock(@TempDir Path dir) {
        ZoneId shanghai = ZoneId.of("Asia/Shanghai");
        Instant start = Instant.parse("2026-11-29T01:15:00Z"); // 2026-11-29 09:15:00 +08:00
        MutableClock clock = new MutableClock(start.toEpochMilli(), ZoneOffset.UTC);

        XOpsProperties props = new XOpsProperties();
        props.setDiskCacheDir(dir.resolve("budget-month").toString());
        props.setMonthlyUpstreamUsdBudget("0.20");
        props.setDailyUpstreamUsdBudget("1.00");
        props.setHourlyUpstreamUsdBudget("1.00");
        UpstreamBudgetGuard guard = new UpstreamBudgetGuard(props, true);
        ReflectionTestUtils.setField(guard, "clock", clock);
        assertThat(guard.nextWindowResetEpochMs("http://127.0.0.1:1/2/tweets", "x_tweet_create")).isZero();
        PaidCapabilityGate.runWithCaller("elidlicom", "42", true, () ->
                guard.acquirePermit(URI.create("http://127.0.0.1:1/2/tweets"), "x_tweet_create"));
        long expectedMonthReset = LocalDate.of(2026, 12, 1).atStartOfDay(shanghai).toInstant().toEpochMilli();
        assertThat(guard.nextWindowResetEpochMs("http://127.0.0.1:1/2/tweets", "x_tweet_create"))
                .isEqualTo(expectedMonthReset);

        XOpsProperties zeroProps = new XOpsProperties();
        zeroProps.setDiskCacheDir(dir.resolve("budget-zero").toString());
        zeroProps.setMonthlyUpstreamUsdBudget("0");
        UpstreamBudgetGuard zeroGuard = new UpstreamBudgetGuard(zeroProps, true);
        assertThat(zeroGuard.nextWindowResetEpochMs("http://127.0.0.1:1/2/tweets", "x_tweet_create"))
                .isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void truncatedFollowGraphRefreshesAfterCacheWindowSoContinueRelationshipsSucceeds(@TempDir Path dir) throws Exception {
        AtomicInteger followerFetches = new AtomicInteger();
        AtomicInteger relationChecks = new AtomicInteger();
        StringBuilder followingsJson = new StringBuilder();
        for (int i = 0; i < 5; i++) {
            if (i > 0) followingsJson.append(',');
            followingsJson.append("{\"id\":\"p").append(i).append("\",\"userName\":\"peer").append(i).append("\"}");
        }
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body;
            if (path.endsWith("/user/info")) {
                body = "{\"data\":{\"id\":\"self-id\",\"userName\":\"self\",\"following\":5,\"followers\":2}}";
            } else if (path.endsWith("/user/followings")) {
                body = "{\"followings\":[" + followingsJson + "],\"has_next_page\":false}";
            } else if (path.endsWith("/user/followers")) {
                followerFetches.incrementAndGet();
                body = "{\"followers\":[],\"has_next_page\":false}";
            } else if (path.endsWith("/check_follow_relationship")) {
                relationChecks.incrementAndGet();
                body = "{\"status\":\"success\",\"data\":{\"following\":true,\"followed_by\":false}}";
            } else {
                body = "{\"tweets\":[],\"has_next_page\":false}";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();

        XOpsProperties props = new XOpsProperties();
        props.setDiskCacheDir(dir.toString());
        props.setFxtwitterEnabled(false);
        props.setTwitterapiIoBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        props.setTwitterapiIoKey("synthetic-key");

        SharedApiExecutor pool = new SharedApiExecutor(props);
        UpstreamBudgetGuard budget = new UpstreamBudgetGuard(props, false);
        TwitterApiIoProvider provider = new TwitterApiIoProvider(props, mapper, pool, budget);

        try {
            // Build an existing store whose truncated graph was fetched 10 minutes ago (within 60m recentLightGraph, but >= 300s expired for continueRelationships)
            Instant tenMinutesAgo = Instant.now().minusSeconds(600);
            XUserSummary self = new XUserSummary("self-id", "self", "Self", "", "", true, 2, 5, 1, "2020");
            List<XUserSummary> peers = List.of(
                    new XUserSummary("p0", "peer0", "p0", "", "", false, 1, 1, 1, ""),
                    new XUserSummary("p1", "peer1", "p1", "", "", false, 1, 1, 1, "")
            );
            List<long[]> cov = List.of(new long[]{tenMinutesAgo.minusSeconds(3600).getEpochSecond(), tenMinutesAgo.getEpochSecond()});
            AccountStore.StoredAccount staleGraphStore = AccountStore.merge(
                    null, self, tenMinutesAgo, List.of(), List.of(), cov, cov,
                    new AccountStore.GraphUpdate(peers, List.of(), Set.of(), true, false, false, false), Map.of());

            assertThat(TwitterApiIoProvider.pendingRelationshipChecks(staleGraphStore)).isEqualTo(2);
            assertThatThrownBy(() -> provider.continueRelationships("self", staleGraphStore, "self-id"))
                    .isInstanceOfSatisfying(XDataProviderException.class, ex -> assertThat(ex.getStatusCode()).isEqualTo(409));

            // User clicks refresh (lightweightDailyOnly = true): must refresh truncated expired graph instead of reusing it for 60 minutes!
            var refreshed = provider.syncStoreByHours("self", staleGraphStore, 24, true, true, null, "self-id");
            assertThat(followerFetches.get()).isGreaterThan(0);
            assertThat(refreshed.store().graphFetchedAt()).isGreaterThan(staleGraphStore.graphFetchedAt());

            // Now clicking "继续核验关系" succeeds immediately!
            var continued = provider.continueRelationships("self", refreshed.store(), "self-id");
            assertThat(relationChecks.get()).isEqualTo(5);
            assertThat(TwitterApiIoProvider.pendingRelationshipChecks(continued.store())).isZero();
        } finally {
            pool.shutdown();
            server.stop(0);
        }
    }

    @Test
    void contentIntelligenceParsesProseWrappedAndFencedScoreJsonWithoutBridge() {
        var engine = new com.xops.hub.assistant.ContentIntelligenceEngine(mapper);
        String proseWrapped = "Sure, here is the topic evaluation:\n```json\n"
                + "{\"score\":84,\"verdict\":\"STRONG\",\"reason\":\"Has \\\"quoted\\\" braces {like this} inside text\"}\n"
                + "```\nHope this helps!";
        var parsed = engine.parseJson(new com.xops.hub.assistant.TextModelClient.ModelResult(
                proseWrapped, List.of(), new com.xops.hub.assistant.TextModelClient.Usage(null, null), "req-1", mapper.createObjectNode(), Map.of()));
        assertThat(parsed.path("score").asInt()).isEqualTo(84);
        assertThat(parsed.path("verdict").asText()).isEqualTo("STRONG");
        assertThat(parsed.path("reason").asText()).contains("{like this}");
    }

    @Test
    void nonAuthorFreeSearchDoesNotFallThroughToPaid403WhenSearchCircuitIsOpen(@TempDir Path dir) throws Exception {
        AtomicInteger paidHits = new AtomicInteger();
        HttpServer freeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        freeServer.setExecutor(Executors.newCachedThreadPool());
        freeServer.createContext("/2", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.endsWith("/search")) {
                byte[] err = "{\"code\":503,\"message\":\"search unavailable\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(503, err.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(err);
                }
                return;
            }
            ObjectNode resp = mapper.createObjectNode().put("code", 200);
            resp.set("user", fxUser("9001", "alice_peer", 10, 10, 1));
            byte[] ok = mapper.writeValueAsBytes(resp);
            exchange.sendResponseHeaders(200, ok.length);
            try (var out = exchange.getResponseBody()) {
                out.write(ok);
            }
        });
        freeServer.start();

        HttpServer paidServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        paidServer.createContext("/", exchange -> {
            paidHits.incrementAndGet();
            byte[] ok = "{\"tweets\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (var out = exchange.getResponseBody()) {
                out.write(ok);
            }
        });
        paidServer.start();

        XOpsProperties props = new XOpsProperties();
        props.setDiskCacheDir(dir.toString());
        props.setFxtwitterEnabled(true);
        props.setFxtwitterBaseUrl("http://127.0.0.1:" + freeServer.getAddress().getPort() + "/2");
        props.setTwitterapiIoBaseUrl("http://127.0.0.1:" + paidServer.getAddress().getPort());
        props.setTwitterapiIoKey("synthetic-key");

        SharedApiExecutor pool = new SharedApiExecutor(props);
        UpstreamBudgetGuard budget = new UpstreamBudgetGuard(props, false);
        TwitterApiIoProvider provider = new TwitterApiIoProvider(props, mapper, pool, budget);
        try {
            // Trip the 30-minute FxTwitter /search circuit breaker
            PaidCapabilityGate.runWithCaller("alice_peer", "9001", false, () ->
                    assertThatThrownBy(() -> provider.fetchInboundTextPage("alice_peer", "9001", "", 20, Instant.now().plusSeconds(10), true))
                            .isInstanceOfSatisfying(XDataProviderException.class, ex -> assertThat(ex.getStatusCode()).isEqualTo(503)));
            assertThat(provider.isFreeSearchCircuitOpen()).isTrue();
            assertThat(provider.freeSearchCircuitRemainingMs()).isGreaterThan(0L);

            // Second call while search circuit is open MUST return 503 (never fall through to paid 403!)
            PaidCapabilityGate.runWithCaller("alice_peer", "9001", false, () ->
                    assertThatThrownBy(() -> provider.fetchInboundTextPage("alice_peer", "9001", "", 20, Instant.now().plusSeconds(10), false))
                            .isInstanceOfSatisfying(XDataProviderException.class, ex -> {
                                assertThat(ex.getStatusCode()).isEqualTo(503);
                                assertThat(ex.getMessage()).doesNotContain("仅对 @elidlicom");
                            }));
            assertThat(paidHits.get()).isZero();
        } finally {
            pool.shutdown();
            freeServer.stop(0);
            paidServer.stop(0);
        }
    }

    @Test
    void deferPendingRetryPushesInFlightRetryPastSearchCircuitCooldown() {
        MutableClock clock = new MutableClock(1_000_000L, ZoneOffset.UTC);
        PaidCapabilityGate gate = new PaidCapabilityGate(clock);
        long circuitEnd = clock.millis() + 30 * 60_000L;
        gate.scheduleIdempotentRetry("top50-free-sync:id:9001:2026-11-29", "fxtwitter_free_read",
                "alice_peer", "9001", "initial", () -> {
                    gate.scheduleIdempotentRetry("top50-free-sync:id:9001:2026-11-29", "fxtwitter_free_read",
                            "alice_peer", "9001", "circuit still open", () -> {});
                    gate.deferPendingRetry("top50-free-sync:id:9001:2026-11-29", clock.millis() + 30 * 60_000L);
                });
        gate.deferPendingRetry("top50-free-sync:id:9001:2026-11-29", circuitEnd);
        assertThat(gate.getRetrySnapshot("top50-free-sync:id:9001:2026-11-29").nextRetryAtEpochMs()).isEqualTo(circuitEnd);

        // Advancing 10 minutes must NOT trigger while circuit is open
        clock.advanceMillis(PaidCapabilityGate.RETRY_INTERVAL_MS);
        gate.runDueRetries();
        assertThat(gate.getRetrySnapshot("top50-free-sync:id:9001:2026-11-29").retryCount()).isZero();

        // Advancing past 30 minutes triggers attempt 1 and schedules attempt 2 another 30 minutes out
        clock.advanceMillis(20 * 60_000L + 1);
        gate.runDueRetries();
        var snap = gate.getRetrySnapshot("top50-free-sync:id:9001:2026-11-29");
        assertThat(snap.retryCount()).isEqualTo(1);
        assertThat(snap.nextRetryAtEpochMs()).isEqualTo(clock.millis() + 30 * 60_000L);
    }

    @Test
    void silentHistoryAndTop50DeferPastOpenTimelineCircuitWithoutSpammingFreeTimeline(@TempDir Path dir) throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        AtomicInteger freeTimelineHits = new AtomicInteger();
        HttpServer freeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        freeServer.createContext("/2/profile/", ex -> {
            freeTimelineHits.incrementAndGet();
            byte[] err = "{\"code\":404,\"results\":[],\"error\":\"unavailable\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(404, err.length);
            try (var out = ex.getResponseBody()) { out.write(err); }
        });
        freeServer.start();

        XOpsProperties props = new XOpsProperties();
        props.setDiskCacheDir(dir.toString());
        props.setFxtwitterEnabled(true);
        props.setFxtwitterBaseUrl("http://127.0.0.1:" + freeServer.getAddress().getPort() + "/2");
        props.setTop50AutoSyncEnabled(false);
        props.setTop10SilentHistoryEnabled(false);

        SharedApiExecutor pool = new SharedApiExecutor(props);
        MutableClock clock = new MutableClock(now.toEpochMilli(), ZoneOffset.UTC);
        PaidCapabilityGate gate = new PaidCapabilityGate(clock);
        TwitterApiIoProvider provider = new TwitterApiIoProvider(props, mapper, pool, new UpstreamBudgetGuard(props, false));
        CommunityHubService hub = new CommunityHubService(
                props, new DemoXDataProvider(), provider, new OfficialXApiV2Provider(props, mapper, pool), mapper);
        ReflectionTestUtils.setField(hub, "paidCapabilityGate", gate);
        try {
            // Trip both timeline and search circuits on the free client
            Object fxClient = ReflectionTestUtils.getField(provider, "fxTwitterClient");
            long circuitEnd = System.currentTimeMillis() + 30 * 60_000L;
            ReflectionTestUtils.setField(fxClient, "timelineDisabledUntilEpochMs", circuitEnd);
            ReflectionTestUtils.setField(fxClient, "searchDisabledUntilEpochMs", circuitEnd);
            assertThat(provider.isFreeTimelineCircuitOpen()).isTrue();
            assertThat(provider.freeTimelineCircuitRemainingMs()).isGreaterThan(20 * 60_000L);

            XUserSummary owner = new XUserSummary(ARCHIVE_ACCOUNT_ID, "elidlicom", "Owner", "", "", true, 10, 10, 1, "2020");
            AccountStore.StoredAccount seed = AccountStore.merge(
                    null, owner, now.minus(Duration.ofHours(1)), List.of(), List.of(),
                    List.of(new long[]{now.minus(Duration.ofDays(2)).getEpochSecond(), now.minus(Duration.ofHours(1)).getEpochSecond()}),
                    List.of(new long[]{now.minus(Duration.ofDays(2)).getEpochSecond(), now.minus(Duration.ofHours(1)).getEpochSecond()}),
                    null, Map.of());
            AccountStore.write(dir.resolve("users/by-id/" + ARCHIVE_ACCOUNT_ID + "/store_v" + AccountStore.VERSION + ".json.gz"), seed, mapper);

            boolean progressed = Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(hub, "refreshSilentHistory"));
            assertThat(progressed).isFalse();
            assertThat(freeTimelineHits.get()).isZero();
            var timelineRetry = gate.getRetrySnapshot("silent-history:elidlicom");
            assertThat(timelineRetry).isNotNull();
            assertThat(timelineRetry.nextRetryAtEpochMs()).isGreaterThan(clock.millis() + 20 * 60_000L);
        } finally {
            hub.stopBackgroundRefreshes();
            pool.shutdown();
            freeServer.stop(0);
        }
    }

    private ObjectNode fxUser(String id, String handle, int followers, int following, int statuses) {
        return mapper.createObjectNode()
                .put("id", id)
                .put("screen_name", handle)
                .put("name", handle)
                .put("followers", followers)
                .put("following", following)
                .put("statuses", statuses)
                .put("likes", 10)
                .put("media_count", 0)
                .put("joined", "Mon Jan 01 00:00:00 +0000 2024");
    }

    private ObjectNode fxStatus(String id, String uid, String handle, String text, long createdEpochSec) {
        ObjectNode status = mapper.createObjectNode()
                .put("type", "status")
                .put("id", id)
                .put("text", text)
                .put("created_timestamp", createdEpochSec)
                .put("views", 100)
                .put("likes", 5)
                .put("replies", 1)
                .put("reposts", 2)
                .put("quotes", 0)
                .put("bookmarks", 1);
        status.putObject("raw_text").put("text", text).putArray("facets");
        status.set("author", fxUser(uid, handle, 10, 10, 1));
        return status;
    }
}
