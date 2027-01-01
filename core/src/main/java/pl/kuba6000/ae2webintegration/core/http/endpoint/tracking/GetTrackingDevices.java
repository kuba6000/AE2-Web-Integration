package pl.kuba6000.ae2webintegration.core.http.endpoint.tracking;

import static java.net.HttpURLConnection.HTTP_OK;

import java.io.IOException;
import java.io.UncheckedIOException;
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
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageTrackingService;

/**
 * Ranks known initiating devices by recorded transfer operations on this network.
 *
 * @pathParam gridKey Persistent network identifier.
 * @response 200 {@link Response} Known initiators page.
 * @response 400 {@link ErrorResponse} BAD_PARAM: invalid request parameters.
 * @response 401 {@link ErrorResponse} UNAUTHORIZED: authentication required.
 * @response 403 {@link ErrorResponse} NO_PERMISSIONS: access to this network denied.
 * @response 404 {@link ErrorResponse} GRID_NOT_FOUND: network not found.
 * @response 405 {@link ErrorResponse} METHOD_NOT_ALLOWED: unsupported method.
 * @response 409 {@link ErrorResponse} STALE_CURSOR: the previous page cursor is no longer present. Restart from the
 *           first page.
 * @response 413 {@link ErrorResponse} REQUEST_TOO_LARGE: request body exceeds the limit.
 * @response 429 {@link ErrorResponse} TOO_MANY_REQUESTS: request rate limit exceeded.
 * @response 500 {@link ErrorResponse} INTERNAL_ERROR: unexpected server error.
 * @response 503 {@link ErrorResponse} SERVER_STOPPING: history unavailable.
 * @responseExample 400 {"status":"BAD_PARAM","data":null}
 * @responseExample 401 {"status":"UNAUTHORIZED","data":null}
 * @responseExample 403 {"status":"NO_PERMISSIONS","data":null}
 * @responseExample 404 {"status":"GRID_NOT_FOUND","data":null}
 * @responseExample 405 {"status":"METHOD_NOT_ALLOWED","data":null}
 * @responseExample 409 {"status":"STALE_CURSOR","data":null}
 * @responseExample 413 {"status":"REQUEST_TOO_LARGE","data":null}
 * @responseExample 429 {"status":"TOO_MANY_REQUESTS","data":null}
 * @responseExample 500 {"status":"INTERNAL_ERROR","data":null}
 * @responseExample 503 {"status":"SERVER_STOPPING","data":null}
 */
@Endpoint(method = HttpMethod.GET, path = "/api/grids/{gridKey}/tracking/devices")
public final class GetTrackingDevices extends HistoryRequest {

    /** Page size from 1 through 100. */
    @QueryParam("limit")
    int limit = TrackingPage.DEFAULT_LIMIT;

    /** Exclusive device cursor returned by the previous page. */
    @QueryParam("after")
    String after;

    /** Match a name, type, dimension, position or side. */
    @QueryParam("search")
    String search;

    /** Optional resource key. Quantities are returned only for a single resource. */
    @QueryParam("itemKey")
    @Nullable
    StableKey itemKey;

    /** OPERATIONS (default), INSERTS or EXTRACTS, highest first. */
    @QueryParam("sort")
    String sort = "OPERATIONS";

    /** Activity window of 15, 60 (default) or 1440 minutes. */
    @QueryParam("minutes")
    int minutes = TrackingPage.HOUR;

    /** Inclusive end in epoch milliseconds. Reuse windowEnd when paging. */
    @QueryParam("until")
    long until = System.currentTimeMillis();

    /**
     * @param status           request status
     * @param data             known initiators, which may account for only a subset of total network activity
     * @param nextAfter        exclusive cursor for the next page, or null
     * @param windowEnd        inclusive upper bound for the page in epoch milliseconds
     * @param unattributed     network totals minus all retained device activity before search and paging.
     *                         Quantities are present only with itemKey.
     * @param hasDeviceHistory whether this network has any saved device rows across all periods and resources
     * @example status OK
     */
    @Desugar
    public record Response(@NotNull ApiStatus status, @NotNull List<IStorageHistoryStore.DeviceActivity> data,
        @Nullable String nextAfter, long windowEnd, @NotNull IStorageHistoryStore.Unattributed unattributed,
        boolean hasDeviceHistory) implements IResponseBody {}

    @Override
    public void handle() {
        Long cursor;
        IStorageHistoryStore.DeviceFilter filter;
        try {
            cursor = TrackingPage.positiveId(after);
            long from = TrackingPage.windowStart(limit, search, minutes, until);
            filter = new IStorageHistoryStore.DeviceFilter(
                itemKey,
                search,
                IStorageHistoryStore.DeviceSort.valueOf(sort),
                from,
                until);
        } catch (IllegalArgumentException invalid) {
            deny(ApiStatus.BAD_PARAM);
            return;
        }
        StorageTrackingService service = CoreEngine.getStorageTracking();
        if (service == null) {
            deny(ApiStatus.SERVER_STOPPING);
            return;
        }
        try {
            IStorageHistoryStore.DevicePage page = service.devices(gridKey, cursor, filter, limit);
            respondDetached(
                HTTP_OK,
                new Response(
                    ApiStatus.OK,
                    page.entries(),
                    page.nextAfter() == null ? null : Long.toString(page.nextAfter()),
                    until,
                    page.unattributed(),
                    page.hasDeviceHistory()));
        } catch (IStorageHistoryStore.StaleCursorException stale) {
            deny(ApiStatus.STALE_CURSOR);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
