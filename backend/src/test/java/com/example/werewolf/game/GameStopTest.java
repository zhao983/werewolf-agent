package com.example.werewolf.game;

import com.example.werewolf.agent.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 结束操作必须可中断等待；晚到的动作不能杀人、投票或消耗药剂。 */
class GameStopTest {
    @Test void stopBeforeAnyActionIsIdempotentAndDoesNotInventAWinner() {
        Agent neverCalled = context -> { fail("结束不能调用 Agent"); return null; };
        var session = new GameEngine(new Random(1), s -> { }).newSession(GameConfig.classicSeven(), Collections.nCopies(7, neverCalled));
        session.stop();
        int events = session.getState().getEvents().size();
        session.stop();
        assertEquals(events, session.getState().getEvents().size());
        assertEquals(GameResult.CANCELLED, session.getState().getResult());
        assertEquals(AdvanceCommand.NONE, session.getAvailableCommand());
        assertTrue(session.getState().getActionRecords().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> session.advance(AdvanceCommand.NEXT_ACTION));
    }

    @Test void stopDuringWaitingDiscardsEvenAValidLateResponse() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        Agent waiting = context -> {
            entered.countDown();
            try { new CountDownLatch(1).await(); }
            catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            return AgentResponse.action(ActionType.KILL, context.legalTargets().get(ActionType.KILL).getFirst());
        };
        var session = new GameEngine(new Random(1), s -> { }).newSession(GameConfig.classicSeven(), Collections.nCopies(7, waiting));
        try (var worker = Executors.newSingleThreadExecutor()) {
            Future<Boolean> advance = worker.submit(() -> { session.advance(AdvanceCommand.NEXT_ACTION); return Thread.currentThread().isInterrupted(); });
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            session.stop();
            assertFalse(advance.get(2, TimeUnit.SECONDS), "不能把结束请求的中断状态留给复用线程");
        }
        var state = session.getState();
        assertEquals(GameResult.CANCELLED, state.getResult());
        assertEquals("CANCELLED", state.getActionRecords().getFirst().status());
        assertFalse(state.getEvents().stream().anyMatch(e -> e.type().equals("WOLF_VOTE") || e.type().equals("PLAYER_DIED")));
        assertTrue(state.getPlayers().stream().allMatch(p -> p.isAlive()));
        assertFalse(state.getObserverNotes().stream().anyMatch(n -> n.kind().equals("DECISION")));
    }

    @Test void stoppingFinishedGamePreservesItsWinner() {
        var random = new Random(13);
        var session = new GameEngine(random, s -> { }).newSession(GameConfig.classicSeven(), Collections.nCopies(7, new RandomAgent(random)));
        while (session.getState().getResult() == GameResult.ONGOING) session.advance(session.getAvailableCommand());
        var result = session.getState().getResult();
        var events = session.getState().getEvents();
        session.stop();
        assertEquals(result, session.getState().getResult());
        assertEquals(events, session.getState().getEvents());
    }

    @Test void stopDoesNotInterruptAlreadyCommittingRuleEffects() throws Exception {
        CountDownLatch committing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch stopEntered = new CountDownLatch(1);
        Agent wolf = c -> AgentResponse.action(ActionType.KILL, c.legalTargets().get(ActionType.KILL).getFirst());
        var session = new GameEngine(new Random(1), text -> {
            if (text.contains(" -> KILL ")) {
                committing.countDown();
                try { release.await(); }
                catch (InterruptedException e) { throw new IllegalStateException("规则提交阶段不能被终止请求打断", e); }
            }
        }).newSession(GameConfig.classicSeven(), Collections.nCopies(7, wolf));
        try (var workers = Executors.newFixedThreadPool(2)) {
            var advancing = workers.submit(() -> session.advance(AdvanceCommand.NEXT_ACTION));
            try {
                assertTrue(committing.await(2, TimeUnit.SECONDS));
                var ending = workers.submit(() -> { stopEntered.countDown(); session.stop(); });
                assertTrue(stopEntered.await(2, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> ending.get(30, TimeUnit.MILLISECONDS));
                release.countDown();
                advancing.get(2, TimeUnit.SECONDS); ending.get(2, TimeUnit.SECONDS);
            } finally { release.countDown(); }
        }
        assertEquals(GameResult.CANCELLED, session.getState().getResult());
        assertEquals("VALID", session.getState().getActionRecords().getFirst().status());
        assertEquals(1, session.getState().getEvents().stream().filter(e -> e.type().equals("WOLF_VOTE")).count());
    }
}
