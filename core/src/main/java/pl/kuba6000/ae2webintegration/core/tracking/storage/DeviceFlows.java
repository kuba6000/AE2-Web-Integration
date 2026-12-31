package pl.kuba6000.ae2webintegration.core.tracking.storage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.jetbrains.annotations.NotNull;

import pl.kuba6000.ae2webintegration.core.identity.StableKey;

/** One durable interval. Ownership moves to the history worker without copying pairs on the tick thread. */
public final class DeviceFlows {

    private final Map<StableKey, Map<FlowDevice, Counts>> resources = new HashMap<>();
    private final Map<FlowDevice, Device> devices = new HashMap<>();
    private int size;

    int size() {
        return size;
    }

    void discard(StableKey key) {
        Map<FlowDevice, Counts> removed = resources.remove(key);
        if (removed == null) return;
        size -= removed.size();
        for (Counts row : removed.values()) {
            if (--row.device.pairs == 0) devices.remove(row.device.latest.device());
        }
    }

    void record(StableKey key, FlowDevice.Description source, long input, long output, int limit) {
        Map<FlowDevice, Counts> pairs = resources.get(key);
        if (pairs == null) {
            if (size >= limit) return;
            pairs = new HashMap<>();
            resources.put(key, pairs);
        }
        Counts row = pairs.get(source.device());
        if (row == null) {
            if (size >= limit) return;
            Device device = devices.computeIfAbsent(source.device(), ignored -> new Device());
            device.pairs++;
            row = new Counts(device);
            pairs.put(source.device(), row);
            size++;
        }
        row.device.latest = source;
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
        Map<FlowDevice, Counts> pairs = resources.get(key);
        if (pairs == null) return Collections.emptyList();
        List<FlowDevice.Transfer> result = new ArrayList<>(pairs.size());
        for (Counts row : pairs.values()) {
            result.add(new FlowDevice.Transfer(row.device.latest, row.input, row.output, row.inserts, row.extracts));
        }
        return result;
    }

    private static final class Device {

        FlowDevice.Description latest;
        int pairs;
    }

    private static final class Counts {

        final Device device;
        long input;
        long output;
        long inserts;
        long extracts;

        Counts(Device device) {
            this.device = device;
        }
    }
}
