package pl.kuba6000.ae2webintegration.core.http.dto;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import pl.kuba6000.ae2webintegration.core.api.AddonType;
import pl.kuba6000.ae2webintegration.core.api.ResourceType;
import pl.kuba6000.ae2webintegration.core.icons.IconMappings;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceDescriptor;

/** Resource identity, display information and optional icon. */
@SuppressWarnings("unused") // Gson reads the fields reflectively.
public class ResourceDescription extends ResourceMetadata {

    /**
     * Stable resource key. Resources without a safe identity are omitted.
     *
     * @example AAAAAAAAAAAAAAAAAAAAAA
     */
    public final @NotNull StableKey itemKey;

    protected ResourceDescription(@Nullable String registryNamespace, @Nullable String registryPath,
        @NotNull String displayName, int componentCount, int damage, @NotNull ResourceType resourceType,
        @Nullable AddonType addonType, @NotNull StableKey itemKey, @Nullable IconMappings.Reference icon) {
        super(registryNamespace, registryPath, displayName, componentCount, damage, resourceType, addonType, icon);
        this.itemKey = java.util.Objects.requireNonNull(itemKey);
    }

    public ResourceDescription(@NotNull ResourceDescriptor descriptor, @Nullable IconMappings mappings) {
        super(descriptor, mappings);
        itemKey = java.util.Objects.requireNonNull(descriptor.itemKey());
    }
}
