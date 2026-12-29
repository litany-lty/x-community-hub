package com.xops.hub.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xops.hub.config.RequestSecuritySupport;
import com.xops.hub.controller.XOAuthController;
import com.xops.hub.model.AnalyticsReportModels.AuthenticatedXUser;
import com.xops.hub.provider.UpstreamBudgetGuard;
import com.xops.hub.provider.XDataProviderException;
import jakarta.servlet.http.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import static com.xops.hub.assistant.AssistantStore.object;
import static com.xops.hub.assistant.AssistantWorkflow.*;

@RestController
@RequestMapping("/api/content-assistant")
public final class AssistantController {
    private static final Logger log = LoggerFactory.getLogger(AssistantController.class);
    private static final Pattern SOURCE_BATCH_DELIMITERS = Pattern.compile("[\\s,，、;；]+");
    private final AssistantStore store;
    private final SourceCollector sources;
    private final AssistantWorker worker;
    private final AssistantPublishing publishing;
    private final ObjectMapper mapper;
    private final UpstreamBudgetGuard budgetGuard;
    private final Environment environment;
    @Autowired(required = false)
    private PiAgentViralJudge piJudge;
    @Autowired(required = false)
    private AutoRepostService autoRepostService;
    @Autowired(required = false)
    private com.xops.hub.service.XOAuthService oauthService;
    @Autowired(required = false)
    private AssistantIntelligence intelligence;

    void setIntelligence(AssistantIntelligence intelligence) {
        this.intelligence = intelligence;
    }

    public AssistantController(AssistantStore store,SourceCollector sources,AssistantWorker worker,AssistantPublishing publishing,ObjectMapper mapper) {
        this(store, sources, worker, publishing, mapper, null, null);
    }

    @Autowired
    public AssistantController(AssistantStore store,SourceCollector sources,AssistantWorker worker,
                               AssistantPublishing publishing,ObjectMapper mapper,
                               @Autowired(required = false) UpstreamBudgetGuard budgetGuard,
                               @Autowired(required = false) Environment environment) {
        this.store=store; this.sources=sources; this.worker=worker; this.publishing=publishing; this.mapper=mapper;
        this.budgetGuard=budgetGuard; this.environment=environment;
    }

