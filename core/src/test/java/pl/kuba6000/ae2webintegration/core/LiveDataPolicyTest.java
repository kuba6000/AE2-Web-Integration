package pl.kuba6000.ae2webintegration.core;

import static java.util.concurrent.TimeUnit.DAYS;
import static java.util.concurrent.TimeUnit.MINUTES;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static pl.kuba6000.ae2webintegration.core.CompatibilityTags.SQLITE;
import static pl.kuba6000.ae2webintegration.core.api.AEApi.AEControllerState.CONTROLLER_ONLINE;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.kuba6000.ae2webintegration.core.api.ResourceType;
import pl.kuba6000.ae2webintegration.core.config.ConfigSettings;
import pl.kuba6000.ae2webintegration.core.identity.GridIdentityRegistry;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.persistence.GridArchive;
import pl.kuba6000.ae2webintegration.core.persistence.WorldDatabase;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceDescriptor;
import pl.kuba6000.ae2webintegration.core.tracking.storage.SqliteStorageHistoryStore;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageHistoryPoint;

@Tag(SQLITE)
class LiveDataPolicyTest {

    @TempDir
    Path directory;

    @Test
    void scheduledPolicyApplicationRetriesAfterFailureWithoutConsumers() throws Exception {
        Path path = directory.resolve("idle");
        try (WorldDatabase database = new WorldDatabase(path, new ConfigSettings.ResourceHistory());
            SqliteStorageHistoryStore history = new SqliteStorageHistoryStore(database)) {
            GridIdentityRegistry registry = new GridIdentityRegistry();
            registry.initialize(database, directory.resolve("absent.json"));
            TestGridFixtures.TestGrid live = new TestGridFixtures.TestGrid(89502, false, CONTROLLER_ONLINE);
            registry.controllerValidated(live);
            StableKey grid = registry.getKey(live);
            assertNotNull(grid);
            StableKey item = TestGridFixtures.key(82);
            long now = System.currentTimeMillis();
            history.append(
                grid,
                Collections.singletonMap(item, description(item)),
                Arrays.asList(
                    new StorageHistoryPoint(now, 1, StorageHistoryPoint.Kind.STOCK, item, 1, 0, 0, 0, 0, null),
                    new StorageHistoryPoint(now + 1, 1, StorageHistoryPoint.Kind.STOCK, item, 2, 0, 0, 0, 0, null)));
            registry.controllerRemoved(live.position());
            registry.saveIfDirty();
            database.write(db -> {
                try (Statement sql = db.createStatement()) {
                    sql.execute(
                        "CREATE TRIGGER reject_policy BEFORE UPDATE ON grids WHEN NEW.retention_days <= 2 BEGIN SELECT RAISE(ABORT, 'Test policy failure'); END");
                }
                return null;
            });
            WorldDatabaseTest.ManualScheduler scheduler = new WorldDatabaseTest.ManualScheduler();
            try {
                database.startGridFlush(scheduler, history::maintain);
                ConfigSettings.ResourceHistory tighter = new ConfigSettings.ResourceHistory();
                tighter.historyRetentionDays = new ConfigSettings.Range(1, 2, 2);
                tighter.historyMaxRowsPerGrid = 1;
                assertTrue(database.applyPolicy(tighter));
                // A history GET must remain read-only while scheduled policy maintenance is pending.
                assertEquals(
                    2,
                    history.read(grid, item, now, 100)
                        .points()
                        .size());
                assertEquals(2, stockRows(database));
                scheduler.runSubmitted();
                assertEquals(2, stockRows(database));
                database.write(db -> {
                    try (Statement sql = db.createStatement()) {
                        sql.execute("DROP TRIGGER reject_policy");
                    }
                    return null;
                });
                scheduler.advance(MINUTES.toMillis(5));
                assertEquals(1, stockRows(database));
                assertEquals(
                    1,
                    history.read(grid, item, now, 100)
                        .points()
                        .size());
                GridArchive archive = new GridArchive(database);
                assertTrue(
                    archive.list(grid, null, "item", 1)
                        .networks()
                        .get(0)
                        .resourceMatch());
                // Simulate time passing before the next maintenance pass. The stock row still exists.
                database.write(db -> {
                    try (Statement sql = db.createStatement()) {
                        sql.executeUpdate("UPDATE history_measurements SET observed_at = 1");
                    }
                    return null;
                });
                assertTrue(
                    archive.list(grid, null, "item", 1)
                        .networks()
                        .isEmpty());
                assertEquals(1, stockRows(database));
                Runnable dispatched = scheduler.dispatch();
                database.stopGridFlush();
                database.finishGridIdentities();
                registry.clear();
                try (WorldDatabase next = new WorldDatabase(
                    directory.resolve("next"),
                    new ConfigSettings.ResourceHistory())) {
                    registry.initialize(next, directory.resolve("absent.json"));
                    dispatched.run();
                    assertFalse(database.applyPolicy(new ConfigSettings.ResourceHistory()));
                    assertEquals(7, registry.getDataPolicy().historyRetentionDays.defaultValue);
                }
            } finally {
                scheduler.shutdownNow();
            }
        }
    }

