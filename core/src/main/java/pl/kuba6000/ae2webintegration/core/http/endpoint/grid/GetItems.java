package pl.kuba6000.ae2webintegration.core.http.endpoint.grid;

import static java.net.HttpURLConnection.HTTP_OK;

import java.util.List;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

import pl.kuba6000.ae2webintegration.core.CoreEngine;
import pl.kuba6000.ae2webintegration.core.http.ApiStatus;
import pl.kuba6000.ae2webintegration.core.http.ErrorResponse;
import pl.kuba6000.ae2webintegration.core.http.IResponseBody;
import pl.kuba6000.ae2webintegration.core.http.contract.Endpoint;
import pl.kuba6000.ae2webintegration.core.http.contract.HttpMethod;
import pl.kuba6000.ae2webintegration.core.http.contract.QueryParam;
import pl.kuba6000.ae2webintegration.core.http.dto.StoredResource;
import pl.kuba6000.ae2webintegration.core.icons.IconMappings;
import pl.kuba6000.ae2webintegration.core.icons.IconPack;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;
import pl.kuba6000.ae2webintegration.core.live.LiveSnapshotRequest;
import pl.kuba6000.ae2webintegration.core.live.LiveView;
import pl.kuba6000.ae2webintegration.core.terminal.ItemCatalogue;
import pl.kuba6000.ae2webintegration.core.terminal.StorageTopic;
import pl.kuba6000.ae2webintegration.core.terminal.TerminalRegistry;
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
        if (!live || context.getExchange()
            .getRequestMethod()
            .equals("HEAD")) {
            StorageSnapshot active;
            try {
                active = CoreEngine.activeStorageSnapshot(grid);
            } catch (RuntimeException failedObservation) {
                // A failed live observation owns its retry timing. Do not enumerate again here.
                deny(ApiStatus.INTERNAL_ERROR);
                return;
            }
            listOnce(grid, active);
            return;
        }
        try {
            CoreEngine.prepareTerminal(grid);
        } catch (RuntimeException failedObservation) {
            deny(ApiStatus.INTERNAL_ERROR);
            return;
        }
        TerminalRegistry terminals = CoreEngine.getTerminalRegistry();
        IconPack pack = icons ? CoreEngine.getIconPack() : null;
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
                    StorageTopic.resources(bootstrap.rows(), bootstrap.descriptions(), bootstrap.unkeyed(), mappings),
                    mappings,
                    bootstrap.view(),
                    subscription,
                    bootstrap.recent()));
        }
    }

    private void listOnce(IAEGrid grid, @Nullable StorageSnapshot active) {
        IconPack pack = icons ? CoreEngine.getIconPack() : null;
        IconMappings mappings = pack == null ? null : new IconMappings(pack);
        TerminalRegistry terminals = CoreEngine.getTerminalRegistry();
        ItemCatalogue catalogue = terminals == null ? null : terminals.catalogue(gridKey, grid);
        ItemCatalogue.Result result = ItemCatalogue
            .read(catalogue, grid, active, mappings, CoreEngine.recentActivity(gridKey));
        if (result == null) {
            deny(ApiStatus.INTERNAL_ERROR);
            return;
        }
        respondDetached(HTTP_OK, new Response(ApiStatus.OK, result.items(), mappings, null, null, result.recent()));
    }
}
