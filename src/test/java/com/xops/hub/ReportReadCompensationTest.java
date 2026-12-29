package com.xops.hub;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.xops.hub.assistant.AssistantStore;
import com.xops.hub.config.XOpsProperties;
import com.xops.hub.model.RawSnapshotModels.XUserSummary;
import com.xops.hub.provider.DemoXDataProvider;
import com.xops.hub.provider.PaidCapabilityGate;
import com.xops.hub.provider.SharedApiExecutor;
import com.xops.hub.provider.TwitterApiIoProvider;
import com.xops.hub.provider.XDataProviderException;
import com.xops.hub.service.CommunityAnalyticsEngine.ReportPeriod;
import com.xops.hub.service.CommunityHubService;
import com.xops.hub.store.AccountStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ReportReadCompensationTest {
    @TempDir Path temp;
    final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @Test void aNewFailureDoesNotDiscardOlderDuePostWork() throws Exception {
        var store = new AssistantStore(temp, mapper);
        long now = System.currentTimeMillis();
        store.tx(tx -> {
            tx.deferReportPosts("123", Set.of("501"), Set.of(), now - Duration.ofDays(2).toMillis());
            tx.deferReportPosts("123", Set.of("502"), Set.of(), now);
            return null;
        });
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("assistant.sqlite"));
             var query = db.createStatement(); var rows = query.executeQuery("SELECT count(*) FROM report_post_backoff WHERE owner_id='123'")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isEqualTo(2);
        }
    }

    @Test void failedWorkspaceIsRememberedAcrossRestartAndPassiveVisitsUseItsSavedData() throws Exception {
        var props = new XOpsProperties();
        props.setDiskCacheDir(temp.resolve("reports").toString());
        props.setFxtwitterEnabled(true);
        props.setDefaultProvider("TWITTERAPI_IO");
        var provider = mock(TwitterApiIoProvider.class);
        when(provider.canReadTimelineForFree("")).thenReturn(true);
        when(provider.syncStoreByHours(anyString(), any(), anyInt(), anyBoolean(), anyBoolean(), any(), anyString()))
                .thenThrow(new XDataProviderException(503, "upstream offline"));
        var profile = new XUserSummary("123", "reader", "Reader", "", "", false, 0, 0, 0, "");
        var old = Instant.now().minusSeconds(7200);
        var snapshot = AccountStore.merge(null, profile, old, List.of(), List.of(), List.of(), List.of(), null);
        AccountStore.write(temp.resolve("reports/users/by-id/123/store_v1.json.gz"), snapshot, mapper);
        var dir = temp.resolve("assistant");
        var first = new CommunityHubService(props, new DemoXDataProvider(), provider, null, mapper, null, new AssistantStore(dir, mapper));
        try {
            assertThat(first.analyzeWorkspaceBundle("reader", ReportPeriod.HOURS_24, "TWITTERAPI_IO", true, "loopback", "123", false)
                    .hours24().fromCache()).isTrue();
        } finally { first.stopBackgroundRefreshes(); }
        var restarted = new CommunityHubService(props, new DemoXDataProvider(), provider, null, mapper, null, new AssistantStore(dir, mapper));
        try {
            var waiting = restarted.workspaceRefreshStatus("reader", "TWITTERAPI_IO", "123");
            assertThat(waiting.state()).isEqualTo("RETRY_WAIT");
            assertThat(restarted.workspaceRefreshStatus("reader", "TWITTERAPI_IO", "999").state()).isEqualTo("IDLE");
            for (int visit = 0; visit < 2; visit++) {
                var bundle = restarted.analyzeWorkspaceBundle("reader", ReportPeriod.HOURS_24, "TWITTERAPI_IO", false, "loopback", "123", false, true);
                assertThat(bundle.hours24().fromCache()).isTrue();
                assertThat(bundle.backgroundRefreshStatus().state()).isEqualTo("RETRY_WAIT");
            }
            verify(provider, times(1)).syncStoreByHours(anyString(), any(), anyInt(), anyBoolean(), anyBoolean(), any(), anyString());
            assertThat(restarted.requestWorkspaceRefresh("reader", ReportPeriod.HOURS_24, "TWITTERAPI_IO", "loopback", "123").state())
                    .isEqualTo("RETRY_WAIT");
            assertThat(waiting.nextRetryAt()).isAfter(Instant.now().plusSeconds(9 * 60));
            doAnswer(call -> {
                assertThat(PaidCapabilityGate.isCurrentCallerForbidden()).isTrue();
                var at = Instant.now();
                long end = at.getEpochSecond();
                var range = List.of(new long[]{end - 86400, end});
                var updated = AccountStore.merge(snapshot, profile, at, List.of(), List.of(), range, range, null);
                return new TwitterApiIoProvider.SyncOutcome(AccountStore.withDailyRefreshState(updated, end, end), true, false, true, 1);
            }).when(provider).syncStoreByHours(anyString(), any(), anyInt(), anyBoolean(), anyBoolean(), any(), anyString());
            execute(dir, "UPDATE workspace_read_retry SET due_at=0");
            when(provider.freeSearchCircuitRemainingMs()).thenReturn(600_000L);
            restarted.runDueReportReadRetries();
            verify(provider, times(1)).syncStoreByHours(anyString(), any(), anyInt(), anyBoolean(), anyBoolean(), any(), anyString());
            when(provider.freeSearchCircuitRemainingMs()).thenReturn(0L);
            execute(dir, "UPDATE workspace_read_retry SET due_at=0");
            restarted.runDueReportReadRetries();
            restarted.runDueReportReadRetries();
            assertThat(restarted.workspaceRefreshStatus("reader", "TWITTERAPI_IO", "123").state()).isEqualTo("SUCCEEDED");
            assertThat(AccountStore.read(temp.resolve("reports/users/by-id/123/store_v1.json.gz"), mapper).reportCompletedAt()).isPositive();
            verify(provider, times(2)).syncStoreByHours(anyString(), any(), anyInt(), anyBoolean(), anyBoolean(), any(), anyString());
        } finally { restarted.stopBackgroundRefreshes(); }
    }

    @Test void coldVisitsShareOneScanAndCanReadThePartialReportBeforeTheRetry() throws Exception {
        var props = new XOpsProperties();
        props.setDiskCacheDir(temp.resolve("reports").toString());
        var provider = mock(TwitterApiIoProvider.class);
        when(provider.isFreeInboundConfigured()).thenReturn(true);
        when(provider.canReadTimelineForFree("")).thenReturn(true);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var reader = new XUserSummary("123", "reader", "Reader", "", "", false, 0, 0, 0, "");
        var now = Instant.now();
        long end = now.getEpochSecond();
        var timeline = List.of(new long[]{end - 86400, end});
        var partial = AccountStore.merge(null, reader, now, List.of(), List.of(), timeline, List.of(), null);
        when(provider.syncStoreByHours(anyString(), any(), anyInt(), anyBoolean(), anyBoolean(), any(), anyString()))
                .thenAnswer(call -> {
                    started.countDown();
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timed out");
                    return new TwitterApiIoProvider.SyncOutcome(
                            AccountStore.withDailyRefreshState(partial, end, 0), true, true, false, 1);
                });
        var hub = new CommunityHubService(props, new DemoXDataProvider(), provider, null, mapper, null, new AssistantStore(temp, mapper));
        try {
            var initial = hub.analyzeWorkspaceBundle("reader", ReportPeriod.HOURS_24, "TWITTERAPI_IO", false, "local", "123", false, true);
            assertThat(initial.hours24()).isNull();
            assertThat(initial.backgroundRefreshStatus().state()).isEqualTo("RUNNING");
            assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
            var second = hub.analyzeWorkspaceBundle("reader", ReportPeriod.HOURS_24, "TWITTERAPI_IO", false, "local", "123", false, true);
            assertThat(second.backgroundRefreshStatus()).isEqualTo(initial.backgroundRefreshStatus());
            release.countDown();
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
                var status = hub.workspaceRefreshStatus("reader", "TWITTERAPI_IO", "123");
                assertThat(status.state()).isEqualTo("RETRY_WAIT");
                assertThat(status.refreshId()).isEqualTo(initial.backgroundRefreshStatus().refreshId());
                assertThat(status.completedAt()).isNotNull();
                assertThat(status.nextRetryAt()).isAfter(Instant.now());
            });
            var saved = hub.analyzeStoredAccountBundle("reader", "123");
            assertThat(saved.hours24().profile().id()).isEqualTo("123");
            assertThat(saved.dailyCacheStatus().timelineCovered()).isTrue();
            assertThat(saved.dailyCacheStatus().inboundCovered()).isFalse();
            assertThat(saved.dailyCacheStatus().lastCompletedAt()).isNull();
            verify(provider, times(1)).syncStoreByHours(anyString(), any(), anyInt(), anyBoolean(), anyBoolean(), any(), anyString());
        } finally {
            release.countDown();
            hub.stopBackgroundRefreshes();
        }
    }

    @Test void firstVisitAcceptsTransientFailureAndPermanentFailureEndsTheJob() throws Exception {
        var props = new XOpsProperties();
        props.setDiskCacheDir(temp.resolve("reports").toString());
        var provider = mock(TwitterApiIoProvider.class);
        when(provider.canReadTimelineForFree("")).thenReturn(true);
        when(provider.syncStoreByHours(anyString(), any(), anyInt(), anyBoolean(), anyBoolean(), any(), anyString()))
                .thenThrow(new XDataProviderException(429, "busy"), new XDataProviderException(404, "account unavailable"));
        var store = new AssistantStore(temp, mapper);
        var hub = new CommunityHubService(props, new DemoXDataProvider(), provider, null, mapper, null, store);
        try {
            for (int visit = 0; visit < 2; visit++) {
                var first = hub.analyzeWorkspaceBundle("reader", ReportPeriod.HOURS_24, "TWITTERAPI_IO", false, "loopback", "123", false, true);
                assertThat(first.hours24()).isNull();
                assertThat(first.backgroundRefreshStatus().state()).isEqualTo("RETRY_WAIT");
            }
            execute(temp, "UPDATE workspace_read_retry SET due_at=0");
            hub.runDueReportReadRetries();
            hub.runDueReportReadRetries();
            assertThat(hub.workspaceRefreshStatus("reader", "TWITTERAPI_IO", "123").state()).isEqualTo("FAILED");
            verify(provider, times(2)).syncStoreByHours(anyString(), any(), anyInt(), anyBoolean(), anyBoolean(), any(), anyString());
        } finally { hub.stopBackgroundRefreshes(); }
    }

    @Test void expiredWorkspaceLeaseTransfersAcrossRestartAndStaleAcknowledgementCannotDropTheNextAttempt() {
        var store = new AssistantStore(temp, mapper);
        long start = 1_000_000L;
        long due = start + Duration.ofMinutes(10).toMillis();
        store.tx(tx -> {
            tx.rememberWorkspaceFailure("123", "reader", "fast", start, 0);
            tx.rememberWorkspaceFailure("123", "reader", "fast", start + 1, 0);
            assertThat(tx.claimWorkspaceRetry(due - 1)).isNull();
            return null;
        });
        var abandoned = store.tx(tx -> tx.claimWorkspaceRetry(due));
        assertThat(abandoned.dueAt()).isEqualTo(due);
        new AssistantStore(temp, mapper).tx(tx -> {
            assertThat(tx.claimWorkspaceRetry(abandoned.leaseUntil() - 1)).isNull();
            var next = tx.claimWorkspaceRetry(abandoned.leaseUntil());
            assertThat(next).isNotNull();
            tx.finishWorkspaceRetry(abandoned);
            assertThat(tx.workspaceRetry("123")).isEqualTo(next);
            tx.failWorkspaceRetry(next, next.leaseUntil());
            assertThat(tx.workspaceRetry("123").dueAt()).isEqualTo(next.leaseUntil() + Duration.ofMinutes(30).toMillis());
            assertThat(tx.workspaceRetry("123").leaseUntil()).isZero();
            return null;
        });
    }

    @Test void legacyPostBackoffSurvivesMigrationAndOnlyTheCurrentWorkerCanAcknowledgeIt() throws Exception {
        var old = new AssistantStore(temp, mapper);
        long published = System.currentTimeMillis() - 86_400_000L;
        old.tx(tx -> {
            tx.put("meta", "owner", mapper.createObjectNode().put("accountId", "123").put("username", "owner").put("bindingSource", "EXPLICIT"));
            for (String id : List.of("501", "502", "503")) tx.put("history_material", id,
                    mapper.createObjectNode().put("id", id).put("authorId", "123").put("publishedAt", published));
            return null;
        });
        execute(temp, "DROP TABLE report_post_backoff");
        execute(temp, "CREATE TABLE report_post_backoff(owner_id TEXT,post_id TEXT,retry_after INTEGER, PRIMARY KEY(owner_id,post_id))");
        execute(temp, "INSERT INTO report_post_backoff VALUES('123','501',1),('123','502',2),('123','503',3)");
        var migrated = new AssistantStore(temp, mapper);
        migrated.tx(tx -> {
            long now = System.currentTimeMillis();
            long lease = now + AssistantStore.READ_RETRY_LEASE_MS;
            assertThat(tx.claimReportPosts("999", List.of(), published, now, now, 1)).isEmpty();
            assertThat(tx.claimReportPosts("123", List.of("503"), published, now, now, 1)).containsOnlyKeys("501");
            assertThat(tx.claimReportPosts("123", List.of(), published, now, now + 1, 1)).containsOnlyKeys("502");
            assertThat(tx.claimReportPosts("123", List.of(), published, now, lease, 1)).containsOnlyKeys("501");
            tx.finishReportPosts("123", lease, Set.of("501"), Set.of(), Set.of(), lease);
            tx.finishReportPosts("123", lease + AssistantStore.READ_RETRY_LEASE_MS, Set.of(), Set.of("501"), Set.of("501"), lease);
            tx.finishReportPosts("123", lease + 1, Set.of("502"), Set.of(), Set.of(), lease);
            assertThat(tx.claimReportPosts("123", List.of(), published, now, lease + Duration.ofDays(1).toMillis() - 1, 25)).isEmpty();
            assertThat(tx.claimReportPosts("123", List.of(), published, now, lease + Duration.ofDays(1).toMillis(), 25)).containsOnlyKeys("501");
            return null;
        });
    }

    @Test void backgroundRecoversOnlyVerifiedPostsAndRetriesOnlyTheRemainder() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var recovered = new AtomicBoolean();
        var paths = new CopyOnWriteArrayList<String>();
        var withCredentials = new AtomicBoolean();
        var anchor = Instant.now().minusSeconds(3600);
        long created = anchor.minusSeconds(60).getEpochSecond();
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            paths.add(path);
            if (exchange.getRequestHeaders().getFirst("X-API-Key") != null) withCredentials.set(true);
            String id = path.substring(path.lastIndexOf('/') + 1);
            int code = !recovered.get() && id.equals("502") ? 503 : 200;
            var envelope = mapper.createObjectNode().put("code", code);
            long timestamp = !recovered.get() && id.equals("504") ? created - 1 : created;
            var status = envelope.putObject("status").put("type", "status").put("id", id).put("text", "verified post")
                    .put("created_timestamp", timestamp).put("created_at", Instant.ofEpochSecond(timestamp).toString())
                    .put("likes", 1).put("replies", 0).put("reposts", 0).put("quotes", 0).put("bookmarks", 0).put("views", 2)
                    .putNull("replying_to").putNull("reposted_by").putNull("media");
            status.putObject("author").put("id", !recovered.get() && id.equals("503") ? "999" : "123").put("screen_name", "owner")
                    .put("name", "Owner").put("followers", 0).put("following", 0).put("statuses", 1).put("joined", "Wed Jan 01 00:00:00 +0000 2020");
            status.putObject("raw_text").put("text", "verified post").putArray("facets");
            byte[] bytes = mapper.writeValueAsBytes(envelope);
            try (exchange) {
                exchange.sendResponseHeaders(code, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        var props = new XOpsProperties();
        var data = temp.resolve("reports");
        props.setDiskCacheDir(data.toString());
        String origin = "http://127.0.0.1:" + server.getAddress().getPort();
        props.setFxtwitterEnabled(true);
        props.setFxtwitterBaseUrl(origin + "/2");
        props.setTwitterapiIoBaseUrl(origin);
        props.setTwitterapiIoKey("local-fixture");
        var pool = new SharedApiExecutor(props);
        var store = new AssistantStore(temp, mapper);
        var snapshotMapper = spy(mapper);
        var hub = new CommunityHubService(props, new DemoXDataProvider(), new TwitterApiIoProvider(props, mapper, pool), null, snapshotMapper, null, store);
        try {
            var profile = new XUserSummary("123", "owner", "Owner", "", "", false, 0, 0, 0, "");
            long end = anchor.getEpochSecond();
            var range = List.of(new long[]{end - 300, end});
            var before = AccountStore.merge(null, profile, anchor, List.of(), List.of(), range, range, null);
            var file = data.resolve("users/by-id/123/store_v1.json.gz");
            AccountStore.write(file, before, mapper);
            var ids = Set.of("501", "502", "503", "504");
            store.tx(tx -> {
                tx.put("meta", "owner", mapper.createObjectNode().put("bindingSource", "EXPLICIT").put("accountId", "123").put("username", "owner"));
                for (String id : ids) tx.put("history_material", id, mapper.createObjectNode().put("id", id)
                        .put("authorId", "123").put("publishedAt", created * 1000));
                tx.deferReportPosts("123", ids, Set.of(), anchor.toEpochMilli());
                return null;
            });
            hub.runDueReportReadRetries();
            assertThat(AccountStore.read(file, mapper).tweets()).extracting(AccountStore.StoredTweet::id).containsExactly("501");
            assertThat(Set.copyOf(paths)).containsExactlyInAnyOrder("/2/status/501", "/2/status/502", "/2/status/503", "/2/status/504");
            paths.clear();
            hub.runDueReportReadRetries();
            assertThat(paths).isEmpty();
            recovered.set(true);
            execute(temp, "UPDATE report_post_backoff SET retry_after=0");
            doThrow(new IOException("snapshot unavailable")).doCallRealMethod().when(snapshotMapper)
                    .writeValue(any(OutputStream.class), isA(AccountStore.StoredAccount.class));
            hub.runDueReportReadRetries();
            assertThat(AccountStore.read(file, mapper).tweets()).extracting(AccountStore.StoredTweet::id).containsExactly("501");
            paths.clear();
            hub.runDueReportReadRetries();
            assertThat(paths).isEmpty();
            execute(temp, "UPDATE report_post_backoff SET retry_after=0");
            hub.runDueReportReadRetries();
            var after = AccountStore.read(file, mapper);
            assertThat(after.tweets()).extracting(AccountStore.StoredTweet::id).containsExactlyInAnyOrderElementsOf(ids);
            assertThat(paths).containsExactlyInAnyOrder("/2/status/502", "/2/status/503", "/2/status/504");
            assertThat(withCredentials.get()).isFalse();
            assertThat(after.syncedAt()).isEqualTo(before.syncedAt());
            assertThat(after.tweetCoverage()).usingRecursiveComparison().isEqualTo(before.tweetCoverage());
            assertThat(after.inboundCoverage()).usingRecursiveComparison().isEqualTo(before.inboundCoverage());
            assertThat(after.reportCompletedAt()).isEqualTo(before.reportCompletedAt());
            paths.clear();
            hub.runDueReportReadRetries();
            assertThat(paths).isEmpty();
        } finally {
            hub.stopBackgroundRefreshes();
            pool.shutdown();
            server.stop(0);
        }
    }

    private void execute(Path dir, String sql) throws Exception {
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("assistant.sqlite")); var statement = db.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    @Test void reportPostBackoffStopsClaimingAndKeepsTombstoneAtMaxAttempts() throws Exception {
        var store = new AssistantStore(temp, mapper);
        long now = System.currentTimeMillis();
        long published = now - 86_400_000L;
        store.tx(tx -> {
            tx.put("meta", "owner", mapper.createObjectNode().put("accountId", "123").put("username", "owner").put("bindingSource", "EXPLICIT"));
            tx.put("history_material", "501", mapper.createObjectNode().put("id", "501").put("authorId", "123").put("publishedAt", published));
            tx.deferReportPosts("123", Set.of("501"), Set.of(), now);
            return null;
        });
        execute(temp, "UPDATE report_post_backoff SET attempts=" + AssistantStore.MAX_REPORT_POST_ATTEMPTS + ", retry_after=0 WHERE post_id='501'");
        store.tx(tx -> {
            assertThat(tx.hasDueReportPosts("123", now)).isFalse();
            assertThat(tx.claimReportPosts("123", List.of(), now - 10_000L, now, now, 10)).isEmpty();
            assertThat(tx.missingReportPosts("123", List.of(), published - 1000L, now, now, 10, true)).isEmpty();
            return null;
        });
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("assistant.sqlite"));
             var q = db.createStatement();
             var rs = q.executeQuery("SELECT attempts FROM report_post_backoff WHERE owner_id='123' AND post_id='501'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(AssistantStore.MAX_REPORT_POST_ATTEMPTS);
        }
    }
}
