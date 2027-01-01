package pl.kuba6000.ae2webintegration.core.http.endpoint.server;

import static java.net.HttpURLConnection.HTTP_OK;

import java.io.IOException;
import java.io.UncheckedIOException;

import org.jetbrains.annotations.NotNull;

import com.github.bsideup.jabel.Desugar;

import pl.kuba6000.ae2webintegration.core.CoreEngine;
import pl.kuba6000.ae2webintegration.core.ae2request.async.IAsyncRequest;
import pl.kuba6000.ae2webintegration.core.http.ApiStatus;
import pl.kuba6000.ae2webintegration.core.http.ErrorResponse;
import pl.kuba6000.ae2webintegration.core.http.IResponseBody;
import pl.kuba6000.ae2webintegration.core.http.contract.Endpoint;
import pl.kuba6000.ae2webintegration.core.http.contract.HttpMethod;
import pl.kuba6000.ae2webintegration.core.persistence.DatabaseStatistics;

/**
 * Read database and table statistics for the active world. Requires administrator or trusted localhost access.
 * This scans stored data. Request it explicitly when inspecting the database.
 *
 * @response 200 {@link Response} Database statistics. Table allocations are null without SQLite dbstat.
 * @response 400 {@link ErrorResponse} BAD_PARAM: unexpected request body.
 * @response 401 {@link ErrorResponse} UNAUTHORIZED: authentication required.
 * @response 403 {@link ErrorResponse} NO_PERMISSIONS: administrator required.
 * @response 405 {@link ErrorResponse} METHOD_NOT_ALLOWED: unsupported method.
 * @response 413 {@link ErrorResponse} REQUEST_TOO_LARGE: request body exceeds the limit.
 * @response 429 {@link ErrorResponse} TOO_MANY_REQUESTS: request rate limit exceeded.
 * @response 500 {@link ErrorResponse} INTERNAL_ERROR: database read failed.
 * @response 503 {@link ErrorResponse} SERVER_STOPPING: world unavailable.
 */
@Endpoint(method = HttpMethod.GET, path = "/api/admin/database")
public final class GetDatabase extends IAsyncRequest {

    @Desugar
    public record Response(@NotNull ApiStatus status, @NotNull DatabaseStatistics data) implements IResponseBody {}

    @Override
    public void handle() {
        if (!context.isAdmin()) {
            deny(ApiStatus.NO_PERMISSIONS);
            return;
        }
        try {
            DatabaseStatistics statistics = CoreEngine.readDatabaseStatistics();
            if (statistics == null || !context.isLifecycleUnchanged()) {
                deny(ApiStatus.SERVER_STOPPING);
                return;
            }
            respondDetached(HTTP_OK, new Response(ApiStatus.OK, statistics));
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
