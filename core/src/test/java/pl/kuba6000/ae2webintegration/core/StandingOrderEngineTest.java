package pl.kuba6000.ae2webintegration.core;

import static org.junit.jupiter.api.Assertions.*;
import static pl.kuba6000.ae2webintegration.core.CoreEngine.GRID_IDENTITIES;
import static pl.kuba6000.ae2webintegration.core.api.ServerCapability.CRAFTING_IGNORE_MISSING;
import static pl.kuba6000.ae2webintegration.core.api.ServerCapability.CRAFTING_LIGHT_MODE;
import static pl.kuba6000.ae2webintegration.core.standingorders.StandingOrderStatus.*;
import static pl.kuba6000.ae2webintegration.core.tracking.storage.StorageTrackingTestFixtures.awaitHistory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.function.LongSupplier;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.github.bsideup.jabel.Desugar;

import pl.kuba6000.ae2webintegration.core.api.AEApi.AEControllerState;
import pl.kuba6000.ae2webintegration.core.api.CpuSelectionMode;
import pl.kuba6000.ae2webintegration.core.api.CraftingOptions;
import pl.kuba6000.ae2webintegration.core.api.CraftingRequester;
import pl.kuba6000.ae2webintegration.core.api.CraftingSource;
import pl.kuba6000.ae2webintegration.core.api.ServerCapability;
import pl.kuba6000.ae2webintegration.core.config.ConfigSettings;
import pl.kuba6000.ae2webintegration.core.grid.GridPersistentData;
import pl.kuba6000.ae2webintegration.core.grid.GridSettingsData;
import pl.kuba6000.ae2webintegration.core.http.endpoint.standingorders.StandingOrderRequest;
import pl.kuba6000.ae2webintegration.core.icons.IconMappings;
import pl.kuba6000.ae2webintegration.core.icons.IconPack;
import pl.kuba6000.ae2webintegration.core.icons.IconPackWriter;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.interfaces.IAECraftingJob;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGenericStack;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEKey;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEMeInventoryItem;
import pl.kuba6000.ae2webintegration.core.interfaces.ICraftingCPUCluster;
import pl.kuba6000.ae2webintegration.core.interfaces.ICraftingPlanSummary;
import pl.kuba6000.ae2webintegration.core.interfaces.ICraftingPlanSummaryEntry;
import pl.kuba6000.ae2webintegration.core.interfaces.IStackList;
import pl.kuba6000.ae2webintegration.core.interfaces.service.IAECraftingGrid;
import pl.kuba6000.ae2webintegration.core.interfaces.service.IAEPathingGrid;
import pl.kuba6000.ae2webintegration.core.interfaces.service.IAEStorageGrid;
import pl.kuba6000.ae2webintegration.core.live.LiveHub;
import pl.kuba6000.ae2webintegration.core.standingorders.AmountPolicy;
import pl.kuba6000.ae2webintegration.core.standingorders.Condition;
import pl.kuba6000.ae2webintegration.core.standingorders.CpuTarget;
import pl.kuba6000.ae2webintegration.core.standingorders.CraftAction;
import pl.kuba6000.ae2webintegration.core.standingorders.InvalidStandingOrderException;
import pl.kuba6000.ae2webintegration.core.standingorders.StandingOrderDefinition;
import pl.kuba6000.ae2webintegration.core.standingorders.StandingOrderEngine;
import pl.kuba6000.ae2webintegration.core.standingorders.StandingOrderReason;
import pl.kuba6000.ae2webintegration.core.standingorders.StandingOrderSnapshot;
import pl.kuba6000.ae2webintegration.core.standingorders.StandingOrderStatus;
import pl.kuba6000.ae2webintegration.core.standingorders.StandingOrderStore;
import pl.kuba6000.ae2webintegration.core.standingorders.StockRatio;
import pl.kuba6000.ae2webintegration.core.terminal.TerminalRegistry;
import pl.kuba6000.ae2webintegration.core.tracking.AEMixinCallbacks;
import pl.kuba6000.ae2webintegration.core.tracking.CraftingRequesterContext;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceSnapshot;
import pl.kuba6000.ae2webintegration.core.tracking.StorageTrackingCoordinator;
import pl.kuba6000.ae2webintegration.core.tracking.storage.InMemoryStorageHistoryStore;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageCapture;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageTrackingService;

/**
 * The engine through its public behavior: a real tracking coordinator reads a fake network, the test advances the
 * clock tick by tick and observes statuses, calculations and submissions.
 */
@SuppressWarnings("PMD.AvoidMagicNumbers") // Quantities, times and seeds are arbitrary fixture values.
class StandingOrderEngineTest extends GridTestScope {

    private static final long MINUTE = 60_000;
    private static final long SWEEP = StandingOrderEngine.SWEEP_MILLIS;
    private static final CraftingOptions PLAIN = new CraftingOptions(false, false);
    private static final CraftAction FILL_PLASTIC = new CraftAction(
        key("so-plastic"),
        new AmountPolicy.FillTo(1000, 500),
        PLAIN,
        CpuTarget.any());

    private final ConfigSettings.StandingOrders settings = new ConfigSettings.StandingOrders();
    private final Map<ServerCapability, Boolean> capabilities = new EnumMap<>(ServerCapability.class);
    private LongSupplier clock = () -> 0;
    private long now = 10_000_000;
    private OrderGrid grid;
    private TestGridFixtures.TestAE ae;
    private StableKey gridKey;
    private final InMemoryStorageHistoryStore history = new InMemoryStorageHistoryStore();
    private StorageTrackingService service;
    private StorageTrackingCoordinator coordinator;
    private StandingOrderEngine engine;

    @BeforeEach
    void createEngine() {
        grid = new OrderGrid();
        gridKey = TestGridFixtures.resolvedKey(grid);
        ae = TestGridFixtures.ae(grid);
        GRID_IDENTITIES.getPersistentData(gridKey)
            .getSettings()
            .setStockSampleIntervalSeconds(60);
        service = new StorageTrackingService(history, 100);
        coordinator = new StorageTrackingCoordinator(
            service,
            GRID_IDENTITIES,
            new ConfigSettings.ResourceTracking(),
            new TerminalRegistry(new LiveHub()));
        engine = newEngine();
    }

    @AfterEach
    void closeEngine() {
        engine.close();
        coordinator.close();
        service.close();
        AE2Controller.itemIdentities.clear();
    }

    private StandingOrderEngine newEngine() {
        return new StandingOrderEngine(coordinator, GRID_IDENTITIES, () -> settings, () -> capabilities, clock);
    }

    // ----- Trigger, calculation, submission, crafting, cooldown -----

