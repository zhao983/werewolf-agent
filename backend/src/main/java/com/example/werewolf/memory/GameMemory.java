package com.example.werewolf.memory;

import com.example.werewolf.agent.AgentContext;
import com.example.werewolf.game.GamePhase;
import java.util.*;
import java.util.regex.Pattern;

/** 只接收玩家白名单上下文的局内记忆；不读取完整状态、其他玩家记忆或观战数据。 */
public final class GameMemory {
    private GameMemory() { }
    public enum Mode { NONE, STRUCTURED }
    public enum Alignment { WEREWOLF, GOOD, UNKNOWN }
    public enum Source { PUBLIC, PRIVATE, OWN_ACTION, CLAIM }
    public record Fact(String id, int day, Source source, String kind, String actorId,
                       String targetPlayerId, Alignment alignment, String text) { }
    public record Belief(String targetPlayerId, Alignment alignment, double confidence,
                         List<String> evidenceIds, String reason) {
        public Belief { evidenceIds = List.copyOf(evidenceIds); }
    }
    /** replace 指定目标的判断；UNKNOWN 可撤回旧判断。summary 只是模型摘要，不能覆盖事实。 */
    public record Update(String summary, List<Belief> beliefs, boolean invalid) {
        public Update { beliefs = List.copyOf(beliefs); }
        public static Update invalidUpdate() { return new Update(null, List.of(), true); }
    }
    public record Snapshot(String playerId, int day, GamePhase phase, int eventIndex, int actionSequence,
                           String stage, List<String> alivePlayerIds, List<String> deadPlayerIds,
                           Boolean antidoteAvailable, Boolean poisonAvailable, List<Fact> facts,
                           List<Belief> beliefs, String summary, String updateStatus) {
        public Snapshot {
            alivePlayerIds = List.copyOf(alivePlayerIds); deadPlayerIds = List.copyOf(deadPlayerIds);
            facts = List.copyOf(facts); beliefs = List.copyOf(beliefs);
        }
    }
    public record Run(Mode mode, List<Snapshot> snapshots, int discardedSnapshots) {
        public Run { snapshots = List.copyOf(snapshots); }
    }
    public static final int MAX_FACTS = 80;
    public static final int MAX_HISTORY = 600;
    public static final long MAX_ESTIMATED_BYTES = 8L * 1024 * 1024;
    private static final Pattern CHECK = Pattern.compile("Night ([0-9]+): (player[0-9]+) is (WEREWOLF|GOOD)");
    private static final Pattern WOLF_TARGET = Pattern.compile("Wolf team night ([0-9]+) final target: (player[0-9]+|nobody); individual KILL is only a proposal");

    /** 每场独立实例，运行期间由游戏会话锁保护；导入记录不会重建此对象。 */
    public static final class Book {
        private Mode mode = Mode.NONE;
        private Set<String> enabledPlayers = Set.of();
        private final Map<String, Snapshot> latest = new LinkedHashMap<>();
        private final List<Snapshot> history = new ArrayList<>();
        private int discarded;
        private long estimatedBytes;
        public void configure(Mode mode, Set<String> players) {
            if (!history.isEmpty()) throw new IllegalStateException("Memory 模式必须在首次行动前固定");
            this.mode = mode == null ? Mode.NONE : mode;
            enabledPlayers = Set.copyOf(players);
        }
        public Run export() { return new Run(mode, history, discarded); }
        public Snapshot input(AgentContext context, int eventIndex, int sequence) {
            if (mode == Mode.NONE || !enabledPlayers.contains(context.playerId())) return null;
            return save(build(context, latest.get(context.playerId()), eventIndex, sequence, "INPUT", "UNCHANGED"));
        }
        public void committed(AgentContext current, Snapshot input, Update update, int eventIndex, int sequence) {
            if (input == null) return;
            Snapshot changed = input;
            String status = "NO_UPDATE";
            if (update != null) {
                if (valid(update, input)) {
                    Map<String, Belief> beliefs = new LinkedHashMap<>();
                    input.beliefs().forEach(b -> beliefs.put(b.targetPlayerId(), b));
                    update.beliefs().forEach(b -> {
                        if (b.alignment() == Alignment.UNKNOWN) beliefs.remove(b.targetPlayerId());
                        else beliefs.put(b.targetPlayerId(), b);
                    });
                    changed = new Snapshot(input.playerId(), input.day(), input.phase(), input.eventIndex(), input.actionSequence(),
                            input.stage(), input.alivePlayerIds(), input.deadPlayerIds(), input.antidoteAvailable(), input.poisonAvailable(),
                            input.facts(), List.copyOf(beliefs.values()), update.summary() == null ? input.summary() : update.summary(), "UPDATED");
                    status = "UPDATED";
                } else status = "IGNORED_INVALID";
            }
            save(build(current, changed, eventIndex, sequence, "COMMITTED", status));
        }
        private Snapshot save(Snapshot snapshot) {
            latest.put(snapshot.playerId(), snapshot); history.add(snapshot); estimatedBytes += estimateBytes(snapshot);
            while (history.size() > MAX_HISTORY || estimatedBytes > MAX_ESTIMATED_BYTES) {
                // 保留每名玩家的最后快照（包括已出局者），更早的时间线记录按上限裁剪。
                boolean removed = false;
                for (int i = 0; i < history.size(); i++) if (latest.get(history.get(i).playerId()) != history.get(i)) {
                    estimatedBytes -= estimateBytes(history.remove(i)); discarded++; removed = true; break;
                }
                if (!removed) break;
            }
            return snapshot;
        }
    }

