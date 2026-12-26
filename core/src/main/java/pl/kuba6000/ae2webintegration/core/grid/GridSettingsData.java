package pl.kuba6000.ae2webintegration.core.grid;

import org.jetbrains.annotations.NotNull;

import pl.kuba6000.ae2webintegration.core.config.ConfigSettings;

/** Mutable configuration owned by one retained grid identity. */
@SuppressWarnings("SynchronizeOnNonFinalField") // Bound to the registry before publication; never rebound while in use.
public final class GridSettingsData {

    /**
     * Whether this grid records crafting activity.
     * 
     * @example true
     */
    private boolean isTracked;
    /** Whether new machine-origin jobs are admitted while crafting tracking is enabled. */
    private boolean trackMachineCrafting;
    /** Whether this grid records sampled resource quantities. */
    private boolean isStorageTracked;
    /** Whether this grid records accepted resource input/output history. */
    private boolean isFlowTracked;
    /** Stored preference for recording initiating devices while flow tracking is enabled. */
    private boolean deviceFlowTracked;
    /** Whether this grid's standing orders may run; the global server switch still applies. */
    private boolean standingOrdersEnabled = true;
    /** Seconds between durable stock samples, independent of terminal refreshes. */
    private int stockSampleIntervalSeconds;
    private int flowFlushIntervalSeconds;
    private int historyRetentionDays;
    private int craftingHistoryRetentionDays;
    private transient @NotNull ConfigSettings.CraftingHistory craftingPolicy;
    private transient @NotNull ConfigSettings.ResourceHistory policy;
    /**
     * Custom network name; empty when unnamed.
     *
     * @example Factory
     */
    private @NotNull String name = "";
    private transient @NotNull Object lock = this;
    private transient @NotNull Runnable markDirty = () -> {};

    public GridSettingsData() {
        this(new ConfigSettings.ResourceHistory());
    }

    public GridSettingsData(@NotNull ConfigSettings.ResourceHistory policy) {
        this(policy, new ConfigSettings.CraftingHistory());
    }

    public GridSettingsData(@NotNull ConfigSettings.ResourceHistory policy,
        @NotNull ConfigSettings.CraftingHistory craftingPolicy) {
        this.policy = policy;
        this.craftingPolicy = craftingPolicy;
        craftingHistoryRetentionDays = craftingPolicy.historyRetentionDays.defaultValue;
        stockSampleIntervalSeconds = policy.stockSampleIntervalSeconds.defaultValue;
        flowFlushIntervalSeconds = policy.flowFlushIntervalSeconds.defaultValue;
        historyRetentionDays = policy.historyRetentionDays.defaultValue;
    }

    /** Detached settings retained for a retired identity awaiting its final database write. */
    public @NotNull GridSettingsData copy() {
        synchronized (lock) {
            GridSettingsData result = new GridSettingsData(policy, craftingPolicy);
            result.isTracked = isTracked;
            result.trackMachineCrafting = trackMachineCrafting;
            result.standingOrdersEnabled = standingOrdersEnabled;
            result.isStorageTracked = isStorageTracked;
            result.isFlowTracked = isFlowTracked;
            result.deviceFlowTracked = deviceFlowTracked;
            result.stockSampleIntervalSeconds = stockSampleIntervalSeconds;
            result.flowFlushIntervalSeconds = flowFlushIntervalSeconds;
            result.historyRetentionDays = historyRetentionDays;
            result.craftingHistoryRetentionDays = craftingHistoryRetentionDays;
            result.name = name;
            return result;
        }
    }

    /** Normalize retained values under the settings lock when administrator bounds change. */
    public boolean applyPolicy(@NotNull ConfigSettings.ResourceHistory policy,
        @NotNull ConfigSettings.CraftingHistory craftingPolicy) {
        synchronized (lock) {
            this.craftingPolicy = craftingPolicy;
            int craftingRetention = craftingPolicy.historyRetentionDays.clamp(craftingHistoryRetentionDays);
            this.policy = policy;
            int stock = policy.stockSampleIntervalSeconds.clamp(stockSampleIntervalSeconds);
            int flow = policy.flowFlushIntervalSeconds.clamp(flowFlushIntervalSeconds);
            int retention = policy.historyRetentionDays.clamp(historyRetentionDays);
            boolean changed = stock != stockSampleIntervalSeconds || flow != flowFlushIntervalSeconds
                || retention != historyRetentionDays
                || craftingRetention != craftingHistoryRetentionDays;
            stockSampleIntervalSeconds = stock;
            flowFlushIntervalSeconds = flow;
            historyRetentionDays = retention;
            craftingHistoryRetentionDays = craftingRetention;
            return changed;
        }
    }

