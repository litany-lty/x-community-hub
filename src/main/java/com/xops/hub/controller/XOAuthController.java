package com.xops.hub.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xops.hub.config.RequestSecuritySupport;
import com.xops.hub.config.XOpsProperties;
import com.xops.hub.model.AnalyticsReportModels.AuthStatusResponse;
import com.xops.hub.model.AnalyticsReportModels.AuthenticatedXUser;
import com.xops.hub.service.CommunityHubService;
import com.xops.hub.service.XOAuthService;
import com.xops.hub.store.XOAuthSessionStore;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@RestController
@RequestMapping("/api/auth/x")
public class XOAuthController {

    private static final Logger log = LoggerFactory.getLogger(XOAuthController.class);
    public static final String SESSION_AUTH_USER = "XOPS_AUTH_USER";
    public static final String SESSION_OAUTH_STATES = "XOPS_OAUTH_STATES";
    public static final String SESSION_PUBLISH_OAUTH_STATES = "XOPS_PUBLISH_OAUTH_STATES";
    public static final String SESSION_COOKIE_TOUCHED_AT = "XOPS_COOKIE_TOUCHED_AT";
    private static final int SESSION_MAX_AGE_SECONDS = (int) XOAuthSessionStore.MAX_SESSION_LIFETIME_SECONDS;
    private static final int PRE_AUTH_SESSION_MAX_AGE_SECONDS = 600;
    private static final long CALLBACK_REPLAY_TTL_MS = 60_000L;
    private static final long CALLBACK_WAIT_TIMEOUT_SECONDS = 20L;
    private static final int MAX_CALLBACK_FLIGHTS = 2048;

    private record FlightOutcome(
            boolean success,
            AuthenticatedXUser user,
            HttpSession promotedSession,
            String promotedSessionId,
            String redirectUrl,
            String errorMessage,
            boolean keepLoggedInOnError
    ) {
        static FlightOutcome ok(AuthenticatedXUser user, HttpSession promotedSession,
                                String promotedSessionId, String redirectUrl) {
            return new FlightOutcome(true, user, promotedSession, promotedSessionId, redirectUrl, null, false);
        }

        static FlightOutcome fail(String errorMessage, boolean keepLoggedInOnError) {
            return new FlightOutcome(false, null, null, null, null, errorMessage, keepLoggedInOnError);
        }
    }

    private static final class CallbackFlight {
        final String codeHash;
        final Set<String> authorizedSessionIds = ConcurrentHashMap.newKeySet();
        final CompletableFuture<FlightOutcome> outcome = new CompletableFuture<>();
        final long expiresAtMs;
        volatile boolean revoked;

        CallbackFlight(String codeHash, String initialSessionId, long expiresAtMs) {
            this.codeHash = codeHash;
            if (initialSessionId != null && !initialSessionId.isBlank()) {
                this.authorizedSessionIds.add(initialSessionId);
            }
            this.expiresAtMs = expiresAtMs;
        }
    }

    private final ConcurrentHashMap<String, CallbackFlight> callbackFlights = new ConcurrentHashMap<>();

    private final XOpsProperties properties;
    private final XOAuthService oauthService;
    private final XOAuthSessionStore sessionStore;
    private final CommunityHubService communityHubService;

    public XOAuthController(XOpsProperties properties, XOAuthService oauthService) {
        this(properties, oauthService, new XOAuthSessionStore(properties, new ObjectMapper()), null);
    }

    public XOAuthController(XOpsProperties properties, XOAuthService oauthService, XOAuthSessionStore sessionStore) {
        this(properties, oauthService, sessionStore, null);
    }

    @Autowired
    public XOAuthController(
            XOpsProperties properties,
            XOAuthService oauthService,
            XOAuthSessionStore sessionStore,
            CommunityHubService communityHubService
    ) {
        this.properties = properties;
        this.oauthService = oauthService;
        this.sessionStore = sessionStore;
        this.communityHubService = communityHubService;
    }

