package com.xops.hub.assistant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xops.hub.provider.PaidCapabilityGate;
import com.xops.hub.provider.UpstreamBudgetGuard;
import com.xops.hub.provider.XDataProviderException;
import com.xops.hub.provider.XPublishClient;
import com.xops.hub.service.XOAuthService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class OwnerArchiveAndBudgetRetryTest {
    @TempDir Path dir;
    final ObjectMapper mapper = new ObjectMapper();

    @Test void historicalCandidateCannotReplaceTheConfirmedAuthorHandle() {
        var store = new AssistantStore(dir, mapper);
        var now = Instant.parse("2026-11-28T01:00:00Z");
        String id = com.xops.hub.model.AuthorIdentity.ARCHIVE_ACCOUNT_ID;
        store.observeOAuthOwner(new com.xops.hub.model.AnalyticsReportModels.AuthenticatedXUser(id, "current", "", "", false, now));
        var hub = mock(com.xops.hub.service.CommunityHubService.class);
        var old = new com.xops.hub.model.RawSnapshotModels.XUserSummary(id, "former", "", "", "", false, 0, 0, 0, "");
        when(hub.longHistoryCandidates()).thenReturn(List.of(new com.xops.hub.service.CommunityHubService.LongHistoryCandidate(
                old, 0, true, 30, false, now.minusSeconds(86400).toEpochMilli())));
        var collector = new SourceCollector(store, mock(com.xops.hub.provider.TwitterApiIoProvider.class), hub, mapper, Clock.fixed(now, ZoneOffset.UTC));
        try {
            ReflectionTestUtils.invokeMethod(collector, "synchronizeHistoryCandidates");
            assertThat(store.tx(tx -> tx.get("history_source", id)).path("username").asText()).isEqualTo("current");
        } finally {
            collector.stop();
        }
    }

    @Test
    void aReassignedHandleContributesNeitherOwnerStyleNorLastPost() {
        var store = new AssistantStore(dir, mapper);
        var now = Instant.parse("2026-11-28T08:00:00Z");
        var auto = new AutoRepostService(store, mock(SourceCollector.class), mock(PiAgentViralJudge.class),
                mock(XOAuthService.class), mock(XPublishClient.class), Clock.fixed(now, ZoneOffset.UTC));
        try {
            store.tx(tx -> {
                tx.put("meta", "owner", mapper.createObjectNode().put("bindingSource", "EXPLICIT").put("accountId", "101").put("username", "shared"));
                tx.put("history_material", "old-own-post", mapper.createObjectNode().put("authorId", "101")
                        .put("username", "former").put("text", "This really is the original author's text")
                        .put("publishedAt", now.minusSeconds(7200).toEpochMilli()));
                tx.put("history_material", "foreign", mapper.createObjectNode().put("authorId", "202")
                        .put("username", "shared").put("text", "This text belongs to a different person")
                        .put("publishedAt", now.minusSeconds(60).toEpochMilli()));
                assertThat(OwnerQuoteStyleDistiller.collectOwnerAuthoredSamples(tx, 10))
                        .extracting(row -> row.path("id").asText()).containsExactly("old-own-post");
                assertThat(auto.resolveLatestOwnerTweetEpochMs(tx, "101", "shared", "", now.toEpochMilli()))
                        .isEqualTo(now.minusSeconds(7200).toEpochMilli());
                return null;
            });
        } finally {
            auto.shutdown();
        }
    }

    @Test
    void budgetBlockedTokenRefreshResumesAfterRestartWithoutReauthorization() {
        var store = new AssistantStore(dir, mapper);
        var now = new AtomicLong(Instant.parse("2026-11-28T01:00:00Z").toEpochMilli());
        var clock = mock(Clock.class);
        when(clock.millis()).thenAnswer(call -> now.get());
        when(clock.instant()).thenAnswer(call -> Instant.ofEpochMilli(now.get()));
        var oauth = mock(XOAuthService.class);
        var publish = mock(XPublishClient.class);
        var blocked = new XDataProviderException(429, UpstreamBudgetGuard.BUDGET_REACHED_MESSAGE);
        when(oauth.getValidWriteAccessToken("101", false)).thenThrow(blocked, blocked).thenReturn("token");
        when(publish.createTweet("token", "已有评论", List.of(), "2001")).thenReturn("3001");
        store.tx(tx -> {
            tx.put("meta", "owner", mapper.createObjectNode().put("bindingSource", "EXPLICIT").put("accountId", "101").put("username", "author"));
            tx.put("source", "102", mapper.createObjectNode().put("authorId", "102").put("username", "source")
                    .put("status", "ACTIVE").put("autoRepostEnabled", true));
            tx.put("auto_repost", "2001", mapper.createObjectNode().put("status", "EVALUATING")
                    .put("materialId", "2001").put("topicId", "t1").put("authorId", "102").put("username", "source"));
            return null;
        });
        var gate = new PaidCapabilityGate(clock);
        var auto = new AutoRepostService(store, mock(SourceCollector.class), mock(PiAgentViralJudge.class), oauth, publish, clock);
        ReflectionTestUtils.setField(auto, "paidGate", gate);
        try {
            ReflectionTestUtils.invokeMethod(auto, "dispatchCommentAndPublish", "2001", "101", "author",
                    "t1", "已有评论", null, 0L, true);
            var row = store.tx(tx -> tx.get("auto_repost", "2001"));
            assertThat(row.path("status").asText()).isEqualTo("FAILED");
            assertThat(row.path("autoRetryAt").asLong()).isGreaterThan(now.get());
            var restarted = new PaidCapabilityGate(clock);
            ReflectionTestUtils.setField(auto, "paidGate", restarted);
            auto.recoverStaleRecords();
            now.addAndGet(PaidCapabilityGate.RETRY_INTERVAL_MS + 1);
            restarted.runDueRetries();
            verifyNoInteractions(publish);
            assertThat(restarted.getRetrySnapshot("auto-repost:2001").retryCount()).isZero();
            now.addAndGet(PaidCapabilityGate.RETRY_INTERVAL_MS + 1);
            restarted.runDueRetries();
            verify(publish).createTweet("token", "已有评论", List.of(), "2001");
            assertThat(store.tx(tx -> tx.get("auto_repost", "2001")).path("status").asText()).isEqualTo("PUBLISHED");
        } finally {
            auto.shutdown();
        }
    }

    @Test
    void monthlyBudgetExhaustionDefersAutoRepostToNextMonthWithoutTenMinuteChurn() {
        var shanghai = java.time.ZoneId.of("Asia/Shanghai");
        var now = new AtomicLong(Instant.parse("2026-11-29T01:00:00Z").toEpochMilli());
        var clock = mock(Clock.class);
        when(clock.millis()).thenAnswer(call -> now.get());
        when(clock.instant()).thenAnswer(call -> Instant.ofEpochMilli(now.get()));

        var props = new com.xops.hub.config.XOpsProperties();
        props.setDiskCacheDir(dir.resolve("budget").toString());
        props.setOfficialBaseUrl("http://127.0.0.1:1/2");
        props.setMonthlyUpstreamUsdBudget("0.20");
        props.setDailyUpstreamUsdBudget("1.00");
        props.setHourlyUpstreamUsdBudget("1.00");

        var guard = new UpstreamBudgetGuard(props, true);
        ReflectionTestUtils.setField(guard, "clock", clock);
        PaidCapabilityGate.runWithCaller("elidlicom", "42", true, () ->
                guard.acquirePermit(java.net.URI.create("http://127.0.0.1:1/2/tweets"), "x_tweet_create"));
        long expectedMonthReset = java.time.LocalDate.of(2026, 12, 1).atStartOfDay(shanghai).toInstant().toEpochMilli();

        var pool = new com.xops.hub.provider.SharedApiExecutor(props);
        var client = new XPublishClient(props, mapper, pool, guard);
        var store = new AssistantStore(dir.resolve("assistant"), mapper);
        var collector = mock(SourceCollector.class);
        var oauth = mock(XOAuthService.class);
        when(oauth.getValidWriteAccessToken("42", false)).thenReturn("token");
        var gate = new PaidCapabilityGate(clock);
        var auto = new AutoRepostService(store, collector, mock(PiAgentViralJudge.class), oauth, client, clock);
        ReflectionTestUtils.setField(auto, "paidGate", gate);
        try {
            store.tx(tx -> {
                tx.put("meta", "owner", mapper.createObjectNode().put("bindingSource", "EXPLICIT").put("accountId", "42").put("username", "elidlicom"));
                tx.put("source", "7", mapper.createObjectNode().put("authorId", "7").put("username", "source")
                        .put("status", "ACTIVE").put("autoRepostEnabled", true));
                tx.put("auto_repost", "2001", mapper.createObjectNode()
                        .put("materialId", "2001").put("authorId", "7").put("username", "source")
                        .put("status", "FAILED").put("commentText", "Prepared comment")
                        .put("budgetDeferred", true).put("autoRetryAt", now.get() + 60_000L));
                return null;
            });
            auto.recoverStaleRecords();
            int versionsAfterRecover = store.tx(tx -> tx.versions("auto_repost", "2001").size());
            assertThat(store.tx(tx -> tx.get("auto_repost", "2001")).path("autoRetryAt").asLong()).isEqualTo(expectedMonthReset);

            for (int i = 0; i < 36; i++) {
                now.addAndGet(PaidCapabilityGate.RETRY_INTERVAL_MS);
                gate.runDueRetries();
            }
            verifyNoInteractions(collector);
            assertThat(store.tx(tx -> tx.versions("auto_repost", "2001")).size()).isEqualTo(versionsAfterRecover);
        } finally {
            auto.shutdown();
            pool.shutdown();
        }
    }

    @Test
    void backlogReconcilerCapsTheQueueAndMovesLegacyMidnightRetriesToOneAm() {
        var store = new AssistantStore(dir.resolve("backlog"), mapper);
        var now = new AtomicLong(Instant.parse("2026-11-29T15:50:00Z").toEpochMilli()); // 23:50 CST (quiet hours)
        var clock = mock(Clock.class);
        when(clock.millis()).thenAnswer(call -> now.get());
        when(clock.instant()).thenAnswer(call -> Instant.ofEpochMilli(now.get()));

        var collector = mock(SourceCollector.class);
        when(collector.fetchLatestAccountPostEpochMs("elidlicom", "42"))
                .thenAnswer(call -> now.get() - 3L * 3600_000L);
        var oauth = mock(XOAuthService.class);
        when(oauth.getValidWriteAccessToken("42", false)).thenReturn("token");
        var publish = mock(XPublishClient.class);
        when(publish.createTweet(org.mockito.ArgumentMatchers.eq("token"), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq(List.of()), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn("99001", "99002");

        long midnightRetryAt = Instant.parse("2026-11-29T16:00:05Z").toEpochMilli(); // 00:00:05 CST
        store.tx(tx -> {
            tx.put("meta", "owner", mapper.createObjectNode()
                    .put("bindingSource", "EXPLICIT").put("accountId", "42").put("username", "elidlicom"));
            tx.put("source", "7", mapper.createObjectNode()
                    .put("authorId", "7").put("username", "source").put("status", "ACTIVE").put("autoRepostEnabled", true));

            // 5 stale queued retries (3 to 26 days old)
            for (int d = 3; d <= 7; d++) {
                String id = "300" + d;
                long oldPub = now.get() - d * 24L * 3600_000L;
                tx.put("material", id, mapper.createObjectNode().put("id", id).put("authorId", "7")
                        .put("username", "source").put("kind", "POST").put("text", "Old post " + id).put("publishedAt", oldPub));
                tx.put("auto_repost", id, mapper.createObjectNode().put("materialId", id).put("authorId", "7")
                        .put("username", "source").put("status", "SKIPPED_QUIET_HOURS").put("commentText", "Comment " + id)
                        .put("sourcePublishedAt", oldPub).put("createdAt", now.get() - 3600_000L)
                        .put("autoRetryAt", midnightRetryAt));
            }

            // 1 archive-fallback candidate queued by legacy bug
            String archiveId = "3099";
            long archivePub = now.get() - 10L * 24L * 3600_000L;
            tx.put("material", archiveId, mapper.createObjectNode().put("id", archiveId).put("authorId", "7")
                    .put("username", "source").put("kind", "POST").put("text", "Archive post").put("publishedAt", archivePub));
            tx.put("auto_repost", archiveId, mapper.createObjectNode().put("materialId", archiveId).put("authorId", "7")
                    .put("username", "source").put("status", "SKIPPED_QUIET_HOURS").put("commentText", "Archive comment")
                    .put("candidateWindowMs", AutoRepostService.RECENT_REPOST_FALLBACK_MAX_AGE_MS)
                    .put("sourcePublishedAt", archivePub).put("autoRetryAt", midnightRetryAt));

            // 4 fresh queued retries (30m, 20m, 10m, 5m old -> only newest 2: 4004 & 4003 should survive)
            long[] agesMin = {30L, 20L, 10L, 5L};
            for (int i = 0; i < agesMin.length; i++) {
                String id = "400" + (i + 1);
                long freshPub = now.get() - agesMin[i] * 60_000L;
                tx.put("material", id, mapper.createObjectNode().put("id", id).put("authorId", "7")
                        .put("username", "source").put("kind", "POST").put("text", "Fresh post " + id).put("publishedAt", freshPub));
                tx.put("auto_repost", id, mapper.createObjectNode().put("materialId", id).put("authorId", "7")
                        .put("username", "source").put("status", "SKIPPED_QUIET_HOURS").put("commentText", "Fresh comment " + id)
                        .put("sourcePublishedAt", freshPub).put("createdAt", freshPub + 1_000L)
                        .put("autoRetryAt", midnightRetryAt));
            }
            return null;
        });

        var gate = new PaidCapabilityGate(clock);
        var auto = new AutoRepostService(store, collector, mock(PiAgentViralJudge.class), oauth, publish, clock);
        ReflectionTestUtils.setField(auto, "paidGate", gate);
        try {
            List<String> recovered = auto.recoverStaleRecords();
            assertThat(recovered).containsExactlyInAnyOrder("4003", "4004");
            assertThat(auto.countPendingAutoRepostRetries()).isEqualTo(2);

            for (String canceledId : List.of("3003", "3004", "3005", "3006", "3007", "3099", "4001", "4002")) {
                var row = store.tx(tx -> tx.get("auto_repost", canceledId));
                assertThat(row.path("status").asText()).isEqualTo("SKIPPED");
                assertThat(row.has("autoRetryAt")).isFalse();
                assertThat(gate.getRetrySnapshot("auto-repost:" + canceledId)).isNull();
            }

            // Older records were scheduled at midnight. Restore both without spending a retry or sending early.
            now.set(Instant.parse("2026-11-29T16:00:10Z").toEpochMilli());
            gate.runDueRetries();
            verifyNoInteractions(publish);
            long openingRetryAt = Instant.parse("2026-11-29T17:00:05Z").toEpochMilli();
            for (String id : List.of("4003", "4004")) {
                var pending = gate.getRetrySnapshot("auto-repost:" + id);
                assertThat(pending.nextRetryAtEpochMs()).isEqualTo(openingRetryAt);
                assertThat(pending.retryCount()).isZero();
            }
            now.set(openingRetryAt);
            gate.runDueRetries();

            verify(publish, org.mockito.Mockito.times(1)).createTweet(
                    org.mockito.ArgumentMatchers.eq("token"),
                    org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.eq(List.of()),
                    org.mockito.ArgumentMatchers.anyString());

            String s3 = store.tx(tx -> tx.get("auto_repost", "4003")).path("status").asText();
            String s4 = store.tx(tx -> tx.get("auto_repost", "4004")).path("status").asText();
            assertThat(List.of(s3, s4)).contains("PUBLISHED");
            assertThat(List.of(s3, s4)).anyMatch(st -> st.startsWith("SKIPPED_"));
        } finally {
            auto.shutdown();
        }
    }

    @Test
    void patrolShortCircuitsOnBudgetBlockAndHaltsSourceLoopOnAuthFailureAndSkipsArchiveDelayedRetry() {
        var now = new AtomicLong(Instant.parse("2026-11-29T17:00:00Z").toEpochMilli()); // 01:00 CST (active window)
        var clock = mock(Clock.class);
        when(clock.millis()).thenAnswer(call -> now.get());
        when(clock.instant()).thenAnswer(call -> Instant.ofEpochMilli(now.get()));

        var props = new com.xops.hub.config.XOpsProperties();
        props.setDiskCacheDir(dir.resolve("patrol-budget").toString());
        props.setOfficialBaseUrl("http://127.0.0.1:1/2");
        props.setHourlyUpstreamUsdBudget("0.20");
        props.setDailyUpstreamUsdBudget("1.00");
        props.setMonthlyUpstreamUsdBudget("1.00");
        var guard = new UpstreamBudgetGuard(props, true);
        ReflectionTestUtils.setField(guard, "clock", clock);
        var pool = new com.xops.hub.provider.SharedApiExecutor(props);
        var client = new XPublishClient(props, mapper, pool, guard);

        var store = new AssistantStore(dir.resolve("patrol-assistant"), mapper);
        var collector = mock(SourceCollector.class);
        when(collector.fetchLatestAccountPostEpochMs("elidlicom", "42"))
                .thenAnswer(call -> now.get() - 3L * 3600_000L);
        var judge = mock(PiAgentViralJudge.class);
        var oauth = mock(XOAuthService.class);

        store.tx(tx -> {
            tx.put("meta", "owner", mapper.createObjectNode()
                    .put("bindingSource", "EXPLICIT").put("accountId", "42").put("username", "elidlicom"));
            for (int i = 1; i <= 4; i++) {
                String sid = "10" + i;
                String mid = "500" + i;
                tx.put("source", sid, mapper.createObjectNode()
                        .put("authorId", sid).put("username", "src" + i)
                        .put("status", "ACTIVE").put("autoRepostEnabled", true));
                tx.put("material", mid, mapper.createObjectNode()
                        .put("id", mid).put("authorId", sid).put("username", "src" + i)
                        .put("kind", "POST").put("text", "Breaking AI model release announcement from source " + i)
                        .put("publishedAt", now.get() - 10 * 60_000L));
            }
            return null;
        });

        var gate = new PaidCapabilityGate(clock);
        var auto = new AutoRepostService(store, collector, judge, oauth, client, clock);
        ReflectionTestUtils.setField(auto, "paidGate", gate);
        try {
            // 1) Exhaust hourly tweet budget -> patrol short-circuits immediately with 0 LLM calls
            PaidCapabilityGate.runWithCaller("elidlicom", "42", true, () ->
                    guard.acquirePermit(java.net.URI.create("http://127.0.0.1:1/2/tweets"), "x_tweet_create"));
            var budgetRes = auto.runOwnerIdleRepostPatrol();
            assertThat(budgetRes.path("status").asText()).isEqualTo("BUDGET_DEFERRED");
            verifyNoInteractions(judge);

            // 2) Advance to next hour so budget resets; make OAuth fail with AUTH_REQUIRED -> patrol stops after 1st source!
            now.addAndGet(3600_000L);
            when(judge.evaluate(org.mockito.ArgumentMatchers.any())).thenReturn(
                    new PiAgentViralJudge.ViralJudgment(true, 92, true, 90, 90, 90, 90,
                            "MODEL_RELEASE", "Release", "High signal", "Great release!"));
            when(oauth.getValidWriteAccessToken("42", false))
                    .thenThrow(new XDataProviderException(401, "OAuth token expired"));

            auto.runOwnerIdleRepostPatrol();
            verify(judge, org.mockito.Mockito.times(1)).evaluate(org.mockito.ArgumentMatchers.any());
            var patrolRows = store.tx(tx -> tx.all("auto_repost"));
            assertThat(patrolRows).hasSize(1);
            assertThat(patrolRows.get(0).path("status").asText()).isEqualTo("AUTH_REQUIRED");

            // 3) Archive fallback (10 days old) hitting budget block during send does NOT enter autoRetryAt queue
            store.tx(tx -> {
                tx.put("source", "199", mapper.createObjectNode()
                        .put("authorId", "199").put("username", "archsrc")
                        .put("status", "ACTIVE").put("autoRepostEnabled", true));
                long tenDaysAgo = now.get() - 10L * 24L * 3600_000L;
                tx.put("material", "6099", mapper.createObjectNode()
                        .put("id", "6099").put("authorId", "199").put("username", "archsrc")
                        .put("kind", "POST").put("text", "Ten day old archived engineering deep dive post.")
                        .put("publishedAt", tenDaysAgo));
                tx.put("auto_repost", "6099", mapper.createObjectNode()
                        .put("materialId", "6099").put("authorId", "199").put("username", "archsrc")
                        .put("status", "EVALUATING").put("sourcePublishedAt", tenDaysAgo)
                        .put("candidateWindowMs", AutoRepostService.RECENT_REPOST_FALLBACK_MAX_AGE_MS));
                return null;
            });
            org.mockito.Mockito.doReturn("token").when(oauth).getValidWriteAccessToken("42", false);
            PaidCapabilityGate.runWithCaller("elidlicom", "42", true, () ->
                    guard.acquirePermit(java.net.URI.create("http://127.0.0.1:1/2/tweets"), "x_tweet_create"));

            ReflectionTestUtils.invokeMethod(auto, "dispatchCommentAndPublish", "6099", "42", "elidlicom",
                    "t-arch", "Archived comment", null, now.get(), true, true);
            var archRow = store.tx(tx -> tx.get("auto_repost", "6099"));
            assertThat(archRow.path("status").asText()).isEqualTo("SKIPPED");
            assertThat(archRow.has("autoRetryAt")).isFalse();
            assertThat(auto.countPendingAutoRepostRetries()).isZero();
        } finally {
            auto.shutdown();
            pool.shutdown();
        }
    }

    @Test
    void ownerHistoryAndLiveTimelineQuotesBlockDuplicateAutoRepostWhileAllowingMereReplies() {
        var now = new AtomicLong(Instant.parse("2026-11-29T17:00:00Z").toEpochMilli()); // 01:00 CST
        var clock = mock(Clock.class);
        when(clock.millis()).thenAnswer(call -> now.get());
        when(clock.instant()).thenAnswer(call -> Instant.ofEpochMilli(now.get()));

        var store = new AssistantStore(dir.resolve("dedup-history"), mapper);
        var provider = mock(com.xops.hub.provider.TwitterApiIoProvider.class);
        var ownerSummary = mock(com.xops.hub.model.RawSnapshotModels.XUserSummary.class);
        when(ownerSummary.id()).thenReturn("42");

        // Live timeline returns a fresh mobile X quote of 7003 (not yet in history_material or publication!)
        var liveQuotePost = new com.xops.hub.provider.TwitterApiIoProvider.TextPost(
                "9903", "42", "elidlicom", Instant.ofEpochMilli(now.get() - 3L * 3600_000L),
                com.xops.hub.model.RawSnapshotModels.TweetKind.QUOTE,
                "Just quoted this on mobile!", "7003", "", "7", "antigravity",
                "", "", "", "", "", "TEXT_ONLY", "", "", "TEXT_ONLY", false,
                "https://x.com/elidlicom/status/9903", "9903", false, false, "live",
                100L, 10L, 1L, 1L, 0L
        );
        when(provider.fetchTextPostsPage(org.mockito.ArgumentMatchers.eq("elidlicom"), org.mockito.ArgumentMatchers.eq("42"),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new com.xops.hub.provider.TwitterApiIoProvider.TextPostPage(ownerSummary, List.of(liveQuotePost), "", true));

        var collector = new SourceCollector(store, provider, null, mapper, clock);
        var judge = mock(PiAgentViralJudge.class);
        when(judge.evaluate(org.mockito.ArgumentMatchers.any())).thenReturn(
                new PiAgentViralJudge.ViralJudgment(true, 92, true, 90, 90, 90, 90,
                        "FEATURE_UPDATE", "Update", "High signal", "Clean fresh quote!"));
        var oauth = mock(XOAuthService.class);
        when(oauth.getValidWriteAccessToken("42", false)).thenReturn("token");
        var publish = mock(XPublishClient.class);
        when(publish.createTweet("token", "Clean fresh quote!", List.of(), "7004")).thenReturn("9904");

        store.tx(tx -> {
            tx.put("meta", "owner", mapper.createObjectNode()
                    .put("bindingSource", "EXPLICIT").put("accountId", "42").put("username", "elidlicom"));
            tx.put("source", "7", mapper.createObjectNode()
                    .put("authorId", "7").put("username", "antigravity")
                    .put("status", "ACTIVE").put("autoRepostEnabled", true));

            // 1) 7001 was already QUOTE-reposted in history_material (exact production 2126360403022069908 scenario)
            tx.put("history_material", "8801", mapper.createObjectNode()
                    .put("id", "8801").put("authorId", "42").put("username", "elidlicom")
                    .put("kind", "QUOTE").put("quotedId", "7001")
                    .put("publishedAt", now.get() - 47L * 3600_000L)
                    .put("text", "Previously quoted on X web client"));
            // 2) 7002 was shared via URL in a non-reply history_material POST
            tx.put("history_material", "8802", mapper.createObjectNode()
                    .put("id", "8802").put("authorId", "42").put("username", "elidlicom")
                    .put("kind", "POST").put("quotedId", "")
                    .put("publishedAt", now.get() - 20L * 3600_000L)
                    .put("text", "Worth reading https://x.com/antigravity/status/7002"));
            // 3) 7004 only has a casual REPLY in history_material -> MUST still be allowed to quote!
            tx.put("history_material", "8804", mapper.createObjectNode()
                    .put("id", "8804").put("authorId", "42").put("username", "elidlicom")
                    .put("kind", "REPLY").put("quotedId", "7004")
                    .put("publishedAt", now.get() - 10L * 3600_000L)
                    .put("text", "@antigravity nice shipping speed!"));

            for (String mid : List.of("7001", "7002", "7003", "7004")) {
                tx.put("material", mid, mapper.createObjectNode()
                        .put("id", mid).put("authorId", "7").put("username", "antigravity")
                        .put("kind", "POST").put("text", "Distinct feature update announcement number " + mid + " shipped.")
                        .put("publishedAt", now.get() - 30 * 60_000L));
            }
            return null;
        });

        var auto = new AutoRepostService(store, collector, judge, oauth, publish, clock);
        try {
            var res = auto.runOwnerIdleRepostPatrol();
            assertThat(res.path("status").asText()).isEqualTo("PUBLISHED");
            assertThat(res.path("materialId").asText()).isEqualTo("7004");

            assertThat(store.tx(tx -> tx.get("auto_repost", "7001")).path("status").asText()).isEqualTo("SKIPPED_DUPLICATE");
            assertThat(store.tx(tx -> tx.get("auto_repost", "7002")).path("status").asText()).isEqualTo("SKIPPED_DUPLICATE");
            assertThat(store.tx(tx -> tx.get("auto_repost", "7003")).path("status").asText()).isEqualTo("SKIPPED_DUPLICATE");
            assertThat(store.tx(tx -> tx.get("auto_repost", "7004")).path("status").asText()).isEqualTo("PUBLISHED");
            verify(judge, org.mockito.Mockito.times(1)).evaluate(org.mockito.ArgumentMatchers.any());
        } finally {
            auto.shutdown();
            collector.stop();
        }
    }

    @Test
    void substantiveContentFingerprintAndSharedUpstreamQuoteBlockCrossPostAndRepostedDuplicates() {
        var now = new AtomicLong(Instant.parse("2026-11-29T17:00:00Z").toEpochMilli());
        var clock = mock(Clock.class);
        when(clock.millis()).thenAnswer(call -> now.get());
        when(clock.instant()).thenAnswer(call -> Instant.ofEpochMilli(now.get()));

        var store = new AssistantStore(dir.resolve("dedup-content"), mapper);
        var collector = mock(SourceCollector.class);
        when(collector.fetchLatestAccountPostEpochMs("elidlicom", "42"))
                .thenAnswer(call -> now.get() - 3L * 3600_000L);
        var judge = mock(PiAgentViralJudge.class);
        var oauth = mock(XOAuthService.class);
        var publish = mock(XPublishClient.class);

        String substantiveBody = "Google Antigravity 2.4 introduces direct GitHub pull request references inside chat conversations with live diff hover cards";
        store.tx(tx -> {
            tx.put("meta", "owner", mapper.createObjectNode()
                    .put("bindingSource", "EXPLICIT").put("accountId", "42").put("username", "elidlicom"));
            tx.put("source", "11", mapper.createObjectNode()
                    .put("authorId", "11").put("username", "sourceA")
                    .put("status", "ACTIVE").put("autoRepostEnabled", true));
            tx.put("source", "12", mapper.createObjectNode()
                    .put("authorId", "12").put("username", "sourceB")
                    .put("status", "ACTIVE").put("autoRepostEnabled", true).put("autoRewriteEnabled", true));

            // Source A's original post 8101 was already published
            tx.put("material", "8101", mapper.createObjectNode()
                    .put("id", "8101").put("authorId", "11").put("username", "sourceA")
                    .put("kind", "POST").put("text", substantiveBody + " https://t.co/abc123")
                    .put("publishedAt", now.get() - 2L * 3600_000L));
            tx.put("publication", "auto-repost-8101", mapper.createObjectNode()
                    .put("source", "AUTO_QUOTE_REPOST").put("ownerAccountId", "42")
                    .put("materialId", "8101").put("requestedQuoteTweetId", "8101")
                    .put("status", "PUBLISHED").put("publishedTweetId", "98101")
                    .put("publishedAt", now.get() - 2L * 3600_000L));

            // Source B cross-posts the exact same substantive release under new tweet ID 8201 (no shared topicId yet!)
            tx.put("material", "8201", mapper.createObjectNode()
                    .put("id", "8201").put("authorId", "12").put("username", "sourceB")
                    .put("kind", "POST").put("text", "@antigravity " + substantiveBody + "!! https://t.co/xyz999")
                    .put("publishedAt", now.get() - 15 * 60_000L)
                    .put("views", 50000).put("likes", 600));

            // Source B also posts a QUOTE tweet 8202 quoting 8101 (already quoted by owner!)
            tx.put("material", "8202", mapper.createObjectNode()
                    .put("id", "8202").put("authorId", "12").put("username", "sourceB")
                    .put("kind", "QUOTE").put("quotedId", "8101")
                    .put("text", "Huge productivity boost for code reviews!")
                    .put("publishedAt", now.get() - 10 * 60_000L));
            return null;
        });

        var auto = new AutoRepostService(store, collector, judge, oauth, publish, clock);
        try {
            var patrolRes = auto.runOwnerIdleRepostPatrol();
            assertThat(patrolRes.path("status").asText()).isEqualTo("NO_ELIGIBLE_CANDIDATE");
            assertThat(store.tx(tx -> tx.get("auto_repost", "8201")).path("status").asText()).isEqualTo("SKIPPED_DUPLICATE");
            assertThat(store.tx(tx -> tx.get("auto_repost", "8202")).path("status").asText()).isEqualTo("SKIPPED_DUPLICATE");
            verifyNoInteractions(judge, publish);
        } finally {
            auto.shutdown();
        }
    }

    @Test
    void terminalAutoRetryOutcomesClearAutoRetryAtAndNeverFreezePatrol() {
        var now = new AtomicLong(Instant.parse("2026-11-29T17:00:00Z").toEpochMilli()); // 01:00 CST (active window)
        var clock = mock(Clock.class);
        when(clock.millis()).thenAnswer(call -> now.get());
        when(clock.instant()).thenAnswer(call -> Instant.ofEpochMilli(now.get()));

        var store = new AssistantStore(dir.resolve("retry-clear"), mapper);
        var collector = mock(SourceCollector.class);
        when(collector.fetchLatestAccountPostEpochMs("elidlicom", "42"))
                .thenAnswer(call -> now.get() - 3L * 3600_000L);
        var judge = mock(PiAgentViralJudge.class);
        when(judge.evaluate(org.mockito.ArgumentMatchers.argThat(in -> in != null && in.postText().contains("M-9101"))))
                .thenThrow(new RuntimeException("judge temporary failure"));
        when(judge.evaluate(org.mockito.ArgumentMatchers.argThat(in -> in != null && in.postText().contains("M-9102"))))
                .thenReturn(new PiAgentViralJudge.ViralJudgment(false, 40, false, 40, 40, 40, 40,
                        "LOW_SIGNAL", "Low", "Not worth reposting", ""));
        when(judge.evaluate(org.mockito.ArgumentMatchers.argThat(in -> in != null && in.postText().contains("M-9103"))))
                .thenReturn(new PiAgentViralJudge.ViralJudgment(true, 92, true, 90, 90, 90, 90,
                        "FEATURE_UPDATE", "Update", "High signal", "Clean fresh quote for 9103!"));

        var oauth = mock(XOAuthService.class);
        when(oauth.getValidWriteAccessToken("42", false)).thenReturn("token");
        var publish = mock(XPublishClient.class);
        when(publish.createTweet("token", "Clean fresh quote for 9103!", List.of(), "9103")).thenReturn("99103");

        store.tx(tx -> {
            tx.put("meta", "owner", mapper.createObjectNode()
                    .put("bindingSource", "EXPLICIT").put("accountId", "42").put("username", "elidlicom"));
            tx.put("source", "7", mapper.createObjectNode()
                    .put("authorId", "7").put("username", "sourceA")
                    .put("status", "ACTIVE").put("autoRepostEnabled", true));
            tx.put("source", "8", mapper.createObjectNode()
                    .put("authorId", "8").put("username", "sourceB")
                    .put("status", "ACTIVE").put("autoRepostEnabled", true));
            for (String id : List.of("9101", "9102")) {
                tx.put("material", id, mapper.createObjectNode()
                        .put("id", id).put("authorId", "7").put("username", "sourceA")
                        .put("kind", "POST").put("text", "Release update M-" + id + " with verified benchmark details.")
                        .put("publishedAt", now.get() - 35 * 60_000L));
            }
            tx.put("material", "9103", mapper.createObjectNode()
                    .put("id", "9103").put("authorId", "8").put("username", "sourceB")
                    .put("kind", "POST").put("text", "Release update M-9103 with verified benchmark details.")
                    .put("publishedAt", now.get() - 10 * 60_000L));
            for (String id : List.of("9101", "9102")) {
                tx.put("auto_repost", id, mapper.createObjectNode()
                        .put("materialId", id).put("authorId", "7").put("username", "sourceA")
                        .put("status", "FAILED").put("budgetDeferred", true)
                        .put("autoRetryAt", now.get() - 1_000L)
                        .put("createdAt", now.get() - 10 * 60_000L));
            }
            return null;
        });

        var auto = new AutoRepostService(store, collector, judge, oauth, publish, clock);
        try {
            assertThat(auto.countPendingAutoRepostRetries()).isEqualTo(2);
            ReflectionTestUtils.invokeMethod(auto, "runAutomaticRepostRetry", "9101");
            ReflectionTestUtils.invokeMethod(auto, "runAutomaticRepostRetry", "9102");

            var rec1 = store.tx(tx -> tx.get("auto_repost", "9101"));
            var rec2 = store.tx(tx -> tx.get("auto_repost", "9102"));
            assertThat(rec1.path("status").asText()).isEqualTo("JUDGE_FAILED");
            assertThat(rec1.path("autoRetryAt").asLong(0L)).isZero();
            assertThat(rec2.path("status").asText()).isEqualTo("SKIPPED");
            assertThat(rec2.path("autoRetryAt").asLong(0L)).isZero();
            assertThat(auto.countPendingAutoRepostRetries()).isZero();

            var patrol = auto.runOwnerIdleRepostPatrol();
            assertThat(patrol.path("status").asText()).isEqualTo("PUBLISHED");
            assertThat(patrol.path("materialId").asText()).isEqualTo("9103");
        } finally {
            auto.shutdown();
        }
    }

    @Test
    void reconcileAutoRepostBacklogScrubsLegacyDirtyTerminalRetryFields() {
        var now = new AtomicLong(Instant.parse("2026-11-29T17:00:00Z").toEpochMilli()); // 01:00 CST (active window)
        var clock = mock(Clock.class);
        when(clock.millis()).thenAnswer(call -> now.get());
        when(clock.instant()).thenAnswer(call -> Instant.ofEpochMilli(now.get()));

        var store = new AssistantStore(dir.resolve("retry-scrub"), mapper);
        var collector = mock(SourceCollector.class);
        when(collector.fetchLatestAccountPostEpochMs("elidlicom", "42"))
                .thenAnswer(call -> now.get() - 3L * 3600_000L);
        var judge = mock(PiAgentViralJudge.class);
        when(judge.evaluate(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new PiAgentViralJudge.ViralJudgment(true, 93, true, 90, 90, 90, 90,
                        "FEATURE_UPDATE", "Update", "High signal", "Clean fresh quote for 9203!"));
        var oauth = mock(XOAuthService.class);
        when(oauth.getValidWriteAccessToken("42", false)).thenReturn("token");
        var publish = mock(XPublishClient.class);
        when(publish.createTweet("token", "Clean fresh quote for 9203!", List.of(), "9203")).thenReturn("99203");

        store.tx(tx -> {
            tx.put("meta", "owner", mapper.createObjectNode()
                    .put("bindingSource", "EXPLICIT").put("accountId", "42").put("username", "elidlicom"));
            tx.put("source", "7", mapper.createObjectNode()
                    .put("authorId", "7").put("username", "sourceA")
                    .put("status", "ACTIVE").put("autoRepostEnabled", true));
            // Legacy dirty terminal rows retaining stale autoRetryAt
            tx.put("auto_repost", "9201", mapper.createObjectNode()
                    .put("materialId", "9201").put("authorId", "7").put("username", "sourceA")
                    .put("status", "JUDGE_FAILED").put("autoRetryAt", now.get() - 5_000L));
            tx.put("auto_repost", "9202", mapper.createObjectNode()
                    .put("materialId", "9202").put("authorId", "7").put("username", "sourceA")
                    .put("status", "SKIPPED_LIMIT").put("autoRetryAt", now.get() - 5_000L));
            tx.put("material", "9203", mapper.createObjectNode()
                    .put("id", "9203").put("authorId", "7").put("username", "sourceA")
                    .put("kind", "POST").put("text", "Fresh release announcement 9203 with concrete details.")
                    .put("publishedAt", now.get() - 20 * 60_000L));
            return null;
        });

        var auto = new AutoRepostService(store, collector, judge, oauth, publish, clock);
        try {
            assertThat(auto.countPendingAutoRepostRetries()).isZero();
            int cleaned = auto.reconcileAutoRepostBacklog(now.get());
            assertThat(cleaned).isEqualTo(2);
            assertThat(store.tx(tx -> tx.get("auto_repost", "9201")).path("autoRetryAt").asLong(0L)).isZero();
            assertThat(store.tx(tx -> tx.get("auto_repost", "9202")).path("autoRetryAt").asLong(0L)).isZero();

            var patrol = auto.runOwnerIdleRepostPatrol();
            assertThat(patrol.path("status").asText()).isEqualTo("PUBLISHED");
            assertThat(patrol.path("materialId").asText()).isEqualTo("9203");
        } finally {
            auto.shutdown();
        }
    }
}
