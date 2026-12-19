package com.example.werewolf.experiment;

import com.example.werewolf.ai.LlmConfig;
import com.example.werewolf.ai.DecisionMode;
import com.example.werewolf.game.*;
import com.example.werewolf.player.PlayerStatus;
import com.example.werewolf.player.Role;
import java.time.Instant;
import java.util.List;
import com.example.werewolf.knowledge.KnowledgeBase.Run;

/** 可持久化的实验数据契约。所有身份与行动只供创建实验的用户分析。 */
public record ExperimentRecord(int schemaVersion, String engineVersion, String id, String name,
                               String source, String status, String createdAt, String updatedAt,
                               GameConfig config, List<String> agentTypes, long startSeed,
                               int requestedGames, List<GameSnapshot> games, String errorCode, String group, String notes, int deletedGames) {
    public static final String ENGINE_VERSION = "0.6.1-auto-recovery";
    public ExperimentRecord {
        agentTypes = List.copyOf(agentTypes);
        games = List.copyOf(games);
        // 老版本没有分组和备注，读取时按未分组兼容。
        group = group == null ? "" : group;
        notes = notes == null ? "" : notes;
    }
    public ExperimentRecord(int schemaVersion, String engineVersion, String id, String name,
                            String source, String status, String createdAt, String updatedAt, GameConfig config,
                            List<String> agentTypes, long startSeed, int requestedGames, List<GameSnapshot> games,
                            String errorCode, String group, String notes) {
        this(schemaVersion, engineVersion, id, name, source, status, createdAt, updatedAt, config,
                agentTypes, startSeed, requestedGames, games, errorCode, group, notes, 0);
    }
    public ExperimentRecord(int schemaVersion, String engineVersion, String id, String name,
                            String source, String status, String createdAt, String updatedAt, GameConfig config,
                            List<String> agentTypes, long startSeed, int requestedGames, List<GameSnapshot> games, String errorCode) {
        this(schemaVersion, engineVersion, id, name, source, status, createdAt, updatedAt, config,
                agentTypes, startSeed, requestedGames, games, errorCode, "", "");
    }

    /** 模型配置只保留可比较参数；API Key 与服务地址不进入记录。 */
    public record ModelSpec(String model, double temperature, int maxTokens, DecisionMode decisionMode,
                            Integer requestTimeoutSeconds, com.example.werewolf.ai.TokenLimitParameter tokenLimitParameter,
                            Boolean enableThinking, com.example.werewolf.ai.ToolChoiceMode toolChoiceMode,
                            com.example.werewolf.ai.ThinkingStyle thinkingStyle, com.example.werewolf.ai.ReasoningEffort reasoningEffort,
                            com.example.werewolf.ai.TokenBudgetScope tokenBudgetScope) {
        public ModelSpec(String model, double temperature, int maxTokens, DecisionMode decisionMode, Integer requestTimeoutSeconds,
                         com.example.werewolf.ai.TokenLimitParameter tokenLimitParameter, Boolean enableThinking,
                         com.example.werewolf.ai.ToolChoiceMode toolChoiceMode) {
            this(model, temperature, maxTokens, decisionMode, requestTimeoutSeconds, tokenLimitParameter, enableThinking, toolChoiceMode,
                    com.example.werewolf.ai.ThinkingStyle.ENABLE_THINKING, null, com.example.werewolf.ai.TokenBudgetScope.UNKNOWN);
        }
        public ModelSpec {
            decisionMode = decisionMode == null ? DecisionMode.JSON : decisionMode;
            requestTimeoutSeconds = requestTimeoutSeconds == null ? 45 : requestTimeoutSeconds;
            tokenLimitParameter = tokenLimitParameter == null ? com.example.werewolf.ai.TokenLimitParameter.MAX_TOKENS : tokenLimitParameter;
            toolChoiceMode = toolChoiceMode == null ? com.example.werewolf.ai.ToolChoiceMode.REQUIRED : toolChoiceMode;
            thinkingStyle = thinkingStyle == null ? com.example.werewolf.ai.ThinkingStyle.ENABLE_THINKING : thinkingStyle;
            tokenBudgetScope = tokenBudgetScope == null ? com.example.werewolf.ai.TokenBudgetScope.UNKNOWN : tokenBudgetScope;
        }
        public ModelSpec(String model, double temperature, int maxTokens, DecisionMode decisionMode,
                         Integer requestTimeoutSeconds, com.example.werewolf.ai.TokenLimitParameter tokenLimitParameter) {
            this(model, temperature, maxTokens, decisionMode, requestTimeoutSeconds, tokenLimitParameter, null, com.example.werewolf.ai.ToolChoiceMode.REQUIRED);
        }
        public ModelSpec(String model, double temperature, int maxTokens, DecisionMode decisionMode) {
            this(model, temperature, maxTokens, decisionMode, 45, com.example.werewolf.ai.TokenLimitParameter.MAX_TOKENS);
        }
        /** 旧存档与旧调用在新增工具模式之前均为 JSON 决策。 */
        public ModelSpec(String model, double temperature, int maxTokens) { this(model, temperature, maxTokens, DecisionMode.JSON); }
        public static ModelSpec of(LlmConfig config) {
            return config == null ? null : new ModelSpec(config.model(), config.temperature(), config.maxTokens(), config.decisionMode(),
                    config.requestTimeoutSeconds(), config.tokenLimitParameter(), config.enableThinking(), config.toolChoiceMode(),
                    config.thinkingStyle(), config.reasoningEffort(), config.tokenBudgetScope());
        }
    }
    /** 座位仅保存去除连接地址和密钥的模型参数；旧存档从整局 model 回退。 */
    public record Seat(String playerId, Role role, String agentType, PlayerStatus status, ModelSpec model) {
        public Seat(String playerId, Role role, String agentType, PlayerStatus status) {
            this(playerId, role, agentType, status, null);
        }
    }

    public record GameSnapshot(String gameId, long seed, String startedAt, String endedAt,
                                String status, GameResult result, int days, Long elapsedMillis,
                                ModelSpec model, List<Seat> seats, List<ActionRecord> actions,
                                List<GameEvent> events, List<ObserverNote> observerNotes, Run knowledge,
                                com.example.werewolf.memory.GameMemory.Run memory) {
        /** 旧存档及旧调用未保存 Memory，按未知记录保留，不根据观战数据补造记忆。 */
        public GameSnapshot(String gameId, long seed, String startedAt, String endedAt, String status, GameResult result,
                            int days, Long elapsedMillis, ModelSpec model, List<Seat> seats, List<ActionRecord> actions,
                            List<GameEvent> events, List<ObserverNote> observerNotes, Run knowledge) {
            this(gameId, seed, startedAt, endedAt, status, result, days, elapsedMillis, model, seats, actions, events, observerNotes, knowledge, null);
        }
        public GameSnapshot {
            seats = List.copyOf(seats);
            actions = List.copyOf(actions);
            events = List.copyOf(events);
            // null 表示旧存档从未保存此字段；空列表表示新存档已保存但暂无私有记录。
            observerNotes = observerNotes == null ? null : List.copyOf(observerNotes);
        }
        public static GameSnapshot capture(GameState state, long seed, List<String> types,
                                            String startedAt, ModelSpec model, boolean failed) {
            boolean complete = state.getResult() != GameResult.ONGOING;
            String endedAt = complete ? state.getEndedAt() : failed ? Instant.now().toString() : null;
            var seats = java.util.stream.IntStream.range(0, state.getPlayers().size()).mapToObj(i -> {
                var player = state.getPlayers().get(i);
                return new Seat(player.getId(), player.getRole(), types.get(i), player.getStatus());
            }).toList();
            return new GameSnapshot(state.getGameId(), seed, startedAt, endedAt,
                    state.getResult() == GameResult.CANCELLED ? "CANCELLED" : failed ? "FAILED" : complete ? "COMPLETED" : "IN_PROGRESS", state.getResult(),
                    state.getDayNumber(), endedAt == null ? null :
                    java.time.Duration.between(Instant.parse(startedAt), Instant.parse(endedAt)).toMillis(),
                    model, seats, state.getActionRecords(), state.getEvents(), state.getObserverNotes(), null, state.getMemory());
        }
        public GameSnapshot withObserverNotes(List<ObserverNote> notes) {
            return new GameSnapshot(gameId, seed, startedAt, endedAt, status, result, days, elapsedMillis,
                    model, seats, actions, events, notes, knowledge, memory);
        }
        public GameSnapshot withKnowledge(Run value) {
            return new GameSnapshot(gameId, seed, startedAt, endedAt, status, result, days, elapsedMillis,
                    model, seats, actions, events, observerNotes, value, memory);
        }
        public GameSnapshot withSeatModels(java.util.Map<String, ModelSpec> models) {
            var updated = seats.stream().map(s -> new Seat(s.playerId(), s.role(), s.agentType(), s.status(), models.get(s.playerId()))).toList();
            var distinct = models.values().stream().distinct().toList();
            // 只有全部 LLM 使用相同参数时才保留整局摘要，混合局以座位参数为准。
            ModelSpec common = distinct.size() == 1 ? distinct.getFirst() : null;
            return new GameSnapshot(gameId, seed, startedAt, endedAt, status, result, days, elapsedMillis,
                    common, updated, actions, events, observerNotes, knowledge, memory);
        }
        public ModelSpec modelFor(Seat seat) {
            return !seat.agentType().equals("LLM") ? null : seat.model() == null ? model : seat.model();
        }
    }

    public record Summary(int completedGames, int failedGames, int wolfWins, int goodWins,
                           double averageDays, long actionAttempts, long validActions,
                           long invalidActions, long failedActions, long invalidReplies,
                           long apiCalls, long apiFailures, long usageReportedCalls,
                           long promptTokens, long completionTokens, long totalTokens,
                           double decisionMillis, long requestMillis) {
        public static Summary of(List<GameSnapshot> games) {
            var completed = games.stream().filter(g -> g.status().equals("COMPLETED")).toList();
            var actions = games.stream().flatMap(g -> g.actions().stream()).toList();
            return new Summary(completed.size(), (int) games.stream().filter(g -> g.status().equals("FAILED")).count(),
                    (int) completed.stream().filter(g -> g.result() == GameResult.WEREWOLF_WIN).count(),
                    (int) completed.stream().filter(g -> g.result() == GameResult.VILLAGER_WIN).count(),
                    completed.stream().mapToInt(GameSnapshot::days).average().orElse(0), actions.size(),
                    actions.stream().filter(a -> a.status().equals("VALID")).count(),
                    actions.stream().filter(a -> a.status().equals("INVALID")).count(),
                    actions.stream().filter(a -> a.status().equals("ERROR")).count(),
                    actions.stream().mapToLong(a -> a.metrics().invalidReplies()).sum(),
                    actions.stream().mapToLong(a -> a.metrics().apiCalls()).sum(),
                    actions.stream().mapToLong(a -> a.metrics().apiFailures()).sum(),
                    actions.stream().mapToLong(a -> a.metrics().usageReportedCalls()).sum(),
                    actions.stream().mapToLong(a -> a.metrics().promptTokens()).sum(),
                    actions.stream().mapToLong(a -> a.metrics().completionTokens()).sum(),
                    actions.stream().mapToLong(a -> a.metrics().totalTokens()).sum(),
                    actions.stream().mapToDouble(ActionRecord::decisionMillis).sum(),
                    actions.stream().mapToLong(a -> a.metrics().requestMillis()).sum());
        }
    }
    public record View(ExperimentRecord record, Summary summary, String metadataRevision) { }
    public View view() { return new View(this, Summary.of(games), ExperimentMetadata.revision(name, group, notes)); }
    public record ListItem(String id, String name, String source, String status, String createdAt,
                            long startSeed, int requestedGames, int recordedGames, Summary summary,
                            String group, String notes, GameConfig config, List<String> agentTypes,
                            List<String> models, List<String> knowledgeModes, List<String> knowledgeRevisions, List<String> memoryModes) { }
    public ListItem listItem() {
        return new ListItem(id, name, source, status, createdAt, startSeed, requestedGames, games.size(), Summary.of(games),
                group, notes, config, agentTypes, games.stream().flatMap(g -> ExperimentAnalysis.modelNames(g).stream()).distinct().sorted().toList(),
                games.stream().map(ExperimentAnalysis::knowledgeMode).distinct().sorted().toList(),
                games.stream().map(ExperimentAnalysis::knowledgeRevision).filter(java.util.Objects::nonNull).distinct().sorted().toList(),
                games.stream().map(ExperimentAnalysis::memoryMode).distinct().sorted().toList());
    }
}
