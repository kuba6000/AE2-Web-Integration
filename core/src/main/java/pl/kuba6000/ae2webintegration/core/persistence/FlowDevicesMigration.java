package pl.kuba6000.ae2webintegration.core.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import org.jetbrains.annotations.NotNull;

/** Existing flow has no device attribution. Start with empty detail and tracking disabled. */
final class FlowDevicesMigration implements DatabaseMigration {

    @Override
    public int fromVersion() {
        return 11;
    }

    @Override
    public int toVersion() {
        return 12;
    }

    @Override
    public void migrate(@NotNull Connection db) throws SQLException {
        try (Statement sql = db.createStatement()) {
            sql.execute(
                "ALTER TABLE grids ADD COLUMN device_flow_tracked INTEGER NOT NULL DEFAULT 0 CHECK (device_flow_tracked IN (0, 1))");
            sql.execute(
                "ALTER TABLE grids ADD COLUMN device_row_count INTEGER NOT NULL DEFAULT 0 CHECK (typeof(device_row_count) = 'integer' AND device_row_count >= 0)");
            sql.execute(
                "ALTER TABLE grids ADD COLUMN device_prune_from INTEGER NOT NULL DEFAULT 9223372036854775807 CHECK (typeof(device_prune_from) = 'integer')");
            sql.execute("""
                CREATE TABLE history_devices (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    grid_id INTEGER NOT NULL REFERENCES grids(id),
                    dimension TEXT NOT NULL CHECK (typeof(dimension) = 'text'),
                    x INTEGER NOT NULL CHECK (typeof(x) = 'integer' AND x BETWEEN -2147483648 AND 2147483647),
                    y INTEGER NOT NULL CHECK (typeof(y) = 'integer' AND y BETWEEN -2147483648 AND 2147483647),
                    z INTEGER NOT NULL CHECK (typeof(z) = 'integer' AND z BETWEEN -2147483648 AND 2147483647),
                    side TEXT NOT NULL CHECK (typeof(side) = 'text'),
                    type TEXT NOT NULL CHECK (typeof(type) = 'text'),
                    name TEXT CHECK (name IS NULL OR typeof(name) = 'text'),
                    UNIQUE (grid_id, dimension, x, y, z, side, type)
                )
                """);
            sql.execute("""
                CREATE TABLE history_flow_devices (
                    flow_id INTEGER NOT NULL REFERENCES history_flow(id) ON DELETE CASCADE,
                    device_id INTEGER NOT NULL REFERENCES history_devices(id),
                    incoming INTEGER NOT NULL CHECK (typeof(incoming) = 'integer'),
                    outgoing INTEGER NOT NULL CHECK (typeof(outgoing) = 'integer'),
                    ins INTEGER NOT NULL CHECK (typeof(ins) = 'integer'),
                    outs INTEGER NOT NULL CHECK (typeof(outs) = 'integer'),
                    PRIMARY KEY (flow_id, device_id)
                ) WITHOUT ROWID
                """);
            // Both the orphan check and SQLite's foreign key check need the reverse lookup.
            sql.execute("CREATE INDEX history_flow_devices_device ON history_flow_devices(device_id)");
            sql.execute("""
                CREATE TRIGGER history_flow_devices_removed AFTER DELETE ON history_flow_devices
                BEGIN
                    UPDATE grids SET device_row_count = device_row_count - 1
                    WHERE id = (SELECT grid_id FROM history_devices WHERE id = OLD.device_id);
                    DELETE FROM history_devices WHERE id = OLD.device_id
                        AND NOT EXISTS (SELECT 1 FROM history_flow_devices WHERE device_id = OLD.device_id);
                END
                """);
        }
    }
}
