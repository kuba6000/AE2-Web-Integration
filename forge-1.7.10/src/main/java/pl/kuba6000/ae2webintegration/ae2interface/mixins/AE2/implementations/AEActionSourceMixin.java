package pl.kuba6000.ae2webintegration.ae2interface.mixins.AE2.implementations;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;

import appeng.api.networking.IGridNode;
import appeng.api.networking.security.IActionHost;
import appeng.api.networking.security.MachineSource;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEActionSource;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGridNode;

@Mixin(value = MachineSource.class, remap = false)
public abstract class AEActionSourceMixin implements IAEActionSource {

    @Override
    public @Nullable IAEGridNode web$getMachineNode(@NotNull IAEGrid grid) {
        MachineSource source = (MachineSource) (Object) this;
        if (source.isPlayer()) return null;
        IActionHost actor = source.via;
        if (actor == null) return null;
        // A machine may pass a method reference for its action host. The node identifies the actual device.
        IGridNode node = actor.getActionableNode();
        return node != null && node.getGrid() == grid ? (IAEGridNode) node : null;
    }
}