    private com.xops.hub.assistant.AssistantStore assistantStore;
    private com.xops.hub.service.ScheduledTweetService scheduledTweetService;

    @Autowired(required = false)
    void bindAssistantStore(com.xops.hub.assistant.AssistantStore store) { this.assistantStore = store; }

    @Autowired(required = false)
    void bindScheduledTweetService(com.xops.hub.service.ScheduledTweetService service) { this.scheduledTweetService = service; }

    private record PublishAuthPrompt(boolean expired, boolean required, String notice) {
        static final PublishAuthPrompt NONE = new PublishAuthPrompt(false, false, "");
    }

    private PublishAuthPrompt resolvePublishAuthPrompt(
            AuthenticatedXUser user,
            boolean ownerAllPermissions,
            boolean writeAuthorized
    ) {
        if (user == null || user.id() == null || user.id().isBlank() || writeAuthorized) {
            return PublishAuthPrompt.NONE;
        }
        boolean tokenInvalidated = false;
        if (oauthService != null) {
            XOAuthService.PublishAuthHealth health = oauthService.getPublishAuthHealth(user.id());
            tokenInvalidated = health != null && health.invalidated();
        }
        boolean assistantAuthFailed = false;
        boolean assistantAutoPublishEnabled = false;
        if (ownerAllPermissions && assistantStore != null) {
            try {
                var sig = assistantStore.inspectPublishAuthSignal();
                assistantAuthFailed = sig.hasAuthFailure();
                assistantAutoPublishEnabled = sig.autoPublishEnabled();
            } catch (RuntimeException ignored) {
            }
        }
        boolean scheduleAuthFailed = false;
        boolean schedulePending = false;
        if (scheduledTweetService != null) {
            try {
                var hint = scheduledTweetService.inspectScheduleAuthHint(user.id(), user.username());
                schedulePending = hint.hasPendingJobs();
                scheduleAuthFailed = hint.hasAuthFailure();
            } catch (RuntimeException ignored) {
            }
        }
        boolean expired = tokenInvalidated || assistantAuthFailed || scheduleAuthFailed;
        boolean required = expired || assistantAutoPublishEnabled || schedulePending;
        if (!required) {
            return PublishAuthPrompt.NONE;
        }
        String notice;
        if (expired) {
            notice = assistantAutoPublishEnabled || assistantAuthFailed
                    ? "X 发推授权已失效，自动引用转发与定时发布已暂停，请重新授权"
                    : "X 发推授权已失效，请重新完成二次授权";
        } else {
            notice = assistantAutoPublishEnabled
                    ? "自动引用转发已开启，请完成 X 发推二次授权"
                    : "存在待发定时推文，请完成 X 发推二次授权";
        }
        return new PublishAuthPrompt(expired, true, notice);
    }

