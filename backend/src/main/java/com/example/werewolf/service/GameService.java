package com.example.werewolf.service;

import com.example.werewolf.agent.Agent;
import com.example.werewolf.agent.LlmAgent;
import com.example.werewolf.agent.RandomAgent;
import com.example.werewolf.agent.RuleAgent;
import com.example.werewolf.ai.LlmClient;
import com.example.werewolf.ai.LlmConfig;
import com.example.werewolf.ai.OpenAiCompatibleClient;
import com.example.werewolf.experiment.ExperimentRecord.GameSnapshot;
import com.example.werewolf.experiment.ExperimentRecord.ModelSpec;
import com.example.werewolf.game.AdvanceCommand;
import com.example.werewolf.game.GameConfig;
import com.example.werewolf.game.GameEngine;
import com.example.werewolf.game.GameEvent;
import com.example.werewolf.game.GamePhase;
import com.example.werewolf.game.GameResult;
import com.example.werewolf.game.GameState;
import com.example.werewolf.game.ObserverNote;
import com.example.werewolf.player.PlayerStatus;
import com.example.werewolf.player.Role;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Random;
import java.util.Set;
import java.time.Instant;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import com.example.werewolf.knowledge.KnowledgeBase;
import com.example.werewolf.knowledge.KnowledgeBase.*;
import com.example.werewolf.knowledge.KnowledgeService;

/** 内存对局服务：保存可继续推进的会话，不把 API Key 写入事件或返回值。 */
@Service
public class GameService {
    private final Map<String, TrackedGame> games = new LinkedHashMap<>();
    private int creatingGames;
    private final ObjectMapper mapper;
    private final LlmClient llmClient;
    private final KnowledgeService knowledge;

    public GameService(ObjectMapper mapper) {
        this(mapper, null, new OpenAiCompatibleClient(mapper));
    }

    @Autowired
    public GameService(ObjectMapper mapper, KnowledgeService knowledge) {
        this(mapper, knowledge, new OpenAiCompatibleClient(mapper));
    }

    /** 可替换模型客户端供隔离与存档测试使用，不调用真实模型 API。 */
    public GameService(ObjectMapper mapper, KnowledgeService knowledge, LlmClient client) {
        this.mapper = mapper;
        this.knowledge = knowledge;
        this.llmClient = client;
    }

    public GameView create(CreateGameRequest request) {
        reserveCapacity();
        boolean reserved = true;
        try {
            var prepared = prepare(request);
            synchronized (games) {
                games.put(prepared.run().session().getState().getGameId(), prepared.run());
                // 将预留名额转换为正式会话必须原子完成，避免短暂把同一对局计数两次。
                creatingGames--;
                reserved = false;
            }
            return view(prepared.run().session(), prepared.manual());
        } finally {
            if (reserved) synchronized (games) { creatingGames--; }
        }
    }

    /** 创建前预留容量；只淘汰已结束且成功存档的会话，不能静默移除活跃对局。 */
    private void reserveCapacity() {
        synchronized (games) {
            while (games.size() + creatingGames >= 30) {
                String removable = games.entrySet().stream().filter(e -> e.getValue().archived().get())
                        .map(Map.Entry::getKey).findFirst().orElse(null);
                if (removable == null) throw new IllegalArgumentException("进行中或尚未存档的对局已达到 30 场，请先结束并保存旧对局后再创建");
                games.remove(removable);
            }
            creatingGames++;
        }
    }

    /** 控制器成功保存终局后标记，避免终局尚未落盘就被新对局淘汰。 */
    public void markArchived(String id, GameSnapshot snapshot) {
        if (snapshot.result() == GameResult.ONGOING) return;
        synchronized (games) {
            var run = games.get(id);
            if (run != null) run.archived().set(true);
        }
    }

