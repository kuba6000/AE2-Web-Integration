package pl.kuba6000.ae2webintegration.core.tracking;

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

import pl.kuba6000.ae2webintegration.core.config.ConfigSettings;
import pl.kuba6000.ae2webintegration.core.grid.GridPersistentData;
import pl.kuba6000.ae2webintegration.core.grid.GridSettingsData;
import pl.kuba6000.ae2webintegration.core.identity.GridIdentityRegistry;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.interfaces.IAE;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;
import pl.kuba6000.ae2webintegration.core.interfaces.service.IAEStorageGrid;
import pl.kuba6000.ae2webintegration.core.live.LiveHub;
import pl.kuba6000.ae2webintegration.core.terminal.TerminalRegistry;
import pl.kuba6000.ae2webintegration.core.tracking.StockObservationListener.Interest;
import pl.kuba6000.ae2webintegration.core.tracking.storage.RecentResourceActivity;
import pl.kuba6000.ae2webintegration.core.tracking.storage.RecentTrackingService;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageCapture;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageCapture.StockDemand;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageObservation;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageSnapshot;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageTrackingService;

/** Game-thread eligibility, native capture ownership and shared observation cadence. */
public final class StorageTrackingCoordinator implements AutoCloseable {

    private static final Logger LOG = LogManager.getLogger("ae2webintegration");
    private static final long DISCOVERY_MILLIS = SECONDS.toMillis(1);
    private static final long VIEWER_LEASE_MILLIS = SECONDS.toMillis(10);
    private static final long FAILURE_RETRY_MILLIS = SECONDS.toMillis(30);
    private static final long EXTRA_READ_INTERVAL_MILLIS = SECONDS.toMillis(30);
    private final StorageTrackingService service;
    private final RecentTrackingService recent;
    private final TerminalRegistry terminals;
    private final GridIdentityRegistry identities;
    private ConfigSettings.ResourceTracking settings;
    private final Map<StableKey, Binding> bindings = new HashMap<>();
    private final Map<StableKey, Retained> retained = new HashMap<>();
    private final List<StockObservationListener> stockListeners = new ArrayList<>();
    private final List<Binding> scheduled = new ArrayList<>();
    private long nextDiscovery;
    private long nextViewerRefresh;
    private boolean discoveryFailed;
    private long generation = System.currentTimeMillis();
    private int cursor;

    public StorageTrackingCoordinator(@NotNull StorageTrackingService service, @NotNull GridIdentityRegistry identities,
        @NotNull ConfigSettings.ResourceTracking settings) {
        this(service, identities, settings, new TerminalRegistry(new LiveHub()));
    }

    public StorageTrackingCoordinator(@NotNull StorageTrackingService service, @NotNull GridIdentityRegistry identities,
        @NotNull ConfigSettings.ResourceTracking settings, @NotNull TerminalRegistry terminals) {
        this.terminals = terminals;
        this.service = service;
        this.identities = identities;
        this.settings = settings;
        recent = new RecentTrackingService(terminals, settings.maxQueuedRows);
    }

    /** Server-thread application preserves capture ownership, pending flow and live subscriptions. */
    public void applySettings(@NotNull ConfigSettings.ResourceTracking updated, long nowMillis) {
        if (settings == updated) return;
        for (Binding binding : bindings.values()) {
            binding.capture.setMaximumResources(updated.maxResourcesPerGrid);
            binding.nextViewerRead = Math.min(binding.nextViewerRead, nowMillis + updated.activeIntervalMillis);
            binding.nextFull = Math
                .min(binding.nextFull, nowMillis + SECONDS.toMillis(updated.reconciliationIntervalSeconds));
        }
        service.setMaximumQueuedRows(updated.maxQueuedRows);
        recent.applyLimits(updated.maxQueuedRows, updated.maxResourcesPerGrid);
        settings = updated;
    }

    public void addStockListener(@NotNull StockObservationListener listener) {
        stockListeners.add(listener);
    }

