package pl.kuba6000.ae2webintegration.ae2interface.mixins.AE2.implementations;

import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraftforge.common.util.ForgeDirection;

import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;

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
            ForgeDirection face = part.getSide();
            if (face == null || face == ForgeDirection.UNKNOWN
                || part.getHost() == null
                || part.getHost()
                    .getPart(face) != part)
                return null;
            tile = part.getTile();
            if (tile == null || tile.isInvalid() || tile.getWorldObj() == null) return null;
            side = GridSide.valueOf(face.name());
            // Legacy AE2 uses the same item registry entry for multiple bus types.
            ItemStack stack = part.getItemStack();
            if (stack == null || stack.getItem() == null) return null;
            String id = GameData.getItemRegistry()
                .getNameForObject(stack.getItem());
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
                if (world == null || !world.blockExists(location.x, location.y, location.z)) return null;
                tile = world.getTileEntity(location.x, location.y, location.z);
                if (tile == null || tile instanceof IPartHost) return null;
            }
            side = GridSide.NONE;
            if (tile.isInvalid() || tile.getWorldObj() == null
                || !tile.getWorldObj()
                    .blockExists(tile.xCoord, tile.yCoord, tile.zCoord))
                return null;
            type = GameData.getBlockRegistry()
                .getNameForObject(tile.getBlockType());
            if (type == null) return null;
        }
        int dimension = tile.getWorldObj().provider.dimensionId;
        DimensionalCoords coords = new DimensionalCoords(dimension, tile.xCoord, tile.yCoord, tile.zCoord);
        ICustomNameObject named = machine instanceof ICustomNameObject owner ? owner
            : side == GridSide.NONE && tile instanceof ICustomNameObject block ? block : null;
        String name = named != null && named.hasCustomName() ? named.getCustomName() : null;
        return new GridNodeDescriptor(new GridDeviceKey(coords, side, type), name);
    }
}
