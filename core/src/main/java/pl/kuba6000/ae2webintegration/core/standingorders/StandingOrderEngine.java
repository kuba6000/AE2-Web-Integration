package pl.kuba6000.ae2webintegration.core.standingorders;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.MINUTES;
import static java.util.concurrent.TimeUnit.SECONDS;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.OptionalLong;
import java.util.Queue;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

import pl.kuba6000.ae2webintegration.core.AE2Controller;
import pl.kuba6000.ae2webintegration.core.api.CraftingSource;
import pl.kuba6000.ae2webintegration.core.api.ServerCapability;
import pl.kuba6000.ae2webintegration.core.config.ConfigSettings;
import pl.kuba6000.ae2webintegration.core.grid.GridFilter;
import pl.kuba6000.ae2webintegration.core.grid.GridPersistentData;
import pl.kuba6000.ae2webintegration.core.grid.GridSettingsData;
import pl.kuba6000.ae2webintegration.core.identity.GridIdentityRegistry;
import pl.kuba6000.ae2webintegration.core.identity.ItemIdentityRegistry;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.interfaces.IAECraftingJob;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEKey;
import pl.kuba6000.ae2webintegration.core.interfaces.ICraftingCPUCluster;
import pl.kuba6000.ae2webintegration.core.interfaces.ICraftingPlanSummaryEntry;
import pl.kuba6000.ae2webintegration.core.interfaces.IIdentityHolder;
import pl.kuba6000.ae2webintegration.core.interfaces.service.IAECraftingGrid;
import pl.kuba6000.ae2webintegration.core.standingorders.StandingOrderState.ActiveCraft;
import pl.kuba6000.ae2webintegration.core.standingorders.StandingOrderState.Cause;
import pl.kuba6000.ae2webintegration.core.tracking.CraftingRequesterContext;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceDescriptor;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceSnapshot;
import pl.kuba6000.ae2webintegration.core.tracking.StockObservationListener;
import pl.kuba6000.ae2webintegration.core.tracking.StorageTrackingCoordinator;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageObservation;

/**
 * Runs the stored standing orders on the server thread: evaluates each network's orders whenever a complete stock
 * read of it arrives, calculates and submits crafting jobs and follows them until they leave their CPU.
 * <p>
 * Polling running calculations only checks readiness; completed calculations and queued orders share an evaluation
 * budget, checked between orders. A single native operation can exceed it. The native state of a network
 * (availability, the settings switches, the stock lease) is
 * read on demand: when a stock read arrives, when a command concerns the network, before an order is evaluated, and
 * by a sweep every 5 s that notices changes nothing else would. A network that is only briefly unavailable blocks
 * starting and submitting while it is away and loses nothing; everything it had read or calculated is dropped only
 * when the native network object was replaced, when it was switched off, or when no stock read arrived for longer
 * than its sample interval.
 * <p>
 * Everything except {@link #post}, {@link #postDeletion}, {@link #requestRun} and {@link #snapshot} is server-thread
 * only; those four are the boundary to HTTP threads and never touch engine state. The engine creates itself as the
 * coordinator's stock listener and keeps a stock lease for every network with an enabled order whose stock tracking is
 * off. {@link #close} cancels every calculation and clears all state.
 */
public final class StandingOrderEngine implements StockObservationListener, AutoCloseable {

    private static final Logger LOG = LogManager.getLogger("ae2webintegration");
    /** Release the network's calculation slot if a native plan never completes. */
    private static final long CALCULATION_TIMEOUT_MILLIS = MINUTES.toMillis(5);
    /** How often every network is looked at even when nothing happened to it. */
    public static final long SWEEP_MILLIS = SECONDS.toMillis(5);
    /** A stock read may arrive this late after its interval before the stock it delivered is considered stale. */
    private static final long STALE_GRACE_MILLIS = SECONDS.toMillis(30);
    /** Missing ingredients published with a blocked order, largest first. */
    private static final int MAX_MISSING = 5;

    private final StorageTrackingCoordinator coordinator;
    private final GridIdentityRegistry identities;
    private final Supplier<ConfigSettings.StandingOrders> settings;
    private final Supplier<Map<ServerCapability, Boolean>> capabilities;
    private final LongSupplier nanoClock;

    private final Queue<Command> inbox = new ConcurrentLinkedQueue<>();
    private final Map<StableKey, StandingOrderSnapshot> snapshots = new ConcurrentHashMap<>();

    private final Map<StableKey, GridState> grids = new LinkedHashMap<>();
    private final Map<StableKey, StandingOrderState> orders = new HashMap<>();
    private final Set<StandingOrderState> work = new LinkedHashSet<>();
    private final Set<StandingOrderState> ready = new LinkedHashSet<>();
    private final Set<GridState> changedDefinitions = new LinkedHashSet<>();
    private final NavigableSet<StandingOrderState> timers = new TreeSet<>(
        Comparator.comparingLong((StandingOrderState order) -> order.wakeAt)
            .thenComparing(order -> order.key.toString()));
    private final Set<StandingOrderState> calculating = new LinkedHashSet<>();
    private final Map<StableKey, StandingOrderCpuView> cpuViews = new HashMap<>();
    private ConfigSettings.StandingOrders config;
    private int calculationLimit;
    private long epoch;
    private long nextSweep;
    private @Nullable Map<ServerCapability, Boolean> tickCapabilities;
    private @Nullable String lastTickFailure;

