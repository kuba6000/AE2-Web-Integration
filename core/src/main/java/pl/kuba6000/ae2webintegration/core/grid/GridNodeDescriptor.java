package pl.kuba6000.ae2webintegration.core.grid;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

/** Detached description of a node's device. Its custom name can change independently of its key. */
@Desugar
public record GridNodeDescriptor(@NotNull GridDeviceKey device, @Nullable String customName) {}
