package pl.kuba6000.ae2webintegration.ae2interface.mixins.AE2.implementations;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;

import appeng.api.networking.IGridNode;
import appeng.api.networking.security.IActionHost;
import appeng.api.networking.security.IActionSource;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEActionSource;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGridNode;

@Mixin(value = IActionSource.class, remap = false)
public interface AEActionSourceMixin extends IAEActionSource {

    @Override
    default @Nullable IAEGridNode web$getMachineNode(@NotNull IAEGrid grid) {
        IActionSource source = (IActionSource) this;
        if (source.player()
            .isPresent()) return null;
        IActionHost actor = source.machine()
            .orElse(null);
        if (actor == null) return null;
        // A machine may pass a method reference for its action host. The node identifies the actual device.
        IGridNode node = actor.getActionableNode();
        return node != null && node.getGrid() == grid ? (IAEGridNode) node : null;
    }
}