    public void removeStockListener(@NotNull StockObservationListener listener) {
        stockListeners.remove(listener);
    }

    private Interest stockInterest(StableKey key, boolean history) {
        Interest interest = history ? Interest.PERIODIC : Interest.NONE;
        for (StockObservationListener listener : stockListeners) {
            try {
                Interest requested = listener.stockInterest(key);
                if (requested == Interest.REFRESH) return requested;
                if (requested == Interest.PERIODIC) interest = requested;
            } catch (RuntimeException failure) {
                LOG.error("Stock listener failed to report interest in network {}", key, failure);
            }
        }
        return interest;
    }

    /** A native storage reset invalidates previously published quantities even before the next scheduled sample. */
    public boolean stockTopologyChanged(@NotNull StableKey grid) {
        Binding binding = bindings.get(grid);
        return binding != null && binding.capture.terminalEpoch() != binding.terminalEpoch;
    }

    /** Off-thread read of an immutable worker publication; never touches native bindings or schedules work. */
    public @Nullable RecentResourceActivity.Summary recent(@NotNull StableKey key) {
        return recent.snapshot(key);
    }

    /** Native reads are shared across viewers; at most one scheduled grid observation runs per tick. */
    public void tick(@NotNull IAE ae, long nowMillis) {
        if (nowMillis >= nextViewerRefresh) {
            nextViewerRefresh = nowMillis + DISCOVERY_MILLIS;
            for (StableKey key : terminals.viewedGrids(nowMillis)) {
                IAEGrid grid = identities.getGrid(key);
                Binding existing = bindings.get(key);
                if (grid == null || backingOff(existing, nowMillis)) continue;
                long started = System.nanoTime();
                StableKey eligible;
                try {
                    eligible = identities.getUsableKey(grid);
                } catch (RuntimeException failure) {
                    if (existing != null) failed(existing, failure, nowMillis, started);
                    else discoveryFailed(failure, nowMillis, started);
                    continue;
                }
                if (eligible != null) bind(eligible, grid, nowMillis, true);
            }
        }
        if (nowMillis >= nextDiscovery) {
            nextDiscovery = nowMillis + DISCOVERY_MILLIS;
            discover(ae, nowMillis);
        }
        for (int visited = 0; visited < scheduled.size(); visited++) {
            if (cursor >= scheduled.size()) cursor = 0;
            Binding binding = scheduled.get(cursor++);
            IAEGrid grid = binding.grid.get();
            if (grid == null || backingOff(binding, nowMillis)) continue;
            Interest stock = stockDue(binding, nowMillis);
            if (!due(binding, nowMillis, stock)) continue;
            long started = System.nanoTime();
            StableKey eligible;
            try {
                eligible = identities.getUsableKey(grid);
            } catch (RuntimeException failure) {
                failed(binding, failure, nowMillis, started);
                continue;
            }
            if (binding.key.equals(eligible)) {
                observe(binding, grid, nowMillis, stock);
                break;
            }
        }
    }

    /** Renews an authorized viewer lease without reading inventory or resource metadata. */
    public void touchViewer(@NotNull IAEGrid grid, long nowMillis) {
        StableKey key = identities.getUsableKey(grid);
        if (key != null) bind(key, grid, nowMillis, true);
    }

    private void activate(Binding binding, long nowMillis) {
        boolean wasActive = binding.activeUntil > nowMillis;
        binding.activeUntil = nowMillis + VIEWER_LEASE_MILLIS;
        if (!binding.attached) return;
        if (terminals.activate(binding.key, binding.generation, nowMillis)) binding.capture.invalidate();
        if (!wasActive && binding.lastFailure == null)
            binding.nextViewerRead = Math.min(binding.nextViewerRead, nowMillis);
    }

