package pl.kuba6000.ae2webintegration.core.tracking;

import org.jetbrains.annotations.NotNull;

import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageObservation;

/**
 * Server-thread consumer of full stock observations. Interest controls scheduling only. A complete read
 * from another source can arrive before this listener first asks, including during viewer activation.
 */
public interface StockObservationListener {

    enum Interest {
        NONE,
        PERIODIC,
        REFRESH
    }

    /** Read cached state only. Keep REFRESH until a complete observation arrives or interest ends. */
    @NotNull
    Interest stockInterest(@NotNull StableKey grid);

    /** Complete absolute stock, its native source, and the next regular sample time in milliseconds. */
    void stockObserved(@NotNull StableKey grid, @NotNull IAEGrid source, @NotNull StorageObservation observation,
        long nextSample);

    /** A read failed or the storage topology changed. Discard earlier stock until a complete read succeeds. */
    void stockInvalidated(@NotNull StableKey grid);
}