    @Test
    void appendWaitingAfterInitializationUsesTheNewWriterPolicy() throws Exception {
        ConfigSettings.ResourceHistory initial = new ConfigSettings.ResourceHistory();
        initial.historyMaxRowsPerGrid = 10;
        try (WorldDatabase database = new WorldDatabase(directory.resolve("world"), initial);
            SqliteStorageHistoryStore history = new SqliteStorageHistoryStore(database)) {
            GridIdentityRegistry registry = new GridIdentityRegistry();
            registry.initialize(database, directory.resolve("absent.json"));
            TestGridFixtures.TestGrid live = new TestGridFixtures.TestGrid(89500, false, CONTROLLER_ONLINE);
            registry.controllerValidated(live);
            StableKey grid = registry.getKey(live);
            assertNotNull(grid);
            StableKey item = TestGridFixtures.key(80);
            long now = System.currentTimeMillis();
            List<StorageHistoryPoint> points = new ArrayList<>();
            for (int index = 0; index < 5; index++) points.add(
                new StorageHistoryPoint(now + index, 1, StorageHistoryPoint.Kind.STOCK, item, index, 0, 0, 0, 0, null));
            history.append(grid, Collections.singletonMap(item, description(item)), points);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread append = new Thread(() -> {
                try {
                    history.append(
                        grid,
                        Collections.emptyMap(),
                        Collections.singletonList(
                            new StorageHistoryPoint(
                                now + 6,
                                1,
                                StorageHistoryPoint.Kind.STOCK,
                                item,
                                6,
                                0,
                                0,
                                0,
                                0,
                                null)));
                } catch (Throwable thrown) {
                    failure.set(thrown);
                }
            });
            synchronized (registry) {
                append.start();
                long deadline = System.nanoTime() + SECONDS.toNanos(5);
                while (append.getState() != Thread.State.BLOCKED && append.isAlive() && System.nanoTime() < deadline)
                    Thread.yield();
                assertEquals(Thread.State.BLOCKED, append.getState());
                ConfigSettings.ResourceHistory smaller = new ConfigSettings.ResourceHistory();
                smaller.historyMaxRowsPerGrid = 2;
                assertTrue(database.applyPolicy(smaller));
                history.initialize();
            }
            append.join(5000);
            assertFalse(append.isAlive());
            assertNull(failure.get());
            assertEquals(
                2,
                history.read(grid, item, now, 100)
                    .points()
                    .size());
        }
    }

