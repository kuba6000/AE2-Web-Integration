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
import org.sqlite.Collation;
import org.sqlite.Function;

import pl.kuba6000.ae2webintegration.core.api.AddonType;
import pl.kuba6000.ae2webintegration.core.grid.GridSide;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.persistence.ResourceCatalogue;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceDescriptor;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.Activity;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.DeviceActivity;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.DeviceFilter;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.DevicePage;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.ResourceFilter;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.ResourcePage;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.ResourceSort;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.StaleCursorException;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.Stock;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.Unattributed;

/** Rank one grid's retained resources by stock, transfers or metadata before paging. */
final class SqliteResourceExplorer {

    private SqliteResourceExplorer() {}

    private static final String ALL_RESOURCES = """
        WITH network AS (
            SELECT id, ?8 - retention_days * 86400000 expiry, deleted_until, ?2 until FROM grids WHERE grid_key = ?1
        ), measurements AS (
            SELECT m.id, observed_at FROM network n JOIN history_measurements m ON m.grid_id = n.id
            WHERE observed_at BETWEEN n.expiry AND n.until
        ), %stockTimes%, latest_stock AS (
            SELECT resource_id, seen, %last% quantity, %initial% initial FROM stock_times st
        ), transfers AS (
            SELECT resource_id, MAX(observed_at) seen, MAX(observed_at) > ?3 has_flow,
                sum(input_amount) FILTER (WHERE observed_at > ?3) incoming,
                sum(output_amount) FILTER (WHERE observed_at > ?3) outgoing,
                sum(input_operations) FILTER (WHERE observed_at > ?3) inserts,
                sum(output_operations) FILTER (WHERE observed_at > ?3) extracts
            FROM measurements m JOIN history_flow f ON f.measurement_id = m.id GROUP BY resource_id
        ), samples AS (
            SELECT resource_id, seen FROM stock_times UNION ALL SELECT resource_id, seen FROM transfers
        ), retained AS MATERIALIZED (
            SELECT resource_id id, MAX(seen) seen FROM samples GROUP BY resource_id
        ), scope AS (
            SELECT retained.id, retained.seen, ls.quantity, ls.seen stock_at, t.has_flow, t.incoming, t.outgoing,
                t.inserts, t.extracts, ls.initial
            FROM retained
            LEFT JOIN transfers t ON t.resource_id = retained.id
            LEFT JOIN latest_stock ls ON ls.resource_id = retained.id
        )
        """;

    private static final String STOCK_AT = """
        (SELECT s.quantity FROM network n CROSS JOIN history_measurements m ON m.grid_id = n.id AND m.observed_at = st.%time%
            CROSS JOIN history_stock s ON s.measurement_id = m.id AND s.resource_id = st.resource_id
            ORDER BY s.id DESC LIMIT 1)
        """;

    private static final String STOCK_TIMES = """
        anchors AS (%anchors%), stock_times AS (
            SELECT resource_id, MAX(m.observed_at) seen FROM (
                SELECT * FROM measurements UNION ALL SELECT * FROM anchors
            ) m JOIN history_stock s ON s.measurement_id = m.id GROUP BY resource_id
        )
        """.replace("%anchors%", ResourceCatalogue.STOCK_ANCHORS);

    // A restart between two measured endpoints does not invalidate their difference. An expired
    // baseline may apply only at the start, so check catalog membership after grouping. If the grid
    // has never had a barrier, opening_network is empty and the second barrier lookup does no work.
    private static final String CHANGE_TIMES = """
        closing_barrier AS MATERIALIZED (%closing%),
        opening_network AS (SELECT n.id, ?3 until FROM closing_barrier CROSS JOIN network n),
        opening_barrier AS MATERIALIZED (%opening%),
        stock_times AS (
            SELECT s.resource_id, MAX(m.observed_at) seen,
                MAX(m.observed_at) FILTER (WHERE m.observed_at <= ?3
                    AND (a.id IS NULL OR (m.observed_at, m.id) > (a.observed_at, a.id))) opened,
                MAX(b.id IS NULL OR (m.observed_at, m.id) > (b.observed_at, b.id)) valid_end
            FROM network n LEFT JOIN opening_barrier a ON 1 LEFT JOIN closing_barrier b ON 1
            CROSS JOIN history_measurements m ON m.grid_id = n.id AND m.observed_at <= n.until
            CROSS JOIN history_stock s ON s.measurement_id = m.id
            GROUP BY s.resource_id
            HAVING seen >= (SELECT expiry FROM network) OR (valid_end AND EXISTS (%observed%))
        )
        """.replace("%closing%", ResourceCatalogue.stockBarrier("network"))
        .replace("%opening%", ResourceCatalogue.stockBarrier("opening_network"))
        .replace("%observed%", ResourceCatalogue.RETAINED_STOCK_OBSERVATION);

