package pl.kuba6000.ae2webintegration.core.tracking.storage;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.jetbrains.annotations.Nullable;
import org.sqlite.Function;

import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceDescriptor;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.Activity;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.DeviceActivity;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.DeviceFilter;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.DevicePage;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.ResourceFilter;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.ResourcePage;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.ResourceSort;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.Stock;

/** Read one grid's retained catalog and rank it by recorded transfers before paging. */
final class SqliteResourceExplorer {

    private SqliteResourceExplorer() {}

    private static final String ALL_RESOURCES = """
        WITH network AS (
            SELECT id, retention_days FROM grids WHERE grid_key = ?1
        ), measurements AS (
            SELECT m.id, observed_at FROM network n JOIN history_measurements m ON m.grid_id = n.id
            WHERE observed_at <= ?2 AND observed_at >= ?8 - n.retention_days * 86400000
        ), stock_times AS (
            SELECT resource_id, MAX(observed_at) seen FROM measurements m
            JOIN history_stock s ON s.measurement_id = m.id GROUP BY resource_id
        ), latest_stock AS (
            SELECT resource_id, seen, (SELECT s.quantity
                FROM network n CROSS JOIN history_measurements m ON m.grid_id = n.id AND m.observed_at = st.seen
                CROSS JOIN history_stock s ON s.measurement_id = m.id AND s.resource_id = st.resource_id
                ORDER BY s.id DESC LIMIT 1) quantity FROM stock_times st
        ), transfers AS (
            SELECT resource_id, MAX(observed_at) seen, MAX(observed_at) > ?3 has_flow,
                exact_sum(input_amount) FILTER (WHERE observed_at > ?3) incoming,
                exact_sum(output_amount) FILTER (WHERE observed_at > ?3) outgoing,
                exact_sum(input_operations) FILTER (WHERE observed_at > ?3) inserts,
                exact_sum(output_operations) FILTER (WHERE observed_at > ?3) extracts
            FROM measurements m JOIN history_flow f ON f.measurement_id = m.id GROUP BY resource_id
        ), samples AS (
            SELECT resource_id, seen FROM stock_times UNION ALL SELECT resource_id, seen FROM transfers
        ), retained AS (
            SELECT resource_id, MAX(seen) seen FROM samples GROUP BY resource_id
        )
        SELECT retained.resource_id id, retained.seen, ls.quantity, ls.seen stock_at, t.has_flow, t.incoming, t.outgoing,
            t.inserts, t.extracts
        FROM retained
        LEFT JOIN transfers t ON t.resource_id = retained.resource_id
        LEFT JOIN latest_stock ls ON ls.resource_id = retained.resource_id
        """;

    private static final String DEVICE_RESOURCES = """
        SELECT f.resource_id id, MAX(m.observed_at) seen, NULL quantity, NULL stock_at, 1 has_flow,
            exact_sum(d.incoming) incoming, exact_sum(d.outgoing) outgoing, exact_sum(d.ins) inserts, exact_sum(d.outs) extracts
        FROM grids g CROSS JOIN history_devices h ON h.grid_id=g.id
        CROSS JOIN history_measurements m ON m.grid_id=g.id
        CROSS JOIN history_flow f ON f.measurement_id=m.id
        CROSS JOIN history_flow_devices d ON d.flow_id=f.id AND d.device_id=h.id
        WHERE g.grid_key=?1 AND h.id=?9 AND m.observed_at>?3 AND m.observed_at<=?2
            AND m.observed_at>=?8-g.retention_days*86400000
        GROUP BY f.resource_id
        """;