    @Test
    void archivePagesByLatestMeasurementOrFinishedJobThenKeyWithEmptyNetworksLast() throws Exception {
        try (WorldDatabase database = new WorldDatabase(
            directory.resolve("archive"),
            new ConfigSettings.ResourceHistory())) {
            GridIdentityRegistry registry = new GridIdentityRegistry();
            registry.initialize(database, directory.resolve("absent.json"));
            List<StableKey> grids = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                TestGridFixtures.TestGrid live = new TestGridFixtures.TestGrid(89510 + i, false, CONTROLLER_ONLINE);
                registry.controllerValidated(live);
                grids.add(registry.getKey(live));
            }
            registry.saveIfDirty();
            grids.sort(Comparator.comparing(StableKey::toString));
            database.write(db -> {
                try (Statement sql = db.createStatement()) {
                    sql.execute("UPDATE grids SET name = 'Factory'");
                    sql.execute("""
                        INSERT INTO history_measurements(grid_id, observed_at, generation)
                        SELECT id, 100, 1 FROM grids ORDER BY grid_key DESC LIMIT 2
                        """);
                    sql.execute("""
                        INSERT INTO crafting_jobs(grid_id, time_started, time_done, cancelled)
                        SELECT id, 1, 100, 0 FROM grids ORDER BY grid_key LIMIT 1 OFFSET 2
                        """);
                    sql.execute("""
                        INSERT INTO crafting_jobs(grid_id, time_started, time_done, cancelled)
                        SELECT id, 1, 200, 1 FROM grids ORDER BY grid_key DESC LIMIT 1
                        """);
                    sql.execute("""
                        INSERT INTO crafting_jobs(grid_id, time_started, time_done, cancelled)
                        SELECT id, 1, 50, 0 FROM grids ORDER BY grid_key DESC LIMIT 1
                        """);
                }
                return null;
            });
            GridArchive archive = new GridArchive(database);
            GridArchive.Page first = archive.list(null, null, "fact", 2);
            GridArchive.Network latest = first.networks()
                .get(0);
            assertEquals(grids.get(4), latest.key());
            assertEquals(100L, latest.lastObserved());
            assertEquals(200L, latest.lastCrafted());
            assertEquals(2, latest.craftingCount());
            assertEquals(
                grids.get(2),
                first.networks()
                    .get(1)
                    .key());
            GridArchive.Page second = archive.list(null, first.nextAfter(), "fact", 2);
            assertEquals(
                grids.get(3),
                second.networks()
                    .get(0)
                    .key());
            assertEquals(
                grids.get(0),
                second.networks()
                    .get(1)
                    .key());
            GridArchive.Page third = archive.list(null, second.nextAfter(), "fact", 2);
            assertEquals(
                1,
                third.networks()
                    .size());
            assertEquals(
                grids.get(1),
                third.networks()
                    .get(0)
                    .key());
            assertNull(third.nextAfter());
        }
    }

    @Test
    void archiveFindsOnlyStockAnchorsWithContinuousRetainedCoverage() throws Exception {
        try (
            WorldDatabase database = new WorldDatabase(
                directory.resolve("anchors"),
                new ConfigSettings.ResourceHistory());
            SqliteStorageHistoryStore history = new SqliteStorageHistoryStore(database)) {
            GridIdentityRegistry registry = new GridIdentityRegistry();
            registry.initialize(database, directory.resolve("absent.json"));
            GridArchive archive = new GridArchive(database);
            StableKey item = TestGridFixtures.key(83);
            long now = System.currentTimeMillis();
            StableKey continuous = null;
            for (int i = 0; i < 2; i++) {
                TestGridFixtures.TestGrid live = new TestGridFixtures.TestGrid(89503 + i, false, CONTROLLER_ONLINE);
                registry.controllerValidated(live);
                StableKey grid = registry.getKey(live);
                assertNotNull(grid);
                if (i == 0) continuous = grid;
                registry.saveIfDirty();
                history.append(
                    grid,
                    Collections.singletonMap(item, description(item)),
                    Arrays.asList(
                        new StorageHistoryPoint(
                            now - DAYS.toMillis(8),
                            1,
                            StorageHistoryPoint.Kind.STOCK,
                            item,
                            42,
                            0,
                            0,
                            0,
                            0,
                            null),
                        new StorageHistoryPoint(
                            now,
                            i + 1,
                            StorageHistoryPoint.Kind.OBSERVATION,
                            null,
                            0,
                            0,
                            0,
                            0,
                            0,
                            null)));
            }
            var matches = archive.list(null, null, "item", 10)
                .networks();
            assertEquals(1, matches.size());
            assertEquals(
                continuous,
                matches.get(0)
                    .key());
        }
    }

    @Test
    void policyRefreshExpiresRetiredSqlHistoryWithoutAnotherObservation() throws Exception {
        try (
            WorldDatabase database = new WorldDatabase(
                directory.resolve("retired"),
                new ConfigSettings.ResourceHistory());
            SqliteStorageHistoryStore history = new SqliteStorageHistoryStore(database)) {
            GridIdentityRegistry registry = new GridIdentityRegistry();
            registry.initialize(database, directory.resolve("absent.json"));
            TestGridFixtures.TestGrid live = new TestGridFixtures.TestGrid(89501, false, CONTROLLER_ONLINE);
            registry.controllerValidated(live);
            StableKey grid = registry.getKey(live);
            assertNotNull(grid);
            StableKey item = TestGridFixtures.key(81);
            long old = System.currentTimeMillis() - DAYS.toMillis(3);
            history.append(
                grid,
                Collections.singletonMap(item, description(item)),
                Collections.singletonList(
                    new StorageHistoryPoint(old, 1, StorageHistoryPoint.Kind.FLOW, item, 0, 5, 2, 0, 0, old - 1000)));
            registry.controllerRemoved(live.position());
            registry.saveIfDirty();
            GridArchive archive = new GridArchive(database);
            GridArchive.Network match = archive.list(null, null, "item", 1)
                .networks()
                .get(0);
            assertEquals(grid, match.key());
            assertEquals(old, match.lastObserved());
            assertTrue(match.resourceMatch());
            ConfigSettings.ResourceHistory shorter = new ConfigSettings.ResourceHistory();
            shorter.historyRetentionDays = new ConfigSettings.Range(1, 2, 2);
            assertTrue(database.applyPolicy(shorter));
            history.initialize();
            assertTrue(
                history.read(grid, item, 0, 100)
                    .points()
                    .isEmpty());
            assertTrue(
                archive.list(null, null, "item", 1)
                    .networks()
                    .isEmpty());
            assertEquals(
                1,
                archive.list(grid, null, "", 1)
                    .networks()
                    .size());
            assertTrue(database.applyPolicy(new ConfigSettings.ResourceHistory()));
            history.initialize();
            assertTrue(
                history.read(grid, item, 0, 100)
                    .points()
                    .isEmpty(),
                "Longer retention must not resurrect physically expired rows");
        }
    }

    private static ResourceDescriptor description(StableKey item) {
        return new ResourceDescriptor("test", "item", 0, 0, "Item", ResourceType.ITEM, item, null);
    }

    private static int stockRows(WorldDatabase database) throws IOException {
        return database.read(db -> {
            try (Statement sql = db.createStatement();
                ResultSet rows = sql.executeQuery("SELECT COUNT(*) FROM history_stock")) {
                rows.next();
                return rows.getInt(1);
            }
        });
    }
}
