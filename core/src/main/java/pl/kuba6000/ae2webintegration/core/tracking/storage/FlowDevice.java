package pl.kuba6000.ae2webintegration.core.tracking.storage;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;

/** Network-local initiator identity. A custom name can change without moving the device. */
@Desugar
public record FlowDevice(@NotNull String dimension, int x, int y, int z, @NotNull String side, @NotNull String type) {

    /** Both calls run on the producer thread. Reject players and foreign hosts before using cached metadata. */
    public interface Resolver {

        @Nullable
        Object host(@NotNull IAEGrid grid, @NotNull Object source);

        @Nullable
        Description describe(@NotNull Object host);
    }

    @Desugar
    public record Description(@NotNull FlowDevice device, @Nullable String name) {}

    /** Sequence orders name observations across resources within a single saved interval. */
    @Desugar
    public record Transfer(@NotNull FlowDevice device, @Nullable String name, long input, long output,
        long inputOperations, long outputOperations, long sequence) {}
}