    @ModelAttribute
    void guard(HttpServletRequest request,HttpServletResponse response) {
        response.setHeader("Cache-Control","private, no-store");
        var session=request.getSession(false);
        var user=session==null?null:(AuthenticatedXUser)session.getAttribute(XOAuthController.SESSION_AUTH_USER);
        if(!Set.of("GET","HEAD","OPTIONS").contains(request.getMethod())) {
            RequestSecuritySupport.verifySameOriginForMutation(request);
            if(!"XMLHttpRequest".equals(request.getHeader("X-Requested-With"))) throw new XDataProviderException(403,"缺少同源请求标识");
        }
        boolean allowed=store.authorize(user);
        request.setAttribute("assistantAllowed",allowed);
        var handler=request.getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE);
        if(handler instanceof HandlerMethod h && h.getMethod().getName().equals("access")) return;
        if(!allowed) throw new XDataProviderException(user==null?401:403,user==null?"请登录 X 账号":"仅限内容助手所有者使用");
        request.setAttribute("assistantOwner",user);
    }

    @GetMapping("/access")
    public ObjectNode access(HttpServletRequest r) { return object().put("allowed",Boolean.TRUE.equals(r.getAttribute("assistantAllowed"))); }

    private void purgeExpired() {
        List<String> deletedTasks = sources.purgeExpired();
        if (deletedTasks != null) deletedTasks.forEach(worker::interrupt);
    }

    private Boolean resolvePrecheckedChatGptReady(ObjectNode piAuthStatus) {
        if (environment != null && "true".equalsIgnoreCase(environment.getProperty("xops.test-disable-chatgpt-oauth", "false"))) {
            return false;
        }
        if (piAuthStatus != null) {
            return piAuthStatus.path("ready").asBoolean(false);
        }
        return AssistantConnection.isProviderConfigured(environment, (AssistantStore) null, "chatgpt");
    }

    @GetMapping("/dashboard")
    public ObjectNode dashboard(@RequestParam(defaultValue="100") int limit,@RequestParam(defaultValue="0") int offset,
                                @RequestParam(required=false) Integer topicOffset, @RequestParam(defaultValue="") String q,
                                @RequestParam(defaultValue="") String username, @RequestParam(defaultValue="") String status,
                                @RequestParam(defaultValue="") String tag, @RequestParam(defaultValue="score") String sort,
                                HttpServletRequest request) {
        long started = System.nanoTime();
        var owner=(AuthenticatedXUser)request.getAttribute("assistantOwner");
        if (autoRepostService != null) autoRepostService.reconcileAcceptedReceipts();
        com.xops.hub.service.XOAuthService.PublishAuthHealth livePublishHealth =
                oauthService != null ? oauthService.verifyWriteTokenLiveness(owner.id()) : null;
        long beforePurge = System.nanoTime();
        purgeExpired();
        long afterPurge = System.nanoTime();
        publishing.reconcile(owner.id());
        ObjectNode piAuthStatus = piJudge != null ? piJudge.checkAuth(false) : null;
        Boolean chatGptReady = resolvePrecheckedChatGptReady(piAuthStatus);
        int size=limit(limit), start=Math.max(0,offset);
        int topicStart=topicOffset==null?start:Math.max(0,topicOffset);
        long beforeRead = System.nanoTime();
        var out=store.readCommitted(tx->{
            var d=object();
            var config=settings(tx);
            int threshold = config.path("threshold").asInt(80);
            var sourceIndex = buildSourceIndex(tx);
            var topics=topicPage(tx,size+1,topicStart,q,username,status,tag,threshold,sort,sourceIndex);
            var counts=tx.topicCounts(threshold);
            d.put("topicCount",counts.total())
             .put("recommendedTopicCount",counts.recommended())
             .put("needsConfirmationCount",counts.needsConfirmation())
             .put("draftedTopicCount",counts.drafted());
            String provider = AssistantConnection.selectedProvider(config, environment);
            config = config.deepCopy()
                    .put("postPolishEnabled", AssistantWorkflow.isPostPolishEnabled(config))
                    .put("postPolishPrompt", AssistantWorkflow.resolvePostPolishPrompt(config));
            if (environment != null) {
                config.put("provider", provider)
                        .put("credentialConfigured", AssistantConnection.isProviderConfigured(environment, tx, provider, chatGptReady));
            }
            d.set("settings", config);
            d.set("capabilities", capabilities(tx, config));
            var configuredProviders = object()
                    .put("chatgpt", AssistantConnection.isProviderConfigured(environment, tx, "chatgpt", chatGptReady))
                    .put("openai", AssistantConnection.isProviderConfigured(environment, tx, "openai"))
                    .put("google", AssistantConnection.isProviderConfigured(environment, tx, "google"))
                    .put("deepseek", AssistantConnection.isProviderConfigured(environment, tx, "deepseek"))
                    .put("minimax", AssistantConnection.isProviderConfigured(environment, tx, "minimax"))
                    .put("commandcode", AssistantConnection.isProviderConfigured(environment, tx, "commandcode"));
            var maskedKeys = object()
                    .put("openai", AssistantConnection.maskSecret(AssistantConnection.resolveSecretFromTx(tx, environment, AssistantConnection.OPENAI_KEY_ENV)))
                    .put("google", AssistantConnection.maskSecret(AssistantConnection.resolveSecretFromTx(tx, environment, AssistantConnection.GOOGLE_KEY_ENV)))
                    .put("deepseek", AssistantConnection.maskSecret(AssistantConnection.resolveSecretFromTx(tx, environment, AssistantConnection.DEEPSEEK_KEY_ENV)))
                    .put("minimax", AssistantConnection.maskSecret(AssistantConnection.resolveSecretFromTx(tx, environment, AssistantConnection.MINIMAX_KEY_ENV)));
            var stageRouting = object();
            stageRouting.putObject("collection")
                    .put("provider", resolveConfiguredStageProvider(config, "collection", "minimax"))
                    .put("model", resolveConfiguredStageModel(config, "collection", AssistantConnection.DEFAULT_COLLECTION_MODEL));
            stageRouting.putObject("search")
                    .put("provider", resolveConfiguredStageProvider(config, "search", "deepseek"))
                    .put("model", resolveConfiguredStageModel(config, "search", AssistantConnection.DEFAULT_SEARCH_MODEL));
            stageRouting.putObject("repost")
                    .put("provider", resolveConfiguredStageProvider(config, "repost", AssistantConnection.DEFAULT_REPOST_PROVIDER))
                    .put("model", resolveConfiguredStageModel(config, "repost", AssistantConnection.DEFAULT_REPOST_MODEL));
            stageRouting.putObject("generation")
                    .put("mode", "ON_DEMAND_SELECT")
                    .put("defaultProvider", resolveConfiguredStageProvider(config, "generation", "chatgpt"))
                    .put("defaultModel", resolveConfiguredStageModel(config, "generation", AssistantConnection.DEFAULT_GENERATION_MODEL));

            String recModel = switch (provider) {
                case "chatgpt" -> ChatGptOAuthTextModelClient.DEFAULT_MODEL_SPEC;
                case "openai" -> OpenAiTextModelClient.DEFAULT_MODEL;
                case "google" -> GeminiTextModelClient.DEFAULT_MODEL;
                case "deepseek" -> DeepSeekTextModelClient.DEFAULT_MODEL;
                case "minimax" -> "MiniMax-M2.7";
                default -> "gpt-5.4";
            };
            String recProto = ("minimax".equals(provider) || "deepseek".equals(provider))
                    ? ("minimax".equals(provider) ? "MESSAGES" : "CHAT_COMPLETIONS")
                    : "RESPONSES";
            int recCtx = AssistantConnection.defaultContextTokens(provider);
            ObjectNode pd = object()
                    .put("provider", provider)
                    .put("defaultProtocol", AssistantConnection.defaultProtocol(provider))
                    .put("recommendedModel", recModel)
                    .put("recommendedProtocol", recProto)
                    .put("recommendedContextTokens", recCtx);
            pd.set("configuredProviders", configuredProviders);
            pd.set("maskedApiKeys", maskedKeys);
            pd.set("stageRouting", stageRouting);
            d.set("providerDefaults", pd);
            d.put("materialCount",tx.count("material"));
            d.put("topicHasNext",topics.size()>size);
            d.set("topics",mapper.valueToTree(topics.subList(0,Math.min(size,topics.size()))));
            d.set("materials",mapper.valueToTree(materialPage(tx,size,start,"","","","updated",sourceIndex)));
            var tasks=d.putArray("tasks"); tx.dashboardTasks(size,start).forEach(task->tasks.add(publicTask(task)));
            var drafts=d.putArray("drafts");
            for(var draft:tx.topicRecords("draft",null,size,start)) {
                var changes=AssistantEvidence.changes(tx,draft);
                draft.put("sourcesChanged",changes.path("sourcesChanged").asBoolean());
                draft.set("evidenceChanges",changes.path("evidenceChanges"));
                drafts.add(AssistantPublishing.withDraftSourcePost(tx,DraftNumberChanges.withReport(tx,draft)));
            }
            d.set("writingSkills", mapper.valueToTree(ViralWritingSkills.presets()));
            d.set("style",Optional.ofNullable(tx.get("meta","style")).orElse(object()));
            d.set("preferences",preferences(tx));
            d.set("publications",mapper.valueToTree(tx.topicRecords("publication",null,size,start)));
            List<ObjectNode> unconfirmed = new ArrayList<>(tx.publicationsByStatus("UNCERTAIN").stream().filter(row -> AssistantPublishing.canVerify(row) && tx.publicationOwnerMatches(row, owner.id())).toList());
            for (var row : tx.recordsByStatus("scheduled_delivery", "UNCERTAIN")) {
                if (tx.publicationOwnerMatches(row, owner.id())) unconfirmed.add(row.put("scheduledDelivery", true));
            }
            for (String table : List.of("auto_repost", "auto_rewrite")) {
                for (ObjectNode row : tx.recordsByStatus(table, "UNCERTAIN")) {
                    if (row.path("manual").asBoolean() || !tx.publicationOwnerMatches(row, owner.id())) continue;
                    unconfirmed.add(row.put("autoKind", "auto_rewrite".equals(table) ? "REWRITE" : "REPOST"));
                }
            }
            d.set("unconfirmedPublications",mapper.valueToTree(unconfirmed));
            var retryable = d.putArray("retryableAutoPublications");
            for (String table : List.of("auto_repost", "auto_rewrite")) {
                boolean rewrite = "auto_rewrite".equals(table);
                for (ObjectNode row : tx.retryableAutomaticRecords(table)) {
                    if (!tx.publicationOwnerMatches(row, owner.id())) continue;
                    if (rewrite) {
                        long now = System.currentTimeMillis();
                        ObjectNode material = tx.rewriteMaterial(row.path("materialId").asText(row.path("id").asText()), now);
                        boolean canGenerate = AutoRepostService.canReassessRewrite(tx, material, now);
                        boolean hasText = !row.path("rewrittenText").asText().isBlank();
                        if (!canGenerate && (!hasText || row.path("rewriteSourceNeedsReview").asBoolean() || "JUDGE_FAILED".equals(row.path("status").asText()))) continue;
                        row.put("canReassess", canGenerate && hasText);
                    }
                    retryable.add(row.put("autoKind", rewrite ? "REWRITE" : "REPOST"));
                }
            }
            List<ObjectNode> combinedAutoFeed = new ArrayList<>();
            for (ObjectNode r : tx.ownerActivity("auto_repost", owner.id(), 20)) {
                ObjectNode copy = r.deepCopy();
                if (!copy.has("autoKind")) copy.put("autoKind", "REPOST");
                combinedAutoFeed.add(copy);
            }
            List<ObjectNode> rewrites = tx.ownerActivity("auto_rewrite", owner.id(), 20);
            for (ObjectNode rw : rewrites) {
                ObjectNode copy = rw.deepCopy();
                copy.put("autoKind", "REWRITE");
                if (copy.path("commentText").asText("").isBlank() && !copy.path("rewrittenText").asText("").isBlank()) {
                    copy.put("commentText", copy.path("rewrittenText").asText(""));
                }
                combinedAutoFeed.add(copy);
            }
            combinedAutoFeed.sort(Comparator.comparingLong((ObjectNode n) -> Math.max(
                    n.path("publishedAt").asLong(0L),
                    Math.max(n.path("updatedAt").asLong(0L),
                            Math.max(n.path("evaluatedAt").asLong(0L), n.path("createdAt").asLong(0L))))).reversed());
            d.set("autoReposts", mapper.valueToTree(combinedAutoFeed.stream().limit(20).toList()));
            d.set("autoRewrites", mapper.valueToTree(rewrites));
            d.set("observations",mapper.valueToTree(tx.topicRecords("observation",null,size,start)));
            d.set("followers",mapper.valueToTree(tx.page("followers",size,start)));
            return d;
        });
        long afterRead = System.nanoTime();
        out.set("sources",mapper.valueToTree(sources.list()));
        var sampleCoverage=sources.styleSamples().path("coverage");
        var style=(ObjectNode)out.path("style");
        style.put("sampleCount",sampleCoverage.path("collected").asInt()).set("coverage",sampleCoverage);
        out.set("history",sources.history());
        out.set("storage",store.storage());
        if (piAuthStatus != null) out.set("piAgent", piAuthStatus);
        if (livePublishHealth != null) {
            boolean hasAuthRequiredItem = false;
            for (JsonNode item : out.path("autoReposts")) {
                if ("AUTH_REQUIRED".equals(item.path("status").asText())) {
                    hasAuthRequiredItem = true;
                    break;
                }
            }
            boolean hasActiveAutoSource = false;
            for (JsonNode src : out.path("sources")) {
                if ("ACTIVE".equals(src.path("status").asText())
                        && (src.path("autoRepostEnabled").asBoolean(false)
                            || src.path("autoRewriteEnabled").asBoolean(false))) {
                    hasActiveAutoSource = true;
                    break;
                }
            }
            boolean writeOk = livePublishHealth.writeAuthorized();
            boolean expired = !writeOk && (livePublishHealth.invalidated() || hasAuthRequiredItem);
            boolean required = !writeOk && (expired || (out.path("settings").path("enabled").asBoolean(false)
                    && out.path("settings").path("collectionEnabled").asBoolean(false)
                    && hasActiveAutoSource));
            String msg = "";
            if (expired) {
                msg = !livePublishHealth.invalidationReason().isBlank()
                        ? livePublishHealth.invalidationReason()
                        : "X 发推授权已失效，自动引用转发已暂停，请重新完成二次授权";
            } else if (required) {
                msg = "自动引用转发已开启，需完成 X 发推二次授权后才可自动发推";
            }
            out.putObject("publishAuth")
                    .put("writeAuthorized", writeOk)
                    .put("mediaWriteAuthorized", livePublishHealth.mediaWriteAuthorized())
                    .put("offlineRefreshable", livePublishHealth.offlineRefreshable())
                    .put("expired", expired)
                    .put("required", required)
                    .put("message", msg);
        }
        if (budgetGuard != null) out.set("upstreamBudget", mapper.valueToTree(budgetGuard.snapshotMetrics()));
        long finished = System.nanoTime();
        log.info("assistant_dashboard request_id={} limit={} auth_ms={} purge_ms={} reconcile_ms={} records_ms={} summary_ms={} elapsed_ms={}",
                MDC.get("requestId"), size, TimeUnit.NANOSECONDS.toMillis(beforePurge - started),
                TimeUnit.NANOSECONDS.toMillis(afterPurge - beforePurge), TimeUnit.NANOSECONDS.toMillis(beforeRead - afterPurge),
                TimeUnit.NANOSECONDS.toMillis(afterRead - beforeRead), TimeUnit.NANOSECONDS.toMillis(finished - afterRead),
                TimeUnit.NANOSECONDS.toMillis(finished - started));
        return out;
    }

    @PostMapping("/settings")
    public ObjectNode updateSettings(@RequestBody ObjectNode body) {
        var interrupted = new LinkedHashMap<String,String>();
        Boolean chatGptReady = (body.has("provider") || body.has("apiKeys"))
                ? resolvePrecheckedChatGptReady(piJudge != null ? piJudge.checkAuth(false) : null)
                : null;
        ObjectNode updated = store.tx(tx->{
            var config=settings(tx);
            var previous=config.deepCopy();
            if(body.has("version")) expect(config,body);
            if(body.has("provider")) {
                AssistantConnection.switchProvider(tx,config,body.path("provider").asText(""),environment,chatGptReady);
                config.put("providerManuallySelected", true);
            }
            for(String key:List.of("enabled","collectionEnabled","modelEnabled","postPolishEnabled")) if(body.has(key)) {
                if(!body.path(key).isBoolean()) throw new IllegalArgumentException(key+" 必须是布尔值");
                config.put(key,body.get(key).asBoolean());
            }
            if (body.has("postPolishPrompt")) {
                String polishPrompt = body.path("postPolishPrompt").asText("").strip();
                if (polishPrompt.codePointCount(0, polishPrompt.length()) > 3000) {
                    throw new IllegalArgumentException("二次改写提示词过长（最多 3000 字）");
                }
                config.put("postPolishPrompt", polishPrompt);
            }
            for(String key:List.of("model","researchModel")) if(body.has(key)) {
                String value=body.path(key).asText("").strip();
                if(value.length()>200) throw new IllegalArgumentException("模型名称过长");
                config.put(key,value);
            }
            for(String key:List.of("protocol","researchProtocol")) if(body.has(key)) {
                var p=body.path(key).asText("").toUpperCase(Locale.ROOT);
                if(!Set.of("CHAT_COMPLETIONS","RESPONSES","MESSAGES").contains(p)) throw new IllegalArgumentException("无效的模型协议");
                config.put(key,p);
            }
            bounded(config,body,"intervalMinutes",1,1440); bounded(config,body,"valueWeight",0,100); bounded(config,body,"threshold",0,100);
            bounded(config,body,"contextTokens",0,10_000_000); bounded(config,body,"researchContextTokens",0,10_000_000);
            bounded(config,body,"timeoutSeconds",1,600); bounded(config,body,"maxOutputTokens",1,100_000);
            bounded(config,body,"researchTimeoutSeconds",1,600); bounded(config,body,"researchMaxOutputTokens",1,100_000);
            if (body.has("apiKeys") && body.path("apiKeys").isObject()) {
                ObjectNode existingSecrets = Optional.ofNullable(tx.get("secret", "api_keys"))
                        .map(ObjectNode::deepCopy)
                        .orElseGet(AssistantStore::object);
                JsonNode incomingKeys = body.path("apiKeys");
                boolean secretChanged = false;
                for (var entry : List.of(
                        Map.entry("openai", "openaiApiKey"),
                        Map.entry("google", "googleApiKey"),
                        Map.entry("deepseek", "deepseekApiKey"),
                        Map.entry("minimax", "minimaxApiKey"),
                        Map.entry("commandcode", "commandcodeApiKey")
                )) {
                    if (incomingKeys.has(entry.getKey())) {
                        String val = incomingKeys.path(entry.getKey()).asText("").strip();
                        if (val.length() > 512) throw new IllegalArgumentException(entry.getKey() + " API Key 过长");
                        if ("__CLEAR__".equals(val)) {
                            existingSecrets.remove(entry.getValue());
                            secretChanged = true;
                        } else if (!val.isBlank() && !val.contains("••••")) {
                            existingSecrets.put(entry.getValue(), val);
                            secretChanged = true;
                        }
                    }
                }
                if (secretChanged) {
                    tx.put("secret", "api_keys", existingSecrets);
                    int nextConnVer = AssistantConnection.recordServerConnectionChange(tx, environment, chatGptReady);
                    config.put("connectionVersion", nextConnVer);
                }
            }
            if (body.has("moduleConfigs") && body.path("moduleConfigs").isObject()) {
                config.set("moduleConfigs", validatedModuleConfigs(body.path("moduleConfigs")));
            }
            if(body.has("bindings")) config.set("bindings",validatedBindings(body.path("bindings")));
            if (body.has("scoreWeights")) {
                var weights = ContentIntelligenceEngine.scoreWeights(body.path("scoreWeights"));
                config.set("scoreWeights", mapper.valueToTree(weights));
            }
            ObjectNode saved = tx.put("meta","settings",config);
            blockChangedProviderTasks(tx, previous, saved, interrupted);
            if (autoRepostService != null
                    && (body.has("postPolishEnabled") || body.has("postPolishPrompt")
                        || body.has("moduleConfigs") || body.has("apiKeys"))) {
                autoRepostService.clearPreviewCache();
            }
            return saved.deepCopy()
                    .put("postPolishEnabled", AssistantWorkflow.isPostPolishEnabled(saved))
                    .put("postPolishPrompt", AssistantWorkflow.resolvePostPolishPrompt(saved));
        });
        if (worker != null) interrupted.forEach(worker::interruptAttempt);
        return updated;
    }

    @PostMapping("/polish-prompt")
    public ObjectNode savePolishPrompt(@RequestBody(required = false) ObjectNode body) {
        ObjectNode req = body == null ? object() : body;
        boolean resetDefault = req.path("resetDefault").asBoolean(false);
        ObjectNode updated = store.tx(tx -> {
            ObjectNode config = settings(tx).deepCopy();
            if (req.has("postPolishEnabled")) {
                if (!req.path("postPolishEnabled").isBoolean()) {
                    throw new IllegalArgumentException("postPolishEnabled 必须是布尔值");
                }
                config.put("postPolishEnabled", req.get("postPolishEnabled").asBoolean());
            } else if (!config.has("postPolishEnabled")) {
                config.put("postPolishEnabled", true);
            }
            if (resetDefault) {
                config.put("postPolishPrompt", OwnerQuoteStyleDistiller.DEFAULT_POST_POLISH_PROMPT);
            } else if (req.has("postPolishPrompt")) {
                String prompt = req.path("postPolishPrompt").asText("").strip();
                if (prompt.codePointCount(0, prompt.length()) > 3000) {
                    throw new IllegalArgumentException("二次改写提示词过长（最多 3000 字）");
                }
                config.put("postPolishPrompt", prompt);
            } else if (!config.has("postPolishPrompt")) {
                config.put("postPolishPrompt", OwnerQuoteStyleDistiller.DEFAULT_POST_POLISH_PROMPT);
            }
            return tx.put("meta", "settings", config);
        });
        if (autoRepostService != null) {
            autoRepostService.clearPreviewCache();
        }
        return object()
                .put("postPolishEnabled", AssistantWorkflow.isPostPolishEnabled(updated))
                .put("postPolishPrompt", AssistantWorkflow.resolvePostPolishPrompt(updated))
                .put("settingsVersion", updated.path("version").asInt(0));
    }
    private static String resolveConfiguredStageProvider(JsonNode config, String module, String fallback) {
        String p = config == null ? "" : config.path("moduleConfigs").path(module).path("provider").asText("").strip();
        return AssistantConnection.isSupportedProvider(p) ? AssistantConnection.normalizeProvider(p) : fallback;
    }

    private static String resolveConfiguredStageModel(JsonNode config, String module, String fallback) {
        String m = config == null ? "" : config.path("moduleConfigs").path(module).path("model").asText("").strip();
        return m.isBlank() ? fallback : m;
    }

    private static ObjectNode validatedModuleConfigs(JsonNode value) {
        if (!value.isObject()) throw new IllegalArgumentException("moduleConfigs 必须是对象");
        Set<String> modules = Set.of("collection", "search", "generation", "repost");
        var out = object();
        value.fields().forEachRemaining(entry -> {
            String mod = entry.getKey().toLowerCase(Locale.ROOT);
            if (!modules.contains(mod) || !entry.getValue().isObject()) {
                throw new IllegalArgumentException("无效的模块配置: " + entry.getKey());
            }
            JsonNode node = entry.getValue();
            var clean = object();
            if (node.has("provider") && !node.path("provider").asText("").isBlank()) {
                clean.put("provider", AssistantConnection.normalizeProvider(node.path("provider").asText("")));
            }
            if (node.has("model")) {
                String m = node.path("model").asText("").strip();
                if (m.length() > 200) throw new IllegalArgumentException(mod + " 模型名称过长");
                if (!m.isBlank()) clean.put("model", m);
            }
            out.set(mod, clean);
        });
        return out;
    }

    private static void bounded(ObjectNode config,ObjectNode body,String key,int min,int max) {
        if(!body.has(key)) return;
        var n=body.get(key);
        if(!n.isIntegralNumber() || !n.canConvertToInt() || n.asInt()<min || n.asInt()>max) throw new IllegalArgumentException(key+" 范围为 "+min+"–"+max);
        config.put(key,n.asInt());
    }

    private static ObjectNode validatedBindings(JsonNode value) {
        if(!value.isObject()) throw new IllegalArgumentException("bindings 必须是对象");
        Set<String> roles=Set.of("CLASSIFY","SCORE","STYLE","RESEARCH","DRAFT","OPTIMIZE");
        Set<String> fields=Set.of("model","protocol","contextTokens","timeoutSeconds","maxOutputTokens");
        var result=object();
        value.fields().forEachRemaining(entry->{
            String role=entry.getKey().toUpperCase(Locale.ROOT);
            if(!roles.contains(role) || !entry.getValue().isObject()) throw new IllegalArgumentException("无效的模型角色绑定: "+entry.getKey());
            var clean=object();
            entry.getValue().fields().forEachRemaining(field->{
                if(!fields.contains(field.getKey())) throw new IllegalArgumentException(role+" 包含未知字段: "+field.getKey());
                switch(field.getKey()) {
                    case "model" -> {
                        String model=field.getValue().asText("").strip();
                        if(model.isBlank() || model.length()>200) throw new IllegalArgumentException(role+" model 无效");
                        clean.put("model",model);
                    }
                    case "protocol" -> {
                        String protocol=field.getValue().asText("").toUpperCase(Locale.ROOT);
                        if(!Set.of("CHAT_COMPLETIONS","RESPONSES","MESSAGES").contains(protocol)) throw new IllegalArgumentException(role+" protocol 无效");
                        clean.put("protocol",protocol);
                    }
                    case "contextTokens" -> putBounded(clean,field.getKey(),field.getValue(),1024,10_000_000,role);
                    case "timeoutSeconds" -> putBounded(clean,field.getKey(),field.getValue(),1,600,role);
                    case "maxOutputTokens" -> putBounded(clean,field.getKey(),field.getValue(),1,100_000,role);
                }
            });
            result.set(role,clean);
        });
        return result;
    }

    private static void putBounded(ObjectNode target,String key,JsonNode value,int min,int max,String role) {
        if(!value.isIntegralNumber() || !value.canConvertToInt() || value.asInt()<min || value.asInt()>max)
            throw new IllegalArgumentException(role+" "+key+" 范围为 "+min+"–"+max);
        target.put(key,value.asInt());
    }

    @PostMapping("/preferences")
    public ObjectNode updatePreferences(@RequestBody ObjectNode body) {
        return store.tx(tx->{ var prefs=preferences(tx); expect(prefs,body);
            if(!body.path("text").isTextual()) throw new IllegalArgumentException("偏好必须是文字");
            return tx.put("meta","preferences",object().put("text",body.path("text").asText()));
        });
    }
    @PostMapping("/preferences/reset")
    public ObjectNode resetPrefs(@RequestBody(required=false) ObjectNode body) {
        return store.tx(tx->resetPreferences(tx, body == null ? object() : body));
    }
    @PostMapping("/style")
    public ObjectNode updateStyle(@RequestBody ObjectNode body) {
        return store.tx(tx->reviseStyle(tx, body));
    }
    @PostMapping("/sources") public Object add(@RequestBody ObjectNode body) {
        String raw = field(body, "input");
        Integer explicitTier = null;
        if (body.has("intervalMinutes")) {
            if (!body.path("intervalMinutes").isIntegralNumber()) {
                throw new IllegalArgumentException("intervalMinutes 必须是整数");
            }
            explicitTier = SourceCollector.validateTierMinutes(body.path("intervalMinutes").asInt());
        }
        List<String> tokens = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String part : SOURCE_BATCH_DELIMITERS.split(raw)) {
            String trimmed = part == null ? "" : part.strip();
            if (trimmed.isEmpty()) continue;
            String dedupKey = normalizeSourceDedupKey(trimmed);
            if (seen.add(dedupKey)) tokens.add(trimmed);
        }
        if (tokens.isEmpty()) throw new IllegalArgumentException("缺少 input");
        if (tokens.size() == 1) {
            return explicitTier == null ? sources.add(tokens.get(0)) : sources.add(tokens.get(0), explicitTier);
        }
        var added = mapper.createArrayNode();
        var errors = mapper.createArrayNode();
        for (String token : tokens) {
            try {
                added.add(explicitTier == null ? sources.add(token) : sources.add(token, explicitTier));
            } catch (RuntimeException e) {
                errors.add(object().put("input", token).put("error", e.getMessage() == null ? "添加失败" : e.getMessage()));
            }
        }
        var summary = object().put("addedCount", added.size());
        summary.set("added", added);
        summary.set("errors", errors);
        return summary;
    }

    private static String normalizeSourceDedupKey(String raw) {
        String s = raw.strip();
        if (s.startsWith("http://") || s.startsWith("https://")) {
            try {
                String path = java.net.URI.create(s).getPath();
                if (path != null) {
                    String[] segs = path.split("/");
                    if (segs.length > 1 && !segs[1].isBlank()) s = segs[1];
                }
            } catch (IllegalArgumentException ignored) {}
        }
        if (s.startsWith("@")) s = s.substring(1);
        return s.toLowerCase(Locale.ROOT);
    }
    @PostMapping("/sources/{id}/config")
    public Object updateSourceConfig(@PathVariable String id, @RequestBody ObjectNode body) {
        ObjectNode updated = sources.updateConfig(id, body);
        if (autoRepostService != null) {
            autoRepostService.clearPreviewCache();
        }
        return updated;
    }

    @PostMapping("/sources/{sourceKey}/timeline")
    public ObjectNode previewSourceTimeline(@PathVariable String sourceKey, @RequestBody(required = false) ObjectNode body,
                                            @RequestAttribute("assistantOwner") AuthenticatedXUser owner) {
        if (autoRepostService == null) {
            throw new XDataProviderException(503, "自动引用转发预览服务未启用");
        }
        return checkedQuotePreview(owner, autoRepostService.authorTimeline(sourceKey, body == null ? object() : body));
    }

    @PostMapping("/sources/{sourceKey}/evaluate-once")
    public ObjectNode evaluateSourceOnce(@PathVariable String sourceKey, @RequestBody(required = false) ObjectNode body,
                                         @RequestAttribute("assistantOwner") AuthenticatedXUser owner) {
        if (autoRepostService == null) {
            throw new XDataProviderException(503, "自动引用转发预览服务未启用");
        }
        return checkedQuotePreview(owner, autoRepostService.evaluateAuthorOnce(sourceKey, body == null ? object() : body));
    }

    @PostMapping("/sources/{sourceKey}/repost-preview")
    public ObjectNode previewSourceRepost(@PathVariable String sourceKey, @RequestBody(required = false) ObjectNode body,
                                          @RequestAttribute("assistantOwner") AuthenticatedXUser owner) {
        if (autoRepostService == null) {
            throw new XDataProviderException(503, "自动引用转发预览服务未启用");
        }
        return checkedQuotePreview(owner, autoRepostService.previewRepost(sourceKey, body == null ? object() : body));
    }

    private ObjectNode checkedQuotePreview(AuthenticatedXUser owner, ObjectNode result) {
        String accountId = com.xops.hub.model.AuthorIdentity.trustedId(result.at("/owner/accountId").asText(""));
        if (!owner.id().equals(accountId) || !store.isOwner(owner.id()))
            throw new XDataProviderException(403, "当前发布账号绑定已变更");
        return result;
    }

    @PostMapping("/sources/{sourceKey}/rewrite-preview")
    public ObjectNode previewSourceRewrite(@PathVariable String sourceKey, @RequestBody(required = false) ObjectNode body) {
        if (autoRepostService == null) {
            throw new XDataProviderException(503, "洗稿预览服务未启用");
        }
        return autoRepostService.previewRewrite(sourceKey, body == null ? object() : body);
    }

    @PostMapping("/sources/{sourceKey}/publish-quote")
    public ObjectNode publishManualQuote(
            @PathVariable String sourceKey,
            @RequestBody(required = false) ObjectNode body,
            HttpServletRequest request
    ) {
        if (autoRepostService == null) {
            throw new XDataProviderException(503, "自动引用转发服务未启用");
        }
        var owner = (AuthenticatedXUser) request.getAttribute("assistantOwner");
        return autoRepostService.publishManualQuote(owner.id(), owner.username(), sourceKey, body == null ? object() : body);
    }
    @PostMapping("/sources/{id}/{action}") public Object change(@PathVariable String id,@PathVariable String action) { return sources.change(id,action); }

    @PostMapping("/research") @ResponseStatus(HttpStatus.ACCEPTED)
    public ObjectNode researchTask(@RequestBody ObjectNode b) {
        if (b != null && b.path("materialId").asText("").isBlank()
                && (!b.path("url").asText("").isBlank() || !b.path("link").asText("").isBlank())) {
            return (ObjectNode) researchLink(b).path("task");
        }
        return publicTask(store.tx(tx->tx.displayTopic("task",research(tx,b))));
    }

    @PostMapping("/research-link")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ObjectNode researchLink(@RequestBody ObjectNode body) {
        if (body == null) throw new IllegalArgumentException("请求内容不能为空");
        String rawUrl = !body.path("url").asText("").isBlank()
                ? body.path("url").asText("")
                : body.path("link").asText("");
        ParsedLinkInput parsed = parseLinkInput(rawUrl);
        String mode = body.path("mode").asText("RESEARCH").strip().toUpperCase(Locale.ROOT);
        boolean fastMode = "FAST".equals(mode);
        boolean regenerate = body.path("regenerate").asBoolean(false);
        String replayKind = fastMode ? "LINK_DRAFT" : "LINK_RESEARCH";

        ObjectNode replayed = store.tx(tx -> tx.displayTopic("task",replay(tx, replayKind, body)));
        if (replayed != null) {
            ObjectNode pub = publicTask(replayed);
            return object()
                    .put("topicId", pub.path("topicId").asText(""))
                    .put("materialId", pub.path("materialId").asText(""))
                    .put("sourceUrl", parsed.normalizedUrl())
                    .set("task", pub);
        }

        ObjectNode resolvedMaterial;
        if (parsed.xTweetId() != null) {
            String tweetId = parsed.xTweetId();
            ObjectNode existingMat = regenerate ? null : store.tx(tx -> tx.get("material", tweetId));
            if (existingMat != null && !AssistantTopics.text(existingMat).isBlank()) {
                resolvedMaterial = existingMat;
            } else {
                resolvedMaterial = sources.fetchTweetMaterialById(tweetId);
            }
        } else {
            TextSourceReader.ReadResult read;
            if (intelligence != null) {
                read = intelligence.readPublicUrl(parsed.uri());
            } else {
                SafeHttpTextSourceReader fallbackReader = new SafeHttpTextSourceReader(
                        environment == null ? null : environment.getProperty(SafeHttpTextSourceReader.DOH_URL_ENV));
                try {
                    SafeHttpTextSourceReader.validatePublicUri(parsed.uri());
                } catch (java.io.IOException e) {
                    throw new XDataProviderException(422, "无法解析该链接域名：" + parsed.uri().getHost());
                }
                read = fallbackReader.read(parsed.uri());
            }
            if (read.status() != TextSourceReader.Status.READ || read.text().isBlank()) {
                String detail = read.detail() == null || read.detail().isBlank() ? read.status().name() : read.detail();
                throw new XDataProviderException(422, "无法读取该链接的公开正文内容（" + detail + "），请确认链接无需登录且包含可读文字");
            }
            resolvedMaterial = buildWebLinkMaterial(parsed.normalizedUrl(), read, System.currentTimeMillis());
        }

        String bodyDigest = digest(body);
        String reqKey = field(body, "clientRequestId");
        return store.tx(tx -> {
            ObjectNode material = retainWebImportKey(tx, resolvedMaterial, parsed.normalizedUrl());
            String topicId = ingestDirectLinkMaterial(tx, material);
            String materialId = material.path("id").asText("");
            ObjectNode researchReq = body.deepCopy().put("materialId", materialId);
            researchReq.remove(List.of("url", "link"));
            ObjectNode task = research(tx, researchReq);
            tx.put("accept", replayKind + "/" + reqKey, object()
                    .put("digest", bodyDigest)
                    .put("taskId", task.path("id").asText("")));
            ObjectNode pubTask = publicTask(tx.displayTopic("task",task));
            ObjectNode topic = tx.get("topic", topicId);
            return object()
                    .put("topicId", topicId)
                    .put("materialId", materialId)
                    .put("sourceUrl", resolvedMaterial.path("sourceUrl").asText(parsed.normalizedUrl()))
                    .put("title", topic != null ? topic.path("title").asText("") : resolvedMaterial.path("text").asText(""))
                    .set("task", pubTask);
        });
    }

    @PostMapping("/pi-agent/verify")
    public ObjectNode verifyPiAgent() {
        return piJudge == null
                ? object().put("ready", false).put("status", "UNAVAILABLE").put("message", "PI Agent 判定组件未启用")
                : piJudge.checkAuth(true);
    }

    @PostMapping("/auto-reposts/{materialId}/retry")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ObjectNode retryAutoRepost(@PathVariable String materialId,
            @RequestParam(required = false) AutoRepostService.AutoPublishMode mode,
            @RequestParam(defaultValue = "false") boolean reassess) {
        if (autoRepostService == null) {
            throw new XDataProviderException(503, "自动引用转发服务未启用");
        }
        return reassess ? autoRepostService.retry(materialId, mode, true) : autoRepostService.retry(materialId, mode);
    }

    @PostMapping("/auto-reposts/{materialId}/verify")
    public ObjectNode verifyAutomaticPublication(@PathVariable String materialId, @RequestParam AutoRepostService.AutoPublishMode mode,
                                                @RequestBody ObjectNode decision, HttpServletRequest request) {
        if (autoRepostService == null) throw new XDataProviderException(503, "自动发布服务未启用");
        var owner = (AuthenticatedXUser) request.getAttribute("assistantOwner");
        return autoRepostService.verifyAutomaticPublication(owner.id(), materialId, mode, decision);
    }

    @PostMapping("/capabilities/verify") @ResponseStatus(HttpStatus.ACCEPTED)
    public ObjectNode verify(@RequestBody ObjectNode b) { return publicTask(store.tx(tx->requestTask(tx,"VERIFY",b,object()))); }

    @PostMapping("/style/refresh") @ResponseStatus(HttpStatus.ACCEPTED)
    public ObjectNode refreshStyle(@RequestBody ObjectNode b) { return publicTask(store.tx(tx->requestTask(tx,"COLLECT_STYLE",b,object()))); }

    @PostMapping("/history/retry")
    public ObjectNode retryHistory() { return sources.retryHistoryNow(); }

    @GetMapping("/tasks/{id}") public ObjectNode task(@PathVariable String id) {return publicTask(store.tx(t->t.displayTopic("task",AssistantTopics.required(t,"task",id))));}
    @PostMapping("/tasks/{id}/{action}") public ObjectNode transitionTask(@PathVariable String id,@PathVariable String action) {
        var task=store.tx(t->t.displayTopic("task",transition(t,id,action)));
        if(action.equals("cancel")) worker.interrupt(id);
        return publicTask(task);
    }
    @PostMapping("/drafts/{id}/save") public ObjectNode save(@PathVariable String id,@RequestBody ObjectNode b) {
        return store.tx(tx->AssistantPublishing.withDraftSourcePost(tx,tx.displayTopic("draft",saveDraft(tx,id,b))));
    }
    @PostMapping("/drafts/{id}/adopt") public ObjectNode adopt(@PathVariable String id,@RequestBody ObjectNode body) {
        return store.tx(tx -> AssistantPublishing.withDraftSourcePost(tx,tx.displayTopic("draft",adoptDraft(tx,id,body))));
    }
    @PostMapping("/drafts/{id}/optimize") @ResponseStatus(HttpStatus.ACCEPTED)
    public ObjectNode improve(@PathVariable String id,@RequestBody ObjectNode b) {return publicTask(store.tx(tx->tx.displayTopic("task",optimize(tx,id,b))));}
    @GetMapping("/drafts/{id}/versions") public List<ObjectNode> versions(@PathVariable String id) {
        return store.tx(tx->tx.versions("draft",id).stream().map(draft->AssistantPublishing.withDraftSourcePost(tx,DraftNumberChanges.withReport(tx,draft))).toList());
    }
    @PostMapping("/drafts/{id}/update-scheduled")
    public Object update(@PathVariable String id,@RequestBody ObjectNode b,HttpServletRequest r) {
        var owner=(AuthenticatedXUser)r.getAttribute("assistantOwner");
        return publishing.update(owner.id(),owner.username(),id,b);
    }
    @PostMapping("/drafts/{id}/publish-now")
    public ObjectNode publishNow(@PathVariable String id, @RequestBody ObjectNode b, HttpServletRequest r) {
        var owner = (AuthenticatedXUser) r.getAttribute("assistantOwner");
        return publishing.publishNow(owner.id(), owner.username(), id, b);
    }
    @PostMapping("/topics/{id}/confirm")
    public ObjectNode confirm(@PathVariable String id, @RequestBody(required=false) ObjectNode body) {
        return store.tx(tx->confirmTopic(tx, id, body == null ? object() : body));
    }

    @PostMapping("/publications/{id}/verify")
    public ObjectNode verifyPublication(@PathVariable String id, @RequestBody ObjectNode body, HttpServletRequest r) {
        var owner = (AuthenticatedXUser) r.getAttribute("assistantOwner");
        if (autoRepostService != null) autoRepostService.requireReceiptReady(id);
        return publishing.verifyPublication(owner.id(), id, body);
    }
    @PostMapping("/scheduled-publications/{id}/verify")
    public ObjectNode verifyScheduledPublication(@PathVariable String id, @RequestBody ObjectNode body, HttpServletRequest r) {
        var owner = (AuthenticatedXUser) r.getAttribute("assistantOwner");
        return publishing.verifyScheduledPublication(owner.id(), id, body);
    }
    @GetMapping("/topics/{id}/detail")
    public ObjectNode topicDetail(@PathVariable String id) {
        return store.readCommitted(tx->{
            var sourceIndex = buildSourceIndex(tx);
            var topic=AssistantTopics.required(tx,"topic",id);
            var result=object();
            var materials=result.putArray("materials");
            Map<String,ObjectNode> byId = new HashMap<>();
            for (var mid : topic.path("materialIds")) {
                var mat = AssistantTopics.required(tx,"material",mid.asText()).put("topicId",id);
                byId.put(mid.asText(), mat);
                materials.add(mat);
            }
            enrichTopicAuthors(topic, sourceIndex, byId);
            result.set("topic",topic);
            var tasks=result.putArray("tasks");
            tx.topicRecords("task",id,-1,0).forEach(t->tasks.add(publicTask(t)));
            result.set("publications",mapper.valueToTree(tx.topicDetailPublications(id)));
            result.set("observations",mapper.valueToTree(tx.topicRecords("observation",id,-1,0)));
            var drafts=tx.topicRecords("draft",id,-1,0);
            topic.put("draftCount", drafts.size());
            drafts.sort(Comparator.comparingLong((ObjectNode d)->d.path("updatedAt").asLong()).reversed());
            for(var draft:drafts) {
                var changes=AssistantEvidence.changes(tx,draft);
                draft.put("sourcesChanged",changes.path("sourcesChanged").asBoolean());
                draft.set("evidenceChanges",changes.path("evidenceChanges"));
                AssistantPublishing.withDraftSourcePost(tx,DraftNumberChanges.withReport(tx,draft));
            }
            result.set("drafts",mapper.valueToTree(drafts));
            return result;
        });
    }

    @PostMapping("/topics/move")
    public ObjectNode move(@RequestBody ObjectNode b) {
        List<String> ids=new ArrayList<>(); b.path("materialIds").forEach(v->{if(!ids.contains(v.asText()))ids.add(v.asText());});
        String target=b.path("targetTopicId").asText("").strip();
        return store.tx(tx->{
            if(!target.isEmpty()) AssistantTopics.required(tx,"topic",target);
            String dest=target.isEmpty()?id():target;
            AssistantTopics.move(tx,ids,dest,b.path("versions"),"OWNER").forEach(t->score(tx,t));
            return AssistantTopics.required(tx,"topic",dest);
        });
    }
    private static int limit(int n) {return Math.max(1,Math.min(n,200));}
    @GetMapping("/topics")
    public List<ObjectNode> topics(@RequestParam(defaultValue="100") int limit,@RequestParam(defaultValue="0") int offset,
                                   @RequestParam(defaultValue="") String q,@RequestParam(defaultValue="") String username,
                                   @RequestParam(defaultValue="") String status,@RequestParam(defaultValue="") String tag,
                                   @RequestParam(defaultValue="score") String sort) {
        purgeExpired();
        return store.readCommitted(t->topicPage(t,limit(limit),Math.max(0,offset),q,username,status,tag,
                settings(t).path("threshold").asInt(80),sort,buildSourceIndex(t)));
    }
    @GetMapping("/materials")
    public List<ObjectNode> materials(@RequestParam(defaultValue="100") int limit,@RequestParam(defaultValue="0") int offset,
                                      @RequestParam(defaultValue="") String q,@RequestParam(defaultValue="") String username,
                                      @RequestParam(defaultValue="") String status,@RequestParam(defaultValue="published") String sort) {
        purgeExpired();
        return store.readCommitted(t->materialPage(t,limit(limit),Math.max(0,offset),q,username,status,sort,buildSourceIndex(t)));
    }
    private static List<ObjectNode> materialPage(AssistantStore.Tx tx,int size,int start,String q,String user,String status,
            String sort, Map<String,ObjectNode> sourceIndex) {
        var rows=tx.materials(size,start,q,user,status,sort);
        Set<String> ids = new LinkedHashSet<>();
        for (var row : rows) ids.add(row.path("id").asText());
        var membership = tx.recordsById("membership", ids);
        for(var m:rows) {
            var link = membership.get(m.path("id").asText());
            m.put("topicId", link == null ? "" : link.path("topicId").asText());
            enrichMaterialAuthor(m,sourceIndex);
        }
        return rows;
    }

    private static List<ObjectNode> topicPage(AssistantStore.Tx tx,int size,int start,String q,String user,String status,
            String tag,int threshold,String sort, Map<String,ObjectNode> sourceIndex) {
        var rows=tx.topics(size,start,q,user,status,tag,threshold,sort);
        Set<String> ids = new LinkedHashSet<>();
        for (var topic : rows) {
            for (var mid : topic.path("materialIds")) ids.add(mid.asText(""));
        }
        var materials = tx.recordsById("material", ids);
        for(var t:rows) enrichTopicAuthors(t,sourceIndex,materials);
        return rows;
    }

    private static Map<String, ObjectNode> buildSourceIndex(AssistantStore.Tx tx) {
        Map<String, ObjectNode> index = new HashMap<>();
        for (ObjectNode src : tx.all("source")) {
            String aid = src.path("authorId").asText(src.path("id").asText(""));
            String uname = src.path("username").asText("").toLowerCase(Locale.ROOT);
            if (!aid.isBlank()) index.put("id:" + aid, src);
            if (!uname.isBlank()) index.put("u:" + uname, src);
        }
        return index;
    }

    private static ObjectNode enrichMaterialAuthor(ObjectNode material, Map<String, ObjectNode> sourceIndex) {
        String authorId = material.path("authorId").asText("");
        String username = material.path("username").asText("");
        ObjectNode src = !authorId.isBlank() ? sourceIndex.get("id:" + authorId) : null;
        if (src == null && !username.isBlank()) src = sourceIndex.get("u:" + username.toLowerCase(Locale.ROOT));
        String displayName = material.path("authorName").asText("");
        if (displayName.isBlank() && src != null) displayName = src.path("displayName").asText("");
        if (displayName.isBlank()) displayName = username;
        String avatarUrl = material.path("authorAvatarUrl").asText("");
        if (avatarUrl.isBlank() && src != null) avatarUrl = src.path("avatarUrl").asText("");
        boolean verified = material.path("authorVerified").asBoolean(false)
                || (src != null && src.path("verified").asBoolean(false));
        material.put("authorName", displayName)
                .put("authorAvatarUrl", avatarUrl)
                .put("authorVerified", verified);
        return material;
    }

    private static void enrichTopicAuthors(ObjectNode topic, Map<String, ObjectNode> sourceIndex, Map<String,ObjectNode> materials) {
        var authors = topic.putArray("authors");
        Set<String> seen = new LinkedHashSet<>();
        List<ObjectNode> mats = new ArrayList<>();
        for (JsonNode mid : topic.path("materialIds")) {
            ObjectNode mat = materials.get(mid.asText(""));
            if (mat == null) continue;
            mats.add(mat);
            enrichMaterialAuthor(mat, sourceIndex);
            String uname = mat.path("username").asText("");
            String aid = mat.path("authorId").asText("");
            String key = !aid.isBlank() ? aid : uname.toLowerCase(Locale.ROOT);
            if (key.isBlank() || !seen.add(key)) continue;
            authors.add(object()
                    .put("authorId", aid)
                    .put("username", uname)
                    .put("displayName", mat.path("authorName").asText(uname))
                    .put("avatarUrl", mat.path("authorAvatarUrl").asText(""))
                    .put("verified", mat.path("authorVerified").asBoolean(false)));
        }
        String recId = ViralWritingSkills.recommendSkill(topic, mats);
        topic.put("recommendedSkillId", recId);
        topic.put("recommendedSkillName", ViralWritingSkills.resolveOrDefault(recId).name());
    }
}
