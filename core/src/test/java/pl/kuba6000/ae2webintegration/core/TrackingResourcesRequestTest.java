package pl.kuba6000.ae2webintegration.core;

import static org.junit.jupiter.api.Assertions.*;
import static pl.kuba6000.ae2webintegration.core.CoreEngine.GRID_IDENTITIES;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import pl.kuba6000.ae2webintegration.core.ae2request.async.IAsyncRequest;
import pl.kuba6000.ae2webintegration.core.api.AddonType;
import pl.kuba6000.ae2webintegration.core.api.ResourceType;
import pl.kuba6000.ae2webintegration.core.grid.GridPersistentData;
import pl.kuba6000.ae2webintegration.core.http.endpoint.grid.GetGridSettings;
import pl.kuba6000.ae2webintegration.core.http.endpoint.server.GetDatabase;
import pl.kuba6000.ae2webintegration.core.http.endpoint.tracking.GetArchive;
import pl.kuba6000.ae2webintegration.core.http.endpoint.tracking.GetResourceHistory;
import pl.kuba6000.ae2webintegration.core.http.endpoint.tracking.GetTracking;
import pl.kuba6000.ae2webintegration.core.http.endpoint.tracking.GetTrackingDevices;
import pl.kuba6000.ae2webintegration.core.http.endpoint.tracking.GetTrackingHistory;
import pl.kuba6000.ae2webintegration.core.http.endpoint.tracking.GetTrackingResources;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceDescriptor;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageObservation;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageTrackingService;

class TrackingResourcesRequestTest extends GridTestScope {

    @Tag(CompatibilityTags.SQLITE)
    @Test
    void archiveReadsPersistedNetworksOnlyAndKeepsLiveChecksSeparate() throws Exception {
        try (CraftingHistoryWorld ignored = new CraftingHistoryWorld(gridSave)) {
            TestGridFixtures.TestGrid removed = TestGridFixtures.grid(41, 42);
            StableKey grid = GRID_IDENTITIES.getKey(removed);
            assertNotNull(grid);
            WebPrincipal member = TestGridFixtures.principal(42);
            WebPrincipal admin = WebPrincipal.admin();
            assertEquals(
                "NO_PERMISSIONS",
                request(member, grid, "&archive=true").get("status")
                    .getAsString());
            assertEquals(
                "NO_PERMISSIONS",
                read(new GetArchive(), member, "").get("status")
                    .getAsString());
            GridPersistentData data = GRID_IDENTITIES.getPersistentData(grid);
            assertNotNull(data);
            data.getSettings()
                .setName("Factory");
            removed.web$getControllers()
                .forEach(GRID_IDENTITIES::controllerRemoved);
            StableKey other = GRID_IDENTITIES.getKey(TestGridFixtures.grid(43));
            assertNotNull(other);
            GRID_IDENTITIES.saveIfDirty();
            String query = "grid=" + grid + "&archive=true";
            assertEquals(
                "GRID_NOT_FOUND",
                request(admin, grid, "").get("status")
                    .getAsString());
            assertEquals(
                "GRID_NOT_FOUND",
                read(new GetGridSettings(), admin, query).get("status")
                    .getAsString());
            assertEquals(
                "GRID_NOT_FOUND",
                request(admin, StableKey.random(), "&archive=true").get("status")
                    .getAsString());
            for (IAsyncRequest endpoint : Arrays.<IAsyncRequest>asList(
                new GetTrackingResources(),
                new GetTrackingDevices(),
                new GetTrackingHistory(),
                new GetResourceHistory()))
                assertEquals(
                    "OK",
                    read(endpoint, WebPrincipal.localhost(), query).get("status")
                        .getAsString());
            assertEquals(
                "TRACKING_NOT_FOUND",
                read(new GetTracking(), admin, query + "&id=1").get("status")
                    .getAsString());
            for (String invalid : Arrays.asList(
                "limit=101",
                "limit=0",
                "after=bad",
                "after=abc~" + other,
                "after=100~bad",
                "after=123456789012345678901~" + other,
                "key=bad",
                "key=" + grid + "&after=~" + other,
                "search=" + String.join("", Collections.nCopies(257, "x"))))
                assertEquals(
                    "BAD_PARAM",
                    read(new GetArchive(), admin, invalid).get("status")
                        .getAsString());
            JsonObject first = read(new GetArchive(), admin, "limit=1");
            assertEquals(
                1,
                first.getAsJsonArray("data")
                    .size());
            JsonObject next = read(
                new GetArchive(),
                admin,
                "limit=1&after=" + first.get("nextAfter")
                    .getAsString());
            assertTrue(
                next.get("nextAfter")
                    .isJsonNull());
            assertNotEquals(first.get("data"), next.get("data"));
            JsonObject row = read(new GetArchive(), WebPrincipal.localhost(), "search=FaCt").getAsJsonArray("data")
                .get(0)
                .getAsJsonObject();
            assertEquals(
                grid.toString(),
                row.get("key")
                    .getAsString());
            assertFalse(
                row.get("resourceMatch")
                    .getAsBoolean());
            assertTrue(
                row.get("firstObserved")
                    .isJsonNull());
            assertTrue(
                row.get("lastObserved")
                    .isJsonNull());
            assertEquals(
                other.toString(),
                read(new GetArchive(), admin, "key=" + other).getAsJsonArray("data")
                    .get(0)
                    .getAsJsonObject()
                    .get("key")
                    .getAsString());
        }
    }

