package pl.kuba6000.ae2webintegration.core.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import org.jetbrains.annotations.NotNull;

/** Keep only catalogue-backed crafting resources while retaining IDs and provider history. */
final class KeyedCraftingMigration implements DatabaseMigration {

    @Override
    public int fromVersion() {
        return 13;
    }

    @Override
    public int toVersion() {
        return 14;
    }

    @Override
    public void migrate(@NotNull Connection db) throws SQLException {
        try (Statement sql = db.createStatement()) {
            // Identify affected jobs before removing intermediate rows or cascading their product links.
            sql.execute("""
                DELETE FROM crafting_jobs WHERE id IN (
                    SELECT p.job_id FROM crafting_products p
                    JOIN crafting_resources r ON r.job_id = p.job_id AND r.id = p.crafting_resource_id
                    WHERE r.resource_id IS NULL
                )
                """);
            // Child intervals and provider links cascade. Provider locations and timing belong to the job.
            sql.execute("DELETE FROM crafting_resources WHERE resource_id IS NULL");
            sql.execute("DROP TABLE crafting_resource_descriptions");

            // Keep foreign keys enabled throughout the startup transaction. Rename the entire dependent
            // subtree so that dropping the old parent cannot cascade into the newly copied rows.
            sql.execute("ALTER TABLE crafting_resources RENAME TO crafting_resources_v13");
            sql.execute("ALTER TABLE crafting_products RENAME TO crafting_products_v13");
            sql.execute("ALTER TABLE crafting_resource_providers RENAME TO crafting_resource_providers_v13");
            sql.execute("ALTER TABLE crafting_resource_intervals RENAME TO crafting_resource_intervals_v13");
            WorldSchema.createCraftingResources(sql);
            sql.execute("""
                INSERT INTO crafting_resources (id, job_id, resource_id, ordinal, quantity, time_spent)
                SELECT id, job_id, resource_id, ordinal, quantity, time_spent FROM crafting_resources_v13
                """);
            sql.execute("""
                INSERT INTO crafting_products (job_id, crafting_resource_id)
                SELECT job_id, crafting_resource_id FROM crafting_products_v13
                """);
            sql.execute("""
                INSERT INTO crafting_resource_providers (job_id, crafting_resource_id, provider_id)
                SELECT job_id, crafting_resource_id, provider_id FROM crafting_resource_providers_v13
                """);
            sql.execute("""
                INSERT INTO crafting_resource_intervals (crafting_resource_id, ordinal, started, ended)
                SELECT crafting_resource_id, ordinal, started, ended FROM crafting_resource_intervals_v13
                """);
            sql.execute("DROP TABLE crafting_resource_intervals_v13");
            sql.execute("DROP TABLE crafting_resource_providers_v13");
            sql.execute("DROP TABLE crafting_products_v13");
            sql.execute("DROP TABLE crafting_resources_v13");
            WorldSchema.indexCraftingResources(sql);
        }
    }
}
