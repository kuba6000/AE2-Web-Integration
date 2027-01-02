package pl.kuba6000.ae2webintegration.core.http.endpoint.grid;

import static java.net.HttpURLConnection.HTTP_OK;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.ObjLongConsumer;

import org.apache.logging.log4j.LogManager;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

import pl.kuba6000.ae2webintegration.core.AE2Controller;
import pl.kuba6000.ae2webintegration.core.CoreEngine;
import pl.kuba6000.ae2webintegration.core.config.Config;
import pl.kuba6000.ae2webintegration.core.http.ApiStatus;
import pl.kuba6000.ae2webintegration.core.http.ErrorResponse;
import pl.kuba6000.ae2webintegration.core.http.IResponseBody;
import pl.kuba6000.ae2webintegration.core.http.contract.Endpoint;
import pl.kuba6000.ae2webintegration.core.http.contract.HttpMethod;
import pl.kuba6000.ae2webintegration.core.http.contract.QueryParam;
import pl.kuba6000.ae2webintegration.core.http.dto.StoredResource;
import pl.kuba6000.ae2webintegration.core.icons.IconMappings;
import pl.kuba6000.ae2webintegration.core.icons.IconPack;
import pl.kuba6000.ae2webintegration.core.identity.ItemIdentityRegistry;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGenericStack;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEKey;
import pl.kuba6000.ae2webintegration.core.interfaces.IStackList;
import pl.kuba6000.ae2webintegration.core.interfaces.service.IAECraftingGrid;
import pl.kuba6000.ae2webintegration.core.live.LiveSnapshotRequest;
import pl.kuba6000.ae2webintegration.core.live.LiveView;
import pl.kuba6000.ae2webintegration.core.terminal.StorageTopic;
import pl.kuba6000.ae2webintegration.core.terminal.TerminalRegistry;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceDescriptor;
import pl.kuba6000.ae2webintegration.core.tracking.storage.RecentResourceActivity;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageSnapshot;

/**
 * List resources.
 *
 * <p>
 * Returns stored and craftable resources once, without starting or extending live observation.
 * Set {@code live=true} to also receive a snapshot version
 * and a single-use subscription for {@code GET /api/grids/{gridKey}/items/events}.
 *
 * @pathParam gridKey Persistent network identifier.
 * @response 200 {@link Response} Successful response.
 * @response 400 {@link ErrorResponse} BAD_PARAM: invalid request parameters or body.
 * @response 401 {@link ErrorResponse} UNAUTHORIZED: authentication required. Includes WWW-Authenticate: Bearer.
 * @response 403 {@link ErrorResponse} NO_PERMISSIONS: access to this network denied.
 * @response 404 {@link ErrorResponse} GRID_NOT_FOUND: network not found.
 * @response 405 {@link ErrorResponse} METHOD_NOT_ALLOWED: unsupported method. Allow lists supported methods.
 * @response 413 {@link ErrorResponse} REQUEST_TOO_LARGE: the request body exceeds 8192 bytes.
 * @response 429 {@link ErrorResponse} TOO_MANY_REQUESTS: the unauthenticated request rate limit was exceeded.
 * @response 500 {@link ErrorResponse} INTERNAL_ERROR: unexpected server error.
 * @response 503 {@link ErrorResponse} SERVER_BUSY, SERVER_STOPPING or TIMEOUT: server unavailable or request timed out.
 * @responseExample 400 {"status":"BAD_PARAM","data":null}
 * @responseExample 401 {"status":"UNAUTHORIZED","data":null}
 * @responseExample 403 {"status":"NO_PERMISSIONS","data":null}
 * @responseExample 404 {"status":"GRID_NOT_FOUND","data":null}
 * @responseExample 405 {"status":"METHOD_NOT_ALLOWED","data":null}
 * @responseExample 413 {"status":"REQUEST_TOO_LARGE","data":null}
 * @responseExample 429 {"status":"TOO_MANY_REQUESTS","data":null}
 * @responseExample 500 {"status":"INTERNAL_ERROR","data":null}
 * @responseExample 503 {"status":"SERVER_BUSY","data":null}
 */
@Endpoint(method = HttpMethod.GET, path = "/api/grids/{gridKey}/items")
public final class GetItems extends LiveSnapshotRequest {

    /**
     * @param status       {@code OK} for a successful request
     * @param data         stored and craftable resources; empty when none are available
     * @param icons        icon atlas metadata; null when not requested or unavailable
     * @param view         snapshot version for live updates; null unless live was requested
     * @param subscription single-use stream token; null unless live was requested
     * @param recent       recent tracking summaries; null when unavailable
     * @example status OK
     */
    @Desugar
    public record Response(@NotNull ApiStatus status, @NotNull List<StoredResource> data, @Nullable IconMappings icons,
        @Nullable LiveView view, @Nullable String subscription, @Nullable RecentResourceActivity.Summary recent)
        implements IResponseBody {}

    /** Include resource icons and atlas metadata; defaults to false. */
    @QueryParam("icons")
    boolean icons;

    @Override
    protected void cancel(String token) {
        TerminalRegistry terminals = CoreEngine.getTerminalRegistry();
        if (terminals != null) terminals.cancel(token);
    }

