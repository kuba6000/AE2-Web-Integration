package pl.kuba6000.ae2webintegration.core.interfaces;

import org.jetbrains.annotations.Nullable;

import pl.kuba6000.ae2webintegration.core.grid.GridNodeDescriptor;

/** Live AE2 grid node. Access only on the server thread. */
public interface IAEGridNode {

    /** Describes the attached device, or returns null when the node has no identifiable physical host. */
    @Nullable
    GridNodeDescriptor web$getDescriptor();
}
