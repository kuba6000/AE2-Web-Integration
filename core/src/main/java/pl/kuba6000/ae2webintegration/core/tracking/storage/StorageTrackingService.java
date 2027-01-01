package pl.kuba6000.ae2webintegration.core.tracking.storage;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceDescriptor;

/** One bounded detached-data worker shared by all grids; never accesses native game state. */
public final class StorageTrackingService implements AutoCloseable {

    private static final Logger LOG = LogManager.getLogger("ae2webintegration");

    private final IStorageHistoryStore store;
    private final Map<StableKey, State> states = new ConcurrentHashMap<>();
    private final AtomicLong queuedRows = new AtomicLong();
    private final AtomicLong queuedDevices = new AtomicLong();
    private volatile int maxQueuedRows;
    private final ThreadPoolExecutor worker;
    private volatile boolean closed;

    public StorageTrackingService(@NotNull IStorageHistoryStore store, int maxQueuedRows) {
        if (maxQueuedRows < 1) throw new IllegalArgumentException("Queue limit must be positive");
        this.store = store;
        this.maxQueuedRows = maxQueuedRows;
        worker = new ThreadPoolExecutor(1, 1, 0, MILLISECONDS, new ArrayBlockingQueue<>(1024), task -> {
            Thread thread = new Thread(task, "AE2Web-StorageHistory");
            thread.setDaemon(true);
            return thread;
        }) {

            @Override
            protected void terminated() {
                try {
                    store.close();
                } catch (IOException failure) {
                    LOG.warn("Storage history could not be closed", failure);
                }
            }
        };
        worker.prestartCoreThread();
    }

    /** Lower limits reject new work until accepted batches drain; the writer and queued work are retained. */
    public void setMaximumQueuedRows(int maximumRows) {
        if (maximumRows < 1) throw new IllegalArgumentException("Queue limit must be positive");
        maxQueuedRows = maximumRows;
    }

    public void open(@NotNull StableKey gridKey, long generation) {
        if (closed) throw new IllegalStateException("Storage tracking is closed");
        State previous = states.get(gridKey);
        if (previous != null && previous.generation == generation) return;
        states.put(gridKey, new State(generation));
    }

    /** Observed stock, durable sampling and flow buckets have independent schedules. */
    public boolean submit(@NotNull StableKey gridKey, long generation, @NotNull StorageObservation observation,
        boolean persistStock, boolean persistFlow, long flowFrom) {
        return submit(gridKey, generation, observation, persistStock, persistFlow, flowFrom, null);
    }

    public boolean submit(@NotNull StableKey gridKey, long generation, @NotNull StorageObservation observation,
        boolean persistStock, boolean persistFlow, long flowFrom, @Nullable DeviceFlows devices) {
        if (persistStock && !observation.stockObserved())
            throw new IllegalArgumentException("A stock sample requires observed stock");
        State state = states.get(gridKey);
        if (closed || state == null || state.generation != generation) return false;
        long cost = 1L + observation.unkeyed()
            .size()
            + observation.rows()
                .size()
            + observation.flows()
                .size();
        if (queuedRows.addAndGet(cost) > maxQueuedRows) {
            queuedRows.addAndGet(-cost);
            invalidate(gridKey, generation);
            return false;
        }
        // Detail bursts cannot crowd ordinary stock and flow out of the writer queue.
        DeviceFlows accepted = admitDevices(devices);
        try {
            long lossEpoch = state.lossEpoch.get();
            worker.execute(() -> {
                try {
                    if (!closed)
                        apply(gridKey, state, observation, persistStock, persistFlow, flowFrom, lossEpoch, accepted);
                } catch (RuntimeException failed) {
                    if (!state.workerFailureLogged) {
                        state.workerFailureLogged = true;
                        LOG.warn(
                            "Storage history worker failed for network {} generation {}",
                            gridKey,
                            generation,
                            failed);
                    }
                    invalidate(gridKey, generation);
                } finally {
                    releaseBudget(cost, accepted);
                }
            });
            return true;
        } catch (RejectedExecutionException rejected) {
            releaseBudget(cost, accepted);
            invalidate(gridKey, generation);
            return false;
        }
    }

    private void releaseBudget(long rows, @Nullable DeviceFlows devices) {
        if (devices != null) queuedDevices.addAndGet(-devices.size());
        queuedRows.addAndGet(-rows);
    }

    private @Nullable DeviceFlows admitDevices(@Nullable DeviceFlows devices) {
        if (devices == null) return null;
        if (queuedDevices.addAndGet(devices.size()) <= maxQueuedRows) return devices;
        queuedDevices.addAndGet(-devices.size());
        return null;
    }

    /** Blocking detached-store query: call on HTTP/background threads, never the game thread. */
    public @NotNull StorageHistory history(@NotNull StableKey gridKey, @Nullable StableKey itemKey, long fromMillis,
        int limit) throws IOException {
        return history(gridKey, itemKey, fromMillis, Long.MAX_VALUE, limit);
    }

