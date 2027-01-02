package pl.kuba6000.ae2webintegration.core;

import static java.net.HttpURLConnection.HTTP_FORBIDDEN;
import static java.net.HttpURLConnection.HTTP_NOT_FOUND;
import static org.junit.jupiter.api.Assertions.*;
import static pl.kuba6000.ae2webintegration.core.CompatibilityTags.GSON;
import static pl.kuba6000.ae2webintegration.core.CoreEngine.GRID_IDENTITIES;
import static pl.kuba6000.ae2webintegration.core.api.AEApi.AEControllerState.CONTROLLER_ONLINE;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.kuba6000.ae2webintegration.core.grid.NetworkStatus;
import pl.kuba6000.ae2webintegration.core.http.endpoint.grid.GetNetworkStatus;

@SuppressWarnings("PMD.AvoidMagicNumbers")
class NetworkStatusTest extends GridTestScope {

    @Test
    @Tag(GSON)
    @SuppressWarnings("deprecation") // JsonParser.parseString is unavailable on legacy servers.
    void onlyAnAuthorizedReadScansTheGridAndReturnsDetachedGroups() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        Thread server = Thread.currentThread();
        TestGridFixtures.TestGrid grid = new TestGridFixtures.TestGrid(1, false, CONTROLLER_ONLINE, 42) {

            @Override
            public @NotNull NetworkStatus web$getNetworkStatus() {
                assertSame(server, Thread.currentThread());
                reads.incrementAndGet();
                NetworkStatus.Builder builder = new NetworkStatus.Builder(4, true);
                for (int i = 0; i < 4; i++) {
                    assertTrue(builder.visitNode());
                    if (i == 0) builder.add(new CpuFixtures.Resource("Unsupported", false), 1.0, false);
                    else builder.add(new CpuFixtures.Resource("Drive"), 0.5, i == 3);
                }
                return builder.build(12.5, 80.0, 3.25, 2.0, 2);
            }
        };
        GRID_IDENTITIES.controllerValidated(grid);
        String query = "grid=" + GRID_IDENTITIES.getKey(grid);
        GetNetworkStatus request = new GetNetworkStatus();
        assertTrue(request.init(TestGridFixtures.context(42, query)));
        request.runOnServerThread(TestGridFixtures.ae(grid));
        grid.withoutSources();
        GetNetworkStatus denied = new GetNetworkStatus();
        assertTrue(denied.init(TestGridFixtures.context(42, query)));
        denied.runOnServerThread(TestGridFixtures.ae(grid));
        assertEquals(
            HTTP_FORBIDDEN,
            denied.getResponse()
                .httpStatus());
        grid.booting();
        GetNetworkStatus unavailable = new GetNetworkStatus();
        assertTrue(unavailable.init(TestGridFixtures.context(42, query)));
        unavailable.runOnServerThread(TestGridFixtures.ae(grid));
        assertEquals(
            HTTP_NOT_FOUND,
            unavailable.getResponse()
                .httpStatus());
        assertEquals(1, reads.get());
        JsonObject data = new JsonParser().parse(
            CompletableFuture.supplyAsync(request::getJSON)
                .get())
            .getAsJsonObject()
            .getAsJsonObject("data");
        assertEquals(
            4,
            data.get("nodeCount")
                .getAsInt());
        assertEquals(
            12.5,
            data.get("storedEnergy")
                .getAsDouble());
        assertEquals(
            3.25,
            data.get("averageInput")
                .getAsDouble());
        assertEquals(
            2,
            data.get("channelsUsed")
                .getAsInt());
        assertEquals(
            2,
            data.getAsJsonArray("machines")
                .size());
        JsonObject drives = data.getAsJsonArray("machines")
            .get(0)
            .getAsJsonObject();
        assertEquals(
            new CpuFixtures.Resource("Drive").key()
                .toString(),
            drives.getAsJsonObject("resource")
                .get("itemKey")
                .getAsString());
        assertEquals(
            "Display Drive",
            drives.getAsJsonObject("resource")
                .get("displayName")
                .getAsString());
        assertEquals(
            2,
            drives.get("count")
                .getAsInt());
        assertEquals(
            1.0,
            drives.get("idlePower")
                .getAsDouble());
        assertTrue(
            data.getAsJsonArray("machines")
                .get(1)
                .getAsJsonObject()
                .get("missingChannel")
                .getAsBoolean());
    }

    @Test
    void aLaterIdentityConflictAlsoExcludesTheFirstMachine() {
        NetworkStatus.Builder builder = new NetworkStatus.Builder(3, true);
        // Two distinct native variants encode the same stable key.
        CpuFixtures.Resource first = new CpuFixtures.Resource("Conflicting machine");
        ItemIdentityRequestTest.Resource other = new ItemIdentityRequestTest.Resource("Conflicting machine", 1, false);
        assertEquals(first.key(), other.web$getKey());
        TestGridFixtures.TestGrid owner = new TestGridFixtures.TestGrid(1, false, CONTROLLER_ONLINE, 42);
        AE2Controller.itemIdentities.remember(owner, first);
        try {
            builder.add(first, 1.0, false);
            builder.add(new CpuFixtures.Resource("Drive"), 0.5, false);
            builder.add(other, 2.0, true);
            NetworkStatus status = builder.build(null, null, null, null, null);
            assertEquals(
                1,
                status.machines()
                    .size());
            assertEquals(
                "Display Drive",
                status.machines()
                    .get(0)
                    .resource()
                    .displayName());
        } finally {
            AE2Controller.itemIdentities.clear();
        }
    }

    @Test
    void disabledChannelsAndUnknownPowerAreNotZero() {
        NetworkStatus.Builder builder = new NetworkStatus.Builder(1, false);
        assertTrue(builder.visitNode());
        builder.add(new CpuFixtures.Resource("Drive"), null, true);
        NetworkStatus status = builder.build(null, Double.NaN, 0.0, null, 0);
        assertFalse(status.infiniteEnergy());
        assertNull(status.channelsUsed());
        assertNull(status.maxEnergy());
        assertEquals(0.0, status.averageInput());
        assertNull(
            status.machines()
                .get(0)
                .missingChannel());
        assertNull(
            status.machines()
                .get(0)
                .idlePower());
    }

    @Test
    void emptyNetworkAndTooManyDistinctVariantsHaveDifferentCompleteness() {
        NetworkStatus empty = new NetworkStatus.Builder(0, true).build(0.0, 0.0, 0.0, 0.0, 0);
        assertTrue(
            empty.machines()
                .isEmpty());
        assertFalse(empty.truncated());
        NetworkStatus.Builder builder = new NetworkStatus.Builder(2001, true);
        for (int i = 0; i < 2000 && builder.visitNode(); i++) {
            builder.add(new CpuFixtures.Resource("Variant" + i), 0.0, false);
        }
        assertTrue(builder.visitNode());
        builder.add(new CpuFixtures.Resource("Variant0"), 1.5, false);
        builder.infiniteEnergy();
        NetworkStatus result = builder.build(null, null, null, null, null);
        assertTrue(result.infiniteEnergy());
        assertTrue(result.truncated());
        assertEquals(
            1024,
            result.machines()
                .size());
        assertEquals(
            2,
            result.machines()
                .get(0)
                .count());
        assertEquals(2001, result.nodeCount());
    }

    @Test
    void boundedScanDescribesRepeatedMachinesOnlyOnce() {
        NetworkStatus.Builder builder = new NetworkStatus.Builder(100000, true);
        CpuFixtures.Resource drive = new CpuFixtures.Resource("Repeated drive");
        for (int i = 0; i < 100000 && builder.visitNode(); i++) {
            builder.add(drive, 1.0, false);
        }
        NetworkStatus result = builder.build(null, null, null, null, null);
        assertTrue(result.truncated());
        assertEquals(100000, result.nodeCount());
        assertEquals(1, drive.baseKeyReads.get());
        assertEquals(
            16384,
            result.machines()
                .get(0)
                .count());
    }
}
