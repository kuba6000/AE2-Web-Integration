package pl.kuba6000.ae2webintegration.ae2interface.mixins.AE2.implementations;

import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.fluids.FluidRegistry;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;

import appeng.api.AEApi;
import appeng.api.storage.data.IAEFluidStack;
import appeng.api.storage.data.IAEItemStack;
import appeng.api.storage.data.IAEStack;
import appeng.fluids.util.AEFluidStack;
import appeng.util.item.AEItemStack;
import pl.kuba6000.ae2webintegration.ae2interface.legacy.ChannelTypes;
import pl.kuba6000.ae2webintegration.ae2interface.legacy.LegacyItemIdentity;
import pl.kuba6000.ae2webintegration.ae2interface.legacy.LegacyResourceBaseline;
import pl.kuba6000.ae2webintegration.core.api.AddonType;
import pl.kuba6000.ae2webintegration.core.api.ResourceType;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGenericStack;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEKey;

@Mixin(value = IAEStack.class, remap = false)
public interface AEStackMixin<T extends IAEStack<T>> extends IAEStack<T>, IAEKey, IAEGenericStack {

    @Override
    default @NotNull ResourceType web$getResourceType() {
        if (this instanceof IAEItemStack) return ResourceType.ITEM;
        if (this instanceof IAEFluidStack) return ResourceType.FLUID;
        return ResourceType.OTHER;
    }

    @Override
    default @Nullable AddonType web$getAddonType() {
        if (web$getResourceType() != ResourceType.OTHER) return null;
        try {
            return ((ChannelTypes.Provider) AEApi.instance()
                .storage()).web$getChannelTypes()
                    .lookup(getChannel());
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    @Override
    default boolean web$supportsStableIdentity() {
        IAEStack<?> stack = this;
        return stack instanceof AEItemStack || stack instanceof AEFluidStack || web$getAddonType() != null;
    }

    @Override
    default @Nullable StableKey web$getKey() {
        if (web$getResourceType() != ResourceType.OTHER) return LegacyItemIdentity.encode(this);
        AddonType type = web$getAddonType();
        if (type == null) return null;
        IAEStack<?> copy = LegacyItemIdentity.copy(this);
        return copy == null ? null : LegacyItemIdentity.encodeChannel(copy, type.id());
    }

    @Override
    default @Nullable StableKey web$getCopiedKey() {
        AddonType type = web$getAddonType();
        return type == null ? LegacyItemIdentity.encode(this) : LegacyItemIdentity.encodeChannel(this, type.id());
    }

    @Override
    default @Nullable StableKey web$getBaseKey() {
        IAEStack<?> stack = this;
        if (stack instanceof AEItemStack nativeStack) {
            Item item = nativeStack.getItem();
            int sourceMaxDamage = !item.getHasSubtypes() && item.isDamageable()
                ? item.getMaxDamage(nativeStack.asItemStackRepresentation())
                : 0;
            return LegacyItemIdentity
                .encode(LegacyResourceBaseline.item(item, nativeStack.getItemDamage(), sourceMaxDamage));
        }
        if (stack instanceof AEFluidStack fluid) {
            AEFluidStack baseline = LegacyResourceBaseline.fluid(fluid);
            return baseline == null ? null : LegacyItemIdentity.encode(baseline);
        }
        return null;
    }

    @Override
    default @Nullable IAEKey web$copyIdentity() {
        return (IAEKey) LegacyItemIdentity.copy(this);
    }

    @Override
    default @Nullable String web$getRegistryNamespace() {
        if (this instanceof IAEItemStack item) {
            ResourceLocation name = item.getItem()
                .getRegistryName();
            return name == null ? null : name.getNamespace();
        }
        if (this instanceof IAEFluidStack fluid) {
            String name = FluidRegistry.getDefaultFluidName(fluid.getFluid());
            return name == null ? null : name.substring(0, name.indexOf(':'));
        }
        return null;
    }

    @Override
    default @Nullable String web$getRegistryPath() {
        if (this instanceof IAEItemStack item) {
            ResourceLocation name = item.getItem()
                .getRegistryName();
            return name == null ? null : name.getPath();
        }
        if (this instanceof IAEFluidStack fluid) return fluid.getFluid()
            .getName();
        return null;
    }

    @Override
    default int web$getComponentCount() {
        NBTTagCompound tag;
        if (this instanceof IAEItemStack item) tag = item.getDefinition()
            .getTagCompound();
        else if (this instanceof IAEFluidStack fluid) tag = fluid.getFluidStack().tag;
        else return 0;
        return tag == null ? 0 : tag.getSize();
    }

    @Override
    default int web$getDamage() {
        return this instanceof IAEItemStack item ? item.getItemDamage() : 0;
    }

    @Override
    default @NotNull String web$getDisplayName() {
        if (this instanceof IAEFluidStack fluid) return fluid.getFluidStack()
            .getLocalizedName();
        if (this instanceof IAEItemStack) return asItemStackRepresentation().getDisplayName();
        try {
            ItemStack representation = asItemStackRepresentation();
            if (representation != null && !representation.isEmpty()) return representation.getDisplayName();
        } catch (RuntimeException unavailable) {
            // Some channels have no usable item representation on a dedicated server.
        }
        AddonType type = web$getAddonType();
        return type == null ? "Other" : type.label();
    }

    @Override
    default boolean web$isCraftable(IAEGrid grid) {
        // Only item stacks can be submitted to UEL's crafting grid.
        return this instanceof IAEItemStack && isCraftable();
    }

    @Override
    default @NotNull IAEKey web$what() {
        return this;
    }

    @Override
    default long web$amount() {
        return getStackSize();
    }
}
