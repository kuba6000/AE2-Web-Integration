package pl.kuba6000.ae2webintegration.ae2interface.legacy;

import org.jetbrains.annotations.Nullable;

import appeng.api.config.Actionable;
import appeng.api.storage.IMEMonitor;
import appeng.api.storage.IStorageMonitorable;
import appeng.api.storage.data.IAEStack;
import appeng.api.storage.data.IAEStackType;
import pl.kuba6000.ae2webintegration.ae2interface.accessors.IGridPlayerSource;
import pl.kuba6000.ae2webintegration.ae2interface.accessors.IMeInventoryExtraction;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEKey;

public final class DispatchingMeInventory implements IMeInventoryExtraction {

    private final IStorageMonitorable storage;

    public DispatchingMeInventory(IStorageMonitorable storage) {
        this.storage = storage;
    }

    @Override
    public long web$extractItems(IAEKey key, long amount, Actionable mode, IAEGrid grid) {
        if (!(key instanceof IAEStack<?>stack)) {
            return 0L;
        }
        IMEMonitor<IAEStack<?>> monitor = monitor(stack);
        if (monitor == null) {
            return 0L;
        }
        IAEStack<?> template = stack.copy();
        template.setStackSize(amount);
        IAEStack<?> extracted = monitor.extractItems(template, mode, ((IGridPlayerSource) grid).web$getPlayerSource());
        return extracted == null ? 0L : extracted.getStackSize();
    }

    @Override
    public long web$getAvailable(IAEKey key, IAEGrid grid) {
        if (!(key instanceof IAEStack<?>stack)) {
            return 0L;
        }
        IMEMonitor<IAEStack<?>> monitor = monitor(stack);
        IAEStack<?> found = monitor == null ? null : monitor.getAvailableItem(stack);
        return found == null ? 0L : found.getStackSize();
    }

    // GTNH returns a wildcard monitor even though the stack type selects its channel.
    @SuppressWarnings("unchecked")
    private @Nullable IMEMonitor<IAEStack<?>> monitor(IAEStack<?> stack) {
        IAEStackType<?> type = stack.getStackType();
        return type == null ? null : (IMEMonitor<IAEStack<?>>) storage.getMEMonitor(type);
    }
}