    // An unchanged quantity is confirmed by a full stock observation. Flow-only windows have no closing stock.
    private static final String INITIAL = """
        CASE WHEN st.valid_end AND st.opened IS NOT NULL
            AND ?3 >= (SELECT expiry FROM network) AND ?3 > (SELECT deleted_until FROM network)
            AND (st.seen > ?3 OR EXISTS (
                SELECT 1 FROM measurements m JOIN history_coverage c ON c.measurement_id = m.id
                WHERE m.observed_at > ?3 AND c.kind = 'OBSERVATION'))
            THEN %value% END
        """.replace("%value%", STOCK_AT.replace("%time%", "opened"));

    private static final String GRID_RESOURCES = ALL_RESOURCES.replace("%stockTimes%", STOCK_TIMES)
        .replace("%last%", STOCK_AT.replace("%time%", "seen"))
        .replace("%initial%", "NULL");
    private static final String STOCK_CHANGES = ALL_RESOURCES.replace("%stockTimes%", CHANGE_TIMES)
        .replace("%last%", STOCK_AT.replace("%time%", "seen"))
        .replace("%initial%", INITIAL);

    private static final String DEVICE_RESOURCES = """
        WITH retained AS MATERIALIZED (
            SELECT f.resource_id id, MAX(m.observed_at) seen, NULL quantity, NULL stock_at, 1 has_flow,
                sum(d.incoming) incoming, sum(d.outgoing) outgoing, sum(d.ins) inserts, sum(d.outs) extracts
            FROM grids g CROSS JOIN history_devices h ON h.grid_id=g.id
            CROSS JOIN history_measurements m ON m.grid_id=g.id
            CROSS JOIN history_flow f ON f.measurement_id=m.id
            CROSS JOIN history_flow_devices d ON d.flow_id=f.id AND d.device_id=h.id
            WHERE g.grid_key=?1 AND h.id=?9 AND m.observed_at>?3 AND m.observed_at<=?2
                AND m.observed_at>=?8-g.retention_days*86400000
            GROUP BY f.resource_id
        ), scope AS (SELECT * FROM retained)
        """;

    static ResourcePage read(Connection db, StableKey grid, @Nullable Long after, ResourceFilter filter, int limit)
        throws SQLException, StaleCursorException {
        String score = switch (filter.sort()) {
            case STOCK_GAIN, STOCK_LOSS -> "quantity - initial";
            case OPERATIONS -> operations(db);
            case NET_GAIN, NET_LOSS -> {
                registerNetFunctions(db);
                yield "CASE WHEN typeof(incoming) = 'text' THEN exact_net(incoming, outgoing) ELSE incoming - outgoing END";
            }
            default -> "NULL";
        };
        String source = filter.deviceId() != null ? DEVICE_RESOURCES
            : filter.sort()
                .ranksStockChange() ? STOCK_CHANGES : GRID_RESOURCES;
        String sql = """
            %source%, candidates AS (
                SELECT s.*,r.display_name,%score% AS score FROM scope s JOIN history_resources r ON r.id = s.id
                WHERE (?10 IS NULL OR r.addon_type = ?10) AND (?4 IS NULL OR r.resource_type = ?4)
                    AND (?5 IS NULL OR instr(lower(r.display_name), lower(?5)) > 0
                    OR instr(lower(coalesce(r.registry_namespace, '') || ':' || coalesce(r.registry_path, '')), lower(?5)) > 0)
            ), ranked AS (
                SELECT *, row_number() OVER (ORDER BY %s, id) AS ordinal FROM candidates
            ), page AS (
                SELECT * FROM ranked WHERE ?6 IS NULL OR ordinal >= (SELECT ordinal FROM ranked WHERE id = ?6)
                ORDER BY ordinal LIMIT ?7
            ), selected AS (
                SELECT id, ordinal FROM page
                UNION ALL
                SELECT id, 0 FROM (
                    SELECT s.id, row_number() OVER (PARTITION BY r.addon_type ORDER BY s.seen DESC, s.id DESC) AS position
                    FROM retained s JOIN history_resources r ON r.id = s.id WHERE r.addon_type IS NOT NULL
                ) WHERE position = 1
            )
            SELECT r.*, selected.ordinal, seen, quantity, stock_at, incoming, outgoing, inserts, extracts, has_flow, score
            FROM selected JOIN history_resources r ON r.id = selected.id
            LEFT JOIN page ON page.ordinal = selected.ordinal
            ORDER BY selected.ordinal, r.addon_type
            """
            .replace("%source%", source)
            .replace("%score%", score)
            .replace("%s", order(filter.sort()));
        return aggregate(db, sql, statement -> resourcePage(db, grid, after, filter, limit, statement));
    }