    /** Read an existing live view at its normal cadence, without acquiring or extending a viewer lease. */
    public @Nullable StorageSnapshot activeSnapshot(@NotNull IAEGrid grid, long nowMillis) {
        StableKey key = identities.getKey(grid);
        Binding binding = key == null ? null : bindings.get(key);
        if (binding == null || binding.grid.get() != grid) return null;
        if (binding.lastFailure != null && backingOff(binding, nowMillis)) throw binding.lastFailure;
        if (!binding.attached || binding.activeUntil <= nowMillis) return null;
        long epoch = binding.capture.terminalEpoch();
        observeIfDue(binding, grid, nowMillis);
        if (epoch != binding.capture.terminalEpoch())
            throw new IllegalStateException("Storage changed during the terminal read");
        return epoch != binding.terminalEpoch ? null : terminals.snapshot(binding.key);
    }

    /** Updates shared state without materializing a full response; the HTTP bootstrap reserves its own rows. */
    public void prepareForViewer(@NotNull IAEGrid grid, long nowMillis) {
        StableKey key = identities.getUsableKey(grid);
        if (key == null) return;
        Binding binding = bind(key, grid, nowMillis, true);
        if (binding != null) observeIfDue(binding, grid, nowMillis);
    }

    private void observeIfDue(Binding binding, IAEGrid grid, long nowMillis) {
        if (binding.attached && !backingOff(binding, nowMillis)) {
            Interest stock = stockDue(binding, nowMillis);
            if (due(binding, nowMillis, stock)) observe(binding, grid, nowMillis, stock);
        }
        if (binding.lastFailure != null) throw binding.lastFailure;
    }

    private void discover(IAE ae, long nowMillis) {
        List<IAEGrid> grids = new ArrayList<>();
        long started = System.nanoTime();
        try {
            for (IAEGrid grid : ae.web$getGrids()) grids.add(grid);
        } catch (RuntimeException failure) {
            discoveryFailed(failure, nowMillis, started);
            return;
        }
        Map<IAEGrid, Binding> byGrid = new IdentityHashMap<>();
        for (Binding binding : bindings.values()) {
            IAEGrid grid = binding.grid.get();
            if (grid != null) byGrid.put(grid, binding);
        }
        boolean failedDiscovery = false;
        Set<StableKey> present = new HashSet<>();
        for (IAEGrid grid : grids) {
            Binding known = byGrid.get(grid);
            if (backingOff(known, nowMillis)) {
                known.updateStockDemand(nowMillis, stockInterest(known.key, known.history.stock));
                present.add(known.key);
                continue;
            }
            StableKey key;
            started = System.nanoTime();
            try {
                key = identities.getUsableKey(grid);
            } catch (RuntimeException failure) {
                if (known != null) {
                    present.add(known.key);
                    failed(known, failure, nowMillis, started);
                } else {
                    discoveryFailed(failure, nowMillis, started);
                    failedDiscovery = true;
                }
                continue;
            }
            if (key != null && bind(key, grid, nowMillis, false) != null) present.add(key);
        }
        if (!failedDiscovery) discoveryFailed = false;
        retained.values()
            .removeIf(
                schedule -> schedule.nextExtraRead <= nowMillis
                    && (schedule.nextStockSample <= nowMillis || schedule.grid.get() == null));
        Iterator<Map.Entry<StableKey, Binding>> iterator = bindings.entrySet()
            .iterator();
        while (iterator.hasNext()) {
            Map.Entry<StableKey, Binding> entry = iterator.next();
            if (!present.contains(entry.getKey())) {
                Binding gone = entry.getValue();
                detach(gone, nowMillis);
                iterator.remove();
            }
        }
        scheduled.clear();
        for (Binding binding : bindings.values()) if (binding.attached) scheduled.add(binding);
    }

    private static boolean backingOff(@Nullable Binding binding, long nowMillis) {
        return binding != null && binding.lastFailure != null && nowMillis < binding.retryAfter;
    }

    private void discoveryFailed(RuntimeException failure, long nowMillis, long started) {
        if (!discoveryFailed) LOG.warn("Storage network discovery failed", failure);
        discoveryFailed = true;
        nextDiscovery = retryAt(nowMillis, started, DISCOVERY_MILLIS);
    }

