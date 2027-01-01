package pl.kuba6000.ae2webintegration.core.tracking.storage;

import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.Optional;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.google.common.collect.MapMaker;

import pl.kuba6000.ae2webintegration.core.grid.GridNodeDescriptor;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEActionSource;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGridNode;

/** Producer-owned node descriptions expire on each sample. Accepted counters outlive disabling capture. */
final class DeviceFlowCapture {

    private static final int MAX_NAME_LENGTH = 256;

    private final WeakReference<IAEGrid> grid;
    private @Nullable Map<IAEGridNode, Optional<GridNodeDescriptor>> initiators;
    private @Nullable DeviceFlows pending;
    private boolean describing;

    DeviceFlowCapture(@NotNull WeakReference<IAEGrid> grid) {
        this.grid = grid;
    }

    void setEnabled(boolean enabled) {
        if (enabled == (initiators != null)) return;
        initiators = enabled ? new MapMaker().weakKeys()
            .makeMap() : null;
    }

    void record(@NotNull StableKey key, long input, long output, @Nullable IAEActionSource source, int limit) {
        Map<IAEGridNode, Optional<GridNodeDescriptor>> cache = initiators;
        if (cache == null || source == null || describing) return;
        IAEGrid owner = grid.get();
        if (owner == null) return;
        describing = true;
        try {
            IAEGridNode node = source.web$getMachineNode(owner);
            if (node == null) return;
            GridNodeDescriptor description = lookup(cache, node, limit);
            if (description == null) return;
            if (pending == null) pending = new DeviceFlows();
            pending.record(key, description, input, output, limit);
        } catch (RuntimeException unavailable) {
            // Third-party device metadata cannot invalidate a transfer the network already accepted.
        } finally {
            describing = false;
        }
    }

    private static @Nullable GridNodeDescriptor lookup(@NotNull Map<IAEGridNode, Optional<GridNodeDescriptor>> cache,
        @NotNull IAEGridNode node, int limit) {
        Optional<GridNodeDescriptor> cached = cache.get(node);
        if (cached != null) return cached.orElse(null);
        if (cache.size() >= limit) return null;
        GridNodeDescriptor description = describe(node);
        // Probe virtual nodes and failing add-ons only once per sample.
        cache.put(node, Optional.ofNullable(description));
        return description;
    }

    private static @Nullable GridNodeDescriptor describe(@NotNull IAEGridNode node) {
        GridNodeDescriptor description;
        try {
            description = node.web$getDescriptor();
        } catch (RuntimeException unavailable) {
            return null;
        }
        if (description == null) return null;
        String name = description.customName();
        if (name == null || name.length() <= MAX_NAME_LENGTH) return description;
        int end = Character.isHighSurrogate(name.charAt(MAX_NAME_LENGTH - 1)) ? MAX_NAME_LENGTH - 1 : MAX_NAME_LENGTH;
        return new GridNodeDescriptor(description.device(), name.substring(0, end));
    }

    void endSample() {
        if (initiators != null) initiators.clear();
    }

    void discard(@NotNull StableKey key) {
        if (pending != null) pending.discard(key);
    }

    @Nullable
    DeviceFlows detach() {
        DeviceFlows batch = pending;
        pending = null;
        return batch;
    }
}