    private static ResourcePage resourcePage(Connection db, StableKey grid, @Nullable Long after, ResourceFilter filter,
        int limit, String sql) throws SQLException, StaleCursorException {
        try (PreparedStatement query = db.prepareStatement(sql)) {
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
            query.setInt(7, after == null ? limit + 1 : limit + 2);
            query.setLong(8, System.currentTimeMillis());
            if (filter.deviceId() != null) query.setLong(9, filter.deviceId());
            query.setString(10, filter.addonType());
            try (ResultSet rows = query.executeQuery()) {
                // Ordinal zero carries one representative per type, even for an empty filtered page.
                List<AddonType> types = new ArrayList<>();
                boolean present = rows.next();
                while (present && rows.getLong("ordinal") == 0) {
                    AddonType type = ResourceCatalogue.readAddonType(rows);
                    if (type != null) types.add(type);
                    present = rows.next();
                }
                if (after != null) {
                    if (!present) throw new StaleCursorException();
                    present = rows.next();
                }
                List<ResourceDescriptor> entries = new ArrayList<>();
                Map<String, Long> seen = new HashMap<>();
                Map<String, Activity> activity = new HashMap<>();
                Map<String, Stock> stock = new HashMap<>();
                Long cursor = null;
                while (present) {
                    if (entries.size() == limit) return new ResourcePage(entries, cursor, seen, activity, stock, types);
                    entries.add(SqliteHistoryReader.readDescription(rows));
                    String key = rows.getString("item_key");
                    seen.put(key, rows.getLong("seen"));
                    String quantity = rows.getString("quantity");
                    if (quantity != null) stock.put(
                        key,
                        new Stock(
                            quantity,
                            rows.getLong("stock_at"),
                            filter.sort()
                                .ranksStockChange() ? rows.getString("score") : null));
                    if (rows.getBoolean("has_flow")) activity.put(
                        key,
                        new Activity(
                            rows.getString("incoming"),
                            rows.getString("outgoing"),
                            rows.getString("inserts"),
                            rows.getString("extracts")));
                    cursor = rows.getLong("id");
                    present = rows.next();
                }
                return new ResourcePage(entries, null, seen, activity, stock, types);
            }
        }
    }

    private static String operations(Connection db) throws SQLException {
        Function.create(db, "exact_add", new Function() {

            @Override
            protected void xFunc() throws SQLException {
                result(
                    new BigInteger(value_text(0)).add(new BigInteger(value_text(1)))
                        .toString());
            }
        }, 2, Function.FLAG_DETERMINISTIC);
        // Two long totals may add up to a REAL even when neither SUM overflows.
        return "CASE WHEN inserts IS NULL THEN NULL WHEN typeof(inserts + extracts) = 'integer' "
            + "THEN inserts + extracts ELSE exact_add(inserts, extracts) END";
    }

