package com.xops.hub.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xops.hub.config.XOpsProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Public read adapter. It never receives or sends a paid API key. */
public final class FxTwitterClient {
    private static final Logger log = LoggerFactory.getLogger(FxTwitterClient.class);
    // Spend at most one concurrent wave on missing parents, leaving time for the verified fallback.
    private static final int MAX_THREAD_LOOKUPS_PER_PAGE = 4;
    private static final long THREAD_LOOKUP_BUDGET_MS = 1500;
    private static final long SEARCH_UNAVAILABLE_COOLDOWN_MS = Duration.ofMinutes(30).toMillis();
    private static final long MAX_CIRCUIT_COOLDOWN_MS = Duration.ofMinutes(360).toMillis();
    private static final long SEARCH_HTTP_TIMEOUT_MS = 4500L;
    public static final int MAX_INLINE_IDEMPOTENT_RETRIES = 2;
    private static final long MIN_INLINE_RETRY_BUDGET_MS = 900L;
    private static final String CURSOR_PREFIX = "fx:";
    private static final String FILTERED_REPLIES_CURSOR = "fx:replies:";
    private static final Pattern TWEET_ID = Pattern.compile("[0-9]{2,20}");
    private static final Pattern USER_ID = Pattern.compile("[0-9]{1,20}");
    private static final Pattern HANDLE = Pattern.compile("[A-Za-z0-9_]{1,15}");
    private static final String USER_AGENT = "x-community-hub/1.0 (+https://github.com/litany-lty/x-community-hub)";
    private final XOpsProperties properties;
    private final ObjectMapper mapper;
    private final SharedApiExecutor executor;
    private final HttpClient httpClient;
    private final boolean publicSearchShutdown;
    private final ConcurrentHashMap<String, CompletableFuture<Fetched>> inFlightGets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> handleToUserId = new ConcurrentHashMap<>();
    private volatile boolean preferCachedIdSelectorOnLoopback = false;
    private volatile long searchDisabledUntilEpochMs = 0L;
    private Object recoveryProbe;
    private int searchOutageStreak = 0;
    private final java.util.concurrent.atomic.AtomicInteger consecutiveSearchFailures =
            new java.util.concurrent.atomic.AtomicInteger();
    private volatile long timelineDisabledUntilEpochMs = 0L;
    private Object timelineRecoveryProbe;
    private int timelineOutageStreak = 0;
    private int slowTimelineAttempts = 0;
    private final java.util.concurrent.atomic.AtomicInteger consecutiveTimelineOutage404s =
            new java.util.concurrent.atomic.AtomicInteger();

