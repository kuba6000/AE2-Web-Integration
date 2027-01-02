package pl.kuba6000.ae2webintegration.core.tracking.storage;

import static java.util.concurrent.TimeUnit.DAYS;
import static org.junit.jupiter.api.Assertions.*;
import static pl.kuba6000.ae2webintegration.core.CompatibilityTags.SQLITE;
import static pl.kuba6000.ae2webintegration.core.tracking.storage.StorageHistoryPoint.Kind.FLOW_OBSERVATION;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.kuba6000.ae2webintegration.core.api.AddonType;
import pl.kuba6000.ae2webintegration.core.api.DimensionalCoords;
import pl.kuba6000.ae2webintegration.core.api.ResourceType;
import pl.kuba6000.ae2webintegration.core.config.ConfigSettings;
import pl.kuba6000.ae2webintegration.core.grid.GridDeviceKey;
import pl.kuba6000.ae2webintegration.core.grid.GridNodeDescriptor;
import pl.kuba6000.ae2webintegration.core.grid.GridSide;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.persistence.WorldDatabase;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceDescriptor;

@Tag(SQLITE)
class SqliteStorageHistoryStoreTest {

    @Test
    void addonFiltersUsePersistedIdsAcrossPagesAndRestart() throws Exception {
        StableKey grid = StableKey.random();
        StableKey aer = StableKey.random();
        StableKey ignis = StableKey.random();
        StableKey gas = StableKey.random();
        long now = System.currentTimeMillis();
        AddonType aspects = new AddonType("thaumicenergistics.api.storage.IEssentiaStorageChannel", "Essentia");
        AddonType chemical = new AddonType("mod:chemical", "Essentia");
        Map<StableKey, ResourceDescriptor> descriptions = new HashMap<>();
        descriptions.put(aer, new ResourceDescriptor(null, null, 0, 0, "Aer", ResourceType.OTHER, aer, null, aspects));
        descriptions
            .put(ignis, new ResourceDescriptor(null, null, 0, 0, "Ignis", ResourceType.OTHER, ignis, null, aspects));
        descriptions.put(gas, new ResourceDescriptor(null, null, 0, 0, "Gas", ResourceType.OTHER, gas, null, chemical));
        try (SqliteStorageHistoryStore store = store(100)) {
            WorldHistoryFixtures.register(store, grid);
            store.append(
                grid,
                descriptions,
                Arrays.asList(stock(aer, now, 3), stock(ignis, now, 4), stock(gas, now, 5)));
        }
        try (SqliteStorageHistoryStore store = store(100)) {
            IStorageHistoryStore.ResourceFilter filter = new IStorageHistoryStore.ResourceFilter(
                null,
                ResourceType.OTHER,
                IStorageHistoryStore.ResourceSort.STOCK,
                now - 1,
                now,
                null,
                aspects.id());
            IStorageHistoryStore.ResourcePage first = store.resources(grid, null, filter, 1);
            assertEquals(Arrays.asList(chemical, aspects), first.addonTypes());
            assertEquals(Collections.singletonList(descriptions.get(ignis)), first.entries());
            assertNotNull(first.nextAfter());
            IStorageHistoryStore.ResourcePage next = store.resources(grid, first.nextAfter(), filter, 1);
            assertEquals(Collections.singletonList(descriptions.get(aer)), next.entries());
            assertNull(next.nextAfter());
            assertEquals(first.addonTypes(), next.addonTypes());
            IStorageHistoryStore.ResourcePage empty = store.resources(
                grid,
                null,
                new IStorageHistoryStore.ResourceFilter(
                    null,
                    ResourceType.ITEM,
                    IStorageHistoryStore.ResourceSort.NAME,
                    now - 1,
                    now),
                1);
            assertTrue(
                empty.entries()
                    .isEmpty());
            assertEquals(first.addonTypes(), empty.addonTypes());
            assertThrows(
                IStorageHistoryStore.StaleCursorException.class,
                () -> store.resources(grid, Long.MAX_VALUE, filter, 1));

            AddonType updated = new AddonType(aspects.id(), "Aspects");
            StableKey terra = StableKey.random();
            store.append(
                grid,
                Collections.singletonMap(
                    terra,
                    new ResourceDescriptor(null, null, 0, 0, "Terra", ResourceType.OTHER, terra, null, updated)),
                Collections.singletonList(stock(terra, now + 1, 6)));
            IStorageHistoryStore.ResourceFilter recent = new IStorageHistoryStore.ResourceFilter(
                null,
                ResourceType.OTHER,
                IStorageHistoryStore.ResourceSort.STOCK_GAIN,
                now - 1,
                now + 1,
                null,
                aspects.id());
            assertEquals(
                Arrays.asList(chemical, updated),
                store.resources(grid, null, recent, 1)
                    .addonTypes());
        }
    }

    @Test
    void stockChangeRanksBoundedSnapshotsBeforeUnknownChanges() throws Exception {
        StableKey grid = StableKey.random();
        StableKey gain = StableKey.random();
        StableKey loss = StableKey.random();
        StableKey idle = StableKey.random();
        StableKey unknown = StableKey.random();
        long from = System.currentTimeMillis() - 60000;
        long until = from + 60000;
        try (SqliteStorageHistoryStore store = store(100)) {
            append(
                store,
                grid,
                Arrays.asList(
                    stock(gain, from - 1, 200),
                    stock(loss, from - 1, 50),
                    stock(idle, from - 1, 5),
                    stock(gain, from, 100),
                    stock(gain, from, 110),
                    stock(gain, from + 1, 160),
                    stock(unknown, from + 1, 900),
                    stock(loss, until, 0),
                    stock(gain, until, 130),
                    new StorageHistoryPoint(until, 7, StorageHistoryPoint.Kind.OBSERVATION, null, 0, 0, 0, 0, 0, null),
                    stock(gain, until + 1, 1)));
            assertEquals(
                stock(loss, from - 1, 50),
                store.read(grid, loss, from, until, 20)
                    .baseline(),
                "The first stock change in a complete window must not hide the opening stock");
            for (IStorageHistoryStore.ResourceSort order : Arrays
                .asList(IStorageHistoryStore.ResourceSort.STOCK_GAIN, IStorageHistoryStore.ResourceSort.STOCK_LOSS)) {
                IStorageHistoryStore.ResourceFilter filter = new IStorageHistoryStore.ResourceFilter(
                    null,
                    ResourceType.ITEM,
                    order,
                    from,
                    until);
                boolean gains = order == IStorageHistoryStore.ResourceSort.STOCK_GAIN;
                IStorageHistoryStore.ResourcePage first = store.resources(grid, null, filter, 2);
                assertEquals(
                    gains ? gain : loss,
                    first.entries()
                        .get(0)
                        .itemKey());
                assertEquals(
                    idle,
                    first.entries()
                        .get(1)
                        .itemKey());
                assertNotNull(first.nextAfter());
                IStorageHistoryStore.ResourcePage rest = store.resources(grid, first.nextAfter(), filter, 2);
                assertEquals(
                    gains ? loss : gain,
                    rest.entries()
                        .get(0)
                        .itemKey());
                assertEquals(
                    unknown,
                    rest.entries()
                        .get(1)
                        .itemKey());
                assertEquals(
                    "0",
                    first.stock()
                        .get(idle.toString())
                        .change());
                assertEquals(
                    "20",
                    (gains ? first : rest).stock()
                        .get(gain.toString())
                        .change());
                assertEquals(
                    "-50",
                    (gains ? rest : first).stock()
                        .get(loss.toString())
                        .change());
                assertNull(
                    rest.stock()
                        .get(unknown.toString())
                        .change());
            }
        }
    }