    @Override
    protected void handle(IAEGrid grid) {
        if (replace != null && replace.length() != 36) {
            deny(ApiStatus.BAD_PARAM);
            return;
        }
        if (grid == null) {
            deny(ApiStatus.GRID_NOT_FOUND);
            return;
        }
        boolean subscribe = live && !context.getExchange()
            .getRequestMethod()
            .equals("HEAD");
        StorageSnapshot active = null;
        try {
            if (subscribe) CoreEngine.prepareTerminal(grid);
            else active = CoreEngine.activeStorageSnapshot(grid);
        } catch (RuntimeException failedObservation) {
            // A failed live observation owns its retry timing. Do not enumerate again here.
            deny(ApiStatus.INTERNAL_ERROR);
            return;
        }
        TerminalRegistry terminals = CoreEngine.getTerminalRegistry();
        IconPack pack = icons ? CoreEngine.getIconPack() : null;
        if (!subscribe) {
            listOnce(grid, active, terminals, pack == null ? null : new IconMappings(pack));
            return;
        }
        TerminalRegistry.Bootstrap bootstrap = terminals == null ? null
            : terminals.reserve(
                gridKey,
                context.getSession(),
                icons,
                pack == null ? null : pack.packId(),
                replace,
                System.currentTimeMillis());
        if (bootstrap == null) {
            deny(ApiStatus.SERVER_BUSY);
        } else {
            subscription = bootstrap.subscription();
            IconMappings mappings = pack == null ? null : new IconMappings(pack);
            respondDetached(
                HTTP_OK,
                new Response(
                    ApiStatus.OK,
                    StorageTopic.resources(bootstrap.rows(), bootstrap.descriptions(), mappings),
                    mappings,
                    bootstrap.view(),
                    subscription,
                    bootstrap.recent()));
        }
    }

    private void listOnce(IAEGrid grid, @Nullable StorageSnapshot active, @Nullable TerminalRegistry terminals,
        @Nullable IconMappings mappings) {
        if (active == null && terminals != null && terminals.backingOff(grid, gridKey)) {
            deny(ApiStatus.INTERNAL_ERROR);
            return;
        }
        ItemIdentityRegistry.Listing listing = AE2Controller.itemIdentities.beginListing(grid);
        List<StoredResource> items;
        if (active != null) {
            items = StorageTopic.resources(active.rows(), active.descriptions(), mappings);
            for (StableKey key : active.descriptions()
                .keySet()) listing.retain(key);
        } else {
            try {
                items = readItems(grid, listing, mappings);
            } catch (RuntimeException failure) {
                if (terminals == null) throw failure;
                terminals.readFailed(grid, gridKey);
                LogManager.getLogger("ae2webintegration")
                    .warn("Failed to read inventory", failure);
                deny(ApiStatus.INTERNAL_ERROR);
                return;
            }
        }
        excludeConflicts(items, listing);
        RecentResourceActivity.Summary recent = CoreEngine.recentActivity(gridKey);
        if (recent != null) recent = StorageTopic.visibleRecent(recent, listing.keys());
        listing.commit();
        if (terminals != null) terminals.readSucceeded(grid);
        respondDetached(HTTP_OK, new Response(ApiStatus.OK, items, mappings, null, null, recent));
    }

    /** A later native variant can invalidate a row already admitted during this traversal. */
    private static void excludeConflicts(List<StoredResource> items, ItemIdentityRegistry.Listing listing) {
        if (!AE2Controller.itemIdentities.hasAmbiguities()) return;
        items.removeIf(row -> {
            if (!AE2Controller.itemIdentities.isAmbiguous(row.itemKey)) return false;
            listing.exclude(row.itemKey);
            return true;
        });
    }

    private static List<StoredResource> readItems(IAEGrid grid, ItemIdentityRegistry.Listing listing,
        @Nullable IconMappings mappings) {
        List<StoredResource> items = new ArrayList<>();
        IStackList storage = grid.web$getStorageGrid()
            .web$getStorageSnapshot();
        IAECraftingGrid crafting = grid.web$getCraftingGrid();
        int limit = Config.INSTANCE.resourceTracking.maxResourcesPerGrid;
        Set<StableKey> visible = listing.keys();
        ObjLongConsumer<IAEKey> add = (key, amount) -> {
            int previousSize = visible.size();
            ResourceDescriptor description = listing.describe(key);
            if (description == null) return;
            StableKey item = description.requireItemKey();
            boolean craftable = crafting.web$isCurrentlyCraftable(key);
            if (amount == 0 && !craftable) {
                // A duplicate empty stack must not hide a row already included in the response.
                if (visible.size() > previousSize) listing.exclude(item);
                return;
            }
            if (visible.size() > limit) excludeConflicts(items, listing);
            if (visible.size() > limit) throw new IllegalStateException("Storage resource capacity reached");
            items.add(new StoredResource(description, amount, craftable, mappings));
        };
        // Legacy grids already include recipes in storage. Only index extra craftables.
        Set<IAEKey> missing = new LinkedHashSet<>(crafting.web$getCraftables(null));
        for (IAEGenericStack stack : storage.web$stacks()) {
            IAEKey key = stack.web$what();
            if (!missing.isEmpty()) missing.remove(key);
            add.accept(key, stack.web$amount());
        }
        for (IAEKey key : missing) add.accept(key, 0);
        return items;
    }
}
