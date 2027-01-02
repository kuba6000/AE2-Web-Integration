package pl.kuba6000.ae2webintegration.core.http.endpoint.grid;

import static java.net.HttpURLConnection.HTTP_OK;

import java.util.ArrayList;
import java.util.List;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

import pl.kuba6000.ae2webintegration.core.CoreEngine;
import pl.kuba6000.ae2webintegration.core.ae2request.sync.ISyncedRequest;
import pl.kuba6000.ae2webintegration.core.grid.NetworkStatus;
import pl.kuba6000.ae2webintegration.core.http.ApiStatus;
import pl.kuba6000.ae2webintegration.core.http.ErrorResponse;
import pl.kuba6000.ae2webintegration.core.http.IResponseBody;
import pl.kuba6000.ae2webintegration.core.http.contract.Endpoint;
import pl.kuba6000.ae2webintegration.core.http.contract.HttpMethod;
import pl.kuba6000.ae2webintegration.core.http.contract.QueryParam;
import pl.kuba6000.ae2webintegration.core.http.dto.ResourceDescription;
import pl.kuba6000.ae2webintegration.core.icons.IconMappings;
import pl.kuba6000.ae2webintegration.core.icons.IconPack;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;

/**
 * Read network status.
 *
 * <p>
 * Returns a single Network Tool snapshot. Booting networks are unavailable.
 *
 * @pathParam gridKey Persistent network identifier.
 * @response 200 {@link Response} Successful response.
 * @response 400 {@link ErrorResponse} BAD_PARAM: invalid request parameters or body.
 * @response 401 {@link ErrorResponse} UNAUTHORIZED: authentication required. Includes WWW-Authenticate: Bearer.
 * @response 403 {@link ErrorResponse} NO_PERMISSIONS: access to this network denied.
 * @response 404 {@link ErrorResponse} GRID_NOT_FOUND: network not found or unavailable.
 * @response 405 {@link ErrorResponse} METHOD_NOT_ALLOWED: unsupported method. Allow lists supported methods.
 * @response 413 {@link ErrorResponse} REQUEST_TOO_LARGE: the request body exceeds 8192 bytes.
 * @response 429 {@link ErrorResponse} TOO_MANY_REQUESTS: the unauthenticated request rate limit was exceeded.
 * @response 500 {@link ErrorResponse} INTERNAL_ERROR: unexpected server error.
 * @response 503 {@link ErrorResponse} SERVER_BUSY, SERVER_STOPPING or TIMEOUT: server unavailable or request timed out.
 * @responseExample 200
 *                  {"status":"OK","data":{"nodeCount":5,"channelsEnabled":true,"truncated":false,
 *                  "infiniteEnergy":false,"storedEnergy":1250,"maxEnergy":2000,"averageInput":3.5,
 *                  "averageUsage":3.25,"channelsUsed":2,"machines":[{"resource":{"resourceType":"ITEM","addonType":null,
 *                  "registryNamespace":"ae2","registryPath":"drive","componentCount":0,"damage":0,
 *                  "displayName":"ME Drive","itemKey":"AAAAAAAAAAAAAAAAAAAAAA","icon":null},"count":2,"idlePower":1,
 *                  "missingChannel":false}]},"icons":null}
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
@Endpoint(method = HttpMethod.GET, path = "/api/grids/{gridKey}/network-status")
public final class GetNetworkStatus extends ISyncedRequest {

    /** Include machine icons and atlas metadata; defaults to false. */
    @QueryParam("icons")
    boolean icons;

    /**
     * @param status {@code OK} for a successful request
     * @param data   current measurements for the selected network
     * @param icons  atlas metadata, null when not requested or unavailable
     * @example status OK
     */
    @Desugar
    public record Response(@NotNull ApiStatus status, @NotNull Snapshot data, @Nullable IconMappings icons)
        implements IResponseBody {}

    /**
     * @param nodeCount       all grid nodes, including those with no machine representation
     * @param channelsEnabled whether this network enforces channel limits
     * @param truncated       true when the machine list or its totals are partial (scan limited to 16,384 nodes and
     *                        1,024 groups)
     * @param infiniteEnergy  true when the network explicitly reports an infinite energy store
     * @param storedEnergy    stored AE, null if unavailable, infinite or above the node scan limit
     * @param maxEnergy       storage capacity in AE, null if unavailable or infinite
     * @param averageInput    average energy received in AE/t, null if unavailable
     * @param averageUsage    average energy consumed in AE/t, null if unavailable
     * @param channelsUsed    allocated channels, null when disabled or unavailable; capacity depends on topology
     * @param machines        machines with a stable display item key, grouped by variant and channel status
     */
    @Desugar
    public record Snapshot(int nodeCount, boolean channelsEnabled, boolean truncated, boolean infiniteEnergy,
        @Nullable Double storedEnergy, @Nullable Double maxEnergy, @Nullable Double averageInput,
        @Nullable Double averageUsage, @Nullable Integer channelsUsed, @NotNull List<Machine> machines) {}

    /**
     * @param resource       machine display item
     * @param count          number of visible nodes in this group
     * @param idlePower      combined idle consumption in AE/t, null if unavailable
     * @param missingChannel true when these nodes lack a required channel, null if disabled or unknown
     */
    @Desugar
    public record Machine(@NotNull ResourceDescription resource, int count, @Nullable Double idlePower,
        @Nullable Boolean missingChannel) {}

    @Override
    protected void handle(IAEGrid grid) {
        if (grid == null) {
            deny(ApiStatus.GRID_NOT_FOUND);
            return;
        }
        NetworkStatus status = grid.web$getNetworkStatus();
        IconPack pack = icons ? CoreEngine.getIconPack() : null;
        IconMappings mappings = pack == null ? null : new IconMappings(pack);
        List<Machine> machines = new ArrayList<>(
            status.machines()
                .size());
        for (NetworkStatus.Machine machine : status.machines()) {
            machines.add(
                new Machine(
                    new ResourceDescription(machine.resource(), mappings),
                    machine.count(),
                    machine.idlePower(),
                    machine.missingChannel()));
        }
        Snapshot data = new Snapshot(
            status.nodeCount(),
            status.channelsEnabled(),
            status.truncated(),
            status.infiniteEnergy(),
            status.storedEnergy(),
            status.maxEnergy(),
            status.averageInput(),
            status.averageUsage(),
            status.channelsUsed(),
            machines);
        respondDetached(HTTP_OK, new Response(ApiStatus.OK, data, mappings));
    }
}
