package pl.kuba6000.ae2webintegration.core;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static pl.kuba6000.ae2webintegration.core.CoreEngine.GRID_IDENTITIES;
import static pl.kuba6000.ae2webintegration.core.TestGridFixtures.OWNER_ID;
import static pl.kuba6000.ae2webintegration.core.api.AEApi.AEControllerState.CONTROLLER_ONLINE;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.kuba6000.ae2webintegration.core.api.PlayerIdentity;
import pl.kuba6000.ae2webintegration.core.grid.GridAccessSource;
import pl.kuba6000.ae2webintegration.core.grid.GridPersistentData;
import pl.kuba6000.ae2webintegration.core.http.endpoint.grid.GetGrids;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.interfaces.service.IAECraftingGrid;

@SuppressWarnings("PMD.AvoidMagicNumbers")
class GridListPermissionsTest extends GridTestScope {

    @Test
    void permissionExplanationIsDetachedBeforeHttpReadsTheResponse() throws Exception {
        Thread serverThread = Thread.currentThread();
        TestGridFixtures.TestGrid grid = new TestGridFixtures.TestGrid(1, false, CONTROLLER_ONLINE, 42) {

            @Override
            public @NotNull Map<UUID, List<GridAccessSource>> web$getPermissions() {
                assertSame(serverThread, Thread.currentThread());
                return super.web$getPermissions();
            }

            @Override
            public IAECraftingGrid web$getCraftingGrid() {
                return (IAECraftingGrid) Proxy.newProxyInstance(
                    IAECraftingGrid.class.getClassLoader(),
                    new Class<?>[] { IAECraftingGrid.class },
                    (proxy, method, args) -> {
                        if (method.getName()
                            .equals("web$getCPUCount")) return 0;
                        throw new UnsupportedOperationException(method.getName());
                    });
            }
        };
        GRID_IDENTITIES.controllerValidated(grid);
        StableKey key = GRID_IDENTITIES.getKey(grid);
        assertNotNull(key);
        GridPersistentData persistent = GRID_IDENTITIES.getPersistentData(key);
        assertNotNull(persistent);
        persistent.getSettings()
            .setName("Factory");
        persistent.getSettings()
            .setStorageTracked(false);
        persistent.getSettings()
            .setFlowTracked(true);
        persistent.getSettings()
            .setDeviceFlowTracked(false);
        GetGrids request = new GetGrids();
        request.init(TestGridFixtures.context(42, ""));
        request.runOnServerThread(TestGridFixtures.ae(grid));
        persistent.getSettings()
            .setName("Renamed after response");
        grid.web$getPermissions()
            .values()
            .forEach(List::clear);
        grid.withoutSources();
        String json = CompletableFuture.supplyAsync(request::getJSON)
            .get(2, SECONDS);
        JsonObject response = JsonParser.parseString(json)
            .getAsJsonObject();
        assertEquals(
            "OK",
            response.get("status")
                .getAsString());
        assertEquals(
            "Factory",
            response.getAsJsonArray("data")
                .get(0)
                .getAsJsonObject()
                .get("name")
                .getAsString());
        JsonObject summary = response.getAsJsonArray("data")
            .get(0)
            .getAsJsonObject();
        assertFalse(
            summary.get("isStorageTracked")
                .getAsBoolean());
        assertTrue(
            summary.get("isFlowTracked")
                .getAsBoolean());
        assertFalse(
            summary.get("deviceFlowTracked")
                .getAsBoolean());
        JsonObject sources = summary.getAsJsonObject("accessSources");
        assertEquals(2, sources.size());
        for (int playerId : new int[] { OWNER_ID, 42 }) {
            PlayerIdentity player = TestGridFixtures.playerIdentity(playerId);
            JsonArray entries = sources.getAsJsonArray(player.uuid.toString());
            assertNotNull(entries);
            assertEquals(1, entries.size());
            JsonObject identity = entries.get(0)
                .getAsJsonObject()
                .getAsJsonObject("player");
            assertEquals(
                player.uuid.toString(),
                identity.get("uuid")
                    .getAsString());
            assertEquals(
                player.name,
                identity.get("name")
                    .getAsString());
        }
        GetGrids next = new GetGrids();
        next.init(TestGridFixtures.context(42, ""));
        next.runOnServerThread(TestGridFixtures.ae(grid));
        assertEquals(
            0,
            JsonParser.parseString(next.getJSON())
                .getAsJsonObject()
                .getAsJsonArray("data")
                .size());
    }
}
