package com.example.werewolf.game;

import com.example.werewolf.agent.ActionType;
import com.example.werewolf.agent.Agent;
import com.example.werewolf.agent.AgentContext;
import com.example.werewolf.agent.AgentResponse;
import com.example.werewolf.agent.RandomAgent;
import com.example.werewolf.message.GameMessage;
import com.example.werewolf.player.Player;
import com.example.werewolf.player.Role;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** 纯 Java 游戏引擎：负责规则、状态和 Agent 调度，不依赖 Spring、前端或模型接口。 */
public final class GameEngine {
    private final Random random;
    private final Consumer<String> logger;

    public GameEngine(Random random) { this(random, System.out::println); }
    public GameEngine(Random random, Consumer<String> logger) {
        this.random = Objects.requireNonNull(random);
        this.logger = Objects.requireNonNull(logger);
    }

    /** 兼容 Milestone 1：经典 7 人、7 个 RandomAgent，一次运行至结束。 */
    public GameState start() {
        List<Agent> agents = new ArrayList<>();
        for (int i = 0; i < GameConfig.classicSeven().playerCount(); i++) agents.add(new RandomAgent(random));
        return start(agents);
    }

    public GameState start(List<Agent> agents) { return start(GameConfig.classicSeven(), agents); }

    public GameState start(GameConfig config, List<Agent> agents) {
        GameSession session = newSession(config, agents);
        // 自动模式和手动模式共用同一条状态机路径，避免两套规则逐渐产生差异。
        while (session.state.getResult() == GameResult.ONGOING) session.advance(session.getAvailableCommand());
        return session.state;
    }

    /** 创建可逐步推进的对局；此方法只洗牌并进入第一个夜间阶段，不调用 Agent。 */
    public GameSession newSession(GameConfig config, List<Agent> agents) {
        Objects.requireNonNull(config);
        if (agents == null || agents.size() != config.playerCount() || agents.stream().anyMatch(Objects::isNull))
            throw new IllegalArgumentException("Agent 数量必须与玩家总数相同");
        List<Role> roles = config.roles();
        Collections.shuffle(roles, random);
        List<Player> players = new ArrayList<>();
        for (int i = 0; i < roles.size(); i++)
            players.add(new Player("player" + (i + 1), "Player" + (i + 1), roles.get(i), agents.get(i)));
        GameState state = new GameState(UUID.randomUUID().toString(), config, players, logger);
        state.event("GAME_START", null, null, "======== GAME START ========");
        for (Player player : players)
            state.event("ROLE_ASSIGNED", player.getId(), null, player.getName() + " -> " + player.getRole());
        // 狼队友信息仅写入对应狼人的私有信息，不能进入公共发言。
        for (Player wolf : players.stream().filter(p -> p.getRole() == Role.WEREWOLF).toList()) {
            List<String> teammates = players.stream().filter(p -> p.getRole() == Role.WEREWOLF && p != wolf)
                    .map(Player::getId).toList();
            state.privateInfo(wolf.getId(), "Wolf teammate: " + String.join(", ", teammates));
        }
        GameSession session = new GameSession(state);
        session.enterPhase(GamePhase.NIGHT_WEREWOLF);
        return session;
    }

    /** 存活狼人归零时好人胜；否则狼人达到人数优势时狼人胜。 */
    public static GameResult winner(List<Player> players) {
        long wolves = players.stream().filter(p -> p.isAlive() && p.getRole() == Role.WEREWOLF).count();
        long good = players.stream().filter(p -> p.isAlive() && p.getRole() != Role.WEREWOLF).count();
        if (wolves == 0) return GameResult.VILLAGER_WIN;
        if (wolves >= good) return GameResult.WEREWOLF_WIN;
        return GameResult.ONGOING;
    }

    private String choosePlurality(List<String> votes) {
        if (votes.isEmpty()) return null;
        Map<String, Long> counts = votes.stream().collect(Collectors.groupingBy(v -> v, Collectors.counting()));
        long max = counts.values().stream().mapToLong(Long::longValue).max().orElseThrow();
        List<String> tied = counts.entrySet().stream().filter(e -> e.getValue() == max)
                .map(Map.Entry::getKey).sorted().toList();
        // 排序后再随机，固定种子下即使 Map 遍历顺序变化也能复现平票结果。
        return tied.get(random.nextInt(tied.size()));
    }

