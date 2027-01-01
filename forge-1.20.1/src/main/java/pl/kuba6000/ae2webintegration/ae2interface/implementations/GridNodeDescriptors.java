package pl.kuba6000.ae2webintegration.ae2interface.implementations;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.Nameable;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraftforge.registries.ForgeRegistries;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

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

public final class GridNodeDescriptors {

    private GridNodeDescriptors() {}

    public static @Nullable GridNodeDescriptor describe(@NotNull IGridNode node) {
        Object owner = node.getOwner();
        if (owner instanceof AEBasePart part) return describePart(part);
        BlockEntity block;
        if (owner instanceof BlockEntity entity) {
            block = entity;
        } else {
            if (owner == null || owner instanceof IPart) return null;
            block = resolveHostBlock(node);
        }
        if (block == null) return null;
        Nameable named = owner instanceof Nameable nameable ? nameable
            : block instanceof Nameable entityName ? entityName : null;
        return describeBlock(block, named);
    }

    private static @Nullable GridNodeDescriptor describePart(@NotNull AEBasePart part) {
        Direction face = part.getSide();
        if (face == null) return null;
        IPartHost host = part.getHost();
        if (host == null || host.getPart(face) != part) return null;
        DimensionalCoords coords = coordinates(host.getBlockEntity());
        if (coords == null) return null;
        String type = IPartItem.getId(part.getPartItem())
            .toString();
        return descriptor(coords, GridSide.valueOf(face.name()), type, part.getCustomName());
    }

    private static @Nullable BlockEntity resolveHostBlock(@NotNull IGridNode gridNode) {
        // An in-world node can be owned by machine logic. Never load a chunk or create a block entity.
        if (!(gridNode instanceof InWorldGridNode node)) return null;
        BlockPos location = node.getLocation();
        LevelChunk chunk = node.getLevel()
            .getChunkSource()
            .getChunkNow(location.getX() >> 4, location.getZ() >> 4);
        if (chunk == null) return null;
        BlockEntity block = chunk.getBlockEntity(location, LevelChunk.EntityCreationType.CHECK);
        return block instanceof IPartHost ? null : block;
    }

    private static @Nullable GridNodeDescriptor describeBlock(@NotNull BlockEntity block, @Nullable Nameable named) {
        DimensionalCoords coords = coordinates(block);
        if (coords == null) return null;
        ResourceLocation id = ForgeRegistries.BLOCKS.getKey(
            block.getBlockState()
                .getBlock());
        if (id == null) return null;
        String type = id.toString();
        return descriptor(coords, GridSide.NONE, type, named == null ? null : named.getCustomName());
    }

    private static @Nullable DimensionalCoords coordinates(@Nullable BlockEntity block) {
        if (block == null || block.isRemoved()) return null;
        Level level = block.getLevel();
        if (level == null) return null;
        BlockPos pos = block.getBlockPos();
        String dimension = level.dimension()
            .location()
            .toString();
        return new DimensionalCoords(dimension, pos.getX(), pos.getY(), pos.getZ());
    }

    private static @NotNull GridNodeDescriptor descriptor(@NotNull DimensionalCoords coords, @NotNull GridSide side,
        @NotNull String type, @Nullable Component name) {
        return new GridNodeDescriptor(new GridDeviceKey(coords, side, type), name == null ? null : name.getString());
    }
}
