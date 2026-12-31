package pl.kuba6000.ae2webintegration.core.interfaces;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/** Source of a native AE2 action. */
public interface IAEActionSource {

    /** Current machine node in the specified grid, or null for player actions and unavailable nodes. */
    @Nullable
    IAEGridNode web$getMachineNode(@NotNull IAEGrid grid);
}