    @Test
    void aLowStockTriggerCalculatesSubmitsAndRunsThroughCooldown() {
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.onSubmit = () -> cpu.craft("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64), true, 120);
        tick(0);
        assertEquals(WAITING_FOR_STOCK, status(order));
        tick(1000);
        assertEquals(CALCULATING, status(order));
        assertEquals(1, grid.calculations.size());
        OrderGrid.Calculation calculation = grid.calculations.get(0);
        assertEquals(64, calculation.amount);
        assertEquals(key("so-plastic"), calculation.resource.web$getKey());
        assertEquals(PLAIN, calculation.options);
        assertSame(grid, calculation.grid);

        calculation.future.complete(new FakeJob(false));
        tick(1000);
        assertEquals(CRAFTING, status(order));
        OrderGrid.Submission submission = grid.submissions.get(0);
        assertSame(calculation.future.getNow(null), submission.job);
        assertNull(submission.target);
        assertEquals(CraftingSource.PLAYER, submission.source);
        assertEquals(CraftingRequester.Source.STANDING_ORDER, submission.requester.source());
        assertEquals(order, submission.requester.orderKey());
        assertEquals("Keep plastic", submission.requester.orderName());
        StandingOrderSnapshot crafting = snapshot(order);
        assertEquals(64, crafting.lastSubmittedAmount());
        assertEquals(now, crafting.craftingSince());
        assertEquals(cpu.web$getKey(), crafting.activeCpuKey());

        tick(MINUTE);
        assertEquals(CRAFTING, status(order));
        assertEquals(1, grid.calculations.size(), "A running job must not be ordered again");

        cpu.finish();
        tick(MINUTE);
        long finished = now;
        assertEquals(COOLDOWN, status(order));
        assertEquals(finished + 120_000, snapshot(order).nextCheckAt());
        assertEquals(0, snapshot(order).craftingSince());
        assertNull(snapshot(order).activeCpuKey());
        tick(MINUTE);
        assertEquals(COOLDOWN, status(order));
        assertEquals(1, grid.calculations.size());
        tick(MINUTE);
        assertEquals(CALCULATING, status(order));
        assertEquals(2, grid.calculations.size());
    }

    @Test
    void aTriggerThatDoesNotHoldKeepsTheOrderIdleAndTheNetworkUntouchedBetweenReads() {
        grid.addCpu();
        grid.stock("so-plastic", 5000);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        assertEquals(IDLE, status(order));
        assertEquals(now + MINUTE, snapshot(order).nextCheckAt());
        assertEquals(0, grid.emitterQueries, "Crafting state is only queried for orders whose trigger holds");
        int cpuReads = grid.cpuReads;
        int storageReads = grid.storageReads;
        for (int index = 0; index < 5; index++) tick(1000);
        assertEquals(cpuReads, grid.cpuReads);
        assertEquals(storageReads, grid.storageReads);
        assertTrue(grid.calculations.isEmpty());
    }

    @Test
    void anUnchangedIdleOrderLeavesTheTickBudgetForChangedResources() {
        long[] nanos = { 0 };
        clock = () -> nanos[0] += 2_000_000;
        engine.close();
        engine = newEngine();
        grid.addCpu();
        grid.stock("so-plastic", 5000);
        grid.stock("so-reference", 5000);
        grid.craftable("so-plastic");
        StableKey idle = post("Idle", below("so-plastic", 1000), fixed("so-plastic", 64));
        StableKey changed = post("Changed", below("so-reference", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        tick(0);
        assertEquals(IDLE, status(idle));
        assertEquals(IDLE, status(changed));

        grid.stock("so-reference", 100);
        tick(MINUTE);
        assertEquals(CALCULATING, status(changed));
        assertEquals(now + MINUTE, snapshot(idle).nextCheckAt());
    }

    @Test
    void changingOneOrderDoesNotProbeCraftingForUnrelatedOrders() {
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey first = post("First", below("so-plastic", 164), fixed("so-plastic", 64));
        StableKey second = post("Second", below("so-plastic", 164), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        assertEquals(WAITING_FOR_CPU, status(second));
        int checks = grid.emitterQueries;
        post(first, "First", below("so-plastic", 164), fixed("so-plastic", 64), false, 0);
        tick(50);
        assertEquals(DISABLED, status(first));
        assertEquals(checks, grid.emitterQueries);
        engine.postDeletion(gridKey, first);
        tick(50);
        assertEquals(checks, grid.emitterQueries);
        grid.addCpu();
        tick(MINUTE);
        assertEquals(CALCULATING, status(second), "CPU availability can change without a stock change");
    }

    @Test
    void anUntrackedGridDoesNotNeedAnyReadWhileNoOrderExists() {
        tick(0);
        tick(1000);
        tick(MINUTE);
        assertEquals(0, grid.storageReads);
        assertNull(grid.web$getStorageCapture());
    }

    // ----- Already crafting, CPU eligibility -----

    @Test
    void multipleCpusWithTheSameOutputBlockDuplicateJobsWithoutChoosingALink() {
        grid.addCpu()
            .craft("so-plastic");
        grid.addCpu()
            .craft("so-plastic");
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        assertEquals(WAITING_FOR_CRAFTING, status(order));
        assertNull(snapshot(order).activeCpuKey());
        assertTrue(grid.calculations.isEmpty());
        assertTrue(grid.submissions.isEmpty());
    }

    @Test
    void aBusyCpuWhoseFinalOutputIsTheResourceBlocksTheOrderAcrossARestart() {
        settings.longRunningJobMinutes = 1;
        OrderGrid.Cpu cpu = grid.addCpu();
        cpu.craft("so-plastic");
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64), true, 3600);
        tick(0);
        tick(1000);
        assertEquals(WAITING_FOR_CRAFTING, status(order));
        assertEquals(cpu.web$getKey(), snapshot(order).activeCpuKey());
        assertTrue(grid.calculations.isEmpty());

        engine.close();
        engine = newEngine();
        post(order, "Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64), true, 3600);
        tick(0);
        tick(1000);
        assertEquals(WAITING_FOR_CRAFTING, status(order));
        assertTrue(grid.calculations.isEmpty(), "A job that survived the restart must not be ordered twice");
        assertTrue(grid.submissions.isEmpty());
        assertEquals(0, snapshot(order).lastSubmittedAmount());
        assertEquals(0, snapshot(order).craftingSince());
        tick(MINUTE);
        assertEquals(WAITING_FOR_CRAFTING, status(order));
        engine.jobEnded(grid, cpu);
        cpu.finish();
        tick(50);
        assertEquals(WAITING_FOR_STOCK, status(order));
        assertNull(snapshot(order).activeCpuKey());
        tick(MINUTE);
        assertEquals(CALCULATING, status(order), "Another job does not start this order's cooldown");
    }

    @Test
    void anIntermediateOfAnotherJobDoesNotBlockTheOrder() {
        OrderGrid.Cpu busy = grid.addCpu();
        busy.craft("so-circuit");
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        assertEquals(CALCULATING, status(order));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void cpusThatOnlyServeAutomationNeitherCountNorRunTheOrder(boolean supportsModes) {
        capabilities.put(ServerCapability.CPU_SELECTION_MODE, supportsModes);
        OrderGrid.Cpu automation = grid.addCpu();
        automation.acceptsPlayerJobs = supportsModes;
        if (supportsModes) automation.mode = CpuSelectionMode.AUTOMATION_ONLY;
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey waiting = post("Wait", below("so-plastic", 1000), fixed("so-plastic", 64));
        StableKey counted = post(
            "Counted",
            new Condition.All(Arrays.asList(below("so-plastic", 1000), new Condition.IdleCpusAtLeast(1))),
            fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        assertEquals(WAITING_FOR_CPU, status(waiting));
        assertEquals(
            supportsModes ? StandingOrderReason.NO_IDLE_PLAYER_CPU : StandingOrderReason.NO_IDLE_CPU,
            snapshot(waiting).reason());
        assertEquals(IDLE, status(counted));
        assertTrue(grid.calculations.isEmpty());

        automation.acceptsPlayerJobs = true;
        if (supportsModes) automation.mode = CpuSelectionMode.ALL;
        tick(MINUTE);
        assertEquals(CALCULATING, status(waiting));
        assertEquals(CALCULATING, status(counted));
    }

    @Test
    void machineOrdersPreferTheSmallestFittingDedicatedCpuAndCanReservePlayerCapacity() {
        capabilities.put(ServerCapability.CPU_SELECTION_MODE, true);
        OrderGrid.Cpu mixed = grid.addCpu();
        mixed.mode = CpuSelectionMode.ALL;
        mixed.storage = 64;
        OrderGrid.Cpu large = grid.addCpu();
        large.mode = CpuSelectionMode.AUTOMATION_ONLY;
        large.storage = 512;
        OrderGrid.Cpu small = grid.addCpu();
        small.mode = CpuSelectionMode.AUTOMATION_ONLY;
        small.storage = 8;
        OrderGrid.Cpu machine = grid.addCpu();
        machine.storage = 256;
        machine.mode = CpuSelectionMode.AUTOMATION_ONLY;
        machine.acceptsPlayerJobs = false;
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        CraftAction action = new CraftAction(
            key("so-plastic"),
            new AmountPolicy.Fixed(64),
            PLAIN,
            CpuTarget.machines());
        StableKey order = post("Machine", new Condition.IdleCpusAtLeast(1, true), action);
        tick(0);
        tick(1000);
        assertEquals(IDLE, status(order));
        grid.addCpu().mode = CpuSelectionMode.PLAYER_ONLY;
        tick(MINUTE);
        assertEquals(CALCULATING, status(order));
        FakeJob plan = new FakeJob(false);
        plan.bytes = 64;
        grid.calculations.get(0).future.complete(plan);
        tick(1000);
        assertSame(machine, grid.submissions.get(0).target);
        assertEquals(CraftingSource.MACHINE, grid.submissions.get(0).source);
        assertEquals(CraftingRequester.Source.STANDING_ORDER, grid.submissions.get(0).requester.source());
        assertEquals(
            machine.web$getKey(),
            snapshot(order).activeCpuKey(),
            "Submission identifies the CPU before its output is visible");
        machine.craft("so-plastic");
        tick(MINUTE);
        assertEquals(CRAFTING, status(order));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void theExecutingCpuCanDifferFromTheSelectedFreeSlot(boolean trackingFailsAfterStart) {
        capabilities.put(ServerCapability.CPU_SELECTION_MODE, true);
        OrderGrid.Cpu slot = grid.addCpu();
        slot.mode = CpuSelectionMode.ALL;
        slot.storage = 128;
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        CraftAction action = new CraftAction(
            key("so-plastic"),
            new AmountPolicy.Fixed(64),
            PLAIN,
            CpuTarget.machines());
        StableKey order = post("Machine", below("so-plastic", 1000), action, true, 120);
        tick(0);
        tick(1000);
        OrderGrid.Cpu worker = grid.new Cpu();
        grid.onSubmit = () -> {
            grid.cpus.add(worker);
            worker.craft("so-plastic");
            AEMixinCallbacks.INSTANCE.jobStarted(worker, grid, false, true, null);
            if (trackingFailsAfterStart) throw new IllegalStateException("Tracking failed after native acceptance");
        };
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(50);
        assertSame(slot, grid.submissions.get(0).target);
        assertEquals(worker.web$getKey(), snapshot(order).activeCpuKey());
        tick(MINUTE);
        assertEquals(CRAFTING, status(order));
        engine.jobEnded(grid, worker);
        worker.finish();
        tick(50);
        assertEquals(COOLDOWN, status(order));
        assertEquals(now + 120_000, snapshot(order).nextCheckAt());
    }

    @Test
    void aSelectedCpuMustBeIdleAndAcceptPlayerJobs() {
        grid.addCpu(); // An idle alternative must not override the specific target.
        OrderGrid.Cpu selected = grid.addCpu();
        selected.craft("so-circuit");
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        CraftAction action = new CraftAction(
            key("so-plastic"),
            new AmountPolicy.Fixed(64),
            PLAIN,
            CpuTarget.specific(selected.key));
        StableKey order = post("Pinned", below("so-plastic", 1000), action, true, 0);
        tick(0);
        tick(1000);
        assertEquals(WAITING_FOR_CPU, status(order));
        assertEquals(StandingOrderReason.SELECTED_CPU_UNAVAILABLE, snapshot(order).reason());
        selected.finish();
        selected.mode = CpuSelectionMode.AUTOMATION_ONLY;
        tick(MINUTE);
        assertEquals(WAITING_FOR_CPU, status(order));
        selected.mode = CpuSelectionMode.ALL;
        tick(MINUTE);
        assertEquals(CALCULATING, status(order));
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(1000);
        assertSame(selected, grid.submissions.get(0).target);
        assertEquals(CraftingSource.PLAYER, grid.submissions.get(0).source);
    }

    // ----- Waiting for a CPU -----

    @ParameterizedTest
    @ValueSource(longs = { 10_000, 150_000 })
    void ordersWithAPermanentDeficitShareOneCpuEvenly(long jobMillis) {
        OrderGrid.Cpu cpu = grid.addCpu();
        long[] endsAt = { 0 };
        grid.onSubmit = () -> {
            cpu.craft(
                CraftingRequesterContext.resolve(null)
                    .orderName());
            endsAt[0] = now + jobMillis;
        };
        for (int index = 0; index < 3; index++) postDeficit("so-part-" + index);
        for (int second = 0; second < 1800; second++) {
            // Calculations take up to three seconds.
            if (second % 3 == 0) {
                for (OrderGrid.Calculation calculation : grid.calculations)
                    calculation.future.complete(new FakeJob(false));
            }
            if (cpu.busy && now >= endsAt[0]) end(cpu);
            tick(1000);
        }
        Map<String, Integer> submitted = new HashMap<>();
        for (OrderGrid.Submission submission : grid.submissions)
            submitted.merge(submission.requester.orderName(), 1, Integer::sum);
        assertEquals(3, submitted.size(), submitted::toString);
        int most = Collections.max(submitted.values());
        assertTrue(most >= 3, submitted::toString);
        assertTrue(most - Collections.min(submitted.values()) <= 1, submitted::toString);
    }

    @Test
    void aStockSampleOffersTheCpuFirstToTheOrderThatDidNotJustUseIt() {
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.onSubmit = () -> cpu.craft(
            CraftingRequesterContext.resolve(null)
                .orderName());
        postDeficit("so-early");
        postDeficit("so-late");
        grid.stock("so-late", 5000);
        for (int sample = 0; sample < 2; sample++) {
            tick(60_000);
            tick(1000);
            for (OrderGrid.Calculation calculation : grid.calculations) calculation.future.complete(new FakeJob(false));
            tick(1000);
            if (sample == 0) {
                assertEquals(1, grid.submissions.size());
                end(cpu);
                tick(50);
                grid.stock("so-late", 100);
            }
        }
        assertEquals("so-late", grid.submissions.get(1).requester.orderName());
    }

    @Test
    void aJobOfSomebodyElseThatEndsWakesTheOrdersWaitingForItsCpu() {
        OrderGrid.Cpu cpu = grid.addCpu();
        cpu.craft("so-circuit");
        StableKey order = postDeficit("so-plastic");
        tick(0);
        tick(1000);
        assertEquals(WAITING_FOR_CPU, status(order));
        int storageReads = grid.storageReads;
        int cpuReads = grid.cpuReads;
        tick(50);
        assertEquals(cpuReads, grid.cpuReads, "Waiting costs nothing while the CPU stays occupied");
        end(cpu);
        tick(50);
        assertEquals(CALCULATING, status(order));
        assertEquals(storageReads, grid.storageReads);
    }

    // ----- Failures and backoff -----

    @Test
    void machineOrdersBackOffUntilAMixedCpuFitsAndNeverUsePlayerOnlyCapacity() {
        capabilities.put(ServerCapability.CPU_SELECTION_MODE, true);
        OrderGrid.Cpu machine = grid.addCpu();
        machine.mode = CpuSelectionMode.ALL;
        machine.storage = 8;
        machine.craft("so-circuit");
        OrderGrid.Cpu player = grid.addCpu();
        player.mode = CpuSelectionMode.PLAYER_ONLY;
        player.storage = 256;
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        CraftAction action = new CraftAction(
            key("so-plastic"),
            new AmountPolicy.Fixed(64),
            PLAIN,
            CpuTarget.machines());
        StableKey order = post("Machine", below("so-plastic", 1000), action);
        tick(0);
        tick(1000);
        assertEquals(WAITING_FOR_CPU, status(order));
        assertEquals(StandingOrderReason.NO_IDLE_MACHINE_CPU, snapshot(order).reason());
        assertTrue(grid.calculations.isEmpty());
        machine.finish();
        tick(MINUTE);
        assertEquals(CALCULATING, status(order));
        FakeJob plan = new FakeJob(false);
        plan.bytes = 64;
        grid.calculations.get(0).future.complete(plan);
        tick(0);
        assertEquals(SUBMIT_FAILED, status(order));
        assertEquals(StandingOrderReason.MACHINE_CPU_TOO_SMALL, snapshot(order).reason());
        assertTrue(grid.submissions.isEmpty(), "A larger player-only CPU cannot take a machine job");
        tick(29_999);
        assertEquals(1, grid.calculations.size());
        tick(1);
        assertEquals(2, grid.calculations.size());
        assertTrue(grid.submissions.isEmpty());
        machine.storage = 128;
        OrderGrid.Cpu tooSmall = grid.addCpu();
        tooSmall.mode = CpuSelectionMode.AUTOMATION_ONLY;
        tooSmall.storage = 32;
        OrderGrid.Cpu large = grid.addCpu();
        large.mode = CpuSelectionMode.ALL;
        large.storage = 512;
        grid.calculations.get(1).future.complete(plan);
        tick(0);
        assertSame(machine, grid.submissions.get(0).target);
        assertEquals(CraftingSource.MACHINE, grid.submissions.get(0).source);
    }

    @Test
    void missingIngredientsBlockTheOrderWithGrowingBackoffCappedAtTenMinutes() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        long[] delaysSeconds = { 30, 60, 120, 240, 480, 600, 600 };
        for (int attempt = 0; attempt < delaysSeconds.length; attempt++) {
            assertEquals(attempt + 1, grid.calculations.size());
            grid.calculations.get(attempt).future.complete(new FakeJob(true));
            tick(0);
            assertEquals(BLOCKED_MISSING, status(order));
            assertEquals(StandingOrderReason.MISSING_INGREDIENTS, snapshot(order).reason());
            long delay = delaysSeconds[attempt] * 1000;
            assertEquals(now + delay, snapshot(order).nextCheckAt());
            tick(delay - 1);
            assertEquals(attempt + 1, grid.calculations.size(), "Nothing may start during the backoff");
            assertEquals(BLOCKED_MISSING, status(order));
            tick(1);
        }
        assertTrue(grid.submissions.isEmpty());
        assertEquals(delaysSeconds.length + 1, grid.calculations.size());
    }

    @Test
    void missingIngredientIconUsesTheResponseAtlasEvenWhenOnlyItsBaseIsInThePack(@TempDir Path directory)
        throws Exception {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        ItemIdentityRequestTest.Resource variant = new ItemIdentityRequestTest.Resource("missing variant", 0, false) {

            @Override
            public @NotNull IAEKey web$copyIdentity() {
                // This immutable test variant keeps its base normalizer on the retained identity.
                return this;
            }

            @Override
            public StableKey web$getBaseKey() {
                return key("base variant");
            }
        };
        grid.calculations.get(0).future.complete(new FakeJob(true, shortfall(variant, 12)));
        tick(0);
        Path archive;
        IconPack.Metadata metadata = new IconPack.Metadata(
            "1.7.10",
            "forge",
            "test",
            "test",
            "today",
            Collections.emptyMap());
        try (IconPackWriter writer = new IconPackWriter(directory, metadata)) {
            int[] pixels = new int[4096];
            Arrays.fill(pixels, 0xffffffff);
            writer.add(key("base variant"), pixels);
            archive = writer.finish();
        }
        try (IconPack pack = IconPack.open(archive, "1.7.10", "forge", "test")) {
            IconMappings atlas = new IconMappings(pack);
            StandingOrderRequest.MissingIngredient missing = StandingOrderRequest.Status.from(snapshot(order), atlas)
                .missing()
                .get(0);
            assertEquals(variant.web$getKey(), missing.resource());
            assertEquals(12, missing.amount());
            assertEquals("missing variant", missing.displayName());
            assertNotNull(missing.icon());
            assertEquals(
                0,
                missing.icon()
                    .page());
            assertEquals(1, atlas.pages.size());
            assertNull(
                StandingOrderRequest.Status.from(snapshot(order), null)
                    .missing()
                    .get(0)
                    .icon());
        }
    }

    @Test
    void aBlockedOrderNamesTheFiveLargestShortfallsOfItsCalculation() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        FakeJob job = new FakeJob(
            true,
            shortfall("so-a", 3),
            shortfall("so-b", 40),
            shortfall("so-c", 0),
            shortfall("so-d", 12),
            shortfall("so-e", 7),
            shortfall("so-f", 99),
            shortfall("so-g", 1),
            shortfall("so-h", 20));
        int storage = grid.storageReads;
        grid.calculations.get(0).future.complete(job);
        tick(0);
        assertEquals(BLOCKED_MISSING, status(order));
        assertEquals(StandingOrderReason.MISSING_INGREDIENTS, snapshot(order).reason());
        assertEquals(1, job.summaries);
        assertEquals(storage, grid.storageReads, "The shortfalls come from the job, not from another stock read");
        List<ResourceSnapshot> missing = snapshot(order).missing();
        assertEquals(5, missing.size());
        long[] amounts = { 99, 40, 20, 12, 7 };
        String[] names = { "so-f", "so-b", "so-h", "so-d", "so-e" };
        for (int index = 0; index < 5; index++) {
            assertEquals(
                amounts[index],
                missing.get(index)
                    .quantity());
            assertEquals(
                names[index],
                missing.get(index)
                    .description()
                    .displayName());
            assertEquals(
                key(names[index]),
                missing.get(index)
                    .description()
                    .itemKey());
        }
        tick(30_000);
        grid.calculations.get(1).future.complete(new FakeJob(false));
        tick(0);
        assertEquals(CRAFTING, status(order));
        assertTrue(
            snapshot(order).missing()
                .isEmpty(),
            "Only the blocked status carries shortfalls");
    }

    @Test
    void aSummaryThatCannotBeReadStillBlocksTheOrderWithoutShortfalls() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        FakeJob job = new FakeJob(true, shortfall("so-a", 3));
        job.summaryFails = true;
        grid.calculations.get(0).future.complete(job);
        tick(0);
        assertEquals(BLOCKED_MISSING, status(order));
        assertTrue(
            snapshot(order).missing()
                .isEmpty());
    }

    private static ICraftingPlanSummaryEntry shortfall(String id, long missing) {
        return shortfall(new ItemIdentityRequestTest.Resource(id, 0, false), missing);
    }

    private static ICraftingPlanSummaryEntry shortfall(IAEKey what, long missing) {
        return new ICraftingPlanSummaryEntry() {

            @Override
            public IAEKey web$getWhat() {
                return what;
            }

            @Override
            public long web$getMissingAmount() {
                return missing;
            }

            @Override
            public long web$getStoredAmount() {
                return 0;
            }

            @Override
            public long web$getCraftAmount() {
                return 0;
            }
        };
    }

    @Test
    void ignoringMissingIngredientsSubmitsASimulatedPlan() {
        capabilities.put(CRAFTING_IGNORE_MISSING, true);
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        CraftAction action = new CraftAction(
            key("so-plastic"),
            new AmountPolicy.Fixed(64),
            new CraftingOptions(false, true),
            CpuTarget.any());
        StableKey order = post("Keep plastic", below("so-plastic", 1000), action, true, 0);
        tick(0);
        tick(1000);
        assertEquals(new CraftingOptions(false, true), grid.calculations.get(0).options);
        FakeJob simulated = new FakeJob(true);
        grid.calculations.get(0).future.complete(simulated);
        tick(1000);
        assertEquals(CRAFTING, status(order));
        assertEquals(1, grid.submissions.size());
        assertEquals(0, simulated.summaries, "A plan that is submitted anyway is not summarized");
    }

    @Test
    void aSubmissionErrorKeepsItsMessageAndRetriesAfterBackoff() {
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.onSubmit = () -> cpu.craft("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        grid.submitError = "No suitable CPU found for the crafting job.";
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(1000);
        assertEquals(SUBMIT_FAILED, status(order));
        assertEquals(StandingOrderReason.SUBMIT_REJECTED, snapshot(order).reason());
        assertEquals("No suitable CPU found for the crafting job.", snapshot(order).submitError());
        assertEquals(now + 30_000, snapshot(order).nextCheckAt());
        assertEquals(0, snapshot(order).lastSubmittedAmount());

        grid.submitError = null;
        tick(30_000);
        assertEquals(CALCULATING, status(order));
        assertEquals(2, grid.calculations.size());
        grid.calculations.get(1).future.complete(new FakeJob(false));
        tick(1000);
        assertEquals(CRAFTING, status(order));
        assertNull(snapshot(order).reason());
        assertNull(snapshot(order).submitError());
    }

    @Test
    void aCancelledCalculationCannotSubmitEvenIfTheNativeFutureReturnsAPlan() {
        settings.maxCalculationsInFlightPerGrid = 1;
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey first = post("First", below("so-plastic", 164), fixed("so-plastic", 64));
        StableKey second = post("Second", below("so-plastic", 164), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        assertEquals(QUEUED, status(second));
        grid.calculations.get(0).future.cancel(false);
        tick(50);
        assertTrue(grid.submissions.isEmpty());
        assertEquals(StandingOrderReason.CALCULATION_FAILED, snapshot(first).reason());
        assertEquals(CALCULATING, status(second), "Cancellation releases the slot");
    }

    @Test
    void aFailedCalculationIsReportedAndRetriedAfterBackoff() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        grid.calculations.get(0).future.completeExceptionally(new IllegalStateException("No patterns"));
        tick(0);
        assertEquals(SUBMIT_FAILED, status(order));
        assertEquals(StandingOrderReason.CALCULATION_FAILED, snapshot(order).reason());
        assertNull(snapshot(order).submitError(), "Only the crafting system's own message is free text");
        tick(30_000);
        assertEquals(2, grid.calculations.size());
    }

    // ----- Re-check before submit -----

    @Test
    void aFinishedPlanIsDroppedWhenTheTriggerNoLongerHoldsOnTheLatestRead() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        grid.stock("so-plastic", 5000);
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(MINUTE);
        assertEquals(IDLE, status(order));
        assertTrue(grid.submissions.isEmpty());
    }

    @Test
    void aRunningCalculationIsCancelledWhenANewerReadShowsThatTheTriggerNoLongerHolds() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        OrderGrid.Calculation calculation = grid.calculations.get(0);
        assertEquals(CALCULATING, status(order));

        grid.stock("so-plastic", 900);
        tick(MINUTE);
        assertEquals(CALCULATING, status(order), "A trigger that still holds keeps the calculation");
        assertFalse(calculation.future.isCancelled());

        grid.stock("so-plastic", 5000);
        tick(MINUTE);
        assertTrue(calculation.future.isCancelled());
        assertEquals(IDLE, status(order));
        assertEquals(now, snapshot(order).changedAt());
        assertEquals(1, grid.calculations.size());
        assertTrue(grid.submissions.isEmpty());

        grid.stock("so-plastic", 100);
        tick(MINUTE);
        assertEquals(CALCULATING, status(order), "The freed slot starts the order again when its trigger holds");
        assertEquals(2, grid.calculations.size());
    }

    @Test
    void aCalculationStillPendingAtFiveMinutesIsCancelledAndTheOrderBacksOff() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        OrderGrid.Calculation calculation = grid.calculations.get(0);
        tick(5 * MINUTE - 1);
        assertEquals(CALCULATING, status(order));
        assertFalse(calculation.future.isCancelled());
        tick(1);
        assertTrue(calculation.future.isCancelled());
        assertEquals(SUBMIT_FAILED, status(order));
        assertEquals(StandingOrderReason.CALCULATION_TIMED_OUT, snapshot(order).reason());
        assertEquals(now + 30_000, snapshot(order).nextCheckAt());
        tick(30_000 - 1);
        assertEquals(1, grid.calculations.size(), "The backoff holds");
        tick(1);
        assertEquals(CALCULATING, status(order));
        assertEquals(2, grid.calculations.size(), "The slot of the cancelled calculation is free again");
    }

    @Test
    void aPlanIsDroppedWhenAnotherCpuStartsCraftingTheResourceBeforeSubmission() {
        OrderGrid.Cpu cpu = grid.addCpu();
        OrderGrid.Cpu selected = grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        CraftAction pinned = new CraftAction(
            key("so-plastic"),
            new AmountPolicy.Fixed(64),
            PLAIN,
            CpuTarget.specific(selected.key));
        StableKey order = post("Keep plastic", below("so-plastic", 1000), pinned);
        tick(0);
        tick(1000);
        cpu.craft("so-plastic");
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(1000);
        assertEquals(WAITING_FOR_CRAFTING, status(order));
        assertTrue(grid.submissions.isEmpty());
    }

    @Test
    void aPlanIsDroppedWhenNoEligibleCpuIsLeft() {
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        cpu.craft("so-circuit");
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(1000);
        assertEquals(WAITING_FOR_CPU, status(order));
        assertTrue(grid.submissions.isEmpty());
    }

    @Test
    void shrinkingReferenceStockReplansAnOversizedRatioBatch() {
        grid.addCpu();
        grid.stock("so-plastic", 10);
        grid.stock("so-reference", 100);
        grid.craftable("so-plastic");
        StockRatio ratio = new StockRatio(key("so-reference"), 1, 1);
        CraftAction action = new CraftAction(
            key("so-plastic"),
            new AmountPolicy.FillToRatio(ratio, 50),
            PLAIN,
            CpuTarget.any());
        StableKey order = post(
            "Match reference",
            new Condition.Not(new Condition.StockRatioAtLeast(key("so-plastic"), ratio)),
            action);
        tick(0);
        tick(1000);
        assertEquals(50, grid.calculations.get(0).amount);
        grid.stock("so-reference", 15);
        tick(MINUTE);
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(1000);
        assertTrue(grid.submissions.isEmpty());
        assertEquals(5, grid.calculations.get(1).amount);
        grid.calculations.get(1).future.complete(new FakeJob(false));
        tick(1000);
        assertEquals(5, snapshot(order).lastSubmittedAmount());
    }

    @Test
    void aFillToPlanIsSubmittedWhileTheNeedIsPositiveEvenIfItShrank() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Fill plastic", below("so-plastic", 2000), FILL_PLASTIC);
        tick(0);
        tick(1000);
        assertEquals(500, grid.calculations.get(0).amount, "The shortfall is capped by the batch limit");
        grid.stock("so-plastic", 700);
        tick(MINUTE);
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(1000);
        assertEquals(CRAFTING, status(order));
        assertEquals(500, snapshot(order).lastSubmittedAmount());
    }