    @Test
    void stockChangeRequiresConfirmedEndpointsAcrossGaps() throws Exception {
        StableKey grid = StableKey.random();
        StableKey key = StableKey.random();
        long from = System.currentTimeMillis() - 60000;
        long until = from + 60000;
        IStorageHistoryStore.ResourceFilter filter = new IStorageHistoryStore.ResourceFilter(
            null,
            ResourceType.ITEM,
            IStorageHistoryStore.ResourceSort.STOCK_GAIN,
            from,
            until);
        StorageHistoryPoint gap = new StorageHistoryPoint(
            until,
            7,
            StorageHistoryPoint.Kind.GAP,
            null,
            0,
            0,
            0,
            0,
            0,
            null);
        try (SqliteStorageHistoryStore store = store(100)) {
            append(
                store,
                grid,
                Arrays.asList(
                    stock(key, from, 5),
                    new StorageHistoryPoint(until, 7, FLOW_OBSERVATION, null, 0, 0, 0, 0, 0, from)));
            assertNull(
                store.resources(grid, null, filter, 1)
                    .stock()
                    .get(key.toString())
                    .change(),
                "Flow alone cannot confirm unchanged stock");
            append(store, grid, Arrays.asList(stock(key, until, 7), gap));
            assertNull(
                store.resources(grid, null, filter, 1)
                    .stock()
                    .get(key.toString())
                    .change());
            append(store, grid, Collections.singletonList(stock(key, until, 9)));
            assertEquals(
                "4",
                store.resources(grid, null, filter, 1)
                    .stock()
                    .get(key.toString())
                    .change(),
                "A fresh sample after the gap confirms the closing stock, even in the same millisecond");
            append(
                store,
                grid,
                Collections.singletonList(
                    new StorageHistoryPoint(from, 7, StorageHistoryPoint.Kind.GAP, null, 0, 0, 0, 0, 0, null)));
            assertNull(
                store.resources(grid, null, filter, 1)
                    .stock()
                    .get(key.toString())
                    .change(),
                "The opening sample cannot cross a gap either");
        }
    }

    @Test
    void netAndCombinedOperationRankingsPageBeforeReturningStockOnlyResources() throws Exception {
        StableKey grid = StableKey.random();
        StableKey gain = StableKey.random();
        StableKey loss = StableKey.random();
        StableKey idle = StableKey.random();
        long now = System.currentTimeMillis();
        try (SqliteStorageHistoryStore store = store(100)) {
            append(
                store,
                grid,
                Arrays.asList(
                    stock(idle, now, 1),
                    flow(loss, now, transfer(1, "Bus")),
                    new StorageHistoryPoint(
                        now,
                        1,
                        StorageHistoryPoint.Kind.FLOW,
                        gain,
                        0,
                        5,
                        1,
                        2,
                        6,
                        now - 1000,
                        Collections
                            .singletonList(new DeviceFlows.Transfer(transfer(1, "Bus").initiator(), 5, 1, 2, 6)))));
            IStorageHistoryStore.DeviceFilter devices = new IStorageHistoryStore.DeviceFilter(
                null,
                null,
                IStorageHistoryStore.DeviceSort.OPERATIONS,
                now - 1,
                now);
            Long device = Long.valueOf(
                store.devices(grid, null, devices, 1)
                    .entries()
                    .get(0)
                    .deviceId());
            for (IStorageHistoryStore.ResourceSort sort : Arrays.asList(
                IStorageHistoryStore.ResourceSort.NET_GAIN,
                IStorageHistoryStore.ResourceSort.NET_LOSS,
                IStorageHistoryStore.ResourceSort.OPERATIONS)) {
                IStorageHistoryStore.ResourceFilter filter = new IStorageHistoryStore.ResourceFilter(
                    null,
                    ResourceType.ITEM,
                    sort,
                    now - 1,
                    now);
                IStorageHistoryStore.ResourcePage first = store.resources(grid, null, filter, 1);
                boolean losses = sort == IStorageHistoryStore.ResourceSort.NET_LOSS;
                IStorageHistoryStore.ResourceFilter byDevice = new IStorageHistoryStore.ResourceFilter(
                    null,
                    ResourceType.ITEM,
                    sort,
                    now - 1,
                    now,
                    device);
                assertEquals(
                    losses ? loss : gain,
                    store.resources(grid, null, byDevice, 1)
                        .entries()
                        .get(0)
                        .itemKey());
                assertEquals(
                    losses ? loss : gain,
                    first.entries()
                        .get(0)
                        .itemKey());
                IStorageHistoryStore.ResourcePage rest = store.resources(grid, first.nextAfter(), filter, 2);
                assertEquals(
                    losses ? gain : loss,
                    rest.entries()
                        .get(0)
                        .itemKey());
                assertEquals(
                    idle,
                    rest.entries()
                        .get(1)
                        .itemKey());
                assertFalse(
                    rest.activity()
                        .containsKey(idle.toString()));
            }
        }
    }