    private static boolean valid(Update update, Snapshot input) {
        if (update.invalid() || update.beliefs().size() > 6 || (update.summary() != null && update.summary().length() > 240)) return false;
        Set<String> players = new HashSet<>(input.alivePlayerIds()); players.addAll(input.deadPlayerIds());
        Set<String> evidence = new HashSet<>(); input.facts().forEach(f -> evidence.add(f.id()));
        Set<String> targets = new HashSet<>();
        for (Belief belief : update.beliefs()) {
            if (!players.contains(belief.targetPlayerId()) || belief.targetPlayerId().equals(input.playerId())
                    || !targets.add(belief.targetPlayerId()) || belief.alignment() == null || !Double.isFinite(belief.confidence())
                    || belief.confidence() < 0 || belief.confidence() > 1 || belief.reason() == null || belief.reason().length() > 160
                    || belief.evidenceIds().size() > 4 || !evidence.containsAll(belief.evidenceIds())
                    || (belief.alignment() != Alignment.UNKNOWN && belief.evidenceIds().isEmpty())) return false;
            // 本人的真实查验和已知狼队友不能被模型猜测反转；自然语言的对错仍需实验分析。
            if (belief.alignment() != Alignment.UNKNOWN && input.facts().stream().anyMatch(f ->
                    f.source() == Source.PRIVATE && Objects.equals(f.targetPlayerId(), belief.targetPlayerId())
                    && f.alignment() != null && f.alignment() != belief.alignment())) return false;
        }
        return true;
    }