    /** Keep a capture only for a viewer, a history stream, or a stock listener. */
    private @Nullable Binding bind(StableKey key, IAEGrid grid, long nowMillis, boolean viewer) {
        GridPersistentData data = identities.getPersistentData(key);
        GridSettingsData configuration = data == null ? null : data.getSettings();
        boolean stock = configuration != null && configuration.isStorageTracked();
        boolean flow = configuration != null && configuration.isFlowTracked();
        Interest interest = stockInterest(key, stock);
        Binding binding = bindings.get(key);
        if (!viewer && !flow
            && interest == Interest.NONE
            && !backingOff(binding, nowMillis)
            && (binding == null || binding.activeUntil <= nowMillis)) return null;

        long stockInterval = SECONDS.toMillis(
            configuration == null ? identities.getDataPolicy().stockSampleIntervalSeconds.defaultValue
                : configuration.getStockSampleIntervalSeconds());
        long flowInterval = SECONDS.toMillis(
            configuration == null ? identities.getDataPolicy().flowFlushIntervalSeconds.defaultValue
                : configuration.getFlowFlushIntervalSeconds());
        if (binding == null || binding.grid.get() != grid
            || binding.history.stock != stock
            || binding.history.flow != flow) {
            long activeUntil = binding == null ? 0 : binding.activeUntil;
            if (binding != null) {
                detach(binding, nowMillis);
                scheduled.remove(binding);
            }
            long id = ++generation;
            binding = new Binding(
                key,
                id,
                grid,
                new StorageCapture(grid, settings.maxResourcesPerGrid, flow),
                new StorageHistoryListener(key, id, service, recent, stock, flow, nowMillis));
            binding.activeUntil = activeUntil;
            Retained schedule = retained.remove(key);
            if (schedule != null) {
                // Extra reads are budgeted per stable key. Periodic samples belong to the native grid.
                binding.nextExtraRead = schedule.nextExtraRead;
                if (schedule.grid.get() == grid && schedule.stockInterval == stockInterval)
                    binding.nextStockSample = schedule.nextStockSample;
            }
            binding.stockInterval = stockInterval;
            // Native installation may mutate one owner before failing on another. Retain the candidate for retry.
            bindings.put(key, binding);
        }
        if (viewer) binding.capture.setStockDemand(StockDemand.LIVE);
        else binding.updateStockDemand(nowMillis, interest);
        binding.history.flowInterval = flowInterval;
        if (binding.stockInterval != stockInterval) {
            binding.stockInterval = stockInterval;
            binding.nextStockSample = 0;
        }
        if (!binding.attached && !backingOff(binding, nowMillis)) attach(binding, grid, nowMillis);
        if (viewer) activate(binding, nowMillis);
        return binding;
    }

    private void attach(Binding binding, IAEGrid grid, long nowMillis) {
        long started = System.nanoTime();
        try {
            grid.web$getStorageGrid()
                .web$setStorageCapture(binding.capture);
        } catch (RuntimeException failure) {
            failed(binding, failure, nowMillis, started);
            return;
        }
        binding.attached = true;
        scheduled.add(binding);
        binding.history.open(settings.maxResourcesPerGrid, nowMillis);
    }

    /** A regular sample always serves pending refreshes without consuming the extra-read budget. */
    private Interest stockDue(Binding binding, long nowMillis) {
        boolean regular = nowMillis >= binding.nextStockSample;
        if (!regular && nowMillis < binding.nextExtraRead) return Interest.NONE;
        Interest interest = stockInterest(binding.key, binding.history.stock);
        if (regular && interest != Interest.NONE) return Interest.PERIODIC;
        return interest == Interest.REFRESH ? Interest.REFRESH : Interest.NONE;
    }

    private static boolean due(Binding binding, long nowMillis, Interest stock) {
        return stock != Interest.NONE || binding.history.flowDue(nowMillis)
            || binding.activeUntil > nowMillis
                && (nowMillis >= binding.nextViewerRead || binding.history.publicationDue(nowMillis));
    }