    static ResourcePage read(Connection db, StableKey grid, @Nullable Long after, ResourceFilter filter, int limit)
        throws SQLException {
        // Each history reader owns its connection. SQLite clones this aggregate for each GROUP BY accumulator.
        Function.create(db, "exact_sum", new ExactSum(), 1, Function.FLAG_DETERMINISTIC);
        try (PreparedStatement query = db.prepareStatement(
            """
                WITH candidates AS (
                    SELECT s.*,r.display_name FROM (%source%) s JOIN history_resources r ON r.id = s.id
                    WHERE (?4 IS NULL OR r.resource_type = ?4) AND (?5 IS NULL OR instr(lower(r.display_name), lower(?5)) > 0
                        OR instr(lower(coalesce(r.registry_namespace, '') || ':' || coalesce(r.registry_path, '')), lower(?5)) > 0)
                ), ranked AS (
                    SELECT *, row_number() OVER (ORDER BY %s, id) AS ordinal FROM candidates
                )
                SELECT r.*, seen, quantity, stock_at, incoming, outgoing, inserts, extracts, has_flow
                FROM ranked JOIN history_resources r ON r.id = ranked.id
                WHERE ?6 IS NULL OR ordinal > (SELECT ordinal FROM ranked WHERE id = ?6)
                ORDER BY ordinal LIMIT ?7
                """
                .replace("%source%", filter.deviceId() == null ? ALL_RESOURCES : DEVICE_RESOURCES)
                .replace("%s", order(filter.sort())))) {
            query.setString(1, grid.toString());
            query.setLong(2, filter.until());
            query.setLong(3, filter.from());
            query.setString(
                4,
                filter.type() == null ? null
                    : filter.type()
                        .name());
            query.setString(5, filter.search());
            query.setObject(6, after, Types.BIGINT);
            query.setInt(7, limit + 1);
            query.setLong(8, System.currentTimeMillis());
            if (filter.deviceId() != null) query.setLong(9, filter.deviceId());
            try (ResultSet rows = query.executeQuery()) {
                List<ResourceDescriptor> entries = new ArrayList<>();
                Map<String, Long> seen = new HashMap<>();
                Map<String, Activity> activity = new HashMap<>();
                Map<String, Stock> stock = new HashMap<>();
                Long cursor = null;
                while (rows.next()) {
                    if (entries.size() == limit) return new ResourcePage(entries, cursor, seen, activity, stock);
                    entries.add(SqliteHistoryReader.readDescription(rows));
                    String key = rows.getString("item_key");
                    seen.put(key, rows.getLong("seen"));
                    String quantity = rows.getString("quantity");
                    if (quantity != null) stock.put(key, new Stock(quantity, rows.getLong("stock_at")));
                    if (rows.getBoolean("has_flow")) activity.put(
                        key,
                        new Activity(
                            rows.getString("incoming"),
                            rows.getString("outgoing"),
                            rows.getString("inserts"),
                            rows.getString("extracts")));
                    cursor = rows.getLong("id");
                }
                return new ResourcePage(entries, null, seen, activity, stock);
            }
        }
    }

    static DevicePage devices(Connection db, StableKey grid, @Nullable Long after, DeviceFilter filter, int limit)
        throws SQLException {
        Function.create(db, "exact_sum", new ExactSum(), 1, Function.FLAG_DETERMINISTIC);
        Function.create(db, "exact_add", new Function() {

            @Override
            protected void xFunc() throws SQLException {
                result(
                    new BigInteger(value_text(0)).add(new BigInteger(value_text(1)))
                        .toString());
            }
        }, 2, Function.FLAG_DETERMINISTIC);
        String score = switch (filter.sort()) {
            case OPERATIONS -> "exact_add(inserts, extracts)";
            case INSERTS -> "inserts";
            case EXTRACTS -> "extracts";
        };
        // Quantities of unrelated resources (items, fluids) have incomparable units.
        boolean scoped = filter.itemKey() != null;
        String quantities = scoped ? "exact_sum(d.incoming) AS amount_in,exact_sum(d.outgoing) AS amount_out"
            : "NULL AS amount_in,NULL AS amount_out";
        String sql = """
            WITH totals AS (
                SELECT d.device_id,sum(ins) inserts,sum(outs) extracts,%quantities%
                FROM grids g
                CROSS JOIN history_measurements m ON m.grid_id=g.id
                CROSS JOIN history_flow f ON f.measurement_id=m.id
                CROSS JOIN history_flow_devices d ON d.flow_id=f.id
                WHERE g.grid_key=?1 AND m.observed_at>?2 AND m.observed_at<=?3
                  AND m.observed_at>=?4-g.retention_days*86400000 %resource%
                GROUP BY d.device_id
            ), scored AS (
                SELECT *, %score% AS score FROM totals
            ), ranked AS (
                SELECT t.*,row_number() OVER (ORDER BY length(score) DESC,score DESC,device_id) AS ordinal
                FROM scored t JOIN history_devices h ON h.id=t.device_id
                JOIN grids g ON h.grid_id=g.id
                WHERE g.grid_key=?1 AND (?5 IS NULL OR instr(lower(coalesce(h.name,'') || ' ' || h.type || ' ' ||
                   h.dimension || ' ' || h.x || ', ' || h.y || ', ' || h.z || ' ' || coalesce(nullif(h.side,'NONE'),'')),lower(?5))>0)
            )
            SELECT r.*,h.* FROM ranked r JOIN history_devices h ON h.id=r.device_id
            WHERE ?6 IS NULL OR ordinal > (SELECT ordinal FROM ranked WHERE device_id=?6)
            ORDER BY ordinal LIMIT ?7
            """
            .replace("%quantities%", quantities)
            .replace("%score%", score)
            .replace(
                "%resource%",
                scoped ? "AND f.resource_id=(SELECT id FROM history_resources WHERE item_key=?8)" : "");
        // Native integer aggregation keeps the common ranking entirely in SQLite. An overflowing
        // counter needs arbitrary precision, never a lossy conversion to a floating-point total.
        try {
            return devicePage(db, grid, after, filter, limit, sql);
        } catch (SQLException failure) {
            if (failure.getMessage() == null || !failure.getMessage()
                .contains("integer overflow")) throw failure;
            return devicePage(
                db,
                grid,
                after,
                filter,
                limit,
                sql.replace("sum(ins)", "exact_sum(ins)")
                    .replace("sum(outs)", "exact_sum(outs)"));
        }
    }

