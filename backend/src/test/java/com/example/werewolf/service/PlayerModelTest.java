package com.example.werewolf.service;

import com.example.werewolf.ai.*;
import com.example.werewolf.experiment.*;
import com.example.werewolf.experiment.ExperimentRecord.*;
import com.example.werewolf.game.*;
import com.example.werewolf.knowledge.KnowledgeBase.Mode;
import com.fasterxml.jackson.databind.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 本地替身核对真实行动使用的配置、存档兼容与敏感数据隔离，不调用收费模型。 */
class PlayerModelTest {
    private final ObjectMapper mapper = new ObjectMapper();
    @TempDir Path directory;

    private LlmConfig config(String name) {
        return new LlmConfig("http://127.0.0.1:12345/" + name, "secret-" + name, name, .4, 512);
    }
    private GameService.CreateGameRequest request(LlmConfig common, Map<String, LlmConfig> models) {
        return new GameService.CreateGameRequest(null, Collections.nCopies(7, "LLM"), 42L, common,
                true, Mode.NONE, null, null, null, models);
    }
    private GameService service(LlmClient client) { return new GameService(mapper, null, client); }
    private ExperimentRecord record(GameService service, String id) {
        var data = service.snapshot(id); var game = data.game();
        return new ExperimentRecord(1, ExperimentRecord.ENGINE_VERSION, id, "独立模型", "SINGLE",
                game.status().equals("IN_PROGRESS") ? "RUNNING" : game.status(), game.startedAt(), game.startedAt(),
                data.config(), data.agentTypes(), game.seed(), 1, List.of(game), null);
    }

    @Test void actionsUseTheirOwnCompleteConfigAndNeverReceiveOtherConfigs() throws Exception {
        Map<String, LlmConfig> models = new LinkedHashMap<>();
        for (int i = 1; i <= 7; i++) models.put("player" + i, config("model-" + i));
        Set<String> called = new HashSet<>();
        GameService service = service((actual, prompt) -> {
            try {
                JsonNode context = mapper.readTree(prompt.substring(prompt.indexOf("游戏信息：") + "游戏信息：".length()));
                String id = context.path("playerId").asText();
                assertEquals(models.get(id), actual);
                assertFalse(prompt.contains("secret-"));
                assertFalse(prompt.contains("http://127.0.0.1:12345/"));
                assertFalse(prompt.contains("model-"));
                called.add(id);
                String action = context.path("availableActions").get(0).asText();
                JsonNode targets = context.path("legalTargets").path(action);
                String target = targets.isArray() && !targets.isEmpty() ? targets.get(targets.size() - 1).asText() : null;
                if (action.equals("SPEAK")) return "{\"action\":\"SPEAK\",\"speech\":\"我会依据公开信息判断。\"}";
                if (context.path("availableActions").toString().contains("PASS")) return "{\"action\":\"PASS\"}";
                return mapper.writeValueAsString(Map.of("action", action, "targetPlayerId", target));
            } catch (Exception e) { throw new AssertionError(e); }
        });
        var created = service.create(request(null, models));
        String id = created.summary().gameId();
        for (int i = 0; i < 40 && service.get(id).summary().phase() != GamePhase.DAY_VOTE; i++) {
            var game = service.get(id);
            assertEquals(GameResult.ONGOING, game.summary().result());
            service.advance(id, game.nextCommand());
        }
        assertTrue(called.size() >= 6);
        assertEquals(GamePhase.DAY_VOTE, service.get(id).summary().phase());
        assertNull(service.snapshot(id).game().model());
        assertEquals(7, service.observe(id).models().size());
        String publicJson = mapper.writeValueAsString(service.get(id));
        String observer = mapper.writeValueAsString(service.observe(id));
        assertFalse(publicJson.contains("model-"));
        assertFalse(observer.contains("secret-"));
        assertFalse(observer.contains("12345"));
    }

