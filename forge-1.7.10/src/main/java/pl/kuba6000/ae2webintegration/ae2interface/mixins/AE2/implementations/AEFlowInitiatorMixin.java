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
import pl.kuba6000.ae2webintegration.core.interfaces.IAEFlowInitiator;
import pl.kuba6000.ae2webintegration.core.tracking.storage.FlowDevice;

@Mixin(value = IGridNode.class, remap = false)
public interface AEFlowInitiatorMixin extends IAEFlowInitiator {

    @Override
    default @Nullable FlowDevice.Description web$getFlowDeviceDescription() {
        IGridNode node = (IGridNode) this;
        IGridHost machine = node.getMachine();
        if (machine == null) return null;
        TileEntity tile;
        FlowDevice.Side side;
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
            side = FlowDevice.Side.valueOf(face.name());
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
            side = FlowDevice.Side.NONE;
            if (tile.isInvalid() || tile.getWorldObj() == null
                || !tile.getWorldObj()
                    .blockExists(tile.xCoord, tile.yCoord, tile.zCoord))
                return null;
            type = GameData.getBlockRegistry()
                .getNameForObject(tile.getBlockType());
            if (type == null) return null;
        }
        String dimension = Integer.toString(tile.getWorldObj().provider.dimensionId);
        FlowDevice device = new FlowDevice(dimension, tile.xCoord, tile.yCoord, tile.zCoord, side, type);
        ICustomNameObject named = machine instanceof ICustomNameObject owner ? owner
            : side == FlowDevice.Side.NONE && tile instanceof ICustomNameObject block ? block : null;
        String name = named != null && named.hasCustomName() ? named.getCustomName() : null;
        return new FlowDevice.Description(device, name);
    }
}