    /**
     * @param coordinator  supplies stock reads; the engine registers as its listener
     * @param settings     read every tick, so a reloaded configuration applies at once
     * @param capabilities server capabilities, read at most once per tick
     * @param nanoClock    measures the per-tick budget
     */
    public StandingOrderEngine(@NotNull StorageTrackingCoordinator coordinator,
        @NotNull GridIdentityRegistry identities, @NotNull Supplier<ConfigSettings.StandingOrders> settings,
        @NotNull Supplier<Map<ServerCapability, Boolean>> capabilities, @NotNull LongSupplier nanoClock) {
        this.coordinator = coordinator;
        this.identities = identities;
        this.settings = settings;
        this.capabilities = capabilities;
        this.nanoClock = nanoClock;
        config = settings.get();
        calculationLimit = config.maxCalculationsInFlightPerGrid;
        coordinator.setStockListener(this);
    }

    // ----- Boundary to other threads -----

    // The engine applies posts in arrival order and never consults the store, so a caller must post each order's
    // changes in the order the store committed them; StandingOrderEditor does this for HTTP changes.

    /** Adds an order or replaces its definition; a stored order that cannot be decoded is posted as invalid. */
    public void post(@NotNull StableKey grid, @NotNull StandingOrderStore.Entry entry) {
        inbox.add(new Define(grid, entry));
    }

    /** Removes an order and cancels its calculation. */
    public void postDeletion(@NotNull StableKey grid, @NotNull StableKey order) {
        inbox.add(new Delete(grid, order));
    }

    /**
     * Asks for a check of the order now: its cooldown and backoff are skipped and its network is read once more. The
     * usual conditions still decide whether anything is crafted.
     */
    public void requestRun(@NotNull StableKey grid, @NotNull StableKey order) {
        inbox.add(new RunNow(grid, order));
    }

    /** Latest published state of the order; null before the engine evaluated it once, or when it does not exist. */
    public @Nullable StandingOrderSnapshot snapshot(@NotNull StableKey order) {
        return snapshots.get(order);
    }

    // ----- Stock feed (server thread, called by the coordinator) -----

    @Override
    public void stockObserved(@NotNull StableKey grid, @NotNull StorageObservation observation) {
        GridState state = grids.get(grid);
        // A scheduled sample can arrive between applying an activation and syncing its feed.
        // The pending sync drops the sample if the network is switched off.
        if (state == null || !state.hasEnabledOrder() || state.feed == StockFeed.NONE && !state.pending) return;
        // The coordinator may detach its capture during a short outage while this baseline is still usable.
        ItemIdentityRegistry.Listing retained = AE2Controller.itemIdentities.beginListing(state);
        Map<StableKey, Long> quantities = new HashMap<>();
        for (StorageObservation.Row row : observation.rows()) {
            if (!state.referenced.contains(row.itemKey())) continue;
            quantities.put(row.itemKey(), row.quantity());
            retained.retain(row.itemKey());
        }
        retained.commit();
        // Absence means zero stock, but may also mean a lost recipe or an ambiguous identity.
        // Compare each shared reference once, before filling in those zeros.
        Set<StableKey> changed = new HashSet<>();
        for (StableKey resource : state.referenced) {
            Long current = quantities.putIfAbsent(resource, 0L);
            if (current == null || state.baseline == null || !current.equals(state.baseline.quantities.get(resource)))
                changed.add(resource);
        }
        state.baseline = new StockBaseline(observation.observedAt(), quantities);
        state.finishedOutputs.clear();
        state.stockFailed = false;
        state.readWanted = false;
        state.pending = true;
        for (StandingOrderState order : state.orders) {
            order.waitingForManualRead = false;
            if (!order.enabled()) continue;
            // Only a false trigger decided by stock alone can reuse its result. CPU capacity, missing
            // patterns, active jobs and retries may change independently of the stored quantities.
            if (order.idleOnStock && Collections.disjoint(changed, order.resources)) {
                publish(order, state);
            } else {
                enqueue(order);
            }
        }
    }

    @Override
    public void stockInvalidated(@NotNull StableKey grid) {
        GridState state = grids.get(grid);
        if (state == null || !state.hasEnabledOrder()) return;
        state.clearBaseline();
        // A fresh read may arrive before syncGrid runs. It cannot validate plans from the old topology.
        state.discardPlans = true;
        state.stockFailed = true;
        state.readWanted = true;
        state.pending = true;
    }

    /** Native completion/cancellation can fire before AE2 clears the CPU. Check its followers on the server tick. */
    public void jobEnded(@Nullable IAEGrid live, @NotNull ICraftingCPUCluster cpu) {
        if (live == null || grids.isEmpty()) return;
        GridState grid = grids.get(identities.getBoundKey(live));
        if (grid == null) return;
        boolean enabled = grid.hasEnabledOrder();
        // A ready plan can run before followers, and the submitting order may already be gone.
        // Native completion normally fires while the CPU still exposes its output.
        StableKey output = null;
        try {
            if (enabled) output = StandingOrderCpuView.finalOutput(cpu);
        } catch (RuntimeException unavailable) {
            // Fall back to the last observed followers. Never interrupt native completion.
        }
        // A definition can disappear and be recreated while the same sample is still in use.
        if (output != null && (grid.referenced.contains(output)
            || grid.baseline != null && grid.baseline.quantities.containsKey(output))) {
            grid.finishedOutputs.add(output);
        }
        for (StandingOrderState order : grid.orders) {
            ActiveCraft active = order.activeCraft();
            if (active == null || order.definition == null) continue;
            // Detach even while every order is disabled. The same CPU may be reused for another job.
            if (!active.detach(cpu) || !enabled) continue;
            StableKey resource = order.definition.action()
                .resource();
            if (output == null) grid.finishedOutputs.add(resource);
            else if (!output.equals(resource)) continue;
            if (order.definition.enabled()) enqueue(order);
        }
    }

    // ----- Tick (server thread) -----

    /**
     * Applies the posted changes now, so that a stock read the coordinator takes before {@link #tick} in the same
     * server tick already finds the orders it is for, as at server start.
     */
    public void applyPosted(long nowMillis) {
        guarded("inbox", () -> drainInbox(nowMillis));
    }