    private PreparedGame prepare(CreateGameRequest request) {
        if (request == null) throw new IllegalArgumentException("缺少创建对局参数");
        if (request.seed() != null && (request.seed() < -9_007_199_254_740_991L || request.seed() > 9_007_199_254_740_991L))
            throw new IllegalArgumentException("种子须在浏览器可精确表示的整数范围内");
        GameConfig config = request.config() == null ? GameConfig.classicSeven() : request.config();
        List<String> types = request.agentTypes() == null || request.agentTypes().isEmpty()
                ? Collections.nCopies(config.playerCount(), "RANDOM") : request.agentTypes();
        if (types.size() != config.playerCount())
            throw new IllegalArgumentException("Agent 数量必须与玩家总数相同");
        if (types.stream().anyMatch(t -> t == null || !Set.of("RANDOM", "RULE", "LLM").contains(t)))
            throw new IllegalArgumentException("Agent 类型只能是 RANDOM、RULE 或 LLM");
        // 以固定座位编号绑定模型，角色随机分配不能改变模型归属。
        Map<String, LlmConfig> overrides = request.playerModels() == null ? Map.of() : request.playerModels();
        for (var entry : overrides.entrySet()) {
            int index = java.util.stream.IntStream.range(0, types.size())
                    .filter(i -> ("player" + (i + 1)).equals(entry.getKey())).findFirst().orElse(-1);
            if (index < 0 || !types.get(index).equals("LLM") || entry.getValue() == null)
                throw new IllegalArgumentException("独立模型只能配置给本局有效的 LLM 玩家");
        }
        Map<String, ModelSpec> models = new LinkedHashMap<>();
        // 留空也生成并记录实际种子，后续才能用同一配置重跑。
        long seed = request.seed() == null ? new Random().nextLong(9_007_199_254_740_991L) : request.seed();
        Random random = new Random(seed);
        String startedAt = Instant.now().toString();
        List<Agent> agents = new ArrayList<>();
        for (int i = 0; i < types.size(); i++) {
            String type = types.get(i), playerId = "player" + (i + 1);
            LlmConfig selected = overrides.getOrDefault(playerId, request.llm());
            if (type.equals("LLM") && selected == null)
                throw new IllegalArgumentException(playerId + " 缺少模型配置，请配置独立模型或通用模型");
            if (type.equals("LLM")) models.put(playerId, ModelSpec.of(selected));
            agents.add(switch (type) {
                case "RANDOM" -> new RandomAgent(random);
                case "RULE" -> new RuleAgent();
                default -> new LlmAgent(llmClient, selected, mapper);
            });
        }
        // Web 对局的完整私密日志只保存在内存，不写入服务端控制台；Console 演示仍可单独输出。
        GameEngine.GameSession session = new GameEngine(random, ignored -> { }).newSession(config, agents);
        session.configureMemory(types.contains("LLM") ? request.memoryMode() : com.example.werewolf.memory.GameMemory.Mode.NONE, java.util.stream.IntStream.range(0, types.size())
                .filter(i -> types.get(i).equals("LLM")).mapToObj(i -> "player" + (i + 1)).collect(java.util.stream.Collectors.toSet()));
        Mode mode = request.knowledgeMode() == null ? Mode.NONE : request.knowledgeMode();
        if (types.contains("LLM") && mode != Mode.NONE && knowledge == null)
            throw new IllegalArgumentException("知识库尚未配置");
        Snapshot knowledgeSnapshot = !types.contains("LLM") || mode == Mode.NONE ? null : KnowledgeService.snapshot(
                knowledge.get().entries().stream().filter(Entry::enabled).toList());
        List<Usage> usages = new ArrayList<>();
        for (var player : session.getState().getPlayers()) {
            if (player.getAgent() instanceof LlmAgent llm) {
                llm.bindKnowledge(player.getRole(), KnowledgeBase.forRole(knowledgeSnapshot, mode, player.getRole()),
                        (context, selected) -> usages.add(new Usage(session.getState().getActionRecords().size() + 1,
                                context.dayNumber(), context.phase(), session.getState().getEvents().size(),
                                context.playerId(), selected.stream().map(Entry::id).toList())));
            }
        }
        boolean manual = Boolean.TRUE.equals(request.manual()) || types.contains("LLM");
        if (!manual) {
            while (session.getState().getResult() == GameResult.ONGOING)
                session.advance(session.getAvailableCommand());
        }
        return new PreparedGame(new TrackedGame(session, seed, List.copyOf(types), startedAt,
                    Map.copyOf(models),
                    types.contains("LLM") ? mode : null, knowledgeSnapshot, usages, new java.util.concurrent.atomic.AtomicBoolean(), new AdvanceLedger()), manual);
    }

    public GameView advance(String id, AdvanceCommand command) {
        return advance(id, command, null, null, null);
    }
    /** 请求号重放同一响应，行动号和版本栅栏防止迟到请求执行下一名玩家。 */
    public GameView advance(String id, AdvanceCommand command, String requestId, String expectedActionId, Long expectedRevision) {
        var run = tracked(id);
        GameEngine.GameSession session = run.session();
        synchronized (session) {
            var ledger = run.advancement();
            boolean guarded = requestId != null || expectedActionId != null || expectedRevision != null;
            if (guarded) {
                if (requestId == null || !requestId.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
                        || expectedActionId == null || expectedRevision == null || expectedRevision < 0)
                    throw new IllegalArgumentException("推进请求缺少有效的请求号、行动号或版本");
                if (requestId.equals(ledger.lastRequestId)) {
                    if (command != ledger.lastCommand || !expectedActionId.equals(ledger.lastActionId) || expectedRevision != ledger.lastRevision)
                        throw new AdvanceConflict("同一请求号不能用于不同的推进操作，请刷新对局状态");
                    if (ledger.failure != null) throw ledger.failure;
                    return view(session, true);
                }
                if (!expectedActionId.equals(ledger.actionId) || expectedRevision != ledger.revision)
                    throw new AdvanceConflict("这次推进的行动状态已变化，未重复调用模型，请刷新后继续");
            }
            ledger.lastRequestId = requestId; ledger.lastActionId = ledger.actionId; ledger.lastRevision = ledger.revision;
            ledger.lastCommand = command; ledger.failure = null;
            try {
                session.advance(command);
                ledger.actionId = java.util.UUID.randomUUID().toString();
            } catch (RuntimeException e) {
                ledger.failure = e; ledger.revision++; throw e;
            }
            ledger.revision++;
            return view(session, true);
        }
    }
    public static final class AdvanceConflict extends IllegalArgumentException {
        public AdvanceConflict(String message) { super(message); }
    }
    private static final class AdvanceLedger {
        String actionId = java.util.UUID.randomUUID().toString(), lastRequestId, lastActionId;
        long revision, lastRevision;
        AdvanceCommand lastCommand;
        RuntimeException failure;
    }

