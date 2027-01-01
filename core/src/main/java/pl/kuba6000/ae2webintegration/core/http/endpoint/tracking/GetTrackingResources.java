package pl.kuba6000.ae2webintegration.core.http.endpoint.tracking;

import static java.net.HttpURLConnection.HTTP_OK;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

import pl.kuba6000.ae2webintegration.core.CoreEngine;
import pl.kuba6000.ae2webintegration.core.api.AddonType;
import pl.kuba6000.ae2webintegration.core.api.ResourceType;
import pl.kuba6000.ae2webintegration.core.http.ApiStatus;
import pl.kuba6000.ae2webintegration.core.http.ErrorResponse;
import pl.kuba6000.ae2webintegration.core.http.IResponseBody;
import pl.kuba6000.ae2webintegration.core.http.contract.Endpoint;
import pl.kuba6000.ae2webintegration.core.http.contract.HttpMethod;
import pl.kuba6000.ae2webintegration.core.http.contract.QueryParam;
import pl.kuba6000.ae2webintegration.core.http.dto.ResourceDescription;
import pl.kuba6000.ae2webintegration.core.icons.IconMappings;
import pl.kuba6000.ae2webintegration.core.icons.IconPack;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceDescriptor;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.Activity;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.ResourceFilter;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.ResourceSort;
import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore.Stock;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageTrackingService;

/**
 * Lists resources with retained storage history for this network.
 *
 * @pathParam gridKey Persistent network identifier.
 * @response 200 {@link Response} Retained resources page.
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
@Endpoint(method = HttpMethod.GET, path = "/api/grids/{gridKey}/tracking/resources")
public final class GetTrackingResources extends HistoryRequest {

    /** Page size, from 1 to 100. */
    @QueryParam("limit")
    int limit = TrackingPage.DEFAULT_LIMIT;

    /** Exclusive cursor returned by the previous page. */
    @QueryParam("after")
    String after;

    /** ASCII case-insensitive display name or registry identifier substring. */
    @QueryParam("search")
    String search;

    /**
     * Resource type (ITEM, FLUID or OTHER); omit for all types. Required for unit-based
     * STOCK/STOCK_GAIN/STOCK_LOSS/INPUT/OUTPUT/NET_GAIN/NET_LOSS rankings.
     */
    @QueryParam("type")
    String type;

    /** Exact, case-sensitive addon type ID from addonTypes. Requires type=OTHER. Omit for all matching types. */
    @QueryParam("addonType")
    String addonType;

    /**
     * NAME (default), NAME_DESC, RECENT, STOCK, STOCK_GAIN, STOCK_LOSS, INPUT, OUTPUT, NET_GAIN, NET_LOSS,
     * OPERATIONS, INSERTS or EXTRACTS. STOCK_GAIN and STOCK_LOSS order by final minus initial stock, highest
     * or lowest first respectively. Unknown changes always come last. Stock rankings require a grid-wide query.
     * NET_GAIN ranks input minus output highest first, NET_LOSS lowest first. OPERATIONS ranks inserts plus
     * extracts highest first. Resources without recorded activity follow measured values in activity rankings.
     */
    @QueryParam("sort")
    String sort = "NAME";

    /** Activity window duration: 15, 60 (default) or 1440 minutes. */
    @QueryParam("minutes")
    int minutes = TrackingPage.HOUR;

    /** Inclusive upper observation bound in Unix epoch milliseconds. Defaults to now; reuse windowEnd when paging. */
    @QueryParam("until")
    long until = System.currentTimeMillis();

    /** Optional initiating device ID. Restricts activity to that device in the window and omits network stock. */
    @QueryParam("deviceId")
    String deviceId;

    /** Include resource icons and atlas metadata; defaults to false. */
    @QueryParam("icons")
    boolean icons;

    /** Catalog descriptor, including its last known base variant. */
    public static final class Resource extends ResourceDescription {

        /** Last known base variant, if retained. */
        public final @Nullable StableKey baseKey;

        Resource(ResourceDescriptor descriptor, @Nullable IconMappings mappings) {
            super(descriptor, mappings);
            baseKey = descriptor.baseKey();
        }
    }

    /**
     * @param status         request status
     * @param data           retained resource descriptions
     * @param addonTypes     Native types in the retained network or device results before search, type filtering and
     *                       paging
     * @param nextAfter      exclusive cursor for the next page, or null
     * @param lastObservedAt last stock or flow observation for each resource, in Unix epoch milliseconds
     * @param activity       recorded totals by key, including whole flow intervals ending inside the window (exclusive
     *                       start,
     *                       inclusive end). Absent for resources with no recorded transfers. Dividing by minutes gives
     *                       a rate over wall time,
     *                       including gaps, not an estimate of unobserved traffic
     * @param stock          latest retained stock by key at or before windowEnd. For STOCK_GAIN and STOCK_LOSS,
     *                       change is the signed quantity change in this window, or null if unknown
     * @param windowEnd      inclusive upper bound used for this page, in Unix epoch milliseconds
     * @param icons          optional atlas metadata
     * @example status OK
     */
    @Desugar
    public record Response(@NotNull ApiStatus status, @NotNull List<Resource> data, @Nullable String nextAfter,
        @NotNull Map<String, Long> lastObservedAt, @NotNull Map<String, Activity> activity,
        @NotNull Map<String, Stock> stock, long windowEnd, @Nullable IconMappings icons,
        @NotNull List<AddonType> addonTypes) implements IResponseBody {}

    private ResourceFilter filter() {
        long from = TrackingPage.windowStart(limit, search, minutes, until);
        ResourceType category = type == null ? null : ResourceType.valueOf(type);
        if (addonType != null && (category != ResourceType.OTHER || !AddonType.validId(addonType)))
            throw new IllegalArgumentException("Invalid addon type");
        ResourceSort order = ResourceSort.valueOf(sort);
        if (category == null && order.requiresType())
            throw new IllegalArgumentException("Quantity ranking requires a type");
        if (deviceId != null && (order == ResourceSort.STOCK || order.ranksStockChange()))
            throw new IllegalArgumentException("Device stock unavailable");
        return new ResourceFilter(search, category, order, from, until, TrackingPage.positiveId(deviceId), addonType);
    }

    @Override
    public void handle() {
        Long cursor;
        ResourceFilter filter;
        try {
            cursor = TrackingPage.positiveId(after);
            filter = filter();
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
            IStorageHistoryStore.ResourcePage page = service.resources(gridKey, cursor, filter, limit);
            IconPack pack = icons ? CoreEngine.getIconPack() : null;
            IconMappings mappings = pack == null ? null : new IconMappings(pack);
            List<Resource> entries = new ArrayList<>(
                page.entries()
                    .size());
            for (ResourceDescriptor resource : page.entries()) entries.add(new Resource(resource, mappings));
            respondDetached(
                HTTP_OK,
                new Response(
                    ApiStatus.OK,
                    entries,
                    page.nextAfter() == null ? null : Long.toString(page.nextAfter()),
                    page.lastObservedAt(),
                    page.activity(),
                    page.stock(),
                    until,
                    mappings,
                    page.addonTypes()));
        } catch (IStorageHistoryStore.StaleCursorException stale) {
            deny(ApiStatus.STALE_CURSOR);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