    /**
     * Applies posted changes, follows calculations and evaluates what is due within the configured budget. Call after
     * {@link StorageTrackingCoordinator#tick} with the same time.
     */
    public void tick(long nowMillis) {
        guarded("settings", () -> config = settings.get());
        boolean capacityIncreased = config.maxCalculationsInFlightPerGrid > calculationLimit;
        calculationLimit = config.maxCalculationsInFlightPerGrid;
        tickCapabilities = null;
        epoch++;
        guarded("inbox", () -> drainInbox(nowMillis));
        boolean sweep = nowMillis >= nextSweep;
        if (sweep) nextSweep = nowMillis + SWEEP_MILLIS;
        for (Iterator<GridState> iterator = grids.values()
            .iterator(); iterator.hasNext();) {
            GridState grid = iterator.next();
            // Unloaded networks retain their identity. Only a permanent retirement ends their orders.
            if (sweep && !identities.containsIdentity(grid.key)) {
                iterator.remove();
                stopStockFeed(grid);
                for (StandingOrderState order : grid.orders) removeOrder(order);
                continue;
            }
            if (sweep || grid.pending) guarded("grid sync", () -> syncGrid(grid, nowMillis));
            if (capacityIncreased) wakeCalculation(grid);
        }
        guarded("calculations", () -> pollCalculations(nowMillis));
        guarded("timers", () -> fireTimers(nowMillis));
        guarded("evaluation", () -> runWork(nowMillis));
        cpuViews.clear();
    }

