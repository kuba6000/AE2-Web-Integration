package pl.kuba6000.ae2webintegration.ae2interface.mixins.AE2.implementations;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import appeng.api.networking.IGridNode;
import appeng.api.networking.security.IActionHost;
import appeng.api.networking.security.MachineSource;
import appeng.api.networking.security.PlayerSource;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEActionSource;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGridNode;

@Mixin(value = { MachineSource.class, PlayerSource.class }, remap = false)
public abstract class AEActionSourceMixin implements IAEActionSource {

    @Shadow(remap = false)
    @Final
    @Nullable
    public IActionHost via;

    @Override
    public @Nullable IAEGridNode web$getMachineNode(@NotNull IAEGrid grid) {
        if (via == null) return null;
        IGridNode node = via.getActionableNode();
        return node != null && node.getGrid() == grid ? (IAEGridNode) node : null;
    }
}
