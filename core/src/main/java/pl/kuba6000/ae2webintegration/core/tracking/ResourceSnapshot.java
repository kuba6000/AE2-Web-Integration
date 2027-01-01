package pl.kuba6000.ae2webintegration.core.tracking;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

import pl.kuba6000.ae2webintegration.core.AE2Controller;
import pl.kuba6000.ae2webintegration.core.identity.ItemIdentityRegistry;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGenericStack;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEKey;

/** Detached amount retained by crafting plans and history. Its immutable description is shared. */
@Desugar
public record ResourceSnapshot(@NotNull ResourceDescriptor description, long quantity) {

    public static @Nullable ResourceSnapshot capture(@Nullable IAEGenericStack stack) {
        if (stack == null) return null;
        return capture(stack.web$what(), stack.web$amount());
    }

    public static @Nullable ResourceSnapshot capture(@NotNull IAEKey key, long quantity) {
        ResourceDescriptor description = AE2Controller.itemIdentities.describe(key);
        return description == null ? null : new ResourceSnapshot(description, quantity);
    }

    public static @NotNull ResourceSnapshot capture(@NotNull IAEKey key, long quantity, @NotNull StableKey itemKey) {
        return new ResourceSnapshot(describe(key, itemKey), quantity);
    }

    /** Use the captured key if its registry entry has since expired. */
    public static @NotNull ResourceDescriptor describe(@NotNull IAEKey key, @NotNull StableKey itemKey) {
        ResourceDescriptor description = null;
        try {
            description = AE2Controller.itemIdentities.describe(itemKey);
        } catch (ItemIdentityRegistry.Ambiguous unavailable) {
            // Preserve the captured identity when description lookup discovers a conflict.
        }
        if (description == null) {
            StableKey baseKey = null;
            try {
                baseKey = key.web$getBaseKey();
            } catch (RuntimeException unavailable) {
                // Optional normalization must not prevent displaying an unregistered resource.
            }
            description = ResourceDescriptor.capture(key, itemKey, baseKey);
        }
        return description;
    }
}
