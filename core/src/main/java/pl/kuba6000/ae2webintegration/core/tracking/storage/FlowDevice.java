package pl.kuba6000.ae2webintegration.core.tracking.storage;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

/** Network-local initiator identity. A custom name can change without moving the device. */
@Desugar
public record FlowDevice(@NotNull String dimension, int x, int y, int z, @NotNull Side side, @NotNull String type) {

    /** Attachment face of an AE2 part, or NONE for a full block. Names are stored in SQLite and sent over HTTP. */
    public enum Side {
        NONE,
        DOWN,
        UP,
        NORTH,
        SOUTH,
        WEST,
        EAST
    }

    @Desugar
    public record Description(@NotNull FlowDevice device, @Nullable String name) {}

    /** All transfers from this device in a saved interval share its last observed description. */
    @Desugar
    public record Transfer(@NotNull Description initiator, long input, long output, long inputOperations,
        long outputOperations) {}
}