    @Test
    void aFillToPlanIsDroppedOnceTheTargetIsReached() {
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Fill plastic", below("so-plastic", 2000), FILL_PLASTIC);
        tick(0);
        tick(1000);
        grid.stock("so-plastic", 1200);
        cpu.craft("unrelated");
        int cpuReads = grid.cpuReads;
        int emitterQueries = grid.emitterQueries;
        tick(MINUTE);
        int recipeQueries = grid.recipeQueries; // The stock sample itself reads craftability.
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(1000);
        assertEquals(IDLE, status(order));
        assertEquals(StandingOrderReason.NOTHING_TO_ORDER, snapshot(order).reason());
        assertEquals(cpuReads, grid.cpuReads);
        assertEquals(recipeQueries, grid.recipeQueries);
        assertEquals(emitterQueries, grid.emitterQueries);
        assertTrue(grid.submissions.isEmpty());
    }

    @Test
    void aFillToAmountThatCannotBeComputedIsAnExplicitStatusNotAWrappedNumber() {
        grid.addCpu();
        grid.stock("so-plastic", Long.MIN_VALUE);
        grid.craftable("so-plastic");
        StableKey order = post("Fill plastic", below("so-plastic", 2000), FILL_PLASTIC);
        tick(0);
        tick(1000);
        assertEquals(UNAVAILABLE, status(order));
        assertEquals(StandingOrderReason.AMOUNT_OVERFLOW, snapshot(order).reason());
        assertTrue(grid.calculations.isEmpty());
    }

    // ----- Stock data -----

    @Test
    void aNewOrderWaitsForTheFirstReadAndAnOrderWithAnUnreadResourceAsksForOne() {
        grid.addCpu();
        grid.stock("so-plastic", 5000);
        grid.craftable("so-plastic");
        grid.stock("so-extra", 50);
        StableKey first = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        assertEquals(WAITING_FOR_STOCK, status(first));
        assertEquals(StandingOrderReason.WAITING_FIRST_READ, snapshot(first).reason());
        tick(1000);
        assertEquals(IDLE, status(first));
        int reads = grid.storageReads;

        StableKey second = post("Extra", below("so-extra", 100), fixed("so-plastic", 64));
        tick(0);
        assertEquals(reads + 1, grid.storageReads, "A resource missing from the baseline costs one extra read");
        assertEquals(CALCULATING, status(second));
        tick(MINUTE);
        assertEquals(reads + 2, grid.storageReads);
    }

