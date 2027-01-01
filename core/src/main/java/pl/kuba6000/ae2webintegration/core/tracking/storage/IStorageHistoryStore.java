package pl.kuba6000.ae2webintegration.core.tracking.storage;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

import pl.kuba6000.ae2webintegration.core.api.AddonType;
import pl.kuba6000.ae2webintegration.core.api.ResourceType;
import pl.kuba6000.ae2webintegration.core.grid.GridSide;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceDescriptor;

/** Blocking persistence boundary. Operations may not access native game state. */
public interface IStorageHistoryStore extends AutoCloseable {

    int MAX_PAGE_SIZE = 100;

    void append(@NotNull StableKey gridKey, @NotNull Map<StableKey, ResourceDescriptor> descriptions,
        @NotNull List<StorageHistoryPoint> points) throws IOException;

    default @NotNull StorageHistory read(@NotNull StableKey gridKey, @Nullable StableKey itemKey, long fromMillis,
        int limit) throws IOException {
        return read(gridKey, itemKey, fromMillis, Long.MAX_VALUE, limit);
    }

    @NotNull
    StorageHistory read(@NotNull StableKey gridKey, @Nullable StableKey itemKey, long fromMillis, long untilMillis,
        int limit) throws IOException;

    /** The requested position has disappeared from the filtered ranking since the preceding page. */
    final class StaleCursorException extends IOException {

        private static final long serialVersionUID = 1L;
    }

    enum ResourceSort {

        NAME,
        NAME_DESC,
        RECENT,
        STOCK,
        STOCK_GAIN,
        STOCK_LOSS,
        INPUT,
        OUTPUT,
        NET_GAIN,
        NET_LOSS,
        OPERATIONS,
        INSERTS,
        EXTRACTS;

        public boolean requiresType() {
            return this == STOCK || ranksStockChange()
                || this == INPUT
                || this == OUTPUT
                || this == NET_GAIN
                || this == NET_LOSS;
        }

        public boolean ranksStockChange() {
            return this == STOCK_GAIN || this == STOCK_LOSS;
        }
    }

    @Desugar
    record ResourceFilter(@Nullable String search, @Nullable ResourceType type, @NotNull ResourceSort sort, long from,
        long until, @Nullable Long deviceId, @Nullable String addonType) {

        public ResourceFilter(@Nullable String search, @Nullable ResourceType type, @NotNull ResourceSort sort,
            long from, long until, @Nullable Long deviceId) {
            this(search, type, sort, from, until, deviceId, null);
        }

        public ResourceFilter(@Nullable String search, @Nullable ResourceType type, @NotNull ResourceSort sort,
            long from, long until) {
            this(search, type, sort, from, until, null);
        }
    }

    enum DeviceSort {
        OPERATIONS,
        INSERTS,
        EXTRACTS
    }

    @Desugar
    record DeviceFilter(@Nullable StableKey itemKey, @Nullable String search, @NotNull DeviceSort sort, long from,
        long until) {}

    /** Quantities are meaningful only for a single resource. */
    @Desugar
    record DeviceActivity(@NotNull String deviceId, @NotNull String dimension, int x, int y, int z,
        @NotNull GridSide side, @NotNull String type, @Nullable String name, @NotNull String inputOperations,
        @NotNull String outputOperations, @Nullable String input, @Nullable String output) {}

    /** Network activity without retained device details. Quantities are present only for a single resource. */
    @Desugar
    record Unattributed(@Nullable String input, @Nullable String output, @NotNull String inputOperations,
        @NotNull String outputOperations) {}

    @Desugar
    record DevicePage(@NotNull List<DeviceActivity> entries, @Nullable Long nextAfter,
        @NotNull Unattributed unattributed, boolean hasDeviceHistory) {}

    default @NotNull DevicePage devices(@NotNull StableKey gridKey, @Nullable Long after, @NotNull DeviceFilter filter,
        int limit) throws IOException {
        throw new IOException("Device history unavailable");
    }

    /** Recorded transfer totals, encoded exactly even when multiple long-valued intervals overflow a long. */
    @Desugar
    record Activity(@NotNull String input, @NotNull String output, @NotNull String inputOperations,
        @NotNull String outputOperations) {}

    /**
     * Last retained stock measurement. Change is the signed difference between the closing and opening stock
     * for stock gain/loss rankings, null for other rankings or when either measurement is unavailable.
     */
    @Desugar
    record Stock(@NotNull String quantity, long observedAt, @Nullable String change) {}

    @Desugar
    record ResourcePage(@NotNull List<ResourceDescriptor> entries, @Nullable Long nextAfter,
        @NotNull Map<String, Long> lastObservedAt, @NotNull Map<String, Activity> activity,
        @NotNull Map<String, Stock> stock, @NotNull List<AddonType> addonTypes) {

        public static ResourcePage empty() {
            return new ResourcePage(
                Collections.emptyList(),
                null,
                Collections.emptyMap(),
                Collections.emptyMap(),
                Collections.emptyMap(),
                Collections.emptyList());
        }
    }

    @NotNull
    ResourcePage resources(@NotNull StableKey gridKey, @Nullable Long after, @NotNull ResourceFilter filter, int limit)
        throws IOException;

    /** Close after the persistence worker has drained; file-only stores own no open handles. */
    @Override
    default void close() throws IOException {}
}
