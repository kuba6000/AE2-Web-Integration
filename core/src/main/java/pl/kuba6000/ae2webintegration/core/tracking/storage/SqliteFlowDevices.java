package pl.kuba6000.ae2webintegration.core.tracking.storage;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.jetbrains.annotations.NotNull;

/** One append can contain the same initiator on several resources, in arbitrary resource order. */
final class SqliteFlowDevices {

    private final Map<FlowDevice, Observation> latest = new HashMap<>();

    private static final class Observation {

        final long time;
        final FlowDevice.Description description;
        long id;

        Observation(long time, FlowDevice.Description description) {
            this.time = time;
            this.description = description;
        }
    }

    private long count;
    private long firstObserved = Long.MAX_VALUE;

    void collect(@NotNull StorageHistoryPoint point) {
        count += point.devices()
            .size();
        firstObserved = Math.min(firstObserved, point.observedAt());
        for (FlowDevice.Transfer transfer : point.devices()) {
            FlowDevice.Description description = transfer.initiator();
            Observation previous = latest.get(description.device());
            if (previous == null || previous.time < point.observedAt()) {
                latest.put(description.device(), new Observation(point.observedAt(), description));
            }
        }
    }

    long count() {
        return count;
    }

    long firstObserved() {
        return firstObserved;
    }

    void insert(@NotNull Connection db, long gridId, long firstId, @NotNull List<StorageHistoryPoint> points)
        throws SQLException {
        try (PreparedStatement upsert = db.prepareStatement("""
            INSERT INTO history_devices (grid_id, dimension, x, y, z, side, type, name)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (grid_id, dimension, x, y, z, side, type) DO UPDATE SET name = excluded.name
            RETURNING id
            """)) {
            for (Observation observation : latest.values()) {
                FlowDevice device = observation.description.device();
                upsert.setLong(1, gridId);
                upsert.setString(2, device.dimension());
                upsert.setInt(3, device.x());
                upsert.setInt(4, device.y());
                upsert.setInt(5, device.z());
                upsert.setString(
                    6,
                    device.side()
                        .name());
                upsert.setString(7, device.type());
                upsert.setString(8, observation.description.name());
                try (ResultSet row = upsert.executeQuery()) {
                    row.next();
                    observation.id = row.getLong(1);
                }
            }
        }
        // Every point reserved exactly one event id, including non-flow points between flows.
        try (PreparedStatement insert = db.prepareStatement("""
            INSERT INTO history_flow_devices (flow_id, device_id, incoming, outgoing, ins, outs)
            VALUES (?, ?, ?, ?, ?, ?)
            """)) {
            int pending = 0;
            long eventId = firstId;
            for (StorageHistoryPoint point : points) {
                for (FlowDevice.Transfer transfer : point.devices()) {
                    insert.setLong(1, eventId);
                    insert.setLong(
                        2,
                        latest.get(
                            transfer.initiator()
                                .device()).id);
                    insert.setLong(3, transfer.input());
                    insert.setLong(4, transfer.output());
                    insert.setLong(5, transfer.inputOperations());
                    insert.setLong(6, transfer.outputOperations());
                    insert.addBatch();
                    if (++pending == 1000) {
                        insert.executeBatch();
                        insert.clearBatch();
                        pending = 0;
                    }
                }
                eventId++;
            }
            if (pending > 0) insert.executeBatch();
        }
    }
}
