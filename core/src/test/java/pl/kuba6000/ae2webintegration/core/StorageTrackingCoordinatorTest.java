package pl.kuba6000.ae2webintegration.core;

import static java.net.HttpURLConnection.HTTP_OK;
import static java.util.concurrent.TimeUnit.DAYS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static pl.kuba6000.ae2webintegration.core.CompatibilityTags.SQLITE;
import static pl.kuba6000.ae2webintegration.core.CoreEngine.GRID_IDENTITIES;
import static pl.kuba6000.ae2webintegration.core.api.AEApi.AEControllerState.CONTROLLER_ONLINE;
import static pl.kuba6000.ae2webintegration.core.tracking.storage.StorageHistoryPoint.Kind.FLOW_OBSERVATION;
import static pl.kuba6000.ae2webintegration.core.tracking.storage.StorageTrackingTestFixtures.awaitHistory;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import pl.kuba6000.ae2webintegration.core.api.AEApi.AEControllerState;
import pl.kuba6000.ae2webintegration.core.api.DimensionalCoords;
import pl.kuba6000.ae2webintegration.core.auth.AuthSession;
import pl.kuba6000.ae2webintegration.core.config.Config;
import pl.kuba6000.ae2webintegration.core.config.ConfigSettings;
import pl.kuba6000.ae2webintegration.core.grid.GridDeviceKey;
import pl.kuba6000.ae2webintegration.core.grid.GridNodeDescriptor;
import pl.kuba6000.ae2webintegration.core.grid.GridPersistentData;
import pl.kuba6000.ae2webintegration.core.grid.GridSettingsData;
import pl.kuba6000.ae2webintegration.core.grid.GridSide;
import pl.kuba6000.ae2webintegration.core.http.endpoint.grid.GetItems;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEActionSource;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGridNode;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEKey;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEMeInventoryItem;
import pl.kuba6000.ae2webintegration.core.interfaces.IStackList;
import pl.kuba6000.ae2webintegration.core.interfaces.service.IAECraftingGrid;
import pl.kuba6000.ae2webintegration.core.interfaces.service.IAEPathingGrid;
import pl.kuba6000.ae2webintegration.core.interfaces.service.IAEStorageGrid;
import pl.kuba6000.ae2webintegration.core.live.LiveHub;
import pl.kuba6000.ae2webintegration.core.terminal.StorageTopic;
import pl.kuba6000.ae2webintegration.core.terminal.TerminalRegistry;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceDescriptor;
import pl.kuba6000.ae2webintegration.core.tracking.StockObservationListener;
import pl.kuba6000.ae2webintegration.core.tracking.StockObservationListener.Interest;
import pl.kuba6000.ae2webintegration.core.tracking.StorageTrackingCoordinator;
import pl.kuba6000.ae2webintegration.core.tracking.storage.DeviceFlows;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore;
import pl.kuba6000.ae2webintegration.core.tracking.storage.InMemoryStorageHistoryStore;
import pl.kuba6000.ae2webintegration.core.tracking.storage.RecentResourceActivity;
import pl.kuba6000.ae2webintegration.core.tracking.storage.SqliteStorageHistoryStore;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageCapture;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageHistory;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageHistoryPoint;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageObservation;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageSnapshot;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageTrackingService;

class StorageTrackingCoordinatorTest extends GridTestScope {

    private ConfigSettings previousConfig;

    @Override
    @BeforeEach
    void initializeGridSave() throws IOException {
        previousConfig = Config.INSTANCE;
        ConfigSettings configured = new ConfigSettings();
        // Short simulated intervals exercise scheduling independently of administrator defaults.
        configured.resourceHistory.stockSampleIntervalSeconds.min = 1;
        configured.resourceHistory.stockSampleIntervalSeconds.max = 7200;
        configured.resourceHistory.flowFlushIntervalSeconds.min = 1;
        Config.INSTANCE = configured;
        super.initializeGridSave();
    }

    @Override
    @AfterEach
    void clearGridSave() {
        super.clearGridSave();
        Config.INSTANCE = previousConfig;
    }

