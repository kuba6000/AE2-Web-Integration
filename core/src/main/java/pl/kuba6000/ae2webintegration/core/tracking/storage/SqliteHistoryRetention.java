package pl.kuba6000.ae2webintegration.core.tracking.storage;

import static java.util.concurrent.TimeUnit.DAYS;
import static java.util.concurrent.TimeUnit.MINUTES;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

import pl.kuba6000.ae2webintegration.core.config.ConfigSettings;
import pl.kuba6000.ae2webintegration.core.persistence.ResourceCatalogue;
import pl.kuba6000.ae2webintegration.core.tracking.storage.SqliteStorageHistoryStore.Table;

/** Retention and row budgets, executed inside the owning store transaction. */
final class SqliteHistoryRetention {

    // Retain the latest expired stock anchors and gap barrier; deleting the barrier would invent continuity.
    private static String expiredPoints(Table table) {
        if (table == Table.FLOW) return "m.observed_at < ?\n";
        String matching = table == Table.STOCK ? "newer.resource_id = p.resource_id" : "newer.kind = 'GAP'";
        String ordinary = table == Table.COVERAGE ? "p.kind <> 'GAP' OR " : "";
        return "m.observed_at < ?" + " AND ("
            + ordinary
            + "EXISTS (SELECT 1 FROM "
            + table.sqlName
            + " newer JOIN history_measurements n ON n.id = newer.measurement_id\n"
            + """
                WHERE n.grid_id = m.grid_id AND
                """
            + matching
            + "\n"
            + """
                    AND n.observed_at < ?
                    AND (n.observed_at > m.observed_at OR n.observed_at = m.observed_at AND newer.id > p.id)
                ))
                """;
    }

    private static final int PRUNE_BATCH_SIZE = 1000;
    private static final long MAINTENANCE_INTERVAL_MILLIS = MINUTES.toMillis(1);

    private long nextMaintenance;

    void policyChanged() {
        nextMaintenance = 0;
    }

    void prune(@NotNull Connection db, long gridId, boolean expire, int maxRowsPerGrid) throws SQLException {
        GridBudget budget = budget(db, gridId);
        long count = budget.count();
        long expiry = System.currentTimeMillis() - DAYS.toMillis(budget.retentionDays());
        while (true) {
            boolean overCapacity = count > maxRowsPerGrid;
            if (!overCapacity && !expire) return;
            int limit = (int) Math.min(PRUNE_BATCH_SIZE, overCapacity ? count - maxRowsPerGrid : PRUNE_BATCH_SIZE);
            PruneBatch batch = selectBatch(db, gridId, expiry, overCapacity, limit);
            if (batch.points.isEmpty()) return;
            deleteBatch(db, batch);
            count -= batch.points.size();
            updateCoverage(db, gridId, count, batch.deletedUntil);
            // Time retention progresses in bounded chunks; the row cap is enforced before commit.
            if (!overCapacity) return;
        }
    }