    /** Bound before publication; getters, edits and persistence then share the registry monitor. */
    @SuppressWarnings("ConstantValue") // Gson can load an explicit null into a required field.
    void attach(@NotNull Object lock, @NotNull Runnable markDirty) {
        if (name == null) throw new IllegalArgumentException("Missing grid name");
        policy.stockSampleIntervalSeconds.validate(stockSampleIntervalSeconds);
        policy.flowFlushIntervalSeconds.validate(flowFlushIntervalSeconds);
        policy.historyRetentionDays.validate(historyRetentionDays);
        craftingPolicy.historyRetentionDays.validate(craftingHistoryRetentionDays);
        this.lock = lock;
        this.markDirty = markDirty;
    }

    public boolean isTracked() {
        synchronized (lock) {
            return isTracked;
        }
    }

    public void setTracked(boolean value) {
        synchronized (lock) {
            if (isTracked == value) return;
            isTracked = value;
            markDirty.run();
        }
    }

    public boolean isStorageTracked() {
        synchronized (lock) {
            return isStorageTracked;
        }
    }

    public boolean isTrackMachineCrafting() {
        synchronized (lock) {
            return trackMachineCrafting;
        }
    }

    public void setTrackMachineCrafting(boolean value) {
        synchronized (lock) {
            if (trackMachineCrafting == value) return;
            trackMachineCrafting = value;
            markDirty.run();
        }
    }

    public boolean isStandingOrdersEnabled() {
        synchronized (lock) {
            return standingOrdersEnabled;
        }
    }

    public void setStandingOrdersEnabled(boolean value) {
        synchronized (lock) {
            if (standingOrdersEnabled == value) return;
            standingOrdersEnabled = value;
            markDirty.run();
        }
    }

    public void setStorageTracked(boolean value) {
        synchronized (lock) {
            if (isStorageTracked == value) return;
            isStorageTracked = value;
            markDirty.run();
        }
    }

    public boolean isFlowTracked() {
        synchronized (lock) {
            return isFlowTracked;
        }
    }

    public void setFlowTracked(boolean value) {
        synchronized (lock) {
            if (isFlowTracked == value) return;
            isFlowTracked = value;
            markDirty.run();
        }
    }

    public boolean isDeviceFlowTracked() {
        synchronized (lock) {
            return deviceFlowTracked;
        }
    }

    public void setDeviceFlowTracked(boolean value) {
        synchronized (lock) {
            if (deviceFlowTracked == value) return;
            deviceFlowTracked = value;
            markDirty.run();
        }
    }

    public int getStockSampleIntervalSeconds() {
        synchronized (lock) {
            return stockSampleIntervalSeconds;
        }
    }

    public void setStockSampleIntervalSeconds(int value) {
        synchronized (lock) {
            policy.stockSampleIntervalSeconds.validate(value);
            if (stockSampleIntervalSeconds == value) return;
            stockSampleIntervalSeconds = value;
            markDirty.run();
        }
    }

    public int getFlowFlushIntervalSeconds() {
        synchronized (lock) {
            return flowFlushIntervalSeconds;
        }
    }

    public void setFlowFlushIntervalSeconds(int value) {
        synchronized (lock) {
            policy.flowFlushIntervalSeconds.validate(value);
            if (flowFlushIntervalSeconds == value) return;
            flowFlushIntervalSeconds = value;
            markDirty.run();
        }
    }

    public int getHistoryRetentionDays() {
        synchronized (lock) {
            return historyRetentionDays;
        }
    }

    public void setHistoryRetentionDays(int value) {
        synchronized (lock) {
            policy.historyRetentionDays.validate(value);
            if (historyRetentionDays == value) return;
            historyRetentionDays = value;
            markDirty.run();
        }
    }

    public int getCraftingHistoryRetentionDays() {
        synchronized (lock) {
            return craftingHistoryRetentionDays;
        }
    }

    public void setCraftingHistoryRetentionDays(int value) {
        synchronized (lock) {
            craftingPolicy.historyRetentionDays.validate(value);
            if (craftingHistoryRetentionDays == value) return;
            craftingHistoryRetentionDays = value;
            markDirty.run();
        }
    }

    public @NotNull String getName() {
        synchronized (lock) {
            return name;
        }
    }

    public void setName(@NotNull String value) {
        synchronized (lock) {
            if (name.equals(value)) return;
            name = value;
            markDirty.run();
        }
    }

    public boolean isDefault() {
        synchronized (lock) {
            return !isTracked && !trackMachineCrafting
                && standingOrdersEnabled
                && !isStorageTracked
                && !isFlowTracked
                && !deviceFlowTracked
                && stockSampleIntervalSeconds == policy.stockSampleIntervalSeconds.defaultValue
                && flowFlushIntervalSeconds == policy.flowFlushIntervalSeconds.defaultValue
                && historyRetentionDays == policy.historyRetentionDays.defaultValue
                && craftingHistoryRetentionDays == craftingPolicy.historyRetentionDays.defaultValue
                && name.isEmpty();
        }
    }

}
