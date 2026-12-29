package com.xops.hub.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class AnalyticsReportModels {

    private AnalyticsReportModels() {
    }

    // 1. 发帖与回复活跃度看板（48小时动态窗口逐时 / 7天动态窗口逐日 / 30天动态窗口逐日）
    public record TrendBucketPoint(
            String label,
            String fullLabel,
            int posts,
            int replies,
            int quotes,
            int retweets,
            int threadReplies,
            long views,
            int engagements,
            int viewSampleCount,
            int engagementSampleCount
    ) {
    }

    public record ActivityOverview(
            String periodCode,
            String periodLabel,
            String windowRangeText,
            int windowDays,
            double effectiveCoveredDays,
            boolean sampleCapped,
            int originalPosts,
            int replies,
            int quotes,
            int retweets,
            int totalActions,
            double replyToPostRatio,
            double replySharePct,
            double dailyAvgPosts,
            double dailyAvgReplies,
            long totalViews,
            long avgViewsPerPost,
            double avgLikesPerPost,
            double avgEngagementRatePct,
            int activeUnits,
            int totalUnits,
            String activeProgressLabel,
            int activityHealthScore,
            String personaTag,
            String summaryAdvice,
            String chartTitle,
            String chartSubtitle,
            List<TrendBucketPoint> trendSeries,
            String coverageNote,
            int viewSampleCount,
            int mainPostViewSampleCount,
            int mainPostLikeSampleCount,
            int engagementRateSampleCount,
            String metricsNote
    ) {
    }

    // 2. 推友双向互动率深度拆解（按根帖 1帖=1次 严格去重，剥离同帖盖楼与本帖内礼貌回评）
    public record PeerInteractionStat(
            RawSnapshotModels.XUserSummary peer,
            boolean iFollowThem,
            boolean theyFollowMe,
            int myRepliesToPeer,
            int peerRepliesToMe,
            int myRawCommentCount,
            int peerRawCommentCount,
            int peerInThreadRepliesOnTheirPost,
            int myRepliesInMyOwnPost,
            int unrepliedInMyPostCount,
            String latestUnrepliedTweetUrl,
            int myQuotesOfPeer,
            int peerQuotesOfMe,
            int myMentionsOfPeer,
            int peerMentionsOfMe,
            int outboundTotal,
            int inboundTotal,
            int totalInteractions,
            String replyRatioLabel,
            String quoteRatioLabel,
            String mentionRatioLabel,
            double outboundSharePct,
            double returnRatePct,
            String returnRateLabel,
            double interactionSharePct,
            double intimacyScore,
            String reciprocityCode,
            String relationshipType,
            String relationshipPortrait,
            String recentSnippet,
            boolean followStateKnown,
            Instant latestInteractionAt
    ) {
        public PeerInteractionStat(
                RawSnapshotModels.XUserSummary peer, boolean iFollowThem, boolean theyFollowMe,
                int myRepliesToPeer, int peerRepliesToMe, int myRawCommentCount, int peerRawCommentCount,
                int peerInThreadRepliesOnTheirPost, int myRepliesInMyOwnPost, int unrepliedInMyPostCount,
                String latestUnrepliedTweetUrl, int myQuotesOfPeer, int peerQuotesOfMe,
                int myMentionsOfPeer, int peerMentionsOfMe, int outboundTotal, int inboundTotal,
                int totalInteractions, String replyRatioLabel, String quoteRatioLabel, String mentionRatioLabel,
                double outboundSharePct, double returnRatePct, String returnRateLabel,
                double interactionSharePct, double intimacyScore, String reciprocityCode,
                String relationshipType, String relationshipPortrait, String recentSnippet,
                boolean followStateKnown
        ) {
            this(peer, iFollowThem, theyFollowMe, myRepliesToPeer, peerRepliesToMe, myRawCommentCount,
                    peerRawCommentCount, peerInThreadRepliesOnTheirPost, myRepliesInMyOwnPost,
                    unrepliedInMyPostCount, latestUnrepliedTweetUrl, myQuotesOfPeer, peerQuotesOfMe,
                    myMentionsOfPeer, peerMentionsOfMe, outboundTotal, inboundTotal, totalInteractions,
                    replyRatioLabel, quoteRatioLabel, mentionRatioLabel, outboundSharePct, returnRatePct,
                    returnRateLabel, interactionSharePct, intimacyScore, reciprocityCode, relationshipType,
                    relationshipPortrait, recentSnippet, followStateKnown, null);
        }

        public PeerInteractionStat(
                RawSnapshotModels.XUserSummary peer, boolean iFollowThem, boolean theyFollowMe,
                int myRepliesToPeer, int peerRepliesToMe, int myRawCommentCount, int peerRawCommentCount,
                int peerInThreadRepliesOnTheirPost, int myRepliesInMyOwnPost, int unrepliedInMyPostCount,
                String latestUnrepliedTweetUrl, int myQuotesOfPeer, int peerQuotesOfMe,
                int myMentionsOfPeer, int peerMentionsOfMe, int outboundTotal, int inboundTotal,
                int totalInteractions, String replyRatioLabel, String quoteRatioLabel, String mentionRatioLabel,
                double outboundSharePct, double returnRatePct, String returnRateLabel,
                double interactionSharePct, double intimacyScore, String reciprocityCode,
                String relationshipType, String relationshipPortrait, String recentSnippet
        ) {
            this(peer, iFollowThem, theyFollowMe, myRepliesToPeer, peerRepliesToMe, myRawCommentCount,
                    peerRawCommentCount, peerInThreadRepliesOnTheirPost, myRepliesInMyOwnPost,
                    unrepliedInMyPostCount, latestUnrepliedTweetUrl, myQuotesOfPeer, peerQuotesOfMe,
                    myMentionsOfPeer, peerMentionsOfMe, outboundTotal, inboundTotal, totalInteractions,
                    replyRatioLabel, quoteRatioLabel, mentionRatioLabel, outboundSharePct, returnRatePct,
                    returnRateLabel, interactionSharePct, intimacyScore, reciprocityCode, relationshipType,
                    relationshipPortrait, recentSnippet, iFollowThem && theyFollowMe, null);
        }
    }

    public record InteractionOverview(
            int totalInteractedPeers,
            int totalOutboundActions,
            int totalInboundActions,
            int balancedMutualPeers,
            int outboundHeavyPeers,
            int inboundHeavyPeers,
            int unrepliedMyPostPeers,
            int filteredSamePostReplies,
            double overallReturnRatePct,
            List<PeerInteractionStat> peerStats
    ) {
    }

    // 3. 关注关系体检：逐人核验或完整名单中的缺席可确认为未关注；未知关系单独计数。
    public record FollowAuditItem(
            RawSnapshotModels.XUserSummary user,
            String relationState,
            boolean iFollowThem,
            boolean theyFollowMe,
            int myRepliesToThem,
            int theirRepliesToMe,
            int totalInteractions,
            String auditCategory,
            String auditLabel,
            String recommendation,
            String profileUrl,
            Integer relationshipOrder,
            double intimacyScore
    ) {
        public FollowAuditItem(RawSnapshotModels.XUserSummary user, String relationState,
                               boolean iFollowThem, boolean theyFollowMe, int myRepliesToThem,
                               int theirRepliesToMe, int totalInteractions, String auditCategory,
                               String auditLabel, String recommendation, String profileUrl) {
            this(user, relationState, iFollowThem, theyFollowMe, myRepliesToThem, theirRepliesToMe,
                    totalInteractions, auditCategory, auditLabel, recommendation, profileUrl, null, 0.0);
        }
    }

    // followBackRatePct 保留样本数值以兼容消费者；展示与分享应使用含完整性说明的 followBackRateLabel。
    // unknownFollowBackCount 为已关注但无法确认对方回关的样本；unknownFollowingCount 为粉丝中无法确认我是否关注的样本。
    public record FollowAuditOverview(
            int followingSampleCount,
            int followersSampleCount,
            boolean followersSampleTruncated,
            int mutualCount,
            int notFollowingBackCount,
            int fansNotFollowedBackCount,
            int suggestedUnfollowCount,
            int bigAccountUnreciprocatedCount,
            double followBackRatePct,
            List<FollowAuditItem> notFollowingBackList,
            List<FollowAuditItem> fansNotFollowedBackList,
            List<FollowAuditItem> mutualList,
            boolean followingsSampleTruncated,
            int unknownFollowBackCount,
            int unknownFollowingCount,
            String followBackRateLabel,
            boolean followBackRateComplete,
            boolean followersListExhausted,
            boolean followingsListExhausted
    ) {
        public FollowAuditOverview(
                int followingSampleCount, int followersSampleCount, boolean followersSampleTruncated,
                int mutualCount, int notFollowingBackCount, int fansNotFollowedBackCount,
                int suggestedUnfollowCount, int bigAccountUnreciprocatedCount, double followBackRatePct,
                List<FollowAuditItem> notFollowingBackList, List<FollowAuditItem> fansNotFollowedBackList,
                List<FollowAuditItem> mutualList, boolean followingsSampleTruncated,
                int unknownFollowBackCount, int unknownFollowingCount, String followBackRateLabel,
                boolean followBackRateComplete
        ) {
            this(followingSampleCount, followersSampleCount, followersSampleTruncated, mutualCount,
                    notFollowingBackCount, fansNotFollowedBackCount, suggestedUnfollowCount,
                    bigAccountUnreciprocatedCount, followBackRatePct, notFollowingBackList,
                    fansNotFollowedBackList, mutualList, followingsSampleTruncated,
                    unknownFollowBackCount, unknownFollowingCount, followBackRateLabel, followBackRateComplete,
                    false, false);
        }

        public FollowAuditOverview(
                int followingSampleCount, int followersSampleCount, boolean followersSampleTruncated,
                int mutualCount, int notFollowingBackCount, int fansNotFollowedBackCount,
                int suggestedUnfollowCount, int bigAccountUnreciprocatedCount, double followBackRatePct,
                List<FollowAuditItem> notFollowingBackList, List<FollowAuditItem> fansNotFollowedBackList,
                List<FollowAuditItem> mutualList, boolean followingsSampleTruncated,
                int unknownFollowBackCount, int unknownFollowingCount, String followBackRateLabel
        ) {
            this(followingSampleCount, followersSampleCount, followersSampleTruncated, mutualCount,
                    notFollowingBackCount, fansNotFollowedBackCount, suggestedUnfollowCount,
                    bigAccountUnreciprocatedCount, followBackRatePct, notFollowingBackList,
                    fansNotFollowedBackList, mutualList, followingsSampleTruncated,
                    unknownFollowBackCount, unknownFollowingCount, followBackRateLabel,
                    !followingsSampleTruncated && unknownFollowBackCount == 0);
        }
    }

    // 4. 内容表现诊断
    public record ContentFormatStat(
            String formatCode,
            String formatLabel,
            int postCount,
            long avgViews,
            double avgLikes,
            double avgReplies,
            double avgEngagementRatePct,
            int viewSampleCount,
            int likeSampleCount,
            int replySampleCount,
            int engagementRateSampleCount,
            double avgBookmarks,
            int bookmarkSampleCount,
            int avgAlgoScore,
            int algoScoreSampleCount,
            String algoAdvice
    ) {
        public ContentFormatStat {
            algoAdvice = algoAdvice == null ? "" : algoAdvice;
        }

        public ContentFormatStat(
                String formatCode,
                String formatLabel,
                int postCount,
                long avgViews,
                double avgLikes,
                double avgReplies,
                double avgEngagementRatePct,
                int viewSampleCount,
                int likeSampleCount,
                int replySampleCount,
                int engagementRateSampleCount
        ) {
            this(formatCode, formatLabel, postCount, avgViews, avgLikes, avgReplies, avgEngagementRatePct,
                    viewSampleCount, likeSampleCount, replySampleCount, engagementRateSampleCount,
                    0.0, 0, 0, 0, "");
        }
    }

    public record TopPostCard(
            String id,
            String text,
            Instant createdAt,
            String createdLabel,
            String kind,
            boolean hasMedia,
            boolean isThread,
            long viewCount,
            int likeCount,
            int replyCount,
            int retweetCount,
            int bookmarkCount,
            int totalEngagements,
            double engagementRatePct,
            double bookmarkRatePct,
            int algoScore,
            String algoTierLabel,
            String reachTierCode,
            String reachTierLabel,
            double followerReachMultiple,
            boolean hasExternalLink,
            boolean rapidFirePenalty,
            List<String> algoSignals,
            String tweetUrl,
            Set<String> unavailableMetrics
    ) {
    }

    // 运营推荐动作条目（由当前生效的 X 算法规则与本周期真实样本生成）
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record OpsRecommendationItem(
            String code,
            String priority,
            String signalTag,
            String title,
            String detail,
            String actionTarget,
            String externalUrl
    ) {
    }

    // 基于本账号历史公开样本反推的算法校准、LOOCV 回测、残差异常与规则检查 V2 数据包
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CalibrationPostSample(
            String id,
            String createdLabel,
            String formatCode,
            int cleanCharLen,
            boolean structuredList,
            boolean hasQuestion,
            Boolean hasExternalLink,
            String externalDomain,
            boolean authorEngaged,
            long viewCount,
            double followerReachMultiple,
            double realizedVmUtilityPer1k,
            int rankPercentile,
            List<String> shingles,
            String textPreview,
            String tweetUrl
    ) {
        public CalibrationPostSample {
            shingles = shingles == null ? List.of() : List.copyOf(shingles);
            externalDomain = externalDomain == null ? "" : externalDomain;
            textPreview = textPreview == null ? "" : textPreview;
            tweetUrl = tweetUrl == null ? "" : tweetUrl;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ResidualAnomalyPost(
            String id,
            String createdLabel,
            String textPreview,
            long actualViews,
            long expectedViewsFloor,
            double realizedVmUtilityPer1k,
            String tweetUrl,
            String reasonHint
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DomainReachStat(
            String domain,
            int postCount,
            long avgViews,
            int vsNativePct,
            boolean shortenerDomain
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ReplyTemplateRiskSummary(
            int evaluatedReplyCount,
            int duplicateReplyCount,
            int maxClusterSize,
            boolean copyPastaRiskTriggered,
            String sampleTemplateText
    ) {
        public static ReplyTemplateRiskSummary empty() {
            return new ReplyTemplateRiskSummary(0, 0, 0, false, "");
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record EmpiricalAlgoCalibration(
            int samplePostCount,
            int minRequiredSamples,
            boolean predictionUnlocked,
            boolean mutualShareKnown,
            double mutualCommenterSharePct,
            double inferredEffectiveReplyWeight,
            long knownRelationCommentCount,
            long unknownRelationCommentCount,
            long p25Views,
            long medianViews,
            long p75Views,
            double medianFollowerReachMultiple,
            double medianVmUtilityPer1k,
            boolean coldStartEligibleAccount,
            int coldStartPassCount,
            double coldStartPassRatePct,
            double loocvMaePercentile,
            double loocvBandHitRatePct,
            int loocvHalfBandWidth,
            List<ResidualAnomalyPost> residualAnomalies,
            List<DomainReachStat> domainStats,
            ReplyTemplateRiskSummary replyTemplateRisk,
            List<CalibrationPostSample> corpusSamples
    ) {
        public EmpiricalAlgoCalibration {
            residualAnomalies = residualAnomalies == null ? List.of() : List.copyOf(residualAnomalies);
            domainStats = domainStats == null ? List.of() : List.copyOf(domainStats);
            replyTemplateRisk = replyTemplateRisk == null ? ReplyTemplateRiskSummary.empty() : replyTemplateRisk;
            corpusSamples = corpusSamples == null ? List.of() : List.copyOf(corpusSamples);
        }

        public static EmpiricalAlgoCalibration empty() {
            return new EmpiricalAlgoCalibration(
                    0, 6, false,
                    false, 0.0, 5.0, 0, 0,
                    0L, 0L, 0L, 0.0, 0.0,
                    false, 0, 0.0,
                    0.0, 0.0, 16,
                    List.of(), List.of(), ReplyTemplateRiskSummary.empty(), List.of()
            );
        }
    }

    // X 开源推荐算法（xai-org/x-algorithm）分发健康度与限流自检摘要
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AlgorithmHealthSummary(
            String healthLevel,
            String healthTitle,
            String healthSummary,
            int evaluatedPostCount,
            int outOfNetworkPostCount,
            int inNetworkPostCount,
            int lowReachPostCount,
            double outOfNetworkRatePct,
            int rapidFirePostCount,
            Instant latestMainPostAt,
            String diversityAdvice,
            int externalLinkPostCount,
            long externalLinkAvgViews,
            long nativePostAvgViews,
            int linkViewLossPct,
            int controversyRiskPostCount,
            String contentRuleAdvice,
            boolean exposureCliffDrop,
            int recentVsBaselinePct,
            boolean underTheHoodEligible,
            String underTheHoodHint,
            String underTheHoodUrl,
            int viewSampleCount,
            int externalLinkViewSampleCount,
            int nativeViewSampleCount,
            int recentViewSampleCount,
            int baselineViewSampleCount,
            int controversySampleCount,
            boolean recentComparisonAvailable,
            boolean linkComparisonAvailable,
            String metricsNote,
            String algoVersion,
            String algoName,
            int authorEngagedPostCount,
            List<OpsRecommendationItem> opsRecommendations,
            EmpiricalAlgoCalibration calibration,
            List<Instant> recentMainPostTimes
    ) {
        public AlgorithmHealthSummary {
            algoVersion = algoVersion == null ? "" : algoVersion;
            algoName = algoName == null ? "" : algoName;
            opsRecommendations = opsRecommendations == null ? List.of() : List.copyOf(opsRecommendations);
            calibration = calibration == null ? EmpiricalAlgoCalibration.empty() : calibration;
        }

        public AlgorithmHealthSummary(
                String healthLevel, String healthTitle, String healthSummary,
                int evaluatedPostCount, int outOfNetworkPostCount, int inNetworkPostCount,
                int lowReachPostCount, double outOfNetworkRatePct, int rapidFirePostCount,
                Instant latestMainPostAt, String diversityAdvice, int externalLinkPostCount,
                long externalLinkAvgViews, long nativePostAvgViews, int linkViewLossPct,
                int controversyRiskPostCount, String contentRuleAdvice, boolean exposureCliffDrop,
                int recentVsBaselinePct, boolean underTheHoodEligible, String underTheHoodHint,
                String underTheHoodUrl, int viewSampleCount, int externalLinkViewSampleCount,
                int nativeViewSampleCount, int recentViewSampleCount, int baselineViewSampleCount,
                int controversySampleCount, boolean recentComparisonAvailable,
                boolean linkComparisonAvailable, String metricsNote,
                String algoVersion, String algoName, int authorEngagedPostCount,
                List<OpsRecommendationItem> opsRecommendations
        ) {
            this(healthLevel, healthTitle, healthSummary, evaluatedPostCount, outOfNetworkPostCount,
                    inNetworkPostCount, lowReachPostCount, outOfNetworkRatePct, rapidFirePostCount,
                    latestMainPostAt, diversityAdvice, externalLinkPostCount, externalLinkAvgViews,
                    nativePostAvgViews, linkViewLossPct, controversyRiskPostCount, contentRuleAdvice,
                    exposureCliffDrop, recentVsBaselinePct, underTheHoodEligible, underTheHoodHint,
                    underTheHoodUrl, viewSampleCount, externalLinkViewSampleCount, nativeViewSampleCount,
                    recentViewSampleCount, baselineViewSampleCount, controversySampleCount,
                    recentComparisonAvailable, linkComparisonAvailable, metricsNote,
                    algoVersion, algoName, authorEngagedPostCount, opsRecommendations,
                    EmpiricalAlgoCalibration.empty(), null);
        }

        public AlgorithmHealthSummary(
                String healthLevel, String healthTitle, String healthSummary,
                int evaluatedPostCount, int outOfNetworkPostCount, int inNetworkPostCount,
                int lowReachPostCount, double outOfNetworkRatePct, int rapidFirePostCount,
                Instant latestMainPostAt, String diversityAdvice, int externalLinkPostCount,
                long externalLinkAvgViews, long nativePostAvgViews, int linkViewLossPct,
                int controversyRiskPostCount, String contentRuleAdvice, boolean exposureCliffDrop,
                int recentVsBaselinePct, boolean underTheHoodEligible, String underTheHoodHint,
                String underTheHoodUrl, int viewSampleCount, int externalLinkViewSampleCount,
                int nativeViewSampleCount, int recentViewSampleCount, int baselineViewSampleCount,
                int controversySampleCount, boolean recentComparisonAvailable,
                boolean linkComparisonAvailable, String metricsNote
        ) {
            this(healthLevel, healthTitle, healthSummary, evaluatedPostCount, outOfNetworkPostCount,
                    inNetworkPostCount, lowReachPostCount, outOfNetworkRatePct, rapidFirePostCount,
                    latestMainPostAt, diversityAdvice, externalLinkPostCount, externalLinkAvgViews,
                    nativePostAvgViews, linkViewLossPct, controversyRiskPostCount, contentRuleAdvice,
                    exposureCliffDrop, recentVsBaselinePct, underTheHoodEligible, underTheHoodHint,
                    underTheHoodUrl, viewSampleCount, externalLinkViewSampleCount, nativeViewSampleCount,
                    recentViewSampleCount, baselineViewSampleCount, controversySampleCount,
                    recentComparisonAvailable, linkComparisonAvailable, metricsNote,
                    "", "", 0, List.of(), EmpiricalAlgoCalibration.empty(), null);
        }
    }

    public record ContentTimingOverview(
            String timezone,
            List<ContentFormatStat> formatStats,
            List<TopPostCard> topPosts,
            RepresentativePostRankings postRankings,
            Boolean timelineWindowComplete,
            String bestFormatCode
    ) {
        public ContentTimingOverview(String timezone, List<ContentFormatStat> formatStats, List<TopPostCard> topPosts) {
            this(timezone, formatStats, topPosts, null, null, null);
        }
    }

    /** Indices refer to topPosts followed by additionalPosts. A winning card is serialized once per period. */
    public record RepresentativePostRankings(Map<String, Map<String, List<Integer>>> byFormat, List<TopPostCard> additionalPosts) {}

    // 5. 社区核心铁粉圈层 & X 原生晒单卡片
    public record CircleMember(
            RawSnapshotModels.XUserSummary user,
            String tier,
            String badge,
            int myRepliesToPeer,
            int peerRepliesToMe,
            int totalInteractions,
            double intimacyScore,
            boolean mutualFollow,
            String highlightReason
    ) {
    }

    public record ShareCardPayload(
            String headline,
            String reportTitle,
            String personaTag,
            String periodLabel,
            int windowDays,
            int originalPosts,
            int replies,
            double replyToPostRatio,
            double avgEngagementRatePct,
            double followBackRatePct,
            int activityHealthScore,
            List<String> topBuddyHandles,
            String shareTweetText,
            String followBackRateLabel,
            int engagementRateSampleCount,
            String metricsNote
    ) {
    }

    public record InnerCircleOverview(
            List<CircleMember> coreFans,
            List<CircleMember> activeMutuals,
            List<CircleMember> needWarmupPeers,
            ShareCardPayload shareCard
    ) {
    }

    // 汇总报告
    public record CommunityDashboardReport(
            String provider,
            boolean liveData,
            boolean fromCache,
            long cacheTtlSeconds,
            long cacheRemainingSeconds,
            Instant fetchedAt,
            Instant nextRefreshAt,
            String bannerNotice,
            String periodCode,
            String periodLabel,
            int windowDays,
            RawSnapshotModels.XUserSummary profile,
            ActivityOverview activity,
            InteractionOverview interactions,
            FollowAuditOverview followAudit,
            ContentTimingOverview contentTiming,
            InnerCircleOverview innerCircle,
            AlgorithmHealthSummary algorithmHealth
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AccessPolicy(
            int accumulatedDays,
            boolean followsAuthor,
            String authorHandle,
            Integer authorInteractionRank,
            boolean top5FullAccess,
            boolean top50AutoSync,
            List<String> unlockedPeriods,
            Map<String, String> lockedReasons,
            boolean accumulatedSummaryMode,
            String accumulationNote,
            String authorStatement,
            String repoUrl,
            boolean scheduledPublishAllowed,
            String scheduledPublishLockedReason,
            String authorAccountId
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DailyCacheStatus(
            Instant snapshotAt, Instant cycleStartedAt, Instant lastCompletedAt,
            boolean timelineCovered, boolean inboundCovered, int recentPosts, int recentInbound, int pendingMetricPosts,
            int unattemptedMetricPosts, boolean canContinue, boolean lastAttemptDegraded,
            Instant timelineCoveredFrom, Instant inboundCoveredFrom, Instant latestMetricFetchedAt, Instant nextCheckAt,
            boolean inboundFreeSearchUnavailable
    ) {
        public DailyCacheStatus(
                Instant snapshotAt, Instant cycleStartedAt, Instant lastCompletedAt,
                boolean timelineCovered, boolean inboundCovered, int recentPosts, int recentInbound, int pendingMetricPosts,
                int unattemptedMetricPosts, boolean canContinue, boolean lastAttemptDegraded,
                Instant timelineCoveredFrom, Instant inboundCoveredFrom, Instant latestMetricFetchedAt, Instant nextCheckAt
        ) {
            this(snapshotAt, cycleStartedAt, lastCompletedAt, timelineCovered, inboundCovered, recentPosts, recentInbound,
                    pendingMetricPosts, unattemptedMetricPosts, canContinue, lastAttemptDegraded,
                    timelineCoveredFrom, inboundCoveredFrom, latestMetricFetchedAt, nextCheckAt, false);
        }
    }

    public record BackgroundRefreshStatus(
            String state,
            Instant startedAt,
            Instant completedAt,
            String error,
            String refreshId,
            Instant cycleStartedAt,
            boolean newerResultAvailable,
            Instant nextRetryAt
    ) {
        public BackgroundRefreshStatus(String state, Instant startedAt, Instant completedAt, String error,
                String refreshId, Instant cycleStartedAt, boolean newerResultAvailable) {
            this(state, startedAt, completedAt, error, refreshId, cycleStartedAt, newerResultAvailable, null);
        }
        public static BackgroundRefreshStatus waiting(Instant nextRetryAt) {
            return new BackgroundRefreshStatus("RETRY_WAIT", null, null, "", "", null, false, nextRetryAt);
        }
        public BackgroundRefreshStatus(String state, Instant startedAt, Instant completedAt, String error,
                String refreshId, Instant cycleStartedAt) {
            this(state, startedAt, completedAt, error, refreshId, cycleStartedAt, false);
        }
        public BackgroundRefreshStatus withNewerResult() {
            return new BackgroundRefreshStatus(state, startedAt, completedAt, error, refreshId, cycleStartedAt, true, nextRetryAt);
        }
        public BackgroundRefreshStatus(String state, Instant startedAt, Instant completedAt, String error, String refreshId) {
            this(state, startedAt, completedAt, error, refreshId, null);
        }
        public BackgroundRefreshStatus(String state, Instant startedAt, Instant completedAt, String error) {
            this(state, startedAt, completedAt, error, "");
        }
    }

    public record MultiPeriodDashboardBundle(
            CommunityDashboardReport month,
            CommunityDashboardReport week,
            CommunityDashboardReport day,
            int coveredWindowDays,
            boolean hasMoreHistoryForTarget,
            Instant coveredUntil,
            int pendingRelationshipChecks,
            CommunityDashboardReport hours24,
            AccessPolicy accessPolicy,
            DailyCacheStatus dailyCacheStatus,
            BackgroundRefreshStatus backgroundRefreshStatus
    ) {
        public static MultiPeriodDashboardBundle awaitingFirstSnapshot(BackgroundRefreshStatus status) {
            return new MultiPeriodDashboardBundle(null, null, null, 0, true, null, 0, null, null, null, status);
        }

        public MultiPeriodDashboardBundle(CommunityDashboardReport month, CommunityDashboardReport week,
                CommunityDashboardReport day, int coveredWindowDays, boolean hasMoreHistoryForTarget,
                Instant coveredUntil, int pendingRelationshipChecks, CommunityDashboardReport hours24,
                AccessPolicy accessPolicy, DailyCacheStatus dailyCacheStatus) {
            this(month, week, day, coveredWindowDays, hasMoreHistoryForTarget, coveredUntil,
                    pendingRelationshipChecks, hours24, accessPolicy, dailyCacheStatus, null);
        }

        public MultiPeriodDashboardBundle(CommunityDashboardReport month, CommunityDashboardReport week,
                CommunityDashboardReport day, int coveredWindowDays, boolean hasMoreHistoryForTarget,
                Instant coveredUntil, int pendingRelationshipChecks, CommunityDashboardReport hours24, AccessPolicy accessPolicy) {
            this(month, week, day, coveredWindowDays, hasMoreHistoryForTarget, coveredUntil, pendingRelationshipChecks,
                    hours24, accessPolicy, null, null);
        }

        public MultiPeriodDashboardBundle withDailyCacheStatus(DailyCacheStatus status) {
            return new MultiPeriodDashboardBundle(month, week, day, coveredWindowDays, hasMoreHistoryForTarget,
                    coveredUntil, pendingRelationshipChecks, hours24, accessPolicy, status, backgroundRefreshStatus);
        }

        public MultiPeriodDashboardBundle withBackgroundRefreshStatus(BackgroundRefreshStatus status) {
            return new MultiPeriodDashboardBundle(month, week, day, coveredWindowDays, hasMoreHistoryForTarget,
                    coveredUntil, pendingRelationshipChecks, hours24, accessPolicy, dailyCacheStatus, status);
        }

        @com.fasterxml.jackson.annotation.JsonCreator
        public MultiPeriodDashboardBundle {
            // 0 表示尚无完整窗口的证据；旧数据缺失该字段也保持未知，不能补成完整 30 天。
            coveredWindowDays = Math.max(0, coveredWindowDays);
        }

        public MultiPeriodDashboardBundle(
                CommunityDashboardReport month, CommunityDashboardReport week, CommunityDashboardReport day,
                int coveredWindowDays, boolean hasMoreHistoryForTarget, Instant coveredUntil,
                int pendingRelationshipChecks
        ) {
            this(month, week, day, coveredWindowDays, hasMoreHistoryForTarget, coveredUntil,
                    pendingRelationshipChecks, null, null, null, null);
        }

        public MultiPeriodDashboardBundle(
                CommunityDashboardReport month, CommunityDashboardReport week, CommunityDashboardReport day,
                int coveredWindowDays, boolean hasMoreHistoryForTarget, Instant coveredUntil
        ) {
            this(month, week, day, coveredWindowDays, hasMoreHistoryForTarget, coveredUntil,
                    0, null, null, null, null);
        }

        public MultiPeriodDashboardBundle(
                CommunityDashboardReport month,
                CommunityDashboardReport week,
                CommunityDashboardReport day
        ) {
            this(month, week, day, 0, false, null, 0, null, null, null, null);
        }
    }

    public record ServerCapabilities(
            boolean oauthConfigured,
            boolean requireLoginSelfOnly,
            long cacheTtlSeconds,
            String timezone,
            boolean freePublicDataEnabled
    ) {
        public ServerCapabilities(boolean oauthConfigured, boolean requireLoginSelfOnly,
                long cacheTtlSeconds, String timezone) {
            this(oauthConfigured, requireLoginSelfOnly, cacheTtlSeconds, timezone, false);
        }
    }

    public record PresetAccount(
            String username,
            String displayName,
            String roleTag
    ) {
    }

    public record AuthenticatedXUser(
            String id,
            String username,
            String displayName,
            String avatarUrl,
            boolean verified,
            Instant loginAt
    ) implements java.io.Serializable {
        private static final long serialVersionUID = 1L;
    }

    public record AuthStatusResponse(
            boolean oauthConfigured,
            String suggestedCallbackUrl,
            boolean loggedIn,
            AuthenticatedXUser user,
            boolean writeAuthorized,
            boolean mediaWriteAuthorized,
            boolean offlineRefreshable,
            boolean ownerAllPermissions,
            boolean publishAuthExpired,
            boolean publishAuthRequired,
            String publishAuthNotice
    ) {
        public AuthStatusResponse(
                boolean oauthConfigured,
                String suggestedCallbackUrl,
                boolean loggedIn,
                AuthenticatedXUser user,
                boolean writeAuthorized,
                boolean mediaWriteAuthorized,
                boolean offlineRefreshable,
                boolean ownerAllPermissions
        ) {
            this(oauthConfigured, suggestedCallbackUrl, loggedIn, user, writeAuthorized, mediaWriteAuthorized,
                    offlineRefreshable, ownerAllPermissions, false, false, "");
        }

        public AuthStatusResponse(
                boolean oauthConfigured,
                String suggestedCallbackUrl,
                boolean loggedIn,
                AuthenticatedXUser user,
                boolean writeAuthorized,
                boolean mediaWriteAuthorized,
                boolean offlineRefreshable
        ) {
            this(oauthConfigured, suggestedCallbackUrl, loggedIn, user, writeAuthorized, mediaWriteAuthorized, offlineRefreshable, false, false, false, "");
        }

        public AuthStatusResponse(
                boolean oauthConfigured,
                String suggestedCallbackUrl,
                boolean loggedIn,
                AuthenticatedXUser user,
                boolean writeAuthorized,
                boolean mediaWriteAuthorized
        ) {
            this(oauthConfigured, suggestedCallbackUrl, loggedIn, user, writeAuthorized, mediaWriteAuthorized, false, false, false, false, "");
        }

        public AuthStatusResponse(
                boolean oauthConfigured,
                String suggestedCallbackUrl,
                boolean loggedIn,
                AuthenticatedXUser user
        ) {
            this(oauthConfigured, suggestedCallbackUrl, loggedIn, user, false, false, false, false, false, false, "");
        }
    }

    public record UsageCheckinResponse(
            String username,
            int usageCount,
            boolean shouldShowAuthorModal,
            String modalReasonCode,
            String modalBadgeText,
            String modalTitle,
            String modalMessage,
            boolean followingAuthor,
            boolean selfIsAuthor,
            RawSnapshotModels.XUserSummary authorProfile,
            String authorProfileUrl,
            String authorFollowIntentUrl
    ) {
    }
}
