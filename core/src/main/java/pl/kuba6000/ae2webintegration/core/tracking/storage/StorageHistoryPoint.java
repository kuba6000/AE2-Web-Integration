package pl.kuba6000.ae2webintegration.core.tracking.storage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

import pl.kuba6000.ae2webintegration.core.identity.StableKey;

/** Stock is an observed absolute amount; flow records transferred quantities and accepted operation counts. */
@Desugar
public record StorageHistoryPoint(long observedAt, long generation, @NotNull Kind kind, @Nullable StableKey itemKey,
    long quantity, long input, long output, long inputOperations, long outputOperations, @Nullable Long flowFrom,
    @NotNull List<DeviceFlows.Transfer> devices) {

    public StorageHistoryPoint(long observedAt, long generation, @NotNull Kind kind, @Nullable StableKey itemKey,
        long quantity, long input, long output, long inputOperations, long outputOperations, @Nullable Long flowFrom) {
        this(
            observedAt,
            generation,
            kind,
            itemKey,
            quantity,
            input,
            output,
            inputOperations,
            outputOperations,
            flowFrom,
            Collections.emptyList());
    }

    public StorageHistoryPoint {
        if (devices.isEmpty()) devices = Collections.emptyList();
        else {
            if (kind != Kind.FLOW) throw new IllegalArgumentException("Only Flow points can have device details");
            devices = Collections.unmodifiableList(new ArrayList<>(devices));
        }
    }

    public enum Kind {
        STOCK,
        FLOW,
        OBSERVATION,
        FLOW_OBSERVATION,
        GAP
    }
}
