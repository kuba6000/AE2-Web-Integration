package pl.kuba6000.ae2webintegration.ae2interface.implementations;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.Nameable;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraftforge.registries.ForgeRegistries;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import appeng.api.networking.IGridNode;
import appeng.api.networking.security.IActionHost;
import appeng.api.parts.IPartItem;
import appeng.helpers.InterfaceLogicHost;
import appeng.helpers.patternprovider.PatternProviderLogicHost;
import appeng.me.helpers.MachineSource;
import appeng.parts.AEBasePart;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;
import pl.kuba6000.ae2webintegration.core.tracking.storage.FlowDevice;

public enum FlowDeviceResolver implements FlowDevice.Resolver {

    INSTANCE;

    @Override
    public @Nullable Object host(@NotNull IAEGrid grid, @NotNull Object source) {
        if (!(source instanceof MachineSource machine) || machine.player()
            .isPresent()) return null;
        IActionHost actor = machine.machine()
            .orElse(null);
        if (actor == null) return null;
        IGridNode node = actor.getActionableNode();
        if (node == null || node.getGrid() != grid) return null;
        Object owner = node.getOwner();
        // InterfaceLogic and PatternProviderLogic pass mainNode::getNode as its action host.
        if (owner != actor && !(owner instanceof InterfaceLogicHost) && !(owner instanceof PatternProviderLogicHost))
            return null;
        return owner instanceof AEBasePart || owner instanceof BlockEntity ? owner : null;
    }

    @Override
    public @Nullable FlowDevice.Description describe(@NotNull Object host) {
        BlockEntity block;
        String side;
        String type;
        Component name;
        if (host instanceof AEBasePart part) {
            Direction face = part.getSide();
            if (face == null || part.getHost() == null
                || part.getHost()
                    .getPart(face) != part)
                return null;
            block = part.getHost()
                .getBlockEntity();
            side = face.name();
            type = IPartItem.getId(part.getPartItem())
                .toString();
            name = part.getCustomName();
        } else if (host instanceof BlockEntity entity) {
            block = entity;
            side = "NONE";
            ResourceLocation id = ForgeRegistries.BLOCKS.getKey(
                block.getBlockState()
                    .getBlock());
            if (id == null) return null;
            type = id.toString();
            name = block instanceof Nameable named ? named.getCustomName() : null;
        } else {
            return null;
        }
        if (block.isRemoved() || block.getLevel() == null) return null;
        BlockPos pos = block.getBlockPos();
        String dimension = block.getLevel()
            .dimension()
            .location()
            .toString();
        FlowDevice device = new FlowDevice(dimension, pos.getX(), pos.getY(), pos.getZ(), side, type);
        return new FlowDevice.Description(device, name == null ? null : name.getString());
    }
}
