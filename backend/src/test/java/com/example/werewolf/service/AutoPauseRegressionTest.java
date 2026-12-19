package com.example.werewolf.service;

import com.example.werewolf.agent.*;
import com.example.werewolf.ai.*;
import com.example.werewolf.controller.AiSettingsController;
import com.example.werewolf.experiment.*;
import com.example.werewolf.experiment.ExperimentRecord;
import com.example.werewolf.game.*;
import com.example.werewolf.knowledge.KnowledgeBase;
import com.example.werewolf.player.Role;
import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** a35a6c3a 复盘回归：只用模拟服务和独立游戏实例，绝不读取或调用现场对局。 */
class AutoPauseRegressionTest {
    private final ObjectMapper mapper = new ObjectMapper();
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory;
    private LlmConfig config(String base) {
        return new LlmConfig(base, "fixture-key", "fixture-reasoner", .7, 1000, DecisionMode.JSON, 10,
                TokenLimitParameter.MAX_TOKENS, true, ToolChoiceMode.REQUIRED, ThinkingStyle.THINKING_OBJECT,
                ReasoningEffort.LOW, TokenBudgetScope.TOTAL_OUTPUT);
    }
    private GameService.CreateGameRequest request(LlmConfig config) {
        return new GameService.CreateGameRequest(null, Collections.nCopies(7, "LLM"), 42L, config, true,
                KnowledgeBase.Mode.NONE, null, null, null, null, com.example.werewolf.memory.GameMemory.Mode.NONE);
    }
    private String key() { return UUID.randomUUID().toString(); }
    private GameService.GameView advance(GameService service, GameService.GameView before, String key) {
        return service.advance(before.summary().gameId(), before.nextCommand(), key, before.nextActionId(), before.actionRevision());
    }
    private LlmClient.ChatResult truncated() {
        return new LlmClient.ChatResult("{\"action\":\"PASS\"}", 20L, 1000L, 1020L, null, List.of(),
                new LlmClient.ResponseMetadata(200, DecisionDiagnostic.FinishReason.LENGTH, 1000L));
    }
    private AgentContext vote() {
        return new AgentContext("player1", Role.VILLAGER, GamePhase.DAY_VOTE, 1, List.of("player1", "player2"),
                List.of(), List.of(), List.of(ActionType.VOTE), Map.of(ActionType.VOTE, List.of("player2")), null);
    }

