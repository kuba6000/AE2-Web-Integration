package pl.kuba6000.ae2webintegration.core.persistence;

import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

import pl.kuba6000.ae2webintegration.core.config.ConfigSettings;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;

/** Read-only access to persisted networks, including identities with no remaining controllers. */
public final class GridArchive {

    private final WorldDatabase database;

    public GridArchive(WorldDatabase database) {
        this.database = database;
    }

    public boolean contains(StableKey key) throws IOException {
        return database.read(db -> {
            try (PreparedStatement query = db.prepareStatement("SELECT 1 FROM grids WHERE grid_key = ?")) {
                query.setString(1, key.toString());
                try (ResultSet rows = query.executeQuery()) {
                    return rows.next();
                }
            }
        });
    }

    /**
     * @param key                   persistent network identifier
     * @param name                  last saved network name, empty for an unnamed network
     * @param firstObserved         earliest recorded storage observation in epoch milliseconds, or null if never
     *                              observed
     * @param lastObserved          latest remaining storage observation in epoch milliseconds, or null if none remain
     * @param lastCrafted           latest stored job completion or cancellation in epoch milliseconds, or null if none
     * @param rowCount              stored stock, flow and coverage rows
     * @param deviceRowCount        stored device flow rows
     * @param craftingCount         stored completed or canceled jobs
     * @param retentionDays         storage history retention in days
     * @param craftingRetentionDays crafting history retention in days
     * @param resourceMatch         whether a retained resource matches the search
     */
    @Desugar
    public record Network(@NotNull StableKey key, @NotNull String name, @Nullable Long firstObserved,
        @Nullable Long lastObserved, @Nullable Long lastCrafted, long rowCount, long deviceRowCount, long craftingCount,
        int retentionDays, int craftingRetentionDays, boolean resourceMatch) {}

    /** Configured per-network storage, device and completed crafting limits. */
    @Desugar
    public record Limits(int historyMaxRowsPerGrid, int deviceHistoryMaxRowsPerGrid, int historyMaxJobsPerGrid) {}

    @Desugar
    public record Cursor(@Nullable Long activity, StableKey key) {}

    @Desugar
    public record Page(List<Network> networks, @Nullable Cursor nextAfter, Limits limits) {}

    private static final String SEARCH = """
        resources AS MATERIALIZED (
            SELECT id FROM history_resources
            WHERE instr(lower(display_name), lower(?3)) > 0
                OR instr(lower(coalesce(registry_namespace, '') || ':' || coalesce(registry_path, '')), lower(?3)) > 0
        ),
        """;

    // A name can exist only in crafting history or pins. Skip all grids' measurements for such a search.
    // Walk only retained measurements of the current grid and stop at its first hit. Unary + keeps
    // SQLite on the measurement index instead of probing every matching resource for each measurement.
    private static final String RESOURCE_MATCH = """
        CASE WHEN EXISTS (
            SELECT 1 FROM resources r
            WHERE EXISTS (SELECT 1 FROM history_stock s WHERE s.resource_id = r.id)
               OR EXISTS (SELECT 1 FROM history_flow f WHERE f.resource_id = r.id)
        ) THEN EXISTS (
            SELECT 1 FROM history_measurements m
            WHERE m.grid_id = g.id AND m.observed_at >= ?4 - g.retention_days * 86400000
              AND (EXISTS (SELECT 1 FROM history_stock s WHERE s.measurement_id = m.id AND +s.resource_id IN resources)
                OR EXISTS (SELECT 1 FROM history_flow f WHERE f.measurement_id = m.id AND +f.resource_id IN resources))
        ) OR EXISTS (
            WITH network AS (SELECT g.id, ?4 - g.retention_days * 86400000 expiry, ?4 until),
            anchors AS (
        """ + ResourceCatalogue.STOCK_ANCHORS + """
            )
            SELECT 1 FROM anchors m CROSS JOIN history_stock s ON s.measurement_id = m.id
            WHERE +s.resource_id IN resources
        ) ELSE 0 END
        """;

    public Page list(@Nullable StableKey key, @Nullable Cursor after, @NotNull String search, int limit)
        throws IOException {
        boolean filtered = !search.isEmpty();
        // Aggregate jobs once per grid. Completion times need not follow insertion order.
        // Materialize the per-grid values so sorting and seeking do not repeat the search or index probes.
        String sql = "WITH " + (filtered ? SEARCH : "")
            + """
                saved AS MATERIALIZED (
                    SELECT g.grid_key, g.name, g.first_observed, g.row_count, g.device_row_count,
                        g.retention_days, g.crafting_retention_days,
                        (SELECT max(observed_at) FROM history_measurements WHERE grid_id = g.id) last_observed,
                        count(j.id) crafting_count, max(j.time_done) last_crafted,
                """
            + (filtered ? RESOURCE_MATCH : "0")
            + " AS resource_match FROM grids g LEFT JOIN crafting_jobs j ON j.grid_id = g.id "
            + (key == null ? "" : "WHERE g.grid_key = ?1 ")
            + """
                    GROUP BY g.id
                ), ranked AS (
                    SELECT *, coalesce(max(last_observed, last_crafted), last_observed, last_crafted) activity
                    FROM saved
                )
                SELECT * FROM ranked WHERE 1
                """
            + (filtered ? """
                AND (instr(lower(name), lower(?3)) > 0 OR instr(lower(grid_key), lower(?3)) > 0 OR resource_match)
                """ : "")
            + (after == null ? ""
                : after.activity() == null ? " AND activity IS NULL AND grid_key > ?1 "
                    : " AND (activity IS NULL OR activity < ?5 OR (activity = ?5 AND grid_key > ?1)) ")
            + "ORDER BY activity DESC, grid_key LIMIT ?2";
        return database.read(db -> {
            try (PreparedStatement query = db.prepareStatement(sql)) {
                if (key != null) query.setString(1, key.toString());
                if (after != null) {
                    query.setString(
                        1,
                        after.key()
                            .toString());
                    if (after.activity() != null) query.setLong(5, after.activity());
                }
                query.setInt(2, limit + 1);
                if (filtered) {
                    query.setString(3, search);
                    query.setLong(4, System.currentTimeMillis());
                }
                List<Network> networks = new ArrayList<>();
                Cursor next = null;
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        long first = rows.getLong("first_observed");
                        networks.add(
                            new Network(
                                StableKey.parse(rows.getString("grid_key")),
                                rows.getString("name"),
                                first == Long.MAX_VALUE ? null : first,
                                nullableLong(rows, "last_observed"),
                                nullableLong(rows, "last_crafted"),
                                rows.getLong("row_count"),
                                rows.getLong("device_row_count"),
                                rows.getLong("crafting_count"),
                                rows.getInt("retention_days"),
                                rows.getInt("crafting_retention_days"),
                                rows.getBoolean("resource_match")));
                        if (networks.size() == limit) {
                            Long activity = nullableLong(rows, "activity");
                            if (rows.next()) next = new Cursor(
                                activity,
                                networks.get(limit - 1)
                                    .key());
                            break;
                        }
                    }
                }
                ConfigSettings.ResourceHistory policy = database.policy();
                return new Page(
                    networks,
                    next,
                    new Limits(
                        policy.historyMaxRowsPerGrid,
                        policy.deviceHistoryMaxRowsPerGrid,
                        database.craftingPolicy().historyMaxJobsPerGrid));
            }
        });
    }

    private static @Nullable Long nullableLong(ResultSet rows, String column) throws SQLException {
        long value = rows.getLong(column);
        return rows.wasNull() ? null : value;
    }
}
