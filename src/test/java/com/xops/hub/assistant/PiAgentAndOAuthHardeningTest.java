package com.xops.hub.assistant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xops.hub.model.AnalyticsReportModels.AuthenticatedXUser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PiAgentAndOAuthHardeningTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void miniMaxGateWithChatGptOAuthWriterChecksAuthAndRoutesToPiInSingleAndBatch(@TempDir Path tempDir) throws Exception {
        Path fakePi = writeExecutable(tempDir.resolve("fake-pi.sh"), "#!/bin/sh\necho ok\n");
        Path fakeCodex = writeExecutable(tempDir.resolve("fake-codex.sh"), "#!/bin/sh\necho ok\n");

        MockEnvironment env = new MockEnvironment()
                .withProperty(AssistantConnection.MINIMAX_KEY_ENV, "mm-secret-test-key")
                .withProperty(PiAgentViralJudge.BACKEND_ENV, "pi")
                .withProperty(PiAgentViralJudge.PI_CLI_PATH_ENV, fakePi.toString())
                .withProperty(PiAgentViralJudge.CODEX_CLI_PATH_ENV, fakeCodex.toString());

        AtomicBoolean piAuthReady = new AtomicBoolean(true);
        List<String> invokedBinaries = new CopyOnWriteArrayList<>();

        PiAgentViralJudge judge = new PiAgentViralJudge(mapper, env, (cmd, stdin, timeout) -> {
            String bin = cmd.get(0);
            if (cmd.size() >= 3 && "auth".equals(cmd.get(1)) && "check".equals(cmd.get(2))) {
                String json = piAuthReady.get()
                        ? "{\"status\":\"ready\",\"reason\":\"ok\"}"
                        : "{\"status\":\"missing\",\"reason\":\"login required\"}";
                return new PiAgentViralJudge.CliResult(0, json, "");
            }
            invokedBinaries.add(bin);
            if (bin.equals(fakePi.toString())) {
                return new PiAgentViralJudge.CliResult(0, "{\"commentText\":\"PI OAuth 生成的高质量中文点评\"}", "");
            }
            throw new AssertionError("Should not invoke codex when PI OAuth is selected: " + cmd);
        });

        String singleGateJson = """
                {
                  "verdict": "VIRAL_REPOST",
                  "viralScore": 91,
                  "factScore": 92,
                  "trendScore": 90,
                  "attentionScore": 90,
                  "credibility": 90,
                  "fitScore": 90,
                  "accountFit": true,
                  "category": "MODEL_RELEASE",
                  "summary": "Model Release",
                  "reason": "Official major release"
                }
                """;
        String batchGateJson = """
                {
                  "selectedMaterialId": "m-1",
                  "items": [
                    {
                      "materialId": "m-1",
                      "verdict": "VIRAL_REPOST",
                      "viralScore": 91,
                      "factScore": 92,
                      "trendScore": 90,
                      "attentionScore": 90,
                      "credibility": 90,
                      "fitScore": 90,
                      "accountFit": true,
                      "category": "MODEL_RELEASE",
                      "summary": "Model Release",
                      "reason": "Official major release"
                    },
                    {
                      "materialId": "m-2",
                      "verdict": "SKIP",
                      "viralScore": 40,
                      "factScore": 50,
                      "trendScore": 40,
                      "attentionScore": 35,
                      "credibility": 60,
                      "fitScore": 50,
                      "accountFit": false,
                      "category": "ROUTINE",
                      "summary": "Minor",
                      "reason": "Not worth reposting"
                    }
                  ]
                }
                """;
        AtomicReference<String> nextMiniMaxJson = new AtomicReference<>(singleGateJson);
        AssistantStore store = new AssistantStore(tempDir.resolve("store"), mapper);
        judge.setHttpTransportForTest((uri, headers, body, timeout) -> {
            ObjectNode reply = mapper.createObjectNode().put("id", "mm-gate-1");
            reply.putArray("choices").addObject().putObject("message").put("content", nextMiniMaxJson.get());
            return new CommandCodeTextModelClient.TransportResponse(200, reply, Map.of());
        }, store);

        PiAgentViralJudge.EvaluationInput singleInput = new PiAgentViralJudge.EvaluationInput(
                "openai", "OpenAI", true,
                "Introducing a brand new developer release with concrete benchmarks.", "", "",
                15L, 50_000L, 1_200L, 300L, 90L,
                75, "", "", "", true,
                null, null, null, false, "", false, "", "", "", List.of(), false
        );

        // 1) PI OAuth ready -> evaluate() must call PI writer (not fall through to Codex)
        PiAgentViralJudge.ViralJudgment singleRes = judge.evaluate(singleInput);
        assertThat(singleRes.shouldRepost()).isTrue();
        assertThat(singleRes.commentText()).contains("PI OAuth");
        assertThat(invokedBinaries).containsExactly(fakePi.toString());

        // 2) PI OAuth ready -> evaluateAccountBatch() with 2 candidates must ALSO call PI writer
        invokedBinaries.clear();
        nextMiniMaxJson.set(batchGateJson);
        PiAgentViralJudge.AccountBatchInput batchInput = new PiAgentViralJudge.AccountBatchInput(
                "openai", "OpenAI", true, 75, "", "", "", true, null, "",
                List.of(
                        new PiAgentViralJudge.BatchCandidateItem("m-1", "Release post A", "", "", 10L, 40_000L, 900L, 200L, 50L, null, null),
                        new PiAgentViralJudge.BatchCandidateItem("m-2", "Release post B", "", "", 20L, 10_000L, 100L, 20L, 5L, null, null)
                ),
                false, "", "", "", List.of(), false
        );
        PiAgentViralJudge.AccountBatchJudgment batchRes = judge.evaluateAccountBatch(batchInput);
        assertThat(batchRes.selectedMaterialId()).isEqualTo("m-1");
        assertThat(batchRes.byMaterialId().get("m-1").shouldRepost()).isTrue();
        assertThat(batchRes.byMaterialId().get("m-1").commentText()).contains("PI OAuth");
        assertThat(invokedBinaries).containsExactly(fakePi.toString());

        // 3) PI OAuth NOT ready -> both evaluate() and evaluateAccountBatch() must fail fast on OAuth check
        invokedBinaries.clear();
        piAuthReady.set(false);
        nextMiniMaxJson.set(singleGateJson);
        assertThatThrownBy(() -> judge.evaluate(singleInput))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ChatGPT OAuth");
        nextMiniMaxJson.set(batchGateJson);
        assertThatThrownBy(() -> judge.evaluateAccountBatch(batchInput))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ChatGPT OAuth");
        assertThat(invokedBinaries).isEmpty();
    }

    @Test
    void defaultRunProcessHandlesLargeStdinTimeoutAndEarlyExitWithoutDeadlock(@TempDir Path tempDir) throws Exception {
        String largeStdin = "A".repeat(160 * 1024); // > 64KB OS pipe buffer

        // Case A: child ignores stdin and sleeps -> must time out promptly without deadlocking on stdin write
        Path sleeperScript = writeExecutable(tempDir.resolve("sleeper.sh"), """
                #!/bin/sh
                sleep 30 &
                sleep 30
                """);
        PiAgentViralJudge judge = new PiAgentViralJudge(mapper, new MockEnvironment());
        long startNs = System.nanoTime();
        assertThatThrownBy(() -> judge.runCli(List.of(sleeperScript.toString()), largeStdin, Duration.ofSeconds(1)))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("超时");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
        assertThat(elapsedMs).isLessThan(5_000L);

        // Case B: child exits immediately with exit code 2 and stderr without reading stdin -> preserves real exitCode & stderr
        Path earlyExitScript = writeExecutable(tempDir.resolve("early-exit.sh"), """
                #!/bin/sh
                echo "explicit stderr failure" >&2
                exit 2
                """);
        PiAgentViralJudge.CliResult exitRes = judge.runCli(List.of(earlyExitScript.toString()), largeStdin, Duration.ofSeconds(5));
        assertThat(exitRes.exitCode()).isEqualTo(2);
        assertThat(exitRes.stderr()).contains("explicit stderr failure");
    }

    @Test
    void piCompletionPassesLargePromptsViaTempFileAndStdinWithoutE2Big(@TempDir Path tempDir) throws Exception {
        Path observedPromptPath = tempDir.resolve("observed-prompt-path.txt");
        Path fakePi = writeExecutable(tempDir.resolve("pi-e2big.sh"), """
                #!/bin/sh
                if [ "$1" = "auth" ] && [ "$2" = "check" ]; then
                  echo '{"status":"ready","reason":"ok"}'
                  exit 0
                fi
                SYS_PATH=""
                while [ "$#" -gt 0 ]; do
                  if [ "$1" = "--system-prompt" ]; then
                    SYS_PATH="$2"
                    shift 2
                    continue
                  fi
                  shift
                done
                printf '%s' "$SYS_PATH" > "$OBSERVED_PROMPT_PATH"
                SYS_BYTES=$(wc -c < "$SYS_PATH" | tr -d ' ')
                STDIN_BYTES=$(wc -c | tr -d ' ')
                echo "{\\"sysBytes\\":${SYS_BYTES},\\"stdinBytes\\":${STDIN_BYTES}}"
                """.replace("$OBSERVED_PROMPT_PATH", observedPromptPath.toString()));

        MockEnvironment env = new MockEnvironment()
                .withProperty(PiAgentViralJudge.BACKEND_ENV, "pi")
                .withProperty(PiAgentViralJudge.PI_CLI_PATH_ENV, fakePi.toString())
                .withProperty(PiAgentViralJudge.PI_AGENT_DIR_ENV, tempDir.resolve("pi-home").toString());

        ChatGptOAuthTextModelClient client = new ChatGptOAuthTextModelClient(mapper, env);
        TextModelClient.ModelBinding binding = new TextModelClient.ModelBinding(
                new TextModelClient.ServiceConnection("chatgpt", URI.create("https://chatgpt.com/"), "CHATGPT_OAUTH", 1L),
                "chatgpt-default", TextModelClient.Protocol.RESPONSES, 200_000, Duration.ofSeconds(15), 2048, "test"
        );
        String largeSystem = "S".repeat(45 * 1024);
        String largeUser = "U".repeat(150 * 1024);

        TextModelClient.ModelResult result = client.complete(
                binding, new TextModelClient.TextRequest(largeSystem, largeUser, true, false));
        var json = mapper.readTree(result.text());
        assertThat(json.path("sysBytes").asInt()).isEqualTo(45 * 1024);
        assertThat(json.path("stdinBytes").asInt()).isEqualTo(150 * 1024);

        // Temp prompt directory created for --system-prompt must be cleaned up after completion
        Path tempPromptFile = Path.of(Files.readString(observedPromptPath, StandardCharsets.UTF_8).strip());
        assertThat(Files.exists(tempPromptFile)).isFalse();
    }

    @Test
    void dashboardAndSettingsProbeOAuthOutsideStoreTxAndShareCache(@TempDir Path tempDir) throws Exception {
        Path counterFile = tempDir.resolve("pi-auth-count.log");
        Path fakePi = writeExecutable(tempDir.resolve("pi-cache.sh"), """
                #!/bin/sh
                echo x >> "$COUNTER_FILE"
                echo '{"status":"ready","reason":"ok"}'
                """.replace("$COUNTER_FILE", counterFile.toString()));

        MockEnvironment env = new MockEnvironment()
                .withProperty(PiAgentViralJudge.BACKEND_ENV, "pi")
                .withProperty(PiAgentViralJudge.PI_CLI_PATH_ENV, fakePi.toString())
                .withProperty(PiAgentViralJudge.PI_AGENT_DIR_ENV, tempDir.resolve("pi-cache-home").toString());

        // 1) Separate static probe calls reuse the shared 30s auth cache
        assertThat(ChatGptOAuthTextModelClient.isOAuthReady(env)).isTrue();
        assertThat(ChatGptOAuthTextModelClient.isOAuthReady(env)).isTrue();
        assertThat(Files.readAllLines(counterFile, StandardCharsets.UTF_8)).hasSize(1);

        // 2) Controller.dashboard() and updateSettings() probe OAuth BEFORE acquiring store.tx lock,
        // and dashboard() invokes checkAuth(false) only once instead of twice.
        AssistantStore store = new AssistantStore(tempDir.resolve("db"), mapper);
        new AssistantConnection(store, env).synchronize();
        SourceCollector sources = mock(SourceCollector.class);
        when(sources.styleSamples()).thenReturn(mapper.createObjectNode());

        AtomicBoolean lockHeldDuringAuthCheck = new AtomicBoolean(false);
        PiAgentViralJudge spyJudge = spy(new PiAgentViralJudge(mapper, env));
        org.mockito.Mockito.doAnswer(inv -> {
            if (Thread.holdsLock(store)) {
                lockHeldDuringAuthCheck.set(true);
            }
            return inv.callRealMethod();
        }).when(spyJudge).checkAuth(false);

        AssistantController controller = new AssistantController(
                store, sources, mock(AssistantWorker.class), mock(AssistantPublishing.class),
                mapper, null, env);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "piJudge", spyJudge);

        AuthenticatedXUser owner = mock(AuthenticatedXUser.class);
        when(owner.id()).thenReturn("u-42");
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute("assistantOwner", owner);

        ObjectNode dashboard = controller.dashboard(10, 0, null, "", "", "", "", "score", req);
        assertThat(dashboard.path("providerDefaults").path("configuredProviders").path("chatgpt").asBoolean()).isTrue();
        verify(spyJudge, times(1)).checkAuth(false);

        ObjectNode settingsBody = mapper.createObjectNode().put("provider", "chatgpt");
        controller.updateSettings(settingsBody);
        assertThat(lockHeldDuringAuthCheck.get()).isFalse();
    }

    @Test
    void concurrentCheckAuthRefreshCoalescesAcrossSeparateJudgeInstances(@TempDir Path tempDir) throws Exception {
        Path countFile = tempDir.resolve("refresh-count.log");
        Path overlapFile = tempDir.resolve("refresh-overlap.log");
        Path lockDir = tempDir.resolve("active-refresh.lock");
        Path fakePi = writeExecutable(tempDir.resolve("pi-refresh.sh"), """
                #!/bin/sh
                if ! mkdir "$LOCK_DIR" 2>/dev/null; then
                  echo overlap >> "$OVERLAP_FILE"
                fi
                echo run >> "$COUNT_FILE"
                sleep 0.25
                rmdir "$LOCK_DIR" 2>/dev/null || true
                echo '{"status":"ready","reason":"refreshed"}'
                """
                .replace("$LOCK_DIR", lockDir.toString())
                .replace("$OVERLAP_FILE", overlapFile.toString())
                .replace("$COUNT_FILE", countFile.toString()));

        MockEnvironment env = new MockEnvironment()
                .withProperty(PiAgentViralJudge.BACKEND_ENV, "pi")
                .withProperty(PiAgentViralJudge.PI_CLI_PATH_ENV, fakePi.toString())
                .withProperty(PiAgentViralJudge.PI_AGENT_DIR_ENV, tempDir.resolve("pi-refresh-home").toString());

        int threads = 4;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<ObjectNode>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    PiAgentViralJudge separateInstance = new PiAgentViralJudge(mapper, env);
                    ready.countDown();
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    return separateInstance.checkAuth(true);
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<ObjectNode> future : futures) {
                ObjectNode res = future.get(10, TimeUnit.SECONDS);
                assertThat(res.path("ready").asBoolean()).isTrue();
                assertThat(res.path("activeBackend").asText()).isEqualTo("PI_AGENT_OAUTH");
            }
            assertThat(Files.exists(overlapFile)).isFalse();
            assertThat(Files.readAllLines(countFile, StandardCharsets.UTF_8)).hasSize(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void codexHardeningResolvesHomeFallbackUnsupportedModelsCliErrorsAndStableStyleOrder(@TempDir Path tempDir) throws Exception {
        // 1(a) Unreadable/non-existent HOME falls back to codexHome parent, else tmpdir
        Path appRoot = Files.createDirectories(tempDir.resolve("opt-hub"));
        Path codexHome = Files.createDirectories(appRoot.resolve(".codex"));
        assertThat(PiAgentViralJudge.resolveUsableHome(tempDir.resolve("missing-home").toString(), codexHome.toString()))
                .isEqualTo(appRoot.toString());
        assertThat(PiAgentViralJudge.resolveUsableHome(appRoot.toString(), codexHome.toString()))
                .isEqualTo(appRoot.toString());
        assertThat(PiAgentViralJudge.resolveUsableHome("", tempDir.resolve("no-parent/nested").toString()))
                .isEqualTo(System.getProperty("java.io.tmpdir", "/tmp"));

        // 1(b) models_cache.json absent keeps gpt-6.2-astra; present falls back & adjusts reasoning effort
        var requestedAstra = ChatGptOAuthTextModelClient.parseModelSpec("gpt-6.2-astra minimal");
        assertThat(ChatGptOAuthTextModelClient.resolveSupportedCodexSpec(requestedAstra, codexHome.toString(), mapper))
                .isEqualTo(new ChatGptOAuthTextModelClient.ModelSpec("gpt-6.2-astra", "minimal"));
        Files.writeString(codexHome.resolve("models_cache.json"), """
                {
                  "models": [
                    {"slug": "codex-auto-review", "visibility": "list"},
                    {"slug": "hidden-model", "visibility": "hide"},
                    {"slug": "gpt-6-luna", "visibility": "list", "default_reasoning_level": "medium",
                     "supported_reasoning_levels": [{"effort": "low"}, {"effort": "medium"}, {"effort": "high"}]}
                  ]
                }
                """, StandardCharsets.UTF_8);
        assertThat(ChatGptOAuthTextModelClient.resolveSupportedCodexSpec(requestedAstra, codexHome.toString(), mapper))
                .isEqualTo(new ChatGptOAuthTextModelClient.ModelSpec("gpt-6-luna", "low"));

        // 1(c) summarizeCliError strips banner/skills-root noise and retains tail real error
        String noisyStderr = """
                2026-12-06 ERROR codex_skills_extension::loader::host: failed to walk skills root file:///home/xops/.agents/skills: Permission denied (os error 13)
                OpenAI Codex v0.172.0
                --------
                workdir: /tmp/xops-chatgpt-text-1
                model: gpt-6.2-astra
                provider: openai
                --------
                %s
                ERROR: The model `gpt-6.2-astra` does not exist or you do not have access to it.
                """.formatted("prompt-context ".repeat(25));
        String summarized = ChatGptOAuthTextModelClient.summarizeCliError(noisyStderr, 180);
        assertThat(summarized).hasSizeLessThanOrEqualTo(180);
        assertThat(summarized).doesNotContain("failed to walk skills root", "OpenAI Codex v0.172.0", "workdir:");
        assertThat(summarized).contains("ERROR: The model `gpt-6.2-astra` does not exist");

        // 2. OwnerQuoteStyleDistiller keeps deterministic order when publishedAt ties
        AssistantStore storeA = new AssistantStore(tempDir.resolve("style-a"), mapper);
        AssistantStore storeB = new AssistantStore(tempDir.resolve("style-b"), mapper);
        long sameTs = 1_700_000_000_000L;
        ObjectNode owner = mapper.createObjectNode().put("accountId", "u1").put("username", "owner").put("bindingSource", "EXPLICIT");
        ObjectNode s1 = mapper.createObjectNode().put("id", "101").put("authorId", "u1").put("textRole", "AUTHOR")
                .put("kind", "POST").put("text", "First post with sufficient length for style sample").put("publishedAt", sameTs);
        ObjectNode s2 = mapper.createObjectNode().put("id", "102").put("authorId", "u1").put("textRole", "AUTHOR")
                .put("kind", "POST").put("text", "Second post with sufficient length for style sample").put("publishedAt", sameTs);
        storeA.tx(tx -> { tx.put("meta", "owner", owner); tx.put("style_sample", "101", s1); tx.put("style_sample", "102", s2); return null; });
        storeB.tx(tx -> { tx.put("meta", "owner", owner); tx.put("style_sample", "102", s2); tx.put("style_sample", "101", s1); return null; });
        List<String> orderA = storeA.tx(tx -> OwnerQuoteStyleDistiller.collectOwnerAuthoredSamples(tx, 10)).stream()
                .map(n -> n.path("id").asText()).toList();
        List<String> orderB = storeB.tx(tx -> OwnerQuoteStyleDistiller.collectOwnerAuthoredSamples(tx, 10)).stream()
                .map(n -> n.path("id").asText()).toList();
        assertThat(orderA).containsExactly("102", "101").isEqualTo(orderB);
    }

    private static Path writeExecutable(Path path, String content) throws Exception {
        Files.writeString(path, content, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"));
        return path;
    }
}
