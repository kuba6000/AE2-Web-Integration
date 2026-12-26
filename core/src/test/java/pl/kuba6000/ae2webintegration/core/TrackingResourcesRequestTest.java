package pl.kuba6000.ae2webintegration.core;

import static org.junit.jupiter.api.Assertions.*;
import static pl.kuba6000.ae2webintegration.core.CoreEngine.GRID_IDENTITIES;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.kuba6000.ae2webintegration.core.api.ResourceType;
import pl.kuba6000.ae2webintegration.core.http.endpoint.tracking.GetTrackingDevices;
import pl.kuba6000.ae2webintegration.core.http.endpoint.tracking.GetTrackingResources;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceDescriptor;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageObservation;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageTrackingService;

class TrackingResourcesRequestTest extends GridTestScope {

    @Test
    void authorizedPagingAndInvalidRequests() throws Exception {
        try (CraftingHistoryWorld world = new CraftingHistoryWorld(gridSave)) {
            TestGridFixtures.TestGrid grid = TestGridFixtures.grid(41, 42);
            StableKey gridKey = GRID_IDENTITIES.getKey(grid);
            WebPrincipal user = TestGridFixtures.principal(42);
            WebPrincipal stranger = TestGridFixtures.principal(43);
            assertEquals(
                "NO_PERMISSIONS",
                request(stranger, gridKey, "").get("status")
                    .getAsString());
            assertEquals(
                "BAD_PARAM",
                request(user, gridKey, "&after=01").get("status")
                    .getAsString());
            assertEquals(
                "BAD_PARAM",
                request(user, gridKey, "&limit=101").get("status")
                    .getAsString());
            assertEquals(
                "NO_PERMISSIONS",
                devices(stranger, gridKey, "").get("status")
                    .getAsString());
            for (String params : Arrays
                .asList("&after=-1", "&sort=INPUT", "&limit=0", "&minutes=5", "&until=-2", "&itemKey=oops"))
                assertEquals(
                    "BAD_PARAM",
                    devices(user, gridKey, params).get("status")
                        .getAsString(),
                    params);
            for (String params : Arrays.asList("&deviceId=0", "&deviceId=02", "&deviceId=1&type=ITEM&sort=STOCK"))
                assertEquals(
                    "BAD_PARAM",
                    request(user, gridKey, params).get("status")
                        .getAsString(),
                    params);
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
                        descriptions,
                        Collections.emptyList()),
                    true,
                    false,
                    0));
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (request(user, gridKey, "").getAsJsonArray("data")
                .size() < 2 && System.nanoTime() < deadline) Thread.sleep(10);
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
            assertEquals(
                "BAD_PARAM",
                request(user, gridKey, "&sort=INVALID").get("status")
                    .getAsString());
            assertEquals(
                "BAD_PARAM",
                request(user, gridKey, "&type=INVALID").get("status")
                    .getAsString());
            assertEquals(
                "BAD_PARAM",
                request(user, gridKey, "&sort=STOCK").get("status")
                    .getAsString());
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
        request.handle(TestGridFixtures.context(user, "grid=" + grid + params));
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