    private List<Player> alive(GameState state) { return state.getPlayers().stream().filter(Player::isAlive).toList(); }
    private List<String> otherAliveIds(GameState state, Player actor) {
        return alive(state).stream().filter(p -> p != actor).map(Player::getId).toList();
    }
    private Player player(GameState state, String id) {
        return state.getPlayers().stream().filter(p -> p.getId().equals(id)).findFirst().orElseThrow();
    }

    /** 每个请求只推进一个玩家行动或一个明确的阶段边界。 */
    public final class GameSession {
        private final GameState state;
        private List<Player> actors = List.of();
        private int actorIndex;
        private final List<String> wolfVotes = new ArrayList<>();
        private final List<String> dayVotes = new ArrayList<>();
        private final Set<String> savedTargets = new LinkedHashSet<>();
        private final Set<String> poisonedTargets = new LinkedHashSet<>();
        private String wolfTarget;
        private boolean dayResolved;
        // 独立锁让结束请求无需等待模型占用的会话锁；线程引用只在请求执行期间有效。
        private final Object executionLock = new Object();
        private volatile boolean stopRequested;
        private Thread executingThread;

        private GameSession(GameState state) { this.state = state; }
        public GameState getState() { return state; }
        /** 只在开局时启用指定玩家的记忆；Random/Rule 默认保持原行为。 */
        public synchronized void configureMemory(com.example.werewolf.memory.GameMemory.Mode mode, Set<String> players) {
            if (!state.getActionRecords().isEmpty()) throw new IllegalArgumentException("对局开始后不能修改 Memory 模式");
            state.memoryBook().configure(mode, players);
        }

        public synchronized String getNextActorId() {
            return actorIndex < actors.size() ? actors.get(actorIndex).getId() : null;
        }

        public synchronized AdvanceCommand getAvailableCommand() {
            if (state.getResult() != GameResult.ONGOING) return AdvanceCommand.NONE;
            if (state.getPhase() == GamePhase.DAY_RESOLVE && dayResolved) return AdvanceCommand.END_DAY;
            return actorIndex < actors.size() ? AdvanceCommand.NEXT_ACTION : AdvanceCommand.COMPLETE_PHASE;
        }

        public synchronized void advance(AdvanceCommand command) {
            synchronized (executionLock) {
                if (stopRequested) { finishStop(); throw new IllegalArgumentException("对局已结束"); }
                executingThread = Thread.currentThread();
            }
            try {
                if (command == null || command != getAvailableCommand())
                    throw new IllegalArgumentException("当前阶段不允许该推进指令；应使用 " + getAvailableCommand());
                if (command == AdvanceCommand.NEXT_ACTION && retryBlocked())
                    throw new IllegalStateException("本次行动已连续失败3次，已暂停模型请求；请先查看诊断，再点击‘解除重试保护’");
                switch (command) {
                    case NEXT_ACTION -> actNext();
                    case COMPLETE_PHASE -> completePhase();
                    case END_DAY -> endDay();
                    default -> throw new IllegalArgumentException("对局已结束");
                }
            } catch (StopRequested ignored) {
                // 已经返回的模型响应不执行，停止不伪装为失败或阵营胜利。
                finishStop();
            } finally {
                synchronized (executionLock) {
                    executingThread = null;
                    if (stopRequested) Thread.interrupted();
                }
                if (stopRequested) finishStop();
            }
        }

        /** 可在模型等待时调用；中断本机等待不保证第三方服务停止计费。重复结束保持原结果。 */
        public void stop() {
            synchronized (executionLock) {
                stopRequested = true;
                if (executingThread != null) executingThread.interrupt();
            }
            synchronized (this) { finishStop(); }
        }
        private void finishStop() {
            if (state.getResult() != GameResult.ONGOING) return;
            state.result(GameResult.CANCELLED);
            state.phase(GamePhase.GAME_OVER);
            state.event("GAME_STOPPED", null, null, "用户已终止对局，无阵营获胜；已有过程保留供回放。");
        }
        private static final class StopRequested extends RuntimeException { }