    @Tag(CompatibilityTags.SQLITE)
    @Test
    void databaseStatisticsAreAdminOnlyAndDoNotNeedLiveNetworks() {
        try (CraftingHistoryWorld ignored = new CraftingHistoryWorld(gridSave)) {
            assertEquals(
                "NO_PERMISSIONS",
                read(new GetDatabase(), TestGridFixtures.principal(42), "").get("status")
                    .getAsString());
            JsonObject response = read(new GetDatabase(), WebPrincipal.admin(), "");
            assertEquals(
                "OK",
                response.get("status")
                    .getAsString());
            JsonObject data = response.getAsJsonObject("data");
            assertEquals(
                "ae2webintegration/grids.sqlite",
                data.get("path")
                    .getAsString());
            assertTrue(
                data.get("databaseBytes")
                    .getAsLong() > 0);
            assertTrue(
                data.get("freeBytes")
                    .getAsLong() >= 0);
            assertTrue(
                data.get("walBytes")
                    .getAsLong() >= 0);
            assertTrue(
                data.get("schemaVersion")
                    .getAsInt() > 0);
            assertFalse(
                data.get("sqliteVersion")
                    .getAsString()
                    .isEmpty());
            assertTrue(
                data.getAsJsonArray("tables")
                    .size() > 0);
        }
    }

    private static JsonObject read(IAsyncRequest endpoint, WebPrincipal user, String query) {
        endpoint.handle(TestGridFixtures.context(user, query));
        return new JsonParser().parse(endpoint.getJSON())
            .getAsJsonObject();
    }

