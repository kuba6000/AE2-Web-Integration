package pl.kuba6000.ae2webintegration.core.tracking.storage;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static pl.kuba6000.ae2webintegration.core.CompatibilityTags.SQLITE;
import static pl.kuba6000.ae2webintegration.core.tracking.storage.StorageHistoryPoint.Kind.FLOW_OBSERVATION;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.kuba6000.ae2webintegration.core.api.DimensionalCoords;
import pl.kuba6000.ae2webintegration.core.api.ResourceType;
import pl.kuba6000.ae2webintegration.core.config.ConfigSettings;
import pl.kuba6000.ae2webintegration.core.grid.GridDeviceKey;
import pl.kuba6000.ae2webintegration.core.grid.GridNodeDescriptor;
import pl.kuba6000.ae2webintegration.core.grid.GridSide;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceDescriptor;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.ResourceFilter;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.ResourceSort;

class StorageTrackingRecoveryTest {

    @TempDir
    Path directory;

    @Test
    @Tag(SQLITE)
    void resourcesPageIncludesOnlyRetainedRowsForTheRequestedGrid() throws Exception {
        StableKey grid = StableKey.random();
        StableKey other = StableKey.random();
        StableKey first = StableKey.random();
        StableKey second = StableKey.random();
        StableKey foreign = StableKey.random();
        long now = System.currentTimeMillis();
        try (SqliteStorageHistoryStore stored = store()) {
            WorldHistoryFixtures.register(stored, grid);
            WorldHistoryFixtures.register(stored, other);
            Map<StableKey, ResourceDescriptor> descriptions = new java.util.HashMap<>();
            descriptions.put(first, description(first));
            descriptions.put(second, description(second));
            stored.append(
                grid,
                descriptions,
                Arrays.asList(
                    new StorageHistoryPoint(now, 1, StorageHistoryPoint.Kind.STOCK, first, 0, 0, 0, 0, 0, null),
                    new StorageHistoryPoint(now, 1, StorageHistoryPoint.Kind.FLOW, second, 0, 1, 0, 1, 0, now - 1)));
            stored.append(
                other,
                Collections.singletonMap(foreign, description(foreign)),
                Collections.singletonList(
                    new StorageHistoryPoint(now, 1, StorageHistoryPoint.Kind.STOCK, foreign, 1, 0, 0, 0, 0, null)));
            var activity = stored
                .resources(grid, null, new ResourceFilter(null, null, ResourceSort.INSERTS, 0, now), 10)
                .activity();
            assertFalse(activity.containsKey(first.toString()), "Stock observations are not evidence of zero flow");
            assertEquals(
                "0",
                activity.get(second.toString())
                    .output());
            var page = stored.resources(grid, null, new ResourceFilter(null, null, ResourceSort.NAME, 0, now), 1);
            assertEquals(
                1,
                page.entries()
                    .size());
            assertNotNull(page.nextAfter());
            var next = stored
                .resources(grid, page.nextAfter(), new ResourceFilter("TEST:ITEM", null, ResourceSort.NAME, 0, now), 1);
            assertEquals(
                1,
                next.entries()
                    .size());
            assertNull(next.nextAfter());
            assertNotEquals(
                page.entries()
                    .get(0)
                    .itemKey(),
                next.entries()
                    .get(0)
                    .itemKey());
            assertEquals(
                0,
                stored.resources(grid, null, new ResourceFilter("missing", null, ResourceSort.NAME, 0, now), 10)
                    .entries()
                    .size());
            assertFalse(
                page.entries()
                    .get(0)
                    .itemKey()
                    .equals(foreign));
            assertFalse(
                next.entries()
                    .get(0)
                    .itemKey()
                    .equals(foreign));
        }
    }