    private static void registerNetFunctions(Connection db) throws SQLException {
        // Non-negative long totals always subtract exactly. Only the SUM retry produces decimal text.
        Function.create(db, "exact_net", new Function() {

            @Override
            protected void xFunc() throws SQLException {
                result(
                    new BigInteger(value_text(0)).subtract(new BigInteger(value_text(1)))
                        .toString());
            }
        }, 2, Function.FLAG_DETERMINISTIC);
        Collation.create(db, "signed_decimal", new Collation() {

            @Override
            protected int xCompare(String left, String right) {
                return new BigInteger(left).compareTo(new BigInteger(right));
            }
        });
    }

    static DevicePage devices(Connection db, StableKey grid, @Nullable Long after, DeviceFilter filter, int limit)
        throws SQLException, StaleCursorException {
        String score = switch (filter.sort()) {
            case OPERATIONS -> operations(db);
            case INSERTS -> "inserts";
            case EXTRACTS -> "extracts";
        };
        boolean scoped = filter.itemKey() != null;
        // Aggregate parent flows independently so multiple device rows never multiply a network total.
        String flows = """
                FROM grids g
                CROSS JOIN history_measurements m ON m.grid_id=g.id
                CROSS JOIN history_flow f ON f.measurement_id=m.id
                %details%
                WHERE g.grid_key=?1 AND m.observed_at>?2 AND m.observed_at<=?3
                  AND m.observed_at>=?4-g.retention_days*86400000
            """ + (scoped ? " AND f.resource_id=(SELECT id FROM history_resources WHERE item_key=?8)" : "");
        String sql = """
            WITH totals AS (
                SELECT d.device_id,sum(ins) inserts,sum(outs) extracts,%quantities%
                %deviceFlows%
                GROUP BY d.device_id
            ), network AS (
                SELECT sum(input_operations) network_ins, sum(output_operations) network_outs %networkAmounts%
                %networkFlows%
            ), attributed AS (
                SELECT sum(inserts) device_ins, sum(extracts) device_outs %deviceAmounts% FROM totals
            ), scored AS (
                SELECT *, %score% AS score FROM totals
            ), ranked AS (
                SELECT t.*,row_number() OVER (ORDER BY length(score) DESC,score DESC,device_id) AS ordinal
                FROM scored t JOIN history_devices h ON h.id=t.device_id
                JOIN grids g ON h.grid_id=g.id
                WHERE g.grid_key=?1 AND (?5 IS NULL OR instr(lower(coalesce(h.name,'') || ' ' || h.type || ' ' ||
                   h.dimension || ' ' || h.x || ', ' || h.y || ', ' || h.z || ' ' || coalesce(nullif(h.side,'NONE'),'')),lower(?5))>0)
            ), page AS (
                SELECT * FROM ranked
                WHERE ?6 IS NULL OR ordinal >= (SELECT ordinal FROM ranked WHERE device_id=?6)
                ORDER BY ordinal LIMIT ?7
            )
            SELECT n.*,a.*,p.*,h.*,
                (SELECT device_row_count > 0 FROM grids WHERE grid_key=?1) has_device_history
            FROM network n CROSS JOIN attributed a
            LEFT JOIN page p ON TRUE LEFT JOIN history_devices h ON h.id=p.device_id
            ORDER BY p.ordinal
            """
            .replace(
                "%quantities%",
                scoped ? "sum(d.incoming) amount_in,sum(d.outgoing) amount_out" : "NULL amount_in,NULL amount_out")
            .replace("%deviceFlows%", flows.replace("%details%", "CROSS JOIN history_flow_devices d ON d.flow_id=f.id"))
            .replace("%networkFlows%", flows.replace("%details%", ""))
            .replace("%networkAmounts%", scoped ? ",sum(input_amount) network_in,sum(output_amount) network_out" : "")
            .replace("%deviceAmounts%", scoped ? ",sum(amount_in) device_in,sum(amount_out) device_out" : "")
            .replace("%score%", score);
        long now = System.currentTimeMillis();
        return aggregate(db, sql, statement -> devicePage(db, grid, after, filter, limit, statement, now));
    }

    @FunctionalInterface
    private interface Ranking<T> {

        T read(String sql) throws SQLException, StaleCursorException;
    }