    @Test
    void overflowKeepsAdjacentNetScoresAndUnattributedTotalsExact() throws Exception {
        StableKey grid = StableKey.random();
        StableKey a = StableKey.random();
        StableKey b = StableKey.random();
        long now = System.currentTimeMillis();
        long max = Long.MAX_VALUE;
        try (SqliteStorageHistoryStore store = store(100)) {
            append(
                store,
                grid,
                Arrays.asList(
                    new StorageHistoryPoint(now - 1, 1, StorageHistoryPoint.Kind.FLOW, a, 0, 3, max, max, 1, now - 2),
                    new StorageHistoryPoint(now, 1, StorageHistoryPoint.Kind.FLOW, a, 0, 1, max, max, 1, now - 1),
                    new StorageHistoryPoint(now - 1, 1, StorageHistoryPoint.Kind.FLOW, b, 0, 4, max, max, 1, now - 2),
                    new StorageHistoryPoint(now, 1, StorageHistoryPoint.Kind.FLOW, b, 0, 1, max, max, 2, now - 1)));
            for (IStorageHistoryStore.ResourceSort sort : Arrays.asList(
                IStorageHistoryStore.ResourceSort.NET_GAIN,
                IStorageHistoryStore.ResourceSort.NET_LOSS,
                IStorageHistoryStore.ResourceSort.OPERATIONS)) {
                IStorageHistoryStore.ResourceFilter filter = new IStorageHistoryStore.ResourceFilter(
                    null,
                    ResourceType.ITEM,
                    sort,
                    now - 2,
                    now);
                assertEquals(
                    sort == IStorageHistoryStore.ResourceSort.NET_LOSS ? a : b,
                    store.resources(grid, null, filter, 1)
                        .entries()
                        .get(0)
                        .itemKey(),
                    sort.name());
            }
            IStorageHistoryStore.DeviceFilter scoped = new IStorageHistoryStore.DeviceFilter(
                a,
                null,
                IStorageHistoryStore.DeviceSort.OPERATIONS,
                now - 2,
                now);
            assertEquals(
                new IStorageHistoryStore.Unattributed("4", "18446744073709551614", "18446744073709551614", "2"),
                store.devices(grid, null, scoped, 1)
                    .unattributed());
        }
    }

    @Test
    void overflowRetryLeavesExpiredFlowAndStockOnlyTiedAfterRankedResources() throws Exception {
        StableKey grid = StableKey.random();
        StableKey stock = StableKey.random();
        StableKey expired = StableKey.random();
        StableKey active = StableKey.random();
        long now = System.currentTimeMillis();
        try (SqliteStorageHistoryStore store = store(100)) {
            append(
                store,
                grid,
                Arrays.asList(
                    stock(stock, now - 3, 1),
                    flow(expired, now - 2, transfer(1, "Bus")),
                    new StorageHistoryPoint(
                        now - 1,
                        1,
                        StorageHistoryPoint.Kind.FLOW,
                        active,
                        0,
                        1,
                        2,
                        Long.MAX_VALUE,
                        1,
                        now - 2),
                    new StorageHistoryPoint(now, 1, StorageHistoryPoint.Kind.FLOW, active, 0, 1, 2, 1, 1, now - 1)));
            IStorageHistoryStore.ResourceFilter gains = new IStorageHistoryStore.ResourceFilter(
                null,
                ResourceType.ITEM,
                IStorageHistoryStore.ResourceSort.NET_GAIN,
                now - 2,
                now);
            IStorageHistoryStore.ResourceFilter losses = new IStorageHistoryStore.ResourceFilter(
                null,
                ResourceType.ITEM,
                IStorageHistoryStore.ResourceSort.NET_LOSS,
                now - 2,
                now);
            IStorageHistoryStore.ResourcePage page = store.resources(grid, null, gains, 3);
            assertEquals(
                active,
                page.entries()
                    .get(0)
                    .itemKey());
            assertEquals(
                3,
                page.entries()
                    .size());
            assertEquals(
                1,
                page.activity()
                    .size());
            assertEquals(
                page.entries(),
                store.resources(grid, null, losses, 3)
                    .entries());
        }
    }

    @Test
    void unattributedIncludesUndetailedFlowsAndIgnoresSearchAndPage() throws Exception {
        StableKey grid = StableKey.random();
        StableKey a = StableKey.random();
        StableKey b = StableKey.random();
        long now = System.currentTimeMillis();
        try (SqliteStorageHistoryStore store = store(100)) {
            append(
                store,
                grid,
                Arrays.asList(
                    flow(a, now, transfer(1, "First"), transfer(2, "Second")),
                    new StorageHistoryPoint(now - 1, 1, StorageHistoryPoint.Kind.FLOW, a, 0, 7, 8, 2, 1, now - 2),
                    new StorageHistoryPoint(now, 1, StorageHistoryPoint.Kind.FLOW, b, 0, 3, 5, 1, 3, now - 1),
                    new StorageHistoryPoint(now - 2, 1, StorageHistoryPoint.Kind.FLOW, a, 0, 9, 9, 9, 9, now - 3)));
            IStorageHistoryStore.DeviceSort sort = IStorageHistoryStore.DeviceSort.OPERATIONS;
            IStorageHistoryStore.DeviceFilter scoped = new IStorageHistoryStore.DeviceFilter(
                a,
                null,
                sort,
                now - 2,
                now);
            IStorageHistoryStore.Unattributed expected = new IStorageHistoryStore.Unattributed("7", "8", "2", "1");
            IStorageHistoryStore.DevicePage first = store.devices(grid, null, scoped, 1);
            assertTrue(first.hasDeviceHistory());
            assertNotNull(first.nextAfter());
            assertEquals(expected, first.unattributed());
            assertEquals(
                expected,
                store.devices(grid, first.nextAfter(), scoped, 1)
                    .unattributed());
            IStorageHistoryStore.DeviceFilter hidden = new IStorageHistoryStore.DeviceFilter(
                null,
                "Missing",
                sort,
                now - 2,
                now);
            assertEquals(
                new IStorageHistoryStore.Unattributed(null, null, "3", "4"),
                store.devices(grid, null, hidden, 1)
                    .unattributed());
        }
    }

