package pl.kuba6000.ae2webintegration.core.tracking;

import org.jetbrains.annotations.NotNull;

import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageObservation;

/**
 * Consumer of complete stock reads, called on the server thread inside {@link StorageTrackingCoordinator#tick}. It
 * must not block, read native state or throw.
 */
public interface StockObservationListener {

    /** Complete absolute stock, its native source, and the next regular sample time in milliseconds. */
    void stockObserved(@NotNull StableKey grid, @NotNull IAEGrid source, @NotNull StorageObservation observation,
        long nextSample);

    /** A read failed or the storage topology changed. Discard earlier stock until a complete read succeeds. */
    void stockInvalidated(@NotNull StableKey grid);
}
