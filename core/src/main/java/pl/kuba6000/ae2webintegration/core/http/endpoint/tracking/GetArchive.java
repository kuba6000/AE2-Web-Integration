package pl.kuba6000.ae2webintegration.core.http.endpoint.tracking;

import static java.net.HttpURLConnection.HTTP_OK;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

import pl.kuba6000.ae2webintegration.core.CoreEngine;
import pl.kuba6000.ae2webintegration.core.ae2request.async.IAsyncRequest;
import pl.kuba6000.ae2webintegration.core.http.ApiStatus;
import pl.kuba6000.ae2webintegration.core.http.ErrorResponse;
import pl.kuba6000.ae2webintegration.core.http.IResponseBody;
import pl.kuba6000.ae2webintegration.core.http.contract.Endpoint;
import pl.kuba6000.ae2webintegration.core.http.contract.HttpMethod;
import pl.kuba6000.ae2webintegration.core.http.contract.QueryParam;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.persistence.GridArchive;

/**
 * Browse all persisted networks, including offline and deleted networks, newest activity first.
 * Activity is the latest saved measurement or finished job. Ties use ascending network key, missing times sort last.
 * Requires administrator or trusted localhost access.
 *
 * @response 200 {@link Response} Persisted networks and history limits.
 * @response 400 {@link ErrorResponse} BAD_PARAM: invalid request parameters.
 * @response 401 {@link ErrorResponse} UNAUTHORIZED: authentication required.
 * @response 403 {@link ErrorResponse} NO_PERMISSIONS: administrator required.
 * @response 405 {@link ErrorResponse} METHOD_NOT_ALLOWED: unsupported method.
 * @response 413 {@link ErrorResponse} REQUEST_TOO_LARGE: request body exceeds the limit.
 * @response 429 {@link ErrorResponse} TOO_MANY_REQUESTS: request rate limit exceeded.
 * @response 500 {@link ErrorResponse} INTERNAL_ERROR: unexpected server error.
 * @response 503 {@link ErrorResponse} SERVER_STOPPING: history unavailable.
 * @responseExample 400 {"status":"BAD_PARAM","data":null}
 * @responseExample 401 {"status":"UNAUTHORIZED","data":null}
 * @responseExample 403 {"status":"NO_PERMISSIONS","data":null}
 * @responseExample 405 {"status":"METHOD_NOT_ALLOWED","data":null}
 * @responseExample 413 {"status":"REQUEST_TOO_LARGE","data":null}
 * @responseExample 429 {"status":"TOO_MANY_REQUESTS","data":null}
 * @responseExample 500 {"status":"INTERNAL_ERROR","data":null}
 * @responseExample 503 {"status":"SERVER_STOPPING","data":null}
 */
@Endpoint(method = HttpMethod.GET, path = "/api/admin/archive")
public final class GetArchive extends IAsyncRequest {

    /** Exact network key. Omit after when requesting a single network. */
    @QueryParam("key")
    @Nullable
    StableKey key;

    /** Opaque, exclusive activity and network cursor returned by the previous page. */
    @QueryParam("after")
    @Nullable
    String after;

    /** Network name, key, retained resource name or registry identifier substring, up to 256 characters. */
    @QueryParam("search")
    String search = "";

    /** Page size from 1 to 100. Defaults to 50. */
    @QueryParam("limit")
    int limit = 50;

    /**
     * @param status    request status
     * @param data      matching persisted networks
     * @param nextAfter exclusive cursor for the next page, or null
     * @param limits    configured history limits per network
     * @example status OK
     */
    @Desugar
    public record Response(@NotNull ApiStatus status, @NotNull List<GridArchive.Network> data,
        @Nullable String nextAfter, @NotNull GridArchive.Limits limits) implements IResponseBody {}

    @Override
    public void handle() {
        if (!context.isAdmin()) {
            deny(ApiStatus.NO_PERMISSIONS);
            return;
        }
        if (limit < 1 || limit > 100 || search.length() > 256 || key != null && after != null) {
            deny(ApiStatus.BAD_PARAM);
            return;
        }
        GridArchive.Cursor cursor = null;
        if (after != null) {
            int separator = after.indexOf('~');
            if (separator < 0 || separator > 20) {
                deny(ApiStatus.BAD_PARAM);
                return;
            }
            try {
                Long activity = separator == 0 ? null : Long.valueOf(after.substring(0, separator));
                cursor = new GridArchive.Cursor(activity, StableKey.parse(after.substring(separator + 1)));
            } catch (IllegalArgumentException invalid) {
                deny(ApiStatus.BAD_PARAM);
                return;
            }
        }
        GridArchive archive = CoreEngine.getGridArchive();
        if (archive == null) {
            deny(ApiStatus.SERVER_STOPPING);
            return;
        }
        try {
            GridArchive.Page page = archive.list(key, cursor, search, limit);
            GridArchive.Cursor next = page.nextAfter();
            String token = next == null ? null
                : (next.activity() == null ? ""
                    : next.activity()
                        .toString())
                    + "~"
                    + next.key();
            respondDetached(HTTP_OK, new Response(ApiStatus.OK, page.networks(), token, page.limits()));
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
