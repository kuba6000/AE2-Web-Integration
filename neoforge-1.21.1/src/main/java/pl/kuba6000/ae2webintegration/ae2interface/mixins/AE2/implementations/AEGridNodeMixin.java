package pl.kuba6000.ae2webintegration.ae2interface.mixins.AE2.implementations;

import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;

import appeng.api.networking.IGridNode;
import pl.kuba6000.ae2webintegration.ae2interface.implementations.GridNodeDescriptors;
import pl.kuba6000.ae2webintegration.core.grid.GridNodeDescriptor;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGridNode;

@Mixin(value = IGridNode.class, remap = false)
public interface AEGridNodeMixin extends IAEGridNode {

    @Override
    default @Nullable GridNodeDescriptor web$getDescriptor() {
        return GridNodeDescriptors.describe((IGridNode) this);
    }
}
