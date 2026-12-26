package pl.kuba6000.ae2webintegration.ae2interface.implementations;

import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraftforge.common.util.ForgeDirection;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import appeng.api.networking.IGridNode;
import appeng.api.networking.security.IActionHost;
import appeng.api.networking.security.MachineSource;
import appeng.helpers.ICustomNameObject;
import appeng.parts.AEBasePart;
import cpw.mods.fml.common.registry.GameData;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;
import pl.kuba6000.ae2webintegration.core.tracking.storage.FlowDevice;

public enum FlowDeviceResolver implements FlowDevice.Resolver {

    INSTANCE;

    @Override
    public @Nullable Object host(@NotNull IAEGrid grid, @NotNull Object source) {
        if (!(source instanceof MachineSource machine) || machine.isPlayer()) return null;
        IActionHost actor = machine.via;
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
            ForgeDirection face = part.getSide();
            if (face == null || face == ForgeDirection.UNKNOWN
                || part.getHost() == null
                || part.getHost()
                    .getPart(face) != part)
                return null;
            tile = part.getTile();
            if (tile == null || tile.isInvalid() || tile.getWorldObj() == null) return null;
            side = face.name();
            // Legacy AE2 uses the same item registry entry for multiple bus types.
            ItemStack stack = part.getItemStack();
            String id = GameData.getItemRegistry()
                .getNameForObject(stack.getItem());
            if (id == null) return null;
            type = id + "@" + stack.getItemDamage();
        } else if (host instanceof TileEntity block) {
            tile = block;
            side = "NONE";
            if (tile.isInvalid() || tile.getWorldObj() == null
                || !tile.getWorldObj()
                    .blockExists(tile.xCoord, tile.yCoord, tile.zCoord))
                return null;
            type = GameData.getBlockRegistry()
                .getNameForObject(tile.getBlockType());
            if (type == null) return null;
        } else {
            return null;
        }
        String dimension = Integer.toString(tile.getWorldObj().provider.dimensionId);
        FlowDevice device = new FlowDevice(dimension, tile.xCoord, tile.yCoord, tile.zCoord, side, type);
        String name = host instanceof ICustomNameObject named && named.hasCustomName() ? named.getCustomName() : null;
        return new FlowDevice.Description(device, name);
    }
}
