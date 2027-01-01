package pl.kuba6000.ae2webintegration.ae2interface.implementations;

import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraftforge.common.util.ForgeDirection;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import appeng.api.networking.IGridBlock;
import appeng.api.networking.IGridHost;
import appeng.api.networking.IGridNode;
import appeng.api.parts.IPart;
import appeng.api.parts.IPartHost;
import appeng.api.util.DimensionalCoord;
import appeng.helpers.ICustomNameObject;
import appeng.parts.AEBasePart;
import cpw.mods.fml.common.registry.GameData;
import pl.kuba6000.ae2webintegration.core.api.DimensionalCoords;
import pl.kuba6000.ae2webintegration.core.grid.GridDeviceKey;
import pl.kuba6000.ae2webintegration.core.grid.GridNodeDescriptor;
import pl.kuba6000.ae2webintegration.core.grid.GridSide;

public final class GridNodeDescriptors {

    private GridNodeDescriptors() {}

    public static @Nullable GridNodeDescriptor describe(@NotNull IGridNode node) {
        IGridHost machine = node.getMachine();
        if (machine == null) return null;
        if (machine instanceof AEBasePart part) return describePart(part);
        TileEntity tile = machine instanceof TileEntity block ? block : resolveHostBlock(node, machine);
        if (tile == null) return null;
        return describeBlock(machine, tile);
    }

    private static @Nullable GridNodeDescriptor describePart(@NotNull AEBasePart part) {
        ForgeDirection face = part.getSide();
        if (face == null || face == ForgeDirection.UNKNOWN) return null;
        IPartHost host = part.getHost();
        if (host == null || host.getPart(face) != part) return null;
        TileEntity tile = part.getTile();
        if (tile == null || tile.isInvalid() || tile.getWorldObj() == null) return null;
        // Legacy AE2 uses the same item registry entry for multiple bus types.
        ItemStack stack = part.getItemStack();
        if (stack == null || stack.getItem() == null) return null;
        String id = GameData.getItemRegistry()
            .getNameForObject(stack.getItem());
        if (id == null) return null;
        return descriptor(tile, GridSide.valueOf(face.name()), id + "@" + stack.getItemDamage(), part);
    }

    private static @Nullable TileEntity resolveHostBlock(@NotNull IGridNode node, @NotNull IGridHost machine) {
        // Some machines expose their logic as the grid host. Only use the node's own loaded block.
        IGridBlock gridBlock = node.getGridBlock();
        if (machine instanceof IPart || gridBlock == null || !gridBlock.isWorldAccessible()) return null;
        DimensionalCoord location = gridBlock.getLocation();
        if (location == null) return null;
        World world = location.getWorld();
        if (world == null || !world.blockExists(location.x, location.y, location.z)) return null;
        TileEntity tile = world.getTileEntity(location.x, location.y, location.z);
        return tile instanceof IPartHost ? null : tile;
    }

    private static @Nullable GridNodeDescriptor describeBlock(@NotNull IGridHost machine, @NotNull TileEntity tile) {
        if (tile.isInvalid() || tile.getWorldObj() == null
            || !tile.getWorldObj()
                .blockExists(tile.xCoord, tile.yCoord, tile.zCoord))
            return null;
        String type = GameData.getBlockRegistry()
            .getNameForObject(tile.getBlockType());
        if (type == null) return null;
        return descriptor(tile, GridSide.NONE, type, machine);
    }

    private static @NotNull GridNodeDescriptor descriptor(@NotNull TileEntity tile, @NotNull GridSide side,
        @NotNull String type, @NotNull IGridHost machine) {
        int dimension = tile.getWorldObj().provider.dimensionId;
        DimensionalCoords coords = new DimensionalCoords(dimension, tile.xCoord, tile.yCoord, tile.zCoord);
        ICustomNameObject named = machine instanceof ICustomNameObject owner ? owner
            : side == GridSide.NONE && tile instanceof ICustomNameObject block ? block : null;
        String name = named != null && named.hasCustomName() ? named.getCustomName() : null;
        return new GridNodeDescriptor(new GridDeviceKey(coords, side, type), name);
    }
}
