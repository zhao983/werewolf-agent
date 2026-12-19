package com.example.werewolf.experiment;

import com.example.werewolf.game.*;
import com.example.werewolf.service.GameService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

/** 在临时目录验证终止存档、删除后的恢复、批次隔离和磁盘失败的顺序。 */
class HistoryDeletionTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private final String owner = "9b27f71f-fdc0-4b9c-8913-14226143fc68";
    private final String stranger = "ea37bb49-cbbe-43f5-a942-1187a29d3b5d";
    private GameService.RecordData game(GameService games, boolean manual) {
        var created = games.create(new GameService.CreateGameRequest(null, null, 43L, null, manual));
        return games.snapshot(created.summary().gameId());
    }

    @Test void cancelledGamePersistsImportsAndDoesNotCountAsVictory() throws Exception {
        var games = new GameService(mapper);
        var initial = game(games, true);
        games.stop(initial.game().gameId());
        var stopped = games.snapshot(initial.game().gameId());
        try (RecordStoreFixture service = new RecordStoreFixture(mapper, directory)) {
            service.value.recordGame(owner, stopped.config(), stopped.agentTypes(), stopped.game());
            var view = service.value.get(owner, stopped.game().gameId());
            assertEquals("CANCELLED", view.record().status());
            assertEquals("CANCELLED", view.record().games().getFirst().status());
            assertNotNull(view.record().games().getFirst().endedAt());
            assertEquals(0, view.summary().completedGames());
            var imported = service.value.importRecord(stranger, mapper.writeValueAsBytes(view));
            assertEquals(GameResult.CANCELLED, imported.record().games().getFirst().result());
        }
        try (RecordStoreFixture restored = new RecordStoreFixture(mapper, directory)) {
            assertEquals("CANCELLED", restored.value.get(owner, stopped.game().gameId()).record().status());
        }
    }

    @Test void lateSnapshotsCannotRemoveProgressOrReopenStoppedRecord() throws Exception {
        var games = new GameService(mapper);
        var initial = game(games, true);
        String id = initial.game().gameId();
        games.advance(id, AdvanceCommand.NEXT_ACTION);
        var progress = games.snapshot(id);
        try (RecordStoreFixture service = new RecordStoreFixture(mapper, directory)) {
            service.value.recordGame(owner, progress.config(), progress.agentTypes(), progress.game());
            service.value.recordGame(owner, initial.config(), initial.agentTypes(), initial.game());
            assertEquals(progress.game(), service.value.replay(owner, id, id));
            games.stop(id);
            var stopped = games.snapshot(id);
            service.value.recordGame(owner, stopped.config(), stopped.agentTypes(), stopped.game());
            service.value.recordGame(owner, progress.config(), progress.agentTypes(), progress.game());
            assertEquals("CANCELLED", service.value.get(owner, id).record().status());
            assertEquals(stopped.game(), service.value.replay(owner, id, id));
            Thread.sleep(5);
            games.stop(id);
            assertEquals(stopped.game(), games.snapshot(id).game(), "重复快照不能改变结束时间、耗时或事件");
        }
        try (RecordStoreFixture restored = new RecordStoreFixture(mapper, directory)) {
            assertEquals("CANCELLED", restored.value.get(owner, id).record().status());
            assertEquals(1, restored.value.replay(owner, id, id).actions().size());
        }
    }

    @Test void deleteChecksOwnerAndRunningStateAndPreventsLateResurrection() throws Exception {
        var games = new GameService(mapper);
        var initial = game(games, true);
        String id = initial.game().gameId();
        try (RecordStoreFixture service = new RecordStoreFixture(mapper, directory)) {
            service.value.recordGame(owner, initial.config(), initial.agentTypes(), initial.game());
            assertThrows(ResponseStatusException.class, () -> service.value.deleteGame(stranger, id, id));
            assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.value.deleteGame(owner, id, id)).getStatusCode().value());
            games.stop(id);
            var stopped = games.snapshot(id);
            service.value.recordGame(owner, stopped.config(), stopped.agentTypes(), stopped.game());
            assertEquals(404, assertThrows(ResponseStatusException.class, () -> service.value.deleteGame(owner, id, UUID.randomUUID().toString())).getStatusCode().value());
            assertEquals(id, service.value.deleteGame(owner, id, id));
            assertFalse(Files.exists(directory.resolve(id + ".json")));
            service.value.recordGame(owner, stopped.config(), stopped.agentTypes(), stopped.game());
            assertTrue(service.value.list(owner).isEmpty());
        }
        try (RecordStoreFixture restored = new RecordStoreFixture(mapper, directory)) { assertTrue(restored.value.archives(owner).isEmpty()); }
    }

    @Test void deletingOneBatchGamePreservesOthersExportAndIndependentImport() throws Exception {
        try (RecordStoreFixture service = new RecordStoreFixture(mapper, directory)) {
            var started = service.value.start(owner, new ExperimentService.BatchRequest("删除测试", null, null, 1, 3));
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
            var view = started;
            while (view.record().status().equals("RUNNING") && System.nanoTime() < deadline) {
                Thread.sleep(10); view = service.value.get(owner, started.record().id());
            }
            assertEquals("COMPLETED", view.record().status());
            String id = view.record().id();
            String removed = view.record().games().getFirst().gameId();
            assertNull(service.value.deleteGame(owner, id, removed));
            var remaining = service.value.get(owner, id);
            assertEquals(2, remaining.summary().completedGames());
            assertEquals(3, remaining.record().requestedGames());
            assertEquals(1, remaining.record().deletedGames());
            var imported = service.value.importRecord(owner, mapper.writeValueAsBytes(remaining));
            assertEquals(remaining.record().games(), imported.record().games());
            String retained = remaining.record().games().getFirst().gameId();
            service.value.deleteGame(owner, imported.record().id(), retained);
            assertEquals(2, service.value.get(owner, id).record().games().size());
        }
        try (RecordStoreFixture restored = new RecordStoreFixture(mapper, directory)) {
            assertEquals(3, restored.value.archives(owner).size());
        }
    }

    @Test void diskDeletionFailureRetainsMemoryRecord() throws Exception {
        var games = new GameService(mapper);
        var data = game(games, false);
        try (RecordStoreFixture service = new RecordStoreFixture(mapper, directory)) {
            service.value.recordGame(owner, data.config(), data.agentTypes(), data.game());
            Path file = directory.resolve(data.game().gameId() + ".json");
            Files.delete(file); Files.createDirectory(file); Files.writeString(file.resolve("occupied"), "test");
            assertThrows(java.io.UncheckedIOException.class, () -> service.value.deleteGame(owner, data.game().gameId(), data.game().gameId()));
            assertEquals(1, service.value.archives(owner).size());
        }
    }

    /** 测试结束关闭后台工作线程，不触碰真实本地记录。 */
    private static final class RecordStoreFixture implements AutoCloseable {
        final ExperimentService value;
        RecordStoreFixture(ObjectMapper mapper, Path directory) { value = new ExperimentService(mapper, directory.toString()); }
        public void close() { value.close(); }
    }
}
