package com.example.werewolf.memory;

import com.example.werewolf.agent.*;
import com.example.werewolf.ai.MemoryOutput;
import com.example.werewolf.game.*;
import com.example.werewolf.message.GameMessage;
import com.example.werewolf.player.Role;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 检查个人记忆中的证据、推测与有界保留，不使用完整角色表。 */
class GameMemoryTest {
    private AgentContext context(String id, Role role, List<String> clues) {
        return new AgentContext(id, role, GamePhase.DAY_DISCUSSION, 1,
                List.of("player1", "player2", "player3", "player4", "player5", "player6", "player7"),
                List.of(new GameMessage(1, "player2", "我是预言家")), clues, List.of(ActionType.SPEAK), Map.of(), null,
                GameConfig.classicSeven(), List.of(),
                List.of(new GameEvent(1, GamePhase.DAY_ANNOUNCEMENT, "DAY_ANNOUNCEMENT", null, null, "Last night: no deaths")),
                List.of(), role == Role.WITCH ? true : null, role == Role.WITCH ? true : null);
    }
    private GameMemory.Book book() {
        var book = new GameMemory.Book(); book.configure(GameMemory.Mode.STRUCTURED, Set.of("player1", "player2")); return book;
    }
    private GameMemory.Update belief(GameMemory.Alignment alignment, String evidence) {
        return new GameMemory.Update("局势仍需观察", List.of(new GameMemory.Belief("player3", alignment, .7, List.of(evidence), "参考当前证据")), false);
    }

    @Test void factsClaimsAndPrivateResultsHaveDistinctSourcesAndCannotBeMutated() {
        var input = book().input(context("player1", Role.SEER, List.of("Night 1: player3 is GOOD")), 10, 1);
        assertTrue(input.facts().stream().anyMatch(f -> f.source() == GameMemory.Source.PRIVATE && f.kind().equals("SEER_CHECK") && f.alignment() == GameMemory.Alignment.GOOD));
        assertTrue(input.facts().stream().anyMatch(f -> f.source() == GameMemory.Source.CLAIM && f.alignment() == null && f.text().equals("我是预言家")));
        assertTrue(input.facts().stream().noneMatch(f -> f.kind().equals("ROLE_ASSIGNED")));
        assertThrows(UnsupportedOperationException.class, () -> input.facts().clear());
        assertNull(input.antidoteAvailable());
    }

    @Test void beliefsPersistOnlyForTheirPlayerAndUnknownRetractsThem() {
        var book = book(); var first = context("player1", Role.VILLAGER, List.of());
        var input = book.input(first, 10, 1); book.committed(first, input, belief(GameMemory.Alignment.WEREWOLF, "speech:0"), 11, 1);
        var next = book.input(first, 12, 2);
        assertEquals(1, next.beliefs().size()); assertEquals("局势仍需观察", next.summary());
        assertTrue(book.input(context("player2", Role.SEER, List.of()), 12, 3).beliefs().isEmpty());
        book.committed(first, next, new GameMemory.Update(null,
                List.of(new GameMemory.Belief("player3", GameMemory.Alignment.UNKNOWN, 0, List.of(), "撤回")), false), 13, 2);
        assertTrue(book.input(first, 14, 4).beliefs().isEmpty());
    }

    @Test void invalidEvidenceAndKnownResultConflictsCannotReplaceFactsOrBeliefs() {
        var book = book(); var context = context("player1", Role.SEER, List.of("Night 1: player3 is GOOD"));
        var input = book.input(context, 10, 1);
        book.committed(context, input, belief(GameMemory.Alignment.WEREWOLF, "private:0"), 11, 1);
        assertEquals("IGNORED_INVALID", book.export().snapshots().getLast().updateStatus());
        assertTrue(book.export().snapshots().getLast().beliefs().isEmpty());
        input = book.input(context, 12, 2);
        book.committed(context, input, belief(GameMemory.Alignment.GOOD, "another-player-private:1"), 13, 2);
        assertEquals("IGNORED_INVALID", book.export().snapshots().getLast().updateStatus());
        input = book.input(context, 14, 3);
        book.committed(context, input, belief(GameMemory.Alignment.GOOD, "private:0"), 15, 3);
        assertEquals("UPDATED", book.export().snapshots().getLast().updateStatus());
        assertEquals(1, book.export().snapshots().getLast().beliefs().size());
    }

