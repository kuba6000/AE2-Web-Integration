package pl.kuba6000.ae2webintegration.ae2interface.implementations;

import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import appeng.api.networking.IGridNode;
import appeng.api.networking.security.IActionHost;
import appeng.api.util.AEPartLocation;
import appeng.helpers.ICustomNameObject;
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
        if (!(actor instanceof AEBasePart) && !(actor instanceof TileEntity)) return null;
        IGridNode node = actor.getActionableNode();
        return node != null && node.getGrid() == grid ? actor : null;
    }

    @Override
    public @Nullable FlowDevice.Description describe(@NotNull Object host) {
        TileEntity tile;
        String side;
        String type;
        if (host instanceof AEBasePart part) {
            AEPartLocation face = part.getSide();
            if (face == null || face == AEPartLocation.INTERNAL
                || part.getHost() == null
                || part.getHost()
                    .getPart(face) != part)
                return null;
            tile = part.getTile();
            if (tile == null || tile.isInvalid() || tile.getWorld() == null) return null;
            side = face.name();
            // Legacy AE2 uses the same item registry entry for multiple bus types.
            ItemStack stack = part.getItemStack();
            ResourceLocation id = stack.getItem()
                .getRegistryName();
            if (id == null) return null;
            type = id + "@" + stack.getItemDamage();
        } else if (host instanceof TileEntity block) {
            tile = block;
            side = "NONE";
            if (tile.isInvalid() || tile.getWorld() == null
                || !tile.getWorld()
                    .isBlockLoaded(tile.getPos()))
                return null;
            ResourceLocation id = tile.getBlockType()
                .getRegistryName();
            if (id == null) return null;
            type = id.toString();
        } else {
            return null;
        }
        String dimension = Integer.toString(tile.getWorld().provider.getDimension());
        BlockPos pos = tile.getPos();
        FlowDevice device = new FlowDevice(dimension, pos.getX(), pos.getY(), pos.getZ(), side, type);
        String name = host instanceof ICustomNameObject named && named.hasCustomInventoryName()
            ? named.getCustomInventoryName()
            : null;
        return new FlowDevice.Description(device, name);
    }
}
