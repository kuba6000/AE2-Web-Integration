package pl.kuba6000.ae2webintegration.core.tracking.storage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import pl.kuba6000.ae2webintegration.core.identity.StableKey;

/** One durable interval. Ownership moves to the history worker without copying pairs on the tick thread. */
public final class DeviceFlows {

    private final Map<StableKey, Map<FlowDevice, Counts>> resources = new HashMap<>();
    private int size;
    private long sequence;

    int size() {
        return size;
    }

    void discard(StableKey key) {
        Map<FlowDevice, Counts> removed = resources.remove(key);
        if (removed != null) size -= removed.size();
    }

    void record(StableKey key, FlowDevice.Description source, long input, long output, int limit) {
        Map<FlowDevice, Counts> devices = resources.get(key);
        if (devices == null) {
            if (size >= limit) return;
            devices = new HashMap<>();
            resources.put(key, devices);
        }
        Counts row = devices.get(source.device());
        if (row == null) {
            if (size >= limit) return;
            row = new Counts();
            devices.put(source.device(), row);
            size++;
        }
        row.name = source.name();
        row.sequence = ++sequence;
        if (input > 0) {
            row.input = add(row.input, input);
            row.inserts = add(row.inserts, 1);
        }
        if (output > 0) {
            row.output = add(row.output, output);
            row.extracts = add(row.extracts, 1);
        }
    }

    private static long add(long value, long delta) {
        return value > Long.MAX_VALUE - delta ? Long.MAX_VALUE : value + delta;
    }

    @NotNull
    List<FlowDevice.Transfer> transfers(@NotNull StableKey key) {
        Map<FlowDevice, Counts> devices = resources.get(key);
        if (devices == null) return Collections.emptyList();
        List<FlowDevice.Transfer> result = new ArrayList<>(devices.size());
        devices.forEach(
            (device, c) -> result
                .add(new FlowDevice.Transfer(device, c.name, c.input, c.output, c.inserts, c.extracts, c.sequence)));
        return result;
    }

    private static final class Counts {

        @Nullable
        String name;
        long sequence;
        long input;
        long output;
        long inserts;
        long extracts;
    }
}
