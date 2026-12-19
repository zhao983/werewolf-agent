package com.example.werewolf.memory;

import com.example.werewolf.agent.*;
import com.example.werewolf.ai.*;
import com.example.werewolf.experiment.*;
import com.example.werewolf.experiment.ExperimentRecord.*;
import com.example.werewolf.game.*;
import com.example.werewolf.knowledge.KnowledgeBase;
import com.example.werewolf.service.GameService;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 端到端替身验证 Memory 与同一行动一起提交，包含失败、取消、导入及模式对照。 */
class MemoryIntegrationTest {
    private final ObjectMapper mapper = new ObjectMapper();
    @TempDir Path directory;
    private GameService.CreateGameRequest request(GameMemory.Mode memory, DecisionMode decision) {
        var config = new LlmConfig("http://127.0.0.1:12345/v1", "memory-secret", "mock-memory", .5, 1500, decision);
        return new GameService.CreateGameRequest(null, Collections.nCopies(7, "LLM"), 42L, config, true,
                KnowledgeBase.Mode.NONE, null, null, null, null, memory);
    }
    private JsonNode context(String prompt) {
        try { return mapper.readTree(prompt.substring(prompt.indexOf("游戏信息：") + "游戏信息：".length())); }
        catch (Exception e) { throw new AssertionError(e); }
    }
    private String reply(JsonNode context, boolean invalidMemory) {
        var node = mapper.createObjectNode();
        String action = context.path("availableActions").toString().contains("PASS") ? "PASS" : context.path("availableActions").get(0).asText();
        node.put("action", action);
        if (action.equals("SPEAK")) node.put("speech", "结合公开事实谨慎判断。");
        else if (!action.equals("PASS")) node.put("targetPlayerId", context.path("legalTargets").path(action).get(0).asText());
        if (invalidMemory) node.put("memoryUpdate", "invalid");
        else if (action.equals("SPEAK")) {
            var update = node.putObject("memoryUpdate");
            update.put("summary", "个人摘要-" + context.path("playerId").asText());
            var facts = context.path("memory").path("facts");
            Set<String> known = new HashSet<>();
            facts.forEach(f -> { if (!f.path("alignment").isNull()) known.add(f.path("targetPlayerId").asText()); });
            String target = null;
            for (var id : context.path("alivePlayerIds")) if (!id.asText().equals(context.path("playerId").asText()) && !known.contains(id.asText())) { target = id.asText(); break; }
            var list = update.putArray("beliefs");
            if (target != null && facts.size() > 0) {
                var belief = list.addObject(); belief.put("targetPlayerId", target); belief.put("alignment", "WEREWOLF");
                belief.put("confidence", .6); belief.put("reason", "仅为待验证判断"); belief.putArray("evidenceIds").add(facts.get(0).path("id").asText());
            }
        }
        return node.toString();
    }
    private GameService service(LlmClient client) { return new GameService(mapper, null, client); }
    private void toSecondNight(GameService service, String id) {
        for (int i = 0; i < 100 && service.get(id).summary().days() == 1; i++) {
            var game = service.get(id); assertEquals(GameResult.ONGOING, game.summary().result()); service.advance(id, game.nextCommand());
        }
        assertEquals(2, service.get(id).summary().days());
    }
    private ExperimentRecord record(GameService service, String id) {
        var data = service.snapshot(id); var game = data.game();
        return new ExperimentRecord(1, ExperimentRecord.ENGINE_VERSION, id, "Memory 测试", "SINGLE", "RUNNING", game.startedAt(), game.startedAt(), data.config(), data.agentTypes(), game.seed(), 1, List.of(game), null);
    }