    private void observe(Binding binding, IAEGrid grid, long nowMillis, Interest stock) {
        long started = System.nanoTime();
        // Attempts count even if the native read fails or crosses a topology change.
        if (stock == Interest.REFRESH) binding.nextExtraRead = nowMillis + EXTRA_READ_INTERVAL_MILLIS;
        boolean flowSample = binding.history.flowDue(nowMillis);
        boolean active = binding.activeUntil > nowMillis;
        if (!active && binding.activeUntil != 0)
            binding.updateStockDemand(nowMillis, stockInterest(binding.key, binding.history.stock));
        boolean liveRead = active && nowMillis >= binding.nextViewerRead;
        if (stock == Interest.NONE && !flowSample && !liveRead) {
            binding.history.publishRecent(nowMillis);
            return;
        }
        try {
            invalidateIfChanged(binding, nowMillis);
            StorageObservation observation = stock != Interest.NONE || liveRead
                ? binding.capture
                    .observe(grid, nowMillis, stock != Interest.NONE || nowMillis >= binding.nextFull, flowSample)
                : binding.capture.flushFlow(nowMillis);
            if (observation.full())
                binding.nextFull = nowMillis + SECONDS.toMillis(settings.reconciliationIntervalSeconds);
            // Native reads may themselves deliver a full-list invalidation.
            if (invalidateIfChanged(binding, nowMillis)) {
                binding.capture.invalidate();
                // Preserve accepted flow, but this stock read crossed a native topology boundary.
                Map<StableKey, ResourceDescriptor> flowDescriptions = new HashMap<>();
                for (StorageObservation.Flow flow : observation.flows()) flowDescriptions.put(
                    flow.itemKey(),
                    observation.descriptions()
                        .get(flow.itemKey()));
                observation = new StorageObservation(
                    observation.observedAt(),
                    false,
                    observation.flowComplete(),
                    false,
                    Collections.emptyList(),
                    observation.flows(),
                    flowDescriptions,
                    Collections.emptyList());
            }
            if (active) terminals.observed(binding.key, binding.generation, observation);
            binding.history.observed(observation, stock, active, terminals);
            if (observation.stockObserved()) binding.nextViewerRead = nowMillis + settings.activeIntervalMillis;
            binding.lastFailure = null;
            // Last, so that nothing a listener does can affect this tick's own bookkeeping.
            if (observation.full() && observation.stockObserved()) {
                // A viewer can supply the first sample in the tick an order becomes active.
                if (nowMillis >= binding.nextStockSample) binding.nextStockSample = nowMillis + binding.stockInterval;
                notifyObserved(binding, grid, observation);
            }
        } catch (RuntimeException failure) {
            failed(binding, failure, nowMillis, started);
        }
    }

    private boolean invalidateIfChanged(Binding binding, long nowMillis) {
        long epoch = binding.capture.terminalEpoch();
        if (epoch == binding.terminalEpoch) return false;
        terminals.invalidate(binding.key, binding.generation);
        notifyInvalidated(binding.key);
        binding.terminalEpoch = epoch;
        recent.invalidate(binding.key, binding.generation, nowMillis);
        return true;
    }

    private void failed(Binding binding, RuntimeException failure, long nowMillis, long started) {
        service.invalidate(binding.key, binding.generation);
        binding.capture.markGap();
        recent.invalidate(binding.key, binding.generation, nowMillis);
        terminals.invalidate(binding.key, binding.generation);
        if (binding.lastFailure == null) LOG.warn("Storage tracking failed for network {}", binding.key, failure);
        binding.lastFailure = failure;
        notifyInvalidated(binding.key);
        long interval = binding.activeUntil > nowMillis ? settings.activeIntervalMillis
            : binding.history.flow ? binding.history.flowInterval : binding.stockInterval;
        binding.retryAfter = retryAt(nowMillis, started, interval);
    }