    private static Snapshot build(AgentContext context, Snapshot previous, int eventIndex, int sequence, String stage, String status) {
        List<Fact> all = new ArrayList<>();
        for (int i = 0; i < context.publicFacts().size(); i++) {
            var e = context.publicFacts().get(i);
            all.add(new Fact("public:" + i, e.day(), Source.PUBLIC, e.type(), e.actorId(), e.targetId(), null, clip(e.text(), 200)));
        }
        for (int i = 0; i < context.visibleMessages().size(); i++) {
            var m = context.visibleMessages().get(i);
            all.add(new Fact("speech:" + i, m.day(), Source.CLAIM, "SPEECH", m.senderId(), null, null, clip(m.content(), 200)));
        }
        for (int i = 0; i < context.ownActionHistory().size(); i++) {
            var a = context.ownActionHistory().get(i);
            all.add(new Fact("own:" + i, a.day(), Source.OWN_ACTION, a.action().name(), context.playerId(), a.targetPlayerId(), null,
                    a.action() + (a.targetPlayerId() == null ? "" : " -> " + a.targetPlayerId())));
        }
        for (int i = 0; i < context.privateInformation().size(); i++) {
            String clue = context.privateInformation().get(i); var check = CHECK.matcher(clue); var wolfTarget = WOLF_TARGET.matcher(clue);
            if (context.role() == com.example.werewolf.player.Role.SEER && check.matches()) {
                all.add(new Fact("private:" + i, Integer.parseInt(check.group(1)), Source.PRIVATE, "SEER_CHECK", context.playerId(),
                        check.group(2), Alignment.valueOf(check.group(3)), clip(clue, 200)));
            } else if (context.role() == com.example.werewolf.player.Role.WEREWOLF && clue.startsWith("Wolf teammate: ")) {
                String[] ids = clue.substring("Wolf teammate: ".length()).split(", ");
                for (String id : ids) if (id.matches("player[0-9]+")) all.add(new Fact("private:" + i + ":" + id,
                        1, Source.PRIVATE, "WOLF_TEAMMATE", context.playerId(), id, Alignment.WEREWOLF, "已知狼队友：" + id));
            } else if (context.role() == com.example.werewolf.player.Role.WEREWOLF && wolfTarget.matches()) {
                all.add(new Fact("private:" + i, Integer.parseInt(wolfTarget.group(1)), Source.PRIVATE, "WOLF_TARGET", null,
                        wolfTarget.group(2).equals("nobody") ? null : wolfTarget.group(2), null, clip(clue, 200)));
            } else all.add(new Fact("private:" + i, context.dayNumber(), Source.PRIVATE, "CLUE", context.playerId(), null, null, clip(clue, 200)));
        }
        Map<String, Fact> selected = new LinkedHashMap<>();
        // 优先保留已用证据与最新私有信息；其他事实从最近向前补齐，输入大小有固定上限。
        Set<String> references = new HashSet<>();
        if (previous != null) previous.beliefs().forEach(b -> references.addAll(b.evidenceIds()));
        for (int i = all.size() - 1; i >= 0 && selected.size() < MAX_FACTS; i--) {
            Fact fact = all.get(i);
            if (fact.source() == Source.PRIVATE || references.contains(fact.id())) selected.put(fact.id(), fact);
        }
        // 为公开事件、发言及自身行动分别留出位置，长发言历史不能挤掉所有投票和死亡事实。
        for (Source source : List.of(Source.PUBLIC, Source.CLAIM, Source.OWN_ACTION)) {
            int added = 0;
            for (int i = all.size() - 1; i >= 0 && selected.size() < MAX_FACTS && added < 16; i--) {
                Fact fact = all.get(i);
                if (fact.source() == source && !selected.containsKey(fact.id())) { selected.put(fact.id(), fact); added++; }
            }
        }
        for (int i = all.size() - 1; i >= 0 && selected.size() < MAX_FACTS; i--) selected.putIfAbsent(all.get(i).id(), all.get(i));
        List<Belief> beliefs = previous == null ? List.of() : previous.beliefs().stream()
                .filter(b -> selected.keySet().containsAll(b.evidenceIds()))
                .filter(b -> selected.values().stream().noneMatch(f -> f.source() == Source.PRIVATE && f.alignment() != null
                        && Objects.equals(f.targetPlayerId(), b.targetPlayerId()) && f.alignment() != b.alignment())).toList();
        return new Snapshot(context.playerId(), context.dayNumber(), context.phase(), eventIndex, sequence, stage,
                context.alivePlayerIds(), context.deadPlayerIds(), context.antidoteAvailable(), context.poisonAvailable(),
                List.copyOf(selected.values()), beliefs, previous == null ? "" : previous.summary(), status);
    }
    private static String clip(String value, int limit) {
        if (value.length() <= limit) return value;
        int end = Character.isHighSurrogate(value.charAt(limit - 1)) ? limit - 1 : limit;
        return value.substring(0, end);
    }
    /** 按 JSON 字符最坏转义长度保守估算，防止快照记录膨胀到无法跨电脑导入。 */
    public static long estimateBytes(Snapshot snapshot) {
        long size = 2048L + 6L * snapshot.summary().length();
        for (Fact fact : snapshot.facts()) size += 512L + 6L * fact.text().length();
        for (Belief belief : snapshot.beliefs()) {
            size += 512L + 6L * belief.reason().length();
            for (String id : belief.evidenceIds()) size += 6L * id.length();
        }
        return size;
    }
}
