package pl.kuba6000.ae2webintegration.ae2interface.mixins.AE2.implementations;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.Nameable;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraftforge.registries.ForgeRegistries;

import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;

import appeng.api.networking.IGridNode;
import appeng.api.parts.IPart;
import appeng.api.parts.IPartHost;
import appeng.api.parts.IPartItem;
import appeng.me.InWorldGridNode;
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
        Object owner = ((IGridNode) this).getOwner();
        BlockEntity block;
        GridSide side;
        String type;
        Component name;
        if (owner instanceof AEBasePart part) {
            Direction face = part.getSide();
            if (face == null || part.getHost() == null
                || part.getHost()
                    .getPart(face) != part)
                return null;
            block = part.getHost()
                .getBlockEntity();
            if (block == null || block.isRemoved() || block.getLevel() == null) return null;
            side = GridSide.valueOf(face.name());
            type = IPartItem.getId(part.getPartItem())
                .toString();
            name = part.getCustomName();
        } else {
            if (owner instanceof BlockEntity entity) {
                block = entity;
            } else {
                // An in-world node can be owned by machine logic. Never load a chunk or create a block entity.
                if (owner == null || owner instanceof IPart || !(this instanceof InWorldGridNode node)) return null;
                BlockPos location = node.getLocation();
                LevelChunk chunk = node.getLevel()
                    .getChunkSource()
                    .getChunkNow(location.getX() >> 4, location.getZ() >> 4);
                if (chunk == null) return null;
                block = chunk.getBlockEntity(location, LevelChunk.EntityCreationType.CHECK);
                if (block == null || block instanceof IPartHost) return null;
            }
            if (block.isRemoved() || block.getLevel() == null) return null;
            side = GridSide.NONE;
            ResourceLocation id = ForgeRegistries.BLOCKS.getKey(
                block.getBlockState()
                    .getBlock());
            if (id == null) return null;
            type = id.toString();
            name = owner instanceof Nameable named ? named.getCustomName()
                : block instanceof Nameable entityName ? entityName.getCustomName() : null;
        }
        BlockPos pos = block.getBlockPos();
        String dimension = block.getLevel()
            .dimension()
            .location()
            .toString();
        DimensionalCoords coords = new DimensionalCoords(dimension, pos.getX(), pos.getY(), pos.getZ());
        return new GridNodeDescriptor(new GridDeviceKey(coords, side, type), name == null ? null : name.getString());
    }
}