    private void notifyObserved(Binding binding, IAEGrid grid, StorageObservation observation) {
        for (StockObservationListener listener : stockListeners) {
            try {
                listener.stockObserved(binding.key, grid, observation, binding.nextStockSample);
            } catch (RuntimeException failure) {
                LOG.error("Stock listener failed on an observation of network {}", binding.key, failure);
            }
        }
    }

    private void notifyInvalidated(StableKey grid) {
        for (StockObservationListener listener : stockListeners) {
            try {
                listener.stockInvalidated(grid);
            } catch (RuntimeException failure) {
                LOG.error("Stock listener failed on stock invalidation of network {}", grid, failure);
            }
        }
    }

    private static long retryAt(long nowMillis, long startedNanos, long interval) {
        // A slow failed read must not consume its own retry delay while it blocks the game thread.
        long elapsed = NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
        return nowMillis + elapsed + Math.max(interval, FAILURE_RETRY_MILLIS);
    }

    private void detach(Binding binding, long nowMillis) {
        // Reconnecting or changing tracking settings must not start a new sampling interval.
        if (binding.nextStockSample > nowMillis || binding.nextExtraRead > nowMillis) retained.put(
            binding.key,
            new Retained(binding.grid, binding.stockInterval, binding.nextStockSample, binding.nextExtraRead));
        if (binding.attached && binding.history.flow && binding.capture.isProducerThread()) {
            StorageObservation observation;
            try {
                observation = binding.capture.flushFlow(nowMillis);
            } catch (RuntimeException failure) {
                LOG.warn("Pending flow could not be captured for network {}", binding.key, failure);
                // Already detached amounts survive even when final native metadata cannot be read.
                observation = new StorageObservation(
                    nowMillis,
                    false,
                    false,
                    false,
                    Collections.emptyList(),
                    Collections.emptyList(),
                    Collections.emptyMap(),
                    Collections.emptyList());
            }
            binding.history.flushOnDetach(observation);
        }
        IAEGrid grid = binding.grid.get();
        if (grid != null) {
            try {
                IAEStorageGrid storage = grid.web$getStorageGrid();
                if (storage.web$getStorageCapture() == binding.capture) {
                    storage.web$setStorageCapture(null);
                }
            } catch (RuntimeException failure) {
                LOG.warn("Native storage capture could not be detached for network {}", binding.key, failure);
            }
        }
        // Discovery can retire a booting grid before observe() handles its last native reset.
        if (binding.capture.terminalEpoch() != binding.terminalEpoch) notifyInvalidated(binding.key);
        binding.capture.close();
        binding.history.retire();
        terminals.retire(binding.key, binding.generation);
    }

    @Override
    public void close() {
        long nowMillis = System.currentTimeMillis();
        for (Binding binding : bindings.values()) detach(binding, nowMillis);
        bindings.clear();
        scheduled.clear();
        stockListeners.clear();
        retained.clear();
        recent.close();
    }

    private static final class Binding {

        private final StableKey key;
        private final long generation;
        private final WeakReference<IAEGrid> grid;
        private final StorageCapture capture;
        private final StorageHistoryListener history;
        private boolean attached;
        private long stockInterval;
        private long nextStockSample;
        private long nextExtraRead;
        private long nextViewerRead;
        private long retryAfter;
        private long terminalEpoch;
        private @Nullable RuntimeException lastFailure;
        private long activeUntil;
        private long nextFull;

        private Binding(StableKey key, long generation, IAEGrid grid, StorageCapture capture,
            StorageHistoryListener history) {
            this.key = key;
            this.generation = generation;
            this.grid = new WeakReference<>(grid);
            this.capture = capture;
            this.history = history;
        }

        private void updateStockDemand(long nowMillis, Interest interest) {
            if (activeUntil > nowMillis) {
                capture.setStockDemand(StockDemand.LIVE);
                return;
            }
            activeUntil = 0;
            capture.setStockDemand(interest == Interest.NONE ? StockDemand.NONE : StockDemand.SAMPLED);
        }
    }

    @Desugar
    private record Retained(WeakReference<IAEGrid> grid, long stockInterval, long nextStockSample,
        long nextExtraRead) {}
}
