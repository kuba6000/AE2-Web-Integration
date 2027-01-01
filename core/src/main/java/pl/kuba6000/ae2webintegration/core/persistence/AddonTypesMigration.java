package pl.kuba6000.ae2webintegration.core.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;

import org.jetbrains.annotations.NotNull;

/** Old OTHER rows have no specific type until the server observes the same key again. */
final class AddonTypesMigration implements DatabaseMigration {

    @Override
    public int fromVersion() {
        return 12;
    }

    @Override
    public int toVersion() {
        return 13;
    }

    @Override
    public void migrate(@NotNull Connection db) throws SQLException {
        try (Statement sql = db.createStatement()) {
            addColumns(sql);
        }
    }

    static void addColumns(@NotNull Statement sql) throws SQLException {
        for (String table : Arrays.asList("history_resources", "crafting_resource_descriptions")) {
            sql.execute(
                "ALTER TABLE " + table
                    + " ADD COLUMN addon_type TEXT CHECK (addon_type IS NULL OR (resource_type = 'OTHER' AND typeof(addon_type) = 'text' AND length(addon_type) BETWEEN 1 AND 512))");
            sql.execute(
                "ALTER TABLE " + table
                    + " ADD COLUMN addon_label TEXT CHECK (addon_label IS NULL OR (addon_type IS NOT NULL AND typeof(addon_label) = 'text' AND length(addon_label) BETWEEN 1 AND 512))");
        }
    }
}