    @Tag(CompatibilityTags.SQLITE)
    @Test
    void explorerSortsAndEmptyDeviceTotalsRespectResourceUnits() {
        try (CraftingHistoryWorld ignored = new CraftingHistoryWorld(gridSave)) {
            TestGridFixtures.TestGrid liveGrid = TestGridFixtures.grid(41, 42);
            StableKey grid = GRID_IDENTITIES.getKey(liveGrid);
            WebPrincipal user = TestGridFixtures.principal(42);
            assertNotNull(grid);
            JsonObject all = devices(user, grid, "").getAsJsonObject("unattributed");
            assertNotNull(all);
            assertTrue(
                all.get("input")
                    .isJsonNull());
            assertTrue(
                all.get("output")
                    .isJsonNull());
            JsonObject response = devices(user, grid, "&itemKey=" + StableKey.random());
            assertEquals(
                "OK",
                response.get("status")
                    .getAsString());
            assertFalse(
                response.get("hasDeviceHistory")
                    .getAsBoolean());
            JsonObject scoped = response.getAsJsonObject("unattributed");
            for (String field : Arrays.asList("inputOperations", "outputOperations")) {
                assertEquals(new JsonPrimitive("0"), all.get(field));
                assertEquals(all.get(field), scoped.get(field));
            }
            assertEquals(new JsonPrimitive("0"), scoped.get("input"));
            assertEquals(new JsonPrimitive("0"), scoped.get("output"));
            for (String sort : Arrays.asList("NET_GAIN", "NET_LOSS", "STOCK_GAIN", "STOCK_LOSS")) {
                assertEquals(
                    "BAD_PARAM",
                    request(user, grid, "&sort=" + sort).get("status")
                        .getAsString());
                assertEquals(
                    "OK",
                    request(user, grid, "&type=ITEM&sort=" + sort).get("status")
                        .getAsString());
                if (sort.startsWith("STOCK")) assertEquals(
                    "BAD_PARAM",
                    request(user, grid, "&type=ITEM&deviceId=1&sort=" + sort).get("status")
                        .getAsString());
            }
            assertEquals(
                "OK",
                request(user, grid, "&sort=OPERATIONS").get("status")
                    .getAsString());
            // The registry holds only weak references. Keep the fixture online through the last request.
            assertSame(liveGrid, GRID_IDENTITIES.getGrid(grid));
        }
    }

    @Tag(CompatibilityTags.SQLITE)
    @Test
    void rejectsUnauthorizedRequestsInvalidFiltersAndStaleCursors() {
        try (CraftingHistoryWorld ignored = new CraftingHistoryWorld(gridSave)) {
            TestGridFixtures.TestGrid grid = TestGridFixtures.grid(41, 42);
            StableKey gridKey = GRID_IDENTITIES.getKey(grid);
            assertNotNull(gridKey);
            WebPrincipal user = TestGridFixtures.principal(42);
            WebPrincipal stranger = TestGridFixtures.principal(43);
            assertEquals(
                "NO_PERMISSIONS",
                request(stranger, gridKey, "").get("status")
                    .getAsString());
            assertEquals(
                "NO_PERMISSIONS",
                devices(stranger, gridKey, "").get("status")
                    .getAsString());
            assertEquals(
                "STALE_CURSOR",
                request(user, gridKey, "&after=42").get("status")
                    .getAsString());
            assertEquals(
                "STALE_CURSOR",
                devices(user, gridKey, "&after=42").get("status")
                    .getAsString());
            for (String params : Arrays
                .asList("&after=-1", "&sort=INPUT", "&limit=0", "&minutes=5", "&until=-2", "&itemKey=oops"))
                assertEquals(
                    "BAD_PARAM",
                    devices(user, gridKey, params).get("status")
                        .getAsString(),
                    params);
            for (String params : Arrays.asList(
                "&after=01",
                "&limit=101",
                "&sort=INVALID",
                "&type=INVALID",
                "&type=ITEM&addonType=essentia",
                "&addonType=essentia",
                "&sort=STOCK",
                "&deviceId=0",
                "&deviceId=02",
                "&deviceId=1&type=ITEM&sort=STOCK"))
                assertEquals(
                    "BAD_PARAM",
                    request(user, gridKey, params).get("status")
                        .getAsString(),
                    params);
        }
    }