    @Test
    void deviceDetailsShareFlowAndUseTheLatestNameAcrossResourcesIncludingRemoval() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        StableKey other = StableKey.random();
        long now = System.currentTimeMillis();
        DeviceFlows.Transfer newest = transfer(1, "Newest");
        DeviceFlows.Transfer earlier = transfer(1, "Earlier");
        try (SqliteStorageHistoryStore store = store(100)) {
            append(
                store,
                grid,
                Arrays.asList(
                    flow(item, now, newest, transfer(2, "Second")),
                    stock(item, now, 7),
                    new StorageHistoryPoint(now, 7, FLOW_OBSERVATION, null, 0, 0, 0, 0, 0, null),
                    flow(other, now - 1, earlier)));
        }
        try (WorldDatabase database = new WorldDatabase(
            directory.resolve("database/history"),
            new ConfigSettings.ResourceHistory())) {
            assertEquals("Newest", scalar(database, "SELECT name FROM history_devices WHERE x = 1"));
            assertEquals("2", scalar(database, "SELECT count(DISTINCT flow_id) FROM history_flow_devices"));
            assertEquals(item + ":1," + item + ":2," + other + ":1", scalar(database, """
                SELECT group_concat(pair) FROM (
                    SELECT r.item_key || ':' || d.x AS pair
                    FROM history_flow_devices fd
                    JOIN history_flow f ON f.id = fd.flow_id
                    JOIN history_resources r ON r.id = f.resource_id
                    JOIN history_devices d ON d.id = fd.device_id
                    ORDER BY f.id, d.x
                )
                """));
            assertEquals("2", scalar(database, "SELECT count(*) FROM history_devices"));
            assertEquals(
                "3:6:9:12",
                scalar(
                    database,
                    "SELECT sum(incoming) || ':' || sum(outgoing) || ':' || sum(ins) || ':' || sum(outs) FROM history_flow_devices"));
            SqliteStorageHistoryStore store = new SqliteStorageHistoryStore(database);
            store.append(
                grid,
                Collections.emptyMap(),
                Collections.singletonList(flow(item, now + 1, transfer(1, null))));
            assertEquals("1", scalar(database, "SELECT name IS NULL FROM history_devices WHERE x = 1"));
            assertEquals("2", scalar(database, "SELECT count(*) FROM history_devices"));
        }
    }

    @Test
    void detailBudgetDropsWholeOldestFlowsAndParentPruningReleasesTheLastDevice() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        long now = System.currentTimeMillis();
        DeviceFlows.Transfer shared = transfer(1, "Shared");
        try (SqliteStorageHistoryStore store = store(100)) {
            append(
                store,
                grid,
                Arrays.asList(flow(item, now + 1, shared), flow(item, now, transfer(1, "Stale"), transfer(2, null))));
        }
        ConfigSettings.ResourceHistory policy = new ConfigSettings.ResourceHistory();
        policy.historyMaxRowsPerGrid = 2;
        policy.deviceHistoryMaxRowsPerGrid = 2;
        try (WorldDatabase database = new WorldDatabase(directory.resolve("database/history"), policy)) {
            SqliteStorageHistoryStore store = new SqliteStorageHistoryStore(database);
            store.initialize();
            assertEquals("1", scalar(database, "SELECT count(*) FROM history_flow_devices"));
            assertEquals("Shared", scalar(database, "SELECT name FROM history_devices"));
            assertEquals(
                2,
                store.read(grid, item, now, 10)
                    .points()
                    .size());
            store.append(grid, Collections.emptyMap(), Arrays.asList(stock(item, now + 2, 1), stock(item, now + 3, 2)));
            assertEquals("0", scalar(database, "SELECT count(*) FROM history_flow_devices"));
            assertEquals("0", scalar(database, "SELECT count(*) FROM history_devices"));
            assertEquals("0", scalar(database, "SELECT device_row_count FROM grids"));
        }
    }

    @Test
    void lateFlowRewindsTheDetailPruneBoundaryWithoutTouchingAnotherGrid() throws Exception {
        StableKey grid = StableKey.random();
        StableKey other = StableKey.random();
        StableKey item = StableKey.random();
        long now = System.currentTimeMillis();
        try (SqliteStorageHistoryStore store = store(100)) {
            append(store, other, Collections.singletonList(flow(item, now - 2, transfer(1, "Other"))));
            append(
                store,
                grid,
                Arrays.asList(flow(item, now, transfer(2, null)), flow(item, now + 1, transfer(1, "Kept"))));
        }
        ConfigSettings.ResourceHistory policy = new ConfigSettings.ResourceHistory();
        policy.deviceHistoryMaxRowsPerGrid = 1;
        try (WorldDatabase database = new WorldDatabase(directory.resolve("database/history"), policy)) {
            SqliteStorageHistoryStore store = new SqliteStorageHistoryStore(database);
            store.append(
                grid,
                Collections.emptyMap(),
                Collections.singletonList(flow(item, now - 1, transfer(3, "Late"))));
            assertEquals("2", scalar(database, "SELECT count(*) FROM history_flow_devices"));
            assertEquals(
                "2",
                scalar(database, "SELECT count(*) FROM history_devices WHERE x = 1 AND name IN ('Kept', 'Other')"));
            assertEquals(
                3,
                store.read(grid, item, now - 1, 10)
                    .points()
                    .size());
        }
    }

    private static String scalar(WorldDatabase database, String query) throws IOException {
        return database.read(db -> {
            try (Statement sql = db.createStatement(); ResultSet rows = sql.executeQuery(query)) {
                assertTrue(rows.next());
                String value = rows.getString(1);
                assertFalse(rows.next());
                return value;
            }
        });
    }

    private static DeviceFlows.Transfer transfer(int x, String name) {
        GridDeviceKey device = new GridDeviceKey(new DimensionalCoords("test", x, 2, 3), GridSide.NORTH, "test:bus");
        return new DeviceFlows.Transfer(new GridNodeDescriptor(device, name), 1, 2, 3, 4);
    }

    private static StorageHistoryPoint flow(StableKey item, long time, DeviceFlows.Transfer... transfers) {
        long count = transfers.length;
        return new StorageHistoryPoint(
            time,
            1,
            StorageHistoryPoint.Kind.FLOW,
            item,
            0,
            count,
            2 * count,
            3 * count,
            4 * count,
            time - 1000,
            Arrays.asList(transfers));
    }

    @Test
    void startupMaintenanceDeletesOnlyFlowsExpiredByTheirOwnGridPolicy() throws Exception {
        StableKey shortGrid = StableKey.random();
        StableKey longGrid = StableKey.random();
        StableKey item = StableKey.random();
        long old = System.currentTimeMillis() - DAYS.toMillis(2);
        StorageHistoryPoint point = new StorageHistoryPoint(
            old,
            1,
            StorageHistoryPoint.Kind.FLOW,
            item,
            0,
            9,
            3,
            0,
            0,
            old - 60000);
        try (SqliteStorageHistoryStore store = store(100)) {
            append(store, shortGrid, Collections.singletonList(point));
            append(store, longGrid, Collections.singletonList(point));
            WorldHistoryFixtures.retention(store, shortGrid, 1);
        }
        try (SqliteStorageHistoryStore reopened = WorldHistoryFixtures
            .create(directory.resolve("database/history"), new ConfigSettings.Range(1, 365, 7), 100)) {
            assertTrue(
                reopened.read(shortGrid, item, 0, 100)
                    .points()
                    .isEmpty());
            WorldHistoryFixtures.retention(reopened, shortGrid, 7);
            assertTrue(
                reopened.read(shortGrid, item, 0, 100)
                    .points()
                    .isEmpty(),
                "Increasing retention must not resurrect physically expired flow");
            assertEquals(
                Collections.singletonList(point),
                reopened.read(longGrid, item, 0, 100)
                    .points());
        }
    }

    @Test
    void retentionEditAppliesWithoutNewMeasurementsAndSurvivesReopen() throws Exception {
        StableKey shortGrid = StableKey.random();
        StableKey longGrid = StableKey.random();
        StableKey item = StableKey.random();
        long old = System.currentTimeMillis() - DAYS.toMillis(2);
        StorageHistoryPoint point = stock(item, old, 9);
        try (SqliteStorageHistoryStore store = store(100)) {
            append(store, shortGrid, Collections.singletonList(point));
            append(store, longGrid, Collections.singletonList(point));
            WorldHistoryFixtures.retention(store, shortGrid, 1);
            assertTrue(
                store.read(shortGrid, item, 0, 100)
                    .points()
                    .isEmpty());
            assertTrue(
                store.read(shortGrid, item, 0, 100)
                    .truncated());
            assertEquals(
                Collections.singletonList(point),
                store.read(longGrid, item, 0, 100)
                    .points());
        }
        try (SqliteStorageHistoryStore reopened = store(100)) {
            assertTrue(
                reopened.read(shortGrid, item, 0, 100)
                    .points()
                    .isEmpty());
            assertEquals(
                Collections.singletonList(point),
                reopened.read(longGrid, item, 0, 100)
                    .points());
        }
    }

    @Test
    void frozenHistoryEndsBeforeLaterMeasurementsAndCoverageGaps() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        long until = System.currentTimeMillis() - 10;
        StorageHistoryPoint last = stock(item, until, 9);
        StorageHistoryPoint gap = new StorageHistoryPoint(
            until + 1,
            7,
            StorageHistoryPoint.Kind.GAP,
            null,
            0,
            0,
            0,
            0,
            0,
            null);
        try (SqliteStorageHistoryStore store = store(100)) {
            append(store, grid, Arrays.asList(last, gap, stock(item, until + 2, 99)));
            StorageHistory history = store.read(grid, item, until - 1, until, 1);
            assertEquals(Collections.singletonList(last), history.points());
            assertTrue(history.complete());
            assertFalse(history.truncated());
        }
    }

    @Test
    void boundedPartialFlowIncludesItsGapAsOneExtraBoundaryMarker() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        long now = System.currentTimeMillis();
        StorageHistoryPoint gap = new StorageHistoryPoint(
            now,
            1,
            StorageHistoryPoint.Kind.GAP,
            null,
            0,
            0,
            0,
            0,
            0,
            null);
        StorageHistoryPoint flow = new StorageHistoryPoint(
            now,
            1,
            StorageHistoryPoint.Kind.FLOW,
            item,
            0,
            7,
            3,
            0,
            0,
            (now) - 1000L);
        try (SqliteStorageHistoryStore store = store(100)) {
            append(store, grid, Arrays.asList(gap, flow));
            StorageHistory history = store.read(grid, item, now, 1);
            assertEquals(Arrays.asList(gap, flow), history.points());
            assertTrue(history.truncated());
            assertFalse(history.complete());
            assertEquals(
                Arrays.asList(gap, flow),
                store.read(grid, null, now, 1)
                    .points());
            assertTrue(
                store.read(grid, item, now + 1, 1)
                    .points()
                    .isEmpty());
        }
    }

    @Test
    void mixedMeasurementsKeepAppendOrderAndResourceIdentityAcrossReopen() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        long now = System.currentTimeMillis();
        List<StorageHistoryPoint> points = Arrays.asList(
            new StorageHistoryPoint(now, 7, StorageHistoryPoint.Kind.GAP, null, 0, 0, 0, 0, 0, null),
            stock(item, now, 12),
            new StorageHistoryPoint(
                now,
                7,
                StorageHistoryPoint.Kind.FLOW,
                item,
                0,
                Long.MAX_VALUE,
                3,
                Long.MAX_VALUE - 1,
                2,
                (now) - 1000L),
            new StorageHistoryPoint(now, 7, StorageHistoryPoint.Kind.OBSERVATION, null, 0, 0, 0, 0, 0, null),
            stock(item, now, 9),
            new StorageHistoryPoint(now, 7, FLOW_OBSERVATION, null, 0, 0, 0, 0, 0, (now) - 1000L));
        try (SqliteStorageHistoryStore store = store(100)) {
            append(store, grid, points);
        }
        try (SqliteStorageHistoryStore store = store(100)) {
            StorageHistory history = store.read(grid, item, now, 20);
            assertEquals(points, history.points());
            assertEquals(
                Collections.singleton(item),
                history.descriptions()
                    .keySet());
            assertFalse(history.complete());
            assertEquals(
                points.get(4),
                store.read(grid, item, now + 1, 20)
                    .baseline());
        }
    }

    @TempDir
    Path directory;

    @Test
    void expiredGapCannotResurrectAnOlderRetainedStockAnchor() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        long now = System.currentTimeMillis();
        long old = now - DAYS.toMillis(8);
        StorageHistoryPoint gap = new StorageHistoryPoint(
            old + 100,
            7,
            StorageHistoryPoint.Kind.GAP,
            null,
            0,
            0,
            0,
            0,
            0,
            null);
        try (SqliteStorageHistoryStore store = store(100)) {
            append(store, grid, Arrays.asList(stock(item, old, 10), gap));
            assertNull(
                store.read(grid, item, now - 1000, 10)
                    .baseline());
        }
        try (SqliteStorageHistoryStore store = store(100)) {
            assertNull(
                store.read(grid, item, now - 1000, 10)
                    .baseline());
        }
    }

    @Test
    void stockBaselineDoesNotCrossAGapBeforeTheRequestedWindow() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        long now = System.currentTimeMillis();
        StorageHistoryPoint initial = stock(item, now, 10);
        StorageHistoryPoint gap = new StorageHistoryPoint(
            now + 100,
            7,
            StorageHistoryPoint.Kind.GAP,
            null,
            0,
            0,
            0,
            0,
            0,
            null);
        try (SqliteStorageHistoryStore store = store(100)) {
            append(store, grid, Arrays.asList(initial, gap));
            assertNull(
                store.read(grid, item, now + 200, 10)
                    .baseline());
            StorageHistoryPoint recovered = stock(item, now + 100, 10);
            append(store, grid, Collections.singletonList(recovered));
            assertEquals(
                recovered,
                store.read(grid, item, now + 200, 10)
                    .baseline(),
                "A fresh stock observation after the gap recovers, including the same millisecond");
            append(store, grid, Collections.singletonList(gap));
            assertNull(
                store.read(grid, item, now + 200, 10)
                    .baseline(),
                "A later gap in the same millisecond invalidates that anchor again");
        }
    }

    @Test
    void reopenPreservesExactValuesWithOneCurrentDescriptionPerItem() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        long now = System.currentTimeMillis();
        StorageHistoryPoint first = stock(item, now, Long.MAX_VALUE);
        StorageHistoryPoint second = stock(item, now + 1, 11);
        try (SqliteStorageHistoryStore store = store(100)) {
            WorldHistoryFixtures.register(store, grid);
            store.append(
                grid,
                Collections.singletonMap(item, description(item, "Before")),
                Collections.singletonList(first));
            store.append(
                grid,
                Collections.singletonMap(item, description(item, "After")),
                Collections.singletonList(second));
        }
        try (SqliteStorageHistoryStore store = store(100)) {
            StorageHistory history = store.read(grid, item, now, 10);
            assertEquals(Arrays.asList(first, second), history.points());
            assertEquals(Collections.singletonMap(item, description(item, "After")), history.descriptions());
            assertTrue(history.complete());
            assertFalse(history.truncated());
        }
    }

    @Test
    void sharedDescriptionSurvivesAnotherGridsPruningAndUnavailableBaseUpdates() throws Exception {
        StableKey firstGrid = StableKey.random();
        StableKey secondGrid = StableKey.random();
        StableKey item = StableKey.random();
        StableKey other = StableKey.random();
        long now = System.currentTimeMillis();
        ResourceDescriptor updated = new ResourceDescriptor(
            "test",
            "item",
            2,
            3,
            "Renamed",
            ResourceType.ITEM,
            item,
            null);
        StorageHistoryPoint retained = stock(item, now, 42);
        try (SqliteStorageHistoryStore store = store(1)) {
            append(store, firstGrid, Collections.singletonList(retained));
            WorldHistoryFixtures.register(store, secondGrid);
            store.append(secondGrid, Collections.singletonMap(item, updated), Collections.singletonList(retained));
            append(store, firstGrid, Collections.singletonList(stock(other, now + 1, 5)));
            StorageHistory remaining = store.read(secondGrid, item, now, 10);
            assertEquals(Collections.singletonList(retained), remaining.points());
            assertEquals(Collections.singletonMap(item, description(item, "Renamed")), remaining.descriptions());
        }
        try (SqliteStorageHistoryStore store = store(1)) {
            assertEquals(
                description(item, "Renamed"),
                store.read(secondGrid, item, now, 10)
                    .descriptions()
                    .get(item));
        }
    }

    @Test
    void flowReferenceKeepsDescriptionUntilBothMeasurementKindsArePruned() throws Exception {
        StableKey stockGrid = StableKey.random();
        StableKey flowGrid = StableKey.random();
        StableKey item = StableKey.random();
        StableKey other = StableKey.random();
        long now = System.currentTimeMillis();
        StorageHistoryPoint flow = new StorageHistoryPoint(
            now,
            7,
            StorageHistoryPoint.Kind.FLOW,
            item,
            0,
            4,
            2,
            0,
            0,
            (now) - 1000L);
        try (SqliteStorageHistoryStore store = store(1)) {
            append(store, stockGrid, Collections.singletonList(stock(item, now, 8)));
            append(store, flowGrid, Collections.singletonList(flow));
            append(store, stockGrid, Collections.singletonList(stock(other, now + 1, 1)));
            assertEquals(
                Collections.singleton(item),
                store.read(flowGrid, item, now, 10)
                    .descriptions()
                    .keySet());
            append(store, flowGrid, Collections.singletonList(stock(other, now + 1, 1)));
            assertThrows(
                IOException.class,
                () -> store
                    .append(stockGrid, Collections.emptyMap(), Collections.singletonList(stock(item, now + 2, 9))));
            append(store, stockGrid, Collections.singletonList(stock(item, now + 2, 9)));
            assertEquals(
                9,
                store.read(stockGrid, item, now + 2, 10)
                    .points()
                    .get(0)
                    .quantity());
        }
    }

    @Test
    void rejectedAppendRollsBackDescriptionsAndNumericPointsTogether() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        StableKey missing = StableKey.random();
        long now = System.currentTimeMillis();
        StorageHistoryPoint first = stock(item, now, 42);
        try (SqliteStorageHistoryStore store = store(100)) {
            append(store, grid, Collections.singletonList(first));
            assertThrows(
                IOException.class,
                () -> store.append(
                    grid,
                    Collections.singletonMap(item, description(item, "Uncommitted")),
                    Arrays.asList(stock(item, now + 1, 43), stock(missing, now + 2, 1))));
            StorageHistory unchanged = store.read(grid, item, now, 10);
            assertEquals(Collections.singletonList(first), unchanged.points());
            assertEquals(Collections.singletonMap(item, description(item, "Item")), unchanged.descriptions());
            store.append(grid, Collections.emptyMap(), Collections.singletonList(stock(item, now + 3, 44)));
            assertEquals(
                2,
                store.read(grid, item, now, 10)
                    .points()
                    .size());
        }
    }

    @Test
    void descriptionOnlyRefreshUpdatesKnownResourcesWithoutAdmittingUnobservedOnes() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        StableKey unobserved = StableKey.random();
        long now = System.currentTimeMillis();
        StorageHistoryPoint first = stock(item, now, 42);
        try (SqliteStorageHistoryStore store = store(100)) {
            append(store, grid, Collections.singletonList(first));
            Map<StableKey, ResourceDescriptor> descriptions = new HashMap<>();
            descriptions.put(item, description(item, "Renamed"));
            descriptions.put(unobserved, description(unobserved, "Unobserved"));
            store.append(grid, descriptions, Collections.emptyList());
            StorageHistory current = store.read(grid, item, now, 10);
            assertEquals(Collections.singletonList(first), current.points());
            assertEquals(Collections.singletonMap(item, description(item, "Renamed")), current.descriptions());
            assertThrows(
                IOException.class,
                () -> store
                    .append(grid, Collections.emptyMap(), Collections.singletonList(stock(unobserved, now + 1, 1))));
        }
    }

    private SqliteStorageHistoryStore store(int rows) {
        return WorldHistoryFixtures
            .create(directory.resolve("database/history"), new ConfigSettings.Range(1, 365, 7), rows);
    }

    @Test
    void rowBudgetRetiresOldestPointsAndContinuesWritingAcrossReopen() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        long now = System.currentTimeMillis();
        StorageHistoryPoint first = stock(item, now, 1);
        StorageHistoryPoint second = stock(item, now + 1, 2);
        StorageHistoryPoint third = stock(item, now + 2, 3);
        StorageHistoryPoint fourth = stock(item, now + 3, 4);
        try (SqliteStorageHistoryStore store = store(2)) {
            append(store, grid, Arrays.asList(first, second, third));
            assertEquals(
                Arrays.asList(second, third),
                store.read(grid, item, now, 10)
                    .points());
            assertTrue(
                store.read(grid, item, now, 10)
                    .truncated());
            assertFalse(
                store.read(grid, item, now, 10)
                    .complete());
            append(store, grid, Collections.singletonList(fourth));
        }
        try (SqliteStorageHistoryStore store = store(2)) {
            StorageHistory current = store.read(grid, item, now + 2, 10);
            assertEquals(Arrays.asList(third, fourth), current.points());
            assertTrue(current.complete());
            assertFalse(current.truncated());
        }
    }

    @Test
    void retentionExcludesExpiredPointsAndPreservesRecentOtherGrids() throws Exception {
        StableKey firstGrid = StableKey.random();
        StableKey otherGrid = StableKey.random();
        StableKey item = StableKey.random();
        long now = System.currentTimeMillis();
        StorageHistoryPoint expired = stock(item, now - DAYS.toMillis(8), 1);
        StorageHistoryPoint recent = stock(item, now, 2);
        try (SqliteStorageHistoryStore store = store(100)) {
            append(store, firstGrid, Arrays.asList(expired, recent));
            append(store, otherGrid, Collections.singletonList(recent));
            assertEquals(
                Collections.singletonList(recent),
                store.read(firstGrid, null, 0, 10)
                    .points());
            assertTrue(
                store.read(firstGrid, null, 0, 10)
                    .truncated());
            assertEquals(
                Collections.singletonList(recent),
                store.read(otherGrid, null, now, 10)
                    .points());
        }
    }

    private static StorageHistoryPoint stock(StableKey item, long time, long amount) {
        return new StorageHistoryPoint(time, 7, StorageHistoryPoint.Kind.STOCK, item, amount, 0, 0, 0, 0, null);
    }

    @Test
    void anAbsentFlowObservationStartRemainsAbsentAcrossReopen() throws Exception {
        StableKey grid = StableKey.random();
        long now = System.currentTimeMillis();
        StorageHistoryPoint observation = new StorageHistoryPoint(now, 7, FLOW_OBSERVATION, null, 0, 0, 0, 0, 0, null);
        try (SqliteStorageHistoryStore history = store(100)) {
            append(history, grid, Collections.singletonList(observation));
        }
        try (SqliteStorageHistoryStore reopened = store(100)) {
            assertEquals(
                Collections.singletonList(observation),
                reopened.read(grid, null, now, 10)
                    .points());
        }
    }

    private static ResourceDescriptor description(StableKey item, String name) {
        return new ResourceDescriptor("test", "item", 2, 3, name, ResourceType.ITEM, item, item);
    }

    private static void append(SqliteStorageHistoryStore store, StableKey grid, List<StorageHistoryPoint> points)
        throws IOException {
        Map<StableKey, ResourceDescriptor> descriptions = new HashMap<>();
        for (StorageHistoryPoint point : points) {
            if (point.itemKey() != null) descriptions.put(point.itemKey(), description(point.itemKey(), "Item"));
        }
        WorldHistoryFixtures.register(store, grid);
        store.append(grid, descriptions, points);
    }

    @Test
    void boundedItemQueryKeepsGlobalCoverageAndExactAcceptedFlow() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        StableKey other = StableKey.random();
        long now = System.currentTimeMillis();
        StorageHistoryPoint gap = new StorageHistoryPoint(
            now,
            1,
            StorageHistoryPoint.Kind.GAP,
            null,
            0,
            0,
            0,
            0,
            0,
            null);
        StorageHistoryPoint flow = new StorageHistoryPoint(
            now + 2,
            1,
            StorageHistoryPoint.Kind.FLOW,
            item,
            0,
            Long.MAX_VALUE,
            Long.MAX_VALUE - 1,
            0,
            0,
            (now + 2) - 1000L);
        StorageHistoryPoint observation = new StorageHistoryPoint(
            now + 3,
            1,
            FLOW_OBSERVATION,
            null,
            0,
            0,
            0,
            0,
            0,
            (now + 3) - 1000L);
        try (SqliteStorageHistoryStore store = store(100)) {
            append(
                store,
                grid,
                Arrays.asList(gap, stock(item, now + 1, 1), stock(other, now + 1, 99), flow, observation));
            StorageHistory unknown = store.read(grid, StableKey.random(), now, 10);
            assertEquals(Arrays.asList(gap, observation), unknown.points());
            assertTrue(
                unknown.descriptions()
                    .isEmpty());
            assertNull(unknown.baseline());
            StorageHistory history = store.read(grid, item, now, 2);
            assertEquals(Arrays.asList(flow, observation), history.points());
            assertFalse(history.complete(), "A gap outside the latest result limit must still describe query coverage");
            assertTrue(history.truncated());
            assertTrue(
                store.read(grid, item, now + 2, 2)
                    .complete());
        }
    }

    @Test
    void equalTimeItemQueriesPreserveAppendOrderAndDoNotDuplicateTheBaseline() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        long now = System.currentTimeMillis();
        StorageHistoryPoint first = stock(item, now, 10);
        StorageHistoryPoint latest = stock(item, now, 20);
        StorageHistoryPoint earlier = stock(item, now - 1, 5);
        StorageHistoryPoint marker = new StorageHistoryPoint(
            now,
            7,
            StorageHistoryPoint.Kind.OBSERVATION,
            null,
            0,
            0,
            0,
            0,
            0,
            null);
        try (SqliteStorageHistoryStore store = store(100)) {
            append(store, grid, Collections.singletonList(first));
            append(store, grid, Arrays.asList(latest, marker));
            append(store, grid, Collections.singletonList(earlier));

            assertEquals(
                Arrays.asList(earlier, first, latest, marker),
                store.read(grid, item, now - 1, 10)
                    .points());

            StorageHistory limited = store.read(grid, item, now, 2);
            assertEquals(Arrays.asList(latest, marker), limited.points());
            assertNull(limited.baseline());
            assertTrue(limited.truncated());
            assertTrue(limited.complete());

            StorageHistory markerOnly = store.read(grid, item, now, 1);
            assertEquals(Collections.singletonList(marker), markerOnly.points());
            assertEquals(latest, markerOnly.baseline());
            assertEquals(Collections.singletonMap(item, description(item, "Item")), markerOnly.descriptions());
        }
    }

    @Test
    void rowBudgetRetainsLatestEqualTimeEventsAcrossMeasurementKinds() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        long now = System.currentTimeMillis();
        StorageHistoryPoint future = stock(item, now + 1, 50);
        StorageHistoryPoint latest = stock(item, now, 20);
        StorageHistoryPoint flow = new StorageHistoryPoint(
            now,
            7,
            StorageHistoryPoint.Kind.FLOW,
            item,
            0,
            3,
            2,
            1,
            1,
            now - 1000);
        StorageHistoryPoint marker = new StorageHistoryPoint(
            now,
            7,
            StorageHistoryPoint.Kind.OBSERVATION,
            null,
            0,
            0,
            0,
            0,
            0,
            null);
        try (SqliteStorageHistoryStore store = store(3)) {
            append(store, grid, Arrays.asList(future, stock(item, now, 10)));
            append(store, grid, Arrays.asList(flow, marker));
            append(store, grid, Collections.singletonList(latest));
            StorageHistory history = store.read(grid, item, now, 10);
            assertEquals(Arrays.asList(marker, latest, future), history.points());
            assertTrue(history.truncated());
            assertFalse(history.complete());
        }
        try (SqliteStorageHistoryStore store = store(3)) {
            assertEquals(
                Arrays.asList(marker, latest, future),
                store.read(grid, item, now, 10)
                    .points());
            assertThrows(
                IOException.class,
                () -> store.append(
                    grid,
                    Collections.emptyMap(),
                    Arrays.asList(stock(item, now, 70), stock(StableKey.random(), now, 80))));
            StorageHistoryPoint nextFlow = new StorageHistoryPoint(
                now,
                7,
                StorageHistoryPoint.Kind.FLOW,
                item,
                0,
                6,
                4,
                2,
                2,
                now - 1000);
            StorageHistoryPoint nextMarker = new StorageHistoryPoint(
                now,
                7,
                FLOW_OBSERVATION,
                null,
                0,
                0,
                0,
                0,
                0,
                now - 1000);
            append(store, grid, Arrays.asList(stock(item, now, 30), nextFlow, nextMarker));
            assertEquals(
                Arrays.asList(nextFlow, nextMarker, future),
                store.read(grid, item, now, 10)
                    .points());
        }
    }

    @Test
    void tighterRetentionBoundsApplyToInactiveHistoryWithoutGridLookup() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        long now = System.currentTimeMillis();
        StorageHistoryPoint old = stock(item, now - DAYS.toMillis(2), 1);
        StorageHistoryPoint recent = stock(item, now, 2);
        try (SqliteStorageHistoryStore store = store(100)) {
            append(store, grid, Arrays.asList(old, recent));
        }
        try (SqliteStorageHistoryStore store = WorldHistoryFixtures
            .create(directory.resolve("database/history"), new ConfigSettings.Range(1, 1, 1), 100)) {
            StorageHistory history = store.read(grid, item, 0, 10);
            assertEquals(Collections.singletonList(recent), history.points());
            assertTrue(history.truncated());
            assertFalse(history.complete());
        }
    }

    @Test
    void closeIsIdempotentAndClosedStoreRejectsOperations() throws Exception {
        try (SqliteStorageHistoryStore store = store(100)) {
            store.close();
            store.close();
            assertThrows(IOException.class, () -> store.read(StableKey.random(), null, 0, 1));
        }
        assertThrows(IllegalArgumentException.class, () -> store(0));
    }

    @Test
    void unchangedStockRetainsBaselineBeyondDetailedRetentionAndMarkerWindow() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        long now = System.currentTimeMillis();
        StorageHistoryPoint anchor = stock(item, now - DAYS.toMillis(8), 42);
        StorageHistoryPoint marker = new StorageHistoryPoint(
            now,
            7,
            FLOW_OBSERVATION,
            null,
            0,
            0,
            0,
            0,
            0,
            (now) - 1000L);
        try (SqliteStorageHistoryStore store = store(100)) {
            append(store, grid, Arrays.asList(anchor, marker, marker, marker));
            StorageHistory history = store.read(grid, item, now - 1000, 2);
            assertEquals(Arrays.asList(marker, marker), history.points());
            assertEquals(anchor, history.baseline());
            assertTrue(history.truncated());
            assertTrue(history.complete());
        }
        try (SqliteStorageHistoryStore store = store(100)) {
            assertEquals(
                anchor,
                store.read(grid, item, now - 1000, 2)
                    .baseline());
        }
    }

    @Test
    void hardRowBudgetMayRemoveBaselineButNeverInventsZero() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        long now = System.currentTimeMillis();
        StorageHistoryPoint old = stock(item, now - DAYS.toMillis(8), 42);
        StorageHistoryPoint marker = new StorageHistoryPoint(
            now,
            7,
            StorageHistoryPoint.Kind.OBSERVATION,
            null,
            0,
            0,
            0,
            0,
            0,
            null);
        try (SqliteStorageHistoryStore store = store(2)) {
            append(store, grid, Arrays.asList(old, marker, marker));
            StorageHistory lost = store.read(grid, item, 0, 10);
            assertNull(lost.baseline());
            assertFalse(lost.complete());
            StorageHistoryPoint fresh = stock(item, now + 1, 45);
            append(store, grid, Collections.singletonList(fresh));
            StorageHistory restored = store.read(grid, item, now + 2, 10);
            assertEquals(fresh, restored.baseline());
        }
    }

    @Test
    void loweredRowBudgetAppliesOnReopenWithoutAnotherWrite() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        long now = System.currentTimeMillis();
        StorageHistoryPoint first = stock(item, now, 1);
        StorageHistoryPoint second = stock(item, now + 1, 2);
        StorageHistoryPoint third = stock(item, now + 2, 3);
        try (SqliteStorageHistoryStore store = store(100)) {
            append(store, grid, Arrays.asList(first, second, third));
        }
        try (SqliteStorageHistoryStore store = store(2)) {
            StorageHistory history = store.read(grid, item, now, 10);
            assertEquals(Arrays.asList(second, third), history.points());
            assertTrue(history.truncated());
            assertFalse(history.complete());
        }
    }

    @Test
    void anotherStoreCannotOpenTheSameDatabaseUntilItsOwnerCloses() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        long now = System.currentTimeMillis();
        StorageHistoryPoint point = stock(item, now, 42);
        try (SqliteStorageHistoryStore first = store(100);
            SqliteStorageHistoryStore second = WorldHistoryFixtures
                .create(directory.resolve("database/./history"), new ConfigSettings.Range(1, 365, 7), 100)) {
            append(first, grid, Collections.singletonList(point));
            for (int attempt = 0; attempt < 10; attempt++)
                assertThrows(IOException.class, () -> second.read(grid, item, now, 10));
            assertEquals(
                Collections.singletonList(point),
                first.read(grid, item, now, 10)
                    .points());
            first.close();
            assertEquals(
                Collections.singletonList(point),
                second.read(grid, item, now, 10)
                    .points());
        }
    }
}