    @Test
    @Tag(SQLITE)
    void devicePagesAreScopedToTheNetworkResourceAndRetainedWindow() throws Exception {
        StableKey grid = StableKey.random();
        StableKey other = StableKey.random();
        StableKey item = StableKey.random();
        StableKey oldItem = StableKey.random();
        long now = System.currentTimeMillis();
        long expired = now - java.util.concurrent.TimeUnit.DAYS.toMillis(16);
        GridDeviceKey a = new GridDeviceKey(new DimensionalCoords("0", 1, 2, 3), GridSide.UP, "test:bus");
        GridDeviceKey b = new GridDeviceKey(new DimensionalCoords("0", 1, 2, 3), GridSide.DOWN, "test:bus");
        try (SqliteStorageHistoryStore stored = store()) {
            WorldHistoryFixtures.register(stored, grid);
            WorldHistoryFixtures.register(stored, other);
            Map<StableKey, ResourceDescriptor> descriptions = new java.util.HashMap<>();
            descriptions.put(item, description(item));
            descriptions.put(oldItem, description(oldItem));
            List<DeviceFlows.Transfer> details = Arrays.asList(
                new DeviceFlows.Transfer(new GridNodeDescriptor(a, "First"), 5, 0, 2, 0),
                new DeviceFlows.Transfer(new GridNodeDescriptor(b, "Second"), 0, 2, 0, 1));
            stored.append(
                grid,
                descriptions,
                Arrays.asList(
                    new StorageHistoryPoint(
                        expired,
                        1,
                        StorageHistoryPoint.Kind.FLOW,
                        oldItem,
                        0,
                        5,
                        2,
                        2,
                        1,
                        expired - 1,
                        details),
                    new StorageHistoryPoint(
                        now,
                        1,
                        StorageHistoryPoint.Kind.FLOW,
                        item,
                        0,
                        8,
                        2,
                        3,
                        1,
                        now - 1,
                        details)));
            var filter = new IStorageHistoryStore.DeviceFilter(
                item,
                null,
                IStorageHistoryStore.DeviceSort.OPERATIONS,
                now - 1,
                now);
            var page = stored.devices(grid, null, filter, 1);
            assertEquals(
                1,
                page.entries()
                    .size());
            var first = page.entries()
                .get(0);
            assertEquals("First", first.name());
            assertEquals(GridSide.UP, first.side());
            var search = new IStorageHistoryStore.DeviceFilter(
                null,
                "1, 2, 3",
                IStorageHistoryStore.DeviceSort.EXTRACTS,
                now - 1,
                now);
            var results = stored.devices(grid, null, search, 10)
                .entries();
            assertEquals(2, results.size());
            assertEquals(
                GridSide.DOWN,
                results.get(0)
                    .side());
            assertEquals(
                "Second",
                results.get(0)
                    .name());
            assertNull(
                results.get(0)
                    .input());
            assertEquals("5", first.input());
            assertEquals("2", first.inputOperations());
            assertNotNull(page.nextAfter());
            assertEquals(
                "Second",
                stored.devices(grid, page.nextAfter(), filter, 1)
                    .entries()
                    .get(0)
                    .name());
            assertTrue(
                stored.devices(other, null, filter, 10)
                    .entries()
                    .isEmpty());
            var reverse = new ResourceFilter(null, null, ResourceSort.NAME, 0, now, Long.valueOf(first.deviceId()));
            var resource = stored.resources(grid, null, reverse, 10);
            assertEquals(
                1,
                resource.entries()
                    .size());
            assertTrue(
                resource.stock()
                    .isEmpty());
            assertEquals(
                "5",
                resource.activity()
                    .get(item.toString())
                    .input());
            assertTrue(
                stored.resources(other, null, reverse, 10)
                    .entries()
                    .isEmpty());
            assertTrue(
                stored.resources(grid, null, new ResourceFilter(null, null, ResourceSort.NAME, 0, expired), 10)
                    .entries()
                    .isEmpty());
            var expiredFilter = new IStorageHistoryStore.DeviceFilter(
                null,
                null,
                IStorageHistoryStore.DeviceSort.INSERTS,
                0,
                expired);
            assertTrue(
                stored.devices(grid, null, expiredFilter, 10)
                    .entries()
                    .isEmpty());
        }
    }

