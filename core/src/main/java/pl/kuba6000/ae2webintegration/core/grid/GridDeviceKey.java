package pl.kuba6000.ae2webintegration.core.grid;

import org.jetbrains.annotations.NotNull;

import com.github.bsideup.jabel.Desugar;

import pl.kuba6000.ae2webintegration.core.api.DimensionalCoords;

/** Physical block or part within a grid. Several nodes can belong to the same device. */
@Desugar
public record GridDeviceKey(@NotNull DimensionalCoords position, @NotNull GridSide side, @NotNull String type) {}