    public @NotNull StorageHistory history(@NotNull StableKey gridKey, @Nullable StableKey itemKey, long fromMillis,
        long untilMillis, int limit) throws IOException {
        State before = states.get(gridKey);
        boolean persistence = before == null || before.persistenceComplete;
        StorageHistory result = store.read(gridKey, itemKey, fromMillis, untilMillis, limit);
        State state = states.get(gridKey);
        boolean complete = persistence && result.complete() && (state == null || state.persistenceComplete);
        return new StorageHistory(
            result.points(),
            result.descriptions(),
            complete,
            result.truncated(),
            result.baseline());
    }

    public @NotNull IStorageHistoryStore.ResourcePage resources(@NotNull StableKey gridKey, @Nullable Long after,
        @NotNull IStorageHistoryStore.ResourceFilter filter, int limit) throws IOException {
        return store.resources(gridKey, after, filter, limit);
    }

    public @NotNull IStorageHistoryStore.DevicePage devices(@NotNull StableKey gridKey, @Nullable Long after,
        @NotNull IStorageHistoryStore.DeviceFilter filter, int limit) throws IOException {
        return store.devices(gridKey, after, filter, limit);
    }

    /** Records a history coverage gap without affecting live terminal subscriptions. */
    public void invalidate(@NotNull StableKey gridKey, long generation) {
        State state = states.get(gridKey);
        if (state == null || state.generation != generation) return;
        state.lossEpoch.incrementAndGet();
    }

    public void retire(@NotNull StableKey gridKey, long generation) {
        State state = states.get(gridKey);
        if (state != null && state.generation == generation) states.remove(gridKey, state);
    }

    @Override
    public void close() {
        if (closed) return;
        worker.shutdown();
        try {
            if (!worker.awaitTermination(5, SECONDS)) stopWorker();
        } catch (InterruptedException interrupted) {
            stopWorker();
            Thread.currentThread()
                .interrupt();
        } finally {
            closed = true;
            states.clear();
        }
    }

    private void stopWorker() {
        worker.shutdownNow();
    }

    private void apply(StableKey gridKey, State state, StorageObservation observation, boolean persistStock,
        boolean persistFlow, long flowFrom, long lossEpoch, @Nullable DeviceFlows devices) {
        boolean gap = lossEpoch != state.handledLossEpoch;
        if (gap || !observation.flowComplete() || persistFlow && !state.flowStarted) state.needsStockBaseline = true;
        Map<StableKey, StorageObservation.Row> next = state.mergeStock(observation);
        boolean persistence = state.persistenceComplete;
        if (persistStock || persistFlow) {
            List<StorageHistoryPoint> points = state
                .historyPoints(observation, next, persistStock, persistFlow, flowFrom, gap, !persistence, devices);
            if (!persistence && state.persistenceGapFrom != observation.observedAt()) points.add(
                0,
                new StorageHistoryPoint(
                    state.persistenceGapFrom,
                    state.generation,
                    StorageHistoryPoint.Kind.GAP,
                    null,
                    0,
                    0,
                    0,
                    0,
                    0,
                    null));
            Map<StableKey, ResourceDescriptor> writtenDescriptions = descriptionsFor(
                points,
                observation,
                state.descriptions);
            try {
                store.append(gridKey, writtenDescriptions, points);
                // Only a successful append advances the durable baseline.
                if (persistStock) {
                    Map<StableKey, Long> sampled = new HashMap<>();
                    for (StorageObservation.Row row : next.values()) {
                        // Preserve a known zero only while its row remains live, for recovery after a gap.
                        if (row.quantity() != 0
                            || state.sampledQuantities != null && state.sampledQuantities.containsKey(row.itemKey()))
                            sampled.put(row.itemKey(), row.quantity());
                    }
                    state.sampledQuantities = sampled;
                    state.needsStockBaseline = !(observation.full() || state.stockComplete && !gap);
                }
                if (persistFlow) state.flowStarted = true;
                persistence = true;
            } catch (IOException failure) {
                // The commit may have succeeded. Retry only the next current batch, never uncertain flow.
                if (persistence) {
                    state.persistenceGapFrom = observation.observedAt();
                    LOG.warn(
                        "Storage history recording failed for network {} generation {}; a later sample will retry",
                        gridKey,
                        state.generation,
                        failure);
                }
                persistence = false;
                state.needsStockBaseline = true;
            }
        }
        state.update(observation, next, persistence, lossEpoch);
    }

    private static Map<StableKey, ResourceDescriptor> descriptionsFor(List<StorageHistoryPoint> points,
        StorageObservation observation, Map<StableKey, ResourceDescriptor> retained) {
        Map<StableKey, ResourceDescriptor> descriptions = new HashMap<>(observation.descriptions());
        for (StorageHistoryPoint point : points) {
            StableKey key = point.itemKey();
            if (key != null && !descriptions.containsKey(key)) descriptions.put(key, retained.get(key));
        }
        return descriptions;
    }

    /** The worker owns stock and sampling state; readers only observe the volatile persistence status. */
    private static final class State {