    private static GridBudget budget(@NotNull Connection db, long gridId) throws SQLException {
        try (PreparedStatement query = db.prepareStatement("""
            SELECT row_count, retention_days
            FROM grids
            WHERE id = ?
            """)) {
            query.setLong(1, gridId);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return new GridBudget(rows.getLong(1), rows.getInt(2));
            }
        }
    }

    @Desugar
    private record GridBudget(long count, int retentionDays) {}

    private static @NotNull PruneBatch selectBatch(@NotNull Connection db, long gridId, long expiry,
        boolean overCapacity, int limit) throws SQLException {
        List<PrunePoint> candidates = new ArrayList<>();
        Set<Long> resources = new HashSet<>();
        long deletedUntil = Long.MIN_VALUE;
        for (Table table : Table.values()) {
            String expiryFilter = overCapacity ? "" : "AND " + expiredPoints(table);
            String resource = table == Table.COVERAGE ? "CAST(NULL AS BIGINT)" : "p.resource_id";
            try (PreparedStatement query = db.prepareStatement(
                "SELECT p.id, p.measurement_id, " + resource
                    + " AS resource_id, m.observed_at FROM "
                    + table.joined()
                    + "\n"
                    + "WHERE m.grid_id = ?\n"
                    + expiryFilter
                    + "ORDER BY m.observed_at, p.id LIMIT ?")) {
                query.setLong(1, gridId);
                int parameter = 2;
                if (!overCapacity) {
                    query.setLong(parameter++, expiry);
                    if (table != Table.FLOW) query.setLong(parameter++, expiry);
                }
                query.setInt(parameter, limit);
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        candidates.add(
                            new PrunePoint(
                                table,
                                rows.getLong("id"),
                                rows.getLong("measurement_id"),
                                rows.getLong("observed_at"),
                                nullableResourceId(rows)));
                    }
                }
            }
        }
        candidates.sort((left, right) -> {
            int time = Long.compare(left.observedAt, right.observedAt);
            return time == 0 ? Long.compare(left.id, right.id) : time;
        });
        List<PrunePoint> selected = new ArrayList<>(candidates.subList(0, Math.min(limit, candidates.size())));
        for (PrunePoint point : selected) {
            if (point.resourceId != null) resources.add(point.resourceId);
            deletedUntil = Math.max(deletedUntil, point.observedAt);
        }
        return new PruneBatch(selected, resources, deletedUntil);
    }

    private static @Nullable Long nullableResourceId(ResultSet rows) throws SQLException {
        long value = rows.getLong("resource_id");
        return rows.wasNull() ? null : value;
    }

    @Desugar
    private record PrunePoint(@NotNull Table table, long id, long measurementId, long observedAt,
        @Nullable Long resourceId) {}

    @Desugar
    private record PruneBatch(@NotNull List<PrunePoint> points, @NotNull Set<Long> resources, long deletedUntil) {}

    private static void deleteBatch(@NotNull Connection db, @NotNull PruneBatch batch) throws SQLException {
        for (Table table : Table.values()) {
            try (PreparedStatement delete = db.prepareStatement("DELETE FROM " + table.sqlName + " WHERE id = ?")) {
                boolean pending = false;
                for (PrunePoint point : batch.points) {
                    if (point.table != table) continue;
                    delete.setLong(1, point.id);
                    delete.addBatch();
                    pending = true;
                }
                if (pending) delete.executeBatch();
            }
        }
        Set<Long> measurements = new HashSet<>();
        for (PrunePoint point : batch.points) measurements.add(point.measurementId);
        try (PreparedStatement delete = db.prepareStatement("""
            DELETE FROM history_measurements AS m WHERE id = ?
                AND NOT EXISTS (SELECT 1 FROM history_stock WHERE measurement_id = m.id)
                AND NOT EXISTS (SELECT 1 FROM history_flow WHERE measurement_id = m.id)
                AND NOT EXISTS (SELECT 1 FROM history_coverage WHERE measurement_id = m.id)
            """)) {
            for (Long measurement : measurements) {
                delete.setLong(1, measurement);
                delete.addBatch();
            }
            delete.executeBatch();
        }
        ResourceCatalogue.removeUnreferenced(db, batch.resources);
    }

    private static void updateCoverage(@NotNull Connection db, long gridId, long count, long deletedUntil)
        throws SQLException {
        try (PreparedStatement update = db.prepareStatement("""
            UPDATE grids
            SET row_count = ?,
                deleted_until = CASE WHEN deleted_until < ? THEN ? ELSE deleted_until END
            WHERE id = ?
            """)) {
            update.setLong(1, count);
            update.setLong(2, deletedUntil);
            update.setLong(3, deletedUntil);
            update.setLong(4, gridId);
            update.executeUpdate();
        }
    }

    void maintain(@NotNull Connection db, int maxRowsPerGrid) throws SQLException {
        long now = System.currentTimeMillis();
        if (now < nextMaintenance) return;
        nextMaintenance = now + MAINTENANCE_INTERVAL_MILLIS;
        Long expired = null;
        long earliestTime = Long.MAX_VALUE;
        long earliestId = Long.MAX_VALUE;
        // Metadata is small; each history probe keeps a constant grid/time index range.
        try (PreparedStatement grids = db.prepareStatement("SELECT id, retention_days FROM grids WHERE row_count > 0");
            ResultSet policies = grids.executeQuery()) {
            while (policies.next()) {
                long gridId = policies.getLong("id");
                long expiry = now - DAYS.toMillis(policies.getInt("retention_days"));
                PruneBatch batch = selectBatch(db, gridId, expiry, false, 1);
                if (batch.points.isEmpty()) continue;
                PrunePoint point = batch.points.get(0);
                if (point.observedAt < earliestTime || point.observedAt == earliestTime && point.id < earliestId) {
                    expired = gridId;
                    earliestTime = point.observedAt;
                    earliestId = point.id;
                }
            }
        }
        if (expired != null) prune(db, expired, true, maxRowsPerGrid);
    }

    void pruneDevices(@NotNull Connection db, long gridId, int limit) throws SQLException {
        long excess;
        try (PreparedStatement query = db.prepareStatement("SELECT device_row_count FROM grids WHERE id = ?")) {
            query.setLong(1, gridId);
            try (ResultSet row = query.executeQuery()) {
                row.next();
                excess = row.getLong(1) - limit;
            }
        }
        if (excess <= 0) return;
        // The lower bound skips already stripped measurements. Late appends rewind it in the same transaction.
        try (PreparedStatement oldest = db.prepareStatement("""
            SELECT m.observed_at, f.id
            FROM history_measurements m
            JOIN history_flow f ON f.measurement_id = m.id
            JOIN history_flow_devices d ON d.flow_id = f.id
            WHERE m.grid_id = ? AND m.observed_at >= (SELECT device_prune_from FROM grids WHERE id = ?)
            ORDER BY m.observed_at, f.id LIMIT ?
            """);
            PreparedStatement delete = db.prepareStatement("DELETE FROM history_flow_devices WHERE flow_id = ?");
            PreparedStatement advance = db.prepareStatement("UPDATE grids SET device_prune_from = ? WHERE id = ?")) {
            oldest.setLong(1, gridId);
            oldest.setLong(2, gridId);
            advance.setLong(2, gridId);
            while (excess > 0) {
                oldest.setLong(3, Math.min(PRUNE_BATCH_SIZE, excess));
                long lastFlow = -1;
                long observedAt = 0;
                try (ResultSet rows = oldest.executeQuery()) {
                    while (rows.next()) {
                        long flow = rows.getLong(2);
                        if (flow == lastFlow) continue;
                        observedAt = rows.getLong(1);
                        lastFlow = flow;
                        delete.setLong(1, flow);
                        delete.addBatch();
                    }
                }
                if (lastFlow == -1) throw new SQLException("Inconsistent device history count");
                // Delete every device on the boundary flow, even if only one row exceeded the cap.
                for (int removed : delete.executeBatch()) excess -= removed;
                delete.clearBatch();
                advance.setLong(1, observedAt);
                advance.executeUpdate();
            }
        }
    }

    void enforceExistingBudgets(@NotNull Connection db, @NotNull ConfigSettings.ResourceHistory policy)
        throws SQLException {
        while (true) {
            Long overBudget = null;
            try (PreparedStatement query = db.prepareStatement("""
                SELECT id
                FROM grids
                WHERE row_count > ? OR device_row_count > ? LIMIT 1
                """)) {
                query.setInt(1, policy.historyMaxRowsPerGrid);
                query.setInt(2, policy.deviceHistoryMaxRowsPerGrid);
                try (ResultSet rows = query.executeQuery()) {
                    if (rows.next()) overBudget = rows.getLong(1);
                }
            }
            if (overBudget == null) return;
            prune(db, overBudget, false, policy.historyMaxRowsPerGrid);
            pruneDevices(db, overBudget, policy.deviceHistoryMaxRowsPerGrid);
        }
    }
}
