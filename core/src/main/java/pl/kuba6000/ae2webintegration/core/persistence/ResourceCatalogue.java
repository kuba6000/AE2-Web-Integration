package pl.kuba6000.ae2webintegration.core.persistence;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import pl.kuba6000.ae2webintegration.core.api.AddonType;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceDescriptor;

/** Shared resource metadata; admission and orphan removal run inside the owning transaction. */
public final class ResourceCatalogue {

    private ResourceCatalogue() {}

    // Both the grid catalog and the archive supply one network(id, expiry, until). An old stock
    // baseline needs a retained successful stock observation and no intervening gap or generation
    // change. Each gap has its own measurement, so the ID breaks ties at the same millisecond.
    // Join the optional barrier before scanning old measurements. In the correlated archive
    // search SQLite otherwise recomputes the barrier for every candidate measurement.
    private static final String STOCK_BARRIER = """
        WITH latest AS MATERIALIZED (
            SELECT m.generation FROM %network% n CROSS JOIN history_measurements m ON m.grid_id = n.id
            WHERE m.observed_at <= n.until
            ORDER BY m.observed_at DESC, m.id DESC LIMIT 1
        )
        SELECT m.observed_at, m.id FROM %network% n CROSS JOIN history_measurements m ON m.grid_id = n.id
        WHERE m.observed_at <= n.until AND (m.generation <> (SELECT generation FROM latest)
            OR EXISTS (SELECT 1 FROM history_coverage c WHERE c.measurement_id = m.id AND c.kind = 'GAP'))
        ORDER BY m.observed_at DESC, m.id DESC LIMIT 1
        """;

    public static final String RETAINED_STOCK_OBSERVATION = """
        SELECT 1 FROM network g CROSS JOIN history_measurements r ON r.grid_id = g.id
        CROSS JOIN history_coverage c ON c.measurement_id = r.id
        WHERE r.observed_at BETWEEN g.expiry AND g.until AND c.kind = 'OBSERVATION'
        """;

    /** The named CTE supplies a grid ID and an inclusive observation cutoff. */
    public static String stockBarrier(String network) {
        return STOCK_BARRIER.replace("%network%", network);
    }

    public static final String STOCK_ANCHORS = "WITH barrier AS MATERIALIZED (" + stockBarrier("network") + ")\n" + """
        SELECT m.id, m.observed_at FROM network n LEFT JOIN barrier b ON 1 = 1
        CROSS JOIN history_measurements m ON m.grid_id = n.id
        WHERE m.observed_at < n.expiry AND EXISTS (%observed%)
            AND (b.id IS NULL OR (m.observed_at, m.id) > (b.observed_at, b.id))
        """.replace("%observed%", RETAINED_STOCK_OBSERVATION);

    public static void bindAddonType(@NotNull PreparedStatement query, int index, @Nullable AddonType type)
        throws SQLException {
        query.setString(index, type == null ? null : type.id());
        query.setString(index + 1, type == null ? null : type.label());
    }

    public static @Nullable AddonType readAddonType(@NotNull ResultSet row) throws SQLException {
        return AddonType.of(row.getString("addon_type"), row.getString("addon_label"));
    }

    public static void upsert(@NotNull Connection db, @NotNull Map<StableKey, ResourceDescriptor> descriptions,
        @NotNull Set<StableKey> referenced) throws SQLException {
        try (PreparedStatement upsert = db.prepareStatement("""
            INSERT INTO history_resources (
                item_key, registry_namespace, registry_path, components, damage,
                display_name, resource_type, base_key, addon_type, addon_label
            )
            SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?
            WHERE ? OR EXISTS (SELECT 1 FROM history_resources WHERE item_key = ?)
            ON CONFLICT(item_key) DO UPDATE SET
                registry_namespace = excluded.registry_namespace,
                registry_path = excluded.registry_path,
                components = excluded.components,
                damage = excluded.damage,
                display_name = excluded.display_name,
                resource_type = excluded.resource_type,
                addon_type = excluded.addon_type, addon_label = excluded.addon_label,
                base_key = COALESCE(excluded.base_key, history_resources.base_key)
            WHERE history_resources.registry_namespace IS NOT excluded.registry_namespace
                OR history_resources.registry_path IS NOT excluded.registry_path
                OR history_resources.components IS NOT excluded.components
                OR history_resources.damage IS NOT excluded.damage
                OR history_resources.display_name IS NOT excluded.display_name
                OR history_resources.resource_type IS NOT excluded.resource_type
                OR history_resources.addon_type IS NOT excluded.addon_type
                OR history_resources.addon_label IS NOT excluded.addon_label
                OR history_resources.base_key IS NOT COALESCE(excluded.base_key, history_resources.base_key)
            """)) {
            for (Map.Entry<StableKey, ResourceDescriptor> entry : descriptions.entrySet()) {
                ResourceDescriptor description = entry.getValue();
                upsert.setString(
                    1,
                    entry.getKey()
                        .toString());
                upsert.setString(2, description.registryNamespace());
                upsert.setString(3, description.registryPath());
                upsert.setInt(4, description.componentCount());
                upsert.setInt(5, description.damage());
                upsert.setString(6, description.displayName());
                upsert.setString(
                    7,
                    description.resourceType()
                        .name());
                upsert.setString(
                    8,
                    description.baseKey() == null ? null
                        : description.baseKey()
                            .toString());
                bindAddonType(upsert, 9, description.addonType());
                upsert.setBoolean(11, referenced.contains(entry.getKey()));
                upsert.setString(
                    12,
                    entry.getKey()
                        .toString());
                upsert.addBatch();
            }
            upsert.executeBatch();
        }
    }