    @Test void eachPromptContainsOnlyOwnMemoryAndSuccessfulUpdatesSurviveAcrossDays() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        var service = service((config, prompt) -> {
            calls.incrementAndGet(); var context = context(prompt); var memory = context.path("memory");
            String id = context.path("playerId").asText();
            assertEquals(id, memory.path("playerId").asText());
            assertFalse(prompt.contains("memory-secret"));
            for (var fact : memory.path("facts")) if (fact.path("source").asText().equals("PRIVATE") && !fact.path("actorId").isNull())
                assertEquals(id, fact.path("actorId").asText());
            for (int i = 1; i <= 7; i++) if (!id.equals("player" + i)) assertFalse(prompt.contains("个人摘要-player" + i));
            return reply(context, false);
        });
        String id = service.create(request(GameMemory.Mode.STRUCTURED, DecisionMode.JSON)).summary().gameId();
        toSecondNight(service, id);
        service.advance(id, AdvanceCommand.NEXT_ACTION);
        var run = service.observe(id).memory();
        assertTrue(run.snapshots().stream().anyMatch(s -> s.day() == 2 && s.stage().equals("INPUT") && !s.summary().isBlank() && !s.beliefs().isEmpty()));
        assertEquals(service.snapshot(id).game().actions().size(), calls.get(), "记忆不能增加模型调用次数");
        assertEquals(calls.get() * 2, run.snapshots().size());
        assertFalse(mapper.writeValueAsString(service.get(id)).contains("个人摘要"));
    }

    @Test void invalidOptionalMemoryDoesNotRetryOrRejectALegalAction() {
        AtomicInteger calls = new AtomicInteger();
        var service = service((config, prompt) -> { calls.incrementAndGet(); return reply(context(prompt), true); });
        String id = service.create(request(GameMemory.Mode.STRUCTURED, DecisionMode.JSON)).summary().gameId();
        service.advance(id, AdvanceCommand.NEXT_ACTION);
        assertEquals(1, calls.get()); assertEquals("VALID", service.snapshot(id).game().actions().getFirst().status());
        assertEquals("IGNORED_INVALID", service.observe(id).memory().snapshots().getLast().updateStatus());
    }

    @Test void invalidActionCannotCommitItsMemoryPatch() {
        AtomicInteger calls = new AtomicInteger();
        var service = service((config, prompt) -> { calls.incrementAndGet(); return "{\"action\":\"KILL\",\"targetPlayerId\":\"player999\",\"memoryUpdate\":{\"summary\":\"不得写入\",\"beliefs\":[]}}"; });
        String id = service.create(request(GameMemory.Mode.STRUCTURED, DecisionMode.JSON)).summary().gameId();
        assertThrows(IllegalStateException.class, () -> service.advance(id, AdvanceCommand.NEXT_ACTION));
        assertEquals(2, calls.get());
        assertEquals(1, service.observe(id).memory().snapshots().size());
        assertEquals("INPUT", service.observe(id).memory().snapshots().getFirst().stage());
        assertEquals("", service.observe(id).memory().snapshots().getFirst().summary());
    }

    @Test void cancelledModelResultCannotCommitAMemoryPatch() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        Agent waiting = context -> {
            entered.countDown(); try { new CountDownLatch(1).await(); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            return new AgentResponse(null, null, ActionType.PASS, null, new GameMemory.Update("不得写入", List.of(), false));
        };
        var session = new GameEngine(new Random(1), ignored -> { }).newSession(GameConfig.classicSeven(), Collections.nCopies(7, waiting));
        session.configureMemory(GameMemory.Mode.STRUCTURED, Set.of("player1", "player2", "player3", "player4", "player5", "player6", "player7"));
        try (var executor = Executors.newSingleThreadExecutor()) {
            var result = executor.submit(() -> session.advance(AdvanceCommand.NEXT_ACTION));
            assertTrue(entered.await(2, TimeUnit.SECONDS)); session.stop(); result.get(2, TimeUnit.SECONDS);
        }
        assertEquals("CANCELLED", session.getState().getActionRecords().getFirst().status());
        assertEquals(1, session.getState().getMemory().snapshots().size());
        assertEquals("", session.getState().getMemory().snapshots().getFirst().summary());
    }

    @Test void disabledMemoryKeepsOldToolDefinitionsAndDoesNotCollectSnapshots() {
        var service = service((config, prompt) -> {
            assertTrue(context(prompt).path("memory").isNull()); assertFalse(prompt.contains("可在本次动作对象")); return reply(context(prompt), false);
        });
        String id = service.create(request(GameMemory.Mode.NONE, DecisionMode.JSON)).summary().gameId();
        service.advance(id, AdvanceCommand.NEXT_ACTION);
        assertTrue(service.observe(id).memory().snapshots().isEmpty());
        assertEquals(GameMemory.Mode.NONE, service.snapshot(id).game().memory().mode());
    }

    @Test void toolsAndStrictToolsAcceptMemoryInTheSameSingleCall() {
        for (var mode : List.of(DecisionMode.TOOLS, DecisionMode.TOOLS_STRICT)) {
            AtomicInteger calls = new AtomicInteger();
            LlmClient client = new LlmClient() {
                @Override public String chat(LlmConfig c, String p) { fail("不能降级为 JSON"); return ""; }
                @Override public ChatResult chatWithTools(LlmConfig c, String p, List<Map<String, Object>> tools) {
                    calls.incrementAndGet(); var function = mapper.valueToTree(tools).get(1).path("function");
                    assertTrue(function.path("parameters").path("properties").has("memoryUpdate"));
                    assertEquals(mode == DecisionMode.TOOLS_STRICT, function.path("parameters").path("required").toString().contains("memoryUpdate"));
                    // required 实际位于 parameters；严格模式 schema 必须列出 nullable 记忆字段。
                    if (mode == DecisionMode.TOOLS_STRICT) assertTrue(function.path("parameters").path("required").toString().contains("memoryUpdate"));
                    return new ChatResult(null, null, null, null, null,
                            List.of(new ToolCall("function", "skip_action", "{\"reasoning\":\"观察\",\"memoryUpdate\":{\"summary\":\"本轮先观察\",\"beliefs\":[]}}")));
                }
            };
            var service = service(client); String id = service.create(request(GameMemory.Mode.STRUCTURED, mode)).summary().gameId();
            service.advance(id, AdvanceCommand.NEXT_ACTION);
            assertEquals(1, calls.get()); assertEquals("本轮先观察", service.observe(id).memory().snapshots().getLast().summary());
        }
    }

    @Test void memoryRoundTripsWithPersistenceAndRejectsInvalidImportedReferences() throws Exception {
        var service = service((c,p) -> reply(context(p), false));
        String id = service.create(request(GameMemory.Mode.STRUCTURED, DecisionMode.JSON)).summary().gameId();
        toSecondNight(service, id);
        var original = record(service, id);
        byte[] json = mapper.writeValueAsBytes(original.view());
        assertEquals(original.games(), ExperimentImport.parse(mapper, json).games());
        String owner = UUID.randomUUID().toString(), importedId;
        var storage = new ExperimentService(mapper, directory.toString());
        try { importedId = storage.importRecord(owner, json).record().id(); } finally { storage.close(); }
        var restored = new ExperimentService(mapper, directory.toString());
        try { assertEquals(original.games().getFirst().memory(), restored.get(owner, importedId).record().games().getFirst().memory()); }
        finally { restored.close(); }
        JsonNode invalid = mapper.valueToTree(original.view());
        ((ObjectNode)invalid.path("record").path("games").get(0).path("memory").path("snapshots").get(0)).put("playerId", "player999");
        assertThrows(IllegalArgumentException.class, () -> ExperimentImport.parse(mapper, mapper.writeValueAsBytes(invalid)));
        JsonNode legacy = mapper.valueToTree(original.view());
        ((ObjectNode)legacy.path("record").path("games").get(0)).remove("memory");
        assertEquals("UNKNOWN", ExperimentAnalysis.memoryMode(ExperimentImport.parse(mapper, mapper.writeValueAsBytes(legacy)).games().getFirst()));
        var filter = new ExperimentAnalysis.Filter(null, null, null, null, null, "LOCAL", null, "STRUCTURED");
        var none = new ExperimentAnalysis.Filter(null, null, null, null, null, "LOCAL", null, "NONE");
        var compare = ExperimentAnalysis.compare(List.of(original), new ExperimentAnalysis.Request(null, null, filter, none));
        assertEquals(1, compare.groupA().metrics().matchedGames()); assertEquals(0, compare.groupB().metrics().matchedGames());
        assertEquals(List.of("STRUCTURED"), original.listItem().memoryModes());
        assertTrue(ExperimentCsv.games(original).contains("memory_mode"));
    }
}
