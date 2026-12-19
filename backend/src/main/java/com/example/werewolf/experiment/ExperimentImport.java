package com.example.werewolf.experiment;

import com.example.werewolf.experiment.ExperimentRecord.*;
import com.example.werewolf.agent.AgentMetrics;
import com.example.werewolf.game.GameResult;
import com.example.werewolf.game.ObserverNote;
import com.example.werewolf.player.Role;
import com.example.werewolf.knowledge.KnowledgeBase;
import com.example.werewolf.knowledge.KnowledgeBase.*;
import com.example.werewolf.knowledge.KnowledgeService;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.*;
import java.io.IOException;
import java.time.Instant;
import java.util.*;

/** 导入仅解析数据，不创建 Agent 或游戏会话；所有统计在本机重新计算。 */
public final class ExperimentImport {
    public static final int MAX_BYTES = 25 * 1024 * 1024;
    private static final long MAX_NUMBER = 1_000_000_000_000L;
    private static final Set<String> AGENTS = Set.of("RANDOM", "RULE", "LLM");
    private ExperimentImport() { }

    /** 新旧模型字段使用相同校验，导入只恢复参数展示，不恢复连接凭据。 */
    private static void validateModel(ModelSpec model) {
        if (model == null) return;
        text(model.model(), 300);
        require(Double.isFinite(model.temperature()) && model.temperature() >= 0 && model.temperature() <= 2
                && model.maxTokens() >= 1 && model.maxTokens() <= 100_000, "模型比较参数无效");
        require(model.requestTimeoutSeconds() >= 10 && model.requestTimeoutSeconds() <= 180, "模型超时参数无效");
    }

    /** 私有 Memory 只供回放；对引用、长度和数量做边界校验，不从导入内容恢复可执行会话。 */
    private static void validateMemory(GameSnapshot game) {
        var run = game.memory(); if (run == null) return;
        require(run.mode() != null && run.snapshots().size() <= com.example.werewolf.memory.GameMemory.MAX_HISTORY
                && run.discardedSnapshots() >= 0, "Memory 记录数量无效");
        require(run.mode() != com.example.werewolf.memory.GameMemory.Mode.NONE || run.snapshots().isEmpty(), "关闭 Memory 的记录不能包含快照");
        Set<String> all = game.seats().stream().map(Seat::playerId).collect(java.util.stream.Collectors.toSet());
        int lastIndex = -1;
        long memoryBytes = 0;
        for (var snapshot : run.snapshots()) {
            Seat owner = game.seats().stream().filter(s -> s.playerId().equals(snapshot.playerId())).findFirst().orElseThrow();
            require(owner.agentType().equals("LLM") && snapshot.day() >= 1 && snapshot.day() <= game.days()
                    && snapshot.phase() != null && snapshot.eventIndex() >= 0 && snapshot.eventIndex() >= lastIndex && snapshot.eventIndex() < game.events().size()
                    && snapshot.actionSequence() >= 1 && snapshot.actionSequence() <= game.actions().size()
                    && Set.of("INPUT", "COMMITTED").contains(snapshot.stage()), "Memory 快照位置无效");
            lastIndex = snapshot.eventIndex();
            var action = game.actions().get(snapshot.actionSequence() - 1);
            require(action.playerId().equals(snapshot.playerId()) && action.day() == snapshot.day() && action.phase() == snapshot.phase()
                    && (!snapshot.stage().equals("COMMITTED") || action.status().equals("VALID")), "Memory 与行动记录不一致");
            text(snapshot.summary(), 240); text(snapshot.updateStatus(), 40);
            require(Set.of("UNCHANGED", "NO_UPDATE", "UPDATED", "IGNORED_INVALID").contains(snapshot.updateStatus())
                    && snapshot.facts().size() <= com.example.werewolf.memory.GameMemory.MAX_FACTS
                    && snapshot.beliefs().size() <= all.size(), "Memory 内容数量无效");
            Set<String> alive = new HashSet<>(snapshot.alivePlayerIds()), dead = new HashSet<>(snapshot.deadPlayerIds());
            Set<String> partition = new HashSet<>(alive); partition.addAll(dead);
            require(partition.equals(all) && Collections.disjoint(alive, dead)
                    && alive.size() == snapshot.alivePlayerIds().size() && dead.size() == snapshot.deadPlayerIds().size(), "Memory 生死名单无效");
            require(owner.role() == Role.WITCH || snapshot.antidoteAvailable() == null && snapshot.poisonAvailable() == null, "Memory 药剂所属无效");
            Set<String> ids = new HashSet<>();
            for (var fact : snapshot.facts()) {
                text(fact.id(), 80); text(fact.kind(), 40); text(fact.text(), 200);
                require(ids.add(fact.id()) && fact.day() >= 1 && fact.day() <= snapshot.day() && fact.source() != null
                        && (fact.actorId() == null || all.contains(fact.actorId())) && (fact.targetPlayerId() == null || all.contains(fact.targetPlayerId())), "Memory 事实引用无效");
                require(fact.source() != com.example.werewolf.memory.GameMemory.Source.OWN_ACTION || snapshot.playerId().equals(fact.actorId()), "Memory 混入他人私有行动");
                require(fact.source() != com.example.werewolf.memory.GameMemory.Source.PRIVATE || fact.actorId() == null || snapshot.playerId().equals(fact.actorId()), "Memory 私有线索所属无效");
            }
            Set<String> targets = new HashSet<>();
            for (var belief : snapshot.beliefs()) {
                text(belief.reason(), 160);
                require(all.contains(belief.targetPlayerId()) && !belief.targetPlayerId().equals(snapshot.playerId())
                        && targets.add(belief.targetPlayerId()) && belief.alignment() != null && Double.isFinite(belief.confidence())
                        && belief.confidence() >= 0 && belief.confidence() <= 1 && !belief.evidenceIds().isEmpty()
                        && belief.evidenceIds().size() <= 4 && ids.containsAll(belief.evidenceIds()), "Memory 判断或证据引用无效");
            }
            memoryBytes += com.example.werewolf.memory.GameMemory.estimateBytes(snapshot);
        }
        require(memoryBytes <= com.example.werewolf.memory.GameMemory.MAX_ESTIMATED_BYTES, "Memory 内容超过本机保留上限");
    }