    @GetMapping("/status")
    public AuthStatusResponse getStatus(HttpServletRequest request, HttpServletResponse response) {
        CommunityApiController.applyPrivateNoStoreHeaders(response);
        HttpSession session = request.getSession(false);
        AuthenticatedXUser user = session != null
                ? (AuthenticatedXUser) session.getAttribute(SESSION_AUTH_USER)
                : null;
        boolean ownerAllPermissions = authorizeOwner(user);
        String baseOrigin = resolveBaseOrigin(request);
        boolean writeAuthorized = false;
        boolean mediaWriteAuthorized = false;
        boolean offlineRefreshable = false;
        if (user != null && oauthService != null && user.id() != null && !user.id().isBlank()) {
            XOAuthService.TokenCapability capability = oauthService.getTokenCapability(user.id());
            if (capability != null) {
                writeAuthorized = capability.writeAuthorized();
                mediaWriteAuthorized = capability.mediaWriteAuthorized();
                offlineRefreshable = capability.offlineRefreshable();
            }
        }
        if (user != null && session != null && user.id() != null && !user.id().isBlank()) {
            long nowSec = Instant.now().getEpochSecond();
            Object touchedObj = session.getAttribute(SESSION_COOKIE_TOUCHED_AT);
            long lastTouchedSec = touchedObj instanceof Number n ? n.longValue() : 0L;
            boolean storeTouched = sessionStore != null && sessionStore.touchIfStale(session.getId(), user, nowSec);
            boolean cookieStale = lastTouchedSec <= 0L
                    || (nowSec - lastTouchedSec) >= XOAuthSessionStore.SLIDE_THRESHOLD_SECONDS;
            if (storeTouched || cookieStale) {
                session.setMaxInactiveInterval(XOAuthSessionStore.MAX_IN_MEMORY_IDLE_SECONDS);
                session.setAttribute(SESSION_COOKIE_TOUCHED_AT, nowSec);
                writeSessionCookie(request, response, session.getId(), SESSION_MAX_AGE_SECONDS);
            }
        }
        PublishAuthPrompt prompt = resolvePublishAuthPrompt(user, ownerAllPermissions, writeAuthorized);
        return new AuthStatusResponse(
                properties.hasOAuthClient(),
                oauthService != null ? oauthService.resolveCallbackUrl(baseOrigin) : resolveFallbackCallbackUrl(baseOrigin),
                user != null,
                user,
                writeAuthorized,
                mediaWriteAuthorized,
                offlineRefreshable,
                ownerAllPermissions,
                prompt.expired(),
                prompt.required(),
                prompt.notice()
        );
    }

    private static String resolveFallbackCallbackUrl(String baseOrigin) {
        String cleanOrigin = baseOrigin.endsWith("/") ? baseOrigin.substring(0, baseOrigin.length() - 1) : baseOrigin;
        return cleanOrigin + "/api/auth/x/callback";
    }

    private String loopbackLocalhostRedirectIfNeeded(HttpServletRequest request) {
        if (!"127.0.0.1".equals(request.getServerName())) {
            return null;
        }
        String configuredRedirect = properties.getOauthRedirectUri();
        if (configuredRedirect == null || !configuredRedirect.startsWith("http://localhost:")) {
            return null;
        }
        String query = request.getQueryString();
        return "http://localhost:" + request.getServerPort() + request.getRequestURI()
                + (query != null && !query.isBlank() ? "?" + query : "");
    }

    @GetMapping("/login")
    public void login(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setHeader("Cache-Control", "no-store");
        if (rejectIfPrefetchOrPreview(request, response)) {
            return;
        }
        String canonicalLocalhost = loopbackLocalhostRedirectIfNeeded(request);
        if (canonicalLocalhost != null) {
            response.sendRedirect(canonicalLocalhost);
            return;
        }
        if (!properties.hasOAuthClient()) {
            String msg = URLEncoder.encode("服务端尚未在 application.yml 中配置 xops.oauth-client-id", StandardCharsets.UTF_8);
            response.sendRedirect("/?auth_error=" + msg);
            return;
        }
        try {
            XOAuthService.AuthorizationRequestInfo reqInfo =
                    oauthService.createAuthorizationRequest(resolveBaseOrigin(request));
            HttpSession session = request.getSession(true);
            if (session.getAttribute(SESSION_AUTH_USER) == null) {
                session.setMaxInactiveInterval(PRE_AUTH_SESSION_MAX_AGE_SECONDS);
            }
            rememberOAuthStateInSession(session, reqInfo.state());
            response.sendRedirect(reqInfo.authorizationUrl());
        } catch (Exception ex) {
            String err = (ex.getMessage() != null && !ex.getMessage().isBlank()) ? ex.getMessage() : "发起 X 授权登录异常";
            log.warn("X OAuth 2.0 login initiation failed: {}", err);
            String msg = URLEncoder.encode(err, StandardCharsets.UTF_8);
            response.sendRedirect("/?auth_error=" + msg);
        }
    }

