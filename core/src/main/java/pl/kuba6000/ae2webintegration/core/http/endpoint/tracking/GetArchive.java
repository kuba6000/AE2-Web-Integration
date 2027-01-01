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

    private static final int MAX_ACTIVITY_LENGTH = 20;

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
    int limit = TrackingPage.DEFAULT_LIMIT;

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
        GridArchive.Cursor cursor;
        try {
            TrackingPage.validate(limit, search);
            if (key != null && after != null)
                throw new IllegalArgumentException("Unexpected cursor for a single network");
            cursor = decodeCursor(after);
        } catch (IllegalArgumentException invalid) {
            deny(ApiStatus.BAD_PARAM);
            return;
        }
        GridArchive archive = CoreEngine.getGridArchive();
        if (archive == null) {
            deny(ApiStatus.SERVER_STOPPING);
            return;
        }
        try {
            GridArchive.Page page = archive.list(key, cursor, search, limit);
            respondDetached(
                HTTP_OK,
                new Response(ApiStatus.OK, page.networks(), encodeCursor(page.nextAfter()), page.limits()));
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static @Nullable GridArchive.Cursor decodeCursor(@Nullable String token) {
        if (token == null) return null;
        int separator = token.indexOf('~');
        if (separator < 0 || separator > MAX_ACTIVITY_LENGTH)
            throw new IllegalArgumentException("Invalid archive cursor");
        Long activity = separator == 0 ? null : Long.valueOf(token.substring(0, separator));
        return new GridArchive.Cursor(activity, StableKey.parse(token.substring(separator + 1)));
    }

    private static @Nullable String encodeCursor(@Nullable GridArchive.Cursor cursor) {
        if (cursor == null) return null;
        String activity = cursor.activity() == null ? ""
            : cursor.activity()
                .toString();
        return activity + "~" + cursor.key();
    }
}