    @Tag(CompatibilityTags.SQLITE)
    @Test
    void archivedAddonDiscoveryAndFilteringUseTheLastCapturedType() throws Exception {
        try (CraftingHistoryWorld ignored = new CraftingHistoryWorld(gridSave)) {
            TestGridFixtures.TestGrid grid = TestGridFixtures.grid(41, 42);
            StableKey gridKey = GRID_IDENTITIES.getKey(grid);
            assertNotNull(gridKey);
            StorageTrackingService service = CoreEngine.getStorageTracking();
            assertNotNull(service);
            StableKey key = StableKey.random();
            AddonType type = new AddonType("mod:essentia", "Essentia");
            ResourceDescriptor aer = new ResourceDescriptor(
                null,
                null,
                0,
                0,
                "Aer",
                ResourceType.OTHER,
                key,
                null,
                type);
            service.open(gridKey, 1);
            assertTrue(
                service.submit(
                    gridKey,
                    1,
                    new StorageObservation(
                        System.currentTimeMillis(),
                        true,
                        true,
                        true,
                        Collections.singletonList(new StorageObservation.Row(key, 17, false)),
                        Collections.emptyList(),
                        Collections.singletonMap(key, aer)),
                    true,
                    false,
                    0));
            WebPrincipal admin = WebPrincipal.admin();
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (request(admin, gridKey, "").getAsJsonArray("data")
                .size() == 0 && System.nanoTime() < deadline) Thread.sleep(10);
            grid.web$getControllers()
                .forEach(GRID_IDENTITIES::controllerRemoved);
            GRID_IDENTITIES.saveIfDirty();
            String query = "&archive=true&type=OTHER&addonType=";
            JsonObject empty = request(admin, gridKey, query + "mod%3AEssentia");
            assertEquals(
                0,
                empty.getAsJsonArray("data")
                    .size());
            JsonObject discovered = empty.getAsJsonArray("addonTypes")
                .get(0)
                .getAsJsonObject();
            assertEquals(
                type.id(),
                discovered.get("id")
                    .getAsString());
            assertEquals(
                type.label(),
                discovered.get("label")
                    .getAsString());
            JsonObject row = request(admin, gridKey, query + "mod%3Aessentia").getAsJsonArray("data")
                .get(0)
                .getAsJsonObject();
            assertEquals(
                "OTHER",
                row.get("resourceType")
                    .getAsString());
            assertEquals(discovered, row.get("addonType"));
        }
    }