    public FxTwitterClient(XOpsProperties properties, ObjectMapper mapper, SharedApiExecutor executor) {
        this.properties = properties;
        this.mapper = mapper;
        this.executor = executor;
        // FxEmbed has withdrawn /2/search. Start on the working endpoints and allow a
        // single recovery probe after backoff. Custom deployments may still offer search.
        this.publicSearchShutdown = properties.isFxtwitterEnabled() && !properties.hasTwitterApiIoKey()
                && "https://api.fxtwitter.com/2".equalsIgnoreCase(
                        String.valueOf(properties.getFxtwitterBaseUrl()).replaceAll("/+$", ""));
        if (publicSearchShutdown) {
            searchDisabledUntilEpochMs = System.currentTimeMillis() + MAX_CIRCUIT_COOLDOWN_MS;
            log.info("x_search state=paused reason=public_endpoint_withdrawn probe_after_ms={}", MAX_CIRCUIT_COOLDOWN_MS);
        }
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    void rememberUserId(String handle, String userId) {
        if (handle == null || userId == null) return;
        String cleanHandle = handle.replaceFirst("^@+", "").trim();
        String cleanId = userId.trim();
        if (!HANDLE.matcher(cleanHandle).matches() || !USER_ID.matcher(cleanId).matches()) return;
        if (handleToUserId.size() >= 4096) handleToUserId.clear();
        handleToUserId.put(cleanHandle.toLowerCase(Locale.ROOT), cleanId);
    }

    void setPreferCachedIdSelectorOnLoopback(boolean enabled) {
        this.preferCachedIdSelectorOnLoopback = enabled;
    }

    private String resolveGraphOrTimelineSelector(String selector) {
        if (selector == null || selector.regionMatches(true, 0, "id:", 0, 3)) return selector;
        String base = properties.getFxtwitterBaseUrl();
        if (!preferCachedIdSelectorOnLoopback && base != null && isLoopbackBaseUrl(base.replaceAll("/+$", ""))) {
            return selector;
        }
        String cachedId = handleToUserId.get(selector.toLowerCase(Locale.ROOT));
        return cachedId != null ? "id:" + cachedId : selector;
    }

    public boolean supports(String paidUrl) {
        if (!properties.isFxtwitterEnabled()) return false;
        try {
            Route route = route(paidUrl);
            return switch (route.path()) {
                case "/twitter/user/info" -> validProfileSelector(route.query().get("userName"));
                case "/twitter/user/followings", "/twitter/user/followers" ->
                        validProfileSelector(route.query().get("userName"))
                        && (route.query().getOrDefault("cursor", "").isEmpty()
                            || route.query().get("cursor").startsWith(CURSOR_PREFIX));
                case "/twitter/user/last_tweets" -> !isTimelineCircuitOpen()
                        && validProfileSelector(route.query().get("userName"))
                        && (route.query().getOrDefault("cursor", "").isEmpty()
                            || route.query().get("cursor").startsWith(CURSOR_PREFIX));
                case "/twitter/user/mentions" -> !isSearchCircuitOpen()
                        && HANDLE.matcher(route.query().getOrDefault("userName", "")).matches()
                        && (route.query().getOrDefault("cursor", "").isEmpty()
                            || route.query().get("cursor").startsWith(CURSOR_PREFIX));
                case "/twitter/tweet/advanced_search" -> !isSearchCircuitOpen()
                        && "Latest".equalsIgnoreCase(route.query().get("queryType"))
                        && route.query().getOrDefault("query", "").length() > 0
                        && route.query().get("query").length() <= 512
                        && (route.query().getOrDefault("cursor", "").isEmpty()
                            || route.query().get("cursor").startsWith(CURSOR_PREFIX));
                case "/twitter/tweets" -> !tweetIds(route.query().get("tweet_ids")).isEmpty();
                case "/twitter/tweet/replies" -> TWEET_ID.matcher(route.query().getOrDefault("tweetId", "")).matches()
                        && (route.query().getOrDefault("cursor", "").isEmpty()
                            || route.query().get("cursor").startsWith(CURSOR_PREFIX));
                case "/twitter/article" -> TWEET_ID.matcher(route.query().getOrDefault("tweet_id", "")).matches();
                default -> false;
            };
        } catch (RuntimeException ex) {
            return false;
        }
    }

    public CompletableFuture<JsonNode> fetchAsync(String paidUrl, Instant deadline, AtomicBoolean requestStarted) {
        return fetchAsync(paidUrl, deadline, requestStarted, SearchReplyRoots.empty());
    }

    CompletableFuture<JsonNode> fetchAsync(String paidUrl, Instant deadline, AtomicBoolean requestStarted,
                                         SearchReplyRoots searchRoots) {
        if (!supports(paidUrl)) return CompletableFuture.failedFuture(invalid("不支持此公开数据请求"));
        Route route = route(paidUrl);
        return switch (route.path()) {
            case "/twitter/user/info" -> {
                String selector = route.query().get("userName");
                String knownId = handleToUserId.get(selector.toLowerCase(Locale.ROOT));
                String byId = knownId == null ? null : "/profile/" + encode("id:" + knownId);
                yield mapCancellable(request("/profile/" + encode(selector), deadline, requestStarted, null, byId), fetched -> {
                    JsonNode raw = fetched.body().path("user");
                    ObjectNode user = user(raw);
                    if (!matchesProfileSelector(raw, selector)
                            || (fetched.usedAlternate() && !raw.path("id").asText().equals(knownId))) {
                        throw invalid("公开账号身份与请求不一致");
                    }
                    rememberUserId(user.path("userName").asText(""), user.path("id").asText(""));
                    ObjectNode out = envelope();
                    out.set("data", user);
                    return out;
                });
            }
            case "/twitter/user/followings", "/twitter/user/followers" -> {
                String selector = route.query().get("userName");
                String effectiveSelector = resolveGraphOrTimelineSelector(selector);
                String cursor = route.query().getOrDefault("cursor", "");
                if (cursor.equals(CURSOR_PREFIX)) yield CompletableFuture.failedFuture(invalid("公开数据分页游标无效"));
                String rawCursor = cursor.isEmpty() ? "" : cursor.substring(CURSOR_PREFIX.length());
                boolean followings = "/twitter/user/followings".equals(route.path());
                String direction = followings ? "following" : "followers";
                String primaryKey = followings ? "followings" : "followers";
                String path = "/profile/" + encode(effectiveSelector) + "/" + direction + "?count=100"
                        + (rawCursor.isEmpty() ? "" : "&cursor=" + encode(rawCursor));
                yield mapCancellable(request(path, deadline, requestStarted, null),
                        fetched -> graphPage(fetched, primaryKey, rawCursor));
            }
            case "/twitter/user/last_tweets" -> {
                String selector = route.query().get("userName");
                String effectiveSelector = resolveGraphOrTimelineSelector(selector);
                boolean includeReplies = "true".equalsIgnoreCase(route.query().get("includeReplies"));
                String cursor = route.query().getOrDefault("cursor", "");
                // The replies feed has its own cursor space, even when returning only original posts.
                boolean filteredReplies = cursor.startsWith(FILTERED_REPLIES_CURSOR);
                String prefix = filteredReplies ? FILTERED_REPLIES_CURSOR : CURSOR_PREFIX;
                if (cursor.equals(prefix) || (includeReplies && filteredReplies)) {
                    yield CompletableFuture.failedFuture(invalid("公开数据分页游标无效"));
                }
                String path = "/profile/" + encode(effectiveSelector) + "/statuses?count=20&groupthreads=false"
                        + (includeReplies || filteredReplies ? "&with_replies=true" : "")
                        + (cursor.isEmpty() ? "" : "&cursor=" + encode(cursor.substring(prefix.length())));
                String alternate = null;
                if (cursor.isEmpty() && !includeReplies) {
                    alternate = path + "&with_replies=true";
                } else if (cursor.isEmpty() && !selector.equals(effectiveSelector) && HANDLE.matcher(selector).matches()) {
                    // The same with-replies feed by handle can be healthy when the ID route stalls.
                    // statuses() still checks the stable ID on every returned post.
                    alternate = "/profile/" + encode(selector) + "/statuses?count=20&groupthreads=false&with_replies=true";
                }
                yield TwitterApiIoProvider.handleComposeCancellable(request(path, deadline, requestStarted, null, alternate), (fetched, error) -> {
                    if (error != null) return CompletableFuture.failedFuture(error);
                    if (includeReplies && fetched.usedAlternate()) {
                        boolean verified = false;
                        for (JsonNode row : fetched.body().path("results")) {
                            if (row.hasNonNull("reposted_by") || !"status".equals(row.path("type").asText())) continue;
                            if (!matchesProfileSelector(row.path("author"), selector)) continue;
                            if (!matchesProfileSelector(row.path("author"), effectiveSelector)) {
                                throw invalid("备用时间线账号 ID 与已绑定账号不一致");
                            }
                            verified = true;
                        }
                        if (!verified) throw invalid("备用时间线缺少账号归属证据");
                    }
                    return statuses(fetched, effectiveSelector, includeReplies, cursor, searchRoots, deadline);
                });
            }
            case "/twitter/user/mentions" -> {
                String handle = route.query().get("userName");
                String cursor = route.query().getOrDefault("cursor", "");
                if (cursor.equals(CURSOR_PREFIX)) yield CompletableFuture.failedFuture(invalid("公开数据分页游标无效"));
                String query = "(to:" + handle + " OR @" + handle + ") -from:" + handle;
                String path = "/search?q=" + encode(query) + "&feed=latest&count=30"
                        + (cursor.isEmpty() ? "" : "&cursor=" + encode(cursor.substring(CURSOR_PREFIX.length())));
                yield TwitterApiIoProvider.handleComposeCancellable(request(path, deadline, requestStarted, null), (fetched, error) -> {
                    if (error != null) return CompletableFuture.failedFuture(error);
                    return search(fetched, query, cursor, searchRoots, deadline, false);
                });
            }
            case "/twitter/tweet/advanced_search" -> {
                String query = route.query().get("query");
                String cursor = route.query().getOrDefault("cursor", "");
                if (cursor.equals(CURSOR_PREFIX)) yield CompletableFuture.failedFuture(invalid("公开数据分页游标无效"));
                String path = "/search?q=" + encode(query) + "&feed=latest&count=30"
                        + (cursor.isEmpty() ? "" : "&cursor=" + encode(cursor.substring(CURSOR_PREFIX.length())));
                yield TwitterApiIoProvider.handleComposeCancellable(request(path, deadline, requestStarted, null), (fetched, error) -> {
                    if (error != null) return CompletableFuture.failedFuture(error);
                    return search(fetched, query, cursor, searchRoots, deadline, true);
                });
            }
            case "/twitter/tweets" -> metrics(tweetIds(route.query().get("tweet_ids")), deadline, requestStarted);
            case "/twitter/tweet/replies" -> {
                String id = route.query().get("tweetId");
                String cursor = route.query().getOrDefault("cursor", "");
                if (cursor.equals(CURSOR_PREFIX)) yield CompletableFuture.failedFuture(invalid("公开数据分页游标无效"));
                String path = "/conversation/" + id + "?rankingMode=Recency"
                        + (cursor.isEmpty() ? "" : "&cursor=" + encode(cursor.substring(CURSOR_PREFIX.length())));
                yield mapCancellable(request(path, deadline, requestStarted, null),
                        fetched -> conversationReplies(id, fetched, cursor, searchRoots));
            }
            case "/twitter/article" -> {
                String id = route.query().get("tweet_id");
                yield mapCancellable(request("/status/" + id, deadline, requestStarted, null), fetched -> {
                    JsonNode rawStatus = fetched.body().path("status");
                    if (!rawStatus.isObject() || !id.equals(rawStatus.path("id").asText())) {
                        throw invalid("公开长文推文 ID 与请求不一致");
                    }
                    JsonNode article = rawStatus.get("article");
                    if (article == null || !article.isObject()) {
                        throw invalid("公开数据未包含长文结构");
                    }
                    ObjectNode out = envelope();
                    out.set("article", article.deepCopy());
                    if (extractHasNoBody(article)) {
                        throw invalid("公开长文仅包含摘要预览");
                    }
                    return out;
                });
            }
            default -> CompletableFuture.failedFuture(invalid("不支持此公开数据请求"));
        };
    }

    private CompletableFuture<Fetched> request(String path, Instant deadline, AtomicBoolean requestStarted, Runnable onStarted) {
        return request(path, deadline, requestStarted, onStarted, null);
    }

    private CompletableFuture<Fetched> request(String path, Instant deadline, AtomicBoolean requestStarted,
                                               Runnable onStarted, String alternatePath) {
        long remaining = deadline == null ? 0 : Duration.between(Instant.now(), deadline).toMillis();
        if (remaining <= 0) return CompletableFuture.failedFuture(invalid("公开数据请求已超过本轮时限"));
        String base = properties.getFxtwitterBaseUrl().replaceAll("/+$", "");
        String canonicalGetKey = base + path + (alternatePath == null ? "" : "\n" + alternatePath);
        if (onStarted == null) {
            CompletableFuture<Fetched> existing = inFlightGets.get(canonicalGetKey);
            if (existing != null && !existing.isDone()) {
                if (requestStarted != null) requestStarted.set(true);
                CompletableFuture<Fetched> follower = new CompletableFuture<>();
                existing.whenComplete((val, err) -> {
                    if (err != null) follower.completeExceptionally(err);
                    else follower.complete(val);
                });
                return follower.orTimeout(remaining, TimeUnit.MILLISECONDS);
            }
        }
        boolean searchPath = path.startsWith("/search?");
        boolean statusesPathOuter = path.startsWith("/profile/") && path.contains("/statuses");
        Object searchAttempt = searchPath ? new Object() : null;
        Object timelineAttempt = statusesPathOuter ? new Object() : null;
        CompletableFuture<Fetched> future = executor.submitAsync(() -> {
            boolean statusesPath = path.startsWith("/profile/") && path.contains("/statuses");
            boolean graphPath = path.startsWith("/profile/")
                    && (path.contains("/followers") || path.contains("/following"));
            boolean profilePath = !statusesPath && !graphPath && path.startsWith("/profile/");
            boolean loopbackBase = isLoopbackBaseUrl(base);
            boolean conversation = path.startsWith("/conversation/");
            long requestCapMs = searchPath && !loopbackBase ? SEARCH_HTTP_TIMEOUT_MS : 10_000L;
            if (!loopbackBase && (conversation || (statusesPath && alternatePath != null))) {
                requestCapMs = 4_500L;
            }
            boolean startedMarked = false;
            boolean useAlternate = false;
            XDataProviderException lastFailure = null;

            int retries = (conversation || statusesPath) && !loopbackBase ? 1 : MAX_INLINE_IDEMPOTENT_RETRIES;
            for (int attempt = 0; attempt <= retries; attempt++) {
                long timeLeft = Duration.between(Instant.now(), deadline).toMillis();
                if (timeLeft <= 0 || Thread.currentThread().isInterrupted()) {
                    if (lastFailure != null) throw lastFailure;
                    throw invalid("公开数据请求已超过本轮时限");
                }
                if (attempt > 0) {
                    if (timeLeft < MIN_INLINE_RETRY_BUDGET_MS) {
                        throw lastFailure;
                    }
                    long backoffMs = loopbackBase ? 25L : Math.min(200L * attempt, Math.max(25L, timeLeft / 5L));
                    try {
                        Thread.sleep(backoffMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new XDataProviderException(503, "公开数据读取已中断");
                    }
                    timeLeft = Duration.between(Instant.now(), deadline).toMillis();
                    if (timeLeft <= 0) throw lastFailure;
                }

                // Another search/timeline may have opened the circuit while this request was queued or backing off.
                if (searchPath) admitSearch(searchAttempt);
                if (statusesPath) admitTimeline(timelineAttempt);
                HttpRequest request = HttpRequest.newBuilder(URI.create(base + (useAlternate ? alternatePath : path)))
                        .timeout(Duration.ofMillis(Math.min(requestCapMs, timeLeft)))
                        .header("Accept", "application/json").header("User-Agent", USER_AGENT).GET().build();
                if (!startedMarked) {
                    startedMarked = true;
                    if (requestStarted != null) requestStarted.set(true);
                    if (onStarted != null) onStarted.run();
                }
                try {
                    HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    long observedAt = Instant.now().getEpochSecond();
                    int code = response.statusCode();
                    if (code != 200) {
                        if (conversation || statusesPath) {
                            log.info("x_public_read endpoint={} attempt={} http_status={} alternate={} reason=http",
                                    conversation ? "conversation" : "timeline", attempt + 1, code, useAlternate);
                        }
                        // A missing alternate route is not evidence that the original handle is gone.
                        if (profilePath && useAlternate && code == 404 && lastFailure.getStatusCode() >= 500) {
                            useAlternate = false;
                            continue;
                        }
                        boolean searchUnavailable = searchPath && isSearchUpstreamUnavailable(code, response.body(), loopbackBase);
                        if (searchUnavailable) {
                            tripSearchCircuit("HTTP " + code);
                        }
                        int failureStatus = (code == 503) ? 503
                                : (profilePath && code == 404) ? 404
                                : 502;
                        lastFailure = new XDataProviderException(failureStatus, "公开数据服务暂不可用（HTTP " + code + "）");
                        boolean transientStatuses404 = statusesPath && code == 404 && isTransientTimeline404(response.body());
                        boolean transientGraph404 = graphPath && code == 404 && isTransientTimeline404(response.body());
                        boolean retryById = profilePath && alternatePath != null && !useAlternate
                                && (code >= 500 || (code == 404 && !isTransientTimeline404(response.body())));
                        boolean transientProfile404 = profilePath && code == 404
                                && (retryById || !loopbackBase || isTransientTimeline404(response.body()));
                        boolean transientHttp = !searchUnavailable
                                && (code == 429 || code == 500 || code == 502 || code == 503 || code == 504
                                    || transientStatuses404 || transientGraph404 || transientProfile404);
                        if (transientHttp && attempt < retries && !((conversation || statusesPath) && code == 429)
                                && Duration.between(Instant.now(), deadline).toMillis() >= MIN_INLINE_RETRY_BUDGET_MS) {
                            // Switch within the existing retry budget, never on a rate limit or mid-pagination.
                            if (retryById || (statusesPath && alternatePath != null && code >= 500)) useAlternate = true;
                            continue;
                        }
                        if (transientStatuses404 && attempt >= retries) {
                            String respBody = response.body();
                            boolean explicitUnavailable = respBody != null && respBody.toLowerCase(Locale.ROOT).contains("unavailable");
                            if (!loopbackBase || explicitUnavailable) {
                                if ((loopbackBase && explicitUnavailable)
                                        || (!loopbackBase && (timelineOutageStreak > 0 || consecutiveTimelineOutage404s.incrementAndGet() >= 2))) {
                                    tripTimelineCircuit("HTTP 404");
                                }
                            }
                        }
                        throw lastFailure;
                    }
                    JsonNode json = mapper.readTree(response.body());
                    if (json == null || !json.isObject() || !json.path("code").isIntegralNumber()
                            || json.path("code").asInt() != 200) {
                        int bodyCode = json != null ? json.path("code").asInt(-1) : -1;
                        if (searchPath && (bodyCode == 503 || bodyCode == 501)) {
                            tripSearchCircuit("code " + bodyCode);
                        }
                        lastFailure = new XDataProviderException(bodyCode == 503 ? 503 : 502, "公开数据服务返回异常状态");
                        boolean transientBodyCode = !searchPath
                                && (bodyCode == 429 || bodyCode == 500 || bodyCode == 502 || bodyCode == 503 || bodyCode == 504
                                    || (profilePath && bodyCode == 404 && alternatePath != null && !useAlternate)
                                    || ((statusesPath || graphPath) && bodyCode == 404 && json != null && json.has("results")));
                        if (transientBodyCode && attempt < retries && !((conversation || statusesPath) && bodyCode == 429)
                                && Duration.between(Instant.now(), deadline).toMillis() >= MIN_INLINE_RETRY_BUDGET_MS) {
                            if (alternatePath != null && (bodyCode >= 500 || (profilePath && bodyCode == 404))) {
                                useAlternate = true;
                            }
                            continue;
                        }
                        throw lastFailure;
                    }
                    if (profilePath && useAlternate && !json.path("user").isObject()) {
                        useAlternate = false;
                        continue;
                    }
                    if (searchPath) recordSearchSuccess();
                    if (statusesPath) recordTimelineSuccess();
                    log.debug("FxTwitter {} read succeeded", path.startsWith("/profile/") ? "profile"
                            : path.startsWith("/status/") ? "status" : path.startsWith("/thread/") ? "thread" : "search");
                    return new Fetched(json, observedAt, useAlternate);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new XDataProviderException(503, "公开数据读取已中断");
                } catch (IOException ex) {
                    boolean timeout = ex instanceof java.net.http.HttpTimeoutException;
                    if (statusesPath && !loopbackBase && timeout && timeLeft >= requestCapMs) {
                        recordSlowTimeline();
                    }
                    if (conversation || statusesPath) {
                        log.info("x_public_read endpoint={} attempt={} alternate={} reason={}",
                                conversation ? "conversation" : "timeline", attempt + 1, useAlternate, ex.getClass().getSimpleName());
                    }
                    if (searchPath && !loopbackBase && consecutiveSearchFailures.incrementAndGet() >= 2) {
                        tripSearchCircuit(ex.getClass().getSimpleName());
                    }
                    lastFailure = timeout ? new XDataProviderException(504, "公开数据服务响应超时")
                            : new XDataProviderException(502, "公开数据服务响应无法读取");
                    if (attempt < retries && !(conversation && timeout)
                            && (!statusesPath || !isTimelineCircuitOpen())
                            && (!searchPath || !isSearchCircuitOpen())
                            && Duration.between(Instant.now(), deadline).toMillis() >= MIN_INLINE_RETRY_BUDGET_MS) {
                        if ((profilePath || statusesPath) && alternatePath != null) useAlternate = true;
                        continue;
                    }
                    throw lastFailure;
                }
            }
            throw lastFailure != null ? lastFailure : invalid("公开数据服务暂不可用");
        });
        if (searchPath) future.whenComplete((ignored, err) -> releaseSearchProbe(searchAttempt));
        if (statusesPathOuter) future.whenComplete((ignored, err) -> releaseTimelineProbe(timelineAttempt));
        if (onStarted == null) {
            inFlightGets.put(canonicalGetKey, future);
            future.whenComplete((ignored, err) -> inFlightGets.remove(canonicalGetKey, future));
        }
        // Completing the executor future also cancels/removes its queued or running task.
        return future.orTimeout(remaining, TimeUnit.MILLISECONDS);
    }

    boolean isSearchCircuitOpen() {
        return searchCircuitRemainingMs() > 0L;
    }

    boolean publicSearchPaused() {
        return publicSearchShutdown && isSearchCircuitOpen();
    }

    long searchCircuitRemainingMs() {
        long until = searchDisabledUntilEpochMs;
        if (until <= 0L) return 0L;
        long rem = until - System.currentTimeMillis();
        return Math.max(0L, rem);
    }

    boolean isTimelineCircuitOpen() {
        return timelineCircuitRemainingMs() > 0L;
    }

    long timelineCircuitRemainingMs() {
        long until = timelineDisabledUntilEpochMs;
        if (until <= 0L) return 0L;
        long rem = until - System.currentTimeMillis();
        return Math.max(0L, rem);
    }

    private synchronized void admitSearch(Object attempt) {
        if (isSearchCircuitOpen() || (recoveryProbe != null && recoveryProbe != attempt)) {
            throw new XDataProviderException(503, "免费公开搜索暂不可用，已保留当前进度");
        }
        // Once the cooldown expires only the first request tests recovery. Healthy searches remain concurrent.
        if (searchDisabledUntilEpochMs != 0L) recoveryProbe = attempt;
    }

    private synchronized void releaseSearchProbe(Object attempt) {
        if (recoveryProbe == attempt) recoveryProbe = null;
    }

    private synchronized void admitTimeline(Object attempt) {
        if (isTimelineCircuitOpen() || (timelineRecoveryProbe != null && timelineRecoveryProbe != attempt)) {
            throw new XDataProviderException(503, "免费公开时间线暂不可用，已保留当前进度");
        }
        if (timelineDisabledUntilEpochMs != 0L) timelineRecoveryProbe = attempt;
    }

    private synchronized void releaseTimelineProbe(Object attempt) {
        if (timelineRecoveryProbe == attempt) timelineRecoveryProbe = null;
    }

    private synchronized void resetSearchCircuit() {
        recoveryProbe = null;
        consecutiveSearchFailures.set(0);
        searchOutageStreak = 0;
        searchDisabledUntilEpochMs = 0L;
    }

    private synchronized void resetTimelineCircuit() {
        timelineRecoveryProbe = null;
        slowTimelineAttempts = 0;
        consecutiveTimelineOutage404s.set(0);
        timelineOutageStreak = 0;
        timelineDisabledUntilEpochMs = 0L;
    }

    /** A user refresh can retry transient failures, but cannot restore a withdrawn public endpoint. */
    public synchronized void resetCircuitForActiveSync() {
        if (!publicSearchShutdown) resetSearchCircuit();
        resetTimelineCircuit();
    }

    private synchronized void recordSearchSuccess() {
        // A response already in flight must not undo a more recent outage.
        if (!isSearchCircuitOpen()) resetSearchCircuit();
    }

    private synchronized void recordTimelineSuccess() {
        if (!isTimelineCircuitOpen()) resetTimelineCircuit();
    }

    // This is a short pause for a stalled network path, independent of the longer
    // unavailable-feed backoff. A caller running out of time is not an upstream outage.
    private synchronized void recordSlowTimeline() {
        if (isTimelineCircuitOpen() || ++slowTimelineAttempts < 3) return;
        slowTimelineAttempts = 0;
        timelineDisabledUntilEpochMs = System.currentTimeMillis() + 60_000;
        log.info("x_public_read endpoint=timeline state=paused reason=consecutive_timeouts probe_after_ms=60000");
    }

    private synchronized void tripSearchCircuit(String reason) {
        long now = System.currentTimeMillis();
        if (searchDisabledUntilEpochMs > now) return;
        long cooldownMs = publicSearchShutdown ? MAX_CIRCUIT_COOLDOWN_MS
                : Math.min(MAX_CIRCUIT_COOLDOWN_MS, SEARCH_UNAVAILABLE_COOLDOWN_MS << Math.min(searchOutageStreak, 4));
        searchOutageStreak++;
        consecutiveSearchFailures.set(0);
        searchDisabledUntilEpochMs = now + cooldownMs;
        log.warn("FxTwitter /search unavailable ({}); bypassing free search for {}m", reason, cooldownMs / 60_000L);
    }

    private synchronized void tripTimelineCircuit(String reason) {
        long now = System.currentTimeMillis();
        if (timelineDisabledUntilEpochMs > now) return;
        long cooldownMs = Math.min(MAX_CIRCUIT_COOLDOWN_MS, SEARCH_UNAVAILABLE_COOLDOWN_MS << Math.min(timelineOutageStreak, 4));
        timelineOutageStreak++;
        consecutiveTimelineOutage404s.set(0);
        timelineDisabledUntilEpochMs = now + cooldownMs;
        log.warn("FxTwitter /statuses unavailable ({}); bypassing free timeline for {}m", reason, cooldownMs / 60_000L);
    }

    private static boolean isSearchUpstreamUnavailable(int statusCode, String body, boolean loopbackBase) {
        if (statusCode != 503 && statusCode != 501) {
            return false;
        }
        if (!loopbackBase) {
            return true;
        }
        return body != null && body.toLowerCase(Locale.ROOT).contains("unavailable");
    }

    private static boolean isTransientTimeline404(String body) {
        return body != null && body.contains("\"results\"");
    }

    private static boolean isLoopbackBaseUrl(String base) {
        try {
            String host = URI.create(base).getHost();
            return "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private CompletableFuture<JsonNode> statuses(Fetched fetched, String selector, boolean includeReplies,
                                                 String requestedCursor, SearchReplyRoots roots, Instant deadline) {
        String prefix = (!includeReplies && fetched.usedAlternate()) || requestedCursor.startsWith(FILTERED_REPLIES_CURSOR)
                ? FILTERED_REPLIES_CURSOR : CURSOR_PREFIX;
        JsonNode rows = fetched.body().get("results");
        JsonNode cursors = fetched.body().get("cursor");
        if (rows == null || !rows.isArray() || cursors == null || !cursors.isObject()
                || !cursors.has("bottom") || (!cursors.path("bottom").isNull() && !cursors.path("bottom").isTextual())) {
            throw invalid("公开时间线分页结构不完整");
        }
        String bottom = cursors.path("bottom").asText("");
        if ((!bottom.isEmpty() && bottom.isBlank()) || (rows.isEmpty() && !bottom.isEmpty())
                || (!bottom.isEmpty() && (prefix + bottom).equals(requestedCursor))) {
            throw invalid("公开时间线分页没有取得进展");
        }
        ObjectNode out = envelope();
        ArrayNode tweets = out.putArray("tweets");
        ArrayNode contextTweets = mapper.createArrayNode();
        SearchReplyRoots.Page page = roots.new Page();
        List<Long> ownTimestamps = new ArrayList<>();
        for (JsonNode raw : rows) {
            if (raw == null || !raw.isObject() || !"status".equals(raw.path("type").asText())) continue;
            if (raw.hasNonNull("reposted_by")) {
                // Retweets carry the original tweet's creation timestamp; skip so timeline coverage bounds stay monotonic.
                continue;
            }
            if (!matchesProfileSelector(raw.path("author"), selector)) {
                if (includeReplies) {
                    try {
                        ObjectNode contextTweet = tweet(raw, null, fetched.observedAt());
                        page.add(SearchReplyRoots.Post.fromNormalized(contextTweet, raw.path("created_timestamp").asLong()));
                        contextTweets.add(contextTweet);
                    } catch (XDataProviderException ignored) {
                        // Conversation context items from other authors are optional root hints.
                    }
                }
                continue;
            }
            ObjectNode normalized = tweet(raw, null, fetched.observedAt());
            if (!includeReplies && normalized.path("isReply").asBoolean(false)) {
                String replyTo = normalized.path("inReplyToUsername").asText("");
                String selfHandle = normalized.path("author").path("userName").asText("");
                if (!replyTo.equalsIgnoreCase(selfHandle)) continue;
            }
            if (raw.path("is_pinned").asBoolean(false) || raw.path("pinned").asBoolean(false)) {
                normalized.put("isPinned", true);
            }
            long ts = raw.path("created_timestamp").asLong();
            page.add(SearchReplyRoots.Post.fromNormalized(normalized, ts));
            tweets.add(normalized);
            ownTimestamps.add(ts);
        }
        if (requestedCursor.isEmpty() && tweets.size() >= 2 && ownTimestamps.size() >= 2
                && ownTimestamps.get(0) < ownTimestamps.get(1)) {
            ((ObjectNode) tweets.get(0)).put("isPinned", true);
        }
        out.put("has_next_page", !bottom.isEmpty());
        out.put("next_cursor", bottom.isEmpty() ? "" : prefix + bottom);
        if (!contextTweets.isEmpty()) {
            out.set("__context_tweets", contextTweets);
        }
        Set<String> missing = page.fill(tweets);
        page.fill(contextTweets);
        if (missing.isEmpty()) return CompletableFuture.completedFuture(out);
        Set<String> fetchParents = new LinkedHashSet<>();
        for (String id : missing) {
            List<SearchReplyRoots.Post> cached = roots.thread(id);
            if (cached == null) {
                if (fetchParents.size() < MAX_THREAD_LOOKUPS_PER_PAGE) fetchParents.add(id);
            } else {
                cached.forEach(page::add);
            }
        }
        missing = page.fill(tweets);
        page.fill(contextTweets);
        if (missing.isEmpty() || fetchParents.isEmpty() || deadline == null) {
            return CompletableFuture.completedFuture(out);
        }
        long availableMs = Duration.between(Instant.now(), deadline).toMillis();
        if (availableMs <= 200) return CompletableFuture.completedFuture(out);
        Instant threadDeadline = Instant.now().plusMillis(Math.min(THREAD_LOOKUP_BUDGET_MS, availableMs));
        List<CompletableFuture<Void>> lookups = new ArrayList<>();
        for (String id : fetchParents) {
            List<ObjectNode> context = new ArrayList<>();
            var lookup = request("/thread/" + id, threadDeadline, null, null)
                    .thenApply(fetchedThread -> threadAncestors(id, fetchedThread, context))
                    .handle((chain, err) -> {
                        List<SearchReplyRoots.Post> resolved = err == null && chain != null ? chain : List.of();
                        roots.rememberThread(id, resolved);
                        synchronized (page) {
                            resolved.forEach(page::add);
                            if (!resolved.isEmpty()) context.forEach(contextTweets::add);
                        }
                        return (Void) null;
                    });
            lookups.add(lookup);
        }
        return mapCancellable(CompletableFuture.allOf(lookups.toArray(CompletableFuture[]::new)), unused -> {
            page.fill(tweets);
            page.fill(contextTweets);
            if (!contextTweets.isEmpty()) out.set("__context_tweets", contextTweets);
            return out;
        });
    }

    private ObjectNode conversationReplies(String expectedId, Fetched fetched, String requestedCursor, SearchReplyRoots roots) {
        JsonNode rows = fetched.body().get("replies");
        if (rows == null || !rows.isArray()) {
            throw invalid("公开对话回复结构不完整");
        }
        JsonNode focal = fetched.body().path("status");
        if (focal.isObject() && validId(focal.get("id"), TWEET_ID) && !expectedId.equals(focal.path("id").asText())) {
            throw invalid("公开对话焦点推文 ID 与请求不一致");
        }
        SearchReplyRoots.Page page = roots.new Page();
        String rootConversationId = "";
        if (fetched.body().path("thread").isArray()) {
            for (JsonNode ancestor : fetched.body().path("thread")) {
                if (ancestor == null || !ancestor.isObject() || !"status".equals(ancestor.path("type").asText())) continue;
                try {
                    ObjectNode normalizedAncestor = tweet(ancestor, null, fetched.observedAt());
                    page.add(SearchReplyRoots.Post.fromNormalized(normalizedAncestor, ancestor.path("created_timestamp").asLong()));
                    JsonNode rep = ancestor.path("replying_to");
                    if (rootConversationId.isEmpty() && (rep.isNull() || rep.isMissingNode())) {
                        rootConversationId = normalizedAncestor.path("id").asText("");
                    }
                } catch (XDataProviderException ignored) {
                }
            }
        }
        if (focal.isObject() && "status".equals(focal.path("type").asText())) {
            try {
                ObjectNode normalizedFocal = tweet(focal, expectedId, fetched.observedAt());
                page.add(SearchReplyRoots.Post.fromNormalized(normalizedFocal, focal.path("created_timestamp").asLong()));
                JsonNode rep = focal.path("replying_to");
                if (rootConversationId.isEmpty() && (rep.isNull() || rep.isMissingNode())) {
                    rootConversationId = expectedId;
                }
            } catch (XDataProviderException ignored) {
            }
        }
        ObjectNode out = envelope();
        ArrayNode tweets = out.putArray("tweets");
        List<JsonNode> flatReplies = new ArrayList<>();
        for (JsonNode entry : rows) {
            if (entry == null) continue;
            if (entry.isObject()) {
                flatReplies.add(entry);
            } else if (entry.isArray()) {
                for (JsonNode sub : entry) {
                    if (sub != null && sub.isObject()) flatReplies.add(sub);
                }
            }
        }
        Set<String> seenIds = new LinkedHashSet<>();
        for (JsonNode raw : flatReplies) {
            if (!"status".equals(raw.path("type").asText()) || raw.hasNonNull("reposted_by")) continue;
            try {
                ObjectNode normalized = tweet(raw, null, fetched.observedAt());
                String id = normalized.path("id").asText("");
                if (id.isEmpty() || !seenIds.add(id)) continue;
                if (!rootConversationId.isEmpty() && normalized.path("conversationId").asText("").isEmpty()) {
                    normalized.put("conversationId", rootConversationId);
                }
                page.add(SearchReplyRoots.Post.fromNormalized(normalized, raw.path("created_timestamp").asLong()));
                tweets.add(normalized);
            } catch (XDataProviderException ignored) {
            }
        }
        page.fill(tweets);
        JsonNode cursors = fetched.body().get("cursor");
        String bottom = (cursors != null && cursors.isObject() && cursors.path("bottom").isTextual())
                ? cursors.path("bottom").asText("") : "";
        boolean hasNext = !bottom.isEmpty() && !bottom.isBlank() && !tweets.isEmpty()
                && !(CURSOR_PREFIX + bottom).equals(requestedCursor);
        out.put("has_next_page", hasNext);
        out.put("next_cursor", hasNext ? CURSOR_PREFIX + bottom : "");
        return out;
    }

    private static boolean matchesProfileSelector(JsonNode rawUser, String selector) {
        if (rawUser == null || !rawUser.isObject() || selector == null) return false;
        return selector.regionMatches(true, 0, "id:", 0, 3)
                ? rawUser.path("id").asText("").equals(selector.substring(3))
                : rawUser.path("screen_name").asText("").equalsIgnoreCase(selector);
    }

    private static boolean extractHasNoBody(JsonNode article) {
        for (String field : List.of("contents", "content", "articleContent", "blocks")) {
            JsonNode body = article.path(field);
            if (body.isObject() || (body.isArray() && !body.isEmpty()) || (body.isTextual() && !body.asText().isBlank())) {
                return false;
            }
        }
        return true;
    }

    private CompletableFuture<JsonNode> search(Fetched fetched, String query, String requestedCursor,
                                               SearchReplyRoots roots, Instant deadline) {
        return search(fetched, query, requestedCursor, roots, deadline, true);
    }

    private CompletableFuture<JsonNode> search(Fetched fetched, String query, String requestedCursor,
                                               SearchReplyRoots roots, Instant deadline,
                                               boolean resolveConversationRoots) {
        JsonNode rows = fetched.body().get("results");
        JsonNode cursors = fetched.body().get("cursor");
        if (rows == null || !rows.isArray() || cursors == null || !cursors.isObject()
                || !cursors.has("bottom") || (!cursors.path("bottom").isNull() && !cursors.path("bottom").isTextual())) {
            throw invalid("公开搜索分页结构不完整");
        }
        String bottom = cursors.path("bottom").asText("");
        if ((!bottom.isEmpty() && bottom.isBlank()) || (rows.isEmpty() && !bottom.isEmpty())
                || (!bottom.isEmpty() && (CURSOR_PREFIX + bottom).equals(requestedCursor))) {
            throw invalid("公开搜索分页没有取得进展");
        }
        long since = timeBound(query, "since_time", Long.MIN_VALUE);
        long until = timeBound(query, "until_time", Long.MAX_VALUE);
        if (since >= until) throw invalid("公开搜索时间范围无效");
        Set<String> from = terms(query, "(?<![\\w@:-])from:([A-Za-z0-9_]{1,15})(?![\\w])");
        Set<String> excluded = terms(query, "(?<![\\w])-from:([A-Za-z0-9_]{1,15})(?![\\w])");
        Set<String> to = terms(query, "(?<![\\w@:-])to:([A-Za-z0-9_]{1,15})(?![\\w])");
        Set<String> mentions = terms(query, "(?<![\\w])@([A-Za-z0-9_]{1,15})(?![\\w])");
        Set<String> quotedIds = terms(query, "(?<![\\w:-])quoted_user_id:([0-9]{1,20})(?![0-9])");
        ObjectNode out = envelope();
        ArrayNode tweets = out.putArray("tweets");
        SearchReplyRoots.Page page = roots.new Page();
        boolean hasReplies = false;
        long previous = Long.MAX_VALUE;
        for (JsonNode raw : rows) {
            ObjectNode tweet = tweet(raw, null, fetched.observedAt());
            if (!raw.has("replying_to")) throw SearchReplyRoots.invalid();
            hasReplies |= tweet.path("isReply").asBoolean();
            long timestamp = raw.path("created_timestamp").asLong();
            String author = tweet.path("author").path("userName").asText().toLowerCase(Locale.ROOT);
            if (timestamp < since || timestamp >= until || timestamp > previous
                    || (!from.isEmpty() && !from.contains(author)) || excluded.contains(author)) {
                throw invalid("公开搜索的作者、时间或排序与查询不一致");
            }
            if ((!to.isEmpty() || !mentions.isEmpty() || !quotedIds.isEmpty())
                    && !related(raw, to, mentions, quotedIds)) throw invalid("公开搜索返回了无法确认相关的互动");
            previous = timestamp;
            page.add(SearchReplyRoots.Post.fromNormalized(tweet, timestamp));
            tweets.add(tweet);
        }
        out.put("has_next_page", !bottom.isEmpty());
        out.put("next_cursor", bottom.isEmpty() ? "" : CURSOR_PREFIX + bottom);
        if (!resolveConversationRoots || !hasReplies) return CompletableFuture.completedFuture(out);
        Set<String> missing = page.fill(tweets);
        if (missing.isEmpty()) return CompletableFuture.completedFuture(out);
        Set<String> fetchParents = new LinkedHashSet<>();
        for (String id : missing) {
            List<SearchReplyRoots.Post> cached = roots.thread(id);
            if (cached == null) fetchParents.add(id);
            else cached.forEach(page::add);
        }
        missing = page.fill(tweets);
        if (missing.isEmpty()) return CompletableFuture.completedFuture(out);
        if (!fetchParents.containsAll(missing) || missing.size() > MAX_THREAD_LOOKUPS_PER_PAGE) throw SearchReplyRoots.invalid();

        Instant now = Instant.now();
        long availableMs = Duration.between(now, deadline).toMillis();
        if (availableMs <= 0) throw SearchReplyRoots.invalid();
        Instant threadDeadline = now.plusMillis(Math.min(THREAD_LOOKUP_BUDGET_MS, availableMs));
        List<CompletableFuture<List<SearchReplyRoots.Post>>> lookups = new ArrayList<>();
        for (String id : missing) {
            var lookup = mapCancellable(request("/thread/" + id, threadDeadline, null, null),
                    fetchedThread -> threadAncestors(id, fetchedThread, null));
            lookup.whenComplete((chain, error) -> {
                if (!lookup.isCancelled()) roots.rememberThread(id, error == null ? chain : List.of());
            });
            lookups.add(lookup);
        }
        var wave = CompletableFuture.allOf(lookups.toArray(CompletableFuture[]::new));
        wave.whenComplete((v, error) -> {
            if (error != null) lookups.forEach(f -> f.cancel(true));
        });
        for (var lookup : lookups) {
            lookup.whenComplete((chain, error) -> {
                if (error != null) wave.completeExceptionally(error);
            });
        }
        return mapCancellable(wave, unused -> {
            for (var lookup : lookups) lookup.join().forEach(page::add);
            if (!page.fill(tweets).isEmpty()) throw SearchReplyRoots.invalid();
            return out;
        });
    }

    private List<SearchReplyRoots.Post> threadAncestors(String expectedId, Fetched fetched, List<ObjectNode> context) {
        JsonNode focal = fetched.body().path("status");
        if (!expectedId.equals(focal.path("id").asText())) throw SearchReplyRoots.invalid();
        Map<String, JsonNode> candidates = new LinkedHashMap<>();
        for (JsonNode node : fetched.body().path("thread")) {
            if (!"status".equals(node.path("type").asText())) continue;
            String id = node.path("id").asText();
            if (candidates.putIfAbsent(id, node) != null) throw SearchReplyRoots.invalid();
        }
        JsonNode repeatedFocal = candidates.get(expectedId);
        if (repeatedFocal != null && (!repeatedFocal.path("replying_to").equals(focal.path("replying_to"))
                || !repeatedFocal.path("author").path("id").equals(focal.path("author").path("id"))
                || !repeatedFocal.path("created_timestamp").equals(focal.path("created_timestamp")))) {
            throw SearchReplyRoots.invalid();
        }
        Set<String> seen = new LinkedHashSet<>();
        List<SearchReplyRoots.Post> chain = new ArrayList<>();
        JsonNode current = focal;
        while (current != null) {
            if (!current.has("replying_to") || !seen.add(current.path("id").asText())) throw SearchReplyRoots.invalid();
            ObjectNode normalized = tweet(current, null, fetched.observedAt());
            var post = SearchReplyRoots.Post.fromNormalized(normalized, current.path("created_timestamp").asLong());
            chain.add(post);
            if (context != null) context.add(normalized);
            current = candidates.get(post.parent());
        }
        return chain;
    }

    private boolean related(JsonNode raw, Set<String> to, Set<String> mentions, Set<String> quotedIds) {
        if (to.contains(raw.path("replying_to").path("screen_name").asText("").toLowerCase(Locale.ROOT))) return true;
        if ("status".equals(raw.path("quote").path("type").asText())) {
            JsonNode quoteAuthor = raw.path("quote").path("author");
            String quoteHandle = quoteAuthor.path("screen_name").asText("").toLowerCase(Locale.ROOT);
            if (quotedIds.contains(quoteAuthor.path("id").asText("")) || to.contains(quoteHandle) || mentions.contains(quoteHandle)) return true;
        }
        for (JsonNode facet : raw.path("raw_text").path("facets")) {
            if (!"mention".equals(facet.path("type").asText())) continue;
            if (mentions.contains(mentionHandle(raw, facet).toLowerCase(Locale.ROOT))
                    || quotedIds.contains(facet.path("id").asText(""))) return true;
        }
        return false;
    }

    private CompletableFuture<JsonNode> metrics(List<String> ids, Instant deadline, AtomicBoolean requestStarted) {
        Batch batch = new Batch(ids, deadline, requestStarted);
        batch.result.whenComplete((value, error) -> {
            if (batch.result.isCancelled()) batch.active.forEach(f -> f.cancel(true));
        });
        metricGroup(batch, batch.ids, 0);
        return batch.result;
    }

    private void metricGroup(Batch batch, List<String> workIds, int offset) {
        if (batch.result.isDone()) return;
        if (offset >= workIds.size() || batch.deadline == null || !Instant.now().isBefore(batch.deadline)) {
            if (!batch.retriedBatch && batch.deadline != null
                    && Duration.between(Instant.now(), batch.deadline).toMillis() >= MIN_INLINE_RETRY_BUDGET_MS) {
                List<String> retryableFailed = batch.ids.stream()
                        .filter(id -> batch.attempted.contains(id)
                                && !batch.tweets.containsKey(id)
                                && !batch.nonRetryable.contains(id))
                        .toList();
                if (!retryableFailed.isEmpty()) {
                    batch.retriedBatch = true;
                    metricGroup(batch, retryableFailed, 0);
                    return;
                }
            }
            finishMetrics(batch);
            return;
        }
        int end = Math.min(offset + 4, workIds.size());
        List<CompletableFuture<?>> group = new ArrayList<>();
        for (int i = offset; i < end; i++) {
            String id = workIds.get(i);
            CompletableFuture<Fetched> request = request("/status/" + id, batch.deadline, batch.requestStarted,
                    () -> batch.attempted.add(id));
            batch.active.add(request);
            if (batch.result.isCancelled()) request.cancel(true);
            group.add(request.handle((fetched, error) -> {
                batch.active.remove(request);
                if (error == null) {
                    try {
                        batch.tweets.put(id, tweet(fetched.body().path("status"), id, fetched.observedAt()));
                    } catch (XDataProviderException ignored) {
                        // Deterministic schema/account mismatch on HTTP 200: mark non-retryable, never evidence of deletion.
                        batch.nonRetryable.add(id);
                    }
                } else {
                    Throwable cause = error.getCause() != null ? error.getCause() : error;
                    String msg = cause.getMessage() == null ? "" : cause.getMessage();
                    if (msg.contains("HTTP 404") || msg.contains("HTTP 400") || msg.contains("HTTP 401") || msg.contains("HTTP 403")) {
                        batch.nonRetryable.add(id);
                    }
                }
                return null;
            }));
        }
        CompletableFuture.allOf(group.toArray(CompletableFuture[]::new))
                .whenComplete((unused, error) -> metricGroup(batch, workIds, end));
    }

    private void finishMetrics(Batch batch) {
        ObjectNode out = envelope();
        ArrayNode tweets = out.putArray("tweets");
        ArrayNode attempted = out.putArray("__attempted_ids");
        ArrayNode incomplete = out.putArray("__incomplete_ids");
        for (String id : batch.ids) {
            if (batch.attempted.contains(id)) attempted.add(id);
            ObjectNode tweet = batch.tweets.get(id);
            if (tweet == null) incomplete.add(id);
            else tweets.add(tweet);
        }
        batch.result.complete(out);
    }

    private ObjectNode tweet(JsonNode raw, String expectedId, long observedAt) {
        if (!raw.isObject() || !"status".equals(raw.path("type").asText())
                || !validId(raw.get("id"), TWEET_ID) || !raw.path("text").isTextual()
                || raw.hasNonNull("reposted_by")) throw invalid("公开推文结构或转发身份无法验证");
        String id = raw.path("id").asText();
        if (expectedId != null && !expectedId.equals(id)) throw invalid("公开推文 ID 与请求不一致");
        JsonNode stamp = raw.path("created_timestamp");
        if (!stamp.isIntegralNumber() || !stamp.canConvertToLong() || stamp.asLong() < 0) throw invalid("公开推文时间无效");
        Instant created;
        try {
            created = Instant.ofEpochSecond(stamp.asLong());
        } catch (RuntimeException ex) {
            throw invalid("公开推文时间无效");
        }
        if (raw.hasNonNull("created_at")) {
            Instant parsed = TwitterApiIoProvider.parseFlexibleTimestamp(raw.path("created_at").asText(""));
            if (parsed == null || !parsed.equals(created)) throw invalid("公开推文时间字段不一致");
        }
        ObjectNode out = envelope();
        // Fx's display text expands links and removes media shortlinks. Keep authored text,
        // including a valid empty string, to preserve the existing content/length semantics.
        JsonNode authoredText = raw.path("raw_text").path("text");
        out.put("id", id).put("text", authoredText.isTextual() ? authoredText.asText() : raw.path("text").asText())
                .put("createdAt", created.toString());
        out.put("url", "https://x.com/" + raw.path("author").path("screen_name").asText("") + "/status/" + id);
        out.put("__observed_at", observedAt);
        out.set("author", user(raw.path("author")));
        for (String[] metric : new String[][]{{"likes", "likeCount"}, {"replies", "replyCount"},
                {"reposts", "retweetCount"}, {"quotes", "quoteCount"}, {"views", "viewCount"}, {"bookmarks", "bookmarkCount"}}) {
            copyCount(raw, metric[0], out, metric[1], false, "views".equals(metric[0]) ? Long.MAX_VALUE : Integer.MAX_VALUE);
        }
        if (raw.hasNonNull("raw_text")) out.set("raw_text", raw.get("raw_text").deepCopy());
        if (raw.has("is_note_tweet")) out.set("is_note_tweet", raw.get("is_note_tweet").deepCopy());
        if (raw.hasNonNull("article")) out.set("article", raw.get("article").deepCopy());
        JsonNode parent = raw.path("replying_to");
        if (!parent.isNull() && !parent.isMissingNode()) {
            if (!validId(parent.get("status"), TWEET_ID) || !HANDLE.matcher(parent.path("screen_name").asText("")).matches()) {
                throw invalid("公开推文的回复关系无效");
            }
            out.put("isReply", true).put("inReplyToId", parent.path("status").asText())
                    .put("inReplyToUsername", parent.path("screen_name").asText());
        } else {
            out.put("conversationId", id);
        }
        JsonNode quote = raw.path("quote");
        if (!quote.isNull() && !quote.isMissingNode()) {
            ObjectNode quoted = mapper.createObjectNode();
            if ("tombstone".equals(quote.path("type").asText())) {
                quoted.put("unavailable", true);
                if (validId(quote.get("id"), TWEET_ID)) quoted.put("id", quote.path("id").asText());
            } else {
                if (!"status".equals(quote.path("type").asText()) || !validId(quote.get("id"), TWEET_ID)) {
                    throw invalid("公开推文的引用关系无效");
                }
                quoted.put("id", quote.path("id").asText()).put("text", quote.path("text").asText(""));
                quoted.set("author", user(quote.path("author")));
            }
            out.set("quoted_tweet", quoted);
        }
        ObjectNode entities = out.putObject("entities");
        ArrayNode mentions = entities.putArray("user_mentions");
        for (JsonNode facet : raw.path("raw_text").path("facets")) {
            if (!"mention".equals(facet.path("type").asText())) continue;
            String handle = mentionHandle(raw, facet);
            if (!HANDLE.matcher(handle).matches()) continue;
            ObjectNode mention = mentions.addObject().put("screen_name", handle);
            if (validId(facet.get("id"), USER_ID)) mention.put("id", facet.path("id").asText());
            if (facet.path("indices").isArray()) mention.set("indices", facet.get("indices").deepCopy());
        }
        ArrayNode media = out.putObject("extendedEntities").putArray("media");
        if (raw.path("media").path("all").isArray()) {
            raw.path("media").path("all").forEach(item -> media.add(item.deepCopy()));
        } else {
            for (String kind : List.of("photos", "videos")) {
                if (raw.path("media").path(kind).isArray()) raw.path("media").path(kind).forEach(item -> media.add(item.deepCopy()));
            }
        }
        return out;
    }

    record Badge(String id, String handle, boolean blue) {}

    /**
     * Secondary free verifier via X's public Syndication CDN.
     * Returns ONLY tweet IDs with an explicit permanent-deletion TweetTombstone;
     * live tweets, protected/locked notices, HTTP errors, and timeouts remain unconfirmed.
     */
    CompletableFuture<Set<String>> confirmDeletedViaSyndicationAsync(List<String> tweetIds, Instant deadline) {
        if (!properties.isSyndicationEnabled() || tweetIds == null || tweetIds.isEmpty()
                || deadline == null || !Instant.now().isBefore(deadline)) {
            return CompletableFuture.completedFuture(Set.of());
        }
        String base = properties.getSyndicationBaseUrl();
        if (base == null || base.isBlank()) {
            return CompletableFuture.completedFuture(Set.of());
        }
        String cleanBase = base.replaceAll("/+$", "");
        List<String> validIds = tweetIds.stream()
                .filter(id -> id != null && TWEET_ID.matcher(id).matches())
                .distinct()
                .toList();
        if (validIds.isEmpty()) {
            return CompletableFuture.completedFuture(Set.of());
        }
        SyndicationBatch batch = new SyndicationBatch(cleanBase, validIds, deadline);
        batch.result.whenComplete((value, error) -> {
            if (batch.result.isCancelled()) batch.active.forEach(f -> f.cancel(true));
        });
        syndicationGroup(batch, 0);
        return batch.result;
    }

    private void syndicationGroup(SyndicationBatch batch, int offset) {
        if (batch.result.isDone()) return;
        if (offset >= batch.ids.size() || !Instant.now().isBefore(batch.deadline)) {
            batch.result.complete(Set.copyOf(batch.confirmedDeleted));
            return;
        }
        int end = Math.min(offset + 4, batch.ids.size());
        List<CompletableFuture<?>> group = new ArrayList<>();
        for (int i = offset; i < end; i++) {
            String id = batch.ids.get(i);
            CompletableFuture<Boolean> req = checkSyndicationTombstoneAsync(batch.baseUrl, id, batch.deadline);
            batch.active.add(req);
            if (batch.result.isCancelled()) req.cancel(true);
            group.add(req.handle((deleted, error) -> {
                batch.active.remove(req);
                if (error == null && Boolean.TRUE.equals(deleted)) {
                    batch.confirmedDeleted.add(id);
                }
                return null;
            }));
        }
        CompletableFuture.allOf(group.toArray(CompletableFuture[]::new))
                .whenComplete((unused, error) -> syndicationGroup(batch, end));
    }

    private CompletableFuture<Boolean> checkSyndicationTombstoneAsync(String baseUrl, String id, Instant deadline) {
        long remaining = Duration.between(Instant.now(), deadline).toMillis();
        if (remaining <= 0) return CompletableFuture.completedFuture(Boolean.FALSE);
        String url = baseUrl + "/tweet-result?id=" + encode(id) + "&lang=en&token=" + encode(syndicationToken(id));
        return executor.submitAsync(() -> {
            long timeLeft = Duration.between(Instant.now(), deadline).toMillis();
            if (timeLeft <= 0 || Thread.currentThread().isInterrupted()) return Boolean.FALSE;
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(Math.min(6_000L, timeLeft)))
                    .header("Accept", "application/json")
                    .header("User-Agent", USER_AGENT)
                    .GET()
                    .build();
            try {
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (response.statusCode() != 200) return Boolean.FALSE;
                JsonNode json = mapper.readTree(response.body());
                if (json == null || !json.isObject()) return Boolean.FALSE;
                if (!"TweetTombstone".equals(json.path("__typename").asText())) return Boolean.FALSE;
                String text = json.path("tombstone").path("text").path("text").asText("");
                return isPermanentDeletionTombstone(text);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return Boolean.FALSE;
            } catch (IOException | RuntimeException ex) {
                return Boolean.FALSE;
            }
        }).orTimeout(remaining, TimeUnit.MILLISECONDS).exceptionally(ex -> Boolean.FALSE);
    }

    static boolean isPermanentDeletionTombstone(String text) {
        if (text == null || text.isBlank()) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.contains("protected") || lower.contains("limits who can view")
                || lower.contains("unable to view") || lower.contains("age-restricted")) {
            return false;
        }
        return lower.contains("deleted") || lower.contains("no longer exists");
    }

    static String syndicationToken(String tweetId) {
        try {
            double val = (Double.parseDouble(tweetId) / 1e15d) * Math.PI;
            if (!Double.isFinite(val) || val <= 0d) return "4";
            long whole = (long) Math.floor(val);
            double frac = val - whole;
            StringBuilder raw = new StringBuilder(Long.toString(whole, 36));
            for (int i = 0; i < 10 && frac > 1e-12d; i++) {
                frac *= 36d;
                int digit = (int) Math.floor(frac);
                raw.append(Character.forDigit(Math.min(35, Math.max(0, digit)), 36));
                frac -= digit;
            }
            StringBuilder cleaned = new StringBuilder(raw.length());
            for (int i = 0; i < raw.length(); i++) {
                char c = raw.charAt(i);
                if (c != '0' && c != '.') cleaned.append(c);
            }
            return cleaned.isEmpty() ? "4" : cleaned.toString();
        } catch (RuntimeException ex) {
            return "4";
        }
    }

    private static final class SyndicationBatch {
        final String baseUrl;
        final List<String> ids;
        final Instant deadline;
        final Set<String> confirmedDeleted = ConcurrentHashMap.newKeySet();
        final Set<CompletableFuture<?>> active = ConcurrentHashMap.newKeySet();
        final CompletableFuture<Set<String>> result = new CompletableFuture<>();

        SyndicationBatch(String baseUrl, List<String> ids, Instant deadline) {
            this.baseUrl = baseUrl;
            this.ids = ids;
            this.deadline = deadline;
        }
    }

    /** Read badge evidence only; this page does not establish membership or change pagination in the relationship graph. */
    CompletableFuture<List<Badge>> readBadgePage(String ownerId, String direction, Instant deadline) {
        String path = "/profile/" + encode("id:" + ownerId) + "/" + direction + "?count=100";
        return mapCancellable(request(path, deadline, null, null), fetched -> {
            List<Badge> badges = new ArrayList<>();
            JsonNode rows = fetched.body().path("results");
            if (!rows.isArray()) throw invalid("公开名单缺少资料");
            for (JsonNode raw : rows) {
                String handle = raw.path("screen_name").asText("");
                if (!"profile".equals(raw.path("type").asText()) || !validId(raw.get("id"), USER_ID)
                        || !HANDLE.matcher(handle).matches()) continue;
                Boolean blue = individualBlue(raw);
                if (blue != null) badges.add(new Badge(raw.get("id").textValue(), handle, blue));
            }
            return badges;
        });
    }

    private static Boolean individualBlue(JsonNode raw) {
        JsonNode verification = raw.path("verification");
        JsonNode verified = verification.path("verified");
        if (!verified.isBoolean()) return null;
        if (!verified.booleanValue()) return false;
        return "individual".equals(verification.path("type").asText()) ? Boolean.TRUE : null;
    }

    private ObjectNode graphPage(Fetched fetched, String primaryKey, String requestedRawCursor) {
        JsonNode rows = fetched.body().get("results");
        if (rows == null || !rows.isArray()) throw invalid("公开关注名单缺少结果数组");
        ObjectNode out = envelope();
        ArrayNode users = out.putArray(primaryKey);
        for (JsonNode raw : rows) {
            String handle = raw.path("screen_name").asText("");
            if (!raw.isObject() || !"profile".equals(raw.path("type").asText())
                    || !validId(raw.get("id"), USER_ID) || !HANDLE.matcher(handle).matches()) {
                continue;
            }
            users.add(user(raw, false));
        }
        String bottom = fetched.body().path("cursor").path("bottom").asText("").trim();
        boolean hasMore = !users.isEmpty() && !bottom.isEmpty()
                && !"0".equals(bottom) && !bottom.startsWith("0|") && !bottom.equals(requestedRawCursor);
        out.put("has_next_page", hasMore);
        out.put("next_cursor", hasMore ? CURSOR_PREFIX + bottom : "");
        return out;
    }

    private ObjectNode user(JsonNode raw) {
        return user(raw, true);
    }

    private ObjectNode user(JsonNode raw, boolean requireCounts) {
        if (!raw.isObject() || !validId(raw.get("id"), USER_ID)
                || !HANDLE.matcher(raw.path("screen_name").asText("")).matches()) throw invalid("公开账号身份字段无效");
        ObjectNode out = envelope();
        out.put("id", raw.path("id").asText()).put("userName", raw.path("screen_name").asText());
        for (String[] field : new String[][]{{"name", "name"}, {"description", "description"}, {"avatar_url", "profilePicture"},
                {"banner_url", "coverPicture"}, {"joined", "createdAt"}}) {
            if (raw.path(field[0]).isTextual()) out.set(field[1], raw.get(field[0]).deepCopy());
        }
        copyCount(raw, "followers", out, "followers", requireCounts, Integer.MAX_VALUE);
        copyCount(raw, "following", out, "following", requireCounts, Integer.MAX_VALUE);
        copyCount(raw, "statuses", out, "statusesCount", requireCounts, Integer.MAX_VALUE);
        Boolean blue = individualBlue(raw);
        if (blue != null) out.put("isBlueVerified", blue.booleanValue());
        return out;
    }

    private static String mentionHandle(JsonNode raw, JsonNode facet) {
        String handle = facet.path("original").asText("");
        if (handle.isBlank()) {
            JsonNode indices = facet.path("indices");
            String text = raw.path("raw_text").path("text").asText("");
            if (indices.isArray() && indices.size() == 2 && indices.get(0).isIntegralNumber() && indices.get(1).isIntegralNumber()) {
                int start = indices.get(0).asInt(-1), end = indices.get(1).asInt(-1);
                if (start >= 0 && end >= start && end <= text.length()) handle = text.substring(start, end);
            }
        }
        return handle.startsWith("@") ? handle.substring(1) : handle;
    }

    private static void copyCount(JsonNode raw, String source, ObjectNode out, String target, boolean required, long max) {
        JsonNode value = raw.get(source);
        if (value == null || value.isNull()) {
            if (required) throw invalid("公开账号计数缺失");
            return;
        }
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.asLong() < 0 || value.asLong() > max) {
            throw invalid("公开数据计数格式无效");
        }
        out.put(target, value.asLong());
    }

