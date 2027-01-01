package pl.kuba6000.ae2webintegration.core.interfaces;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/** Source of a native AE2 action. */
public interface IAEActionSource {

    /** Device acting directly or on a player's behalf, or null if no node belongs to the specified grid. */
    @Nullable
    IAEGridNode web$getMachineNode(@NotNull IAEGrid grid);
}