    @Test void optionalOutputRejectsWrongShapesAndNumbersWithoutThrowing() throws Exception {
        var mapper = new ObjectMapper();
        for (String json : List.of("[]", "false", "{\"summary\":500}", "{\"summary\":\"x\",\"hiddenRole\":\"WEREWOLF\"}",
                "{\"beliefs\":[{\"targetPlayerId\":\"player3\",\"alignment\":\"WEREWOLF\",\"confidence\":4,\"evidenceIds\":[],\"reason\":\"x\"}]}"))
            assertTrue(MemoryOutput.parse(mapper.readTree(json)).invalid());
        assertNull(MemoryOutput.parse(mapper.readTree("null")));
        assertFalse(MemoryOutput.parse(mapper.readTree("{\"summary\":\"观察中\",\"beliefs\":[]}")).invalid());
    }

    @Test void multipleWolfTeammatesAreStructuredAndHistoryHasAFixedUpperBound() {
        var book = book();
        var wolf = context("player1", Role.WEREWOLF, List.of("Wolf teammate: player2, player3"));
        var input = book.input(wolf, 10, 1);
        assertEquals(Set.of("player2", "player3"), input.facts().stream().filter(f -> f.kind().equals("WOLF_TEAMMATE")).map(GameMemory.Fact::targetPlayerId).collect(java.util.stream.Collectors.toSet()));
        book.input(context("player2", Role.VILLAGER, List.of()), 10, 1);
        for (int i = 2; i <= 700; i++) book.input(wolf, 10 + i, i);
        assertEquals(GameMemory.MAX_HISTORY, book.export().snapshots().size());
        assertTrue(book.export().discardedSnapshots() > 0);
        assertTrue(book.export().snapshots().stream().anyMatch(s -> s.playerId().equals("player2")));
        assertTrue(book.export().snapshots().stream().allMatch(s -> s.facts().size() <= GameMemory.MAX_FACTS));
        var disabled = new GameMemory.Book();
        assertNull(disabled.input(wolf, 10, 1)); assertTrue(disabled.export().snapshots().isEmpty());
    }

    @Test void freshMedicineAndNewPrivateCheckOverrideOldJudgmentAndFactsStayBounded() {
        var book = book(); var initial = context("player1", Role.SEER, List.of());
        var input = book.input(initial, 10, 1);
        book.committed(initial, input, belief(GameMemory.Alignment.WEREWOLF, "public:0"), 11, 1);
        var checked = context("player1", Role.SEER, List.of("Night 1: player3 is GOOD"));
        assertTrue(book.input(checked, 12, 2).beliefs().isEmpty());
        var witch = context("player2", Role.WITCH, List.of());
        var afterSave = new AgentContext(witch.playerId(), witch.role(), witch.phase(), witch.dayNumber(), witch.alivePlayerIds(),
                witch.visibleMessages(), witch.privateInformation(), witch.availableActions(), witch.legalTargets(), null,
                witch.gameConfig(), witch.deadPlayerIds(), witch.publicFacts(), List.of(new PersonalAction(1, GamePhase.NIGHT_WITCH, ActionType.SAVE, "player3")), false, true);
        var snapshot = book.input(afterSave, 13, 3);
        assertEquals(false, snapshot.antidoteAvailable()); assertEquals(true, snapshot.poisonAvailable());
        assertTrue(snapshot.facts().stream().anyMatch(f -> f.source() == GameMemory.Source.OWN_ACTION && f.kind().equals("SAVE")));
        List<GameMessage> speeches = new ArrayList<>();
        for (int i = 0; i < 200; i++) speeches.add(new GameMessage(1, "player3", "重复说法".repeat(200)));
        var large = new AgentContext(initial.playerId(), initial.role(), initial.phase(), 1, initial.alivePlayerIds(), speeches,
                initial.privateInformation(), initial.availableActions(), initial.legalTargets(), null, initial.gameConfig(), List.of(), initial.publicFacts(), List.of(), null, null);
        var bounded = book.input(large, 14, 4);
        assertEquals(GameMemory.MAX_FACTS, bounded.facts().size());
        assertTrue(bounded.facts().stream().allMatch(f -> f.text().length() <= 200));
        for (int i = 5; i < 400; i++) book.input(large, 14 + i, i);
        assertTrue(book.export().snapshots().size() < GameMemory.MAX_HISTORY);
        assertTrue(book.export().snapshots().stream().mapToLong(GameMemory::estimateBytes).sum() <= GameMemory.MAX_ESTIMATED_BYTES);
    }
}