    @Tag(CompatibilityTags.SQLITE)
    @Test
    void authorizedPagingAndArchiveSearchSharePersistedHistory() throws Exception {
        try (CraftingHistoryWorld ignored = new CraftingHistoryWorld(gridSave)) {
            TestGridFixtures.TestGrid grid = TestGridFixtures.grid(41, 42);
            StableKey gridKey = GRID_IDENTITIES.getKey(grid);
            assertNotNull(gridKey);
            WebPrincipal user = TestGridFixtures.principal(42);
            assertEquals(
                0,
                devices(user, gridKey, "&minutes=15&search=bus&sort=EXTRACTS").getAsJsonArray("data")
                    .size());
            StorageTrackingService service = CoreEngine.getStorageTracking();
            assertNotNull(service);
            StableKey a = StableKey.random();
            StableKey b = StableKey.random();
            Map<StableKey, ResourceDescriptor> descriptions = new HashMap<>();
            descriptions.put(a, new ResourceDescriptor("test", "alpha", 0, 0, "Alpha", ResourceType.ITEM, a, null));
            descriptions.put(b, new ResourceDescriptor("test", "beta", 0, 0, "Beta", ResourceType.FLUID, b, null));
            long observedAt = System.currentTimeMillis();
            service.open(gridKey, 1);
            assertTrue(
                service.submit(
                    gridKey,
                    1,
                    new StorageObservation(
                        observedAt,
                        true,
                        true,
                        true,
                        Arrays.asList(new StorageObservation.Row(a, 1, false), new StorageObservation.Row(b, 2, false)),
                        Collections.emptyList(),
                        descriptions),
                    true,
                    false,
                    0));
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (request(user, gridKey, "").getAsJsonArray("data")
                .size() < 2 && System.nanoTime() < deadline) Thread.sleep(10);
            JsonObject archive = read(new GetArchive(), WebPrincipal.admin(), "search=TEST%3Aal");
            assertEquals(
                1,
                archive.getAsJsonArray("data")
                    .size());
            JsonObject match = archive.getAsJsonArray("data")
                .get(0)
                .getAsJsonObject();
            assertTrue(
                match.get("resourceMatch")
                    .getAsBoolean());
            assertEquals(
                gridKey.toString(),
                match.get("key")
                    .getAsString());
            assertEquals(
                observedAt,
                match.get("lastObserved")
                    .getAsLong());
            assertEquals(
                observedAt,
                match.get("firstObserved")
                    .getAsLong());
            assertTrue(
                match.get("rowCount")
                    .getAsLong() >= 2);
            assertEquals(
                0,
                read(new GetArchive(), WebPrincipal.admin(), "search=unmatched").getAsJsonArray("data")
                    .size());
            StableKey empty = GRID_IDENTITIES.getKey(TestGridFixtures.grid(51));
            assertNotNull(empty);
            GRID_IDENTITIES.saveIfDirty();
            JsonObject recent = read(new GetArchive(), WebPrincipal.admin(), "limit=1");
            String activityCursor = recent.get("nextAfter")
                .getAsString();
            assertEquals(observedAt + "~" + gridKey, activityCursor);
            JsonObject older = read(new GetArchive(), WebPrincipal.admin(), "limit=1&after=" + activityCursor);
            assertEquals(
                empty.toString(),
                older.getAsJsonArray("data")
                    .get(0)
                    .getAsJsonObject()
                    .get("key")
                    .getAsString());
            JsonObject filtered = request(user, gridKey, "&type=FLUID&sort=RECENT");
            assertEquals(
                1,
                filtered.getAsJsonArray("data")
                    .size());
            assertEquals(
                b.toString(),
                filtered.getAsJsonArray("data")
                    .get(0)
                    .getAsJsonObject()
                    .get("itemKey")
                    .getAsString());
            assertEquals(
                observedAt,
                filtered.getAsJsonObject("lastObservedAt")
                    .get(b.toString())
                    .getAsLong());
            JsonObject stock = request(
                user,
                gridKey,
                "&type=ITEM&sort=STOCK&minutes=15&until=" + (observedAt + 3600000)).getAsJsonObject("stock")
                .getAsJsonObject(a.toString());
            assertEquals(
                "1",
                stock.get("quantity")
                    .getAsString());
            assertEquals(
                observedAt,
                stock.get("observedAt")
                    .getAsLong());
            JsonObject oneSample = request(user, gridKey, "&type=ITEM&sort=STOCK_GAIN&minutes=15&until=" + observedAt)
                .getAsJsonObject("stock")
                .getAsJsonObject(a.toString());
            assertTrue(
                oneSample.get("change")
                    .isJsonNull(),
                "A lone closing sample has no measured change");
            JsonObject descending = request(user, gridKey, "&sort=NAME_DESC&limit=1");
            assertEquals(
                b.toString(),
                descending.getAsJsonArray("data")
                    .get(0)
                    .getAsJsonObject()
                    .get("itemKey")
                    .getAsString());
            JsonObject page = request(user, gridKey, "&limit=1");
            assertEquals(
                "OK",
                page.get("status")
                    .getAsString());
            assertEquals(
                1,
                page.getAsJsonArray("data")
                    .size());
            String cursor = page.get("nextAfter")
                .getAsString();
            JsonObject next = request(user, gridKey, "&limit=1&after=" + cursor);
            assertEquals(
                1,
                next.getAsJsonArray("data")
                    .size());
            assertNotEquals(
                page.getAsJsonArray("data")
                    .get(0)
                    .getAsJsonObject()
                    .get("itemKey"),
                next.getAsJsonArray("data")
                    .get(0)
                    .getAsJsonObject()
                    .get("itemKey"));
            assertTrue(
                !next.has("nextAfter") || next.get("nextAfter")
                    .isJsonNull());
        }
    }

    private static JsonObject devices(WebPrincipal user, StableKey grid, String params) {
        GetTrackingDevices request = new GetTrackingDevices();
        // The shared crafting fixture also copies itemKey into a JSON body, which GET rejects.
        request.handle(
            new AE2Controller.RequestContext(
                new TestGridFixtures.TestExchange("grid=" + grid + params),
                user,
                Collections.singletonMap("gridKey", grid.toString()),
                null));
        return new JsonParser().parse(request.getJSON())
            .getAsJsonObject();
    }

    private static JsonObject request(WebPrincipal user, StableKey grid, String params) {
        GetTrackingResources request = new GetTrackingResources();
        request.handle(TestGridFixtures.context(user, "grid=" + grid + params));
        return new JsonParser().parse(request.getJSON())
            .getAsJsonObject();
    }
}