    @Test
    void readingAnActiveSnapshotDoesNotProlongLiveObservation() {
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(
            710092,
            new ItemIdentityRequestTest.Resource("once-iron", 20, false));
        TestGridFixtures.resolvedKey(grid);
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking())) {
            coordinator.prepareForViewer(grid, 1000);
            assertNotNull(coordinator.activeSnapshot(grid, 9000));
            coordinator.tick(TestGridFixtures.ae(grid), 12000);
            assertNull(grid.web$getStorageCapture(), "A plain read must not renew the original viewer lease");
        }
    }

    @Test
    void liveSettingsChangeViewerCadenceWithoutReplacingCapture() {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("reload-iron", 20, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710091, iron);
        TestGridFixtures.resolvedKey(grid);
        ConfigSettings.ResourceTracking settings = new ConfigSettings.ResourceTracking();
        settings.activeIntervalMillis = 1000;
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                settings)) {
            coordinator.prepareForViewer(grid, 1000);
            StorageSnapshot initial = coordinator.activeSnapshot(grid, 1000);
            assertNotNull(initial);
            assertEquals(
                20,
                initial.rows()
                    .get(0)
                    .quantity());
            StorageCapture capture = grid.web$getStorageCapture();
            assertNotNull(capture);
            grid.rows.set(0, new ItemIdentityRequestTest.Resource("reload-iron", 25, false));
            capture.markChanged(iron);
            ConfigSettings.ResourceTracking updated = new ConfigSettings.ResourceTracking();
            updated.activeIntervalMillis = 50;
            coordinator.applySettings(updated, 1000);
            StorageSnapshot beforeDue = coordinator.activeSnapshot(grid, 1049);
            assertNotNull(beforeDue);
            assertEquals(
                20,
                beforeDue.rows()
                    .get(0)
                    .quantity());
            StorageSnapshot afterDue = coordinator.activeSnapshot(grid, 1050);
            assertNotNull(afterDue);
            assertEquals(
                25,
                afterDue.rows()
                    .get(0)
                    .quantity());
            assertSame(capture, grid.web$getStorageCapture());
        }
    }

    @Test
    void failedEnumerationRetainsCaptureAndObservationsUntilACompleteReconciliation() throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("enumeration-iron", 20, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710041, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GridPersistentData data = GRID_IDENTITIES.getPersistentData(key);
        assertNotNull(data);
        GridSettingsData policy = data.getSettings();
        policy.setStorageTracked(true);
        policy.setStockSampleIntervalSeconds(1);
        AtomicInteger enumerations = new AtomicInteger();
        AtomicBoolean failEnumeration = new AtomicBoolean(true);
        TestGridFixtures.TestAE unreliable = new TestGridFixtures.TestAE() {

            @Override
            public Iterable<IAEGrid> web$getGrids() {
                enumerations.incrementAndGet();
                if (!failEnumeration.get()) return Collections.emptyList();
                return () -> new Iterator<IAEGrid>() {

                    private boolean first = true;

                    public boolean hasNext() {
                        if (!first) throw new IllegalStateException("Native enumeration interrupted");
                        return true;
                    }

                    public IAEGrid next() {
                        first = false;
                        return grid;
                    }
                };
            }
        };
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking())) {
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            awaitStock(service, key, iron.web$getKey(), 1000, 20);
            StorageCapture capture = grid.web$getStorageCapture();
            assertNotNull(capture);
            grid.rows.set(0, new ItemIdentityRequestTest.Resource("enumeration-iron", 25, false));
            capture.markChanged(iron);
            assertDoesNotThrow(() -> coordinator.tick(unreliable, 2000));
            assertSame(capture, grid.web$getStorageCapture());
            awaitStock(service, key, iron.web$getKey(), 2000, 25);
            coordinator.tick(unreliable, 3000);
            assertEquals(1, enumerations.get(), "A failed enumeration must back off without stopping observations");
            failEnumeration.set(false);
            coordinator.tick(unreliable, 34000);
            assertNull(grid.web$getStorageCapture());
            assertFalse(
                service.history(key, iron.web$getKey(), 0, 100)
                    .points()
                    .isEmpty(),
                "Reconciliation retirement must preserve recorded history");
        }
    }

    @Test
    void failedEligibilityPreservesItsBindingWhileHealthyAndRetiredGridsProgress() throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("eligibility-iron", 20, false);
        FaultGrid failing = new FaultGrid(710051, iron);
        ItemIdentityRequestTest.Grid healthy = new ItemIdentityRequestTest.Grid(710052, iron);
        ItemIdentityRequestTest.Grid retired = new ItemIdentityRequestTest.Grid(710053, iron);
        StableKey failingKey = trackStock(failing);
        StableKey healthyKey = trackStock(healthy);
        StableKey retiredKey = trackStock(retired);
        TerminalRegistry terminals = new TerminalRegistry(new LiveHub());
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking(),
                terminals)) {
            coordinator.prepareForViewer(failing, 1000);
            coordinator.prepareForViewer(healthy, 1000);
            coordinator.prepareForViewer(retired, 1000);
            awaitStock(service, failingKey, iron.web$getKey(), 1000, 20);
            awaitStock(service, healthyKey, iron.web$getKey(), 1000, 20);
            awaitStock(service, retiredKey, iron.web$getKey(), 1000, 20);
            StorageCapture capture = failing.capture;
            failing.failEligibility = true;
            healthy.rows.set(0, new ItemIdentityRequestTest.Resource("eligibility-iron", 25, false));
            StorageCapture healthyCapture = healthy.web$getStorageCapture();
            assertNotNull(healthyCapture);
            healthyCapture.markChanged(iron);
            assertDoesNotThrow(() -> coordinator.tick(TestGridFixtures.ae(failing, healthy), 2000));
            assertSame(capture, failing.capture);
            assertNull(terminals.snapshot(failingKey), "A failed eligibility check invalidates the live baseline");
            assertNull(terminals.snapshot(retiredKey));
            assertNull(retired.web$getStorageCapture());
            awaitStock(service, healthyKey, iron.web$getKey(), 2000, 25);
            int attempts = failing.eligibilityReads;
            coordinator.tick(TestGridFixtures.ae(failing, healthy), 3000);
            assertEquals(attempts, failing.eligibilityReads, "Failed eligibility must honor the binding retry delay");
            failing.failEligibility = false;
            coordinator.prepareForViewer(failing, 34000);
            assertSame(capture, failing.capture);
            StorageHistory recovered = awaitStock(service, failingKey, iron.web$getKey(), 34000, 20);
            assertTrue(
                recovered.points()
                    .stream()
                    .anyMatch(point -> point.observedAt() == 34000 && point.kind() == StorageHistoryPoint.Kind.GAP),
                "Retry must record the native observation loss before a fresh stock baseline");
            assertNotNull(terminals.snapshot(failingKey));
        }
    }

    @Test
    void enumerationBackoffStillRenewsViewerDemandBeyondTheCaptureLease() throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("discovery-viewer", 10, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710054, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        TerminalRegistry terminals = new TerminalRegistry(new LiveHub());
        AtomicInteger enumerations = new AtomicInteger();
        TestGridFixtures.TestAE failing = new TestGridFixtures.TestAE() {

            @Override
            public Iterable<IAEGrid> web$getGrids() {
                enumerations.incrementAndGet();
                throw new IllegalStateException("Native enumeration unavailable");
            }
        };
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking(),
                terminals)) {
            coordinator.prepareForViewer(grid, 1000);
            AuthSession login = new AuthSession(WebPrincipal.admin(), Long.MAX_VALUE);
            TerminalRegistry.Bootstrap initial = terminals.reserve(key, login, false, null, null, 1000);
            assertNotNull(initial);
            coordinator.tick(failing, 2000);
            assertNotNull(terminals.reserve(key, login, false, null, initial.subscription(), 9000));
            grid.rows.set(0, new ItemIdentityRequestTest.Resource("discovery-viewer", 25, false));
            StorageCapture capture = grid.web$getStorageCapture();
            assertNotNull(capture);
            capture.markChanged(iron);
            coordinator.tick(failing, 13000);
            StorageSnapshot snapshot = terminals.snapshot(key);
            assertNotNull(snapshot);
            assertEquals(
                25,
                snapshot.rows()
                    .get(0)
                    .quantity());
            assertEquals(1, enumerations.get(), "Viewer renewal must not bypass native discovery backoff");
            service.close();
            assertTrue(
                service.history(key, null, 0, 100)
                    .points()
                    .isEmpty(),
                "Viewer demand must not enable history tracking");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "access", "before", "after" })
    void failedAttachmentStaysPendingAndRetriesTheCompleteNativeInstallation(String failurePoint) throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("attachment-iron", 20, false);
        FaultGrid failing = new FaultGrid(710055, iron);
        ItemIdentityRequestTest.Grid healthy = new ItemIdentityRequestTest.Grid(710056, iron);
        StableKey failingKey = trackStock(failing);
        StableKey healthyKey = trackStock(healthy);
        GridPersistentData data = GRID_IDENTITIES.getPersistentData(failingKey);
        assertNotNull(data);
        GridSettingsData policy = data.getSettings();
        policy.setFlowTracked(true);
        policy.setFlowFlushIntervalSeconds(1);
        failing.attachmentFailure = failurePoint;
        TerminalRegistry terminals = new TerminalRegistry(new LiveHub());
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking(),
                terminals)) {
            assertDoesNotThrow(() -> coordinator.tick(TestGridFixtures.ae(failing, healthy), 1000));
            assertTrue(
                service.history(failingKey, null, 0, 100)
                    .points()
                    .isEmpty());
            assertNull(terminals.snapshot(failingKey));
            assertNull(failing.hookCapture);
            awaitStock(service, healthyKey, iron.web$getKey(), 1000, 20);
            StorageCapture partial = failing.capture;
            if (partial != null) partial.recordFlow(iron, 7, 2);
            int accesses = failing.storageAccesses;
            assertThrows(IllegalStateException.class, () -> coordinator.prepareForViewer(failing, 2000));
            coordinator.tick(TestGridFixtures.ae(failing, healthy), 3000);
            assertEquals(accesses, failing.storageAccesses, "An incomplete installation must respect retry backoff");
            assertTrue(
                service.history(failingKey, null, 0, 100)
                    .points()
                    .isEmpty());
            assertNull(terminals.snapshot(failingKey));
            failing.attachmentFailure = null;
            coordinator.tick(TestGridFixtures.ae(failing, healthy), 34000);
            coordinator.tick(TestGridFixtures.ae(failing, healthy), 34001);
            StorageHistory recovered = awaitStock(service, failingKey, iron.web$getKey(), 34000, 20);
            assertNotNull(failing.capture);
            assertSame(failing.capture, failing.hookCapture);
            if (partial != null) assertSame(partial, failing.capture);
            assertFalse(recovered.complete(), "Partial native installation must leave an honest coverage gap");
            assertTrue(
                recovered.points()
                    .stream()
                    .noneMatch(point -> point.kind() == FLOW_OBSERVATION),
                "The interval spanning incomplete installation cannot claim complete flow coverage");
            if (partial != null) assertTrue(
                service.history(failingKey, iron.web$getKey(), 0, 100)
                    .points()
                    .stream()
                    .anyMatch(point -> point.input() == 7 && point.output() == 2));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "access", "getter", "before", "after" })
    void nativeDetachFailureStillRetiresOwnedViewsWorkersAndOtherGrids(String failurePoint) throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("detach-iron", 20, false);
        FaultGrid failing = new FaultGrid(710057, iron);
        FaultGrid healthy = new FaultGrid(710058, iron);
        StableKey failingKey = trackStock(failing);
        StableKey healthyKey = trackStock(healthy);
        TerminalRegistry terminals = new TerminalRegistry(new LiveHub());
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking(),
                terminals)) {
            coordinator.prepareForViewer(failing, 1000);
            coordinator.prepareForViewer(healthy, 1000);
            awaitStock(service, failingKey, iron.web$getKey(), 1000, 20);
            awaitStock(service, healthyKey, iron.web$getKey(), 1000, 20);
            awaitRecent(terminals, failingKey, 1000);
            awaitRecent(terminals, healthyKey, 1000);
            assertNotNull(coordinator.recent(failingKey));
            failing.detachFailure = failurePoint;
            assertDoesNotThrow(() -> coordinator.tick(TestGridFixtures.ae(), 2000));
            assertNull(terminals.snapshot(failingKey));
            assertNull(terminals.snapshot(healthyKey));
            assertNull(coordinator.recent(failingKey));
            assertNull(coordinator.recent(healthyKey));
            assertNull(healthy.capture);
            assertNull(healthy.hookCapture);
            assertFalse(
                service.history(failingKey, null, 0, 100)
                    .points()
                    .isEmpty());
            assertFalse(
                service.history(healthyKey, null, 0, 100)
                    .points()
                    .isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void onlyLiveViewersNeedPerTransferStockChanges(boolean history) {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("sample-iron", 20, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710111, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GridPersistentData data = GRID_IDENTITIES.getPersistentData(key);
        assertNotNull(data);
        data.getSettings()
            .setStorageTracked(history);
        AtomicInteger admissions = new AtomicInteger();
        ItemIdentityRequestTest.Resource transientItem = new ItemIdentityRequestTest.Resource(
            "transient-" + history,
            1,
            false) {

            @Override
            public @NotNull IAEKey web$copyIdentity() {
                admissions.incrementAndGet();
                return super.web$copyIdentity();
            }
        };
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking())) {
            if (!history) {
                RecordingStockListener listener = new RecordingStockListener();
                listener.interest = Interest.PERIODIC;
                coordinator.addStockListener(listener);
            }
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            StorageCapture capture = grid.web$getStorageCapture();
            assertNotNull(capture);
            capture.markChanged(transientItem);
            capture.recordFlow(transientItem, 1, 0);
            capture.beginAbsoluteChanges();
            capture.absoluteChanged(transientItem, 1);
            capture.endAbsoluteChanges(true);
            assertEquals(0, admissions.get(), "Full samples do not consume per-transfer changes");
            assertNotNull(AE2Controller.itemIdentities.resolve(iron.web$getKey()));

            coordinator.prepareForViewer(grid, 2000);
            capture.markChanged(transientItem);
            assertTrue(admissions.get() > 0);
            coordinator.tick(TestGridFixtures.ae(grid), 13000);
            admissions.set(0);
            grid.rows.set(0, new ItemIdentityRequestTest.Resource("sample-iron", 30, false));
            capture.markChanged(transientItem);
            assertEquals(0, admissions.get(), "The viewer lease expired");
            coordinator.prepareForViewer(grid, 14000);
            StorageSnapshot reopened = coordinator.activeSnapshot(grid, 14000);
            assertNotNull(reopened);
            assertEquals(
                30,
                reopened.rows()
                    .get(0)
                    .quantity());
        }
    }

    @Test
    void listenerReceivesFullReadsAtTheGridIntervalWithoutHistoryOrTerminalActivation() throws IOException {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("periodic-iron", 20, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710101, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GRID_IDENTITIES.getPersistentData(key)
            .getSettings()
            .setStockSampleIntervalSeconds(2);
        RecordingStockListener listener = new RecordingStockListener();
        TerminalRegistry terminals = new TerminalRegistry(new LiveHub());
        InMemoryStorageHistoryStore history = new InMemoryStorageHistoryStore();
        try (StorageTrackingService service = new StorageTrackingService(history, 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking(),
                terminals)) {
            coordinator.addStockListener(listener);
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            assertTrue(listener.observations.isEmpty(), "An untracked grid without demand is never read");
            assertNull(grid.web$getStorageCapture());

            listener.interest = Interest.PERIODIC;
            coordinator.tick(TestGridFixtures.ae(grid), 2000);
            assertEquals(1, listener.observations.size());
            StorageObservation first = listener.observations.get(0);
            assertEquals(key, listener.grids.get(0));
            assertTrue(first.full());
            assertEquals(2000, first.observedAt());
            assertEquals(
                20,
                first.rows()
                    .stream()
                    .filter(
                        row -> row.itemKey()
                            .equals(iron.web$getKey()))
                    .findFirst()
                    .orElseThrow(AssertionError::new)
                    .quantity());
            coordinator.tick(TestGridFixtures.ae(grid), 3000);
            assertEquals(1, listener.observations.size(), "The next read waits for the stock sample interval");
            coordinator.tick(TestGridFixtures.ae(grid), 4000);
            assertEquals(2, listener.observations.size());
            assertEquals(2, grid.storageReads);
            assertTrue(
                terminals.viewedGrids(4000)
                    .isEmpty(),
                "Sampling never activates the terminal view");

            listener.interest = Interest.NONE;
            coordinator.tick(TestGridFixtures.ae(grid), 5000);
            assertNull(grid.web$getStorageCapture(), "Releasing the last need detaches the capture");
            assertEquals(2, listener.observations.size());
        }
        // Closing the service drains pending writes before we check for an empty history.
        assertTrue(
            history.read(key, null, 0, 100)
                .points()
                .isEmpty(),
            "Sampling alone must not persist stock samples");
    }

    @Test
    void stockTrackingFeedsTheListenerFromItsOwnSamplesWithoutExtraReads() throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("listener-iron", 20, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710102, iron);
        StableKey key = trackStock(grid);
        RecordingStockListener listener = new RecordingStockListener();
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking())) {
            coordinator.addStockListener(listener);
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            coordinator.tick(TestGridFixtures.ae(grid), 2000);
            assertEquals(2, listener.observations.size());
            assertEquals(2, grid.storageReads, "The listener rides on the tracker's samples");
            awaitStock(service, key, iron.web$getKey(), 1000, 20);
        }
    }

    @Test
    void requestedStockReadDeliversOneExtraObservationWithoutHistory() throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("request-iron", 20, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710103, iron);
        StableKey key = trackStock(grid);
        RecordingStockListener listener = new RecordingStockListener();
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking())) {
            coordinator.addStockListener(listener);
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            grid.rows.set(0, new ItemIdentityRequestTest.Resource("request-iron", 25, false));
            listener.interest = Interest.REFRESH;
            coordinator.tick(TestGridFixtures.ae(grid), 1200);
            assertEquals(2, listener.observations.size());
            assertEquals(
                25,
                listener.observations.get(1)
                    .rows()
                    .get(0)
                    .quantity());
            coordinator.tick(TestGridFixtures.ae(grid), 1400);
            assertEquals(2, listener.observations.size(), "A request is satisfied once");
            listener.interest = Interest.REFRESH;
            coordinator.prepareForViewer(grid, 1500);
            assertEquals(3, listener.observations.size(), "A viewer can supply a throttled refresh");
            assertEquals(Interest.PERIODIC, listener.interest);
            coordinator.tick(TestGridFixtures.ae(grid), 2000);
            StorageHistory history = awaitStock(service, key, iron.web$getKey(), 0, 25);
            assertTrue(
                history.points()
                    .stream()
                    .filter(point -> point.kind() == StorageHistoryPoint.Kind.STOCK && point.quantity() == 25)
                    .allMatch(point -> point.observedAt() == 2000),
                "Only the scheduled sample is written to history");
            assertEquals(4, grid.storageReads);
        }
    }

    @Test
    void extraReadsOfOneGridCoalesceAndAreSpacedInsteadOfRefused() {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("spacing-iron", 20, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710108, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GRID_IDENTITIES.getPersistentData(key)
            .getSettings()
            .setStockSampleIntervalSeconds(600);
        RecordingStockListener listener = new RecordingStockListener();
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking())) {
            coordinator.addStockListener(listener);
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            listener.interest = Interest.PERIODIC;
            coordinator.tick(TestGridFixtures.ae(grid), 2000);
            assertEquals(1, listener.observations.size(), "The scheduled sample");

            listener.interest = Interest.REFRESH;
            coordinator.tick(TestGridFixtures.ae(grid), 3000);
            assertEquals(2, listener.observations.size(), "The first extra read is not delayed");

            RecordingStockListener second = new RecordingStockListener();
            coordinator.addStockListener(second);
            second.interest = Interest.REFRESH;
            coordinator.tick(TestGridFixtures.ae(grid), 4000);
            coordinator.tick(TestGridFixtures.ae(grid), 32_999);
            assertEquals(2, listener.observations.size(), "Further requests wait for the minimum interval");
            coordinator.tick(TestGridFixtures.ae(grid), 33_000);
            assertEquals(3, listener.observations.size());
            assertEquals(1, second.observations.size());
            assertSame(listener.observations.get(2), second.observations.get(0));
            coordinator.removeStockListener(second);
            coordinator.tick(TestGridFixtures.ae(grid), 34_000);
            coordinator.tick(TestGridFixtures.ae(grid), 70_000);
            assertEquals(3, listener.observations.size(), "A satisfied request is not taken again");
            listener.interest = Interest.REFRESH;
            coordinator.tick(TestGridFixtures.ae(grid), 71_000);
            assertEquals(4, grid.storageReads);
            assertEquals(1, second.observations.size(), "The removed listener receives no more samples");
        }
    }

    @Test
    void aScheduledSampleSatisfiesADeferredRequestAndDoesNotCountAsAnExtraRead() throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("deferred-iron", 20, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710109, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GridPersistentData data = GRID_IDENTITIES.getPersistentData(key);
        assertNotNull(data);
        GridSettingsData settings = data.getSettings();
        settings.setStockSampleIntervalSeconds(60);
        RecordingStockListener listener = new RecordingStockListener();
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking())) {
            coordinator.addStockListener(listener);
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            listener.interest = Interest.PERIODIC;
            coordinator.tick(TestGridFixtures.ae(grid), 2000);
            assertEquals(1, listener.observations.size(), "Scheduled; the next one is due at 62000");

            listener.interest = Interest.REFRESH;
            coordinator.tick(TestGridFixtures.ae(grid), 50_000);
            assertEquals(2, listener.observations.size(), "An extra read at 50000");
            listener.interest = Interest.REFRESH;
            settings.setStorageTracked(true);
            coordinator.tick(TestGridFixtures.ae(grid), 51_000);
            assertEquals(2, listener.observations.size(), "Deferred until 80000");
            coordinator.tick(TestGridFixtures.ae(grid), 62_000);
            assertEquals(3, listener.observations.size(), "The scheduled sample arrives first");
            awaitStock(service, key, iron.web$getKey(), 62_000, 20);
            coordinator.tick(TestGridFixtures.ae(grid), 80_000);
            assertEquals(3, listener.observations.size(), "It satisfied the request");

            listener.interest = Interest.REFRESH;
            coordinator.tick(TestGridFixtures.ae(grid), 82_000);
            assertEquals(
                4,
                listener.observations.size(),
                "Only the extra read at 50000 counted, not the scheduled one at 62000");
            assertEquals(4, grid.storageReads);
        }
    }

    @Test
    void aGridThatBootsBrieflyKeepsItsSampleScheduleInsteadOfSamplingAgain() {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("flap-iron", 20, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710110, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GRID_IDENTITIES.getPersistentData(key)
            .getSettings()
            .setStockSampleIntervalSeconds(600);
        RecordingStockListener listener = new RecordingStockListener();
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking())) {
            coordinator.addStockListener(listener);
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            listener.interest = Interest.PERIODIC;
            coordinator.tick(TestGridFixtures.ae(grid), 2000);
            assertEquals(1, listener.observations.size());

            for (int flap = 0; flap < 3; flap++) {
                grid.controllerState(AEControllerState.NO_CONTROLLER);
                coordinator.tick(TestGridFixtures.ae(grid), 3000 + flap * 2000L);
                grid.controllerState(AEControllerState.CONTROLLER_ONLINE);
                coordinator.tick(TestGridFixtures.ae(grid), 4000 + flap * 2000L);
            }
            assertEquals(1, listener.observations.size(), "A boot of the same network is no reason to read it again");
            assertEquals(1, grid.storageReads);
            coordinator.tick(TestGridFixtures.ae(grid), 601_000);
            assertEquals(1, listener.observations.size());
            coordinator.tick(TestGridFixtures.ae(grid), 602_000);
            assertEquals(2, listener.observations.size(), "The schedule of the earlier sample still holds");
        }
    }

    @Test
    void aStockTrackedGridThatBootsBrieflyKeepsItsScheduleAndItsHistory() throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("flap-tracked", 20, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710111, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GridSettingsData settings = GRID_IDENTITIES.getPersistentData(key)
            .getSettings();
        settings.setStorageTracked(true);
        settings.setStockSampleIntervalSeconds(60);
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking())) {
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            assertEquals(1, grid.storageReads);
            grid.controllerState(AEControllerState.NO_CONTROLLER);
            coordinator.tick(TestGridFixtures.ae(grid), 2000);
            grid.controllerState(AEControllerState.CONTROLLER_ONLINE);
            coordinator.tick(TestGridFixtures.ae(grid), 3000);
            coordinator.tick(TestGridFixtures.ae(grid), 60_000);
            assertEquals(1, grid.storageReads, "No sample until the one scheduled before the boot");
            coordinator.tick(TestGridFixtures.ae(grid), 61_000);
            assertEquals(2, grid.storageReads);
            awaitStock(service, key, iron.web$getKey(), 61_000, 20);
            assertEquals(
                2,
                service.history(key, null, 0, 100)
                    .points()
                    .stream()
                    .filter(point -> point.kind() == StorageHistoryPoint.Kind.STOCK)
                    .count(),
                "The history holds exactly the two scheduled samples");
        }
    }

    @Test
    void aDeferredReadRequestSurvivesTheBootOfItsGridAndIsServedWhenTheSpacingPassed() {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("flap-request", 20, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710114, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GRID_IDENTITIES.getPersistentData(key)
            .getSettings()
            .setStockSampleIntervalSeconds(600);
        RecordingStockListener listener = new RecordingStockListener();
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking())) {
            coordinator.addStockListener(listener);
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            listener.interest = Interest.PERIODIC;
            coordinator.tick(TestGridFixtures.ae(grid), 2000);
            listener.interest = Interest.REFRESH;
            coordinator.tick(TestGridFixtures.ae(grid), 3000);
            assertEquals(2, listener.observations.size(), "The extra read at 3000");

            listener.interest = Interest.REFRESH;
            coordinator.tick(TestGridFixtures.ae(grid), 4000);
            grid.controllerState(AEControllerState.NO_CONTROLLER);
            coordinator.tick(TestGridFixtures.ae(grid), 5000);
            grid.controllerState(AEControllerState.CONTROLLER_ONLINE);
            coordinator.tick(TestGridFixtures.ae(grid), 6000);
            coordinator.tick(TestGridFixtures.ae(grid), 32_999);
            assertEquals(2, listener.observations.size(), "Still inside the spacing");
            coordinator.tick(TestGridFixtures.ae(grid), 33_000);
            assertEquals(3, listener.observations.size(), "The request outlived the boot");
        }
    }

    @Test
    void aBootThatOutlastsTheIntervalOrAReplacedGridSamplesAtOnce() {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("flap-late", 20, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710112, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GridSettingsData settings = GRID_IDENTITIES.getPersistentData(key)
            .getSettings();
        settings.setStorageTracked(true);
        settings.setStockSampleIntervalSeconds(60);
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking())) {
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            grid.controllerState(AEControllerState.NO_CONTROLLER);
            coordinator.tick(TestGridFixtures.ae(grid), 2000);
            grid.controllerState(AEControllerState.CONTROLLER_ONLINE);
            coordinator.tick(TestGridFixtures.ae(grid), 100_000);
            assertEquals(2, grid.storageReads, "The sample due during the outage is taken when the network is back");

            RecordingStockListener listener = new RecordingStockListener();
            coordinator.addStockListener(listener);
            listener.interest = Interest.REFRESH;
            coordinator.tick(TestGridFixtures.ae(grid), 100_500);
            assertEquals(3, grid.storageReads);
            ItemIdentityRequestTest.Grid replacement = new ItemIdentityRequestTest.Grid(710112, iron);
            GRID_IDENTITIES.controllerValidated(replacement);
            assertEquals(key, GRID_IDENTITIES.getKey(replacement));
            coordinator.tick(TestGridFixtures.ae(replacement), 101_000);
            assertEquals(1, replacement.storageReads, "Another native network is read at once");
            listener.interest = Interest.REFRESH;
            coordinator.tick(TestGridFixtures.ae(replacement), 130_499);
            assertEquals(1, replacement.storageReads, "The extra-read budget belongs to the stable key");
            coordinator.tick(TestGridFixtures.ae(replacement), 130_500);
            assertEquals(2, replacement.storageReads);
        }
    }

    @Test
    void anExtraReadThatIsInvalidatedStillCountsForTheSpacing() {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("spacing-epoch", 20, false);
        FaultGrid grid = new FaultGrid(710113, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GRID_IDENTITIES.getPersistentData(key)
            .getSettings()
            .setStockSampleIntervalSeconds(600);
        RecordingStockListener listener = new RecordingStockListener();
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking())) {
            coordinator.addStockListener(listener);
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            listener.interest = Interest.PERIODIC;
            coordinator.tick(TestGridFixtures.ae(grid), 2000);
            assertEquals(1, listener.observations.size());
            int reads = grid.contents.storageReads;

            listener.interest = Interest.REFRESH;
            grid.onStorageRead = () -> grid.capture.invalidateTerminal();
            coordinator.tick(TestGridFixtures.ae(grid), 3000);
            assertEquals(reads + 1, grid.contents.storageReads, "The extra read was attempted");
            assertEquals(1, listener.observations.size(), "A read across a topology change is not a baseline");
            coordinator.tick(TestGridFixtures.ae(grid), 3100);
            coordinator.tick(TestGridFixtures.ae(grid), 32_999);
            assertEquals(reads + 1, grid.contents.storageReads, "The attempt used up the spacing");
            grid.onStorageRead = null;
            coordinator.tick(TestGridFixtures.ae(grid), 33_000);
            assertEquals(2, listener.observations.size(), "The request is still served once the spacing passed");
        }
    }

    @Test
    void aFailedStockReadIsReportedEvenWhenTheListenerThrows() {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("failure-iron", 20, false);
        FaultGrid grid = new FaultGrid(710104, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GRID_IDENTITIES.getPersistentData(key)
            .getSettings()
            .setStockSampleIntervalSeconds(1);
        List<StableKey> failures = new ArrayList<>();
        RecordingStockListener listener = new RecordingStockListener() {

            @Override
            public void stockInvalidated(@NotNull StableKey failed) {
                failures.add(failed);
                throw new IllegalStateException("listener bug");
            }
        };
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking())) {
            coordinator.addStockListener(listener);
            listener.interest = Interest.PERIODIC;
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            assertEquals(1, listener.observations.size());
            grid.failEligibility = true;
            assertDoesNotThrow(() -> coordinator.tick(TestGridFixtures.ae(grid), 2000));
            assertEquals(Collections.singletonList(key), failures);
        }
    }

    @Test
    void aThrowingListenerNeitherLosesHistoryNorStartsBackoffNorEscapesTheTick() throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("throwing-iron", 20, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710105, iron);
        StableKey key = trackStock(grid);
        AtomicInteger calls = new AtomicInteger();
        StockObservationListener throwing = new RecordingStockListener() {

            @Override
            public void stockObserved(@NotNull StableKey observed, @NotNull IAEGrid source,
                @NotNull StorageObservation observation, long nextSample) {
                calls.incrementAndGet();
                throw new IllegalStateException("listener bug");
            }

            @Override
            public void stockInvalidated(@NotNull StableKey failed) {
                throw new IllegalStateException("listener bug");
            }
        };
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking())) {
            RecordingStockListener other = new RecordingStockListener();
            coordinator.addStockListener(throwing);
            coordinator.addStockListener(other);
            assertDoesNotThrow(() -> coordinator.tick(TestGridFixtures.ae(grid), 1000));
            awaitStock(service, key, iron.web$getKey(), 1000, 20);
            grid.rows.set(0, new ItemIdentityRequestTest.Resource("throwing-iron", 25, false));
            assertDoesNotThrow(() -> coordinator.tick(TestGridFixtures.ae(grid), 2000));
            awaitStock(service, key, iron.web$getKey(), 2000, 25);
            assertEquals(2, other.observations.size(), "Other listeners still receive both samples");
            assertEquals(2, calls.get(), "A throwing listener must not put the grid into failure backoff");
        }
    }

    @Test
    void aScheduledReadThatCrossesATerminalEpochIsRetriedOnTheNextTick() {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("epoch-iron", 20, false);
        FaultGrid grid = new FaultGrid(710107, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GRID_IDENTITIES.getPersistentData(key)
            .getSettings()
            .setStockSampleIntervalSeconds(1);
        RecordingStockListener listener = new RecordingStockListener();
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking())) {
            coordinator.addStockListener(listener);
            listener.interest = Interest.PERIODIC;
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            assertEquals(1, listener.observations.size());
            grid.onStorageRead = () -> {
                grid.onStorageRead = null;
                grid.capture.invalidateTerminal();
            };
            coordinator.tick(TestGridFixtures.ae(grid), 2000);
            assertEquals(1, listener.observations.size(), "A read across a topology change is not a baseline");
            coordinator.tick(TestGridFixtures.ae(grid), 2100);
            assertEquals(
                2,
                listener.observations.size(),
                "The scheduled read retries at once instead of a whole interval later");
        }
    }

    private static class RecordingStockListener implements StockObservationListener {

        private final List<StableKey> grids = new ArrayList<>();
        private final List<StorageObservation> observations = new ArrayList<>();
        private Interest interest = Interest.NONE;

        @Override
        public @NotNull Interest stockInterest(@NotNull StableKey grid) {
            return interest;
        }

        @Override
        public void stockObserved(@NotNull StableKey grid, @NotNull IAEGrid source,
            @NotNull StorageObservation observation, long nextSample) {
            if (interest == Interest.REFRESH) interest = Interest.PERIODIC;
            grids.add(grid);
            observations.add(observation);
        }

        @Override
        public void stockInvalidated(@NotNull StableKey grid) {}
    }

    private static StableKey trackStock(IAEGrid grid) {
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GridPersistentData data = GRID_IDENTITIES.getPersistentData(key);
        assertNotNull(data);
        GridSettingsData policy = data.getSettings();
        policy.setStorageTracked(true);
        policy.setStockSampleIntervalSeconds(1);
        return key;
    }

    @Test
    @Tag(SQLITE)
    void retiredGridKeepsChosenRetentionForItsFirstPendingFlow() throws Exception {
        ItemIdentityRequestTest.Resource item = new ItemIdentityRequestTest.Resource("retired-policy", 20, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710043, item);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GridSettingsData settings = GRID_IDENTITIES.getPersistentData(key)
            .getSettings();
        settings.setFlowTracked(true);
        long startedAt = System.currentTimeMillis() - DAYS.toMillis(10);
        SqliteStorageHistoryStore store = new SqliteStorageHistoryStore(
            worlds.database(TestGridFixtures.Worlds.source(gridSave)));
        try (StorageTrackingService service = new StorageTrackingService(store, 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking())) {
            coordinator.tick(TestGridFixtures.ae(grid), startedAt);
            grid.web$getStorageCapture()
                .recordFlow(item, 7, 2);
            settings.setHistoryRetentionDays(14);
            GRID_IDENTITIES.removeController(
                grid.web$getControllers()
                    .iterator()
                    .next());
            coordinator.tick(TestGridFixtures.ae(), startedAt + 1000);
            long deadline = System.nanoTime() + SECONDS.toNanos(5);
            while (store.read(key, item.web$getKey(), 0, 100)
                .points()
                .stream()
                .noneMatch(point -> point.kind() == StorageHistoryPoint.Kind.FLOW) && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertTrue(
                store.read(key, item.web$getKey(), 0, 100)
                    .points()
                    .stream()
                    .anyMatch(
                        point -> point.kind() == StorageHistoryPoint.Kind.FLOW && point.input() == 7
                            && point.output() == 2));
        }
    }

    @Test
    @Tag(SQLITE)
    void eachGridUsesItsFlowCadenceAndReloadKeepsPendingCounters() throws Exception {
        ItemIdentityRequestTest.Resource item = new ItemIdentityRequestTest.Resource("cadence-policy", 20, false);
        ItemIdentityRequestTest.Grid fast = new ItemIdentityRequestTest.Grid(710041, item);
        ItemIdentityRequestTest.Grid slow = new ItemIdentityRequestTest.Grid(710042, item);
        StableKey fastKey = TestGridFixtures.resolvedKey(fast);
        StableKey slowKey = TestGridFixtures.resolvedKey(slow);
        GridPersistentData fastData = GRID_IDENTITIES.getPersistentData(fastKey);
        GridPersistentData slowData = GRID_IDENTITIES.getPersistentData(slowKey);
        assertNotNull(fastData);
        assertNotNull(slowData);
        GridSettingsData fastSettings = fastData.getSettings();
        GridSettingsData slowSettings = slowData.getSettings();
        fastSettings.setFlowTracked(true);
        slowSettings.setFlowTracked(true);
        fastSettings.setFlowFlushIntervalSeconds(5);
        slowSettings.setFlowFlushIntervalSeconds(20);
        InMemoryStorageHistoryStore store = new InMemoryStorageHistoryStore();
        try (StorageTrackingService service = new StorageTrackingService(store, 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking())) {
            coordinator.prepareForViewer(fast, 1000);
            coordinator.prepareForViewer(slow, 1000);
            StorageCapture fastCapture = fast.web$getStorageCapture();
            StorageCapture slowCapture = slow.web$getStorageCapture();
            assertNotNull(fastCapture);
            assertNotNull(slowCapture);
            fastCapture.recordFlow(item, 7, 2);
            slowCapture.recordFlow(item, 9, 3);
            coordinator.prepareForViewer(fast, 6000);
            coordinator.prepareForViewer(slow, 6000);
            fastCapture.recordFlow(item, 4, 1);
            ConfigSettings.ResourceHistory reloaded = new ConfigSettings.ResourceHistory();
            reloaded.flowFlushIntervalSeconds = new ConfigSettings.Range(10, 300, 10);
            assertTrue(
                worlds.database(TestGridFixtures.Worlds.source(gridSave))
                    .applyPolicy(reloaded));
            coordinator.prepareForViewer(fast, 7000);
            coordinator.prepareForViewer(fast, 16000);
            coordinator.prepareForViewer(slow, 21000);
            service.close();
            List<StorageHistoryPoint> fastFlow = store.read(fastKey, item.web$getKey(), 0, 100)
                .points()
                .stream()
                .filter(point -> point.kind() == StorageHistoryPoint.Kind.FLOW)
                .collect(Collectors.toList());
            List<StorageHistoryPoint> slowFlow = store.read(slowKey, item.web$getKey(), 0, 100)
                .points()
                .stream()
                .filter(point -> point.kind() == StorageHistoryPoint.Kind.FLOW)
                .collect(Collectors.toList());
            assertEquals(2, fastFlow.size());
            assertEquals(
                6000,
                fastFlow.get(0)
                    .observedAt());
            assertEquals(
                7,
                fastFlow.get(0)
                    .input());
            assertEquals(
                6000,
                fastFlow.get(1)
                    .flowFrom());
            assertEquals(
                16000,
                fastFlow.get(1)
                    .observedAt());
            assertEquals(
                4,
                fastFlow.get(1)
                    .input());
            assertEquals(1, slowFlow.size());
            assertEquals(
                21000,
                slowFlow.get(0)
                    .observedAt());
            assertEquals(
                9,
                slowFlow.get(0)
                    .input());
        }
    }

    private static IAEActionSource deviceSource() {
        IAEGridNode initiator = () -> new GridNodeDescriptor(
            new GridDeviceKey(new DimensionalCoords("0", 1, 2, 3), GridSide.NONE, "test:interface"),
            null);
        return grid -> initiator;
    }

    @Test
    void deviceTrackingChangesPreserveTheLiveViewAndOpenFlowInterval() throws Exception {
        ItemIdentityRequestTest.Resource item = new ItemIdentityRequestTest.Resource("device-toggle", 20, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710093, item);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GridPersistentData data = GRID_IDENTITIES.getPersistentData(key);
        assertNotNull(data);
        GridSettingsData settings = data.getSettings();
        settings.setFlowTracked(true);
        settings.setFlowFlushIntervalSeconds(10);
        LiveHub hub = new LiveHub();
        TerminalRegistry terminals = new TerminalRegistry(hub);
        InMemoryStorageHistoryStore store = new InMemoryStorageHistoryStore();
        try (StorageTrackingService service = new StorageTrackingService(store, 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking(),
                terminals)) {
            coordinator.prepareForViewer(grid, 1000);
            StorageCapture capture = grid.web$getStorageCapture();
            assertNotNull(capture);
            var topic = hub.topic(StorageTopic.keyOf(key));
            assertNotNull(topic);
            IAEActionSource source = deviceSource();
            capture.recordFlow(item, 2, 0, source);
            settings.setDeviceFlowTracked(true);
            coordinator.tick(TestGridFixtures.ae(grid), 3000);
            assertSame(capture, grid.web$getStorageCapture());
            capture.recordFlow(item, 3, 1, source);
            coordinator.tick(TestGridFixtures.ae(grid), 6000);
            settings.setDeviceFlowTracked(false);
            coordinator.tick(TestGridFixtures.ae(grid), 7000);
            assertSame(capture, grid.web$getStorageCapture());
            assertSame(topic, hub.topic(StorageTopic.keyOf(key)));
            capture.recordFlow(item, 4, 0, source);
            coordinator.prepareForViewer(grid, 11000);
            RecentResourceActivity.Amount amount = awaitRecent(terminals, key, 11000).resources()
                .get(item.web$getKey());
            assertNotNull(amount);
            assertEquals("9", amount.input());
            service.close();
            List<StorageHistoryPoint> points = store.read(key, item.web$getKey(), 0, 100)
                .points();
            assertEquals(
                1,
                points.stream()
                    .filter(point -> point.kind() == StorageHistoryPoint.Kind.GAP)
                    .count());
            List<StorageHistoryPoint> flows = points.stream()
                .filter(point -> point.kind() == StorageHistoryPoint.Kind.FLOW)
                .collect(Collectors.toList());
            assertEquals(1, flows.size());
            StorageHistoryPoint flow = flows.get(0);
            assertEquals(1000, flow.flowFrom());
            assertEquals(11000, flow.observedAt());
            assertEquals(9, flow.input());
            assertEquals(3, flow.inputOperations());
            assertEquals(1, flow.output());
            List<DeviceFlows.Transfer> details = flow.devices();
            assertEquals(1, details.size());
            DeviceFlows.Transfer detail = details.get(0);
            assertEquals(3, detail.input());
            assertEquals(1, detail.output());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void orderlyClosePersistsAcceptedFlowBeforeItsFirstDurableDeadline(boolean finalDrainFails) throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("shutdown-flow", 20, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710034, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GridPersistentData data = GRID_IDENTITIES.getPersistentData(key);
        assertNotNull(data);
        data.getSettings()
            .setFlowTracked(true);
        data.getSettings()
            .setDeviceFlowTracked(true);
        IAEActionSource source = deviceSource();
        ConfigSettings.ResourceTracking settings = new ConfigSettings.ResourceTracking();
        GRID_IDENTITIES.getPersistentData(key)
            .getSettings()
            .setFlowFlushIntervalSeconds(60);
        InMemoryStorageHistoryStore store = new InMemoryStorageHistoryStore();
        long startedAt = System.currentTimeMillis() - 6000;
        long stoppedAfter;
        try (StorageTrackingService service = new StorageTrackingService(store, 100)) {
            try (StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                settings)) {
                coordinator.tick(TestGridFixtures.ae(grid), startedAt);
                StorageCapture capture = grid.web$getStorageCapture();
                assertNotNull(capture);
                capture.recordFlow(iron, 7, 2, source);
                coordinator.tick(TestGridFixtures.ae(grid), startedAt + 5000);
                capture.recordFlow(iron, 3, 1, source);
                if (finalDrainFails) {
                    IAEKey finalResource = new ItemIdentityRequestTest.Resource("broken-description", 0, false) {

                        @Override
                        public @NotNull IAEKey web$copyIdentity() {
                            return this;
                        }

                        @Override
                        public @NotNull String web$getDisplayName() {
                            throw new IllegalStateException("Native description unavailable during shutdown");
                        }
                    };
                    capture.recordFlow(finalResource, 1, 0);
                }
                capture.markFlowGap();
                stoppedAfter = System.currentTimeMillis();
            }
        }
        List<StorageHistoryPoint> points = store.read(key, iron.web$getKey(), 0, 100)
            .points();
        List<StorageHistoryPoint> flows = points.stream()
            .filter(point -> point.kind() == StorageHistoryPoint.Kind.FLOW)
            .collect(Collectors.toList());
        assertEquals(1, flows.size());
        List<DeviceFlows.Transfer> details = flows.get(0)
            .devices();
        if (finalDrainFails) assertTrue(details.isEmpty(), "Undrained device amounts must never exceed the saved flow");
        else {
            assertEquals(1, details.size());
            assertEquals(
                10,
                details.get(0)
                    .input());
            assertEquals(
                3,
                details.get(0)
                    .output());
        }
        assertEquals(
            finalDrainFails ? 7 : 10,
            flows.get(0)
                .input());
        assertEquals(
            startedAt,
            flows.get(0)
                .flowFrom());
        assertEquals(
            finalDrainFails ? 2 : 3,
            flows.get(0)
                .output());
        assertTrue(
            flows.get(0)
                .observedAt() >= stoppedAfter);
        assertTrue(
            flows.get(0)
                .observedAt() <= System.currentTimeMillis());
        assertTrue(
            points.stream()
                .anyMatch(point -> point.kind() == StorageHistoryPoint.Kind.GAP));
    }

    @Test
    void recentFlowSamplesWithoutViewersBeforeOneMinuteDurableAggregation() throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("minute-flow", 20, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710033, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GridPersistentData data = GRID_IDENTITIES.getPersistentData(key);
        assertNotNull(data);
        data.getSettings()
            .setFlowTracked(true);
        ConfigSettings.ResourceTracking settings = new ConfigSettings.ResourceTracking();
        GRID_IDENTITIES.getPersistentData(key)
            .getSettings()
            .setFlowFlushIntervalSeconds(60);
        TerminalRegistry terminals = new TerminalRegistry(new LiveHub());
        InMemoryStorageHistoryStore store = new InMemoryStorageHistoryStore();
        try (StorageTrackingService service = new StorageTrackingService(store, 2);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                settings,
                terminals)) {
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            StorageCapture capture = grid.web$getStorageCapture();
            assertNotNull(capture);
            capture.recordFlow(iron, 7, 2);
            coordinator.tick(TestGridFixtures.ae(grid), 6000);
            capture.recordFlow(iron, 9, 3);
            coordinator.tick(TestGridFixtures.ae(grid), 11000);
            assertTrue(
                store.read(key, iron.web$getKey(), 0, 100)
                    .points()
                    .isEmpty());

            coordinator.prepareForViewer(grid, 11000);
            RecentResourceActivity.Summary summary = awaitRecent(terminals, key, 11000);
            RecentResourceActivity.Amount amount = summary.resources()
                .get(iron.web$getKey());
            assertNotNull(amount);
            assertEquals("16", amount.input());
            assertEquals("2", amount.inputOperations());
            assertEquals("2", amount.outputOperations());
            assertEquals("5", amount.output());
            assertEquals(11000, summary.flowObservedAt());
            assertEquals(5000, summary.bucketMillis());

            capture.recordFlow(iron, 3, 1);
            coordinator.prepareForViewer(grid, 12000);
            coordinator.tick(TestGridFixtures.ae(grid), 16000);
            // The durable queue fits the flow bucket alone. A simultaneous refresh must not charge it for stock.
            RecordingStockListener listener = new RecordingStockListener();
            listener.interest = Interest.REFRESH;
            coordinator.addStockListener(listener);
            coordinator.tick(TestGridFixtures.ae(grid), 61000);
            assertEquals(1, listener.observations.size());
            service.close();
            List<StorageHistoryPoint> flows = store.read(key, iron.web$getKey(), 0, 100)
                .points()
                .stream()
                .filter(point -> point.kind() == StorageHistoryPoint.Kind.FLOW)
                .collect(Collectors.toList());
            assertEquals(1, flows.size());
            assertEquals(
                3,
                flows.get(0)
                    .inputOperations());
            assertEquals(
                3,
                flows.get(0)
                    .outputOperations());
            assertEquals(
                1000,
                flows.get(0)
                    .flowFrom());
            assertEquals(
                61000,
                flows.get(0)
                    .observedAt());
            assertEquals(
                19,
                flows.get(0)
                    .input());
            assertEquals(
                6,
                flows.get(0)
                    .output());
        }
    }

    @Test
    void recentPublicationDoesNotRunOnTheNativeCaptureThread() throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("async-recent", 10, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710032, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GridPersistentData data = GRID_IDENTITIES.getPersistentData(key);
        assertNotNull(data);
        data.getSettings()
            .setStorageTracked(true);
        LiveHub hub = new LiveHub();
        TerminalRegistry terminals = new TerminalRegistry(hub);
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking(),
                terminals)) {
            synchronized (hub) {
                coordinator.prepareForViewer(grid, 1000);
                assertNotNull(terminals.snapshot(key));
                assertNull(terminals.recent(key), "Capture may enqueue recent work, but cannot execute it inline");
            }
            assertNotNull(awaitRecent(terminals, key, 1000));
        }
    }

    @Test
    void sampledStockKeepsAnHourWhileFlowExpiresAndReportsActualMeasurementTimes() throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("separate-windows", 10, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710031, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GridPersistentData data = GRID_IDENTITIES.getPersistentData(key);
        assertNotNull(data);
        data.getSettings()
            .setStorageTracked(true);
        data.getSettings()
            .setFlowTracked(true);
        TerminalRegistry terminals = new TerminalRegistry(new LiveHub());
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking(),
                terminals)) {
            coordinator.prepareForViewer(grid, 1000);
            RecentResourceActivity.Summary summary = awaitRecent(terminals, key, 1000);
            assertNotNull(summary);
            assertNull(
                summary.resources()
                    .get(iron.web$getKey())
                    .stockChange());
            StorageCapture capture = grid.web$getStorageCapture();
            assertNotNull(capture);
            capture.recordFlow(iron, 17, 3);
            coordinator.prepareForViewer(grid, 6000);
            summary = awaitRecent(terminals, key, 6000);
            assertNotNull(summary);
            assertEquals(
                "17",
                summary.resources()
                    .get(iron.web$getKey())
                    .input());
            coordinator.prepareForViewer(grid, 131000);
            summary = awaitRecent(terminals, key, 131000);
            assertNotNull(summary);
            assertEquals(
                "0",
                summary.resources()
                    .get(iron.web$getKey())
                    .input());
            assertEquals(1000, summary.stockObservedAt());
            grid.rows.set(0, new ItemIdentityRequestTest.Resource("separate-windows", 25, false));
            coordinator.prepareForViewer(grid, 301000);
            summary = awaitRecent(terminals, key, 301000);
            assertNotNull(summary);
            assertEquals(
                "15",
                summary.resources()
                    .get(iron.web$getKey())
                    .stockChange());
            assertEquals(1000, summary.stockSince());
            assertEquals(301000, summary.stockObservedAt());
            for (long now = 601000; now <= 3601000; now += 300000) coordinator.prepareForViewer(grid, now);
            summary = awaitRecent(terminals, key, 3601000);
            assertNotNull(summary);
            Long stockObservedAt = summary.stockObservedAt();
            Long stockSince = summary.stockSince();
            assertNotNull(stockObservedAt);
            assertNotNull(stockSince);
            assertEquals(3600000, stockObservedAt - stockSince);
            assertEquals(
                "15",
                summary.resources()
                    .get(iron.web$getKey())
                    .stockChange());
            coordinator.prepareForViewer(grid, 3901000);
            summary = awaitRecent(terminals, key, 3901000);
            assertNotNull(summary);
            assertEquals(
                "0",
                summary.resources()
                    .get(iron.web$getKey())
                    .stockChange());
            assertEquals(301000, summary.stockSince());
            assertEquals(3901000, summary.stockObservedAt(), "Unchanged samples still update measurement time");
            data.getSettings()
                .setStockSampleIntervalSeconds(7200);
            coordinator.prepareForViewer(grid, 4001000);
            coordinator.prepareForViewer(grid, 11201000);
            summary = awaitRecent(terminals, key, 11201000);
            assertNotNull(summary);
            assertEquals(summary.stockObservedAt(), summary.stockSince());
            assertNull(
                summary.resources()
                    .get(iron.web$getKey())
                    .stockChange(),
                "Samples farther apart than the window cannot describe an hourly change");
        }
    }

    @Test
    void stockCacheUsesOnlyConfiguredSamplesEvenWhenTerminalReadsMoreOften() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger measuredQuantity = new AtomicInteger(10);
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("sample-only", 10, false) {

            @Override
            public long web$amount() {
                reads.incrementAndGet();
                return measuredQuantity.get();
            }
        };
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710030, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GridPersistentData data = GRID_IDENTITIES.getPersistentData(key);
        assertNotNull(data);
        data.getSettings()
            .setStorageTracked(true);
        TerminalRegistry terminals = new TerminalRegistry(new LiveHub());
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking(),
                terminals)) {
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            StorageCapture capture = grid.web$getStorageCapture();
            assertNotNull(capture);
            int initialReads = reads.get();
            int initialStorageReads = grid.storageReads;
            measuredQuantity.set(20);
            capture.markChanged(iron);
            coordinator.tick(TestGridFixtures.ae(grid), 6000);
            assertEquals(initialReads, reads.get(), "An idle hot cache must not trigger native stock reads");
            assertEquals(initialStorageReads, grid.storageReads);
            coordinator.tick(TestGridFixtures.ae(grid), 301000);
            measuredQuantity.set(99);
            capture.markChanged(iron);
            coordinator.prepareForViewer(grid, 306000);
            StorageSnapshot snapshot = terminals.snapshot(key);
            assertNotNull(snapshot);
            RecentResourceActivity.Summary summary = awaitRecent(terminals, key, 306000);
            assertNotNull(summary);
            assertEquals(
                99,
                snapshot.rows()
                    .get(0)
                    .quantity());
            assertEquals(
                "10",
                summary.resources()
                    .get(iron.web$getKey())
                    .stockChange(),
                "A terminal bootstrap must preserve the two actual tracking samples");
            measuredQuantity.set(200);
            capture.markChanged(iron);
            coordinator.prepareForViewer(grid, 311000);
            summary = awaitRecent(terminals, key, 311000);
            assertNotNull(summary);
            assertEquals(
                "10",
                summary.resources()
                    .get(iron.web$getKey())
                    .stockChange());
        }
    }

    @Test
    void recentFlowRemainsKnownWhenDurableQueueRejectsAndStockTrackingIsDisabled() throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("recent-flow-only", 10, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710028, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GridPersistentData configuration = GRID_IDENTITIES.getPersistentData(key);
        assertNotNull(configuration);
        configuration.getSettings()
            .setFlowTracked(true);
        TerminalRegistry terminals = new TerminalRegistry(new LiveHub());
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 1);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking(),
                terminals)) {
            coordinator.prepareForViewer(grid, 1000);
            RecentResourceActivity.Summary initial = awaitRecent(terminals, key, 1000);
            assertNotNull(initial);
            assertNull(initial.stockSince());
            assertEquals(
                "0",
                initial.resources()
                    .get(iron.web$getKey())
                    .input());
            StorageCapture capture = grid.web$getStorageCapture();
            assertNotNull(capture);
            capture.recordFlow(iron, Long.MAX_VALUE, 2);
            coordinator.prepareForViewer(grid, 6000);
            capture.recordFlow(iron, Long.MAX_VALUE, 3);
            coordinator.prepareForViewer(grid, 11000);
            RecentResourceActivity.Summary summary = awaitRecent(terminals, key, 11000);
            assertNotNull(summary);
            assertTrue(summary.flowComplete(), "Durable queue loss must not poison measured live flow");
            RecentResourceActivity.Amount amount = summary.resources()
                .get(iron.web$getKey());
            assertEquals("18446744073709551614", amount.input());
            assertEquals("5", amount.output());
            assertNull(amount.stockChange());
            capture.markGap();
            coordinator.prepareForViewer(grid, 16000);
            summary = awaitRecent(terminals, key, 16000);
            assertNotNull(summary);
            assertFalse(summary.flowComplete());
            coordinator.prepareForViewer(grid, 141000);
            summary = awaitRecent(terminals, key, 141000);
            assertNotNull(summary);
            assertTrue(summary.flowComplete());
            assertEquals(
                "0",
                summary.resources()
                    .get(iron.web$getKey())
                    .input());
        }
    }

    @Test
    void recentStockDoesNotPretendToMeasureFlowAndRestartsWhenTrackingChanges() throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("recent-stock-only", 10, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710029, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GridPersistentData configuration = GRID_IDENTITIES.getPersistentData(key);
        assertNotNull(configuration);
        configuration.getSettings()
            .setStorageTracked(true);
        TerminalRegistry terminals = new TerminalRegistry(new LiveHub());
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking(),
                terminals)) {
            coordinator.prepareForViewer(grid, 1000);
            StorageCapture capture = grid.web$getStorageCapture();
            assertNotNull(capture);
            capture.recordFlow(iron, 50, 20);
            grid.rows.set(0, new ItemIdentityRequestTest.Resource("recent-stock-only", 5, false));
            coordinator.prepareForViewer(grid, 301000);
            RecentResourceActivity.Summary summary = awaitRecent(terminals, key, 301000);
            assertNotNull(summary);
            assertNull(summary.flowSince());
            assertNull(
                summary.resources()
                    .get(iron.web$getKey())
                    .input());
            assertEquals(
                "-5",
                summary.resources()
                    .get(iron.web$getKey())
                    .stockChange());
            AuthSession login = new AuthSession(WebPrincipal.admin(), Long.MAX_VALUE);
            assertNotNull(terminals.reserve(key, login, false, null, null, 301000));
            configuration.getSettings()
                .setStorageTracked(false);
            int reads = grid.storageReads;
            coordinator.tick(TestGridFixtures.ae(grid), 302000);
            assertEquals(reads, grid.storageReads, "The retired terminal no longer needs live updates");
            coordinator.prepareForViewer(grid, 306000);
            assertNull(terminals.recent(key));
        }
    }

    @Test
    void recentFlowAndStockAreIndependentAndExpireWithoutNewTransfers() throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("recent-iron", 10, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710027, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GridPersistentData data = GRID_IDENTITIES.getPersistentData(key);
        assertNotNull(data);
        data.getSettings()
            .setStorageTracked(true);
        data.getSettings()
            .setFlowTracked(true);
        TerminalRegistry terminals = new TerminalRegistry(new LiveHub());
        ConfigSettings.ResourceTracking configuration = new ConfigSettings.ResourceTracking();
        GRID_IDENTITIES.getPersistentData(key)
            .getSettings()
            .setFlowFlushIntervalSeconds(30);
        InMemoryStorageHistoryStore store = new InMemoryStorageHistoryStore();
        try (StorageTrackingService service = new StorageTrackingService(store, 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                configuration,
                terminals)) {
            coordinator.prepareForViewer(grid, 1000);
            StorageCapture capture = grid.web$getStorageCapture();
            assertNotNull(capture);
            capture.recordFlow(iron, 100, 100);
            coordinator.prepareForViewer(grid, 6000);
            RecentResourceActivity.Summary summary = awaitRecent(terminals, key, 6000);
            assertNotNull(summary);
            RecentResourceActivity.Amount amount = summary.resources()
                .get(iron.web$getKey());
            assertEquals("100", amount.input());
            assertEquals("100", amount.output());
            assertNull(amount.stockChange());
            assertEquals(1000, summary.flowSince());
            assertTrue(
                store.read(key, iron.web$getKey(), 0, 100)
                    .points()
                    .stream()
                    .noneMatch(point -> point.kind() == StorageHistoryPoint.Kind.FLOW));
            grid.rows.set(0, new ItemIdentityRequestTest.Resource("recent-iron", 17, false));
            capture.markChanged(iron);
            coordinator.prepareForViewer(grid, 11000);
            summary = awaitRecent(terminals, key, 11000);
            assertNotNull(summary);
            assertNull(
                summary.resources()
                    .get(iron.web$getKey())
                    .stockChange());
            coordinator.tick(TestGridFixtures.ae(grid), 31000);
            coordinator.prepareForViewer(grid, 161000);
            summary = awaitRecent(terminals, key, 161000);
            assertNotNull(summary);
            amount = summary.resources()
                .get(iron.web$getKey());
            assertEquals("0", amount.input());
            assertEquals("0", amount.output());
            assertNull(amount.stockChange());
            service.close();
            assertEquals(
                100,
                store.read(key, iron.web$getKey(), 0, 100)
                    .points()
                    .stream()
                    .filter(point -> point.kind() == StorageHistoryPoint.Kind.FLOW)
                    .mapToLong(StorageHistoryPoint::input)
                    .sum());
        }
    }

    @Test
    void pendingTerminalHandoffRenewsCaptureWithoutTransportTickOrHistory() throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("viewer-demand", 10, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710019, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        TerminalRegistry terminals = new TerminalRegistry(new LiveHub());
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking(),
                terminals)) {
            coordinator.prepareForViewer(grid, 1000);
            AuthSession login = new AuthSession(WebPrincipal.admin(), Long.MAX_VALUE);
            assertNotNull(terminals.reserve(key, login, false, null, null, 1000));
            coordinator.tick(TestGridFixtures.ae(grid), 9000);
            grid.rows.set(0, new ItemIdentityRequestTest.Resource("viewer-demand", 25, false));
            StorageCapture capture = grid.web$getStorageCapture();
            assertNotNull(capture);
            capture.markChanged(iron);
            coordinator.tick(TestGridFixtures.ae(grid), 12000);
            StorageSnapshot snapshot = terminals.snapshot(key);
            assertNotNull(snapshot);
            assertEquals(
                25,
                snapshot.rows()
                    .get(0)
                    .quantity());
            coordinator.tick(TestGridFixtures.ae(grid), 20000);
            assertNull(grid.web$getStorageCapture());
            service.close();
            assertTrue(
                service.history(key, null, 0, 100)
                    .points()
                    .isEmpty());
        }
    }

    @Test
    void topologyChangeDuringNativeReadCannotPublishThatBaseline() throws Exception {
        AtomicBoolean change = new AtomicBoolean();
        StorageCapture[] capture = new StorageCapture[1];
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("reentrant-topology", 4, false) {

            @Override
            public @NotNull IAEKey web$copyIdentity() {
                return this;
            }

            @Override
            public @NotNull String web$getDisplayName() {
                if (change.getAndSet(false)) capture[0].invalidateTerminal();
                return super.web$getDisplayName();
            }
        };
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710012, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking())) {
            coordinator.touchViewer(grid, 1000);
            capture[0] = grid.web$getStorageCapture();
            change.set(true);
            assertThrows(
                IllegalStateException.class,
                () -> coordinator.activeSnapshot(grid, 1000),
                "A reset during a read must not look like an absent viewer and trigger a second inventory read");
            assertEquals(1, grid.storageReads);
            StorageSnapshot fresh = coordinator.activeSnapshot(grid, 1500);
            assertNotNull(fresh);
            assertEquals(
                4,
                fresh.rows()
                    .get(0)
                    .quantity());
            service.close();
            assertTrue(
                service.history(key, null, 0, 100)
                    .points()
                    .isEmpty(),
                "Viewer-only observation must not record history");
        }
    }

    @Test
    void disablingFlowReleasesRetiredIdentitiesWhileTheGridRemainsLive() throws Exception {
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710010);
        StableKey gridKey = TestGridFixtures.resolvedKey(grid);
        GridPersistentData data = GRID_IDENTITIES.getPersistentData(gridKey);
        assertNotNull(data);
        data.getSettings()
            .setFlowTracked(true);
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking())) {
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            StorageCapture capture = grid.web$getStorageCapture();
            assertNotNull(capture);
            IAEKey resource = new ItemIdentityRequestTest.Resource("transient-flow", 1, false);
            StableKey itemKey = resource.web$getKey();
            capture.recordFlow(resource, 1, 1);
            WeakReference<IAEKey> identity = new WeakReference<>(AE2Controller.itemIdentities.resolve(itemKey));
            assertNotNull(identity.get());
            data.getSettings()
                .setFlowTracked(false);
            coordinator.tick(TestGridFixtures.ae(grid), 2000);
            assertNull(grid.web$getStorageCapture());
            long deadline = System.nanoTime() + SECONDS.toNanos(3);
            while (identity.get() != null && System.nanoTime() < deadline) {
                System.gc();
                AE2Controller.itemIdentities.cleanUp();
                Thread.sleep(10);
            }
            assertNull(
                identity.get(),
                "Retired flow must not retain native identities for the grid's remaining lifetime");
            assertNull(grid.web$getStorageCapture());
        }
    }

    @Test
    void inventoryListingRetainsRemovedResourcesUntilTheirFlowIsFlushed() throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("removed-iron", 20, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710010, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GridPersistentData data = GRID_IDENTITIES.getPersistentData(key);
        assertNotNull(data);
        data.getSettings()
            .setFlowTracked(true);
        ConfigSettings.ResourceTracking settings = new ConfigSettings.ResourceTracking();
        GRID_IDENTITIES.getPersistentData(key)
            .getSettings()
            .setFlowFlushIntervalSeconds(5);
        InMemoryStorageHistoryStore store = new InMemoryStorageHistoryStore();
        try (StorageTrackingService service = new StorageTrackingService(store, 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                settings)) {
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            StorageCapture capture = grid.web$getStorageCapture();
            assertNotNull(capture);
            capture.recordFlow(iron, 0, 20);
            grid.rows.clear();
            GetItems request = new GetItems();
            assertTrue(request.init(TestGridFixtures.context(-1, "grid=" + key)));
            request.runOnServerThread(TestGridFixtures.ae(grid));
            assertEquals(
                HTTP_OK,
                request.getResponse()
                    .httpStatus());
            System.gc();
            AE2Controller.itemIdentities.cleanUp();
            coordinator.tick(TestGridFixtures.ae(grid), 6000);
            service.close();
            assertTrue(
                store.read(key, iron.web$getKey(), 0, 100)
                    .points()
                    .stream()
                    .anyMatch(point -> point.input() == 0 && point.output() == 20));
        }
    }

    @Test
    void blockedHistoryDoesNotDelayLiveSnapshotOrChanges() throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("baseline", 4, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710008, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GridPersistentData data = GRID_IDENTITIES.getPersistentData(key);
        assertNotNull(data);
        data.getSettings()
            .setStorageTracked(true);
        data.getSettings()
            .setFlowTracked(true);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        IStorageHistoryStore blocked = new IStorageHistoryStore() {

            @Override
            public @NotNull IStorageHistoryStore.ResourcePage resources(@NotNull StableKey grid, @Nullable Long after,
                @NotNull ResourceFilter filter, int limit) {
                return IStorageHistoryStore.ResourcePage.empty();
            }

            @Override
            public void append(@NotNull StableKey gridKey, @NotNull Map<StableKey, ResourceDescriptor> descriptions,
                @NotNull List<StorageHistoryPoint> points) throws IOException {
                entered.countDown();
                try {
                    if (!release.await(3, SECONDS)) throw new IOException("Test writer did not resume");
                } catch (InterruptedException failure) {
                    Thread.currentThread()
                        .interrupt();
                    throw new IOException(failure);
                }
            }

            public @NotNull StorageHistory read(@NotNull StableKey gridKey, @Nullable StableKey resource, long from,
                long until, int limit) {
                return new StorageHistory(Collections.emptyList(), Collections.emptyMap(), true, false);
            }
        };
        TerminalRegistry terminals = new TerminalRegistry(new LiveHub());
        try (StorageTrackingService service = new StorageTrackingService(blocked, 2);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking(),
                terminals)) {
            try {
                coordinator.prepareForViewer(grid, 1000);
                assertNotNull(coordinator.activeSnapshot(grid, 1000));
                assertTrue(entered.await(3, SECONDS));
                StorageSnapshot pending = coordinator.activeSnapshot(grid, 1001);
                assertNotNull(pending, "A pending detached baseline must not fall back to another native list read");
                assertEquals(
                    4,
                    pending.rows()
                        .get(0)
                        .quantity());
                grid.rows.clear();
                grid.rows.add(new ItemIdentityRequestTest.Resource("baseline", 11, false));
                StorageCapture capture = grid.web$getStorageCapture();
                assertNotNull(capture);
                capture.recordFlow(iron, 7, 0);
                StorageSnapshot updated = coordinator.activeSnapshot(grid, 1500);
                assertNotNull(updated);
                assertEquals(
                    11,
                    updated.rows()
                        .get(0)
                        .quantity());
                coordinator.tick(TestGridFixtures.ae(grid), 6000);
                RecentResourceActivity.Summary summary = awaitRecent(terminals, key, 6000);
                assertEquals(
                    "7",
                    summary.resources()
                        .get(iron.web$getKey())
                        .input());
                assertTrue(summary.flowComplete(), "Blocked or rejected database writes do not block recent flow");
                assertFalse(
                    capture.requiresReconciliation(),
                    "History queue rejection must not force a terminal rescan");
                grid.rows.set(0, new ItemIdentityRequestTest.Resource("baseline", 12, false));
                capture.markChanged(iron);
                StorageSnapshot afterRejectedHistory = coordinator.activeSnapshot(grid, 6500);
                assertNotNull(afterRejectedHistory);
                assertEquals(
                    12,
                    afterRejectedHistory.rows()
                        .get(0)
                        .quantity());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void failedHistoryAppendDoesNotInterruptLiveTerminalChangesOrRetryOnEveryViewerRead() throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("failed-history-live", 20, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710059, iron);
        StableKey key = trackStock(grid);
        AtomicInteger appends = new AtomicInteger();
        IStorageHistoryStore failing = new IStorageHistoryStore() {

            @Override
            public @NotNull IStorageHistoryStore.ResourcePage resources(@NotNull StableKey grid, @Nullable Long after,
                @NotNull ResourceFilter filter, int limit) {
                return IStorageHistoryStore.ResourcePage.empty();
            }

            @Override
            public void append(@NotNull StableKey gridKey, @NotNull Map<StableKey, ResourceDescriptor> descriptions,
                @NotNull List<StorageHistoryPoint> points) throws IOException {
                appends.incrementAndGet();
                throw new IOException("History writer unavailable");
            }

            public @NotNull StorageHistory read(@NotNull StableKey gridKey, @Nullable StableKey resource, long from,
                long until, int limit) {
                return new StorageHistory(Collections.emptyList(), Collections.emptyMap(), true, false);
            }
        };
        TerminalRegistry terminals = new TerminalRegistry(new LiveHub());
        try (StorageTrackingService service = new StorageTrackingService(failing, 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                new ConfigSettings.ResourceTracking(),
                terminals)) {
            coordinator.prepareForViewer(grid, 1000);
            StorageSnapshot initial = terminals.snapshot(key);
            assertNotNull(initial);
            assertEquals(
                20,
                initial.rows()
                    .get(0)
                    .quantity());
            awaitHistory(service, key, 0, history -> !history.complete());
            StorageCapture capture = grid.web$getStorageCapture();
            assertNotNull(capture);
            grid.rows.set(0, new ItemIdentityRequestTest.Resource("failed-history-live", 25, false));
            capture.markChanged(iron);
            coordinator.prepareForViewer(grid, 1500);
            StorageSnapshot updated = terminals.snapshot(key);
            assertNotNull(updated);
            assertEquals(
                25,
                updated.rows()
                    .get(0)
                    .quantity());
            assertSame(capture, grid.web$getStorageCapture());
            assertFalse(capture.requiresReconciliation(), "A failed history append must not invalidate live stock");
            service.close();
            assertEquals(1, appends.get(), "Viewer reads between durable deadlines must not retry a failed write");
        }
    }

    @Test
    void viewerLeaseDefersMetadataAndDescriptionAlwaysContainsBaseKey() throws Exception {
        AtomicInteger copies = new AtomicInteger();
        AtomicInteger bases = new AtomicInteger();
        StableKey base = StableKey.random();
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("icon-iron", 20, false) {

            public @NotNull IAEKey web$copyIdentity() {
                copies.incrementAndGet();
                return this;
            }

            public StableKey web$getBaseKey() {
                bases.incrementAndGet();
                return base;
            }
        };
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710007, iron);
        TestGridFixtures.resolvedKey(grid);
        ConfigSettings.ResourceTracking settings = new ConfigSettings.ResourceTracking();
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                settings)) {
            coordinator.touchViewer(grid, 1000);
            assertEquals(0, copies.get());
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            StorageSnapshot first = coordinator.activeSnapshot(grid, 1000);
            assertNotNull(first);
            assertEquals(
                base,
                first.descriptions()
                    .get(iron.web$getKey())
                    .baseKey());
            assertEquals(1, bases.get());
            coordinator.touchViewer(grid, 1250);
            coordinator.tick(TestGridFixtures.ae(grid), 1250);
            StorageSnapshot next = coordinator.activeSnapshot(grid, 1500);
            assertNotNull(next);
            assertSame(
                first.descriptions()
                    .get(iron.web$getKey()),
                next.descriptions()
                    .get(iron.web$getKey()));
            assertEquals(1, bases.get());
        }
    }

    @Test
    void activeViewersDoNotIncreaseStockSamplingOrSplitFlowBuckets() throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("iron", 20, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710006, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GridPersistentData data = GRID_IDENTITIES.getPersistentData(key);
        assertNotNull(data);
        data.getSettings()
            .setStorageTracked(true);
        data.getSettings()
            .setFlowTracked(true);
        data.getSettings()
            .setStockSampleIntervalSeconds(10);
        ConfigSettings.ResourceTracking settings = new ConfigSettings.ResourceTracking();
        GRID_IDENTITIES.getPersistentData(key)
            .getSettings()
            .setFlowFlushIntervalSeconds(5);
        InMemoryStorageHistoryStore store = new InMemoryStorageHistoryStore();
        try (StorageTrackingService service = new StorageTrackingService(store, 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                settings)) {
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            awaitStock(service, key, iron.web$getKey(), 1000, 20);
            StorageCapture capture = grid.web$getStorageCapture();
            assertNotNull(capture);
            capture.recordFlow(iron, 7, 0);
            grid.rows.clear();
            grid.rows.add(new ItemIdentityRequestTest.Resource("iron", 27, false));
            coordinator.prepareForViewer(grid, 2000);
            coordinator.tick(TestGridFixtures.ae(grid), 6000);
            coordinator.prepareForViewer(grid, 7000);
            coordinator.tick(TestGridFixtures.ae(grid), 11000);
            service.close();
            List<StorageHistoryPoint> points = store.read(key, iron.web$getKey(), 0, 100)
                .points();
            assertEquals(
                2,
                points.stream()
                    .filter(point -> point.kind() == StorageHistoryPoint.Kind.STOCK)
                    .count());
            assertTrue(
                points.stream()
                    .noneMatch(point -> point.observedAt() == 2000 || point.observedAt() == 7000));
            assertTrue(
                points.stream()
                    .anyMatch(
                        point -> point.kind() == StorageHistoryPoint.Kind.FLOW && point.observedAt() == 6000
                            && point.input() == 7));
            assertTrue(
                points.stream()
                    .anyMatch(
                        point -> point.kind() == StorageHistoryPoint.Kind.STOCK && point.observedAt() == 11000
                            && point.itemKey() != null
                            && point.quantity() == 27));
        }
    }

    @Test
    void flowOnlyTrackingNeverReadsStockOrCraftables() throws Exception {
        StorageCapture[] capture = new StorageCapture[1];
        IAEStorageGrid storage = new IAEStorageGrid() {

            public IStackList web$getStorageList() {
                throw new AssertionError("Flow-only tracking must not enumerate storage");
            }

            public IAEMeInventoryItem web$getInventory() {
                return null;
            }

            public StorageCapture web$getStorageCapture() {
                return capture[0];
            }

            public void web$setStorageCapture(StorageCapture value) {
                capture[0] = value;
            }
        };
        TestGridFixtures.TestGrid grid = new TestGridFixtures.TestGrid(710005, false, CONTROLLER_ONLINE) {

            public IAEStorageGrid web$getStorageGrid() {
                return storage;
            }

            public IAECraftingGrid web$getCraftingGrid() {
                throw new AssertionError("Flow-only tracking must not read craftables");
            }
        };
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GridPersistentData data = GRID_IDENTITIES.getPersistentData(key);
        assertNotNull(data);
        data.getSettings()
            .setFlowTracked(true);
        ConfigSettings.ResourceTracking settings = new ConfigSettings.ResourceTracking();
        settings.maxResourcesPerGrid = 1;
        GRID_IDENTITIES.getPersistentData(key)
            .getSettings()
            .setFlowFlushIntervalSeconds(5);
        InMemoryStorageHistoryStore store = new InMemoryStorageHistoryStore();
        try (StorageTrackingService service = new StorageTrackingService(store, 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                settings)) {
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            assertNotNull(capture[0]);
            ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("iron", 20, false);
            capture[0].recordFlow(iron, 7, 3);
            coordinator.tick(TestGridFixtures.ae(grid), 6000);
            ItemIdentityRequestTest.Resource gold = new ItemIdentityRequestTest.Resource("gold", 10, false);
            capture[0].recordFlow(gold, 9, 2);
            coordinator.tick(TestGridFixtures.ae(grid), 11000);
            service.close();
            assertTrue(
                store.read(key, gold.web$getKey(), 0, 100)
                    .points()
                    .stream()
                    .anyMatch(point -> point.input() == 9 && point.output() == 2));
            assertTrue(
                store.read(key, iron.web$getKey(), 0, 100)
                    .points()
                    .stream()
                    .anyMatch(point -> point.input() == 7 && point.output() == 3));
        }
    }

    @Test
    void failedViewerReadsPreserveCauseAndBackoffAcrossLeaseRenewal() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        AtomicBoolean failing = new AtomicBoolean(true);
        IllegalStateException cause = new IllegalStateException("Broken native identity capture");
        ItemIdentityRequestTest.Resource broken = new ItemIdentityRequestTest.Resource("broken", 1, false) {

            @Override
            public @NotNull IAEKey web$copyIdentity() {
                attempts.incrementAndGet();
                if (failing.get()) throw cause;
                return super.web$copyIdentity();
            }
        };
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710003, broken);
        TestGridFixtures.resolvedKey(grid);
        ConfigSettings.ResourceTracking settings = new ConfigSettings.ResourceTracking();
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                settings)) {
            assertSame(
                cause,
                assertThrows(IllegalStateException.class, () -> coordinator.prepareForViewer(grid, 1000)));
            assertSame(
                cause,
                assertThrows(IllegalStateException.class, () -> coordinator.prepareForViewer(grid, 1500)));
            coordinator.tick(TestGridFixtures.ae(grid), 12000);
            StorageCapture capture = grid.web$getStorageCapture();
            assertNotNull(capture);
            capture.markChanged(broken);
            assertEquals(1, attempts.get(), "An expired viewer must stop capturing changes even during backoff");
            assertSame(
                cause,
                assertThrows(IllegalStateException.class, () -> coordinator.prepareForViewer(grid, 13000)));
            assertEquals(1, attempts.get(), "renewing an expired viewer lease must not bypass failure backoff");
            failing.set(false);
            coordinator.prepareForViewer(grid, 33000);
            assertNotNull(coordinator.activeSnapshot(grid, 33000));
            assertEquals(2, attempts.get());
            coordinator.prepareForViewer(grid, 41000);
            StorageSnapshot recovered = coordinator.activeSnapshot(grid, 41000);
            assertNotNull(recovered);
            assertFalse(
                recovered.rows()
                    .isEmpty());
        }
    }

    @Test
    void failedIdleObservationRetriesAtIdleCadenceInsteadOfRescanningEveryTick() {
        AtomicInteger attempts = new AtomicInteger();
        ItemIdentityRequestTest.Resource unsupported = new ItemIdentityRequestTest.Resource("unsupported", 1, false) {

            @Override
            public @NotNull IAEKey web$copyIdentity() {
                attempts.incrementAndGet();
                throw new IllegalStateException("Broken native capture");
            }
        };
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710002, unsupported);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GridPersistentData persistentData = GRID_IDENTITIES.getPersistentData(key);
        assertNotNull(persistentData);
        persistentData.getSettings()
            .setStorageTracked(true);
        ConfigSettings.ResourceTracking settings = new ConfigSettings.ResourceTracking();
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                settings)) {
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            assertEquals(1, attempts.get());
            coordinator.tick(TestGridFixtures.ae(grid), 2000);
            coordinator.tick(TestGridFixtures.ae(grid), 3000);
            assertEquals(1, attempts.get());
            coordinator.tick(
                TestGridFixtures.ae(grid),
                2000 + SECONDS.toMillis(
                    persistentData.getSettings()
                        .getStockSampleIntervalSeconds()));
            assertEquals(2, attempts.get());
        }
    }

    @Test
    void enabledGridRecordsStockAndFlowWhileViewerLeaseChangesOnlyCadence() throws Exception {
        ItemIdentityRequestTest.Resource iron = new ItemIdentityRequestTest.Resource("iron", 20, false);
        ItemIdentityRequestTest.Grid grid = new ItemIdentityRequestTest.Grid(710001, iron);
        StableKey key = TestGridFixtures.resolvedKey(grid);
        GridPersistentData persistentData = GRID_IDENTITIES.getPersistentData(key);
        assertNotNull(persistentData);
        persistentData.getSettings()
            .setStorageTracked(true);
        persistentData.getSettings()
            .setFlowTracked(true);
        ConfigSettings.ResourceTracking settings = new ConfigSettings.ResourceTracking();
        GRID_IDENTITIES.getPersistentData(key)
            .getSettings()
            .setFlowFlushIntervalSeconds(5);
        try (StorageTrackingService service = new StorageTrackingService(new InMemoryStorageHistoryStore(), 100);
            StorageTrackingCoordinator coordinator = new StorageTrackingCoordinator(
                service,
                GRID_IDENTITIES,
                settings)) {
            coordinator.tick(TestGridFixtures.ae(grid), 1000);
            assertNotNull(grid.web$getStorageCapture());
            awaitStock(service, key, iron.web$getKey(), 1000, 20);
            int storageReads = grid.storageReads;
            grid.web$getStorageCapture()
                .recordFlow(iron, 7, 3);
            coordinator.tick(TestGridFixtures.ae(grid), 2000);
            assertEquals(storageReads, grid.storageReads, "Idle tracking must not read storage every tick");
            coordinator.prepareForViewer(grid, 2000);
            assertTrue(
                service.history(key, iron.web$getKey(), 0, 100)
                    .points()
                    .stream()
                    .noneMatch(point -> point.input() != 0 || point.output() != 0));
            coordinator.tick(TestGridFixtures.ae(grid), 6000);
            awaitHistory(
                service,
                key,
                6000,
                history -> history.points()
                    .stream()
                    .anyMatch(point -> point.input() == 7 && point.output() == 3));
            persistentData.getSettings()
                .setFlowTracked(false);
            persistentData.getSettings()
                .setStorageTracked(false);
            coordinator.tick(TestGridFixtures.ae(grid), 20000);
            assertNull(grid.web$getStorageCapture(), "disabled tracking without viewers releases native capture");
            assertFalse(
                service.history(key, null, 0, 100)
                    .points()
                    .isEmpty(),
                "disabling does not erase history");
        }
    }

    private static final class FaultGrid extends TestGridFixtures.TestGrid implements IAEStorageGrid {

        private final ItemIdentityRequestTest.Grid contents;
        private StorageCapture capture;
        private StorageCapture hookCapture;
        private String attachmentFailure;
        private String detachFailure;
        private int storageAccesses;
        private boolean failEligibility;
        private int eligibilityReads;
        private Runnable onStorageRead;

        private FaultGrid(long id, ItemIdentityRequestTest.Resource... resources) {
            super(id, false, CONTROLLER_ONLINE);
            contents = new ItemIdentityRequestTest.Grid(id, resources);
        }

        @Override
        public IAEPathingGrid web$getPathingGrid() {
            eligibilityReads++;
            if (failEligibility) throw new IllegalStateException("Native pathing unavailable");
            return super.web$getPathingGrid();
        }

        @Override
        public IAEStorageGrid web$getStorageGrid() {
            storageAccesses++;
            if ("access".equals(attachmentFailure) || "access".equals(detachFailure))
                throw new IllegalStateException("Native storage unavailable");
            return this;
        }

        @Override
        public IAECraftingGrid web$getCraftingGrid() {
            return contents;
        }

        @Override
        public IStackList web$getStorageList() {
            if (onStorageRead != null) onStorageRead.run();
            return contents.web$getStorageList();
        }

        @Override
        public IAEMeInventoryItem web$getInventory() {
            return contents.web$getInventory();
        }

        @Override
        public StorageCapture web$getStorageCapture() {
            if ("getter".equals(detachFailure)) throw new IllegalStateException("Native capture owner unavailable");
            return capture;
        }

        @Override
        public void web$setStorageCapture(StorageCapture value) {
            if (value != null && "before".equals(attachmentFailure))
                throw new IllegalStateException("Native capture installation failed");
            if (value == null && "before".equals(detachFailure))
                throw new IllegalStateException("Native capture removal failed");
            capture = value;
            if (value != null && "after".equals(attachmentFailure))
                throw new IllegalStateException("Native capture installation partially failed");
            if (value == null && "after".equals(detachFailure))
                throw new IllegalStateException("Native capture removal partially failed");
            hookCapture = value;
        }
    }

    private static @NotNull RecentResourceActivity.Summary awaitRecent(TerminalRegistry terminals, StableKey key,
        long observedAt) throws InterruptedException {
        long deadline = System.nanoTime() + SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            RecentResourceActivity.Summary summary = terminals.recent(key);
            if (summary != null && summary.observedAt() >= observedAt) return summary;
            Thread.sleep(1);
        }
        throw new AssertionError("Recent tracking did not publish observation " + observedAt);
    }

    private static @NotNull StorageHistory awaitStock(StorageTrackingService service, StableKey grid, StableKey item,
        long from, long quantity) throws Exception {
        return awaitHistory(
            service,
            grid,
            from,
            history -> history.points()
                .stream()
                .anyMatch(
                    point -> point.kind() == StorageHistoryPoint.Kind.STOCK && item.equals(point.itemKey())
                        && point.quantity() == quantity));
    }
}
