package pl.kuba6000.ae2webintegration.core.tracking;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.terminal.TerminalRegistry;
import pl.kuba6000.ae2webintegration.core.tracking.StockObservationListener.Interest;
import pl.kuba6000.ae2webintegration.core.tracking.storage.RecentResourceActivity;
import pl.kuba6000.ae2webintegration.core.tracking.storage.RecentTrackingService;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageCapture;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageObservation;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageTrackingService;

/** History and recent activity for one capture. A stock sample and a due flow flush share one write. */
final class StorageHistoryListener {

    final boolean stock;
    final boolean flow;
    long flowInterval;
    private final StableKey key;
    private final long generation;
    private final StorageTrackingService service;
    private final RecentTrackingService recent;
    private final Map<StableKey, PendingFlow> pendingFlow = new HashMap<>();
    private boolean pendingFlowComplete = true;
    private long nextRecentPublication;
    private long nextFlowSample;
    private long flowFrom;

    StorageHistoryListener(StableKey key, long generation, StorageTrackingService service, RecentTrackingService recent,
        boolean stock, boolean flow, long nowMillis) {
        this.key = key;
        this.generation = generation;
        this.service = service;
        this.recent = recent;
        this.stock = stock;
        this.flow = flow;
        flowFrom = nowMillis;
        nextFlowSample = nowMillis + RecentResourceActivity.BUCKET_MILLIS;
    }

    void open(int maximumResources, long nowMillis) {
        if (!stock && !flow) return;
        service.open(key, generation);
        recent.open(key, generation, stock, flow, maximumResources, nowMillis);
    }

    boolean flowDue(long nowMillis) {
        return flow && (nowMillis >= nextFlowSample || nowMillis >= flowFrom + flowInterval);
    }

    boolean publicationDue(long nowMillis) {
        return flow && nowMillis >= nextRecentPublication;
    }

    void publishRecent(long nowMillis) {
        if (!stock && !flow) return;
        recent.refresh(key, generation, nowMillis);
        nextRecentPublication = nowMillis + RecentResourceActivity.BUCKET_MILLIS;
    }

    void observed(StorageObservation observation, Interest stockRead, boolean active, TerminalRegistry terminals,
        StorageCapture capture) {
        if (!stock && !flow) return;
        long nowMillis = observation.observedAt();
        boolean stockSample = stock && stockRead == Interest.PERIODIC && observation.stockObserved();
        boolean flowFlush = flow && nowMillis >= flowFrom + flowInterval;
        boolean flowSample = flowFlush || flow && nowMillis >= nextFlowSample;
        if (flow) accumulateFlow(observation);
        if (stockSample || flowSample) recent.submit(key, generation, observation, stockSample, flowSample);
        if (stockSample || flowFlush) {
            StorageObservation history = flowFlush ? flushHistory(observation, stockSample) : observation;
            service.submit(
                key,
                generation,
                history,
                stockSample,
                flowFlush,
                flowFrom,
                flowFlush ? capture.detachDevices() : null);
            if (flowFlush) flowFrom = nowMillis;
        }
        if (flowSample) nextFlowSample = nowMillis + RecentResourceActivity.BUCKET_MILLIS;
        if (!active) return;
        if (stockSample || flowSample) nextRecentPublication = nowMillis + RecentResourceActivity.BUCKET_MILLIS;
        else if (nowMillis >= nextRecentPublication || terminals.recent(key) == null) publishRecent(nowMillis);
    }

    void flushOnDetach(StorageObservation observation, StorageCapture capture) {
        accumulateFlow(observation);
        service
            .submit(key, generation, flushHistory(observation, false), false, true, flowFrom, capture.detachDevices());
    }

    void retire() {
        recent.retire(key, generation);
        service.retire(key, generation);
    }

    private void accumulateFlow(StorageObservation observation) {
        pendingFlowComplete &= observation.flowComplete();
        for (StorageObservation.Flow flow : observation.flows()) {
            PendingFlow pending = pendingFlow.computeIfAbsent(
                flow.itemKey(),
                key -> new PendingFlow(
                    observation.descriptions()
                        .get(key)));
            pending.input = addFlow(pending.input, flow.input());
            pending.output = addFlow(pending.output, flow.output());
            pending.inputOperations = addFlow(pending.inputOperations, flow.inputOperations());
            pending.outputOperations = addFlow(pending.outputOperations, flow.outputOperations());
        }
    }

    private long addFlow(long current, long amount) {
        if (Long.MAX_VALUE - current < amount) {
            pendingFlowComplete = false;
            return Long.MAX_VALUE;
        }
        return current + amount;
    }

    private StorageObservation flushHistory(StorageObservation observation, boolean includeStock) {
        List<StorageObservation.Flow> flows = new ArrayList<>(pendingFlow.size());
        // An unrelated stock read must not consume the durable flow queue's row budget.
        Map<StableKey, ResourceDescriptor> descriptions = includeStock ? new HashMap<>(observation.descriptions())
            : new HashMap<>();
        for (Map.Entry<StableKey, PendingFlow> entry : pendingFlow.entrySet()) {
            PendingFlow pending = entry.getValue();
            flows.add(
                new StorageObservation.Flow(
                    entry.getKey(),
                    pending.input,
                    pending.output,
                    pending.inputOperations,
                    pending.outputOperations));
            descriptions.put(entry.getKey(), pending.description);
        }
        StorageObservation history = new StorageObservation(
            observation.observedAt(),
            includeStock && observation.full(),
            pendingFlowComplete,
            includeStock,
            includeStock ? observation.rows() : Collections.emptyList(),
            flows,
            descriptions,
            includeStock ? observation.unkeyed() : Collections.emptyList());
        pendingFlow.clear();
        pendingFlowComplete = true;
        return history;
    }

    private static final class PendingFlow {

        private final ResourceDescriptor description;
        private long input;
        private long output;
        private long inputOperations;
        private long outputOperations;

        private PendingFlow(ResourceDescriptor description) {
            this.description = description;
        }
    }

}
