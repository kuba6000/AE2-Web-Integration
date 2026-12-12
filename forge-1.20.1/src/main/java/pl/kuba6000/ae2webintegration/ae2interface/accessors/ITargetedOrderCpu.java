package pl.kuba6000.ae2webintegration.ae2interface.accessors;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import appeng.api.networking.IGrid;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.networking.crafting.ICraftingSubmitResult;
import appeng.me.helpers.PlayerSource;

public interface ITargetedOrderCpu {

    /** Submit to this CPU's owning cluster. A null player source selects the CPU's machine source. */
    @NotNull
    ICraftingSubmitResult web$submitToCluster(@NotNull IGrid grid, @NotNull ICraftingPlan plan,
        @Nullable PlayerSource playerSource);
}