        private final long generation;
        private final AtomicLong lossEpoch = new AtomicLong();
        private long handledLossEpoch;
        private boolean flowStarted;
        private boolean needsStockBaseline;
        private boolean workerFailureLogged;
        private long persistenceGapFrom;
        private @Nullable Map<StableKey, Long> sampledQuantities;
        private Map<StableKey, StorageObservation.Row> rows = new HashMap<>();
        private final Map<StableKey, ResourceDescriptor> descriptions = new HashMap<>();
        private boolean stockComplete;
        private volatile boolean persistenceComplete = true;

        private State(long generation) {
            this.generation = generation;
        }

        private Map<StableKey, StorageObservation.Row> mergeStock(StorageObservation observation) {
            if (!observation.stockObserved()) return rows;
            Map<StableKey, StorageObservation.Row> next = observation.full() ? new HashMap<>() : new HashMap<>(rows);
            for (StorageObservation.Row row : observation.rows()) {
                if (row.quantity() != 0 || row.craftable()) next.put(row.itemKey(), row);
                else next.remove(row.itemKey());
            }
            return next;
        }

        private List<StorageHistoryPoint> historyPoints(StorageObservation observation,
            Map<StableKey, StorageObservation.Row> next, boolean persistStock, boolean persistFlow, long flowFrom,
            boolean gap, boolean persistenceGap, @Nullable DeviceFlows devices) {
            List<StorageHistoryPoint> points = new ArrayList<>();
            boolean initialStock = persistStock && sampledQuantities == null;
            boolean initialFlow = persistFlow && !flowStarted;
            boolean completeStock = observation.full() || stockComplete && !gap;
            if (gap || persistenceGap
                || !observation.flowComplete()
                || initialStock
                || initialFlow
                || persistStock && !completeStock)
                points.add(point(observation, StorageHistoryPoint.Kind.GAP, null, 0));
            if (persistStock) appendStockPoints(points, observation, next, gap);
            if (persistFlow) appendFlowPoints(points, observation, flowFrom, gap, devices);
            return points;
        }

        private void appendStockPoints(List<StorageHistoryPoint> points, StorageObservation observation,
            Map<StableKey, StorageObservation.Row> next, boolean gap) {
            for (StorageObservation.Row row : next.values()) {
                Long previous = sampledQuantities == null ? null : sampledQuantities.get(row.itemKey());
                if (row.quantity() != (previous == null ? 0 : previous)
                    || needsStockBaseline && (observation.full() || stockComplete && !gap) && previous != null)
                    points.add(point(observation, StorageHistoryPoint.Kind.STOCK, row.itemKey(), row.quantity()));
            }
            if (sampledQuantities != null) {
                for (Map.Entry<StableKey, Long> sampled : sampledQuantities.entrySet()) {
                    if ((sampled.getValue() != 0 || needsStockBaseline) && !next.containsKey(sampled.getKey()))
                        points.add(point(observation, StorageHistoryPoint.Kind.STOCK, sampled.getKey(), 0));
                }
            }
            if (observation.full() || stockComplete && !gap)
                points.add(point(observation, StorageHistoryPoint.Kind.OBSERVATION, null, 0));
        }

        private void appendFlowPoints(List<StorageHistoryPoint> points, StorageObservation observation, long flowFrom,
            boolean gap, @Nullable DeviceFlows devices) {
            boolean complete = observation.flowComplete() && !gap;
            for (StorageObservation.Flow flow : observation.flows()) {
                points.add(
                    new StorageHistoryPoint(
                        observation.observedAt(),
                        generation,
                        StorageHistoryPoint.Kind.FLOW,
                        flow.itemKey(),
                        0,
                        flow.input(),
                        flow.output(),
                        flow.inputOperations(),
                        flow.outputOperations(),
                        flowFrom,
                        devices == null ? java.util.Collections.emptyList() : devices.transfers(flow.itemKey())));
            }
            if (complete) points.add(
                new StorageHistoryPoint(
                    observation.observedAt(),
                    generation,
                    StorageHistoryPoint.Kind.FLOW_OBSERVATION,
                    null,
                    0,
                    0,
                    0,
                    0,
                    0,
                    flowFrom));
        }

        private void update(StorageObservation observation, Map<StableKey, StorageObservation.Row> next,
            boolean persistence, long observedLossEpoch) {
            boolean gap = observedLossEpoch != handledLossEpoch;
            rows = next;
            descriptions.putAll(observation.descriptions());
            // Unsampled removals still need their description when the next durable zero sample is written.
            descriptions.keySet()
                .removeIf(
                    key -> !next.containsKey(key)
                        && (sampledQuantities == null || !sampledQuantities.containsKey(key)));
            stockComplete = observation.full() || stockComplete && !gap;
            handledLossEpoch = observedLossEpoch;
            persistenceComplete = persistence;
        }

        private StorageHistoryPoint point(StorageObservation observation, StorageHistoryPoint.Kind kind,
            @Nullable StableKey itemKey, long quantity) {
            return new StorageHistoryPoint(
                observation.observedAt(),
                generation,
                kind,
                itemKey,
                quantity,
                0,
                0,
                0,
                0,
                null);
        }
    }
}