    /**
     * Resolves a current resource, one recorded in this network, or a pin owned by this account on it.
     * Standing orders may also reuse references from their network's existing orders.
     */
    public static @Nullable Long admissibleResource(@NotNull Connection db, @NotNull String owner, long gridId,
        @NotNull StableKey item, boolean current, boolean includeOrders) throws SQLException {
        try (PreparedStatement query = prepareAdmission(db)) {
            return admissibleResource(query, owner, gridId, item, current, includeOrders);
        }
    }

    /** Reuse one statement for all resources in the same write transaction. */
    public static @NotNull PreparedStatement prepareAdmission(@NotNull Connection db) throws SQLException {
        return db.prepareStatement(
            """
                SELECT r.id
                FROM history_resources r
                WHERE r.item_key = ? AND (
                    ? OR EXISTS (SELECT 1 FROM history_stock s JOIN history_measurements m ON m.id = s.measurement_id
                                 WHERE m.grid_id = ? AND s.resource_id = r.id)
                      OR EXISTS (SELECT 1 FROM history_flow f JOIN history_measurements m ON m.id = f.measurement_id
                                 WHERE m.grid_id = ? AND f.resource_id = r.id)
                      OR EXISTS (SELECT 1 FROM resource_pins p WHERE p.owner = ? AND p.grid_id = ? AND p.resource_id = r.id)
                      OR (? AND EXISTS (SELECT 1 FROM standing_order_resources s JOIN standing_orders o ON o.order_key = s.order_key
                                        WHERE o.grid_id = ? AND s.resource_id = r.id))
                )
                """);
    }

    public static @Nullable Long admissibleResource(@NotNull PreparedStatement query, @NotNull String owner,
        long gridId, @NotNull StableKey item, boolean current, boolean includeOrders) throws SQLException {
        query.setString(1, item.toString());
        query.setBoolean(2, current);
        query.setLong(3, gridId);
        query.setLong(4, gridId);
        query.setString(5, owner);
        query.setLong(6, gridId);
        query.setBoolean(7, includeOrders);
        query.setLong(8, gridId);
        try (ResultSet rows = query.executeQuery()) {
            return rows.next() ? rows.getLong(1) : null;
        }
    }

    public static void removeUnreferenced(@NotNull Connection db, @NotNull Set<Long> resources) throws SQLException {
        try (PreparedStatement delete = db.prepareStatement("""
            DELETE FROM history_resources
            WHERE id = ?
                AND NOT EXISTS (
                    SELECT 1
                    FROM history_stock
                    WHERE resource_id = ?
                )
                AND NOT EXISTS (
                    SELECT 1
                    FROM history_flow
                    WHERE resource_id = ?
                )
                AND NOT EXISTS (SELECT 1 FROM resource_pins WHERE resource_id = ?)
                AND NOT EXISTS (SELECT 1 FROM standing_order_resources WHERE resource_id = ?)
                AND NOT EXISTS (SELECT 1 FROM crafting_resources WHERE resource_id = ?)
            """)) {
            for (Long resourceId : resources) {
                delete.setLong(1, resourceId);
                delete.setLong(2, resourceId);
                delete.setLong(3, resourceId);
                delete.setLong(4, resourceId);
                delete.setLong(5, resourceId);
                delete.setLong(6, resourceId);
                delete.addBatch();
            }
            if (!resources.isEmpty()) delete.executeBatch();
        }
    }
}