    @Test void inheritanceAndCopiesStayBoundToSeatsAfterRoleAssignment() {
        var service = service((c, p) -> "");
        var overrides = new HashMap<>(Map.of("player2", config("independent")));
        String id = service.create(request(config("common"), overrides)).summary().gameId();
        overrides.put("player2", config("changed"));
        var snapshot = service.snapshot(id).game();
        assertEquals("independent", snapshot.modelFor(snapshot.seats().get(1)).model());
        assertEquals("common", snapshot.modelFor(snapshot.seats().get(0)).model());
        var legacy = service.create(request(config("legacy"), null));
        assertEquals("legacy", service.snapshot(legacy.summary().gameId()).game().model().model());
    }

    @Test void jsonAndToolModesCanCoexistInOneGame() {
        Set<DecisionMode> modes = new HashSet<>();
        LlmClient client = new LlmClient() {
            @Override public String chat(LlmConfig config, String prompt) {
                assertEquals(DecisionMode.JSON, config.decisionMode());
                modes.add(config.decisionMode());
                try {
                    var context = mapper.readTree(prompt.substring(prompt.indexOf("游戏信息：") + "游戏信息：".length()));
                    String action = context.path("availableActions").get(0).asText();
                    if (action.equals("SPEAK")) return "{\"action\":\"SPEAK\",\"speech\":\"我会结合发言投票。\"}";
                    if (context.path("availableActions").toString().contains("PASS")) return "{\"action\":\"PASS\"}";
                    var targets = context.path("legalTargets").path(action);
                    return mapper.writeValueAsString(Map.of("action", action, "targetPlayerId", targets.get(targets.size() - 1).asText()));
                } catch (Exception e) { throw new AssertionError(e); }
            }
            @Override public ChatResult chatWithTools(LlmConfig config, String prompt, List<Map<String, Object>> tools) {
                assertNotEquals(DecisionMode.JSON, config.decisionMode());
                modes.add(config.decisionMode());
                var function = tools.stream().map(t -> mapper.valueToTree(t).path("function"))
                        .filter(t -> t.path("name").asText().equals("skip_action")).findFirst()
                        .orElse(mapper.valueToTree(tools.getFirst()).path("function"));
                assertEquals(config.decisionMode() == DecisionMode.TOOLS_STRICT, function.path("strict").asBoolean());
                Map<String, String> args = new LinkedHashMap<>(); args.put("reasoning", "按当前可见信息行动");
                var properties = function.path("parameters").path("properties");
                if (properties.has("speech")) args.put("speech", "我会结合公开信息判断。");
                if (properties.has("targetPlayerId")) {
                    var targets = properties.path("targetPlayerId").path("enum");
                    args.put("targetPlayerId", targets.get(targets.size() - 1).asText());
                }
                try {
                    return new ChatResult(null, null, null, null, null,
                            List.of(new ToolCall("function", function.path("name").asText(), mapper.writeValueAsString(args))));
                } catch (Exception e) { throw new AssertionError(e); }
            }
        };
        var strict = new LlmConfig("http://localhost/v1", "", "strict", .5, 400, DecisionMode.TOOLS_STRICT);
        var tools = new LlmConfig("http://localhost/v1", "", "tools", .6, 300, DecisionMode.TOOLS);
        var service = service(client);
        String id = service.create(request(config("json"), Map.of("player1", strict, "player2", tools))).summary().gameId();
        for (int i = 0; i < 40 && service.get(id).summary().phase() != GamePhase.DAY_VOTE; i++)
            service.advance(id, service.get(id).nextCommand());
        assertEquals(Set.of(DecisionMode.JSON, DecisionMode.TOOLS, DecisionMode.TOOLS_STRICT), modes);
    }

    @Test void rejectsMissingExtraOrNonLlmSeatModelsBeforeStarting() {
        var service = service((c, p) -> { fail("无效配置不能发起模型请求"); return ""; });
        assertThrows(IllegalArgumentException.class, () -> service.create(request(null, Map.of("player1", config("one")))));
        assertThrows(IllegalArgumentException.class, () -> service.create(request(config("common"), Map.of("player8", config("bad")))));
        assertThrows(IllegalArgumentException.class, () -> service.create(new GameService.CreateGameRequest(null, null,
                42L, null, true, Mode.NONE, null, null, null, Map.of("player1", config("bad")))));
    }

