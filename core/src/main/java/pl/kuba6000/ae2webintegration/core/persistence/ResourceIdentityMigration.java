package pl.kuba6000.ae2webintegration.core.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import org.jetbrains.annotations.NotNull;

/** Store addon types in the catalogue and require a catalogue entry for each crafting resource. */
final class ResourceIdentityMigration implements DatabaseMigration {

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
            sql.execute(
                "ALTER TABLE history_resources ADD COLUMN addon_type TEXT CHECK (addon_type IS NULL OR (resource_type = 'OTHER' AND typeof(addon_type) = 'text' AND length(addon_type) BETWEEN 1 AND 512))");
            sql.execute(
                "ALTER TABLE history_resources ADD COLUMN addon_label TEXT CHECK (addon_label IS NULL OR (addon_type IS NOT NULL AND typeof(addon_label) = 'text' AND length(addon_label) BETWEEN 1 AND 512))");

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
            sql.execute("ALTER TABLE crafting_resources RENAME TO crafting_resources_v12");
            sql.execute("ALTER TABLE crafting_products RENAME TO crafting_products_v12");
            sql.execute("ALTER TABLE crafting_resource_providers RENAME TO crafting_resource_providers_v12");
            sql.execute("ALTER TABLE crafting_resource_intervals RENAME TO crafting_resource_intervals_v12");
            createCraftingResources(sql);
            sql.execute("""
                INSERT INTO crafting_resources (id, job_id, resource_id, ordinal, quantity, time_spent)
                SELECT id, job_id, resource_id, ordinal, quantity, time_spent FROM crafting_resources_v12
                """);
            sql.execute("""
                INSERT INTO crafting_products (job_id, crafting_resource_id)
                SELECT job_id, crafting_resource_id FROM crafting_products_v12
                """);
            sql.execute("""
                INSERT INTO crafting_resource_providers (job_id, crafting_resource_id, provider_id)
                SELECT job_id, crafting_resource_id, provider_id FROM crafting_resource_providers_v12
                """);
            sql.execute("""
                INSERT INTO crafting_resource_intervals (crafting_resource_id, ordinal, started, ended)
                SELECT crafting_resource_id, ordinal, started, ended FROM crafting_resource_intervals_v12
                """);
            sql.execute("DROP TABLE crafting_resource_intervals_v12");
            sql.execute("DROP TABLE crafting_resource_providers_v12");
            sql.execute("DROP TABLE crafting_products_v12");
            sql.execute("DROP TABLE crafting_resources_v12");
            sql.execute("CREATE INDEX crafting_resources_resource ON crafting_resources(resource_id)");
            sql.execute(
                "CREATE INDEX crafting_resource_providers_resource ON crafting_resource_providers(job_id, crafting_resource_id)");
            sql.execute(
                "CREATE INDEX crafting_resource_providers_provider ON crafting_resource_providers(job_id, provider_id)");
        }
    }

    private static void createCraftingResources(@NotNull Statement sql) throws SQLException {
        sql.execute(
            """
                CREATE TABLE crafting_resources (
                    id INTEGER PRIMARY KEY,
                    job_id INTEGER NOT NULL CHECK (typeof(job_id) = 'integer') REFERENCES crafting_jobs(id) ON DELETE CASCADE,
                    resource_id INTEGER NOT NULL CHECK (typeof(resource_id) = 'integer') REFERENCES history_resources(id),
                    ordinal INTEGER NOT NULL CHECK (typeof(ordinal) = 'integer' AND ordinal BETWEEN 0 AND 2147483647),
                    quantity INTEGER NOT NULL CHECK (typeof(quantity) = 'integer' AND quantity >= 0),
                    time_spent INTEGER NOT NULL CHECK (typeof(time_spent) = 'integer'),
                    UNIQUE (job_id, ordinal),
                    UNIQUE (job_id, id)
                )
                """);
        sql.execute("""
            CREATE TABLE crafting_products (
                job_id INTEGER PRIMARY KEY,
                crafting_resource_id INTEGER NOT NULL CHECK (typeof(crafting_resource_id) = 'integer'),
                FOREIGN KEY (job_id, crafting_resource_id) REFERENCES crafting_resources(job_id, id) ON DELETE CASCADE
            )
            """);
        sql.execute("""
            CREATE TABLE crafting_resource_providers (
                job_id INTEGER NOT NULL CHECK (typeof(job_id) = 'integer'),
                crafting_resource_id INTEGER NOT NULL CHECK (typeof(crafting_resource_id) = 'integer'),
                provider_id INTEGER NOT NULL CHECK (typeof(provider_id) = 'integer'),
                PRIMARY KEY (crafting_resource_id, provider_id),
                FOREIGN KEY (job_id, crafting_resource_id) REFERENCES crafting_resources(job_id, id) ON DELETE CASCADE,
                FOREIGN KEY (job_id, provider_id) REFERENCES crafting_providers(job_id, id) ON DELETE CASCADE
            )
            """);
        sql.execute(
            """
                CREATE TABLE crafting_resource_intervals (
                    crafting_resource_id INTEGER NOT NULL CHECK (typeof(crafting_resource_id) = 'integer') REFERENCES crafting_resources(id) ON DELETE CASCADE,
                    ordinal INTEGER NOT NULL CHECK (typeof(ordinal) = 'integer' AND ordinal BETWEEN 0 AND 2147483647), started INTEGER NOT NULL CHECK (typeof(started) = 'integer'), ended INTEGER NOT NULL CHECK (typeof(ended) = 'integer'),
                    PRIMARY KEY (crafting_resource_id, ordinal)
                )
                """);
    }
}
