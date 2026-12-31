package pl.kuba6000.ae2webintegration.core.interfaces;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/** Native action source. Resolve the current machine on each accepted transfer, including cache hits. */
public interface IAEFlowSource {

    @Nullable
    IAEFlowInitiator web$getInitiator(@NotNull IAEGrid grid);
}