        /** 在玩家行动开始前检查保护，阻止连续点击产生新的请求或重复失败记录。 */
        public synchronized boolean retryBlocked() {
            return getAvailableCommand() == AdvanceCommand.NEXT_ACTION && actors.get(actorIndex).getAgent().retryBlocked();
        }
        public synchronized void allowRetry() {
            if (!retryBlocked()) throw new IllegalArgumentException("当前行动没有触发重试保护");
            actors.get(actorIndex).getAgent().allowRetry();
        }
        public synchronized Agent.Recovery decisionRecovery() {
            return getAvailableCommand() == AdvanceCommand.NEXT_ACTION ? actors.get(actorIndex).getAgent().recovery() : null;
        }

        private void enterPhase(GamePhase phase) {
            state.phase(phase);
            actorIndex = 0;
            actors = switch (phase) {
                case NIGHT_WEREWOLF -> alive(state).stream().filter(p -> p.getRole() == Role.WEREWOLF).toList();
                case NIGHT_SEER -> alive(state).stream().filter(p -> p.getRole() == Role.SEER).toList();
                case NIGHT_WITCH -> alive(state).stream().filter(p -> p.getRole() == Role.WITCH).toList();
                case DAY_DISCUSSION, DAY_VOTE -> alive(state);
                default -> List.of();
            };
            state.event("PHASE_CHANGED", null, null, "进入 " + phase + "，第 " + state.getDayNumber() + " 天");
            // 没有该身份时直接跳过空阶段，按钮始终对应一个真实可执行的步骤。
            if (actors.isEmpty() && phase == GamePhase.NIGHT_SEER) enterPhase(GamePhase.NIGHT_WITCH);
            else if (actors.isEmpty() && phase == GamePhase.NIGHT_WITCH) enterPhase(GamePhase.NIGHT_RESOLVE);
        }

        private void actNext() {
            Player actor = actors.get(actorIndex);
            if (!actor.isAlive()) throw new IllegalStateException("死亡玩家不能行动");
            switch (state.getPhase()) {
                case NIGHT_WEREWOLF -> actWolf(actor);
                case NIGHT_SEER -> actSeer(actor);
                case NIGHT_WITCH -> actWitch(actor);
                case DAY_DISCUSSION -> actSpeaker(actor);
                case DAY_VOTE -> actVoter(actor);
                default -> throw new IllegalStateException("当前阶段没有玩家行动");
            }
            actorIndex++;
        }

        private void actWolf(Player actor) {
            List<String> targets = alive(state).stream().filter(p -> p.getRole() != Role.WEREWOLF)
                    .map(Player::getId).toList();
            act(actor, List.of(ActionType.KILL, ActionType.PASS), Map.of(ActionType.KILL, targets), null, response -> {
                if (response.action() == ActionType.KILL) wolfVotes.add(response.targetPlayerId());
                state.event("WOLF_VOTE", actor.getId(), response.targetPlayerId(),
                        actor.getName() + " -> " + response.action() + " " + response.targetPlayerId());
                });
        }

        private void actSeer(Player actor) {
            act(actor, List.of(ActionType.CHECK), Map.of(ActionType.CHECK, otherAliveIds(state, actor)), null, response -> {
                Player target = player(state, response.targetPlayerId());
                String result = target.getRole() == Role.WEREWOLF ? "WEREWOLF" : "GOOD";
                state.privateInfo(actor.getId(), "Night " + state.getDayNumber() + ": " + target.getId() + " is " + result);
                state.event("SEER_CHECK", actor.getId(), target.getId(),
                        actor.getName() + " checks " + target.getName() + ": " + result);
                });
        }

        private void actWitch(Player actor) {
            List<ActionType> actions = new ArrayList<>(List.of(ActionType.PASS));
            Map<ActionType, List<String>> targets = new EnumMap<>(ActionType.class);
            if (state.isAntidoteAvailable(actor.getId()) && wolfTarget != null
                    && (GameRule.ALLOW_WITCH_SELF_SAVE || !wolfTarget.equals(actor.getId()))) {
                actions.add(ActionType.SAVE);
                targets.put(ActionType.SAVE, List.of(wolfTarget));
            }
            if (state.isPoisonAvailable(actor.getId())) {
                List<String> poisonTargets = otherAliveIds(state, actor);
                if (!poisonTargets.isEmpty()) {
                    actions.add(ActionType.POISON);
                    targets.put(ActionType.POISON, poisonTargets);
                }
            }
            act(actor, actions, targets, wolfTarget, response -> {
                if (response.action() == ActionType.SAVE) {
                    state.useAntidote(actor.getId());
                    savedTargets.add(response.targetPlayerId());
                } else if (response.action() == ActionType.POISON) {
                    state.usePoison(actor.getId());
                    poisonedTargets.add(response.targetPlayerId());
                }
                state.event("WITCH_ACTION", actor.getId(), response.targetPlayerId(),
                        actor.getName() + " chooses " + response.action() +
                                (response.targetPlayerId() == null ? "" : " " + response.targetPlayerId()));
                });
        }