    /**
     * The server tick rethrows whatever escapes it, so a failure in one phase must neither stop the server nor skip
     * the other phases. Each distinct failure is logged once until a different one occurs.
     */
    private void guarded(String phase, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException failure) {
            String cause = phase + ": " + describe(failure);
            if (!cause.equals(lastTickFailure)) LOG.error("Standing orders failed in {}", cause, failure);
            lastTickFailure = cause;
        }
    }

    /** Cancels every calculation, releases all leases and forgets every order. */
    @Override
    public void close() {
        for (StandingOrderState order : orders.values()) dropCalculation(order);
        for (GridState grid : grids.values()) stopStockFeed(grid);
        coordinator.setStockListener(null);
        inbox.clear();
        grids.clear();
        orders.clear();
        work.clear();
        ready.clear();
        changedDefinitions.clear();
        timers.clear();
        calculating.clear();
        cpuViews.clear();
        snapshots.clear();
    }

    private void drainInbox(long now) {
        Command command;
        while ((command = inbox.poll()) != null) {
            Command posted = command;
            // One bad command must not hold back the ones behind it.
            guarded("command", () -> apply(posted, now));
        }
        // On startup many definitions arrive together. Rebuild each affected network's demand once,
        // before the coordinator can deliver its next stock observation.
        for (GridState grid : changedDefinitions) {
            grid.refresh();
            if (!grid.hasEnabledOrder()) stopStockFeed(grid);
            else if (grid.feed == StockFeed.NONE) grid.pending = true;
            else if (grid.availability == Availability.ACTIVE && grid.baseline != null
                && !grid.baseline.covers(grid.referenced)) {
                    coordinator.requestStockRead(grid.key);
                }
        }
        changedDefinitions.clear();
    }

    private void apply(Command command, long now) {
        if (command instanceof Define define) define(define.grid(), define.entry(), now);
        else if (command instanceof Delete delete) delete(delete.grid(), delete.order());
        else runNow(((RunNow) command).grid(), ((RunNow) command).order());
    }

    private void define(StableKey gridKey, StandingOrderStore.Entry entry, long now) {
        // Historical rows can outlive the last controller, including across world restarts.
        if (!identities.containsIdentity(gridKey)) return;
        GridState grid = grids.computeIfAbsent(gridKey, GridState::new);
        StandingOrderState order = orders.get(entry.key());
        if (order == null) {
            order = new StandingOrderState(entry.key(), gridKey);
            orders.put(entry.key(), order);
            grid.orders.add(order);
        }
        if (!order.define(entry, now)) return;
        cancelCalculation(order, now);
        changedDefinitions.add(grid);
        enqueue(order);
    }

    private void removeOrder(StandingOrderState order) {
        dropCalculation(order);
        schedule(order, 0);
        ready.remove(order);
        work.remove(order);
        orders.remove(order.key);
        snapshots.remove(order.key);
    }

    private void delete(StableKey gridKey, StableKey orderKey) {
        StandingOrderState order = orders.get(orderKey);
        if (order == null || !order.grid.equals(gridKey)) return;
        removeOrder(order);
        GridState grid = grids.get(gridKey);
        grid.orders.remove(order);
        grid.waitingCalculations.remove(order);
        wakeCalculation(grid);
        if (grid.orders.isEmpty()) {
            stopStockFeed(grid);
            grids.remove(gridKey);
            changedDefinitions.remove(grid);
            cpuViews.remove(gridKey);
        } else {
            changedDefinitions.add(grid);
        }
    }

    private void runNow(StableKey gridKey, StableKey orderKey) {
        StandingOrderState order = orders.get(orderKey);
        GridState grid = grids.get(gridKey);
        if (order == null || grid == null || !order.grid.equals(gridKey)) return;
        if (!order.enabled()) return;
        order.requestRun();
        // Posted before the tick, Run may follow a switch change that the last sync could not have seen.
        if (grid.availability == Availability.ACTIVE) coordinator.requestStockRead(gridKey);
        else {
            grid.pending = true;
            grid.readWanted = true;
        }
    }

    /**
     * Follows the network's availability, its switches and its stock lease. Only a switched-off network, a replaced
     * native network and stock that is older than its feed allows end what the network's orders hold; a network
     * that is merely unavailable keeps everything and only blocks starting and submitting while it is away.
     */
    private void syncGrid(GridState grid, long now) {
        grid.syncedEpoch = epoch;
        grid.pending = false;
        IAEGrid live = identities.getGrid(grid.key);
        GridPersistentData data = identities.getPersistentData(grid.key);
        GridSettingsData settings = data == null ? null : data.getSettings();
        if (settings != null) grid.intervalMillis = SECONDS.toMillis(settings.getStockSampleIntervalSeconds());
        Availability next = availability(settings, live);
        boolean changed = grid.availability != next;
        grid.availability = next;
        boolean replaced = grid.bindIfActive(live);
        boolean switchedOff = changed && next == Availability.SWITCHED_OFF;
        boolean reset = replaced || switchedOff || staleStock(grid, now);

        // A new sample can arrive after invalidation but before this sync. Keep it and cancel only the old plans.
        boolean cancel = reset || grid.discardPlans;
        if (cancel) {
            for (StandingOrderState order : grid.orders) cancelCalculation(order, now);
            grid.discardPlans = false;
        }
        if (reset) {
            grid.clearBaseline();
            grid.stockFailed = false;
            grid.readWanted = true;
        }

        boolean wake = changed || cancel;
        if (!grid.hasEnabledOrder() || settings == null || next == Availability.SWITCHED_OFF) {
            wake |= grid.baseline != null;
            stopStockFeed(grid);
        } else {
            maintainStockFeed(grid, settings.isStorageTracked() ? StockFeed.TRACKED : StockFeed.LEASED);
        }
        if (!wake) return;
        for (StandingOrderState order : grid.orders) {
            if (order.enabled()) enqueue(order);
        }
    }

    private Availability availability(@Nullable GridSettingsData settings, @Nullable IAEGrid live) {
        if (settings == null) return Availability.UNAVAILABLE;
        if (!config.enabled || !settings.isStandingOrdersEnabled()) return Availability.SWITCHED_OFF;
        if (live == null) return Availability.UNAVAILABLE;
        try {
            return GridFilter.isUsable(live) ? Availability.ACTIVE : Availability.UNAVAILABLE;
        } catch (RuntimeException unavailable) {
            return Availability.UNAVAILABLE;
        }
    }

    private boolean staleStock(GridState grid, long now) {
        StockBaseline baseline = grid.baseline;
        return baseline != null && (now - baseline.observedAt > grid.intervalMillis + STALE_GRACE_MILLIS
            || coordinator.stockTopologyChanged(grid.key));
    }

    /** Use scheduled history samples when possible; otherwise lease a feed just for the enabled orders. */
    private void maintainStockFeed(GridState grid, StockFeed next) {
        if (grid.feed != next) {
            if (grid.feed == StockFeed.NONE && grid.baseline == null) grid.readWanted = true;
            if (next == StockFeed.LEASED) coordinator.leaseStock(grid.key);
            else if (grid.feed == StockFeed.LEASED) coordinator.releaseStock(grid.key);
            grid.feed = next;
        }
        if (grid.readWanted && grid.availability == Availability.ACTIVE) {
            grid.readWanted = false;
            coordinator.requestStockRead(grid.key);
        }
    }

    /** Releases extra reads even when normal tracking supplies the stock. */
    private void stopStockFeed(GridState grid) {
        coordinator.releaseStock(grid.key);
        grid.feed = StockFeed.NONE;
        grid.clearBaseline();
        grid.readWanted = false;
    }

    private void pollCalculations(long now) {
        for (StandingOrderState order : calculating) {
            if (ready.contains(order)) continue;
            Future<IAECraftingJob> future = order.calculation;
            if (future != null && (future.isDone() || now - order.calculationStartedAt >= CALCULATION_TIMEOUT_MILLIS)) {
                work.remove(order);
                ready.add(order);
            }
        }
    }

    /** Handles a ready calculation inside the same budget as its order's guards and submission. */
    private boolean completeCalculation(StandingOrderState order, GridState grid, StandingOrderDefinition definition,
        long now) {
        Future<IAECraftingJob> future = order.calculation;
        if (future == null) return true;
        if (!future.isDone()) {
            if (now - order.calculationStartedAt < CALCULATION_TIMEOUT_MILLIS) return true;
            LOG.warn("Calculation of standing order {} timed out", order.key);
            dropCalculation(order);
            order.fail(Cause.of(StandingOrderReason.CALCULATION_TIMED_OUT), now);
            if (grid.activeGrid() == null) order.setStatus(StandingOrderStatus.GRID_UNAVAILABLE, null, now);
            return false;
        }
        releaseCalculation(order, grid);
        // A cancelled native calculation may still return its partial plan from get().
        if (future.isCancelled()) {
            calculationFailed(order, grid, now);
            return false;
        }
        try {
            IAECraftingJob job = future.get();
            if (job.web$isSimulation() && !definition.action()
                .options()
                .ignoreMissing()) {
                order.fail(Cause.missing(missingIngredients(job, grid)), now);
                if (grid.activeGrid() == null) order.setStatus(StandingOrderStatus.GRID_UNAVAILABLE, null, now);
                return false;
            }
            order.job = job;
            return true;
        } catch (ExecutionException | RuntimeException failure) {
            LOG.warn("Calculation of standing order {} failed", order.key, failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread()
                .interrupt();
        }
        calculationFailed(order, grid, now);
        return false;
    }

    private void calculationFailed(StandingOrderState order, GridState grid, long now) {
        order.fail(Cause.of(StandingOrderReason.CALCULATION_FAILED), now);
        if (grid.activeGrid() == null) order.setStatus(StandingOrderStatus.GRID_UNAVAILABLE, null, now);
    }

    /**
     * The largest shortfalls, using the same native summary as the crafting plan endpoint. Legacy summaries simulate
     * inventory extraction for each plan entry. This runs once per blocked calculation; it does not schedule a stock
     * sample, but one large summary can exceed the evaluation budget.
     */
    private static List<ResourceSnapshot> missingIngredients(IAECraftingJob job, GridState grid) {
        IAEGrid live = grid.activeGrid();
        if (live == null) return Collections.emptyList();
        // Keep only five native entries, ordered by shortfall. Equal quantities retain summary order.
        List<ICraftingPlanSummaryEntry> largest = new ArrayList<>(MAX_MISSING);
        try {
            for (ICraftingPlanSummaryEntry entry : job.web$generateSummary(live)
                .web$getEntries()) {
                long amount = entry.web$getMissingAmount();
                if (amount <= 0) continue;
                int index = 0;
                while (index < largest.size() && largest.get(index)
                    .web$getMissingAmount() >= amount) index++;
                if (index == MAX_MISSING) continue;
                if (largest.size() == MAX_MISSING) largest.remove(MAX_MISSING - 1);
                largest.add(index, entry);
            }
            List<ResourceSnapshot> missing = new ArrayList<>(largest.size());
            for (ICraftingPlanSummaryEntry entry : largest) {
                IAEKey resource = entry.web$getWhat();
                StableKey exact = resource.web$getKey();
                // A native variant can lack an exact identity but still have a displayable base variant.
                ResourceDescriptor description = ResourceDescriptor.capture(resource, exact, missingBaseKey(resource));
                missing.add(new ResourceSnapshot(description, entry.web$getMissingAmount()));
            }
            return Collections.unmodifiableList(missing);
        } catch (RuntimeException unreadable) {
            LOG.warn("The missing ingredients of a standing order calculation could not be read", unreadable);
            return Collections.emptyList();
        }
    }

    private static @Nullable StableKey missingBaseKey(IAEKey resource) {
        try {
            return resource.web$getBaseKey();
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private void fireTimers(long now) {
        while (!timers.isEmpty()) {
            StandingOrderState order = timers.first();
            if (order.wakeAt > now) break;
            timers.pollFirst();
            order.wakeAt = 0;
            enqueue(order);
        }
    }

    /** Evaluates queued orders in arrival order until the tick budget is spent; at least one is always handled. */
    private void runWork(long now) {
        long deadline = nanoClock.getAsLong() + MILLISECONDS.toNanos(config.tickBudgetMillis);
        while (!ready.isEmpty() || !work.isEmpty()) {
            Iterator<StandingOrderState> queue = (ready.isEmpty() ? work : ready).iterator();
            StandingOrderState order = queue.next();
            queue.remove();
            evaluate(order, now);
            if (nanoClock.getAsLong() >= deadline) break;
        }
    }

    // ----- Evaluation (server thread) -----

    private void evaluate(StandingOrderState order, long now) {
        order.idleOnStock = false;
        GridState grid = grids.get(order.grid);
        try {
            evaluateChecked(order, grid, now);
        } catch (RuntimeException failure) {
            LOG.warn("Standing order {} failed unexpectedly", order.key, failure);
            cancelCalculation(order, now);
            order.fail(Cause.of(StandingOrderReason.UNEXPECTED_ERROR), now);
        }
        schedule(order, order.deadline(MINUTES.toMillis(config.longRunningJobMinutes)));
        if (!order.queued()) grid.waitingCalculations.remove(order);
        wakeCalculation(grid);
        publish(order, grid);
    }

    private void evaluateChecked(StandingOrderState order, GridState grid, long now) {
        StandingOrderDefinition definition = order.definition;
        if (definition == null) {
            order.setStatus(StandingOrderStatus.UNAVAILABLE, Cause.of(StandingOrderReason.INVALID_DEFINITION), now);
            return;
        }
        if (!definition.enabled()) {
            cancelCalculation(order, now);
            order.disable(now);
            return;
        }
        if (grid.syncedEpoch != epoch) syncGrid(grid, now);
        if (!completeCalculation(order, grid, definition, now)) return;
        IAEGrid live = grid.activeGrid();
        if (live == null) {
            if (grid.availability == Availability.SWITCHED_OFF) {
                cancelCalculation(order, now);
                order.setStatus(StandingOrderStatus.SWITCHED_OFF, null, now);
            } else {
                // A network that is away only blocks: a running calculation, a finished plan and a job keep going.
                order.setStatus(StandingOrderStatus.GRID_UNAVAILABLE, null, now);
            }
            return;
        }
        if (order.calculation != null) {
            checkCalculation(order, grid, live, definition, now);
            return;
        }
        IAECraftingJob plan = order.job;
        order.job = null;
        ActiveCraft active = order.activeCraft();
        if (plan == null && active != null) follow(order, grid, live, definition, active, now);
        else start(order, grid, live, definition, plan, now);
    }

    /** A running calculation continues unless a newer stock read shows that its trigger no longer holds. */
    private void checkCalculation(StandingOrderState order, GridState grid, IAEGrid live,
        StandingOrderDefinition definition, long now) {
        StockBaseline baseline = grid.baseline;
        if (baseline != null && baseline.observedAt > order.calculationBaselineAt) {
            order.calculationBaselineAt = baseline.observedAt;
            if (definition.trigger()
                .evaluate(new Input(grid, live, baseline)) == Truth.FALSE) {
                cancelCalculation(order, now);
                return;
            }
        }
        order.setStatus(StandingOrderStatus.CALCULATING, null, now);
    }

    private void follow(StandingOrderState order, GridState grid, IAEGrid live, StandingOrderDefinition definition,
        ActiveCraft craft, long now) {
        StableKey resource = definition.action()
            .resource();
        ICraftingCPUCluster followed = craft.cpu.get();
        if (followed != null && followed.web$isValidForGrid(live)
            && followed.web$isBusy()
            && resource.equals(StandingOrderCpuView.finalOutput(followed))) {
            order.stillCrafting(craft, now, MINUTES.toMillis(config.longRunningJobMinutes));
            return;
        }
        // An observer may be waiting for several CPUs. A submitted job belongs to its original CPU only.
        if (craft.submittedAt == 0 && waitForExistingCraft(order, cpuView(grid, live), resource, now)) return;
        boolean disabledWhileCrafting = order.finishCraft(craft, definition.cooldownSeconds(), now);
        // The completion callback already fenced the output until the next sample. Do not reinstate
        // that fence if evaluation ran out of budget and resumed after the sample arrived.
        if (grid.baseline == null || !craft.completionReported && grid.baseline.observedAt < now) {
            grid.finishedOutputs.add(resource);
        }
        if (disabledWhileCrafting && grid.finishedOutputs.contains(resource)) coordinator.requestStockRead(grid.key);
        start(order, grid, live, definition, null, now);
    }

    /**
     * Runs the guards in order and either begins a calculation or, when {@code plan} is the finished calculation of
     * this order, checks it again against the latest data and submits it. A plan that fails any guard is dropped.
     */
    private void start(StandingOrderState order, GridState grid, IAEGrid live, StandingOrderDefinition definition,
        @Nullable IAECraftingJob plan, long now) {
        CraftAction action = definition.action();
        StockBaseline baseline = stockForOrder(order, grid, action.resource(), now);
        if (baseline == null) return;
        IAEKey resource = resolveResource(order, definition, now);
        if (resource == null) return;
        long amount = requiredAmount(order, definition, new Input(grid, live, baseline), now);
        if (amount == 0) return;

        IAECraftingGrid crafting = live.web$getCraftingGrid();
        if (!canCraft(order, crafting, resource, now)) return;
        StandingOrderCpuView cpus = cpuView(grid, live);
        if (waitForExistingCraft(order, cpus, action.resource(), now)) return;
        StandingOrderReason unavailable = cpus
            .unavailable(action.cpu(), Boolean.TRUE.equals(capabilities().get(ServerCapability.CPU_SELECTION_MODE)));
        if (unavailable != null) {
            order.setStatus(StandingOrderStatus.WAITING_FOR_CPU, Cause.of(unavailable), now);
            return;
        }

        // Only a scaled target requires a smaller plan when its positive deficit shrinks.
        if (plan == null || action.amount() instanceof AmountPolicy.FillToRatio && order.plannedAmount > amount) {
            beginCalculation(order, grid, baseline, definition, live, crafting, resource, amount, now);
        } else {
            submit(order, definition, live, crafting, plan, cpus, now);
        }
    }

    private @Nullable StockBaseline stockForOrder(StandingOrderState order, GridState grid, StableKey output,
        long now) {
        // Another order's edit or a timer can wake this one before a throttled manual read arrives.
        if (order.waitingForManualRead) {
            Cause cause = grid.stockFailed ? Cause.of(StandingOrderReason.READ_FAILED) : null;
            order.setStatus(StandingOrderStatus.WAITING_FOR_STOCK, cause, now);
            return null;
        }
        if (order.coolingDown(now)) return null;
        StockBaseline baseline = grid.baseline;
        if (baseline == null && grid.stockFailed) {
            order.waitForStock(StandingOrderReason.READ_FAILED, now);
            return null;
        }
        // A job that just left its CPU may still be missing from older reads, and would be ordered again.
        if (grid.finishedOutputs.contains(output)) {
            order.waitForStock(StandingOrderReason.WAITING_FRESH_READ_AFTER_JOB, now);
            return null;
        }
        if (baseline == null) order.waitForStock(StandingOrderReason.WAITING_FIRST_READ, now);
        return baseline;
    }

    private @Nullable IAEKey resolveResource(StandingOrderState order, StandingOrderDefinition definition, long now) {
        CraftAction action = definition.action();
        try {
            StandingOrderValidator.validateCapabilities(definition, capabilities());
        } catch (InvalidStandingOrderException unsupported) {
            order.setStatus(StandingOrderStatus.UNAVAILABLE, Cause.unsupported(unsupported.path()), now);
            return null;
        }
        IAEKey resource;
        try {
            resource = AE2Controller.itemIdentities.resolve(action.resource());
        } catch (ItemIdentityRegistry.Ambiguous ambiguous) {
            order.setStatus(StandingOrderStatus.UNAVAILABLE, Cause.ambiguous(action.resource()), now);
            return null;
        }
        if (resource == null) {
            order.setStatus(StandingOrderStatus.UNAVAILABLE, Cause.of(StandingOrderReason.UNKNOWN_RESOURCE), now);
            return null;
        }
        for (StableKey dependency : order.resources) {
            if (!dependency.equals(action.resource()) && isAmbiguous(dependency)) {
                order.setStatus(StandingOrderStatus.UNAVAILABLE, Cause.ambiguous(dependency), now);
                return null;
            }
        }
        return resource;
    }

    /** Zero means the status explains why this evaluation cannot order anything. */
    private long requiredAmount(StandingOrderState order, StandingOrderDefinition definition, Input input, long now) {
        Truth trigger = definition.trigger()
            .evaluate(input);
        if (trigger == Truth.UNKNOWN) {
            order.waitForStock(StandingOrderReason.WAITING_READ_FOR_NEW_RESOURCES, now);
            return 0;
        }
        if (trigger == Truth.FALSE) {
            order.triggerFalse(input.checkedCpus, now);
            return 0;
        }
        if (order.backingOff(now)) return 0;
        CraftAction action = definition.action();
        OptionalLong stored = input.storedAmount(action.resource());
        OrderAmount amount = stored.isPresent() ? action.amount()
            .orderAmount(stored.getAsLong(), input) : OrderAmount.unknownStock();
        switch (amount.outcome()) {
            case ORDER -> {
                return amount.amount();
            }
            case UNKNOWN_STOCK -> order.waitForStock(StandingOrderReason.WAITING_READ_FOR_NEW_RESOURCES, now);
            case NOTHING_TO_ORDER -> order
                .setStatus(StandingOrderStatus.IDLE, Cause.of(StandingOrderReason.NOTHING_TO_ORDER), now);
            case OVERFLOW -> order
                .setStatus(StandingOrderStatus.UNAVAILABLE, Cause.of(StandingOrderReason.AMOUNT_OVERFLOW), now);
        }
        return 0;
    }

    private boolean canCraft(StandingOrderState order, IAECraftingGrid crafting, IAEKey resource, long now) {
        // Order matters on legacy adapters: the crafting check rebuilds stale pattern state first.
        if (!crafting.web$isCurrentlyCraftable(resource)) {
            order.setStatus(StandingOrderStatus.UNAVAILABLE, Cause.of(StandingOrderReason.NOT_CRAFTABLE), now);
            return false;
        }
        if (crafting.web$canEmitFor(resource)) {
            order.setStatus(StandingOrderStatus.UNAVAILABLE, Cause.of(StandingOrderReason.EMITTER_BACKED), now);
            return false;
        }
        return true;
    }

    private void beginCalculation(StandingOrderState order, GridState grid, StockBaseline baseline,
        StandingOrderDefinition definition, IAEGrid live, IAECraftingGrid crafting, IAEKey resource, long amount,
        long now) {
        if (grid.inFlight >= calculationLimit
            || !grid.waitingCalculations.isEmpty() && grid.waitingCalculations.iterator()
                .next() != order) {
            grid.waitingCalculations.add(order);
            order.setStatus(StandingOrderStatus.QUEUED, Cause.of(StandingOrderReason.CALCULATION_SLOTS_FULL), now);
            return;
        }
        grid.waitingCalculations.remove(order);
        order.calculation = crafting.web$beginCraftingJob(
            live,
            resource,
            amount,
            definition.action()
                .options());
        order.calculationStartedAt = now;
        order.calculationBaselineAt = baseline.observedAt;
        order.plannedAmount = amount;
        grid.inFlight++;
        calculating.add(order);
        order.setStatus(StandingOrderStatus.CALCULATING, null, now);
    }

    private void submit(StandingOrderState order, StandingOrderDefinition definition, IAEGrid live,
        IAECraftingGrid crafting, IAECraftingJob plan, StandingOrderCpuView cpus, long now) {
        CpuTarget selection = definition.action()
            .cpu();
        ICraftingCPUCluster target = cpus.target(selection, plan);
        if (selection.machine() && target == null) {
            order.fail(Cause.of(StandingOrderReason.MACHINE_CPU_TOO_SMALL), now);
            return;
        }
        String error;
        try (CraftingRequesterContext ignored = CraftingRequesterContext
            .openStandingOrder(order.key, definition.name())) {
            CraftingSource source = selection.machine() ? CraftingSource.MACHINE : CraftingSource.PLAYER;
            error = crafting.web$submitJob(plan, target, live, source);
        } catch (RuntimeException failure) {
            LOG.warn("Submitting the job of standing order {} failed", order.key, failure);
            order.fail(Cause.of(StandingOrderReason.SUBMIT_ERROR), now);
            return;
        }
        if (error != null) {
            order.fail(Cause.submitError(error), now);
            return;
        }
        // The submission changed the CPUs; later orders of this tick must not count on the earlier picture.
        cpuViews.remove(order.grid);
        ActiveCraft craft;
        try {
            if (target == null) cpus = cpuView(grids.get(order.grid), live);
            craft = cpus.submittedCraft(
                definition.action()
                    .resource(),
                target,
                now);
        } catch (RuntimeException unavailable) {
            // AE2 already accepted the job. A failed CPU lookup cannot undo the submission.
            LOG.warn("Cannot identify the CPU for standing order {}", order.key, unavailable);
            craft = new ActiveCraft(target, null, now);
        }
        order.submitted(craft, now);
    }

    private boolean waitForExistingCraft(StandingOrderState order, StandingOrderCpuView cpus, StableKey resource,
        long now) {
        ActiveCraft existing = cpus.existingCraft(resource);
        if (existing == null) return false;
        order.waitForCraft(existing, now);
        return true;
    }

    private void publish(StandingOrderState order, GridState grid) {
        long nextRead = grid.baseline == null ? 0 : grid.baseline.observedAt + grid.intervalMillis;
        StandingOrderSnapshot next = order.snapshot(nextRead);
        if (!next.equals(snapshots.get(order.key))) snapshots.put(order.key, next);
    }

    // ----- Queues -----

    private void enqueue(StandingOrderState order) {
        if (!ready.contains(order)) work.add(order);
    }

    private void schedule(StandingOrderState order, long at) {
        if (order.wakeAt == at) return;
        // Remove before changing the sort key. A completed or rescheduled job leaves no stale entry.
        if (order.wakeAt != 0) timers.remove(order);
        order.wakeAt = at;
        if (at != 0) timers.add(order);
    }

    // ----- Calculations -----

    /** Drops a running calculation or a finished plan that was not submitted yet, without touching the status. */
    private void dropCalculation(StandingOrderState order) {
        Future<IAECraftingJob> future = order.calculation;
        if (future != null) {
            if (!future.isDone()) future.cancel(true);
            releaseCalculation(order, grids.get(order.grid));
        }
        order.job = null;
    }

    /** Like {@link #dropCalculation}; an order that was calculating goes back to idle. */
    private void cancelCalculation(StandingOrderState order, long now) {
        boolean calculating = order.calculation != null || order.job != null;
        dropCalculation(order);
        if (calculating) order.setStatus(StandingOrderStatus.IDLE, null, now);
    }

    private void releaseCalculation(StandingOrderState order, @Nullable GridState grid) {
        order.calculation = null;
        calculating.remove(order);
        if (grid == null) return;
        grid.inFlight--;
        wakeCalculation(grid);
    }

    /** Wake one FIFO waiter; after its guards run, evaluation passes unused capacity to the next one. */
    private void wakeCalculation(GridState grid) {
        if (grid.inFlight < calculationLimit && !grid.waitingCalculations.isEmpty()) {
            enqueue(
                grid.waitingCalculations.iterator()
                    .next());
        }
    }

    // ----- Reads of the network -----

    private @NotNull StandingOrderCpuView cpuView(GridState grid, IAEGrid live) {
        return cpuViews.computeIfAbsent(grid.key, key -> new StandingOrderCpuView(live.web$getCraftingGrid()));
    }

    private @NotNull Map<ServerCapability, Boolean> capabilities() {
        Map<ServerCapability, Boolean> current = tickCapabilities;
        if (current == null) {
            current = capabilities.get();
            tickCapabilities = current;
        }
        return current;
    }

    private static boolean isAmbiguous(StableKey resource) {
        try {
            AE2Controller.itemIdentities.resolve(resource);
            return false;
        } catch (ItemIdentityRegistry.Ambiguous ambiguous) {
            return true;
        }
    }

    private static String describe(Throwable failure) {
        Throwable cause = failure instanceof ExecutionException && failure.getCause() != null ? failure.getCause()
            : failure;
        String message = cause.getMessage();
        return message == null ? cause.getClass()
            .getSimpleName() : message;
    }

    // ----- State -----

    private enum StockFeed {
        NONE,
        TRACKED,
        LEASED
    }

    private enum Availability {
        ACTIVE,
        SWITCHED_OFF,
        UNAVAILABLE
    }

    private interface Command {
    }

    @Desugar
    private record Define(StableKey grid, StandingOrderStore.Entry entry) implements Command {}

    @Desugar
    private record Delete(StableKey grid, StableKey order) implements Command {}

    @Desugar
    private record RunNow(StableKey grid, StableKey order) implements Command {}

    /** Quantities of the resources the network's orders refer to, from one complete stock read. */
    @Desugar
    private record StockBaseline(long observedAt, Map<StableKey, Long> quantities) {

        private OptionalLong stored(StableKey resource) {
            Long quantity = quantities.get(resource);
            return quantity == null ? OptionalLong.empty() : OptionalLong.of(quantity);
        }

        private boolean covers(Set<StableKey> resources) {
            return quantities.keySet()
                .containsAll(resources);
        }

    }

    private final class Input implements ConditionInput {

        private final GridState grid;
        private final IAEGrid live;
        private final StockBaseline baseline;
        private boolean checkedCpus;

        private Input(GridState grid, IAEGrid live, StockBaseline baseline) {
            this.grid = grid;
            this.live = live;
            this.baseline = baseline;
        }

        @Override
        public @NotNull OptionalLong storedAmount(@NotNull StableKey resource) {
            return baseline.stored(resource);
        }

        @Override
        public int eligibleIdleCpus(boolean playerOnly) {
            checkedCpus = true;
            return cpuView(grid, live).eligibleIdleCpus(playerOnly);
        }
    }

    private static final class GridState implements IIdentityHolder {

        private final StableKey key;
        private final List<StandingOrderState> orders = new ArrayList<>();
        private final Set<StandingOrderState> waitingCalculations = new LinkedHashSet<>();
        private final Set<StableKey> referenced = new HashSet<>();
        /** Every order for a finished output needs a sample taken after the job left its CPU. */
        private final Set<StableKey> finishedOutputs = new HashSet<>();
        private @Nullable Availability availability;
        /**
         * The usable native network last seen, to notice that it was replaced; weak so that an unloaded network is not
         * kept alive.
         */
        private @Nullable WeakReference<IAEGrid> seen;
        private @Nullable StockBaseline baseline;
        private boolean discardPlans;
        private boolean stockFailed;
        private long intervalMillis;
        private StockFeed feed = StockFeed.NONE;
        /** The feed or a request needs a sync before the next sweep. */
        private boolean pending;
        /** The tick whose native read of the network is current. */
        private long syncedEpoch = -1;
        /** A read is wanted as soon as the network is fed and usable, because there is no usable stock. */
        private boolean readWanted;
        private int inFlight;

        private @Nullable IAEGrid activeGrid() {
            return availability == Availability.ACTIVE && seen != null ? seen.get() : null;
        }

        /** First contact keeps any sample delivered on activation. A cleared reference means replacement. */
        private boolean bindIfActive(@Nullable IAEGrid live) {
            if (availability != Availability.ACTIVE || live == null || seen != null && seen.get() == live) return false;
            boolean replaced = seen != null;
            seen = new WeakReference<>(live);
            return replaced;
        }

        private boolean hasEnabledOrder() {
            // Every enabled definition references at least its output.
            return !referenced.isEmpty();
        }

        private GridState(StableKey key) {
            this.key = key;
        }

        private void clearBaseline() {
            if (baseline == null) return;
            baseline = null;
            AE2Controller.itemIdentities.release(this);
        }

        /** Recomputes what the orders need after the set of orders or a definition changed. */
        private void refresh() {
            orders.sort(
                Comparator.comparingInt((StandingOrderState order) -> order.ordinal)
                    .thenComparing(order -> order.key.toString()));
            referenced.clear();
            for (StandingOrderState order : orders) {
                if (order.enabled()) referenced.addAll(order.resources);
            }
        }

    }
}
