package pl.kuba6000.ae2webintegration.core.tracking;

import java.util.Objects;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

import pl.kuba6000.ae2webintegration.core.api.AddonType;
import pl.kuba6000.ae2webintegration.core.api.ResourceType;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEKey;

/** Immutable resource description, detached from native state and independent of amounts. */
@Desugar
public record ResourceDescriptor(@Nullable String registryNamespace, @Nullable String registryPath, int componentCount,
    int damage, @NotNull String displayName, @NotNull ResourceType resourceType, @Nullable StableKey itemKey,
    @Nullable StableKey baseKey, @Nullable AddonType addonType) {

    public ResourceDescriptor(@Nullable String registryNamespace, @Nullable String registryPath, int componentCount,
        int damage, @NotNull String displayName, @NotNull ResourceType resourceType, @Nullable StableKey itemKey,
        @Nullable StableKey baseKey) {
        this(
            registryNamespace,
            registryPath,
            componentCount,
            damage,
            displayName,
            resourceType,
            itemKey,
            baseKey,
            null);
    }

    /** Live consumers and new writes require an exact identity. Historical readers use itemKey(). */
    public @NotNull StableKey requireItemKey() {
        return Objects.requireNonNull(itemKey, "Missing resource identity");
    }

    /** Read only on the native server thread. Only historical descriptions may lack an exact key. */
    public static @NotNull ResourceDescriptor capture(@NotNull IAEKey key, @NotNull StableKey itemKey,
        @Nullable StableKey baseKey) {
        return new ResourceDescriptor(
            key.web$getRegistryNamespace(),
            key.web$getRegistryPath(),
            key.web$getComponentCount(),
            key.web$getDamage(),
            key.web$getDisplayName(),
            key.web$getResourceType(),
            itemKey,
            baseKey,
            key.web$getAddonType());
    }
}