    @GetMapping("/authorize-publish")
    public void authorizePublish(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setHeader("Cache-Control", "no-store");
        if (rejectIfPrefetchOrPreview(request, response)) {
            return;
        }
        String canonicalLocalhost = loopbackLocalhostRedirectIfNeeded(request);
        if (canonicalLocalhost != null) {
            response.sendRedirect(canonicalLocalhost);
            return;
        }
        if (!properties.hasOAuthClient()) {
            String msg = URLEncoder.encode("服务端尚未在 application.yml 中配置 xops.oauth-client-id", StandardCharsets.UTF_8);
            response.sendRedirect("/?tab=schedule&publish_auth_error=" + msg);
            return;
        }
        HttpSession session = request.getSession(false);
        AuthenticatedXUser user = session != null
                ? (AuthenticatedXUser) session.getAttribute(SESSION_AUTH_USER)
                : null;
        if (user == null || user.id() == null || user.id().isBlank()) {
            log.warn("X OAuth 2.0 publish step-up rejected: unauthenticated session");
            String msg = URLEncoder.encode("请先使用 X 账号授权登录，再开启定时发布二次授权", StandardCharsets.UTF_8);
            response.sendRedirect("/?auth_error=" + msg);
            return;
        }
        if (communityHubService != null) {
            CommunityHubService.ScheduledPublishAccess access =
                    communityHubService.evaluateScheduledPublishAccess(user.id(), user.username());
            if (!access.allowed()) {
                String err = (access.reason() != null && !access.reason().isBlank())
                        ? access.reason()
                        : CommunityHubService.SCHEDULE_OWNER_REQUIRED;
                log.warn("X OAuth 2.0 publish step-up denied for @{}: {}", user.username(), err);
                String msg = URLEncoder.encode(err, StandardCharsets.UTF_8);
                response.sendRedirect("/?tab=schedule&publish_auth_error=" + msg);
                return;
            }
        }
        try {
            XOAuthService.AuthorizationRequestInfo reqInfo =
                    oauthService.createPublishAuthorizationRequest(resolveBaseOrigin(request), user.id());
            rememberOAuthStateInSession(session, reqInfo.state());
            rememberStateInList(session, SESSION_PUBLISH_OAUTH_STATES, reqInfo.state());
            response.sendRedirect(reqInfo.authorizationUrl());
        } catch (Exception ex) {
            String err = (ex.getMessage() != null && !ex.getMessage().isBlank()) ? ex.getMessage() : "发起定时发布二次授权异常";
            log.warn("X OAuth 2.0 publish step-up initiation failed for @{}: {}", user.username(), err);
            String msg = URLEncoder.encode(err, StandardCharsets.UTF_8);
            response.sendRedirect("/?tab=schedule&publish_auth_error=" + msg);
        }
    }

