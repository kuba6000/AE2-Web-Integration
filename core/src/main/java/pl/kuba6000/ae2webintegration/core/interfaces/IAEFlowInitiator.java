package pl.kuba6000.ae2webintegration.core.interfaces;

import org.jetbrains.annotations.Nullable;

import pl.kuba6000.ae2webintegration.core.tracking.storage.FlowDevice;

/** Live machine identity on the producer thread. Only detached metadata may reach history. */
public interface IAEFlowInitiator {

    @Nullable
    FlowDevice.Description web$getFlowDeviceDescription();
}