    /** 不先获取会话锁，结束请求才能及时中断正在等待的模型调用。 */
    public GameView stop(String id) {
        var session = find(id);
        session.stop();
        synchronized (session) { return view(session, false); }
    }
    /** 删除存档后移除近期对局入口，避免将它再次显示为未存档对局。 */
    public void forget(String id) { synchronized (games) { games.remove(id); } }

    /** 解除请求保护不会触发模型，也不会改变当前玩家、阶段或药剂。 */
    public GameView allowRetry(String id) {
        var session = find(id);
        synchronized (session) { session.allowRetry(); return view(session, true); }
    }

    public List<GameSummary> list() {
        return list(id -> true);
    }
    /** 先按拥有者筛选，再读取会话，陌生浏览器的列表不应等待他人的模型请求。 */
    public List<GameSummary> list(java.util.function.Predicate<String> visible) {
        List<TrackedGame> runs;
        synchronized (games) {
            runs = games.entrySet().stream().filter(e -> visible.test(e.getKey())).map(Map.Entry::getValue).toList();
        }
        return runs.stream().map(run -> {
            GameEngine.GameSession s = run.session();
            synchronized (s) { return summary(s.getState()); }
        }).toList().reversed();
    }

    public GameView get(String id) {
        GameEngine.GameSession session = find(id);
        synchronized (session) { return view(session, session.getState().getResult() == GameResult.ONGOING); }
    }

    /** 本地观战数据与普通对局视图分开；Agent 决策只从引擎创建的 AgentContext 取值。 */
    public ObserverView observe(String id) {
        TrackedGame run = tracked(id);
        GameEngine.GameSession session = run.session();
        synchronized (session) {
            GameState state = session.getState();
            List<PlayerView> players = state.getPlayers().stream().map(p ->
                    new PlayerView(p.getId(), p.getName(), p.getRole(), p.getStatus())).toList();
            String actor = session.getNextActorId();
            var decision = actor != null && run.models().containsKey(actor)
                    ? new DecisionStatus(actor, run.models().get(actor), session.decisionRecovery()) : null;
            return new ObserverView(players, state.getObserverNotes(), knowledgeRun(run), state.getActionRecords(), run.models(), state.getMemory(), decision);
        }
    }

    private GameEngine.GameSession find(String id) {
        return tracked(id).session();
    }

    private TrackedGame tracked(String id) {
        synchronized (games) {
            TrackedGame run = games.get(id);
            if (run == null) throw new NoSuchElementException("对局不存在或服务已重启");
            return run;
        }
    }

    /** 实验快照供观战用户存档，不放入普通对局响应或 AgentContext。 */
    public RecordData snapshot(String id) {
        TrackedGame run = tracked(id);
        synchronized (run.session()) {
            return new RecordData(run.session().getState().getConfig(), run.agentTypes(),
                    GameSnapshot.capture(run.session().getState(), run.seed(), run.agentTypes(), run.startedAt(), null, false)
                            .withSeatModels(run.models())
                            .withKnowledge(knowledgeRun(run)));
        }
    }
    private record TrackedGame(GameEngine.GameSession session, long seed, List<String> agentTypes,
                                String startedAt, Map<String, ModelSpec> models, Mode knowledgeMode, Snapshot knowledgeSnapshot,
                                List<Usage> usages, java.util.concurrent.atomic.AtomicBoolean archived, AdvanceLedger advancement) { }
    private record PreparedGame(TrackedGame run, boolean manual) { }
    private Run knowledgeRun(TrackedGame game) {
        return game.knowledgeMode() == null ? null : new Run(game.knowledgeMode(), game.knowledgeSnapshot(), game.usages());
    }
    public record RecordData(GameConfig config, List<String> agentTypes, GameSnapshot game) { }