    @Test
    @Tag(SQLITE)
    void ranksDeviceOperationsBeyondTheSignedLongRange() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        long now = System.currentTimeMillis();
        GridDeviceKey host = new GridDeviceKey(new DimensionalCoords("0", 1, 2, 3), GridSide.NONE, "test:bus");
        try (SqliteStorageHistoryStore store = store()) {
            WorldHistoryFixtures.register(store, grid);
            long max = Long.MAX_VALUE;
            List<DeviceFlows.Transfer> details = Collections
                .singletonList(new DeviceFlows.Transfer(new GridNodeDescriptor(host, null), max, 1, max, 1));
            store.append(
                grid,
                Collections.singletonMap(item, description(item)),
                Arrays.asList(
                    new StorageHistoryPoint(
                        now - 1,
                        1,
                        StorageHistoryPoint.Kind.FLOW,
                        item,
                        0,
                        max,
                        1,
                        max,
                        1,
                        now - 2,
                        details),
                    new StorageHistoryPoint(
                        now,
                        1,
                        StorageHistoryPoint.Kind.FLOW,
                        item,
                        0,
                        max,
                        1,
                        max,
                        1,
                        now - 1,
                        details)));
            var filter = new IStorageHistoryStore.DeviceFilter(
                item,
                null,
                IStorageHistoryStore.DeviceSort.OPERATIONS,
                now - 2,
                now);
            var row = store.devices(grid, null, filter, 1)
                .entries()
                .get(0);
            assertEquals("18446744073709551614", row.inputOperations());
            assertEquals(row.input(), row.inputOperations());
            assertEquals("2", row.outputOperations());
            var hidden = new IStorageHistoryStore.DeviceFilter(null, "none", filter.sort(), now - 2, now);
            assertTrue(
                store.devices(grid, null, hidden, 1)
                    .entries()
                    .isEmpty());
        }
    }

    @Test
    @Tag(SQLITE)
    void catalogKeepsContinuousStockBeyondRetentionUntilAGap() throws Exception {
        StableKey grid = StableKey.random();
        StableKey idle = StableKey.random();
        StableKey active = StableKey.random();
        long now = System.currentTimeMillis();
        long old = now - java.util.concurrent.TimeUnit.DAYS.toMillis(8);
        Map<StableKey, ResourceDescriptor> descriptions = new java.util.HashMap<>();
        descriptions.put(idle, description(idle));
        descriptions.put(active, description(active));
        try (SqliteStorageHistoryStore store = store()) {
            WorldHistoryFixtures.register(store, grid);
            store.append(
                grid,
                descriptions,
                Arrays.asList(
                    new StorageHistoryPoint(old, 1, StorageHistoryPoint.Kind.STOCK, idle, 42, 0, 0, 0, 0, null),
                    new StorageHistoryPoint(old, 1, StorageHistoryPoint.Kind.STOCK, active, 11, 0, 0, 0, 0, null),
                    new StorageHistoryPoint(
                        now - 3,
                        1,
                        StorageHistoryPoint.Kind.OBSERVATION,
                        null,
                        0,
                        0,
                        0,
                        0,
                        0,
                        null),
                    flow(active, now - 3, now - 2, 1, 1),
                    new StorageHistoryPoint(now - 1, 1, StorageHistoryPoint.Kind.GAP, null, 0, 0, 0, 0, 0, null),
                    new StorageHistoryPoint(now, 1, StorageHistoryPoint.Kind.OBSERVATION, null, 0, 0, 0, 0, 0, null)));
            var prior = store.resources(
                grid,
                null,
                new ResourceFilter(null, ResourceType.ITEM, ResourceSort.STOCK, now - 10, now - 2),
                10);
            assertEquals(
                Arrays.asList(idle, active),
                prior.entries()
                    .stream()
                    .map(ResourceDescriptor::itemKey)
                    .collect(Collectors.toList()));
            assertEquals(
                new IStorageHistoryStore.Stock("42", old, null),
                prior.stock()
                    .get(idle.toString()));
            assertEquals(
                new IStorageHistoryStore.Stock("11", old, null),
                prior.stock()
                    .get(active.toString()));
            var afterGap = store.resources(
                grid,
                null,
                new ResourceFilter(null, ResourceType.ITEM, ResourceSort.STOCK, now - 10, now),
                10);
            assertTrue(
                afterGap.stock()
                    .isEmpty());
            assertEquals(Collections.singletonList(description(active)), afterGap.entries());
            // A restart inside the period does not invalidate either independently measured endpoint.
            store.append(
                grid,
                descriptions,
                Collections.singletonList(
                    new StorageHistoryPoint(now, 2, StorageHistoryPoint.Kind.STOCK, active, 18, 0, 0, 0, 0, null)));
            var change = store.resources(
                grid,
                null,
                new ResourceFilter(null, ResourceType.ITEM, ResourceSort.STOCK_GAIN, now - 10, now),
                10);
            assertEquals(Collections.singletonList(description(active)), change.entries());
            assertEquals(
                "7",
                change.stock()
                    .get(active.toString())
                    .change());
            assertNull(
                store
                    .resources(
                        grid,
                        null,
                        new ResourceFilter(null, ResourceType.ITEM, ResourceSort.STOCK_LOSS, old, now),
                        10)
                    .stock()
                    .get(active.toString())
                    .change());
            assertTrue(
                store.resources(grid, null, new ResourceFilter(null, null, ResourceSort.NAME, old, now - 4), 10)
                    .entries()
                    .isEmpty());
        }
    }

    @Test
    @Tag(SQLITE)
    void pruningTheCursorDoesNotMasqueradeAsTheLastPage() throws Exception {
        StableKey grid = StableKey.random();
        StableKey a = StableKey.random();
        StableKey b = StableKey.random();
        long now = System.currentTimeMillis();
        try (SqliteStorageHistoryStore store = WorldHistoryFixtures
            .create(directory.resolve("cursor"), new ConfigSettings.Range(1, 365, 7), 2)) {
            WorldHistoryFixtures.register(store, grid);
            Map<StableKey, ResourceDescriptor> descriptions = new java.util.HashMap<>();
            descriptions.put(a, description(a));
            descriptions.put(b, description(b));
            store.append(
                grid,
                descriptions,
                Arrays.asList(attributed(a, now - 2, 2, 1, 5, 1), attributed(b, now - 1, 1, 2, 1, 2)));
            var resources = new ResourceFilter(null, ResourceType.ITEM, ResourceSort.INPUT, now - 3, now);
            var devices = new IStorageHistoryStore.DeviceFilter(
                null,
                null,
                IStorageHistoryStore.DeviceSort.INSERTS,
                now - 3,
                now);
            Long resource = store.resources(grid, null, resources, 1)
                .nextAfter();
            Long device = store.devices(grid, null, devices, 1)
                .nextAfter();
            assertNotNull(resource);
            assertNotNull(device);
            assertEquals(
                b,
                store.resources(grid, resource, resources, 1)
                    .entries()
                    .get(0)
                    .itemKey());
            assertEquals(
                2,
                store.devices(grid, device, devices, 1)
                    .entries()
                    .get(0)
                    .x());
            store.append(
                grid,
                Collections.emptyMap(),
                Collections.singletonList(
                    new StorageHistoryPoint(now, 1, StorageHistoryPoint.Kind.OBSERVATION, null, 0, 0, 0, 0, 0, null)));
            assertThrows(
                IStorageHistoryStore.StaleCursorException.class,
                () -> store.resources(grid, resource, resources, 1));
            assertThrows(
                IStorageHistoryStore.StaleCursorException.class,
                () -> store.devices(grid, device, devices, 1));
            assertEquals(
                b,
                store.resources(grid, null, resources, 1)
                    .entries()
                    .get(0)
                    .itemKey());
            assertEquals(
                2,
                store.devices(grid, null, devices, 1)
                    .entries()
                    .get(0)
                    .x());
        }
    }

    private static StorageHistoryPoint attributed(StableKey key, long time, long input, long output, long inserts,
        int x) {
        GridDeviceKey host = new GridDeviceKey(new DimensionalCoords("0", x, 0, 0), GridSide.WEST, "test:bus");
        DeviceFlows.Transfer detail = new DeviceFlows.Transfer(
            new GridNodeDescriptor(host, null),
            input,
            output,
            inserts,
            output);
        return new StorageHistoryPoint(
            time,
            1,
            StorageHistoryPoint.Kind.FLOW,
            key,
            0,
            input,
            output,
            inserts,
            output,
            time - 1,
            Collections.singletonList(detail));
    }

    @Test
    @Tag(SQLITE)
    void ranksCountersExactlyEvenWhenOnlyTheCombinedScoreOrQuantityOverflows() throws Exception {
        StableKey grid = StableKey.random();
        StableKey a = StableKey.random();
        StableKey b = StableKey.random();
        long now = System.currentTimeMillis();
        try (SqliteStorageHistoryStore store = store()) {
            WorldHistoryFixtures.register(store, grid);
            Map<StableKey, ResourceDescriptor> descriptions = new java.util.HashMap<>();
            descriptions.put(a, description(a));
            descriptions.put(b, description(b));
            long max = Long.MAX_VALUE;
            store.append(
                grid,
                descriptions,
                Arrays.asList(
                    attributed(a, now - 2, max, 1, max - 1, 1),
                    attributed(a, now - 1, 1, 1, 1, 1),
                    attributed(b, now, max, 4, max - 1, 2)));
            var filter = new IStorageHistoryStore.DeviceFilter(
                null,
                null,
                IStorageHistoryStore.DeviceSort.OPERATIONS,
                now - 3,
                now);
            var devices = store.devices(grid, null, filter, 2);
            assertEquals(
                2,
                devices.entries()
                    .get(0)
                    .x());
            long id = Long.parseLong(
                devices.entries()
                    .get(1)
                    .deviceId());
            var scoped = new IStorageHistoryStore.DeviceFilter(a, null, filter.sort(), now - 3, now);
            assertEquals(
                "9223372036854775808",
                store.devices(grid, null, scoped, 1)
                    .entries()
                    .get(0)
                    .input());
            var byDevice = new ResourceFilter(null, ResourceType.ITEM, ResourceSort.INPUT, now - 3, now, id);
            assertEquals(
                "9223372036854775808",
                store.resources(grid, null, byDevice, 1)
                    .activity()
                    .get(a.toString())
                    .input());
            for (ResourceSort sort : Arrays.asList(ResourceSort.OUTPUT, ResourceSort.EXTRACTS, ResourceSort.RECENT)) {
                var page = store
                    .resources(grid, null, new ResourceFilter(null, ResourceType.ITEM, sort, now - 3, now), 1);
                assertEquals(
                    b,
                    page.entries()
                        .get(0)
                        .itemKey(),
                    sort.name());
            }
        }
    }

    @Test
    @Tag(SQLITE)
    void ranksExactRecordedActivityByIntervalEndBeforePaging() throws Exception {
        StableKey grid = StableKey.random();
        StableKey first = StableKey.random();
        StableKey second = StableKey.random();
        long now = System.currentTimeMillis();
        long from = now - 60000;
        Map<StableKey, ResourceDescriptor> descriptions = new java.util.HashMap<>();
        descriptions.put(first, description(first));
        descriptions.put(second, description(second));
        try (SqliteStorageHistoryStore stored = store()) {
            WorldHistoryFixtures.register(stored, grid);
            stored.append(
                grid,
                descriptions,
                Arrays.asList(
                    new StorageHistoryPoint(from - 1, 1, StorageHistoryPoint.Kind.STOCK, first, 0, 0, 0, 0, 0, null),
                    // The interval contributes at its recorded end; the previous interval ends at the excluded
                    // boundary.
                    flow(first, from - 2, from, Long.MAX_VALUE, 5),
                    flow(first, from - 1, from + 1, 3, 1),
                    flow(first, from, now - 1, Long.MAX_VALUE, 1),
                    flow(second, from, now - 1, Long.MAX_VALUE, 3),
                    flow(first, now - 1, now, 2, 1),
                    flow(second, now - 1, now, 1, 1)));
            var inputs = new ResourceFilter(null, ResourceType.ITEM, ResourceSort.INPUT, from, now);
            var leaders = stored.resources(grid, null, inputs, 1);
            assertEquals(
                first,
                leaders.entries()
                    .get(0)
                    .itemKey());
            assertEquals(
                "9223372036854775812",
                leaders.activity()
                    .get(first.toString())
                    .input());
            var next = stored.resources(grid, leaders.nextAfter(), inputs, 1);
            assertEquals(
                second,
                next.entries()
                    .get(0)
                    .itemKey());
            assertEquals(
                "9223372036854775808",
                next.activity()
                    .get(second.toString())
                    .input());
            var operations = stored
                .resources(grid, null, new ResourceFilter(null, null, ResourceSort.INSERTS, from, now), 1);
            assertEquals(
                second,
                operations.entries()
                    .get(0)
                    .itemKey());
            assertEquals(
                "4",
                operations.activity()
                    .get(second.toString())
                    .inputOperations());
            var noFlow = stored.resources(
                grid,
                null,
                new ResourceFilter(null, ResourceType.ITEM, ResourceSort.STOCK, now, now + 1),
                5);
            assertEquals(
                2,
                noFlow.entries()
                    .size());
            assertTrue(
                noFlow.activity()
                    .isEmpty());
            assertEquals(
                first,
                noFlow.entries()
                    .get(0)
                    .itemKey());
            assertEquals(
                "0",
                noFlow.stock()
                    .get(first.toString())
                    .quantity());
            assertFalse(
                noFlow.stock()
                    .containsKey(second.toString()));
        }
    }

    private static StorageHistoryPoint flow(StableKey resource, long from, long end, long amount, long operations) {
        return new StorageHistoryPoint(
            end,
            1,
            StorageHistoryPoint.Kind.FLOW,
            resource,
            0,
            amount,
            0,
            operations,
            0,
            from);
    }

    @Test
    @Tag(SQLITE)
    void sameGenerationStockRecoveryRestoresKnownAmountsAndFencesAnUncertainNewResource() throws Exception {
        StableKey grid = StableKey.random();
        StableKey unchanged = StableKey.random();
        StableKey removed = StableKey.random();
        StableKey uncertain = StableKey.random();
        long start = System.currentTimeMillis() - 10000;
        try (SqliteStorageHistoryStore stored = store()) {
            WorldHistoryFixtures.register(stored, grid);
            IStorageHistoryStore failing = failAfterCommit(stored, start + 1000);
            StorageTrackingService service = new StorageTrackingService(failing, 100);
            service.open(grid, 1);
            assertTrue(service.submit(grid, 1, stock(start, row(unchanged, 5), row(removed, 7)), true, false, 0));
            assertTrue(
                service.submit(grid, 1, stock(start + 1000, row(unchanged, 5), row(uncertain, 9)), true, false, 0));
            assertTrue(service.submit(grid, 1, stock(start + 3000, row(unchanged, 5)), true, false, 0));
            service.close();

            StorageHistory wide = service.history(grid, unchanged, start + 1, 100);
            assertFalse(wide.complete());
            assertEquals(
                Arrays.asList(start + 1000, start + 3000),
                wide.points()
                    .stream()
                    .filter(point -> point.kind() == StorageHistoryPoint.Kind.GAP)
                    .map(StorageHistoryPoint::observedAt)
                    .collect(Collectors.toList()));
            assertEquals(5, baseline(service.history(grid, unchanged, start + 3001, 100)).quantity());
            assertEquals(0, baseline(service.history(grid, removed, start + 3001, 100)).quantity());
            StorageHistory missing = service.history(grid, uncertain, start + 3001, 100);
            assertTrue(missing.complete());
            assertNull(missing.baseline(), "An uncertain resource must not survive the recovery barrier");
            assertTrue(
                missing.points()
                    .isEmpty());
        }
    }

    @Test
    @Tag(SQLITE)
    void flowOnlyRecoveryNeverReplaysUncertainTrafficAndKeepsTheNextStockBaselinePending() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        long start = System.currentTimeMillis() - 10000;
        try (SqliteStorageHistoryStore stored = store()) {
            WorldHistoryFixtures.register(stored, grid);
            StorageTrackingService service = new StorageTrackingService(failAfterCommit(stored, start + 1000), 100);
            service.open(grid, 1);
            assertTrue(service.submit(grid, 1, stock(start, row(item, 5)), true, true, start - 1000));
            assertTrue(
                service.submit(grid, 1, withFlow(stock(start + 1000, row(item, 9)), item, 7, true), true, true, start));
            assertTrue(service.submit(grid, 1, flow(start + 3000, item, 11, true), false, true, start + 1000));
            assertTrue(service.submit(grid, 1, flow(start + 4000, item, 13, true), false, true, start + 3000));
            assertTrue(
                service.submit(
                    grid,
                    1,
                    new StorageObservation(
                        start + 5000,
                        false,
                        true,
                        Collections.singletonList(row(item, 5)),
                        Collections.emptyList(),
                        Collections.singletonMap(item, description(item)),
                        Collections.emptyList()),
                    true,
                    false,
                    0));
            service.close();

            StorageHistory history = service.history(grid, item, start, 100);
            List<StorageHistoryPoint> flows = history.points()
                .stream()
                .filter(point -> point.kind() == StorageHistoryPoint.Kind.FLOW)
                .collect(Collectors.toList());
            assertEquals(
                Arrays.asList(7L, 11L, 13L),
                flows.stream()
                    .map(StorageHistoryPoint::input)
                    .collect(Collectors.toList()));
            assertTrue(
                history.points()
                    .stream()
                    .anyMatch(point -> point.observedAt() == start + 3000 && point.kind() == FLOW_OBSERVATION),
                "Database recovery must retain the current capture's complete flow interval");
            StorageHistory future = service.history(grid, item, start + 3001, 100);
            assertTrue(future.complete());
            assertNull(future.baseline(), "Flow recovery cannot reuse a stock amount from before its gap");
            assertEquals(5, baseline(service.history(grid, item, start + 5001, 100)).quantity());
            assertTrue(
                future.points()
                    .stream()
                    .anyMatch(
                        point -> point.observedAt() == start + 5000 && point.kind() == StorageHistoryPoint.Kind.STOCK
                            && point.quantity() == 5));
        }
    }

    @Test
    void repeatedFailuresRetryOnlyDurableSamplesAndLogOnceWhileAnotherGridKeepsRecording() throws Exception {
        StableKey grid = StableKey.random();
        StableKey healthy = StableKey.random();
        StableKey item = StableKey.random();
        AtomicBoolean unavailable = new AtomicBoolean(true);
        AtomicInteger attempts = new AtomicInteger();
        AtomicInteger warnings = new AtomicInteger();
        InMemoryStorageHistoryStore stored = new InMemoryStorageHistoryStore();
        IStorageHistoryStore failing = new IStorageHistoryStore() {

            @Override
            public @NotNull IStorageHistoryStore.ResourcePage resources(@NotNull StableKey grid, @Nullable Long after,
                @NotNull ResourceFilter filter, int limit) {
                return IStorageHistoryStore.ResourcePage.empty();
            }

            @Override
            public void append(@NotNull StableKey key, @NotNull Map<StableKey, ResourceDescriptor> descriptions,
                @NotNull List<StorageHistoryPoint> points) throws IOException {
                if (key.equals(grid)) {
                    attempts.incrementAndGet();
                    if (unavailable.get()) throw new IOException("Disk unavailable");
                }
                stored.append(key, descriptions, points);
            }

            @Override
            public @NotNull StorageHistory read(@NotNull StableKey key, @Nullable StableKey resource, long from,
                long until, int limit) {
                return stored.read(key, resource, from, until, limit);
            }
        };
        AbstractAppender appender = new AbstractAppender("history-recovery", null, null, true, Property.EMPTY_ARRAY) {

            @Override
            public void append(LogEvent event) {
                if (event.getLevel() == Level.WARN && event.getMessage()
                    .getFormattedMessage()
                    .contains(grid.toString())) warnings.incrementAndGet();
            }
        };
        Logger logger = (Logger) LogManager.getLogger("ae2webintegration");
        Level previousLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.WARN);
        try (StorageTrackingService service = new StorageTrackingService(failing, 100)) {
            service.open(grid, 1);
            service.open(healthy, 1);
            assertTrue(service.submit(grid, 1, stock(10, row(item, 5)), true, false, 0));
            awaitHealthySample(service, healthy, item, 10);
            assertFalse(
                service.history(grid, item, 0, 100)
                    .complete());
            assertEquals(1, attempts.get());
            assertEquals(1, warnings.get());

            assertTrue(service.submit(grid, 1, stock(20, row(item, 7)), false, false, 0));
            awaitHealthySample(service, healthy, item, 20);
            assertEquals(1, attempts.get(), "Viewer-only observations must not drive database retries");
            assertFalse(
                service.history(grid, item, 0, 100)
                    .complete());

            assertTrue(service.submit(grid, 1, stock(30, row(item, 9)), true, false, 0));
            awaitHealthySample(service, healthy, item, 30);
            assertEquals(2, attempts.get());
            assertEquals(1, warnings.get());
            assertFalse(
                service.history(grid, item, 0, 100)
                    .complete());

            unavailable.set(false);
            assertTrue(service.submit(grid, 1, stock(40, row(item, 11)), true, false, 0));
            awaitHealthySample(service, healthy, item, 40);
            assertEquals(3, attempts.get());
            assertTrue(
                service.history(grid, item, 41, 100)
                    .complete());
            assertEquals(
                Arrays.asList(10L, 40L),
                service.history(grid, item, 0, 100)
                    .points()
                    .stream()
                    .filter(point -> point.kind() == StorageHistoryPoint.Kind.GAP)
                    .map(StorageHistoryPoint::observedAt)
                    .collect(Collectors.toList()));

            unavailable.set(true);
            assertTrue(service.submit(grid, 1, stock(50, row(item, 12)), true, false, 0));
            awaitHealthySample(service, healthy, item, 50);
            assertEquals(4, attempts.get());
            assertEquals(2, warnings.get(), "A separate outage should produce a new warning");
            assertFalse(
                service.history(grid, item, 41, 100)
                    .complete());
        } finally {
            logger.removeAppender(appender);
            appender.stop();
            logger.setLevel(previousLevel);
        }
    }

    @Test
    @Tag(SQLITE)
    void recoveryRestatesAKnownZeroEvenWhenItsRecipeDisappearsAfterAnUncertainPositiveWrite() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        long start = System.currentTimeMillis() - 10000;
        try (SqliteStorageHistoryStore stored = store()) {
            WorldHistoryFixtures.register(stored, grid);
            StorageTrackingService service = new StorageTrackingService(failAfterCommit(stored, start + 1000), 100);
            service.open(grid, 1);
            assertTrue(service.submit(grid, 1, stock(start, row(item, 5)), true, false, 0));
            assertTrue(
                service.submit(grid, 1, stock(start + 500, new StorageObservation.Row(item, 0, true)), true, false, 0));
            assertTrue(service.submit(grid, 1, stock(start + 1000, row(item, 9)), true, false, 0));
            assertTrue(service.submit(grid, 1, stock(start + 3000), true, false, 0));
            service.close();

            StorageHistory recovered = service.history(grid, item, start + 3001, 100);
            assertEquals(0, baseline(recovered).quantity());
            assertEquals(start + 3000, baseline(recovered).observedAt());
        }
    }

    @Test
    @Tag(SQLITE)
    void recoveringTheDatabaseDoesNotCertifyIncompleteNativeStockOrFlow() throws Exception {
        StableKey grid = StableKey.random();
        StableKey healthy = StableKey.random();
        StableKey item = StableKey.random();
        long start = System.currentTimeMillis() - 10000;
        try (SqliteStorageHistoryStore stored = store()) {
            WorldHistoryFixtures.register(stored, grid);
            WorldHistoryFixtures.register(stored, healthy);
            try (StorageTrackingService service = new StorageTrackingService(
                failAfterCommit(stored, start + 1000),
                100)) {
                service.open(grid, 1);
                service.open(healthy, 1);
                assertTrue(service.submit(grid, 1, stock(start, row(item, 5)), true, true, start - 1000));
                assertTrue(service.submit(grid, 1, stock(start + 1000, row(item, 9)), true, false, 0));
                awaitHealthySample(service, healthy, item, start + 1500);
                service.invalidate(grid, 1);
                StorageObservation partial = new StorageObservation(
                    start + 2000,
                    false,
                    false,
                    true,
                    Collections.emptyList(),
                    Collections.singletonList(new StorageObservation.Flow(item, 7, 0, 1, 0)),
                    Collections.singletonMap(item, description(item)),
                    Collections.emptyList());
                assertTrue(service.submit(grid, 1, partial, true, true, start));
                assertTrue(service.submit(grid, 1, flow(start + 3000, item, 11, true), false, true, start + 2000));
                assertTrue(service.submit(grid, 1, stock(start + 4000, row(item, 9)), true, false, 0));
                service.close();

                StorageHistory history = service.history(grid, item, start + 2000, 100);
                assertFalse(history.complete());
                assertTrue(
                    history.points()
                        .stream()
                        .anyMatch(
                            point -> point.observedAt() == start + 2000 && point.kind() == StorageHistoryPoint.Kind.FLOW
                                && point.input() == 7));
                assertFalse(
                    history.points()
                        .stream()
                        .anyMatch(
                            point -> point.observedAt() == start + 2000
                                && (point.kind() == StorageHistoryPoint.Kind.OBSERVATION
                                    || point.kind() == FLOW_OBSERVATION)));
                assertTrue(
                    service.history(grid, item, start + 2001, 100)
                        .complete());
                StorageHistoryPoint restored = baseline(service.history(grid, item, start + 4001, 100));
                assertEquals(9, restored.quantity());
                assertEquals(start + 4000, restored.observedAt());
            }
        }
    }

    @Test
    void aFailedFirstFlowWriteRecoversWithoutStockOrReplayingTheLostInterval() throws Exception {
        StableKey grid = StableKey.random();
        StableKey item = StableKey.random();
        InMemoryStorageHistoryStore stored = new InMemoryStorageHistoryStore();
        StorageTrackingService service = new StorageTrackingService(failAt(stored, 10, false), 100);
        service.open(grid, 1);
        assertTrue(service.submit(grid, 1, flow(10, item, 7, true), false, true, 0));
        assertTrue(service.submit(grid, 1, flow(20, item, 11, true), false, true, 10));
        assertTrue(service.submit(grid, 1, flow(30, item, 13, true), false, true, 20));
        service.close();

        StorageHistory history = service.history(grid, item, 0, 100);
        assertFalse(history.complete());
        assertEquals(
            Arrays.asList(11L, 13L),
            history.points()
                .stream()
                .filter(point -> point.kind() == StorageHistoryPoint.Kind.FLOW)
                .map(StorageHistoryPoint::input)
                .collect(Collectors.toList()));
        assertFalse(
            history.points()
                .stream()
                .anyMatch(point -> point.kind() == StorageHistoryPoint.Kind.STOCK));
        assertTrue(
            service.history(grid, item, 21, 100)
                .complete());
    }

    @Test
    void aReadStartedDuringAnOutageCannotBeCertifiedByAnOverlappingRecovery() throws Exception {
        StableKey grid = StableKey.random();
        StableKey healthy = StableKey.random();
        StableKey item = StableKey.random();
        IStorageHistoryStore writes = failAt(new InMemoryStorageHistoryStore(), 10, false);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean pauseNextRead = new AtomicBoolean();
        IStorageHistoryStore blockedRead = new IStorageHistoryStore() {

            @Override
            public @NotNull IStorageHistoryStore.ResourcePage resources(@NotNull StableKey grid, @Nullable Long after,
                @NotNull ResourceFilter filter, int limit) {
                return IStorageHistoryStore.ResourcePage.empty();
            }

            @Override
            public void append(@NotNull StableKey key, @NotNull Map<StableKey, ResourceDescriptor> descriptions,
                @NotNull List<StorageHistoryPoint> points) throws IOException {
                writes.append(key, descriptions, points);
            }

            @Override
            public @NotNull StorageHistory read(@NotNull StableKey key, @Nullable StableKey resource, long from,
                long until, int limit) throws IOException {
                StorageHistory result = writes.read(key, resource, from, until, limit);
                if (key.equals(grid) && pauseNextRead.getAndSet(false)) {
                    entered.countDown();
                    try {
                        if (!release.await(5, SECONDS)) throw new IOException("Test reader did not resume");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread()
                            .interrupt();
                        throw new IOException(interrupted);
                    }
                }
                return result;
            }
        };
        ExecutorService reader = Executors.newSingleThreadExecutor();
        try (StorageTrackingService service = new StorageTrackingService(blockedRead, 100)) {
            service.open(grid, 1);
            service.open(healthy, 1);
            assertTrue(service.submit(grid, 1, stock(10, row(item, 5)), true, false, 0));
            awaitHealthySample(service, healthy, item, 20);
            assertFalse(
                service.history(grid, item, 21, 100)
                    .complete());
            pauseNextRead.set(true);
            Future<StorageHistory> oldRead = reader.submit(() -> service.history(grid, item, 21, 100));
            assertTrue(entered.await(5, SECONDS));
            assertTrue(service.submit(grid, 1, stock(30, row(item, 7)), true, false, 0));
            awaitHealthySample(service, healthy, item, 40);
            assertTrue(
                service.history(grid, item, 31, 100)
                    .complete());
            release.countDown();
            assertFalse(
                oldRead.get(5, SECONDS)
                    .complete(),
                "Recovery cannot certify data captured by a read during the outage");
        } finally {
            release.countDown();
            reader.shutdownNow();
        }
    }

    private SqliteStorageHistoryStore store() {
        return WorldHistoryFixtures
            .create(directory.resolve("database/history"), new ConfigSettings.Range(1, 365, 7), 1000);
    }

    private static IStorageHistoryStore failAfterCommit(IStorageHistoryStore stored, long at) {
        return failAt(stored, at, true);
    }

    private static IStorageHistoryStore failAt(IStorageHistoryStore stored, long at, boolean commitBeforeFailure) {
        // The test owns the delegate, allowing reads after the service has drained and closed its wrapper.
        return new IStorageHistoryStore() {

            @Override
            public @NotNull IStorageHistoryStore.ResourcePage resources(@NotNull StableKey grid, @Nullable Long after,
                @NotNull ResourceFilter filter, int limit) {
                return IStorageHistoryStore.ResourcePage.empty();
            }

            @Override
            public void append(@NotNull StableKey grid, @NotNull Map<StableKey, ResourceDescriptor> descriptions,
                @NotNull List<StorageHistoryPoint> points) throws IOException {
                boolean failed = points.get(points.size() - 1)
                    .observedAt() == at;
                if (failed && !commitBeforeFailure) throw new IOException("Append rejected");
                stored.append(grid, descriptions, points);
                if (failed) throw new IOException("Uncertain commit");
            }

            @Override
            public @NotNull StorageHistory read(@NotNull StableKey grid, @Nullable StableKey item, long from,
                long until, int limit) throws IOException {
                return stored.read(grid, item, from, until, limit);
            }
        };
    }

    private static StorageHistoryPoint baseline(StorageHistory history) {
        assertTrue(history.complete());
        assertNotNull(history.baseline());
        return history.baseline();
    }

    private static void awaitHealthySample(StorageTrackingService service, StableKey grid, StableKey item, long at)
        throws Exception {
        assertTrue(service.submit(grid, 1, stock(at, row(item, at)), true, false, 0));
        long deadline = System.nanoTime() + SECONDS.toNanos(5);
        while (service.history(grid, item, at, 100)
            .points()
            .isEmpty() && System.nanoTime() < deadline) Thread.sleep(1);
        assertFalse(
            service.history(grid, item, at, 100)
                .points()
                .isEmpty(),
            "Healthy grid did not progress");
    }

    private static StorageObservation stock(long at, StorageObservation.Row... rows) {
        Map<StableKey, ResourceDescriptor> descriptions = Arrays.stream(rows)
            .collect(Collectors.toMap(StorageObservation.Row::itemKey, row -> description(row.itemKey())));
        return new StorageObservation(
            at,
            true,
            true,
            Arrays.asList(rows),
            Collections.emptyList(),
            descriptions,
            Collections.emptyList());
    }

    private static StorageObservation.Row row(StableKey key, long quantity) {
        return new StorageObservation.Row(key, quantity, false);
    }

    private static StorageObservation flow(long at, StableKey key, long input, boolean complete) {
        return withFlow(
            new StorageObservation(
                at,
                false,
                complete,
                false,
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.singletonMap(key, description(key)),
                Collections.emptyList()),
            key,
            input,
            complete);
    }

    private static StorageObservation withFlow(StorageObservation observation, StableKey key, long input,
        boolean complete) {
        return new StorageObservation(
            observation.observedAt(),
            observation.full(),
            complete,
            observation.stockObserved(),
            observation.rows(),
            Collections.singletonList(new StorageObservation.Flow(key, input, 0, 1, 0)),
            observation.descriptions(),
            observation.unkeyed());
    }

    private static ResourceDescriptor description(StableKey key) {
        return new ResourceDescriptor("test", "item", 0, 0, "Item", ResourceType.ITEM, key, null);
    }
}