    @Test void snapshotsSurviveExportImportAndRestartWithoutSecrets() throws Exception {
        var service = service((c, p) -> "");
        String id = service.create(request(config("common"), Map.of("player2", config("independent")))).summary().gameId();
        var original = record(service, id);
        byte[] json = mapper.writeValueAsBytes(original.view());
        String text = new String(json, java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(text.contains("secret-")); assertFalse(text.contains("baseUrl")); assertFalse(text.contains("apiKey"));
        assertEquals(original.games(), ExperimentImport.parse(mapper, json).games());
        String owner = UUID.randomUUID().toString(), importedId;
        var storage = new ExperimentService(mapper, directory.toString());
        try {
            importedId = storage.importRecord(owner, json).record().id();
        } finally { storage.close(); }
        var restored = new ExperimentService(mapper, directory.toString());
        try {
            var loaded = restored.get(owner, importedId).record().games().getFirst();
            assertEquals(original.games().getFirst(), loaded);
        } finally { restored.close(); }
        var malformed = mapper.valueToTree(original.view());
        ((com.fasterxml.jackson.databind.node.ObjectNode) malformed.path("record").path("games").get(0)
                .path("seats").get(1).path("model")).put("temperature", 9);
        assertThrows(IllegalArgumentException.class, () -> ExperimentImport.parse(mapper, mapper.writeValueAsBytes(malformed)));
        String csv = ExperimentCsv.games(original);
        assertTrue(csv.contains("seat_models")); assertTrue(csv.contains("independent")); assertFalse(csv.contains("secret-"));
    }

    @Test void modelFiltersIncludeMixedGamesAndProfilesDetectSeatSwaps() {
        var service = service((c, p) -> "");
        String first = service.create(request(config("common"), Map.of("player2", config("other")))).summary().gameId();
        String second = service.create(request(config("common"), Map.of("player3", config("other")))).summary().gameId();
        // 终止局仍可筛选，但不进入胜率；补充完成快照专门核对配置差异告警。
        var a = record(service, first); var b = record(service, second);
        var g1 = a.games().getFirst(); var g2 = b.games().getFirst();
        var done1 = new GameSnapshot(g1.gameId(), g1.seed(), g1.startedAt(), g1.startedAt(), "COMPLETED", GameResult.VILLAGER_WIN,
                1, 0L, null, g1.seats(), List.of(), List.of(), List.of(), null);
        var done2 = new GameSnapshot(g2.gameId(), g2.seed(), g2.startedAt(), g2.startedAt(), "COMPLETED", GameResult.VILLAGER_WIN,
                1, 0L, null, g2.seats(), List.of(), List.of(), List.of(), null);
        a = new ExperimentRecord(1, a.engineVersion(), a.id(), a.name(), "SINGLE", "COMPLETED", a.createdAt(), a.updatedAt(), a.config(), a.agentTypes(), a.startSeed(), 1, List.of(done1), null, "A", "");
        b = new ExperimentRecord(1, b.engineVersion(), b.id(), b.name(), "SINGLE", "COMPLETED", b.createdAt(), b.updatedAt(), b.config(), b.agentTypes(), b.startSeed(), 1, List.of(done2), null, "B", "");
        assertEquals(List.of("common", "other"), ExperimentAnalysis.options(List.of(a, b)).models());
        var fa = new ExperimentAnalysis.Filter("A", "other", null, null, null, "LOCAL", null);
        var fb = new ExperimentAnalysis.Filter("B", "other", null, null, null, "LOCAL", null);
        var comparison = ExperimentAnalysis.compare(List.of(a, b), new ExperimentAnalysis.Request(null, null, fa, fb));
        assertEquals(1, comparison.groupA().metrics().matchedGames());
        assertEquals(1, comparison.groupB().metrics().matchedGames());
        assertTrue(comparison.notices().stream().anyMatch(s -> s.contains("模型或模型参数不同")));
        assertEquals(List.of("common", "other"), a.listItem().models());
    }
}