    private GameSummary summary(GameState state) {
        return new GameSummary(state.getGameId(), state.getResult(), state.getDayNumber(),
                state.getEvents().size(), state.getConfig().playerCount(), state.getPhase());
    }

    private GameView view(GameEngine.GameSession session, boolean manual) {
        GameState state = session.getState();
        boolean complete = state.getResult() != GameResult.ONGOING;
        List<PlayerView> players = state.getPlayers().stream().map(p ->
                new PlayerView(p.getId(), p.getName(), complete ? p.getRole() : null, p.getStatus())).toList();
        List<GameEvent> events = complete ? state.getEvents() : state.getEvents().stream().map(this::publicEvent).toList();
        // 夜间行动者的 ID 本身会暴露身份；只在白天公开下一位玩家。
        boolean publicActor = state.getPhase() == GamePhase.DAY_DISCUSSION || state.getPhase() == GamePhase.DAY_VOTE;
        var ledger = tracked(state.getGameId()).advancement();
        return new GameView(summary(state), state.getConfig(), players, events,
                manual, session.getAvailableCommand(), publicActor ? session.getNextActorId() : null, session.retryBlocked(),
                complete ? null : ledger.actionId, ledger.revision, session.decisionRecovery());
    }

    private GameEvent publicEvent(GameEvent event) {
        // 未结束的对局不能通过接口泄露真实身份、夜间目标或查验结果。
        String text = switch (event.type()) {
            case "ROLE_ASSIGNED" -> event.actorId() + " 已收到身份牌";
            case "WOLF_VOTE" -> "一名狼人已提交夜间行动";
            case "WOLF_TARGET" -> "狼人目标已确定";
            case "SEER_CHECK" -> "预言家已完成查验";
            case "WITCH_ACTION" -> "女巫已完成夜间行动";
            default -> event.text();
        };
        boolean privateAction = Set.of("WOLF_VOTE", "WOLF_TARGET", "SEER_CHECK", "WITCH_ACTION").contains(event.type());
        return new GameEvent(event.day(), event.phase(), event.type(),
                privateAction ? null : event.actorId(), privateAction ? null : event.targetId(), text);
    }

    public record CreateGameRequest(GameConfig config, List<String> agentTypes, Long seed,
                                    LlmConfig llm, Boolean manual, Mode knowledgeMode,
                                    String experimentName, String experimentGroup, String experimentNotes,
                                    Map<String, LlmConfig> playerModels, com.example.werewolf.memory.GameMemory.Mode memoryMode) {
        public CreateGameRequest(GameConfig config, List<String> agentTypes, Long seed, LlmConfig llm, Boolean manual,
                                 Mode knowledgeMode, String experimentName, String experimentGroup, String experimentNotes,
                                 Map<String, LlmConfig> playerModels) {
            this(config, agentTypes, seed, llm, manual, knowledgeMode, experimentName, experimentGroup, experimentNotes,
                    playerModels, com.example.werewolf.memory.GameMemory.Mode.NONE);
        }
        /** 保留原请求协议；未设置独立模型的座位继承通用配置。 */
        public CreateGameRequest(GameConfig config, List<String> agentTypes, Long seed, LlmConfig llm, Boolean manual,
                                 Mode knowledgeMode, String experimentName, String experimentGroup, String experimentNotes) {
            this(config, agentTypes, seed, llm, manual, knowledgeMode, experimentName, experimentGroup, experimentNotes, null);
        }
        public CreateGameRequest(GameConfig config, List<String> agentTypes, Long seed, LlmConfig llm, Boolean manual) {
            this(config, agentTypes, seed, llm, manual, Mode.NONE, null, null, null);
        }
        public CreateGameRequest(GameConfig config, List<String> agentTypes, Long seed, LlmConfig llm, Boolean manual, Mode knowledgeMode) {
            this(config, agentTypes, seed, llm, manual, knowledgeMode, null, null, null);
        }
    }
    public record GameSummary(String gameId, GameResult result, int days, int eventCount,
                              int playerCount, GamePhase phase) { }
    public record PlayerView(String id, String name, Role role, PlayerStatus status) { }
    public record GameView(GameSummary summary, GameConfig config, List<PlayerView> players,
                           List<GameEvent> events, boolean manual,
                           AdvanceCommand nextCommand, String nextActorId, boolean retryBlocked,
                           String nextActionId, long actionRevision, Agent.Recovery recovery) { }
    public record DecisionStatus(String playerId, ModelSpec model, Agent.Recovery recovery) { }
    public record ObserverView(List<PlayerView> players, List<ObserverNote> notes, Run knowledge,
                               List<com.example.werewolf.game.ActionRecord> actions, Map<String, ModelSpec> models,
                               com.example.werewolf.memory.GameMemory.Run memory, DecisionStatus currentDecision) { }
}
