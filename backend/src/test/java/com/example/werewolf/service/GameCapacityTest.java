package com.example.werewolf.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 容量回收只能针对已保存的终局，创建并发也不能静默丢失活跃会话。 */
class GameCapacityTest {
    private final GameService.CreateGameRequest request = new GameService.CreateGameRequest(null, null, 5L, null, true);

    @Test void capacityRejectsNewGameWithoutRemovingOldActiveGame() {
        var service = new GameService(new ObjectMapper());
        String first = service.create(request).summary().gameId();
        for (int i = 1; i < 30; i++) service.create(request);
        assertThrows(IllegalArgumentException.class, () -> service.create(request));
        assertEquals(first, service.get(first).summary().gameId());
        service.stop(first);
        assertThrows(IllegalArgumentException.class, () -> service.create(request), "未保存的终局仍需保护");
        service.markArchived(first, service.snapshot(first).game());
        String next = service.create(request).summary().gameId();
        assertEquals(next, service.get(next).summary().gameId());
        assertEquals(30, service.list().size());
        assertThrows(NoSuchElementException.class, () -> service.get(first));
    }

    @Test void concurrentCreationReservesSlotsAndFailedValidationReleasesThem() throws Exception {
        var service = new GameService(new ObjectMapper());
        assertThrows(IllegalArgumentException.class, () -> service.create(null));
        List<Callable<String>> tasks = new ArrayList<>();
        for (int i = 0; i < 40; i++) tasks.add(() -> {
            try { return service.create(request).summary().gameId(); }
            catch (IllegalArgumentException expected) { return null; }
        });
        try (var workers = Executors.newFixedThreadPool(8)) {
            Set<String> successful = new HashSet<>();
            for (var future : workers.invokeAll(tasks)) {
                String id = future.get(3, TimeUnit.SECONDS);
                if (id != null) successful.add(id);
            }
            assertEquals(30, successful.size());
            assertEquals(successful, new HashSet<>(service.list().stream().map(GameService.GameSummary::gameId).toList()));
        }
    }

    @Test void invisibleGameListDoesNotWaitForAnotherOwnersModel() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        com.example.werewolf.ai.LlmClient waiting = (config, prompt) -> {
            entered.countDown();
            try { new CountDownLatch(1).await(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException("测试等待已结束"); }
            return "";
        };
        var service = new GameService(new ObjectMapper(), null, waiting);
        var config = new com.example.werewolf.ai.LlmConfig("http://127.0.0.1:9/v1", "", "mock", .7, 100);
        String id = service.create(new GameService.CreateGameRequest(null, Collections.nCopies(7, "LLM"), 5L, config, true)).summary().gameId();
        try (var workers = Executors.newFixedThreadPool(2)) {
            var advancing = workers.submit(() -> service.advance(id, com.example.werewolf.game.AdvanceCommand.NEXT_ACTION));
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                var listing = workers.submit(() -> service.list(gameId -> false));
                assertTrue(listing.get(2, TimeUnit.SECONDS).isEmpty());
            } finally { service.stop(id); }
            advancing.get(2, TimeUnit.SECONDS);
        }
    }
}
