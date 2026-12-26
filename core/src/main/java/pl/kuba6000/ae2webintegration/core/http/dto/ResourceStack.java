package pl.kuba6000.ae2webintegration.core.http.dto;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import pl.kuba6000.ae2webintegration.core.icons.IconMappings;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceDescriptor;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceSnapshot;

/** A resource and its quantity. */
@SuppressWarnings("unused") // Gson reads the fields reflectively.
public class ResourceStack extends ResourceDescription {

    /**
     * Number of resource units.
     *
     * @example 64
     */
    public final long quantity;

    protected ResourceStack(@NotNull ResourceDescriptor descriptor, long quantity, @Nullable IconMappings mappings) {
        super(descriptor, mappings);
        this.quantity = quantity;
    }

    public ResourceStack(@NotNull ResourceSnapshot snapshot, @Nullable IconMappings mappings) {
        this(snapshot.description(), snapshot.quantity(), mappings);
    }
}