    @Test void http200LengthReasoningExhaustionDoesNotCommitAndNextLegalReplyStaysOnSameAction() throws Exception {
        AtomicInteger calls = new AtomicInteger(); List<JsonNode> sent = new ArrayList<>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", e -> {
            sent.add(mapper.readTree(e.getRequestBody())); int n = calls.incrementAndGet();
            byte[] bytes = mapper.writeValueAsBytes(Map.of("choices", List.of(Map.of("message", Map.of("content", "{\"action\":\"PASS\"}"),
                    "finish_reason", n == 1 ? "length" : "stop")), "usage", Map.of("prompt_tokens", 20,
                    "completion_tokens", n == 1 ? 1000 : 10, "total_tokens", n == 1 ? 1020 : 30,
                    "completion_tokens_details", Map.of("reasoning_tokens", n == 1 ? 1000 : 0))));
            e.sendResponseHeaders(200, bytes.length); e.getResponseBody().write(bytes); e.close();
        }); server.start();
        try {
            var service = new GameService(mapper, null, new OpenAiCompatibleClient(mapper));
            var before = service.create(request(config("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")));
            String failedKey = key();
            var failure = assertThrows(IllegalStateException.class, () -> advance(service, before, failedKey));
            assertTrue(failure.getMessage().contains("推理占满"));
            var after = service.get(before.summary().gameId());
            assertEquals(before.nextActionId(), after.nextActionId()); assertEquals(before.actionRevision() + 1, after.actionRevision());
            assertTrue(after.recovery().automaticRetryAvailable());
            assertFalse(service.snapshot(after.summary().gameId()).game().events().stream().anyMatch(e -> e.type().equals("WOLF_VOTE")));
            var diag = service.observe(after.summary().gameId()).actions().getFirst().diagnostics().getFirst();
            assertEquals(DecisionDiagnostic.Code.TOKEN_LIMIT, diag.code()); assertEquals(200, diag.httpStatus());
            assertEquals(0L, diag.budget().estimatedAnswerTokens());
            assertEquals(TokenBudgetReport.Observation.REASONING_ONLY_TRUNCATED, diag.budget().observation());
            for (int i = 0; i < 3; i++) assertThrows(IllegalStateException.class, () -> advance(service, before, failedKey));
            assertEquals(1, calls.get()); assertEquals(1, service.snapshot(after.summary().gameId()).game().actions().size());
            String successKey = key(); var success = advance(service, after, successKey);
            assertNotEquals(before.nextActionId(), success.nextActionId()); assertEquals(2, calls.get());
            assertEquals(success.actionRevision(), advance(service, after, successKey).actionRevision()); assertEquals(2, calls.get());
            assertThrows(GameService.AdvanceConflict.class, () -> advance(service, before, key()));
            for (var body : sent) { assertEquals(1000, body.path("max_tokens").asInt()); assertEquals("low", body.path("reasoning_effort").asText()); }
        } finally { server.stop(0); }
    }

    @Test void repeatedTruncationsKeepProtectionAndUnlockCannotResetAutomaticRetryAllowance() {
        AtomicInteger calls = new AtomicInteger();
        LlmClient client = new LlmClient() {
            public String chat(LlmConfig c, String p) { throw new AssertionError(); }
            public ChatResult chatWithUsage(LlmConfig c, String p) { calls.incrementAndGet(); assertEquals(1000, c.maxTokens()); return truncated(); }
        };
        var service = new GameService(mapper, null, client);
        String id = service.create(request(config("http://localhost/v1"))).summary().gameId();
        for (int i = 1; i <= 3; i++) {
            var before = service.get(id); assertThrows(IllegalStateException.class, () -> advance(service, before, key()));
            var current = service.get(id); assertEquals(i, current.recovery().tokenLimitFailures());
            assertEquals(i == 1, current.recovery().automaticRetryAvailable()); assertEquals(i == 3, current.retryBlocked());
        }
        var blocked = service.get(id); assertThrows(IllegalStateException.class, () -> advance(service, blocked, key())); assertEquals(3, calls.get());
        assertEquals(3, service.snapshot(id).game().actions().size());
        var unlocked = service.allowRetry(id);
        assertFalse(unlocked.retryBlocked()); assertFalse(unlocked.recovery().automaticRetryAvailable());
        assertEquals(3, unlocked.recovery().tokenLimitFailures()); assertEquals(3, calls.get());
    }

    @Test void validLookingJsonAndToolsAreRejectedWhenFinishReasonIsLengthEvenWithoutAnErrorField() {
        for (var mode : DecisionMode.values()) {
            AtomicInteger calls = new AtomicInteger();
            LlmClient client = new LlmClient() {
                public String chat(LlmConfig c, String p) { throw new AssertionError(); }
                public ChatResult chatWithUsage(LlmConfig c, String p) {
                    calls.incrementAndGet(); return new ChatResult("{\"action\":\"VOTE\",\"targetPlayerId\":\"player2\"}", 1L, 1000L, 1001L, null, List.of(),
                            new ResponseMetadata(200, DecisionDiagnostic.FinishReason.LENGTH, 1000L));
                }
                public ChatResult chatWithTools(LlmConfig c, String p, List<Map<String,Object>> tools) {
                    calls.incrementAndGet(); return new ChatResult(null, 1L, 1000L, 1001L, null,
                            List.of(new ToolCall("function", "vote_player", "{\"reasoning\":\"test\",\"targetPlayerId\":\"player2\"}")),
                            new ResponseMetadata(200, DecisionDiagnostic.FinishReason.LENGTH, 1000L));
                }
            };
            var c = new LlmConfig("http://localhost/v1", "", "mock", .7, 1000, mode);
            var agent = new LlmAgent(client, c, mapper);
            assertThrows(IllegalStateException.class, () -> agent.act(vote()));
            assertEquals(1, calls.get()); assertEquals(1, agent.lastMetrics().apiFailures()); assertEquals(0, agent.lastMetrics().invalidReplies());
            assertEquals(DecisionDiagnostic.Code.TOKEN_LIMIT, agent.lastDiagnostics().getFirst().code());
        }
    }

    @Test void budgetSemanticsComeFromExplicitScopeNotTheParameterNameAndMissingUsageStaysUnknown() {
        var reply = new LlmClient.ChatResult("OK", 1L, 8000L, 8001L, null, List.of(),
                new LlmClient.ResponseMetadata(200, DecisionDiagnostic.FinishReason.STOP, 7200L));
        for (var scope : TokenBudgetScope.values()) {
            var c = new LlmConfig("http://localhost/v1", "", "mock", .7, 1000, DecisionMode.JSON, 10, TokenLimitParameter.MAX_TOKENS,
                    null, ToolChoiceMode.AUTO, ThinkingStyle.ENABLE_THINKING, null, scope);
            var report = TokenBudgetReport.from(c, reply);
            assertEquals(800L, report.estimatedAnswerTokens());
            assertEquals(scope != TokenBudgetScope.ANSWER_ONLY, report.reportedAboveConfigured());
            assertNull(TokenBudgetReport.from(c, new LlmClient.ChatResult("OK", null, null, null)).estimatedAnswerTokens());
        }
    }

    @Test void modelProbeReportsObservedUsageAndUsesExplicitThinkingFormatsWithoutRaisingLimit() throws Exception {
        AtomicReference<JsonNode> sent = new AtomicReference<>(); AtomicInteger calls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", e -> {
            sent.set(mapper.readTree(e.getRequestBody())); calls.incrementAndGet();
            byte[] bytes = mapper.writeValueAsBytes(Map.of("choices", List.of(Map.of("message", Map.of("content", ""), "finish_reason", "length")),
                    "usage", Map.of("completion_tokens", 1000, "completion_tokens_details", Map.of("reasoning_tokens", 1000))));
            e.sendResponseHeaders(200, bytes.length); e.getResponseBody().write(bytes); e.close();
        }); server.start();
        try {
            var controller = new AiSettingsController(mapper); String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            var result = controller.test(config(base), "1");
            assertEquals(422, result.getStatusCode().value()); assertFalse(result.getBody().success());
            assertEquals(1000L, result.getBody().budget().reasoningTokens());
            assertEquals("enabled", sent.get().path("thinking").path("type").asText());
            assertEquals("low", sent.get().path("reasoning_effort").asText()); assertFalse(sent.get().has("enable_thinking"));
            var off = new LlmConfig(base, "", "mock", .7, 1000, DecisionMode.JSON, 10, TokenLimitParameter.MAX_TOKENS,
                    false, ToolChoiceMode.AUTO, ThinkingStyle.THINKING_OBJECT, null, TokenBudgetScope.TOTAL_OUTPUT);
            controller.test(off, "1"); assertEquals("disabled", sent.get().path("thinking").path("type").asText());
            assertFalse(sent.get().has("reasoning_effort")); assertEquals(1000, sent.get().path("max_tokens").asInt()); assertEquals(2, calls.get());
            controller.test(new LlmConfig(base, "", "mock", .7, 1000), "1");
            assertFalse(sent.get().has("reasoning_effort")); assertFalse(sent.get().has("thinking")); assertFalse(sent.get().has("enable_thinking"));
        } finally { server.stop(0); }
    }

    @Test void concurrentReplaysDoNotCallModelTwiceAndKeyCannotBeReusedForAnotherCommand() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1); AtomicInteger calls = new AtomicInteger();
        var service = new GameService(mapper, null, (c,p) -> { calls.incrementAndGet(); entered.countDown(); try { release.await(); } catch(InterruptedException e){throw new IllegalStateException(e);} return "{\"action\":\"PASS\"}"; });
        var before = service.create(request(config("http://localhost/v1"))); String requestId = key();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> advance(service, before, requestId)); assertTrue(entered.await(2, TimeUnit.SECONDS));
            var b = pool.submit(() -> advance(service, before, requestId)); release.countDown();
            assertEquals(a.get(2, TimeUnit.SECONDS).nextActionId(), b.get(2, TimeUnit.SECONDS).nextActionId());
        } finally { release.countDown(); }
        assertEquals(1, calls.get()); assertEquals(1, service.snapshot(before.summary().gameId()).game().actions().size());
        assertThrows(GameService.AdvanceConflict.class, () -> service.advance(before.summary().gameId(), AdvanceCommand.COMPLETE_PHASE,
                requestId, before.nextActionId(), before.actionRevision()));
    }

    @Test void normalTerminalStateCanReplayTheLastRequestWithoutAnyNewAction() {
        var service = new GameService(mapper); var game = service.create(new GameService.CreateGameRequest(null, null, 9L, null, true));
        GameService.GameView before = game; String lastKey = "";
        for (int i = 0; i < 500 && game.summary().result() == GameResult.ONGOING; i++) {
            before = game; lastKey = key(); game = advance(service, before, lastKey);
        }
        assertNotEquals(GameResult.ONGOING, game.summary().result()); assertNull(game.nextActionId());
        int actions = service.snapshot(game.summary().gameId()).game().actions().size();
        assertEquals(game.summary().result(), advance(service, before, lastKey).summary().result());
        assertEquals(actions, service.snapshot(game.summary().gameId()).game().actions().size());
    }

    @Test void newBudgetSettingsAndDiagnosticsRoundTripWithoutChangingLegacyRecords() throws Exception {
        LlmClient client = new LlmClient() {
            public String chat(LlmConfig c, String p) { throw new AssertionError(); }
            public ChatResult chatWithUsage(LlmConfig c, String p) { return truncated(); }
        };
        var service = new GameService(mapper, null, client);
        var before = service.create(request(config("http://localhost/v1")));
        assertThrows(IllegalStateException.class, () -> advance(service, before, key()));
        var data = service.snapshot(before.summary().gameId()); var g = data.game();
        var record = new ExperimentRecord(1, ExperimentRecord.ENGINE_VERSION, g.gameId(), "模拟预算", "SINGLE", "RUNNING", g.startedAt(),
                g.startedAt(), data.config(), data.agentTypes(), g.seed(), 1, List.of(g), null);
        var parsed = ExperimentImport.parse(mapper, mapper.writeValueAsBytes(record.view())).games().getFirst();
        assertEquals(g, parsed); assertEquals(ReasoningEffort.LOW, parsed.model().reasoningEffort());
        var legacy = mapper.valueToTree(record.view()); var node = (com.fasterxml.jackson.databind.node.ObjectNode)legacy.path("record").path("games").get(0).path("model");
        node.remove(List.of("thinkingStyle","reasoningEffort","tokenBudgetScope"));
        var old = ExperimentImport.parse(mapper, mapper.writeValueAsBytes(legacy)).games().getFirst();
        assertEquals(TokenBudgetScope.UNKNOWN, old.model().tokenBudgetScope()); assertNull(old.model().reasoningEffort());
    }
    @Test void restAdvanceUsesTheFenceAndReturnsConflictForAStaleRequest() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        var service = new GameService(mapper, null, (c,p) -> { calls.incrementAndGet(); return "{\"action\":\"PASS\"}"; });
        var storage = new ExperimentService(mapper, directory.toString());
        try {
            var controller = new com.example.werewolf.controller.GameController(service, storage, new ExperimentAccess());
            var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();
            var owner = new org.springframework.mock.web.MockHttpSession();
            var created = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/games")
                    .session(owner).contentType("application/json").content(mapper.writeValueAsBytes(request(config("http://localhost/v1")))))
                    .andReturn().getResponse();
            assertEquals(200, created.getStatus());
            var game = mapper.readTree(created.getContentAsString()); String id = game.path("summary").path("gameId").asText();
            Map<String,Object> body = new HashMap<>(Map.of("command", "NEXT_ACTION", "requestId", key(),
                    "expectedActionId", game.path("nextActionId").asText(), "expectedRevision", game.path("actionRevision").asLong()));
            for (int i = 0; i < 2; i++) {
                var response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/games/" + id + "/advance")
                        .session(owner).contentType("application/json").content(mapper.writeValueAsBytes(body))).andReturn().getResponse();
                assertEquals(200, response.getStatus());
            }
            assertEquals(1, calls.get());
            body.put("requestId", key());
            var stale = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/games/" + id + "/advance")
                    .session(owner).contentType("application/json").content(mapper.writeValueAsBytes(body))).andReturn().getResponse();
            assertEquals(409, stale.getStatus()); assertEquals("STALE_ACTION", mapper.readTree(stale.getContentAsString()).path("code").asText());
            assertEquals(1, calls.get()); assertEquals(1, service.snapshot(id).game().actions().size());
        } finally { storage.close(); }
    }
}