    private ObjectNode envelope() { return mapper.createObjectNode().put("_source", "fxtwitter"); }

    private static boolean validId(JsonNode value, Pattern pattern) {
        return value != null && value.isTextual() && pattern.matcher(value.asText()).matches();
    }

    private static boolean validProfileSelector(String value) {
        return value != null && (HANDLE.matcher(value).matches()
                || (value.regionMatches(true, 0, "id:", 0, 3) && USER_ID.matcher(value.substring(3)).matches()));
    }

    private static List<String> tweetIds(String value) {
        if (value == null || value.isBlank()) throw invalid("推文 ID 缺失");
        Set<String> ids = new LinkedHashSet<>();
        for (String part : value.split(",", -1)) {
            if (!TWEET_ID.matcher(part).matches()) throw invalid("推文 ID 无效");
            ids.add(part);
        }
        return List.copyOf(ids);
    }

    private static Route route(String url) {
        URI uri = URI.create(url);
        Map<String, String> values = new LinkedHashMap<>();
        if (uri.getRawQuery() != null) {
            for (String pair : uri.getRawQuery().split("&")) {
                String[] parts = pair.split("=", 2);
                String name = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
                String value = parts.length > 1 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "";
                if (values.putIfAbsent(name, value) != null) throw invalid("请求包含重复参数");
            }
        }
        return new Route(uri.getPath(), values);
    }

