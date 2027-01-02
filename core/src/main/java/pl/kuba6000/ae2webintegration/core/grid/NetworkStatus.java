package pl.kuba6000.ae2webintegration.core.grid;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

import pl.kuba6000.ae2webintegration.core.AE2Controller;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEKey;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceDescriptor;

/** One server-thread capture. Only detached resource descriptions leave the builder. */
@Desugar
public record NetworkStatus(int nodeCount, boolean channelsEnabled, boolean truncated, boolean infiniteEnergy,
    @Nullable Double storedEnergy, @Nullable Double maxEnergy, @Nullable Double averageInput,
    @Nullable Double averageUsage, @Nullable Integer channelsUsed, @NotNull List<Machine> machines) {

    public static final int MAX_NODES = 16_384;
    private static final int MAX_GROUPS = 1_024;

    @Desugar
    public record Machine(@NotNull ResourceDescriptor resource, int count, @Nullable Double idlePower,
        @Nullable Boolean missingChannel) {}

    /** Group before resolving display metadata so repeated nodes share one lookup. */
    @Desugar
    private record Group(@NotNull IAEKey identity, @Nullable Boolean missingChannel) {}

    private static final class Totals {

        final @Nullable ResourceDescriptor resource;
        int count;
        double idlePower;

        Totals(IAEKey item) {
            resource = AE2Controller.itemIdentities.describe(item);
        }
    }

    public static final class Builder {

        private final int nodeCount;
        private final boolean channelsEnabled;
        private final Map<Group, Totals> groups = new LinkedHashMap<>();
        private int visited;
        private boolean truncated;
        private boolean infiniteEnergy;

        public Builder(int nodeCount, boolean channelsEnabled) {
            this.nodeCount = nodeCount;
            this.channelsEnabled = channelsEnabled;
        }

        public void infiniteEnergy() {
            infiniteEnergy = true;
        }

        /** Call before inspecting each node, including nodes without a visual representation. */
        public boolean visitNode() {
            if (visited == MAX_NODES) {
                truncated = true;
                return false;
            }
            visited++;
            return true;
        }

        public void add(@NotNull IAEKey identity, @Nullable Double idlePower, @Nullable Boolean missingChannel) {
            Group group = new Group(identity, channelsEnabled ? missingChannel : null);
            Totals totals = groups.get(group);
            if (totals == null) {
                if (groups.size() == MAX_GROUPS) {
                    truncated = true;
                    return;
                }
                totals = new Totals(identity);
                groups.put(group, totals);
            }
            totals.count++;
            // A single unknown reading makes the group total unknown. Convert non-finite sums at capture.
            totals.idlePower += idlePower == null ? Double.NaN : idlePower;
        }

        public @NotNull NetworkStatus build(@Nullable Double storedEnergy, @Nullable Double maxEnergy,
            @Nullable Double averageInput, @Nullable Double averageUsage, @Nullable Integer channelsUsed) {
            List<Machine> machines = new ArrayList<>(groups.size());
            groups.forEach((group, totals) -> {
                ResourceDescriptor resource = totals.resource;
                // A later group can invalidate a previously resolved key.
                if (resource == null || resource.itemKey() == null
                    || AE2Controller.itemIdentities.isAmbiguous(resource.itemKey())) return;
                machines.add(new Machine(resource, totals.count, finite(totals.idlePower), group.missingChannel()));
            });
            return new NetworkStatus(
                nodeCount,
                channelsEnabled,
                truncated,
                infiniteEnergy,
                finite(storedEnergy),
                finite(maxEnergy),
                finite(averageInput),
                finite(averageUsage),
                channelsEnabled ? channelsUsed : null,
                machines);
        }

        private static @Nullable Double finite(@Nullable Double value) {
            return value != null && Double.isFinite(value) ? value : null;
        }
    }
}