        private void actSpeaker(Player actor) {
            act(actor, List.of(ActionType.SPEAK), Map.of(), null, response -> {
                String speech = response.speech().strip();
                state.publicMessage(new GameMessage(state.getDayNumber(), actor.getId(), speech));
                state.event("PLAYER_SPEAK", actor.getId(), null, actor.getName() + ": " + speech);
                });
        }

        private void actVoter(Player actor) {
            act(actor, List.of(ActionType.VOTE), Map.of(ActionType.VOTE, otherAliveIds(state, actor)), null, response -> {
                dayVotes.add(response.targetPlayerId());
                state.event("VOTE", actor.getId(), response.targetPlayerId(),
                        actor.getName() + " -> " + response.targetPlayerId());
                });
        }

        private AgentContext contextFor(Player actor, List<ActionType> actions, Map<ActionType, List<String>> targets, String attack) {
            // 构造不可变信息视图；绝不把完整 GameState 交给 Agent 或模型。
            return new AgentContext(actor.getId(), actor.getRole(), state.getPhase(),
                    state.getDayNumber(), alive(state).stream().map(Player::getId).toList(),
                    state.getPublicMessages(), state.getPrivateInformation(actor.getId()), actions, targets,
                    attack, state.getConfig(),
                    state.getPlayers().stream().filter(p -> !p.isAlive()).map(Player::getId).toList(),
                    // 只选公开事实：禁止把身份分配、查验、狼刀、用药和观战记录混入共享上下文。
                    state.getEvents().stream().filter(e -> Set.of("DAY_ANNOUNCEMENT", "PLAYER_DIED", "PLAYER_EXILED", "VOTE")
                            .contains(e.type())).toList(),
                    state.getActionRecords().stream().filter(a -> a.playerId().equals(actor.getId()) && a.status().equals("VALID"))
                            .map(a -> new com.example.werewolf.agent.PersonalAction(a.day(), a.phase(), a.action(), a.targetPlayerId())).toList(),
                    actor.getRole() == Role.WITCH ? state.isAntidoteAvailable(actor.getId()) : null,
                    actor.getRole() == Role.WITCH ? state.isPoisonAvailable(actor.getId()) : null);
        }
        private void act(Player actor, List<ActionType> actions, Map<ActionType, List<String>> targets,
                         String attack, Consumer<AgentResponse> apply) {
            AgentContext visible = contextFor(actor, actions, targets, attack);
            var input = state.memoryBook().input(visible, Math.max(0, state.getEvents().size() - 1), state.nextActionSequence());
            AgentContext context = visible.withMemory(input);
            AgentResponse response = null;
            long started = System.nanoTime();
            String status = "ERROR";
            try {
                response = actor.getAgent().act(context);
                // 模型等待不持有执行锁；检查结束和提交规则副作用在同一临界区内完成。
                synchronized (executionLock) {
                    if (stopRequested) { status = "CANCELLED"; throw new StopRequested(); }
                    status = "INVALID";
                    ActionValidator.validate(context, response);
                    String choice = response.action() + (response.targetPlayerId() == null ? "" : " → " + response.targetPlayerId());
                    String reason = response.reasoning() == null ? "" : response.reasoning().strip();
                    if (reason.length() > 300) reason = reason.substring(0, 300) + "…";
                    // 决策摘要仍只写给观战用户；其他 Agent 不能读取。
                    state.observerNote(actor.getId(), "DECISION", choice + (reason.isEmpty() ? "" : "｜" + reason));
                    apply.accept(response);
                    status = "VALID";
                }
            } catch (RuntimeException e) {
                if (stopRequested) { status = "CANCELLED"; throw new StopRequested(); }
                throw e;
            } finally {
                // 失败尝试同样记录，但不推进玩家索引；用户重试仍是同一个合法行动位置。
                String target = response == null ? null : response.targetPlayerId();
                if (target != null && target.length() > 80) target = target.substring(0, 80);
                state.recordAction(new ActionRecord(state.nextActionSequence(),
                        state.getDayNumber(), state.getPhase(), actor.getId(),
                        response == null ? null : response.action(), target, status,
                        Math.round((System.nanoTime() - started) / 1_000.0) / 1_000.0, actor.getAgent().lastMetrics(),
                        actor.getAgent().lastDiagnostics()));
                // 只在合法行动完整提交后接纳判断；失败与取消仅保留当时的输入快照。
                if (status.equals("VALID")) state.memoryBook().committed(contextFor(actor, actions, targets, attack), input,
                        response.memoryUpdate(), Math.max(0, state.getEvents().size() - 1), state.getActionRecords().size());
            }
        }