    private static Set<String> terms(String query, String regex) {
        Set<String> values = new LinkedHashSet<>();
        Matcher matcher = Pattern.compile(regex, Pattern.CASE_INSENSITIVE).matcher(query);
        while (matcher.find()) values.add(matcher.group(1).toLowerCase(Locale.ROOT));
        return values;
    }

    private static long timeBound(String query, String key, long defaultValue) {
        Set<String> values = terms(query, "(?<![\\w:-])" + key + ":([0-9]+)(?![0-9])");
        if (values.size() > 1) throw invalid("公开搜索时间参数冲突");
        if (values.isEmpty()) return defaultValue;
        try { return Long.parseLong(values.iterator().next()); }
        catch (NumberFormatException ex) { throw invalid("公开搜索时间参数无效"); }
    }

    private static String encode(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }
    private static XDataProviderException invalid(String message) { return new XDataProviderException(502, message); }

    private static <T, R> CompletableFuture<R> mapCancellable(CompletableFuture<T> source, Function<T, R> mapping) {
        CompletableFuture<R> result = source.thenApply(mapping);
        result.whenComplete((value, error) -> { if (result.isCancelled()) source.cancel(true); });
        return result;
    }

    private record Route(String path, Map<String, String> query) { }
    private record Fetched(JsonNode body, long observedAt, boolean usedAlternate) { }

    private static final class Batch {
        final List<String> ids;
        final Instant deadline;
        final AtomicBoolean requestStarted;
        final Set<String> attempted = ConcurrentHashMap.newKeySet();
        final Set<String> nonRetryable = ConcurrentHashMap.newKeySet();
        final Map<String, ObjectNode> tweets = new ConcurrentHashMap<>();
        final Set<CompletableFuture<?>> active = ConcurrentHashMap.newKeySet();
        final CompletableFuture<JsonNode> result = new CompletableFuture<>();
        volatile boolean retriedBatch = false;

        Batch(List<String> ids, Instant deadline, AtomicBoolean requestStarted) {
            this.ids = ids;
            this.deadline = deadline;
            this.requestStarted = requestStarted;
        }
    }
}