    public static ExperimentRecord parse(ObjectMapper mapper, byte[] bytes) {
        require(bytes.length > 0 && bytes.length <= MAX_BYTES, "JSON 文件须非空且不超过 25 MB");
        try {
            ObjectMapper reader = mapper.copy();
            reader.getFactory().setStreamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(64).maxStringLength(100_000).maxNumberLength(32).build());
            reader.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
            reader.disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
            reader.configure(MapperFeature.ALLOW_COERCION_OF_SCALARS, false);
            reader.enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
            reader.enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
            JsonNode root = reader.readTree(bytes);
            require(root != null && root.isObject(), "JSON 顶层须为实验对象");
            // 支持导出的 {record, summary} 以及独立 record；忽略外部汇总和内部 owner。
            JsonNode data = root.has("record") ? root.get("record") : root;
            ExperimentRecord record = reader.treeToValue(data, ExperimentRecord.class);
            validate(record);
            return record;
        } catch (IOException | RuntimeException e) {
            if (e instanceof IllegalArgumentException && !(e instanceof com.fasterxml.jackson.databind.RuntimeJsonMappingException))
                throw (IllegalArgumentException) e;
            // 不回显原始 JSON，以免解析错误暴露文件内的私有内容。
            throw new IllegalArgumentException("JSON 格式或字段无效，请选择本项目导出的完整 JSON 文件");
        }
    }

    static void validate(ExperimentRecord r) {
        require(r != null && r.schemaVersion() == 1, "不支持的实验版本，目前支持 schemaVersion = 1");
        uuid(r.id()); text(r.name(), 80); text(r.engineVersion(), 100);
        text(r.group(), 60); text(r.notes(), 2000);
        require(Set.of("BATCH", "SINGLE", "IMPORTED").contains(r.source()), "实验来源无效");
        require(Set.of("RUNNING", "COMPLETED", "FAILED", "CANCELLED", "INTERRUPTED").contains(r.status()), "实验状态无效");
        instant(r.createdAt()); instant(r.updatedAt());
        require(r.config() != null && r.agentTypes().size() == r.config().playerCount()
                && r.agentTypes().stream().allMatch(AGENTS::contains), "座位 Agent 配置无效");
        seed(r.startSeed());
        require(r.requestedGames() >= 1 && r.requestedGames() <= 200 && r.games().size() <= r.requestedGames(), "实验局数无效");
        require(r.deletedGames() >= 0 && r.deletedGames() <= r.requestedGames()
                && r.deletedGames() + r.games().size() <= r.requestedGames(), "删除局数无效");
        if (r.errorCode() != null) text(r.errorCode(), 100);
        Set<String> ids = new HashSet<>();
        long entries = 0;
        for (GameSnapshot g : r.games()) {
            uuid(g.gameId()); require(ids.add(g.gameId()), "同一实验包含重复的对局编号"); seed(g.seed());
            instant(g.startedAt()); if (g.endedAt() != null) {
                instant(g.endedAt());
                require(!Instant.parse(g.endedAt()).isBefore(Instant.parse(g.startedAt())), "结束时间早于开始时间");
            }
            require(Set.of("IN_PROGRESS", "COMPLETED", "FAILED", "CANCELLED").contains(g.status()) && g.result() != null, "对局状态无效");
            require(g.status().equals("CANCELLED") ? g.result() == GameResult.CANCELLED && g.endedAt() != null
                    : g.result() != GameResult.CANCELLED && g.status().equals("COMPLETED") == (g.result() != GameResult.ONGOING), "对局结果与完成状态不一致");
            require(g.days() >= 1 && g.days() <= 1000, "对局轮次无效");
            if (g.elapsedMillis() != null) number(g.elapsedMillis());
            require(g.seats().size() == r.config().playerCount(), "玩家人数与实验配置不一致");
            Set<String> players = new HashSet<>();
            for (int i = 0; i < g.seats().size(); i++) {
                Seat seat = g.seats().get(i);
                require(seat != null && ("player" + (i + 1)).equals(seat.playerId()) && seat.role() != null && seat.status() != null
                        && r.agentTypes().get(i).equals(seat.agentType()), "玩家身份或座位无效");
                players.add(seat.playerId());
                require(seat.model() == null || seat.agentType().equals("LLM"), "非 LLM 座位不能包含模型参数");
                validateModel(seat.model());
            }
            require(count(g, Role.WEREWOLF) == r.config().werewolves() && count(g, Role.VILLAGER) == r.config().villagers()
                    && count(g, Role.SEER) == r.config().seers() && count(g, Role.WITCH) == r.config().witches(), "身份数量与配置不一致");
            validateModel(g.model());
            validateMemory(g);
            entries += g.actions().size() + (long) g.events().size() + (g.observerNotes() == null ? 0 : g.observerNotes().size());
            require(entries <= 200_000, "行动和事件数量过多");
            int sequence = 0;
            for (var a : g.actions()) {
                require(a != null && a.sequence() == ++sequence && a.day() >= 1 && a.day() <= g.days() && a.phase() != null
                        && players.contains(a.playerId()) && Set.of("VALID", "INVALID", "ERROR", "CANCELLED").contains(a.status()), "行动记录字段无效");
                require(Double.isFinite(a.decisionMillis()) && a.decisionMillis() >= 0 && a.decisionMillis() <= MAX_NUMBER, "行动耗时无效");
                require(!a.status().equals("VALID") || a.action() != null, "合法行动缺少动作类型");
                require(!a.status().equals("CANCELLED") || g.result() == GameResult.CANCELLED, "取消行动必须属于终止对局");
                if (a.targetPlayerId() != null) text(a.targetPlayerId(), 100);
                metrics(a.metrics());
                // 老记录没有诊断；新诊断只允许本地识别的枚举、合理数值和顺序，不执行导入内容。
                require(a.diagnostics().size() <= 2, "模型诊断数量无效");
                int attempt = 0;
                for (var d : a.diagnostics()) {
                    require(d != null && d.code() != null && d.attempt() == ++attempt
                            && (d.httpStatus() == null || d.httpStatus() >= 100 && d.httpStatus() <= 599)
                            && (d.toolCallCount() == null || d.toolCallCount() >= 0 && d.toolCallCount() <= 1000), "模型诊断字段无效");
                    number(d.requestMillis());
                    require(d.repairs().size() <= 2 && new HashSet<>(d.repairs()).size() == d.repairs().size(), "本地修正诊断无效");
                    if (d.completionTokens() != null) number(d.completionTokens());
                    if (d.reasoningTokens() != null) {
                        number(d.reasoningTokens());
                        require(d.completionTokens() == null || d.reasoningTokens() <= d.completionTokens(), "推理用量超过总输出用量");
                    }
                }
                require(a.diagnostics().isEmpty() || a.diagnostics().size() == a.metrics().apiCalls(), "模型诊断与请求次数不一致");
            }
            for (var e : g.events()) {
                require(e != null && e.day() >= 1 && e.day() <= g.days() && e.phase() != null, "回放事件无效");
                text(e.type(), 80); text(e.text(), 100_000);
                if (e.actorId() != null) text(e.actorId(), 100);
                if (e.targetId() != null) text(e.targetId(), 100);
            }
            if (g.observerNotes() != null) validateObserverNotes(g, g.observerNotes());
            if (g.knowledge() != null) {
                validateKnowledge(g);
                entries += g.knowledge().usages().size() + (g.knowledge().snapshot() == null ? 0 : g.knowledge().snapshot().entries().size());
                require(entries <= 200_000, "知识与行动记录数量过多");
            }
        }
        // 用户删除批次中的部分场次后，仍保留最初请求局数，剩余完成局可正常跨电脑导入。
        require(!r.status().equals("COMPLETED") || (r.games().size() + r.deletedGames() == r.requestedGames()
                && !r.games().isEmpty()
                && r.games().stream().allMatch(g -> g.status().equals("COMPLETED"))), "已完成实验缺少完整对局");
    }
    /** 导入知识只用于回放；验证其属于当时行动者，并且与冻结版本和实际阶段相符。 */
    private static void validateKnowledge(GameSnapshot game) {
        Run run = game.knowledge();
        require(run.mode() != null && run.usages().size() <= 20_000, "知识使用记录无效");
        require((run.mode() == Mode.NONE) == (run.snapshot() == null), "知识开关与快照不一致");
        if (run.snapshot() != null) {
            Snapshot snapshot = run.snapshot();
            require(snapshot.schemaVersion() == 1 && snapshot.entries().size() <= KnowledgeBase.MAX_ENTRIES, "知识快照版本或数量无效");
            Set<String> ids = new HashSet<>();
            for (Entry entry : snapshot.entries()) {
                require(entry != null && entry.enabled() && entry.equals(KnowledgeBase.normalize(entry, entry.id()))
                        && ids.add(entry.id()), "知识快照条目无效");
            }
            require(KnowledgeService.snapshot(snapshot.entries()).revision().equals(snapshot.revision()), "知识快照版本校验失败");
        }
        Set<Integer> sequences = new HashSet<>();
        for (Usage usage : run.usages()) {
            require(usage != null && usage.actionSequence() >= 1 && usage.actionSequence() <= game.actions().size()
                    && sequences.add(usage.actionSequence()) && usage.eventIndex() >= 0 && usage.eventIndex() <= game.events().size(),
                    "知识使用记录位置无效");
            var action = game.actions().get(usage.actionSequence() - 1);
            Seat seat = game.seats().stream().filter(s -> s.playerId().equals(usage.playerId())).findFirst().orElse(null);
            require(seat != null && seat.agentType().equals("LLM") && action.playerId().equals(usage.playerId())
                    && action.day() == usage.day() && action.phase() == usage.phase(), "知识使用记录与行动不一致");
            var permitted = KnowledgeBase.forRole(run.snapshot(), run.mode(), seat.role());
            require(KnowledgeBase.select(permitted, usage.phase(), seat.role()).stream().map(Entry::id).toList().equals(usage.entryIds()),
                    "知识使用记录包含不属于当前角色或阶段的条目");
        }
    }
    /** 兼容旧记录回填与 JSON 导入，私有记录只能引用本局玩家和已有时间线。 */
    static void validateObserverNotes(GameSnapshot game, List<ObserverNote> notes) {
        require(notes != null && notes.size() <= 20_000, "观战私有记录数量无效");
        Set<String> players = new HashSet<>(game.seats().stream().map(Seat::playerId).toList());
        for (ObserverNote note : notes) {
            require(note != null && note.day() >= 1 && note.day() <= game.days() && note.phase() != null
                    && note.eventIndex() >= 0 && note.eventIndex() <= game.events().size() && players.contains(note.playerId())
                    && Set.of("CLUE", "DECISION").contains(note.kind()), "观战私有记录字段无效");
            text(note.text(), 1000);
        }
    }
    private static long count(GameSnapshot g, Role role) { return g.seats().stream().filter(s -> s.role() == role).count(); }
    private static void metrics(AgentMetrics m) {
        require(m != null, "缺少行动指标");
        for (long n : new long[]{m.apiCalls(), m.apiFailures(), m.invalidReplies(), m.usageReportedCalls(),
                m.promptTokens(), m.completionTokens(), m.totalTokens(), m.requestMillis()}) number(n);
        require(m.apiCalls() <= 100_000 && m.apiFailures() <= m.apiCalls() && m.usageReportedCalls() <= m.apiCalls()
                && m.invalidReplies() <= m.apiCalls(), "调用指标无效");
    }
    private static void number(long n) { require(n >= 0 && n <= MAX_NUMBER, "指标数值无效"); }
    private static void seed(long n) { require(n >= -9_007_199_254_740_991L && n <= 9_007_199_254_740_991L, "随机种子超出浏览器整数范围"); }
    private static void uuid(String value) { require(value != null && value.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"), "记录编号无效"); }
    private static void text(String s, int max) { require(s != null && s.length() <= max, "文本字段缺失或过长"); }
    private static void instant(String s) {
        require(s != null && s.length() <= 40, "时间字段无效");
        try { Instant.parse(s); } catch (java.time.DateTimeException e) { throw new IllegalArgumentException("时间字段无效"); }
    }
    private static void require(boolean valid, String message) { if (!valid) throw new IllegalArgumentException(message); }
}