        private void completePhase() {
            switch (state.getPhase()) {
                case NIGHT_WEREWOLF -> {
                    wolfTarget = choosePlurality(wolfVotes);
                    state.event("WOLF_TARGET", null, wolfTarget,
                            "Werewolves choose: " + (wolfTarget == null ? "nobody" : wolfTarget));
                    // 仅向狼队提供汇总回执；不包含女巫用药、具体好人身份或预言家查验。
                    for (Player wolf : alive(state).stream().filter(p -> p.getRole() == Role.WEREWOLF).toList())
                        state.privateInfo(wolf.getId(), "Wolf team night " + state.getDayNumber() + " final target: "
                                + (wolfTarget == null ? "nobody" : wolfTarget) + "; individual KILL is only a proposal");
                    enterPhase(GamePhase.NIGHT_SEER);
                }
                case NIGHT_SEER -> enterPhase(GamePhase.NIGHT_WITCH);
                case NIGHT_WITCH -> enterPhase(GamePhase.NIGHT_RESOLVE);
                case NIGHT_RESOLVE -> resolveNight();
                case DAY_ANNOUNCEMENT -> enterPhase(GamePhase.DAY_DISCUSSION);
                case DAY_DISCUSSION -> enterPhase(GamePhase.DAY_VOTE);
                case DAY_VOTE -> enterPhase(GamePhase.DAY_RESOLVE);
                case DAY_RESOLVE -> resolveVote();
                default -> throw new IllegalStateException("无法完成当前阶段");
            }
        }

        private void resolveNight() {
            // 夜间死亡统一结算：解药抵消狼刀，毒药死亡集合再合并去重。
            Set<String> deaths = new LinkedHashSet<>();
            if (wolfTarget != null && !savedTargets.contains(wolfTarget)) deaths.add(wolfTarget);
            deaths.addAll(poisonedTargets);
            for (String id : deaths) player(state, id).die();
            state.lastNightDeaths(new ArrayList<>(deaths));
            state.event("NIGHT_RESULT", null, null,
                    "Night deaths: " + (deaths.isEmpty() ? "none" : String.join(", ", deaths)));
            for (String id : deaths) state.event("PLAYER_DIED", null, id, id + " died last night");
            if (!checkWinner()) {
                enterPhase(GamePhase.DAY_ANNOUNCEMENT);
                state.event("DAY_ANNOUNCEMENT", null, null, "Last night: " +
                        (deaths.isEmpty() ? "no deaths" : String.join(", ", deaths)));
            }
        }

        private void resolveVote() {
            String exiled = choosePlurality(dayVotes);
            if (exiled != null) {
                player(state, exiled).die();
                state.event("PLAYER_EXILED", null, exiled, exiled + " is exiled");
            }
            dayResolved = true;
            checkWinner();
        }

        private void endDay() {
            state.nextDay();
            wolfVotes.clear();
            dayVotes.clear();
            savedTargets.clear();
            poisonedTargets.clear();
            wolfTarget = null;
            dayResolved = false;
            enterPhase(GamePhase.NIGHT_WEREWOLF);
        }

        private boolean checkWinner() {
            GameResult result = winner(state.getPlayers());
            state.result(result);
            state.event("WIN_CHECK", null, null,
                    result == GameResult.ONGOING ? "Game continues" : "Winner: " + result);
            if (result != GameResult.ONGOING) {
                state.phase(GamePhase.GAME_OVER);
                state.event("GAME_OVER", null, null, "======== GAME OVER: " + result + " ========");
                return true;
            }
            return false;
        }
    }
}