    private static DevicePage devicePage(Connection db, StableKey grid, @Nullable Long after, DeviceFilter filter,
        int limit, String sql) throws SQLException {
        try (PreparedStatement query = db.prepareStatement(sql)) {
            query.setString(1, grid.toString());
            query.setLong(2, filter.from());
            query.setLong(3, filter.until());
            query.setLong(4, System.currentTimeMillis());
            query.setString(5, filter.search());
            query.setObject(6, after, Types.BIGINT);
            query.setInt(7, limit + 1);
            if (filter.itemKey() != null) query.setString(
                8,
                filter.itemKey()
                    .toString());
            try (ResultSet rows = query.executeQuery()) {
                List<DeviceActivity> entries = new ArrayList<>();
                Long cursor = null;
                while (rows.next()) {
                    if (entries.size() == limit) return new DevicePage(entries, cursor);
                    cursor = rows.getLong("device_id");
                    entries.add(
                        new DeviceActivity(
                            cursor.toString(),
                            rows.getString("dimension"),
                            rows.getInt("x"),
                            rows.getInt("y"),
                            rows.getInt("z"),
                            rows.getString("side"),
                            rows.getString("type"),
                            rows.getString("name"),
                            rows.getString("inserts"),
                            rows.getString("extracts"),
                            rows.getString("amount_in"),
                            rows.getString("amount_out")));
                }
                return new DevicePage(entries, null);
            }
        }
    }

    private static String order(ResourceSort sort) {
        return switch (sort) {
            case NAME -> "display_name COLLATE NOCASE";
            case NAME_DESC -> "display_name COLLATE NOCASE DESC";
            case RECENT -> "seen DESC";
            case STOCK -> "quantity DESC";
            case INPUT -> decimalOrder("incoming");
            case OUTPUT -> decimalOrder("outgoing");
            case INSERTS -> decimalOrder("inserts");
            case EXTRACTS -> decimalOrder("extracts");
        };
    }

    /** Unsigned canonical decimals compare numerically by length then digits, without conversion to REAL. */
    private static String decimalOrder(String column) {
        return "has_flow IS 1 DESC, length(" + column + ") DESC, " + column + " DESC";
    }

    private static final class ExactSum extends Function.Aggregate {

        private BigInteger sum = BigInteger.ZERO;

        @Override
        protected void xStep() throws SQLException {
            sum = sum.add(BigInteger.valueOf(value_long(0)));
        }

        @Override
        protected void xFinal() throws SQLException {
            result(sum.toString());
        }
    }
}