    @GetMapping("/callback")
    public void callback(
            @RequestParam(value = "code", required = false) String code,
            @RequestParam(value = "state", required = false) String state,
            @RequestParam(value = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response
    ) throws IOException {
        response.setHeader("Cache-Control", "no-store");
        if (rejectIfPrefetchOrPreview(request, response)) {
            return;
        }
        HttpSession existingSession = request.getSession(false);
        boolean publishFlow = consumeStateFromList(existingSession, SESSION_PUBLISH_OAUTH_STATES, state);
        boolean keepLoggedInOnError = publishFlow
                && existingSession != null
                && existingSession.getAttribute(SESSION_AUTH_USER) != null;

        if (error != null && !error.isBlank()) {
            consumeOAuthStateFromSession(existingSession, state);
            if (oauthService != null) {
                oauthService.discardPendingState(state);
            }
            log.warn("X OAuth 2.0 authorization returned upstream error (publishFlow={}): {}", publishFlow, error);
            if (keepLoggedInOnError) {
                String msg = URLEncoder.encode("已取消定时发布二次授权（" + error + "），不影响查看运营报表", StandardCharsets.UTF_8);
                response.sendRedirect("/?tab=schedule&publish_auth_error=" + msg);
            } else {
                String msg = URLEncoder.encode("已取消或拒绝 X 授权登录（" + error + "）", StandardCharsets.UTF_8);
                response.sendRedirect("/?auth_error=" + msg);
            }
            return;
        }

        CallbackFlight leaderFlight = null;
        try {
            if (!consumeOAuthStateFromSession(existingSession, state)) {
                CallbackFlight inFlightOrRecent = findAuthorizedFlight(
                        state, code, extractPresentedSessionIds(request, existingSession));
                if (inFlightOrRecent != null) {
                    replayOrAwaitFlight(inFlightOrRecent, request, response, keepLoggedInOnError);
                    return;
                }
                throw new IllegalArgumentException("登录会话状态不匹配或跨浏览器发起，请从本页重新点击「使用 X 账号授权登录」");
            }
            if (code != null && !code.isBlank() && existingSession != null) {
                leaderFlight = registerCallbackFlight(state, code, existingSession.getId());
            }
            XOAuthService.CallbackResult cb = oauthService.handleCallbackResult(code, state);
            AuthenticatedXUser user = cb.user();
            // Logout may have invalidated the pending OAuth session while the upstream callback ran.
            HttpSession session = request.getSession(false);
            if (session == null) {
                throw new IllegalStateException("登录会话已失效，请重新登录");
            }
            String promotedSessionId = promoteAuthenticatedSession(request, response, session, user, leaderFlight);
            if (assistantStore != null) {
                try {
                    assistantStore.observeOAuthOwner(user);
                } catch (RuntimeException storeEx) {
                    log.warn("Failed to observe OAuth owner @{} in assistant store: {}", user.username(), storeEx.getMessage());
                }
            }
            boolean publishRedirect = cb.purpose() == XOAuthService.AuthPurpose.PUBLISH || publishFlow;
            String redirectUrl = publishRedirect ? "/?auth=publish_ok&tab=schedule" : "/?auth=ok";
            if (leaderFlight != null) {
                leaderFlight.outcome.complete(FlightOutcome.ok(user, session, promotedSessionId, redirectUrl));
            }
            if (publishRedirect) {
                log.info("X OAuth 2.0 publish step-up authorization succeeded for @{}", user.username());
            } else {
                log.info("X OAuth 2.0 login succeeded for @{}", user.username());
            }
            response.sendRedirect(redirectUrl);
        } catch (Exception ex) {
            if (leaderFlight != null && leaderFlight.outcome.isDone()) {
                return;
            }
            String err = (ex.getMessage() != null && !ex.getMessage().isBlank()) ? ex.getMessage() : "X 授权回调校验失败";
            if (leaderFlight != null) {
                callbackFlights.remove(state, leaderFlight);
                leaderFlight.outcome.complete(FlightOutcome.fail(err, keepLoggedInOnError));
            }
            log.warn("X OAuth 2.0 callback failed: {}", err);
            redirectCallbackError(response, err, keepLoggedInOnError);
        }
    }

    private void replayOrAwaitFlight(
            CallbackFlight flight,
            HttpServletRequest request,
            HttpServletResponse response,
            boolean fallbackKeepLoggedIn
    ) throws IOException {
        FlightOutcome outcome;
        try {
            outcome = flight.outcome.get(CALLBACK_WAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待授权回调确认被中断，请重试", ex);
        } catch (TimeoutException ex) {
            throw new IllegalStateException("等待 X 授权回调确认超时，请重试", ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            String err = (cause != null && cause.getMessage() != null && !cause.getMessage().isBlank())
                    ? cause.getMessage()
                    : "X 授权回调校验失败";
            throw new IllegalStateException(err, ex);
        }
        if (outcome.success()) {
            if (flight.revoked || !isPromotedSessionStillValid(outcome)) {
                throw new IllegalStateException("登录会话已失效，请重新登录");
            }
            writeSessionCookie(request, response, outcome.promotedSessionId(), SESSION_MAX_AGE_SECONDS);
            log.info("X OAuth 2.0 duplicate callback coalesced for @{}", outcome.user().username());
            response.sendRedirect(outcome.redirectUrl());
            return;
        }
        String err = (outcome.errorMessage() != null && !outcome.errorMessage().isBlank())
                ? outcome.errorMessage()
                : "X 授权回调校验失败";
        log.warn("X OAuth 2.0 callback failed: {}", err);
        redirectCallbackError(response, err, outcome.keepLoggedInOnError() || fallbackKeepLoggedIn);
    }

    private static void redirectCallbackError(
            HttpServletResponse response,
            String err,
            boolean keepLoggedInOnError
    ) throws IOException {
        String msg = URLEncoder.encode(err, StandardCharsets.UTF_8);
        if (keepLoggedInOnError) {
            response.sendRedirect("/?tab=schedule&publish_auth_error=" + msg);
        } else {
            response.sendRedirect("/?auth_error=" + msg);
        }
    }

    private String promoteAuthenticatedSession(HttpServletRequest request, HttpServletResponse response,
                                               HttpSession session, AuthenticatedXUser user,
                                               CallbackFlight flight) {
        // The same monitor protects logout and serializes concurrent credential rotations.
        // Upstream OAuth requests run before this lock; only the local identity commit is serialized.
        synchronized (session) {
            String promotingSessionId = null;
            try {
                if (request.getSession(false) == null || (flight != null && flight.revoked)) {
                    throw new IllegalStateException("登录会话已失效，请重新登录");
                }
                boolean hadLoggedInUser = session.getAttribute(SESSION_AUTH_USER) != null;
                String oldSessionId = session.getId();
                // Keep the prior identity readable to requests already admitted by the filter.
                // Success replaces it after persistence; failure invalidates the whole session below.
                request.changeSessionId();
                promotingSessionId = session.getId();
                long nowSec = Instant.now().getEpochSecond();
                if (sessionStore != null) {
                    if (hadLoggedInUser && !oldSessionId.equals(promotingSessionId)) {
                        sessionStore.rotateOnRestore(oldSessionId, promotingSessionId, user, nowSec);
                    } else {
                        sessionStore.saveSession(promotingSessionId, user, nowSec);
                    }
                }
                // Expose the identity only after its persistent credential is committed.
                session.setMaxInactiveInterval(XOAuthSessionStore.MAX_IN_MEMORY_IDLE_SECONDS);
                session.setAttribute(SESSION_COOKIE_TOUCHED_AT, nowSec);
                session.setAttribute(SESSION_AUTH_USER, user);
                if (flight != null) {
                    flight.authorizedSessionIds.add(promotingSessionId);
                }
                writeSessionCookie(request, response, promotingSessionId, SESSION_MAX_AGE_SECONDS);
                return promotingSessionId;
            } catch (RuntimeException ex) {
                // Keep partial-write cleanup under this monitor so it cannot revoke a later callback.
                if (sessionStore != null && promotingSessionId != null) {
                    try {
                        sessionStore.revokeSession(promotingSessionId);
                    } catch (RuntimeException cleanupFailure) {
                        ex.addSuppressed(cleanupFailure);
                        log.warn("Failed to revoke incomplete OAuth session: {}", cleanupFailure.getMessage());
                    }
                }
                try {
                    session.invalidate();
                } catch (IllegalStateException ignored) {
                    // A concurrent logout already invalidated it before this callback acquired the monitor.
                }
                writeSessionCookie(request, response, "", 0L);
                throw ex;
            }
        }
    }

    private CallbackFlight registerCallbackFlight(String state, String code, String initialSessionId) {
        long nowMs = System.currentTimeMillis();
        pruneExpiredCallbackFlights(nowMs);
        CallbackFlight flight = new CallbackFlight(sha256Hex(code), initialSessionId, nowMs + CALLBACK_REPLAY_TTL_MS);
        if (callbackFlights.size() < MAX_CALLBACK_FLIGHTS) {
            callbackFlights.put(state, flight);
        }
        return flight;
    }

    private CallbackFlight findAuthorizedFlight(String state, String code, Set<String> callerSessionIds) {
        if (state == null || state.isBlank() || code == null || code.isBlank()
                || callerSessionIds == null || callerSessionIds.isEmpty()) {
            return null;
        }
        long nowMs = System.currentTimeMillis();
        CallbackFlight flight = callbackFlights.get(state);
        if (flight == null) {
            return null;
        }
        if (flight.revoked || nowMs >= flight.expiresAtMs) {
            callbackFlights.remove(state, flight);
            return null;
        }
        if (!flight.codeHash.equals(sha256Hex(code))) {
            return null;
        }
        for (String callerId : callerSessionIds) {
            if (flight.authorizedSessionIds.contains(callerId)) {
                return flight;
            }
        }
        return null;
    }

    private boolean isPromotedSessionStillValid(FlightOutcome outcome) {
        if (outcome == null || !outcome.success()
                || outcome.promotedSessionId() == null || outcome.promotedSessionId().isBlank()) {
            return false;
        }
        HttpSession promoted = outcome.promotedSession();
        if (promoted != null) {
            try {
                Object authUser = promoted.getAttribute(SESSION_AUTH_USER);
                if (!(authUser instanceof AuthenticatedXUser u)
                        || outcome.user() == null
                        || !Objects.equals(u.id(), outcome.user().id())) {
                    return false;
                }
            } catch (IllegalStateException ex) {
                return false;
            }
        }
        if (sessionStore != null && sessionStore.isPersistenceEnabled()) {
            return sessionStore.loadValid(outcome.promotedSessionId(), Instant.now().getEpochSecond()) != null;
        }
        return true;
    }

    private void pruneExpiredCallbackFlights(long nowMs) {
        if (callbackFlights.isEmpty()) {
            return;
        }
        callbackFlights.entrySet().removeIf(e -> e.getValue().revoked || nowMs >= e.getValue().expiresAtMs);
    }

    private void revokeCallbackFlights(Set<String> sessionIds) {
        if (sessionIds == null || sessionIds.isEmpty() || callbackFlights.isEmpty()) {
            return;
        }
        callbackFlights.entrySet().removeIf(entry -> {
            CallbackFlight flight = entry.getValue();
            for (String id : sessionIds) {
                if (id != null && !id.isBlank() && flight.authorizedSessionIds.contains(id)) {
                    flight.revoked = true;
                    return true;
                }
            }
            return false;
        });
    }

    private static Set<String> extractPresentedSessionIds(HttpServletRequest request, HttpSession existingSession) {
        Set<String> ids = new HashSet<>();
        if (existingSession != null) {
            try {
                String sessionId = existingSession.getId();
                if (sessionId != null && !sessionId.isBlank()) {
                    ids.add(sessionId.trim());
                }
            } catch (IllegalStateException ignored) {
            }
        }
        if (request == null || request.isRequestedSessionIdFromURL()) {
            return ids;
        }
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if ("JSESSIONID".equals(cookie.getName()) && cookie.getValue() != null) {
                    String trimmed = cookie.getValue().trim();
                    if (!trimmed.isEmpty() && trimmed.length() <= 128) {
                        ids.add(trimmed);
                    }
                }
            }
        }
        String requested = request.getRequestedSessionId();
        if (requested != null && !requested.isBlank() && requested.length() <= 128) {
            ids.add(requested.trim());
        }
        return ids;
    }

    private static boolean rejectIfPrefetchOrPreview(HttpServletRequest request, HttpServletResponse response) {
        if (request == null) {
            return false;
        }
        for (String headerName : List.of("Sec-Purpose", "Purpose", "X-Purpose", "X-Moz")) {
            String value = request.getHeader(headerName);
            if (value != null) {
                String lower = value.toLowerCase(Locale.ROOT);
                if (lower.contains("prefetch") || lower.contains("preview") || lower.contains("prerender")) {
                    response.setStatus(HttpServletResponse.SC_NO_CONTENT);
                    return true;
                }
            }
        }
        return false;
    }

    private static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private boolean authorizeOwner(AuthenticatedXUser user) {
        if (user == null) return false;
        if (assistantStore != null) {
            try {
                return assistantStore.authorize(user);
            } catch (RuntimeException ex) {
                log.warn("Assistant store unavailable during owner check for @{}: {}", user.username(), ex.getMessage());
                return false;
            }
        }
        return communityHubService != null && communityHubService.isAuthorAccount(user.id(), user.username());
    }

    private void rememberOAuthStateInSession(HttpSession session, String state) {
        rememberStateInList(session, SESSION_OAUTH_STATES, state);
    }

    private boolean consumeOAuthStateFromSession(HttpSession session, String state) {
        return consumeStateFromList(session, SESSION_OAUTH_STATES, state);
    }

    @SuppressWarnings("unchecked")
    private void rememberStateInList(HttpSession session, String attrName, String state) {
        synchronized (session) {
            List<String> states = (List<String>) session.getAttribute(attrName);
            List<String> updated = states != null ? new ArrayList<>(states) : new ArrayList<>();
            updated.add(state);
            while (updated.size() > 5) {
                updated.remove(0);
            }
            session.setAttribute(attrName, updated);
        }
    }

    @SuppressWarnings("unchecked")
    private boolean consumeStateFromList(HttpSession session, String attrName, String state) {
        if (session == null || state == null || state.isBlank()) {
            return false;
        }
        synchronized (session) {
            List<String> states = (List<String>) session.getAttribute(attrName);
            if (states == null || !states.contains(state)) {
                return false;
            }
            List<String> updated = new ArrayList<>(states);
            updated.remove(state);
            session.setAttribute(attrName, updated);
            return true;
        }
    }

    public Map<String, Object> logout(HttpServletRequest request) {
        return logout(request, null);
    }

    @PostMapping("/logout")
    public Map<String, Object> logout(HttpServletRequest request, HttpServletResponse response) {
        RequestSecuritySupport.verifySameOriginForMutation(request);
        HttpSession session = request.getSession(false);
        Set<String> idsToRevoke = extractPresentedSessionIds(request, session);
        if (session != null) {
            synchronized (session) {
                String currentId = session.getId();
                idsToRevoke.add(currentId);
                // Capture the current ID after any in-flight callback finishes rotating this session.
                if (sessionStore != null) {
                    sessionStore.revokeSession(request.getRequestedSessionId(), currentId);
                }
                revokeCallbackFlights(idsToRevoke);
                try {
                    session.invalidate();
                } catch (IllegalStateException ignored) {
                    // Another logout already invalidated the same session.
                }
            }
        } else {
            if (sessionStore != null) {
                sessionStore.revokeSession(request.getRequestedSessionId());
            }
            revokeCallbackFlights(idsToRevoke);
        }
        if (response != null) {
            writeSessionCookie(request, response, "", 0L);
        }
        return Map.of("ok", true);
    }

    public static void writeSessionCookie(
            HttpServletRequest request,
            HttpServletResponse response,
            String sessionId,
            long maxAgeSeconds
    ) {
        if (response == null) {
            return;
        }
        String baseOrigin = request != null ? resolveBaseOrigin(request) : "http://localhost";
        ResponseCookie cookie = ResponseCookie.from("JSESSIONID", sessionId != null ? sessionId : "")
                .path("/")
                .httpOnly(true)
                .sameSite("Lax")
                .secure(baseOrigin.startsWith("https://"))
                .maxAge(Duration.ofSeconds(Math.max(0L, maxAgeSeconds)))
                .build();
        response.setHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    static String resolveBaseOrigin(HttpServletRequest req) {
        return RequestSecuritySupport.resolveBaseOrigin(req);
    }
}
