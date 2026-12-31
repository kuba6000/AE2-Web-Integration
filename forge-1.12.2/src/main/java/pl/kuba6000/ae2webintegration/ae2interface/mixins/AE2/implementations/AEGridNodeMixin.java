package pl.kuba6000.ae2webintegration.ae2interface.mixins.AE2.implementations;

import net.minecraft.block.Block;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;

import appeng.api.networking.IGridBlock;
import appeng.api.networking.IGridHost;
import appeng.api.networking.IGridNode;
import appeng.api.parts.IPart;
import appeng.api.parts.IPartHost;
import appeng.api.util.AEPartLocation;
import appeng.api.util.DimensionalCoord;
import appeng.helpers.ICustomNameObject;
import appeng.parts.AEBasePart;
import pl.kuba6000.ae2webintegration.core.api.DimensionalCoords;
import pl.kuba6000.ae2webintegration.core.grid.GridDeviceKey;
import pl.kuba6000.ae2webintegration.core.grid.GridNodeDescriptor;
import pl.kuba6000.ae2webintegration.core.grid.GridSide;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGridNode;

@Mixin(value = IGridNode.class, remap = false)
public interface AEGridNodeMixin extends IAEGridNode {

    @Override
    default @Nullable GridNodeDescriptor web$getDescriptor() {
        IGridNode node = (IGridNode) this;
        IGridHost machine = node.getMachine();
        if (machine == null) return null;
        TileEntity tile;
        GridSide side;
        String type;
        if (machine instanceof AEBasePart part) {
            AEPartLocation face = part.getSide();
            if (face == null || face == AEPartLocation.INTERNAL
                || part.getHost() == null
                || part.getHost()
                    .getPart(face) != part)
                return null;
            tile = part.getTile();
            if (tile == null || tile.isInvalid() || tile.getWorld() == null) return null;
            side = GridSide.valueOf(face.name());
            // Legacy AE2 uses the same item registry entry for multiple bus types.
            ItemStack stack = part.getItemStack();
            if (stack == null || stack.isEmpty()) return null;
            ResourceLocation id = stack.getItem()
                .getRegistryName();
            if (id == null) return null;
            type = id + "@" + stack.getItemDamage();
        } else {
            if (machine instanceof TileEntity block) {
                tile = block;
            } else {
                // Some machines expose their logic as the grid host. Only use the node's own loaded block.
                IGridBlock gridBlock = node.getGridBlock();
                if (machine instanceof IPart || gridBlock == null || !gridBlock.isWorldAccessible()) return null;
                DimensionalCoord location = gridBlock.getLocation();
                if (location == null) return null;
                World world = location.getWorld();
                BlockPos position = new BlockPos(location.x, location.y, location.z);
                if (world == null || !world.isBlockLoaded(position)) return null;
                tile = world.getTileEntity(position);
                if (tile == null || tile instanceof IPartHost) return null;
            }
            side = GridSide.NONE;
            if (tile.isInvalid() || tile.getWorld() == null
                || !tile.getWorld()
                    .isBlockLoaded(tile.getPos()))
                return null;
            Block blockType = tile.getBlockType();
            if (blockType == null) return null;
            ResourceLocation id = blockType.getRegistryName();
            if (id == null) return null;
            type = id.toString();
        }
        int dimension = tile.getWorld().provider.getDimension();
        BlockPos pos = tile.getPos();
        DimensionalCoords coords = new DimensionalCoords(dimension, pos.getX(), pos.getY(), pos.getZ());
        ICustomNameObject named = machine instanceof ICustomNameObject owner ? owner
            : side == GridSide.NONE && tile instanceof ICustomNameObject block ? block : null;
        String name = named != null && named.hasCustomInventoryName() ? named.getCustomInventoryName() : null;
        return new GridNodeDescriptor(new GridDeviceKey(coords, side, type), name);
    }
}
