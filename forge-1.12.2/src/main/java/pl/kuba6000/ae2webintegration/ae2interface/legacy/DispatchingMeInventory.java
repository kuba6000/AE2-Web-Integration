package pl.kuba6000.ae2webintegration.ae2interface.legacy;

import appeng.api.config.Actionable;
import appeng.api.storage.IMEMonitor;
import appeng.api.storage.IStorageChannel;
import appeng.api.storage.IStorageMonitorable;
import appeng.api.storage.data.IAEStack;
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
        return key instanceof IAEStack<?>stack ? extract(stack, amount, mode, grid) : 0L;
    }

    private <T extends IAEStack<T>> long extract(IAEStack<T> stack, long amount, Actionable mode, IAEGrid grid) {
        IStorageChannel<T> channel = stack.getChannel();
        if (channel == null) {
            return 0L;
        }
        IMEMonitor<T> monitor = storage.getInventory(channel);
        if (monitor == null) {
            return 0L;
        }
        T template = stack.copy();
        template.setStackSize(amount);
        T extracted = monitor.extractItems(template, mode, ((IGridPlayerSource) grid).web$getPlayerSource());
        return extracted == null ? 0L : extracted.getStackSize();
    }

    @Override
    public long web$getAvailable(IAEKey key, IAEGrid grid) {
        return web$extractItems(key, Long.MAX_VALUE, Actionable.SIMULATE, grid);
    }
}