    @Test
    void aPlanCannotUseOldStockWhenTheNewSampleCrossesATopologyChange() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        grid.stock("so-plastic", 5000);
        grid.stockRow(new ItemIdentityRequestTest.Resource("topology-change", 1, false) {

            @Override
            public long web$amount() {
                grid.invalidateTopology();
                return super.web$amount();
            }
        });
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(MINUTE);
        assertTrue(grid.submissions.isEmpty(), "The interrupted stock sample invalidates the previous one");
        grid.stock("topology-change", 1);
        tick(50);
        assertEquals(IDLE, status(order));
        assertTrue(grid.submissions.isEmpty());
    }

    @Test
    void aTopologyChangeBeforeDetachmentRequiresNewStockWhenTheSameGridReturns() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        grid.stock("so-plastic", 5000);
        grid.invalidateTopology();
        grid.controllerState(AEControllerState.NO_CONTROLLER);
        tick(SWEEP);
        grid.calculations.get(0).future.complete(new FakeJob(false));
        grid.controllerState(AEControllerState.CONTROLLER_ONLINE);
        tick(SWEEP);
        tick(1000);
        assertTrue(grid.submissions.isEmpty(), "The binding must not take its pending invalidation away with it");
        assertEquals(IDLE, status(order), "The returning network is checked again before its normal stock sample");
    }

    @Test
    void aResetBeforeAnOutageInvalidatesThePlanEvenIfNewStockStillMeetsTheTrigger() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        grid.invalidateTopology();
        grid.controllerState(AEControllerState.NO_CONTROLLER);
        tick(SWEEP);
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(50);
        tick(60 * MINUTE);
        grid.controllerState(AEControllerState.CONTROLLER_ONLINE);
        tick(SWEEP);
        tick(1000);
        assertTrue(grid.submissions.isEmpty(), "The pre-reset plan must never reach the CPU");
        assertEquals(2, grid.calculations.size());
        assertEquals(CALCULATING, status(order));
    }

    @Test
    void aCompletedPlanChecksTopologyEvenWhenNoStockReadIsDue() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        grid.stock("so-plastic", 5000);
        grid.invalidateTopology();
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(50);
        assertTrue(grid.submissions.isEmpty(), "A completed plan must not use a superseded stock baseline");
        tick(50);
        assertEquals(IDLE, status(order));
        assertTrue(grid.submissions.isEmpty());
    }

    @Test
    void aResetDuringSubmissionInvalidatesOtherPlansReadyInTheSameTick() {
        List<StableKey> orders = new ArrayList<>();
        for (String id : new String[] { "so-plastic", "so-copper", "so-iron" }) {
            grid.addCpu();
            grid.stock(id, 100);
            grid.craftable(id);
            orders.add(post(id, below(id, 1000), fixed(id, 64)));
        }
        tick(0);
        tick(1000);
        assertEquals(3, grid.calculations.size());
        grid.calculations.get(0).future.complete(new FakeJob(false));
        grid.calculations.get(1).future.complete(new FakeJob(true));
        grid.calculations.get(2).future.complete(new FakeJob(false));
        grid.onSubmit = () -> {
            grid.stock("so-iron", 5000);
            grid.invalidateTopology();
        };
        tick(50);
        assertEquals(1, grid.submissions.size(), "The other plan used a superseded baseline");
        assertEquals(1, grid.storageReads, "The topology check does not read stock during submission");
        tick(50);
        assertEquals(CALCULATING, status(orders.get(1)), "An obsolete simulation must not start a retry delay");
        assertEquals(IDLE, status(orders.get(2)));
    }

    @Test
    void aFailedStockReadDropsTheBaselineUntilTheNextCompleteRead() {
        grid.addCpu();
        grid.stock("so-plastic", 5000);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        assertEquals(IDLE, status(order));
        grid.failReads = true;
        tick(MINUTE);
        assertEquals(WAITING_FOR_STOCK, status(order));
        assertEquals(StandingOrderReason.READ_FAILED, snapshot(order).reason());
        grid.failReads = false;
        grid.stock("so-plastic", 100);
        tick(2 * MINUTE);
        assertEquals(CALCULATING, status(order));
    }

    @Test
    void aNewOrderMayOnlyStartFromAReadTakenAfterThePreviousJobLeftItsCpu() {
        settings.longRunningJobMinutes = 1;
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.onSubmit = () -> cpu.craft("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(1000);
        assertEquals(CRAFTING, status(order));
        tick(MINUTE - 1000);
        assertEquals(CRAFTING, status(order));
        cpu.finish();
        tick(1000);
        assertEquals(WAITING_FOR_STOCK, status(order), "The held read predates the end of the job");
        assertEquals(StandingOrderReason.WAITING_FRESH_READ_AFTER_JOB, snapshot(order).reason());
        assertEquals(1, grid.calculations.size());
        tick(MINUTE);
        assertEquals(CALCULATING, status(order));
        assertEquals(2, grid.calculations.size());
    }

    @Test
    void theLongRunningDeadlineCannotRestartAnOrderAfterItsJobEnds() {
        settings.longRunningJobMinutes = 1;
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.onSubmit = () -> cpu.craft("so-plastic");
        StableKey order = post("CPU trigger", new Condition.IdleCpusAtLeast(1), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(1000);
        assertEquals(CRAFTING, status(order));
        long deadline = now + MINUTE;

        engine.jobEnded(grid, cpu);
        cpu.finish();
        cpu.craft("unrelated");
        tick(50);
        assertEquals(WAITING_FOR_STOCK, status(order));
        tick(deadline - now - 1000); // The next sample sees a busy CPU.
        assertEquals(IDLE, status(order));
        engine.jobEnded(grid, cpu);
        cpu.finish();
        int cpuReads = grid.cpuReads;
        tick(deadline - now);
        assertEquals(IDLE, status(order));
        assertEquals(1, grid.calculations.size());
        assertEquals(cpuReads, grid.cpuReads);
    }

    @Test
    void aLongRunningJobIsReportedAndNeverCancelled() {
        settings.longRunningJobMinutes = 1;
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.onSubmit = () -> cpu.craft("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(1000);
        assertEquals(CRAFTING, status(order));
        tick(MINUTE);
        assertEquals(CRAFTING_LONG, status(order));
        tick(MINUTE);
        assertEquals(CRAFTING_LONG, status(order));
        assertFalse(cpu.cancelled);
        assertEquals(1, grid.calculations.size());
        cpu.finish();
        tick(MINUTE);
        assertNotEquals(CRAFTING_LONG, status(order));
    }

    @Test
    void cancellingACraftReleasesItsStatusBeforeTheNextStockSample() {
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.onSubmit = () -> cpu.craft("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(1000);
        assertEquals(CRAFTING, status(order));
        engine.jobEnded(grid, cpu);
        cpu.finish();
        tick(50);
        assertEquals(WAITING_FOR_STOCK, status(order));
        assertEquals(StandingOrderReason.WAITING_FRESH_READ_AFTER_JOB, snapshot(order).reason());
        assertNull(snapshot(order).activeCpuKey());
        assertEquals(1, grid.calculations.size());
    }

    // ----- Availability of the resource and of the server -----

    @Test
    void anUnknownResourceIsUnavailableUntilTheNetworkReportsIt() {
        grid.addCpu();
        StableKey order = post("Ghost", below("so-ghost", 10), fixed("so-ghost", 64));
        tick(0);
        tick(1000);
        assertEquals(UNAVAILABLE, status(order));
        assertEquals(StandingOrderReason.UNKNOWN_RESOURCE, snapshot(order).reason());
        grid.craftable("so-ghost");
        tick(MINUTE);
        assertEquals(CALCULATING, status(order));
    }

    @Test
    void losingTheOutputIdentityAtZeroStockStillUpdatesAnIdleOrder() {
        grid.stock("so-reference", 5000);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-reference", 100), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        assertEquals(IDLE, status(order));
        grid.craftable.clear();
        tick(MINUTE);
        // Simulate collection of the now unowned zero-stock identity. Stocked resources return on the next read.
        AE2Controller.itemIdentities.clear();
        tick(MINUTE);
        assertEquals(UNAVAILABLE, status(order));
        assertEquals(StandingOrderReason.UNKNOWN_RESOURCE, snapshot(order).reason());
    }

    @Test
    void aResourceThatIsNotCraftableAnymoreIsUnavailable() {
        grid.addCpu();
        grid.stock("so-iron", 5);
        StableKey order = post("Iron", below("so-iron", 10), fixed("so-iron", 64));
        tick(0);
        tick(1000);
        assertEquals(UNAVAILABLE, status(order));
        assertEquals(StandingOrderReason.NOT_CRAFTABLE, snapshot(order).reason());
        assertTrue(grid.calculations.isEmpty());
    }

    @Test
    void anEmitterBackedResourceIsUnavailable() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.emitters.add(new ItemIdentityRequestTest.Resource("so-plastic", 0, false));
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        assertEquals(UNAVAILABLE, status(order));
        assertEquals(StandingOrderReason.EMITTER_BACKED, snapshot(order).reason());
        assertTrue(grid.calculations.isEmpty());
    }

    @Test
    void anOptionTheServerNoLongerSupportsMakesTheOrderUnavailable() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        CraftAction action = new CraftAction(
            key("so-plastic"),
            new AmountPolicy.Fixed(64),
            new CraftingOptions(true, false),
            CpuTarget.any());
        StableKey order = post("Lite", below("so-plastic", 1000), action, true, 0);
        tick(0);
        tick(1000);
        assertEquals(UNAVAILABLE, status(order));
        assertEquals(StandingOrderReason.CAPABILITY_UNAVAILABLE, snapshot(order).reason());
        assertEquals("action.options.lightMode", snapshot(order).path());
        assertEquals(0, grid.storageReads);
        engine.close();
        capabilities.put(CRAFTING_LIGHT_MODE, true);
        engine = newEngine();
        post(order, "Lite", below("so-plastic", 1000), action, true, 0);
        tick(0);
        tick(1000);
        assertEquals(CALCULATING, status(order));
        assertEquals(new CraftingOptions(true, false), grid.calculations.get(0).options);
    }

    @Test
    void aStoredDefinitionThatCannotBeDecodedIsUnavailableAndNeverReadsTheNetwork() {
        StableKey order = StableKey.random();
        engine.post(
            gridKey,
            new StandingOrderStore.Invalid(
                order,
                0,
                "admin",
                new InvalidStandingOrderException(InvalidStandingOrderException.Reason.MALFORMED_JSON, "")));
        tick(0);
        tick(MINUTE);
        assertEquals(UNAVAILABLE, status(order));
        assertEquals(StandingOrderReason.INVALID_DEFINITION, snapshot(order).reason());
        assertEquals(0, grid.storageReads, "An undecodable order needs no stock");
    }

    // ----- Switches, cancellation, lifecycle -----

    @Test
    void disablingAnOrderDuringItsCalculationCancelsIt() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        OrderGrid.Calculation calculation = grid.calculations.get(0);
        post(order, "Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64), false, 0);
        tick(0);
        assertTrue(calculation.future.isCancelled());
        assertEquals(DISABLED, status(order));
        tick(MINUTE);
        assertEquals(DISABLED, status(order));
        assertEquals(1, grid.calculations.size());
        assertTrue(grid.submissions.isEmpty());
    }

    @Test
    void deletingAnOrderCancelsItsCalculationAndForgetsItsStatus() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        engine.postDeletion(gridKey, order);
        tick(0);
        assertTrue(grid.calculations.get(0).future.isCancelled());
        assertNull(engine.snapshot(order));
        tick(1000);
        assertNull(grid.web$getStorageCapture(), "Deleting the last order stops stock sampling");
    }

    @Test
    void replacingADefinitionCancelsTheObsoleteCalculationAndStartsTheNewOne() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        post(order, "Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 128), true, 0);
        tick(0);
        assertTrue(grid.calculations.get(0).future.isCancelled());
        assertEquals(2, grid.calculations.size());
        assertEquals(128, grid.calculations.get(1).amount);
        assertEquals(CALCULATING, status(order));
    }

    @Test
    void removingTheLastControllerRetiresAllOrderStateAndCancelsPendingWork() {
        settings.maxCalculationsInFlightPerGrid = 1;
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey first = post("First", below("so-plastic", 164), fixed("so-plastic", 64));
        StableKey queued = post("Second", below("so-plastic", 164), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        assertEquals(CALCULATING, status(first));
        assertEquals(QUEUED, status(queued));
        GridPersistentData data = GRID_IDENTITIES.getPersistentData(gridKey);
        assertNotNull(data);
        GRID_IDENTITIES.controllerRemoved(
            data.getControllers()
                .iterator()
                .next());
        tick(SWEEP);
        assertTrue(grid.calculations.get(0).future.isCancelled());
        assertNull(engine.snapshot(first));
        assertNull(engine.snapshot(queued));
        post(first, "Reloaded", below("so-plastic", 164), fixed("so-plastic", 64), true, 0);
        tick(50);
        assertNull(engine.snapshot(first), "A stored definition cannot bring a retired identity back");
    }

    @Test
    void aBriefOutageOfTheNetworkOnlyBlocksAndKeepsEverythingTheOrderHolds() {
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.onSubmit = () -> cpu.craft("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        OrderGrid.Calculation calculation = grid.calculations.get(0);
        int reads = grid.storageReads;

        grid.controllerState(AEControllerState.NO_CONTROLLER);
        tick(SWEEP);
        assertNull(grid.web$getStorageCapture());
        assertEquals(GRID_UNAVAILABLE, status(order));
        assertFalse(calculation.future.isCancelled(), "A running calculation survives a brief outage");
        calculation.future.complete(new FakeJob(false));
        tick(SWEEP);
        assertEquals(GRID_UNAVAILABLE, status(order));
        assertTrue(grid.submissions.isEmpty(), "Nothing is submitted while the network is away");

        // The capture no longer owns any identities. An active order must still be able to resolve its output.
        System.gc();
        AE2Controller.itemIdentities.cleanUp();
        grid.controllerState(AEControllerState.CONTROLLER_ONLINE);
        tick(SWEEP);
        assertEquals(CRAFTING, status(order), "The finished plan is checked and submitted once the network is back");
        assertEquals(1, grid.submissions.size());
        assertEquals(1, grid.calculations.size(), "The order was not calculated again");
        assertEquals(reads, grid.storageReads, "The engine asks for no read because the network was away briefly");
    }

    @Test
    void aBriefOutageKeepsTheStockSoOrdersNeitherWaitForNorRequestAnotherRead() {
        grid.addCpu();
        grid.stock("so-plastic", 5000);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        assertEquals(IDLE, status(order));
        int reads = grid.storageReads;
        grid.stock("so-plastic", 100);

        grid.controllerState(AEControllerState.NO_CONTROLLER);
        engineTick(SWEEP);
        assertEquals(GRID_UNAVAILABLE, status(order));
        grid.controllerState(AEControllerState.CONTROLLER_ONLINE);
        engineTick(SWEEP);
        tick(50);
        assertEquals(IDLE, status(order), "The stock read before the outage is still the baseline");
        assertEquals(reads, grid.storageReads);
        assertTrue(grid.calculations.isEmpty());
    }

    @Test
    void anOutageLongerThanTheStockIntervalDropsTheStaleStockAndAsksForARead() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        OrderGrid.Calculation calculation = grid.calculations.get(0);

        grid.controllerState(AEControllerState.NO_CONTROLLER);
        for (int sweeps = 0; sweeps < 20; sweeps++) engineTick(SWEEP);
        assertTrue(calculation.future.isCancelled(), "Stock that old belongs to a state that is gone");
        grid.controllerState(AEControllerState.CONTROLLER_ONLINE);
        engineTick(SWEEP);
        assertEquals(WAITING_FOR_STOCK, status(order));
        assertEquals(StandingOrderReason.WAITING_FIRST_READ, snapshot(order).reason());
        int reads = grid.storageReads;
        tick(1000);
        assertTrue(grid.storageReads > reads, "A fresh read was taken once the network was back");
        assertEquals(CALCULATING, status(order));
        assertEquals(2, grid.calculations.size());
    }

    @Test
    void anIdleTickReadsNothingFromTheNetworkAndOnlyTheSweepProbesIt() {
        grid.addCpu();
        grid.stock("so-plastic", 5000);
        grid.craftable("so-plastic");
        post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        int probes = grid.pathingProbes;
        int storage = grid.storageReads;
        int cpus = grid.cpuReads;
        for (int index = 0; index < 3; index++) engineTick(1000);
        assertEquals(probes, grid.pathingProbes, "No availability probe between sweeps");
        assertEquals(storage, grid.storageReads);
        assertEquals(cpus, grid.cpuReads);
        engineTick(SWEEP);
        assertTrue(grid.pathingProbes > probes, "The sweep notices changes nothing else would");
        assertEquals(cpus, grid.cpuReads);
    }

    @Test
    void aSwitchChangeIsNoticedBySweepWithoutAnyOtherActivity() {
        grid.addCpu();
        grid.stock("so-plastic", 5000);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        GRID_IDENTITIES.getPersistentData(gridKey)
            .getSettings()
            .setStandingOrdersEnabled(false);
        engineTick(1000);
        assertEquals(IDLE, status(order), "Nothing looks at the network between sweeps");
        engineTick(SWEEP);
        assertEquals(SWITCHED_OFF, status(order));
    }

    @Test
    void shutdownCancelsEveryCalculationAndForgetsTheOrders() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        Future<?> calculation = grid.calculations.get(0).future;
        engine.close();
        assertTrue(calculation.isCancelled());
        assertNull(engine.snapshot(order));
    }

    @Test
    void theServerWideAndPerNetworkSwitchesStopOrdersAndSampling() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        settings.enabled = false;
        tick(SWEEP);
        assertEquals(SWITCHED_OFF, status(order));
        assertTrue(grid.calculations.get(0).future.isCancelled());
        tick(1000);
        assertNull(grid.web$getStorageCapture());
        settings.enabled = true;
        GRID_IDENTITIES.getPersistentData(gridKey)
            .getSettings()
            .setStandingOrdersEnabled(false);
        tick(SWEEP);
        assertEquals(SWITCHED_OFF, status(order));
        GRID_IDENTITIES.getPersistentData(gridKey)
            .getSettings()
            .setStandingOrdersEnabled(true);
        grid.controllerState(AEControllerState.NO_CONTROLLER);
        tick(SWEEP);
        grid.controllerState(AEControllerState.CONTROLLER_ONLINE);
        tick(1000);
        assertEquals(CALCULATING, status(order), "Discovery can serve the first read before the next sweep");
        assertEquals(2, grid.calculations.size());
    }

    // ----- Stock source -----

    @Test
    void anUntrackedGridIsSampledOnlyWhileAnOrderIsEnabledAndWritesNoHistory() throws IOException {
        grid.addCpu();
        grid.stock("so-plastic", 5000);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        assertEquals(1, grid.storageReads);
        tick(MINUTE);
        assertEquals(2, grid.storageReads);

        post(order, "Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64), false, 0);
        tick(0);
        tick(1000);
        assertNull(grid.web$getStorageCapture(), "No enabled order needs stock");
        tick(MINUTE);
        assertEquals(2, grid.storageReads);
        service.close(); // Drain the writer before checking that the engine never enabled persistence.
        assertTrue(
            history.read(gridKey, null, 0, 100)
                .points()
                .isEmpty());
    }

    @Test
    void reactivationUsesTheSameReadBudgetAndDeadlineAsRunNow() {
        grid.addCpu();
        grid.stock("so-plastic", 5000);
        grid.craftable("so-plastic");
        Condition trigger = below("so-plastic", 1000);
        CraftAction action = fixed("so-plastic", 64);
        StableKey order = post("Keep plastic", trigger, action);
        tick(0);
        tick(1000);
        long due = now + MINUTE;
        engine.requestRun(gridKey, order);
        tick(45_000);
        assertEquals(2, grid.storageReads);
        assertEquals(due, snapshot(order).nextCheckAt(), "The manual read does not postpone the scheduled sample");
        post(order, "Keep plastic", trigger, action, false, 0);
        tick(1000);
        assertNull(grid.web$getStorageCapture());
        post(order, "Keep plastic", trigger, action, true, 0);
        tick(50);
        tick(1000);
        assertEquals(2, grid.storageReads, "Reattaching cannot bypass the 30 second limit");
        tick(due - now);
        assertEquals(3, grid.storageReads);
        assertEquals(IDLE, status(order));
    }

    @Test
    void aStockTrackedGridFeedsOrdersFromItsOwnSamples() throws Exception {
        GRID_IDENTITIES.getPersistentData(gridKey)
            .getSettings()
            .setStorageTracked(true);
        grid.addCpu();
        grid.stock("so-plastic", 5000);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        assertEquals(IDLE, status(order));
        int reads = grid.storageReads;
        for (int sample = 1; sample <= 3; sample++) {
            tick(MINUTE);
            assertEquals(reads + sample, grid.storageReads, "One read per tracker sample and nothing more");
            assertEquals(now + MINUTE, snapshot(order).nextCheckAt());
        }
        settings.enabled = false;
        tick(SWEEP);
        assertEquals(SWITCHED_OFF, status(order));
        settings.enabled = true;
        grid.stock("so-plastic", 100);
        tick(MINUTE - SWEEP);
        assertEquals(CALCULATING, status(order), "Reactivation must use the scheduled sample from this tick");
        tick(50);
        assertEquals(reads + 4, grid.storageReads);
        awaitHistory(
            service,
            gridKey,
            0,
            stored -> !stored.points()
                .isEmpty());
    }

    @Test
    void openingATerminalAndStartingAnOrderTogetherShareTheFirstStockRead() {
        grid.stock("so-plastic", 5000);
        grid.craftable("so-plastic");
        coordinator.touchViewer(grid, now);
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        long due = now + MINUTE;
        tick(50);
        assertEquals(1, grid.storageReads);
        assertEquals(due, snapshot(order).nextCheckAt());
    }

    @Test
    void switchingStockTrackingOffKeepsSamplingForTheOrder() {
        GRID_IDENTITIES.getPersistentData(gridKey)
            .getSettings()
            .setStorageTracked(true);
        grid.addCpu();
        grid.stock("so-plastic", 5000);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        assertEquals(IDLE, status(order));

        long due = snapshot(order).nextCheckAt();
        engine.requestRun(gridKey, order);
        tick(1000);
        int reads = grid.storageReads;
        GRID_IDENTITIES.getPersistentData(gridKey)
            .getSettings()
            .setFlowTracked(true);
        tick(SWEEP);
        assertEquals(reads, grid.storageReads, "Enabling flow must not restart stock history");
        GRID_IDENTITIES.getPersistentData(gridKey)
            .getSettings()
            .setStorageTracked(false);
        grid.stock("so-plastic", 100);
        tick(SWEEP);
        assertEquals(reads, grid.storageReads, "Switching to order-only sampling must retain the deadline");
        tick(due - now);
        assertEquals(reads + 1, grid.storageReads);
        assertEquals(CALCULATING, status(order));
    }

    // ----- Run now, in-flight limit, budget -----

    @Test
    void runNowSkipsTheCooldownAndReadsOnceMoreButStillChecksTheTrigger() {
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.onSubmit = () -> cpu.craft("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64), true, 3600);
        tick(0);
        tick(1000);
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(1000);
        cpu.finish();
        tick(MINUTE);
        assertEquals(COOLDOWN, status(order));
        int reads = grid.storageReads;

        engine.requestRun(gridKey, order);
        tick(0);
        tick(1000);
        assertEquals(reads + 1, grid.storageReads);
        assertEquals(CALCULATING, status(order));
        assertEquals(2, grid.calculations.size());
    }

    @Test
    void aManualRunAcceptedJustAfterTheGridSwitchWasEnabledSkipsTheOldBackoff() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        grid.calculations.get(0).future.complete(new FakeJob(true));
        tick(50);
        assertEquals(BLOCKED_MISSING, status(order));

        GridPersistentData data = GRID_IDENTITIES.getPersistentData(gridKey);
        assertNotNull(data);
        GridSettingsData network = data.getSettings();
        network.setStandingOrdersEnabled(false);
        tick(SWEEP);
        assertEquals(SWITCHED_OFF, status(order));
        network.setStandingOrdersEnabled(true);
        engine.requestRun(gridKey, order);
        tick(50);
        tick(1000);
        assertEquals(CALCULATING, status(order), "An accepted Run must not consult the previous tick's switch");
        assertEquals(2, grid.calculations.size());
    }

    @Test
    void aManualRunWaitsForItsFreshReadEvenWhenAnEditWakesTheGrid() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        grid.calculations.get(0).future.complete(new FakeJob(true));
        tick(50);
        engine.requestRun(gridKey, order);
        tick(50);
        grid.calculations.get(1).future.complete(new FakeJob(true));
        tick(50);

        grid.stock("so-plastic", 5000);
        engine.requestRun(gridKey, order);
        post("Disabled", below("so-plastic", 1000), fixed("so-plastic", 64), false, 0);
        tick(50);
        assertEquals(2, grid.calculations.size(), "An unrelated edit must not let a manual run reuse old stock");
        tick(30_000);
        assertEquals(IDLE, status(order));
        assertEquals(2, grid.calculations.size());
    }

    @Test
    void deletingTheLastOrderCancelsItsPendingReadEvenWhileHistoryTrackingContinues() {
        GridPersistentData data = GRID_IDENTITIES.getPersistentData(gridKey);
        assertNotNull(data);
        data.getSettings()
            .setStorageTracked(true);
        grid.stock("so-plastic", 5000);
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        engine.requestRun(gridKey, order);
        tick(50);
        int reads = grid.storageReads;
        engine.requestRun(gridKey, order);
        tick(50);
        engine.postDeletion(gridKey, order);
        tick(30_000);
        assertEquals(reads, grid.storageReads, "Deleting the order also cancels its deferred read");
        tick(MINUTE);
        assertEquals(reads + 1, grid.storageReads, "Periodic history samples continue without standing orders");
    }

    @Test
    void repeatedRunRequestsAreCoalescedAndSpacedInsteadOfRefused() {
        GRID_IDENTITIES.getPersistentData(gridKey)
            .getSettings()
            .setStockSampleIntervalSeconds(900);
        grid.addCpu();
        grid.stock("so-plastic", 5000);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        int reads = grid.storageReads;

        engine.requestRun(gridKey, order);
        engine.requestRun(gridKey, order);
        tick(0);
        tick(1000);
        assertEquals(reads + 1, grid.storageReads, "The first extra read is not delayed");
        engine.requestRun(gridKey, order);
        engine.requestRun(gridKey, order);
        tick(0);
        tick(1000);
        tick(26_000);
        assertEquals(reads + 1, grid.storageReads, "The next one waits for the minimum interval");
        assertEquals(IDLE, status(order));
        tick(3000);
        assertEquals(reads + 2, grid.storageReads, "Both requests became one read");
        tick(MINUTE);
        assertEquals(reads + 2, grid.storageReads);
    }

    @Test
    void anOrderWaitingForAThrottledReadShowsTheWaitingStatusUntilItArrives() {
        GRID_IDENTITIES.getPersistentData(gridKey)
            .getSettings()
            .setStockSampleIntervalSeconds(900);
        grid.addCpu();
        grid.stock("so-plastic", 5000);
        grid.craftable("so-plastic");
        grid.stock("so-extra", 50);
        StableKey first = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        engine.requestRun(gridKey, first);
        tick(0);
        tick(1000);
        int reads = grid.storageReads;

        // Even a satisfied branch must wait for a complete sample of the new definition.
        Condition either = new Condition.Any(Arrays.asList(below("so-plastic", 6000), below("so-extra", 100)));
        StableKey second = post("Extra", either, fixed("so-plastic", 64));
        tick(0);
        assertEquals(WAITING_FOR_STOCK, status(second));
        assertEquals(StandingOrderReason.WAITING_READ_FOR_NEW_RESOURCES, snapshot(second).reason());
        tick(1000);
        tick(26_000);
        assertEquals(WAITING_FOR_STOCK, status(second), "The read is deferred, never refused");
        assertEquals(reads, grid.storageReads);
        tick(3000);
        assertEquals(reads + 1, grid.storageReads);
        assertEquals(CALCULATING, status(second));
    }

    @Test
    void aSubmissionThatThrowsIsReportedAsACodeAndBacksOff() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.onSubmit = () -> { throw new IllegalStateException("native submit failure with details"); };
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(1000);
        assertEquals(SUBMIT_FAILED, status(order));
        assertEquals(StandingOrderReason.SUBMIT_ERROR, snapshot(order).reason());
        assertNull(snapshot(order).submitError(), "Exception text is logged, not published");
        assertEquals(now + 30_000, snapshot(order).nextCheckAt());
    }

    @Test
    void losingTheCpuListAfterAcceptanceCannotTurnASubmissionIntoAFailure() {
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.onSubmit = () -> {
            cpu.craft("so-plastic");
            grid.cpuListUnavailable = true;
        };
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(1000);
        assertEquals(64, snapshot(order).lastSubmittedAmount());
        assertEquals(CRAFTING, status(order));
        assertNull(snapshot(order).activeCpuKey());
        grid.cpuListUnavailable = false;
        tick(MINUTE);
        assertEquals(1, grid.submissions.size());
        assertEquals(1, grid.calculations.size());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void reEnablingAfterCompletionRequiresFreshStockAndSkipsCooldown(boolean replacementJob) {
        // The network continues to track history while the order is off.
        GRID_IDENTITIES.getPersistentData(gridKey)
            .getSettings()
            .setStorageTracked(true);
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.onSubmit = () -> cpu.craft("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64), true, 3600);
        tick(0);
        tick(1000);
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(1000);
        assertEquals(CRAFTING, status(order));
        // Past the spacing of the extra read that gave the order its first stock.
        tick(30_000);

        post(order, "Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64), false, 3600);
        tick(0);
        assertEquals(DISABLED, status(order));
        if (replacementJob) engine.jobEnded(grid, cpu);
        cpu.finish();
        if (replacementJob) cpu.craft("so-plastic");
        post(order, "Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64), true, 3600);
        tick(0);
        assertEquals(WAITING_FOR_STOCK, status(order), "The stock read in hand may predate the end of the job");
        assertEquals(StandingOrderReason.WAITING_FRESH_READ_AFTER_JOB, snapshot(order).reason());
        assertEquals(1, grid.calculations.size(), "Nothing is calculated before a later read");
        int reads = grid.storageReads;

        tick(1000);
        assertEquals(reads + 1, grid.storageReads, "The read it waits for is requested, not left to the next sample");
        if (replacementJob) {
            assertEquals(WAITING_FOR_CRAFTING, status(order));
            assertEquals(0, snapshot(order).craftingSince());
            cpu.finish();
            tick(MINUTE);
        }
        assertEquals(CALCULATING, status(order), "Fresh stock releases the order without a cooldown");
        assertEquals(2, grid.calculations.size());
    }

    @Test
    void anOrderEnabledAgainWhileItsJobStillRunsKeepsCraftingAndServesItsCooldownAtTheEnd() {
        GRID_IDENTITIES.getPersistentData(gridKey)
            .getSettings()
            .setStorageTracked(true);
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.onSubmit = () -> cpu.craft("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64), true, 3600);
        tick(0);
        tick(1000);
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(1000);
        post(order, "Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64), false, 3600);
        tick(0);
        post(order, "Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64), true, 3600);
        tick(0);
        assertEquals(CRAFTING, status(order));
        cpu.finish();
        tick(MINUTE);
        assertEquals(COOLDOWN, status(order), "The job ended while the order was on, so its cooldown applies");
    }

    @Test
    void enablingAnOrderOnAScheduledSampleUsesThatSameRead() {
        long[] nanos = { 0 };
        clock = () -> nanos[0] += 2_000_000;
        engine.close();
        engine = newEngine();
        GridPersistentData data = GRID_IDENTITIES.getPersistentData(gridKey);
        assertNotNull(data);
        data.getSettings()
            .setStorageTracked(true);
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.onSubmit = () -> cpu.craft("so-plastic");
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64), false, 0);
        tick(0);
        assertEquals(DISABLED, status(order));
        assertEquals(1, grid.storageReads);
        post(order, "Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64), true, 0);
        tick(MINUTE);
        assertEquals(CALCULATING, status(order));
        tick(1000);
        assertEquals(2, grid.storageReads);

        // The same applies if its previous job finished while disabled.
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(1000);
        assertEquals(CRAFTING, status(order));
        post(order, "Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64), false, 0);
        tick(0);
        engine.jobEnded(grid, cpu);
        cpu.finish();
        grid.stock("so-plastic", 1200);
        post("First in queue", below("so-plastic", 1), fixed("so-plastic", 1));
        post(order, "Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64), true, 0);
        tick(MINUTE);
        assertEquals(DISABLED, status(order), "The first order spent the tick budget");
        tick(50);
        assertEquals(IDLE, status(order));
        tick(1000);
        assertEquals(3, grid.storageReads);
    }

    @Test
    void aStockTrackedNetworkWithOrdersIsReadOnceAtServerStart() {
        GRID_IDENTITIES.getPersistentData(gridKey)
            .getSettings()
            .setStorageTracked(true);
        grid.addCpu();
        grid.stock("so-plastic", 5000);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        // The server applies the stored orders before the first read, which the tracker takes in the same tick.
        tick(1000);
        assertEquals(1, grid.storageReads);
        assertEquals(IDLE, status(order), "That first sample is the baseline");
        tick(1000);
        tick(1000);
        assertEquals(1, grid.storageReads, "Nobody asked for a second read");
        tick(MINUTE);
        assertEquals(2, grid.storageReads);
    }

    @Test
    void runNowNeverReadsForADisabledOrderAndNeverOverridesTheTrigger() {
        grid.addCpu();
        grid.stock("so-plastic", 5000);
        grid.craftable("so-plastic");
        StableKey disabled = post("Off", below("so-plastic", 1000), fixed("so-plastic", 64), false, 0);
        StableKey idle = post("Idle", below("so-plastic", 1000), fixed("so-plastic", 64), true, 0);
        tick(0);
        tick(1000);
        int reads = grid.storageReads;
        engine.requestRun(gridKey, disabled);
        engine.requestRun(gridKey, StableKey.random());
        tick(0);
        tick(1000);
        assertEquals(reads, grid.storageReads);
        engine.requestRun(gridKey, idle);
        tick(0);
        tick(1000);
        assertEquals(reads + 1, grid.storageReads);
        assertEquals(IDLE, status(idle));
        assertTrue(grid.calculations.isEmpty());
    }

    @Test
    void theDefaultFiveCalculationsShareStockAndAWaitingOrderStartsWhenOneEnds() {
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.addCpu();
        grid.onSubmit = () -> cpu.craft("so-part-0");
        List<StableKey> orders = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            String id = "so-part-" + i;
            grid.stock(id, 100);
            grid.craftable(id);
            orders.add(post(id, below(id, 1000), fixed(id, i + 1)));
        }
        tick(0);
        tick(1000);
        assertEquals(5, grid.calculations.size());
        for (int i = 0; i < 5; i++) assertEquals(CALCULATING, status(orders.get(i)));
        StableKey waiting = orders.get(5);
        assertEquals(QUEUED, status(waiting));
        assertEquals(StandingOrderReason.CALCULATION_SLOTS_FULL, snapshot(waiting).reason());

        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(1000);
        assertEquals(CRAFTING, status(orders.get(0)));
        assertEquals(CALCULATING, status(waiting));
        assertEquals(6, grid.calculations.size());
        assertEquals(key("so-part-5"), grid.calculations.get(5).resource.web$getKey());
        assertEquals(6, grid.calculations.get(5).amount);
        assertEquals(1, grid.storageReads, "Submission and slot release reuse the shared stock sample");
    }

    @Test
    void freeingOneCalculationSlotOnlyChecksTheNextWaitingOrder() {
        settings.maxCalculationsInFlightPerGrid = 1;
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        List<StableKey> posted = new ArrayList<>();
        for (int index = 0; index < 8; index++) {
            posted.add(post("Order " + index, below("so-plastic", 1000), fixed("so-plastic", index + 1)));
        }
        tick(0);
        tick(1000);
        assertEquals(1, grid.calculations.size());
        for (int index = 1; index < posted.size(); index++) assertEquals(QUEUED, status(posted.get(index)));
        for (int completed = 0; completed < posted.size() - 1; completed++) {
            int queries = grid.emitterQueries;
            grid.calculations.get(completed).future.complete(new FakeJob(true));
            tick(0);
            assertEquals(completed + 2, grid.calculations.size());
            assertEquals(CALCULATING, status(posted.get(completed + 1)));
            assertEquals(queries + 1, grid.emitterQueries, "Only the next slot holder needs native guards");
        }
        // Removing one of seven identical deadlines must leave all six other retries intact.
        StableKey deleted = posted.get(0);
        engine.postDeletion(gridKey, deleted);
        engineTick(30_000);
        assertNull(engine.snapshot(deleted));
        for (int index = 1; index < posted.size() - 1; index++) assertEquals(QUEUED, status(posted.get(index)));
        assertEquals(8, grid.calculations.size(), "The eighth order still holds the slot");
    }

    @Test
    void calculationWaitersKeepArrivalOrderWhenAnEarlierDefinitionIsEnabledLater() {
        settings.maxCalculationsInFlightPerGrid = 1;
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey late = post("Later", below("so-plastic", 1000), fixed("so-plastic", 3), false, 0);
        post("Running", below("so-plastic", 1000), fixed("so-plastic", 1));
        StableKey waiting = post("Waiting", below("so-plastic", 1000), fixed("so-plastic", 2));
        tick(0);
        tick(1000);
        post(late, "Later", below("so-plastic", 1000), fixed("so-plastic", 3), true, 0);
        tick(0);
        assertEquals(QUEUED, status(late));
        grid.calculations.get(0).future.complete(new FakeJob(true));
        tick(0);
        assertEquals(CALCULATING, status(waiting));
        assertEquals(QUEUED, status(late));
        assertEquals(2, grid.calculations.get(1).amount);
    }

    @Test
    void aWaitingOrderThatFailsANativeGuardPassesTheFreeSlotToTheNextOrder() {
        settings.maxCalculationsInFlightPerGrid = 1;
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.stock("so-circuit", 100);
        grid.craftable("so-circuit");
        post("Running", below("so-plastic", 1000), fixed("so-plastic", 1));
        StableKey skipped = post("Emitter", below("so-circuit", 1000), fixed("so-circuit", 2));
        StableKey waiting = post("Waiting", below("so-plastic", 1000), fixed("so-plastic", 3));
        tick(0);
        tick(1000);
        assertEquals(QUEUED, status(skipped));
        grid.emitters.add(new ItemIdentityRequestTest.Resource("so-circuit", 0, true));
        grid.calculations.get(0).future.complete(new FakeJob(true));
        tick(0);
        assertEquals(UNAVAILABLE, status(skipped));
        assertEquals(StandingOrderReason.EMITTER_BACKED, snapshot(skipped).reason());
        assertEquals(CALCULATING, status(waiting));
        assertEquals(3, grid.calculations.get(1).amount);
    }

    @Test
    void deletedAndDisabledWaitersDoNotHoldCalculationCapacity() {
        settings.maxCalculationsInFlightPerGrid = 1;
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        post("Running", below("so-plastic", 1000), fixed("so-plastic", 1));
        StableKey deleted = post("Deleted", below("so-plastic", 1000), fixed("so-plastic", 2));
        StableKey disabled = post("Disabled", below("so-plastic", 1000), fixed("so-plastic", 3));
        StableKey waiting = post("Waiting", below("so-plastic", 1000), fixed("so-plastic", 4));
        tick(0);
        tick(1000);
        engine.postDeletion(gridKey, deleted);
        post(disabled, "Disabled", below("so-plastic", 1000), fixed("so-plastic", 3), false, 0);
        grid.calculations.get(0).future.complete(new FakeJob(true));
        tick(0);
        assertNull(engine.snapshot(deleted));
        assertEquals(DISABLED, status(disabled));
        assertEquals(CALCULATING, status(waiting));
        assertEquals(2, grid.calculations.size());
        assertEquals(4, grid.calculations.get(1).amount);
    }

    @Test
    void increasingTheCalculationLimitWakesOnlyTheAdditionalCapacity() {
        settings.maxCalculationsInFlightPerGrid = 1;
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        for (int index = 0; index < 5; index++) {
            post("Order " + index, below("so-plastic", 1000), fixed("so-plastic", index + 1));
        }
        tick(0);
        tick(1000);
        int queries = grid.emitterQueries;
        settings.maxCalculationsInFlightPerGrid = 3;
        tick(0);
        assertEquals(3, grid.calculations.size());
        assertEquals(queries + 2, grid.emitterQueries);
        tick(0);
        assertEquals(queries + 2, grid.emitterQueries, "An unchanged limit must not wake blocked waiters");
    }

    @Test
    void evaluationIsBoundedByTheTickBudgetAndKeepsArrivalOrder() {
        long[] nanos = { 0 };
        clock = () -> nanos[0] += 400_000;
        engine.close();
        engine = newEngine();
        grid.stock("so-plastic", 5000);
        grid.craftable("so-plastic");
        List<StableKey> posted = new ArrayList<>();
        for (int index = 0; index < 5; index++) {
            posted.add(post("Order " + index, below("so-plastic", 1000), fixed("so-plastic", 64)));
        }
        tick(0);
        for (int index = 0; index < 3; index++) assertNotNull(engine.snapshot(posted.get(index)));
        for (int index = 3; index < 5; index++) assertNull(engine.snapshot(posted.get(index)));
        tick(0);
        for (StableKey order : posted) assertNotNull(engine.snapshot(order));
    }

    @Test
    void completedCalculationsShareTheEvaluationBudgetAcrossTicks() {
        long[] nanos = { 0 };
        clock = () -> nanos[0];
        engine.close();
        engine = newEngine();
        settings.maxCalculationsInFlightPerGrid = 3;
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        List<StableKey> posted = new ArrayList<>();
        for (int index = 0; index < 3; index++) {
            posted.add(post("Order " + index, below("so-plastic", 1000), fixed("so-plastic", 64)));
        }
        tick(0);
        tick(1000);
        assertEquals(3, grid.calculations.size());
        for (OrderGrid.Calculation calculation : grid.calculations) {
            FakeJob job = new FakeJob(true);
            job.onSimulation = () -> nanos[0] += 2_000_000;
            calculation.future.complete(job);
        }
        for (int completed = 1; completed <= 3; completed++) {
            tick(0);
            assertEquals(
                completed,
                posted.stream()
                    .filter(order -> status(order) == BLOCKED_MISSING)
                    .count());
            assertEquals(
                3 - completed,
                posted.stream()
                    .filter(order -> status(order) == CALCULATING)
                    .count());
        }
        assertTrue(grid.submissions.isEmpty());
    }

    // ----- Review fixes -----

    @Test
    void aBaselineDoesNotSurviveTheLossOfItsFeed() {
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        assertEquals(WAITING_FOR_CPU, status(order), "The trigger holds on the first read");
        post(order, "Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64), false, 0);
        tick(0);
        grid.stock("so-plastic", 5000);
        grid.addCpu();
        tick(10 * MINUTE);
        tick(10 * MINUTE);

        post(order, "Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64), true, 0);
        tick(0);
        assertEquals(1, grid.storageReads, "Reactivation must check the switches before requesting stock");
        assertEquals(WAITING_FOR_STOCK, status(order), "Hours-old stock must not be evaluated");
        assertTrue(grid.calculations.isEmpty());
        tick(1000);
        assertEquals(IDLE, status(order));
        assertTrue(grid.calculations.isEmpty());
    }

    @Test
    void aNativeCpuFailureDoesNotPreventTheNextStockOnlyEvaluation() {
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.cpuListUnavailable = true;
        StableKey first = post("Craft", below("so-plastic", 1000), fixed("so-plastic", 64));
        StableKey second = post("Idle", below("so-plastic", 50), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        assertEquals(StandingOrderReason.UNEXPECTED_ERROR, snapshot(first).reason());
        assertEquals(IDLE, status(second));
    }

    @Test
    void anAmbiguousTriggerResourceIsAnExplicitStatusNotZeroStock() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.stockRow(new Variant("so-trigger", 500, 1));
        StableKey order = post("Keep plastic", below("so-trigger", 100), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        assertEquals(IDLE, status(order));
        grid.stockRow(new Variant("so-trigger", 500, 2));
        tick(MINUTE);
        tick(MINUTE);
        assertEquals(UNAVAILABLE, status(order));
        assertEquals(StandingOrderReason.AMBIGUOUS_RESOURCE, snapshot(order).reason());
        assertEquals(key("so-trigger"), snapshot(order).resource());
        assertTrue(grid.calculations.isEmpty(), "A resource that cannot be read must not look empty");
    }

    @Test
    void aBriefOutageDoesNotEndTheCooldown() {
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.onSubmit = () -> cpu.craft("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64), true, 3600);
        tick(0);
        tick(1000);
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(1000);
        cpu.finish();
        tick(MINUTE);
        assertEquals(COOLDOWN, status(order));

        grid.controllerState(AEControllerState.NO_CONTROLLER);
        tick(SWEEP);
        assertEquals(GRID_UNAVAILABLE, status(order));
        grid.controllerState(AEControllerState.CONTROLLER_ONLINE);
        tick(SWEEP);
        tick(1000);
        tick(MINUTE);
        assertEquals(COOLDOWN, status(order));
        assertEquals(1, grid.calculations.size());
    }

    @Test
    void aRetryWaitsForStockAfterAnotherOrderRefillsTheSameOutput() {
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.onSubmit = () -> cpu.craft("so-plastic");
        StableKey first = post("First", below("so-plastic", 164), fixed("so-plastic", 64));
        post("Second", below("so-plastic", 164), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        grid.calculations.get(0).future.complete(new FakeJob(true));
        tick(50);
        grid.calculations.get(1).future.complete(new FakeJob(false));
        tick(50);
        assertEquals(BLOCKED_MISSING, status(first));
        engine.jobEnded(grid, cpu);
        cpu.finish();
        grid.stock("so-plastic", 164);
        tick(50);
        tick(30_000);
        assertEquals(2, grid.calculations.size(), "A retry must not use stock from before the competing refill");
        assertEquals(WAITING_FOR_STOCK, status(first));
        assertEquals(1, grid.storageReads);
        tick(MINUTE);
        assertEquals(IDLE, status(first));
        assertEquals(1, grid.submissions.size());
    }

    @Test
    void aCompetingPlanReadyOnTheCompletionTickCannotReuseOldStock() {
        completeCompetingPlan(Completion.ACTIVE);
    }

    @Test
    void deletingTheSubmittingOrderDoesNotLetACompetingPlanReuseOldStock() {
        completeCompetingPlan(Completion.ORDER_DELETED);
    }

    @Test
    void aCompetingPlanReadyOnReconnectHonorsCompletionWhileTheControllerWasOffline() {
        completeCompetingPlan(Completion.CONTROLLER_OFFLINE);
    }

    private enum Completion {
        ACTIVE,
        ORDER_DELETED,
        CONTROLLER_OFFLINE
    }

    private void completeCompetingPlan(Completion when) {
        settings.maxCalculationsInFlightPerGrid = 2;
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.onSubmit = () -> cpu.craft("so-plastic");
        StableKey first = post("First", below("so-plastic", 164), fixed("so-plastic", 64));
        StableKey second = post("Second", below("so-plastic", 164), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(50);
        if (when == Completion.ORDER_DELETED) {
            engine.postDeletion(gridKey, first);
            tick(50);
        } else if (when == Completion.CONTROLLER_OFFLINE) {
            grid.controllerState(AEControllerState.NO_CONTROLLER);
            tick(SWEEP);
        }
        engine.jobEnded(grid, cpu);
        cpu.finish();
        grid.controllerState(AEControllerState.CONTROLLER_ONLINE);
        grid.stock("so-plastic", 164);
        grid.calculations.get(1).future.complete(new FakeJob(false));
        tick(SWEEP);
        assertEquals(1, grid.submissions.size());
        assertEquals(WAITING_FOR_STOCK, status(second));
        tick(MINUTE);
        assertEquals(IDLE, status(second));
    }

    @Test
    void recreatingTheLastOrderForAnOutputCannotReuseStockFromBeforeItsCompletion() {
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.stock("so-other", 500);
        grid.onSubmit = () -> cpu.craft("so-plastic");
        post("Other", below("so-other", 10), fixed("so-other", 64));
        StableKey first = post("First", below("so-plastic", 164), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(50);
        engine.postDeletion(gridKey, first);
        tick(50);
        engine.jobEnded(grid, cpu);
        cpu.finish();
        grid.stock("so-plastic", 164);
        StableKey replacement = post("Replacement", below("so-plastic", 164), fixed("so-plastic", 64));
        tick(50);
        assertEquals(1, grid.calculations.size());
        assertEquals(WAITING_FOR_STOCK, status(replacement));
        tick(MINUTE);
        assertEquals(IDLE, status(replacement));
    }

    @Test
    void twoOrdersForTheSameResourceSubmitOnlyOneJob() {
        settings.maxCalculationsInFlightPerGrid = 2;
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.onSubmit = () -> cpu.craft("so-plastic");
        StableKey first = post("First", below("so-plastic", 1000), fixed("so-plastic", 64));
        StableKey second = post("Second", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        assertEquals(2, grid.calculations.size());
        for (OrderGrid.Calculation calculation : grid.calculations) calculation.future.complete(new FakeJob(false));
        tick(1000);
        assertEquals(1, grid.submissions.size());
        assertEquals(CRAFTING, status(first));
        assertEquals(WAITING_FOR_CRAFTING, status(second));
        assertEquals(0, snapshot(second).craftingSince());
        engine.jobEnded(grid, cpu);
        cpu.finish();
        cpu.craft("so-plastic");
        tick(MINUTE);
        assertEquals(WAITING_FOR_CRAFTING, status(first), "A replacement job on the same CPU has a different owner");
        assertEquals(0, snapshot(first).craftingSince());
        assertEquals(64, snapshot(first).lastSubmittedAmount());
        assertEquals(1, grid.submissions.size());
    }

    @Test
    void editingAnOrderKeepsItsJobAndCooldownOnlyWhileTheCraftedResourceIsTheSame() {
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.stock("so-circuit", 100);
        grid.craftable("so-circuit");
        grid.onSubmit = () -> cpu.craft("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64), true, 3600);
        tick(0);
        tick(1000);
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(1000);
        long since = snapshot(order).craftingSince();
        assertEquals(CRAFTING, status(order));

        post(order, "Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 128), true, 3600);
        tick(0);
        assertEquals(CRAFTING, status(order));
        assertEquals(since, snapshot(order).craftingSince());
        assertEquals(1, grid.calculations.size());

        cpu.finish();
        tick(MINUTE);
        assertEquals(COOLDOWN, status(order));
        post(order, "Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 32), true, 3600);
        tick(0);
        assertEquals(COOLDOWN, status(order));
        assertEquals(1, grid.calculations.size());

        post(order, "Keep circuit", below("so-circuit", 1000), fixed("so-circuit", 16), true, 3600);
        tick(0);
        tick(1000);
        assertEquals(CALCULATING, status(order), "Another resource starts from a clean state");
        assertEquals(16, grid.calculations.get(1).amount);
    }

    @Test
    void blockedCalculationDoesNotSummarizeAnOfflineGrid() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        assertEquals(CALCULATING, status(order));

        grid.controllerState(AEControllerState.NO_CONTROLLER);
        FakeJob blocked = new FakeJob(true);
        grid.calculations.get(0).future.complete(blocked);
        tick(0);
        assertEquals(0, blocked.summaries, "Offline grid must not be read for a missing-ingredient summary");
        assertEquals(GRID_UNAVAILABLE, status(order));

        grid.controllerState(AEControllerState.CONTROLLER_ONLINE);
        tick(SWEEP);
        assertEquals(BLOCKED_MISSING, status(order));
        assertEquals(StandingOrderReason.MISSING_INGREDIENTS, snapshot(order).reason());
        assertEquals(Collections.emptyList(), snapshot(order).missing());
        assertEquals(1, grid.calculations.size(), "Backoff still holds once the network returns");
    }

    @Test
    void manualRunReportsReadFailureWhenStockIsInvalidatedBeforeReadArrives() {
        grid.addCpu();
        grid.stock("so-plastic", 1000);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 100), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        assertEquals(IDLE, status(order));

        grid.failReads = true;
        engine.requestRun(gridKey, order);
        tick(30_000);
        tick(0);
        assertEquals(WAITING_FOR_STOCK, status(order));
        assertEquals(StandingOrderReason.READ_FAILED, snapshot(order).reason());
    }

    @Test
    void aJobOfAnotherResourceIsForgottenWhenAnOrderIsRedirected() {
        OrderGrid.Cpu cpu = grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        grid.stock("so-circuit", 100);
        grid.craftable("so-circuit");
        grid.onSubmit = () -> cpu.craft("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        grid.calculations.get(0).future.complete(new FakeJob(false));
        tick(1000);
        assertEquals(CRAFTING, status(order));
        post(order, "Keep circuit", below("so-circuit", 1000), fixed("so-circuit", 16), true, 0);
        tick(0);
        tick(1000);
        assertEquals(WAITING_FOR_CPU, status(order));
        assertEquals(0, snapshot(order).craftingSince());
    }

    @Test
    void replacingTheNativeNetworkDuringACalculationCancelsItAndRestartsOnTheNewOne() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        OrderGrid.Calculation first = grid.calculations.get(0);

        OrderGrid replacement = new OrderGrid();
        replacement.addCpu();
        replacement.stock("so-plastic", 100);
        replacement.craftable("so-plastic");
        GRID_IDENTITIES.controllerValidated(replacement);
        assertEquals(gridKey, GRID_IDENTITIES.getKey(replacement));
        ae = TestGridFixtures.ae(replacement);
        tick(SWEEP);
        assertTrue(first.future.isCancelled(), "A calculation of another native network object is obsolete");
        tick(1000);
        tick(1000);
        assertEquals(CALCULATING, status(order));
        assertEquals(1, replacement.storageReads, "Use the replacement network's first sample");
        assertEquals(1, replacement.calculations.size());
        assertSame(replacement, replacement.calculations.get(0).grid);
    }

    @Test
    void anEditClearsTheBackoffOfTheFailureItMayHaveFixed() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        grid.calculations.get(0).future.complete(new FakeJob(true));
        tick(0);
        assertEquals(BLOCKED_MISSING, status(order));
        post(order, "Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 32), true, 0);
        tick(0);
        assertEquals(CALCULATING, status(order));
        assertEquals(32, grid.calculations.get(1).amount);
    }

    @Test
    void renamingAnOrderKeepsItsRunningCalculationAndTheNewNameIsUsedForTheSubmission() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        assertEquals(CALCULATING, status(order));
        OrderGrid.Calculation calculation = grid.calculations.get(0);
        post(order, "Renamed", below("so-plastic", 1000), fixed("so-plastic", 64), true, 0);
        tick(0);
        assertEquals(CALCULATING, status(order));
        assertFalse(calculation.future.isCancelled());
        assertEquals(1, grid.calculations.size());
        calculation.future.complete(new FakeJob(false));
        tick(0);
        assertEquals("Renamed", grid.submissions.get(0).requester.orderName());
    }

    @Test
    void renamingAnOrderKeepsTheBackoffOfItsFailureButAnyOtherEditClearsIt() {
        grid.addCpu();
        grid.stock("so-plastic", 100);
        grid.craftable("so-plastic");
        StableKey order = post("Keep plastic", below("so-plastic", 1000), fixed("so-plastic", 64));
        tick(0);
        tick(1000);
        grid.calculations.get(0).future.complete(new FakeJob(true));
        tick(0);
        assertEquals(BLOCKED_MISSING, status(order));
        post(order, "Renamed", below("so-plastic", 1000), fixed("so-plastic", 64), true, 0);
        tick(0);
        tick(1000);
        assertEquals(BLOCKED_MISSING, status(order));
        assertEquals(1, grid.calculations.size(), "The backoff still holds");
        post(order, "Renamed", below("so-plastic", 1000), fixed("so-plastic", 32), true, 0);
        tick(0);
        assertEquals(CALCULATING, status(order));
        assertEquals(2, grid.calculations.size());
        assertEquals(32, grid.calculations.get(1).amount);
    }

    private static final class Variant extends ItemIdentityRequestTest.Resource {

        private final int variant;

        private Variant(String id, long quantity, int variant) {
            super(id, quantity, false);
            this.variant = variant;
        }

        @Override
        public @NotNull IAEKey web$copyIdentity() {
            return new Variant(id, 0, variant);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Variant && id.equals(((Variant) other).id) && variant == ((Variant) other).variant;
        }

        @Override
        public int hashCode() {
            return id.hashCode();
        }
    }

    // ----- Fixtures -----

    private void tick(long millis) {
        now += millis;
        engine.applyPosted(now);
        coordinator.tick(ae, now);
        engine.tick(now);
    }

    /** Advances only the engine, so that what the tracking coordinator does with the network does not interfere. */
    private void engineTick(long millis) {
        now += millis;
        engine.tick(now);
    }

    private @NotNull StandingOrderStatus status(StableKey order) {
        return snapshot(order).status();
    }

    private @NotNull StandingOrderSnapshot snapshot(StableKey order) {
        StandingOrderSnapshot snapshot = engine.snapshot(order);
        assertNotNull(snapshot, "The order has not been evaluated");
        return snapshot;
    }

    private static StableKey key(String id) {
        return new ItemIdentityRequestTest.Resource(id, 0, false).web$getKey();
    }

    private static Condition below(String id, long amount) {
        return new Condition.Not(new Condition.StockAtLeast(key(id), amount));
    }

    private static CraftAction fixed(String id, long batch) {
        return new CraftAction(key(id), new AmountPolicy.Fixed(batch), PLAIN, CpuTarget.any());
    }

    /** An order whose stock never reaches its target. */
    private StableKey postDeficit(String id) {
        grid.stock(id, 100);
        grid.craftable(id);
        return post(id, below(id, 1000), fixed(id, 64));
    }

    /** Native completion is reported while the CPU still exposes its output. */
    private void end(OrderGrid.Cpu cpu) {
        engine.jobEnded(grid, cpu);
        cpu.finish();
    }

    private StableKey post(String name, Condition trigger, CraftAction action) {
        return post(name, trigger, action, true, 0);
    }

    private StableKey post(String name, Condition trigger, CraftAction action, boolean enabled, long cooldown) {
        StableKey order = StableKey.random();
        post(order, name, trigger, action, enabled, cooldown);
        return order;
    }

    private void post(StableKey order, String name, Condition trigger, CraftAction action, boolean enabled,
        long cooldown) {
        engine.post(
            gridKey,
            new StandingOrderStore.Valid(
                order,
                0,
                "admin",
                new StandingOrderDefinition(name, enabled, trigger, action, cooldown)));
    }

    private static final class FakeJob implements IAECraftingJob {

        private final boolean simulation;
        private final List<ICraftingPlanSummaryEntry> entries;
        private long bytes;
        private int summaries;
        private boolean summaryFails;
        private Runnable onSimulation = () -> {};

        private FakeJob(boolean simulation, ICraftingPlanSummaryEntry... entries) {
            this.simulation = simulation;
            this.entries = Arrays.asList(entries);
        }

        @Override
        public boolean web$isSimulation() {
            onSimulation.run();
            return simulation;
        }

        @Override
        public long web$getByteTotal() {
            return bytes;
        }

        @Override
        public ICraftingPlanSummary web$generateSummary(IAEGrid grid) {
            summaries++;
            if (!simulation) throw new AssertionError("Only a blocked calculation is summarized");
            if (summaryFails) throw new IllegalStateException("Native summary failed");
            return () -> entries;
        }
    }

    /**
     * A network with controllable stock, craftable resources, emitters and crafting CPUs that records what is asked of
     * it.
     */
    private static final class OrderGrid extends TestGridFixtures.TestGrid implements IAECraftingGrid, IAEStorageGrid {

        private static final class Calculation {

            private final IAEGrid grid;
            private final IAEKey resource;
            private final long amount;
            private final CraftingOptions options;
            // GTNH CraftingJobV2 is its own Future. Even CANCELLED returns a job from untimed get().
            private final CompletableFuture<IAECraftingJob> future = new CompletableFuture<>() {

                @Override
                public IAECraftingJob get() throws InterruptedException, ExecutionException {
                    return isCancelled() ? new FakeJob(false) : super.get();
                }
            };

            private Calculation(IAEGrid grid, IAEKey resource, long amount, CraftingOptions options) {
                this.grid = grid;
                this.resource = resource;
                this.amount = amount;
                this.options = options;
            }
        }

        @Desugar
        private record Submission(IAECraftingJob job, @Nullable ICraftingCPUCluster target, CraftingSource source,
            CraftingRequester requester) {}

        private final class Cpu implements ICraftingCPUCluster {

            private final StableKey key = TestGridFixtures.key(930000L + cpus.size());
            private boolean busy;
            private boolean acceptsPlayerJobs = true;
            private CpuSelectionMode mode;
            private long storage;
            private @Nullable IAEGenericStack finalOutput;
            private boolean cancelled;

            private void craft(String id) {
                busy = true;
                finalOutput = new ItemIdentityRequestTest.Resource(id, 1, false);
            }

            private void finish() {
                busy = false;
                finalOutput = null;
            }

            @Override
            public @NotNull StableKey web$getKey() {
                return key;
            }

            @Override
            public boolean web$isValidForGrid(@NotNull IAEGrid grid) {
                return true;
            }

            @Override
            public String web$getName() {
                return "CPU";
            }

            @Override
            public long web$getAvailableStorage() {
                return storage;
            }

            @Override
            public long web$getUsedStorage() {
                return 0;
            }

            @Override
            public long web$getCoProcessors() {
                return 0;
            }

            @Override
            public boolean web$isBusy() {
                return busy;
            }

            @Override
            public boolean web$acceptsMachineOrders() {
                return !busy && mode != null && mode.acceptsMachineJobs();
            }

            @Override
            public boolean web$acceptsPlayerJobs() {
                return acceptsPlayerJobs;
            }

            @Override
            public @Nullable CpuSelectionMode web$getSelectionMode() {
                return mode;
            }

            @Override
            public void web$cancel() {
                cancelled = true;
            }

            @Override
            public IAEGenericStack web$getFinalOutput() {
                return finalOutput;
            }

            @Override
            public void web$getItemLists(@NotNull IStackList active, @NotNull IStackList pending,
                @NotNull IStackList stored) {
                throw new AssertionError("Standing orders never read CPU contents");
            }

            @Override
            public IStackList web$getWaitingFor() {
                throw new AssertionError("Standing orders never read CPU contents");
            }
        }

        private final List<ItemIdentityRequestTest.Resource> stock = new ArrayList<>();
        private final Set<IAEKey> craftable = new HashSet<>();
        private final Set<IAEKey> emitters = new HashSet<>();
        private final List<Cpu> cpus = new ArrayList<>();
        private final List<Calculation> calculations = new ArrayList<>();
        private final List<Submission> submissions = new ArrayList<>();
        private @Nullable Runnable onSubmit;
        private @Nullable String submitError;
        private boolean failReads;
        private int storageReads;
        private boolean cpuListUnavailable;
        private int cpuReads;
        private int recipeQueries;
        private int emitterQueries;
        private int pathingProbes;
        private @Nullable StorageCapture capture;

        private OrderGrid() {
            super(920001, false, AEControllerState.CONTROLLER_ONLINE);
        }

        private Cpu addCpu() {
            Cpu cpu = new Cpu();
            cpus.add(cpu);
            return cpu;
        }

        private void stock(String id, long quantity) {
            stock.removeIf(row -> row.id.equals(id));
            stock.add(new ItemIdentityRequestTest.Resource(id, quantity, false));
        }

        private void stockRow(ItemIdentityRequestTest.Resource row) {
            stock.add(row);
        }

        private void invalidateTopology() {
            StorageCapture active = web$getStorageCapture();
            assertNotNull(active);
            active.invalidateTerminal();
        }

        private void craftable(String id) {
            craftable.add(new ItemIdentityRequestTest.Resource(id, 0, true));
        }

        @Override
        public IAECraftingGrid web$getCraftingGrid() {
            return this;
        }

        @Override
        public IAEPathingGrid web$getPathingGrid() {
            pathingProbes++;
            return super.web$getPathingGrid();
        }

        @Override
        public IAEStorageGrid web$getStorageGrid() {
            return this;
        }

        @Override
        public boolean web$isCurrentlyCraftable(IAEKey key) {
            recipeQueries++;
            return craftable.contains(key);
        }

        @Override
        public boolean web$canEmitFor(IAEKey key) {
            emitterQueries++;
            return emitters.contains(key);
        }

        @Override
        public int web$getCPUCount() {
            return cpus.size();
        }

        @Override
        public Set<ICraftingCPUCluster> web$getCPUs() {
            cpuReads++;
            if (cpuListUnavailable) throw new IllegalStateException("CPU list unavailable");
            return new LinkedHashSet<>(cpus);
        }

        @Override
        public Future<IAECraftingJob> web$beginCraftingJob(IAEGrid grid, IAEKey key, long amount,
            @NotNull CraftingOptions options) {
            Calculation calculation = new Calculation(grid, key, amount, options);
            calculations.add(calculation);
            return calculation.future;
        }

        @Override
        public @Nullable String web$submitJob(@NotNull IAECraftingJob job, @Nullable ICraftingCPUCluster target,
            @NotNull IAEGrid grid, @NotNull CraftingSource source) {
            submissions.add(new Submission(job, target, source, CraftingRequesterContext.resolve(null)));
            if (submitError != null) return submitError;
            if (onSubmit != null) onSubmit.run();
            return null;
        }

        @Override
        public Set<IAEKey> web$getCraftables(Function<IAEKey, Boolean> filter) {
            return Collections.unmodifiableSet(craftable);
        }

        @Override
        public IStackList web$getStorageList() {
            storageReads++;
            if (failReads) throw new IllegalStateException("Native read failed");
            List<IAEGenericStack> rows = new ArrayList<>(stock);
            return new IStackList() {

                @Override
                public long web$getAmount(IAEKey key) {
                    long total = 0;
                    for (ItemIdentityRequestTest.Resource row : stock) if (row.equals(key)) total += row.quantity;
                    return total;
                }

                @Override
                public Iterable<IAEGenericStack> web$stacks() {
                    return rows;
                }
            };
        }

        @Override
        public IAEMeInventoryItem web$getInventory() {
            throw new AssertionError("Standing orders never read the inventory");
        }

        @Override
        public @Nullable StorageCapture web$getStorageCapture() {
            return capture;
        }

        @Override
        public void web$setStorageCapture(@Nullable StorageCapture value) {
            capture = value;
        }
    }
}