    // Each reader owns its connection and snapshot. Only an overflowing SQLite SUM needs
    // to repeat the query with arbitrary precision. No partial page escapes the first attempt.
    private static <T> T aggregate(Connection db, String sql, Ranking<T> ranking)
        throws SQLException, StaleCursorException {
        try {
            return ranking.read(sql);
        } catch (SQLException failure) {
            if (failure.getMessage() == null || !failure.getMessage()
                .contains("integer overflow")) throw failure;
            Function.create(db, "exact_sum", new ExactSum(), 1, Function.FLAG_DETERMINISTIC);
            return ranking.read(sql.replace("sum(", "exact_sum("));
        }
    }

    private static DevicePage devicePage(Connection db, StableKey grid, @Nullable Long after, DeviceFilter filter,
        int limit, String sql, long now) throws SQLException, StaleCursorException {
        try (PreparedStatement query = db.prepareStatement(sql)) {
            query.setString(1, grid.toString());
            query.setLong(2, filter.from());
            query.setLong(3, filter.until());
            query.setLong(4, now);
            query.setString(5, filter.search());
            query.setObject(6, after, Types.BIGINT);
            query.setInt(7, after == null ? limit + 1 : limit + 2);
            if (filter.itemKey() != null) query.setString(
                8,
                filter.itemKey()
                    .toString());
            try (ResultSet rows = query.executeQuery()) {
                // The aggregate row survives even when there are no matching devices.
                rows.next();
                boolean hasDeviceHistory = rows.getBoolean("has_device_history");
                boolean scoped = filter.itemKey() != null;
                Unattributed missing = new Unattributed(
                    scoped ? difference(rows, "in") : null,
                    scoped ? difference(rows, "out") : null,
                    difference(rows, "ins"),
                    difference(rows, "outs"));
                List<DeviceActivity> entries = new ArrayList<>();
                boolean present = rows.getString("device_id") != null;
                if (after != null) {
                    if (!present) throw new StaleCursorException();
                    present = rows.next();
                }
                Long cursor = null;
                while (present) {
                    if (entries.size() == limit) return new DevicePage(entries, cursor, missing, hasDeviceHistory);
                    cursor = rows.getLong("device_id");
                    entries.add(
                        new DeviceActivity(
                            cursor.toString(),
                            rows.getString("dimension"),
                            rows.getInt("x"),
                            rows.getInt("y"),
                            rows.getInt("z"),
                            GridSide.valueOf(rows.getString("side")),
                            rows.getString("type"),
                            rows.getString("name"),
                            rows.getString("inserts"),
                            rows.getString("extracts"),
                            rows.getString("amount_in"),
                            rows.getString("amount_out")));
                    present = rows.next();
                }
                return new DevicePage(entries, null, missing, hasDeviceHistory);
            }
        }
    }

    private static String difference(ResultSet rows, String field) throws SQLException {
        String total = rows.getString("network_" + field);
        String known = rows.getString("device_" + field);
        return new BigInteger(total == null ? "0" : total).subtract(new BigInteger(known == null ? "0" : known))
            .toString();
    }

    private static String order(ResourceSort sort) {
        return switch (sort) {
            case NAME -> "display_name COLLATE NOCASE";
            case NAME_DESC -> "display_name COLLATE NOCASE DESC";
            case RECENT -> "seen DESC";
            case STOCK -> "quantity DESC";
            case STOCK_GAIN -> "score DESC";
            case STOCK_LOSS -> "score ASC NULLS LAST";
            case OPERATIONS -> decimalOrder("score");
            case NET_GAIN -> "has_flow IS 1 DESC, score COLLATE signed_decimal DESC";
            case NET_LOSS -> "has_flow IS 1 DESC, score COLLATE signed_decimal";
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

        // Match SQLite SUM over an empty FILTER, including on an overflow retry.
        private BigInteger sum;

        @Override
        protected void xStep() throws SQLException {
            BigInteger next = new BigInteger(value_text(0));
            sum = sum == null ? next : sum.add(next);
        }

        @Override
        protected void xFinal() throws SQLException {
            if (sum == null) result();
            else result(sum.toString());
        }
    }
}
