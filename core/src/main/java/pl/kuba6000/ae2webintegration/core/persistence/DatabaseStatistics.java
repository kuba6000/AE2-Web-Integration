package pl.kuba6000.ae2webintegration.core.persistence;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

/**
 * One read transaction over the active world's application tables.
 *
 * @param path          server-relative database path, or null for a world outside the server directory
 * @param sqliteVersion loaded SQLite engine version
 * @param schemaVersion schema version stored in the world
 * @param databaseBytes logical size of the database including reusable pages
 * @param freeBytes     space in whole pages available for reuse
 * @param walBytes      current write-ahead log file size, or null when unreadable
 * @param tables        application tables with exact row counts
 */
@Desugar
public record DatabaseStatistics(@Nullable String path, @NotNull String sqliteVersion, int schemaVersion,
    long databaseBytes, long freeBytes, @Nullable Long walBytes, @NotNull List<Table> tables) {

    /** Data and secondary index allocations in bytes. Both are null when dbstat is unavailable. */
    @Desugar
    public record Table(@NotNull String name, long rows, @Nullable Long dataBytes, @Nullable Long indexBytes) {}

    @Desugar
    private record Allocation(long data, long indexes) {}

    static DatabaseStatistics read(Connection db, Path file, @Nullable Path serverRoot) throws SQLException {
        String path = serverRoot != null && file.startsWith(serverRoot) ? serverRoot.relativize(file)
            .toString()
            .replace(File.separatorChar, '/') : null;
        try (Statement sql = db.createStatement()) {
            Map<String, Allocation> sizes = allocations(sql);
            List<Table> tables = new ArrayList<>();
            // Identifiers come exclusively from the schema we create and verify at startup.
            for (String name : WorldSchema.tables()) {
                try (ResultSet count = sql.executeQuery("SELECT count(*) FROM " + name)) {
                    count.next();
                    Allocation size = sizes.get(name);
                    tables.add(
                        new Table(
                            name,
                            count.getLong(1),
                            size == null ? null : size.data(),
                            size == null ? null : size.indexes()));
                }
            }
            try (ResultSet summary = sql.executeQuery("""
                SELECT sqlite_version(), version, page_count * page_size, freelist_count * page_size
                FROM world_schema, pragma_page_count, pragma_page_size, pragma_freelist_count
                WHERE singleton = 1
                """)) {
                if (!summary.next()) throw new SQLException("Missing world schema version");
                return new DatabaseStatistics(
                    path,
                    summary.getString(1),
                    summary.getInt(2),
                    summary.getLong(3),
                    summary.getLong(4),
                    walSize(file),
                    tables);
            }
        }
    }

    private static Map<String, Allocation> allocations(Statement sql) throws SQLException {
        Map<String, Allocation> sizes = new HashMap<>();
        // Shared drivers may omit dbstat. SQLite resolves virtual tables when preparing a query.
        try (ResultSet modules = sql.executeQuery("SELECT 1 FROM pragma_module_list WHERE name = 'dbstat'")) {
            if (!modules.next()) return sizes;
        }
        try (ResultSet rows = sql.executeQuery("""
            SELECT s.tbl_name, SUM(CASE WHEN s.type = 'table' THEN d.pgsize ELSE 0 END),
                   SUM(CASE WHEN s.type = 'index' THEN d.pgsize ELSE 0 END)
            FROM dbstat d JOIN sqlite_schema s ON s.name = d.name
            WHERE d.aggregate = TRUE AND s.type IN ('table', 'index')
            GROUP BY s.tbl_name
            """)) {
            while (rows.next()) sizes.put(rows.getString(1), new Allocation(rows.getLong(2), rows.getLong(3)));
        }
        return sizes;
    }

    private static @Nullable Long walSize(Path file) {
        try {
            return Files.size(file.resolveSibling(file.getFileName() + "-wal"));
        } catch (NoSuchFileException absent) {
            return 0L;
        } catch (IOException unavailable) {
            return null;
        }
    }
}
