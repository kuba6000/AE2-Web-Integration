package pl.kuba6000.ae2webintegration.core.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;

/** Advance the released v10 fixture only as far as the selected pre-upgrade version. */
public final class WorldSchemaFixture {

    private WorldSchemaFixture() {}

    public static void upgradeFromTen(Connection db, int target) throws SQLException {
        if (target != 12 && target != 13) throw new IllegalArgumentException("Expected v12 or v13");
        try (Statement sql = db.createStatement()) {
            for (DatabaseMigration step : new DatabaseMigration[] { new StandingOrdersMigration(),
                new FlowDevicesMigration() }) {
                step.migrate(db);
                if (sql.executeUpdate(
                    "UPDATE world_schema SET version = " + step.toVersion() + " WHERE version = " + step.fromVersion())
                    != 1) throw new SQLException("Unexpected fixture schema version");
            }
            if (target == 13) {
                // The preview added both columns to both tables, including the retired descriptions.
                for (String table : Arrays.asList("history_resources", "crafting_resource_descriptions")) {
                    sql.execute(
                        "ALTER TABLE " + table
                            + " ADD COLUMN addon_type TEXT CHECK (addon_type IS NULL OR (resource_type = 'OTHER'"
                            + " AND typeof(addon_type) = 'text' AND length(addon_type) BETWEEN 1 AND 512))");
                    sql.execute(
                        "ALTER TABLE " + table
                            + " ADD COLUMN addon_label TEXT CHECK (addon_label IS NULL OR (addon_type IS NOT NULL"
                            + " AND typeof(addon_label) = 'text' AND length(addon_label) BETWEEN 1 AND 512))");
                }
                sql.execute("UPDATE world_schema SET version = 13");
            }
        }
    }
}
