package pl.kuba6000.ae2webintegration.core;

import static java.net.HttpURLConnection.HTTP_ACCEPTED;
import static java.net.HttpURLConnection.HTTP_BAD_REQUEST;
import static java.net.HttpURLConnection.HTTP_CONFLICT;
import static java.net.HttpURLConnection.HTTP_ENTITY_TOO_LARGE;
import static java.net.HttpURLConnection.HTTP_FORBIDDEN;
import static java.net.HttpURLConnection.HTTP_INTERNAL_ERROR;
import static java.net.HttpURLConnection.HTTP_NOT_FOUND;
import static java.net.HttpURLConnection.HTTP_OK;
import static java.net.HttpURLConnection.HTTP_UNAUTHORIZED;
import static java.net.HttpURLConnection.HTTP_UNSUPPORTED_TYPE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static pl.kuba6000.ae2webintegration.core.CompatibilityTags.GSON;
import static pl.kuba6000.ae2webintegration.core.CompatibilityTags.SQLITE;
import static pl.kuba6000.ae2webintegration.core.TestGridFixtures.OWNER_ID;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Path;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

import com.github.bsideup.jabel.Desugar;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;

import pl.kuba6000.ae2webintegration.core.api.ILegacyConfigProvider;
import pl.kuba6000.ae2webintegration.core.api.IServerPlatform;
import pl.kuba6000.ae2webintegration.core.api.ResourceType;
import pl.kuba6000.ae2webintegration.core.api.ServerCapability;
import pl.kuba6000.ae2webintegration.core.config.Config;
import pl.kuba6000.ae2webintegration.core.http.ApiRouter;
import pl.kuba6000.ae2webintegration.core.http.endpoint.grid.GetItems;
import pl.kuba6000.ae2webintegration.core.http.endpoint.standingorders.DeleteStandingOrder;
import pl.kuba6000.ae2webintegration.core.http.endpoint.standingorders.GetStandingOrders;
import pl.kuba6000.ae2webintegration.core.http.endpoint.standingorders.PatchStandingOrder;
import pl.kuba6000.ae2webintegration.core.http.endpoint.standingorders.PostStandingOrder;
import pl.kuba6000.ae2webintegration.core.http.endpoint.standingorders.RunStandingOrder;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.interfaces.IAE;
import pl.kuba6000.ae2webintegration.core.persistence.WorldDatabase;
import pl.kuba6000.ae2webintegration.core.standingorders.AmountPolicy;
import pl.kuba6000.ae2webintegration.core.standingorders.Condition;
import pl.kuba6000.ae2webintegration.core.standingorders.CpuTarget;
import pl.kuba6000.ae2webintegration.core.standingorders.CraftAction;
import pl.kuba6000.ae2webintegration.core.standingorders.StandingOrderDefinition;
import pl.kuba6000.ae2webintegration.core.standingorders.StandingOrderEngine;
import pl.kuba6000.ae2webintegration.core.standingorders.StandingOrderStore;
import pl.kuba6000.ae2webintegration.core.terminal.TerminalRegistry;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceDescriptor;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageObservation;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageSnapshot;

/**
 * The standing order endpoints against a started world: the stored orders, the engine and the authorization,
 * validation and rate limits in front of them.
 */
@SuppressWarnings("PMD.AvoidMagicNumbers") // Arbitrary fixture quantities and seeds.
@Tag(GSON)
@Tag(SQLITE)
class StandingOrderHttpTest {

    private static final String JSON = "Content-Type: application/json\r\n";
    private static final String OWNER = "Authorization: Bearer owner\r\n" + JSON;
    private static final String STRANGER = "Authorization: Bearer stranger\r\n" + JSON;
    private static final String ADMIN = "Authorization: Bearer admin\r\n" + JSON;

    @TempDir
    File configRoot;
    private final AtomicBoolean cpuModesSupported = new AtomicBoolean();
    private final AtomicBoolean lightModeSupported = new AtomicBoolean();
    private IAE previousAe;
    private HttpServer server;
    private ItemIdentityRequestTest.Grid grid;
    private ItemIdentityRequestTest.Resource plate;
    private ItemIdentityRequestTest.Resource ingot;
    private ItemIdentityRequestTest.Resource dust;
    private StableKey gridKey;
    private String orders;

    @BeforeEach
    void start() throws Exception {
        previousAe = AE2Controller.AE2Interface;
        CoreEngine.init(new Platform(configRoot));
        Config.INSTANCE.general.port = 0;
        Config.INSTANCE.general.checkForUpdates = false;
        CoreEngine.onServerStarted();
        plate = new ItemIdentityRequestTest.Resource("so-http-plate", 500, true);
        ingot = new ItemIdentityRequestTest.Resource("so-http-ingot", 500, true);
        dust = new ItemIdentityRequestTest.Resource("so-http-dust", 500, true);
        grid = new ItemIdentityRequestTest.Grid(771301, plate, ingot, dust);
        gridKey = TestGridFixtures.resolvedKey(grid);
        AE2Controller.AE2Interface = new TestGridFixtures.TestAE(grid) {

            @Override
            public Map<ServerCapability, Boolean> web$getCapabilities() {
                Map<ServerCapability, Boolean> capabilities = super.web$getCapabilities();
                capabilities.put(ServerCapability.CPU_SELECTION_MODE, cpuModesSupported.get());
                capabilities.put(ServerCapability.CRAFTING_LIGHT_MODE, lightModeSupported.get());
                return capabilities;
            }
        };
        orders = "/api/grids/" + gridKey + "/standing-orders";
        describeResources(plate, ingot);
        ApiRouter router = new ApiRouter(exchange -> {
            String token = exchange.getRequestHeaders()
                .getFirst("Authorization");
            if (token == null) {
                token = exchange.getRequestHeaders()
                    .getFirst("Cookie");
                token = token == null ? null : token.replace("authenticationToken=", "Bearer ");
            }
            if ("Bearer owner".equals(token))
                return new AE2Controller.RequestContext(exchange, TestGridFixtures.principal(OWNER_ID));
            if ("Bearer stranger".equals(token))
                return new AE2Controller.RequestContext(exchange, TestGridFixtures.principal(42));
            if ("Bearer admin".equals(token)) return new AE2Controller.RequestContext(exchange, WebPrincipal.admin());
            return null;
        }, exchange -> false, request -> {
            assertInstanceOf(GetItems.class, request);
            request.runOnServerThread(AE2Controller.AE2Interface);
        });
        router.register(GetItems.class);
        router.register(GetStandingOrders.class);
        router.register(PostStandingOrder.class);
        router.register(PatchStandingOrder.class);
        router.register(DeleteStandingOrder.class);
        router.register(RunStandingOrder.class);
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api", router);
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
        CoreEngine.onServerStopped();
        AE2Controller.AE2Interface = previousAe;
    }

    /** The terminal of an open storage view is what describes resources that were never stored. */
    private void describeResources(ItemIdentityRequestTest.Resource... resources) {
        TerminalRegistry terminals = CoreEngine.getTerminalRegistry();
        assertNotNull(terminals);
        long now = System.currentTimeMillis();
        terminals.activate(gridKey, 1, now);
        java.util.List<StorageObservation.Row> rows = new java.util.ArrayList<>();
        Map<StableKey, ResourceDescriptor> descriptions = new java.util.HashMap<>();
        for (ItemIdentityRequestTest.Resource resource : resources) {
            StableKey key = resource.web$getKey();
            rows.add(new StorageObservation.Row(key, resource.quantity, true));
            descriptions.put(
                key,
                new ResourceDescriptor("example", resource.id, 0, 0, resource.id, ResourceType.ITEM, key, key));
        }
        terminals.observed(
            gridKey,
            1,
            new StorageObservation(
                now,
                true,
                true,
                rows,
                Collections.emptyList(),
                descriptions,
                Collections.emptyList()));
    }

    private static String key(ItemIdentityRequestTest.Resource resource) {
        return resource.web$getKey()
            .toString();
    }

    private String platesBelow(String name) {
        return "{\"name\":\"" + name
            + "\",\"enabled\":true,\"cooldownSeconds\":30,\"trigger\":{\"type\":\"all\",\"children\":[{\"type\":\"not\",\"child\":{\"type\":\"stockAtLeast\",\"resource\":\""
            + key(plate)
            + "\",\"amount\":100}},{\"type\":\"not\",\"child\":{\"type\":\"idleCpusAtLeast\",\"count\":2}}]},"
            + "\"action\":{\"resource\":\""
            + key(plate)
            + "\",\"amount\":{\"type\":\"fillTo\",\"target\":1000,\"maxBatch\":500},"
            + "\"options\":{\"lightMode\":false,\"ignoreMissing\":false},\"cpu\":{\"type\":\"any\"}}}";
    }

    private JsonObject definition(String json, Consumer<JsonObject> change) {
        JsonObject definition = new JsonParser().parse(json)
            .getAsJsonObject();
        change.accept(definition);
        return definition;
    }

    private JsonObject platesBelow(Consumer<JsonObject> change) {
        return definition(platesBelow("Keep plates"), change);
    }

    private static JsonObject object(JsonObject root, String... path) {
        JsonObject current = root;
        for (String member : path) {
            current = member.matches("\\d+") ? null : current.getAsJsonObject(member);
        }
        return current;
    }

    private static JsonObject trigger(JsonObject definition) {
        return definition.getAsJsonObject("trigger");
    }

    private static JsonObject child(JsonObject group, int index) {
        return group.getAsJsonArray("children")
            .get(index)
            .getAsJsonObject();
    }

    /** JsonObject.keySet() only exists from Gson 2.8.1; the compatibility suites run 2.2.4 and 2.8.0. */
    private static Set<String> memberNames(JsonObject object) {
        Set<String> names = new HashSet<>();
        for (Map.Entry<String, JsonElement> member : object.entrySet()) names.add(member.getKey());
        return names;
    }

    private static JsonElement withoutNulls(JsonElement value) {
        if (value.isJsonObject()) {
            JsonObject result = new JsonObject();
            for (Map.Entry<String, JsonElement> member : value.getAsJsonObject()
                .entrySet()) {
                if (!member.getValue()
                    .isJsonNull()) result.add(member.getKey(), withoutNulls(member.getValue()));
            }
            return result;
        }
        if (value.isJsonArray()) {
            JsonArray result = new JsonArray();
            for (JsonElement element : value.getAsJsonArray()) result.add(withoutNulls(element));
            return result;
        }
        return value;
    }

    private Reply post(String headers, JsonObject body) throws Exception {
        return request("POST", orders, headers, body.toString());
    }

    private JsonObject data(Reply reply) {
        assertEquals(HTTP_OK, reply.status(), reply.body());
        return reply.json()
            .getAsJsonObject("data");
    }

    private JsonObject list(String headers) throws Exception {
        return data(request("GET", orders, headers, ""));
    }

    private static String orderKey(JsonObject listing) {
        return listing.getAsJsonArray("orders")
            .get(0)
            .getAsJsonObject()
            .get("orderKey")
            .getAsString();
    }

    private StandingOrderStore.Valid seed(String name, boolean enabled, StableKey resource) throws Exception {
        StandingOrderStore store = CoreEngine.getStandingOrderStore();
        StandingOrderEngine engine = CoreEngine.getStandingOrders();
        assertNotNull(store);
        assertNotNull(engine);
        StandingOrderStore.Valid order = store.create(
            gridKey,
            WebPrincipal.admin(),
            new StandingOrderDefinition(
                name,
                enabled,
                new Condition.Not(new Condition.StockAtLeast(resource, 100)),
                new CraftAction(
                    resource,
                    new AmountPolicy.Fixed(64),
                    new pl.kuba6000.ae2webintegration.core.api.CraftingOptions(false, false),
                    CpuTarget.any()),
                0),
            Collections.singletonMap(
                resource,
                new ResourceDescriptor("example", "seeded", 0, 0, "Seeded", ResourceType.ITEM, resource, resource)));
        engine.post(gridKey, order);
        return order;
    }

    private void tick() {
        for (int index = 0; index < 3; index++) CoreEngine.onServerTick();
    }

    /** Ticks until the network was read for the first time, which the coordinator does within about a second. */
    private void settle() throws InterruptedException {
        long deadline = System.nanoTime() + SECONDS.toNanos(10);
        while (grid.storageReads == 0 && System.nanoTime() < deadline) {
            CoreEngine.onServerTick();
            Thread.sleep(50);
        }
        assertTrue(grid.storageReads > 0, "The engine read the network");
        tick();
    }

    private static String status(JsonObject listing) {
        JsonElement status = listing.getAsJsonArray("orders")
            .get(0)
            .getAsJsonObject()
            .get("status");
        return status.isJsonNull() ? null
            : status.getAsJsonObject()
                .get("status")
                .getAsString();
    }

    private void assertRejected(Reply reply, int httpStatus, String status, String reason, String path) {
        assertEquals(httpStatus, reply.status(), reply.body());
        JsonObject json = reply.json();
        assertEquals(
            status,
            json.get("status")
                .getAsString());
        if (reason == null) {
            assertTrue(
                json.get("data")
                    .isJsonNull());
        } else {
            JsonObject data = json.getAsJsonObject("data");
            assertEquals(
                reason,
                data.get("reason")
                    .getAsString());
            assertEquals(
                path,
                data.get("path")
                    .getAsString());
        }
    }

    // ----- Listing and the created order -----

    @Test
    void aNewNetworkListsNoOrdersAndTellsWhatTheAccountMayDo() throws Exception {
        JsonObject listing = list(OWNER);
        assertTrue(
            listing.get("serverEnabled")
                .getAsBoolean());
        assertTrue(
            listing.get("gridEnabled")
                .getAsBoolean());
        assertTrue(
            listing.get("canEdit")
                .getAsBoolean());
        assertEquals(
            128,
            listing.get("maxOrders")
                .getAsInt());
        assertEquals(
            0,
            listing.getAsJsonArray("orders")
                .size());
        assertTrue(
            listing.getAsJsonObject("resources")
                .entrySet()
                .isEmpty());
        assertTrue(
            request("GET", orders, OWNER, "").json()
                .get("icons")
                .isJsonNull());
    }

    @Test
    void aCreatedOrderIsListedWithItsDefinitionAndTheDescriptionsOfItsResources() throws Exception {
        JsonObject submitted = platesBelow(definition -> {});
        JsonObject listing = data(post(OWNER, submitted));
        assertEquals(
            1,
            listing.getAsJsonArray("orders")
                .size());
        JsonObject order = listing.getAsJsonArray("orders")
            .get(0)
            .getAsJsonObject();
        assertEquals(submitted, withoutNulls(order.get("definition")));
        assertTrue(
            order.get("invalid")
                .isJsonNull());
        assertEquals(Collections.singleton(key(plate)), memberNames(listing.getAsJsonObject("resources")));
        JsonObject description = listing.getAsJsonObject("resources")
            .getAsJsonObject(key(plate));
        assertEquals(
            "so-http-plate",
            description.get("displayName")
                .getAsString());
        assertEquals(
            "ITEM",
            description.get("resourceType")
                .getAsString());
        assertEquals(list(OWNER), listing, "A later read returns what the mutation returned");
    }

    private void ratioOrder(JsonObject definition) {
        definition.add(
            "trigger",
            new JsonParser().parse(
                "{\"type\":\"stockRatioAtLeast\",\"resource\":\"" + key(plate)
                    + "\",\"reference\":\""
                    + key(ingot)
                    + "\",\"numerator\":2,\"denominator\":3}"));
        object(definition, "action").add(
            "amount",
            new JsonParser().parse(
                "{\"type\":\"fillToRatio\",\"maxBatch\":200,\"reference\":\"" + key(dust)
                    + "\",\"numerator\":5,\"denominator\":7}"));
    }

    @Test
    void aRatioOrderPreservesItsIndependentComparisonAndTargetReferences() throws Exception {
        describeResources(plate, ingot, dust);
        JsonObject body = platesBelow(this::ratioOrder);
        data(post(OWNER, body));
        JsonObject listing = list(OWNER);
        assertEquals(
            new HashSet<>(Arrays.asList(key(plate), key(ingot), key(dust))),
            memberNames(listing.getAsJsonObject("resources")));
        assertEquals(
            body,
            withoutNulls(
                listing.getAsJsonArray("orders")
                    .get(0)
                    .getAsJsonObject()
                    .get("definition")));
    }

    @Test
    void everyConditionAndAmountKindRoundTripsThroughCreateListAndReplace() throws Exception {
        JsonObject all = platesBelow(definition -> {
            JsonObject trigger = new JsonParser().parse(
                "{\"type\":\"any\",\"children\":[{\"type\":\"stockAtLeast\",\"resource\":\"" + key(ingot)
                    + "\",\"amount\":9223372036854775807},{\"type\":\"all\",\"children\":[{\"type\":\"idleCpusAtLeast\",\"count\":1024},"
                    + "{\"type\":\"not\",\"child\":{\"type\":\"stockAtLeast\",\"resource\":\""
                    + key(plate)
                    + "\",\"amount\":5}}]}]}")
                .getAsJsonObject();
            definition.add("trigger", trigger);
            object(definition, "action").add(
                "amount",
                new JsonParser().parse("{\"type\":\"fixed\",\"batch\":64}")
                    .getAsJsonObject());
            object(definition, "action").add(
                "cpu",
                new JsonParser().parse("{\"type\":\"specific\",\"key\":\"" + TestGridFixtures.key(77) + "\"}")
                    .getAsJsonObject());
            definition.addProperty("name", "Zlecenie stałe é中");
            definition.addProperty("cooldownSeconds", 604800);
        });
        JsonObject listing = data(post(OWNER, all));
        assertEquals(
            all,
            withoutNulls(
                listing.getAsJsonArray("orders")
                    .get(0)
                    .getAsJsonObject()
                    .get("definition")));
        assertEquals(
            new HashSet<>(Arrays.asList(key(plate), key(ingot))),
            memberNames(listing.getAsJsonObject("resources")));
        JsonObject changed = platesBelow(definition -> definition.addProperty("name", "Renamed"));
        JsonObject replaced = data(request("PATCH", orders + "/" + orderKey(listing), OWNER, changed.toString()));
        assertEquals(
            changed,
            withoutNulls(
                replaced.getAsJsonArray("orders")
                    .get(0)
                    .getAsJsonObject()
                    .get("definition")));
        assertEquals(Collections.singleton(key(plate)), memberNames(replaced.getAsJsonObject("resources")));
    }

    @Test
    void theStatusIsNullUntilTheEngineEvaluatedTheOrderAndThenCarriesItsRuntimeState() throws Exception {
        JsonObject listing = data(post(OWNER, platesBelow(definition -> {})));
        assertNull(status(listing), "Pending until the engine's next tick");
        settle();
        JsonObject evaluated = list(OWNER);
        JsonObject status = evaluated.getAsJsonArray("orders")
            .get(0)
            .getAsJsonObject()
            .getAsJsonObject("status");
        assertEquals(
            "IDLE",
            status.get("status")
                .getAsString(),
            "Stock is above the trigger");
        assertTrue(
            status.has("reason") && status.has("resource")
                && status.has("path")
                && status.has("submitError")
                && status.has("changedAt")
                && status.has("lastSubmittedAmount")
                && status.has("nextCheckAt")
                && status.has("craftingSince"));
        assertFalse(status.has("message"), "Status details are codes, not text");
        assertTrue(
            status.has("missing") && status.getAsJsonArray("missing")
                .size() == 0);
        assertTrue(
            status.get("reason")
                .isJsonNull(),
            "Nothing to explain while the trigger does not hold");
        assertTrue(
            status.get("changedAt")
                .getAsLong() > 0);
    }

    @Test
    void anUnreadableStoredOrderIsListedWithItsReasonAndCanBeRepairedByReplacing() throws Exception {
        JsonObject created = data(post(OWNER, platesBelow(definition -> {})));
        String key = orderKey(created);
        CoreEngine.onServerStopping();
        CoreEngine.onServerStopped();
        Path database = new File(new File(configRoot, "test-save"), "ae2webintegration/grids.sqlite").toPath();
        try (WorldDatabase world = new WorldDatabase(database, Config.INSTANCE.resourceHistory)) {
            world.open();
            world.write(db -> {
                try (Statement sql = db.createStatement()) {
                    sql.execute("UPDATE standing_orders SET definition_version = 99 WHERE order_key = '" + key + "'");
                }
                return null;
            });
        }
        CoreEngine.onServerStarted();
        assertEquals(gridKey, TestGridFixtures.resolvedKey(grid));
        tick();
        JsonObject listing = list(OWNER);
        JsonObject order = listing.getAsJsonArray("orders")
            .get(0)
            .getAsJsonObject();
        assertTrue(
            order.get("definition")
                .isJsonNull());
        assertEquals(
            "UNSUPPORTED_VERSION",
            order.getAsJsonObject("invalid")
                .get("reason")
                .getAsString());
        assertEquals(
            "",
            order.getAsJsonObject("invalid")
                .get("path")
                .getAsString());
        assertEquals("UNAVAILABLE", status(listing));
        for (String partial : new String[] { "{}", "{\"name\":\"Repaired\",\"enabled\":true}" }) {
            JsonObject refused = request("PATCH", orders + "/" + key, OWNER, partial).json();
            assertEquals(
                "INVALID_STANDING_ORDER",
                refused.get("status")
                    .getAsString());
            assertEquals(
                "MISSING_FIELD",
                refused.getAsJsonObject("data")
                    .get("reason")
                    .getAsString());
        }
        assertRejected(
            request("PATCH", orders + "/" + key, OWNER, "{\"enabled\":false}"),
            HTTP_BAD_REQUEST,
            "INVALID_STANDING_ORDER",
            "MISSING_FIELD",
            "name");
        assertRejected(
            request("PATCH", orders + "/" + key, OWNER, "{\"name\":\"B\",\"expected\":{\"name\":\"A\"}}"),
            HTTP_CONFLICT,
            "STANDING_ORDER_CHANGED",
            null,
            null);
        String repair = platesBelow(definition -> definition.addProperty("expectedInvalid", true)).toString();
        JsonObject repaired = data(request("PATCH", orders + "/" + key, OWNER, repair));
        assertRejected(
            request("PATCH", orders + "/" + key, OWNER, repair),
            HTTP_CONFLICT,
            "STANDING_ORDER_CHANGED",
            null,
            null);
        assertTrue(
            repaired.getAsJsonArray("orders")
                .get(0)
                .getAsJsonObject()
                .get("invalid")
                .isJsonNull());
    }

    // ----- Replace and delete -----

    @Test
    void replacingTheDefinitionRenamesAndDisablesTheOrderInTheStoreAndTheEngine() throws Exception {
        StandingOrderStore.Valid seeded = seed("Seeded", true, plate.web$getKey());
        settle();
        assertEquals("IDLE", status(list(OWNER)));
        JsonObject listing = data(request("PATCH", orders + "/" + seeded.key(), OWNER, platesBelow(definition -> {
            definition.addProperty("name", "Renamed");
            definition.addProperty("enabled", false);
        }).toString()));
        JsonObject order = listing.getAsJsonArray("orders")
            .get(0)
            .getAsJsonObject();
        assertEquals(
            "Renamed",
            order.getAsJsonObject("definition")
                .get("name")
                .getAsString());
        assertFalse(
            order.getAsJsonObject("definition")
                .get("enabled")
                .getAsBoolean());
        tick();
        assertEquals("DISABLED", status(list(OWNER)));
        StandingOrderStore.Valid stored = (StandingOrderStore.Valid) CoreEngine.getStandingOrderStore()
            .get(gridKey, seeded.key());
        assertEquals(
            "Renamed",
            stored.definition()
                .name());
        assertEquals(seeded.key(), stored.key());
        assertEquals(seeded.ordinal(), stored.ordinal());
    }

    private static JsonObject copy(JsonObject value) {
        return new JsonParser().parse(value.toString())
            .getAsJsonObject();
    }

    private JsonObject patched(String orderKey, String changes) throws Exception {
        return data(request("PATCH", orders + "/" + orderKey, OWNER, changes)).getAsJsonArray("orders")
            .get(0)
            .getAsJsonObject()
            .getAsJsonObject("definition");
    }

    @Test
    void anOmittedMemberKeepsItsStoredValueSoTogglingAndRenamingNeedNoDefinition() throws Exception {
        JsonObject original = platesBelow(definition -> {});
        String key = orderKey(data(post(OWNER, original)));
        JsonObject disabled = copy(original);
        disabled.addProperty("enabled", false);
        assertEquals(disabled, withoutNulls(patched(key, "{\"enabled\":false}")));
        JsonObject renamed = copy(disabled);
        renamed.addProperty("name", "Renamed");
        assertEquals(renamed, withoutNulls(patched(key, "{\"name\":\"Renamed\"}")));
        JsonObject slower = copy(renamed);
        slower.addProperty("cooldownSeconds", 90);
        assertEquals(slower, withoutNulls(patched(key, "{\"cooldownSeconds\":90}")));
        assertEquals(slower, withoutNulls(patched(key, "{}")), "An empty change keeps everything");
        tick();
        assertEquals("DISABLED", status(list(OWNER)), "The engine got the merged definition");
        StandingOrderStore.Valid stored = (StandingOrderStore.Valid) CoreEngine.getStandingOrderStore()
            .get(gridKey, StableKey.parse(key));
        assertEquals(
            "Renamed",
            stored.definition()
                .name());
        assertFalse(
            stored.definition()
                .enabled());
    }

    @Test
    void guardedPatchPreservesIndependentEditsAndRejectsAnOverlappingSaveInFull() throws Exception {
        JsonObject original = platesBelow(definition -> {});
        String key = orderKey(data(post(OWNER, original)));
        patched(key, "{\"name\":\"Renamed\"}");

        JsonObject reduced = copy(original);
        object(reduced, "action", "amount").addProperty("maxBatch", 3);
        JsonObject changes = new JsonObject();
        changes.add("action", reduced.get("action"));
        JsonObject expected = new JsonObject();
        expected.add("action", original.get("action"));
        changes.add("expected", expected);
        reduced.addProperty("name", "Renamed");
        assertEquals(reduced, withoutNulls(patched(key, changes.toString())));

        changes.add("action", original.get("action"));
        changes.addProperty("enabled", false);
        expected.addProperty("enabled", true);
        assertRejected(
            request("PATCH", orders + "/" + key, OWNER, changes.toString()),
            HTTP_CONFLICT,
            "STANDING_ORDER_CHANGED",
            null,
            null);
        assertEquals(reduced, withoutNulls(patched(key, "{}")));
    }

    @Test
    void malformedOriginalActionNamesTheExpectedField() throws Exception {
        JsonObject original = platesBelow(definition -> {});
        String key = orderKey(data(post(OWNER, original)));
        JsonObject changes = new JsonObject();
        changes.add("action", original.get("action"));
        JsonObject expected = copy(changes);
        object(expected, "action", "cpu").addProperty("type", "specific");
        changes.add("expected", expected);
        assertRejected(
            request("PATCH", orders + "/" + key, OWNER, changes.toString()),
            HTTP_BAD_REQUEST,
            "INVALID_STANDING_ORDER",
            "MISSING_FIELD",
            "expected.action.cpu.key");
    }

    @Test
    void aPresentTriggerOrActionReplacesThatWholePartAndKeepsTheOther() throws Exception {
        JsonObject original = platesBelow(definition -> {});
        String key = orderKey(data(post(OWNER, original)));
        String trigger = "{\"type\":\"idleCpusAtLeast\",\"count\":1}";
        JsonObject newTrigger = copy(original);
        newTrigger.add("trigger", new JsonParser().parse(trigger));
        assertEquals(newTrigger, withoutNulls(patched(key, "{\"trigger\":" + trigger + "}")));
        String action = "{\"resource\":\"" + key(plate)
            + "\",\"amount\":{\"type\":\"fixed\",\"batch\":8},\"options\":{\"lightMode\":false,\"ignoreMissing\":false},"
            + "\"cpu\":{\"type\":\"any\"}}";
        JsonObject newAction = copy(newTrigger);
        newAction.add("action", new JsonParser().parse(action));
        assertEquals(newAction, withoutNulls(patched(key, "{\"action\":" + action + "}")));
    }

    @Test
    void theMergedDefinitionIsValidatedLikeANewOneAndABadChangeLeavesTheOrderAlone() throws Exception {
        StandingOrderStore.Valid seeded = seed("Seeded", true, plate.web$getKey());
        String order = orders + "/" + seeded.key();
        assertRejected(
            request("PATCH", order, OWNER, "{\"cooldownSeconds\":604801}"),
            HTTP_BAD_REQUEST,
            "INVALID_STANDING_ORDER",
            "COOLDOWN_OUT_OF_RANGE",
            "cooldownSeconds");
        assertRejected(
            request("PATCH", order, OWNER, "{\"name\":\"\"}"),
            HTTP_BAD_REQUEST,
            "INVALID_STANDING_ORDER",
            "NAME_LENGTH",
            "name");
        assertRejected(
            request(
                "PATCH",
                order,
                OWNER,
                "{\"trigger\":{\"type\":\"stockAtLeast\",\"resource\":\"" + key(plate) + "\"}}"),
            HTTP_BAD_REQUEST,
            "INVALID_STANDING_ORDER",
            "MISSING_FIELD",
            "trigger.amount");
        String light = "{\"action\":{\"resource\":\"" + key(plate)
            + "\",\"amount\":{\"type\":\"fixed\",\"batch\":8},\"options\":{\"lightMode\":true,\"ignoreMissing\":false},"
            + "\"cpu\":{\"type\":\"any\"}}}";
        assertRejected(
            request("PATCH", order, OWNER, light),
            HTTP_BAD_REQUEST,
            "INVALID_STANDING_ORDER",
            "CAPABILITY_UNAVAILABLE",
            "action.options.lightMode");
        for (String malformed : new String[] { "", "[]", "{\"enabled\":null}", "{\"enabled\":\"no\"}",
            "{\"name\":\"B\",\"expected\":{}}", "{\"name\":\"B\",\"expected\":{\"enabled\":true}}",
            "{\"name\":\"B\",\"expectedInvalid\":false}",
            "{\"name\":\"B\",\"expected\":{\"name\":\"Seeded\"},\"expectedInvalid\":true}", "{\"unknown\":1}",
            "{\"trigger\":{}}", "{\"name\":\"A\",\"name\":\"B\"}" }) {
            assertRejected(request("PATCH", order, OWNER, malformed), HTTP_BAD_REQUEST, "BAD_PARAM", null, null);
        }
        assertEquals(
            seeded,
            CoreEngine.getStandingOrderStore()
                .get(gridKey, seeded.key()));
        assertRejected(
            request("PATCH", orders + "/" + TestGridFixtures.key(99), OWNER, "{\"enabled\":false}"),
            HTTP_NOT_FOUND,
            "STANDING_ORDER_NOT_FOUND",
            null,
            null);
        assertRejected(
            request("PATCH", orders + "/bad", OWNER, "{\"enabled\":false}"),
            HTTP_BAD_REQUEST,
            "BAD_PARAM",
            null,
            null);
    }

    @Test
    void anOrderStoredWithAnOptionTheServerNoLongerSupportsCanStillBeRenamedAndSwitchedOff() throws Exception {
        StandingOrderStore.Valid stored = CoreEngine.getStandingOrderStore()
            .create(
                gridKey,
                WebPrincipal.admin(),
                new StandingOrderDefinition(
                    "Lite",
                    true,
                    new Condition.Not(new Condition.StockAtLeast(plate.web$getKey(), 100)),
                    new CraftAction(
                        plate.web$getKey(),
                        new AmountPolicy.Fixed(64),
                        new pl.kuba6000.ae2webintegration.core.api.CraftingOptions(true, false),
                        CpuTarget.any()),
                    0),
                Collections.singletonMap(
                    plate.web$getKey(),
                    new ResourceDescriptor(
                        "example",
                        "lite",
                        0,
                        0,
                        "Lite",
                        ResourceType.ITEM,
                        plate.web$getKey(),
                        plate.web$getKey())));
        CoreEngine.getStandingOrders()
            .post(gridKey, stored);
        String order = orders + "/" + stored.key();
        assertEquals(HTTP_OK, request("PATCH", order, OWNER, "{\"name\":\"Renamed\"}").status());
        assertEquals(HTTP_OK, request("PATCH", order, OWNER, "{\"cooldownSeconds\":10}").status());
        assertEquals(HTTP_OK, request("PATCH", order, OWNER, "{\"enabled\":false}").status());
        String keeping = "{\"action\":{\"resource\":\"" + key(plate)
            + "\",\"amount\":{\"type\":\"fixed\",\"batch\":8},\"options\":{\"lightMode\":true,\"ignoreMissing\":false},"
            + "\"cpu\":{\"type\":\"any\"}}}";
        assertRejected(
            request("PATCH", order, OWNER, keeping),
            HTTP_BAD_REQUEST,
            "INVALID_STANDING_ORDER",
            "CAPABILITY_UNAVAILABLE",
            "action.options.lightMode");
        assertEquals(
            HTTP_OK,
            request("PATCH", order, OWNER, keeping.replace("\"lightMode\":true", "\"lightMode\":false")).status());
    }

    @Test
    void anOrderKeyOfAnotherNetworkIsNotFoundAndNothingChanges() throws Exception {
        ItemIdentityRequestTest.Grid other = new ItemIdentityRequestTest.Grid(771302, plate);
        String otherOrders = "/api/grids/" + TestGridFixtures.resolvedKey(other) + "/standing-orders";
        StandingOrderStore.Valid mine = seed("Mine", true, plate.web$getKey());
        tick();
        String foreign = otherOrders + "/" + mine.key();
        for (String[] attempt : new String[][] { { "PATCH", foreign, "{\"enabled\":false}" }, { "DELETE", foreign, "" },
            { "POST", foreign + "/run", "" } }) {
            assertRejected(
                request(attempt[0], attempt[1], OWNER, attempt[2]),
                HTTP_NOT_FOUND,
                "STANDING_ORDER_NOT_FOUND",
                null,
                null);
        }
        assertEquals(
            0,
            data(request("GET", otherOrders, OWNER, "")).getAsJsonArray("orders")
                .size());
        assertEquals(
            mine,
            CoreEngine.getStandingOrderStore()
                .get(gridKey, mine.key()));
        assertNotNull(
            CoreEngine.getStandingOrders()
                .snapshot(mine.key()));
        assertEquals(
            1,
            list(OWNER).getAsJsonArray("orders")
                .size());
    }

    @Test
    void anOrderOfANetworkWithStandingOrdersSwitchedOffIsNotRunnableAndKeepsTheAllowance() throws Exception {
        StandingOrderStore.Valid seeded = seed("Seeded", true, plate.web$getKey());
        String run = orders + "/" + seeded.key() + "/run";
        tick();
        GridSwitch.set(gridKey, false);
        assertRejected(request("POST", run, OWNER, ""), HTTP_CONFLICT, "STANDING_ORDER_NOT_RUNNABLE", null, null);
        tick();
        GridSwitch.set(gridKey, true);
        assertEquals(HTTP_ACCEPTED, request("POST", run, OWNER, "").status());
    }

    private String order(StandingOrderStore.Valid seeded) {
        return orders + "/" + seeded.key();
    }

    @Test
    void changesThatCostAReadAreNeverRefusedForTheirCost() throws Exception {
        StandingOrderStore.Valid seeded = seed("Off", false, plate.web$getKey());
        String order = order(seeded);
        assertEquals(HTTP_OK, request("PATCH", order, OWNER, "{\"name\":\"Renamed\"}").status());
        for (int toggle = 0; toggle < 3; toggle++) {
            assertEquals(HTTP_OK, request("PATCH", order, OWNER, "{\"enabled\":true}").status());
            assertEquals(HTTP_OK, request("PATCH", order, OWNER, "{\"enabled\":false}").status());
        }
        assertEquals(HTTP_OK, request("PATCH", order, OWNER, "{\"enabled\":true}").status());
        assertEquals(
            HTTP_OK,
            request(
                "PATCH",
                order,
                OWNER,
                "{\"action\":"
                    + platesBelow(definition -> object(definition, "action").addProperty("resource", key(ingot)))
                        .getAsJsonObject("action")
                    + "}")
                .status());
        for (int run = 0; run < 3; run++) {
            assertEquals(HTTP_ACCEPTED, request("POST", order + "/run", OWNER, "").status());
        }
        assertEquals(
            2,
            data(post(OWNER, platesBelow(definition -> definition.addProperty("name", "Second"))))
                .getAsJsonArray("orders")
                .size());
    }

    @Test
    void deletingRemovesTheOrderFromTheStoreAndTheEngine() throws Exception {
        StandingOrderStore.Valid seeded = seed("Seeded", true, plate.web$getKey());
        StandingOrderStore.Valid other = seed("Other", true, ingot.web$getKey());
        tick();
        StandingOrderEngine engine = CoreEngine.getStandingOrders();
        assertNotNull(engine.snapshot(seeded.key()));
        JsonObject listing = data(request("DELETE", orders + "/" + seeded.key(), OWNER, ""));
        assertEquals(
            1,
            listing.getAsJsonArray("orders")
                .size());
        assertEquals(
            other.key()
                .toString(),
            orderKey(listing));
        assertNull(
            CoreEngine.getStandingOrderStore()
                .get(gridKey, seeded.key()));
        tick();
        assertNull(engine.snapshot(seeded.key()), "The engine forgot the deleted order");
        assertNotNull(engine.snapshot(other.key()));
        assertRejected(
            request("DELETE", orders + "/" + seeded.key(), OWNER, ""),
            HTTP_NOT_FOUND,
            "STANDING_ORDER_NOT_FOUND",
            null,
            null);
    }

    // ----- Run now -----

    @Test
    void runningAnOrderQueuesOneMoreReadOfTheNetwork() throws Exception {
        StandingOrderStore.Valid seeded = seed("Seeded", true, plate.web$getKey());
        settle();
        int reads = grid.storageReads;
        assertEquals("IDLE", status(list(OWNER)));
        Reply queued = request("POST", orders + "/" + seeded.key() + "/run", OWNER, "");
        assertEquals(HTTP_ACCEPTED, queued.status());
        assertEquals(
            "OK",
            queued.json()
                .get("status")
                .getAsString());
        assertTrue(
            queued.json()
                .get("data")
                .isJsonNull());
        assertEquals(reads, grid.storageReads, "HTTP only queues the request");
        tick();
        assertEquals(reads + 1, grid.storageReads);
    }

    @Test
    void anOrderThatCannotRunIsNotQueued() throws Exception {
        StandingOrderStore.Valid disabled = seed("Off", false, plate.web$getKey());
        assertRejected(
            request("POST", orders + "/" + disabled.key() + "/run", OWNER, ""),
            HTTP_CONFLICT,
            "STANDING_ORDER_NOT_RUNNABLE",
            null,
            null);
        assertRejected(
            request("POST", orders + "/" + TestGridFixtures.key(99) + "/run", OWNER, ""),
            HTTP_NOT_FOUND,
            "STANDING_ORDER_NOT_FOUND",
            null,
            null);
    }

    // ----- Validation -----

    @Desugar
    private record InvalidDefinition(String reason, String path, Consumer<JsonObject> change) {}

    private Stream<InvalidDefinition> invalidDefinitions() {
        return Stream.of(
            new InvalidDefinition("NAME_LENGTH", "name", def -> def.addProperty("name", "")),
            new InvalidDefinition("NAME_NOT_TRIMMED", "name", def -> def.addProperty("name", " padded")),
            new InvalidDefinition("NAME_INVALID_CHARACTER", "name", def -> def.addProperty("name", "tab\there")),
            new InvalidDefinition(
                "COOLDOWN_OUT_OF_RANGE",
                "cooldownSeconds",
                def -> def.addProperty("cooldownSeconds", 604801)),
            new InvalidDefinition(
                "AMOUNT_NOT_POSITIVE",
                "trigger.children[0].child.amount",
                def -> child(trigger(def), 0).getAsJsonObject("child")
                    .addProperty("amount", 0)),
            new InvalidDefinition(
                "UNKNOWN_KIND",
                "trigger.children[0].child.type",
                def -> child(trigger(def), 0).getAsJsonObject("child")
                    .addProperty("type", "stockBelow")),
            new InvalidDefinition(
                "MISSING_FIELD",
                "trigger.children[0].child.amount",
                def -> child(trigger(def), 0).getAsJsonObject("child")
                    .remove("amount")),
            new InvalidDefinition(
                "UNKNOWN_FIELD",
                "trigger.children[1].child.resource",
                def -> child(trigger(def), 1).getAsJsonObject("child")
                    .addProperty("resource", key(plate))),
            new InvalidDefinition(
                "EMPTY_GROUP",
                "trigger.children",
                def -> trigger(def).add("children", new JsonArray())),
            new InvalidDefinition("TREE_TOO_DEEP", "trigger.children[0].children[0].children[0].children[0]", def -> {
                JsonObject nest = child(trigger(def), 0);
                nest.addProperty("type", "all");
                nest.remove("child");
                nest.add(
                    "children",
                    new JsonParser().parse(
                        "[{\"type\":\"all\",\"children\":[{\"type\":\"all\",\"children\":[{\"type\":\"idleCpusAtLeast\",\"count\":1}]}]}]"));
            }),
            new InvalidDefinition(
                "IDLE_CPU_COUNT_OUT_OF_RANGE",
                "trigger.children[1].child.count",
                def -> child(trigger(def), 1).getAsJsonObject("child")
                    .addProperty("count", 0)),
            new InvalidDefinition(
                "UNKNOWN_KIND",
                "action.amount.type",
                def -> object(def, "action", "amount").addProperty("type", "fillUp")),
            new InvalidDefinition(
                "AMOUNT_NOT_POSITIVE",
                "action.amount.target",
                def -> object(def, "action", "amount").addProperty("target", 0)),
            new InvalidDefinition("AMOUNT_NOT_POSITIVE", "trigger.numerator", def -> {
                ratioOrder(def);
                trigger(def).addProperty("numerator", 0);
            }),
            new InvalidDefinition("AMOUNT_NOT_POSITIVE", "action.amount.denominator", def -> {
                ratioOrder(def);
                object(def, "action", "amount").addProperty("denominator", 0);
            }),
            new InvalidDefinition(
                "MISSING_FIELD",
                "action.cpu.key",
                def -> object(def, "action", "cpu").addProperty("type", "specific")),
            new InvalidDefinition(
                "CAPABILITY_UNAVAILABLE",
                "action.options.lightMode",
                def -> object(def, "action", "options").addProperty("lightMode", true)),
            new InvalidDefinition("TREE_TOO_LARGE", "trigger.children[31]", def -> {
                JsonArray children = new JsonArray();
                for (int index = 0; index < 32; index++)
                    children.add(new JsonParser().parse("{\"type\":\"idleCpusAtLeast\",\"count\":1}"));
                trigger(def).add("children", children);
            }));
    }

    // Share one server per endpoint. Each refusal must leave the starting state intact.
    @TestFactory
    Stream<DynamicTest> invalidCreatesLeaveTheGridEmpty() {
        describeResources(plate, ingot, dust);
        return invalidDefinitions().map(input -> DynamicTest.dynamicTest(input.reason() + " at " + input.path(), () -> {
            assertRejected(
                post(OWNER, platesBelow(input.change())),
                HTTP_BAD_REQUEST,
                "INVALID_STANDING_ORDER",
                input.reason(),
                input.path());
            assertEquals(
                0,
                list(OWNER).getAsJsonArray("orders")
                    .size());
        }));
    }

    @TestFactory
    Stream<DynamicTest> invalidEditsPreserveTheEntireStoredOrder() throws Exception {
        describeResources(plate, ingot, dust);
        StandingOrderStore.Valid seeded = seed("Seeded", true, plate.web$getKey());
        StandingOrderStore store = CoreEngine.getStandingOrderStore();
        assertNotNull(store);
        return invalidDefinitions().map(input -> DynamicTest.dynamicTest(input.reason() + " at " + input.path(), () -> {
            Reply reply = request("PATCH", orders + "/" + seeded.key(), OWNER, platesBelow(input.change()).toString());
            assertRejected(reply, HTTP_BAD_REQUEST, "INVALID_STANDING_ORDER", input.reason(), input.path());
            assertEquals(seeded, store.get(gridKey, seeded.key()));
        }));
    }

    @Test
    void machineOrdersRequireSelectionModesAndReturnTheCanonicalCpuType() throws Exception {
        JsonObject body = platesBelow(definition -> {
            definition.add("trigger", new JsonParser().parse("{\"type\":\"idlePlayerCpusAtLeast\",\"count\":1}"));
            object(definition, "action").add("cpu", new JsonParser().parse("{\"type\":\"machine\"}"));
        });
        assertRejected(
            post(OWNER, body),
            HTTP_BAD_REQUEST,
            "INVALID_STANDING_ORDER",
            "CAPABILITY_UNAVAILABLE",
            "action.cpu.type");
        cpuModesSupported.set(true);
        data(post(OWNER, body));
        JsonObject legacy = new JsonParser().parse(body.toString())
            .getAsJsonObject();
        object(object(legacy, "action"), "cpu").addProperty("type", "machineOnly");
        data(post(OWNER, legacy));
        JsonArray orders = list(OWNER).getAsJsonArray("orders");
        assertEquals(2, orders.size());
        for (JsonElement order : orders) {
            assertEquals(
                body,
                withoutNulls(
                    order.getAsJsonObject()
                        .get("definition")));
        }
    }

    @Test
    void partialPatchRejectsUnsupportedTriggerCapability() throws Exception {
        StandingOrderStore.Valid stored = seed("A", true, plate.web$getKey());
        assertRejected(
            request(
                "PATCH",
                orders + "/" + stored.key(),
                OWNER,
                "{\"trigger\":{\"type\":\"idlePlayerCpusAtLeast\",\"count\":1}}"),
            HTTP_BAD_REQUEST,
            "INVALID_STANDING_ORDER",
            "CAPABILITY_UNAVAILABLE",
            "trigger.type");
    }

    @Test
    void aCraftingOptionIsAcceptedOnceTheServerSupportsIt() throws Exception {
        JsonObject body = platesBelow(
            definition -> object(definition, "action", "options").addProperty("lightMode", true));
        lightModeSupported.set(true);
        JsonObject listing = data(post(OWNER, body));
        assertTrue(
            listing.getAsJsonArray("orders")
                .get(0)
                .getAsJsonObject()
                .getAsJsonObject("definition")
                .getAsJsonObject("action")
                .getAsJsonObject("options")
                .get("lightMode")
                .getAsBoolean());
    }

    @Test
    void malformedJsonIsABadRequestWithoutAPath() throws Exception {
        for (String body : new String[] { "", "{}", "[]", "null", "{\"name\":\"x\"}",
            platesBelow("A").replace("\"amount\":100", "\"amount\":\"100\""),
            platesBelow("A").replace("\"amount\":100", "\"amount\":1.5"),
            platesBelow("A").replace("\"enabled\":true", "\"enabled\":null"),
            platesBelow("A").replace("\"cooldownSeconds\":30", "\"cooldownSeconds\":30,\"extra\":1"),
            platesBelow("A").replace("\"maxBatch\":500", "\"maxBatch\":500,\"extra\":1"),
            platesBelow("A").replace(key(plate), "not-a-key"),
            platesBelow("A").replace("\"children\":[{", "\"children\":[7,{"),
            platesBelow("A").replace("\"type\":\"any\"", "\"type\":5") }) {
            Reply reply = request("POST", orders, OWNER, body);
            assertRejected(reply, HTTP_BAD_REQUEST, "BAD_PARAM", null, null);
        }
        assertEquals(
            0,
            list(OWNER).getAsJsonArray("orders")
                .size());
    }

    @Test
    void aResourceTheNetworkNeverStoredAndNoTerminalDescribesIsNotFound() throws Exception {
        JsonObject unknown = platesBelow(definition -> object(definition, "action").addProperty("resource", key(dust)));
        assertRejected(post(OWNER, unknown), HTTP_NOT_FOUND, "ITEM_NOT_FOUND", null, null);
        StandingOrderStore.Valid seeded = seed("Seeded", true, plate.web$getKey());
        assertRejected(
            request("PATCH", orders + "/" + seeded.key(), OWNER, unknown.toString()),
            HTTP_NOT_FOUND,
            "ITEM_NOT_FOUND",
            null,
            null);
        assertEquals(
            Collections.singletonList(seeded),
            CoreEngine.getStandingOrderStore()
                .list(gridKey));
        describeResources(plate, ingot, dust);
        assertEquals(
            2,
            data(post(OWNER, unknown)).getAsJsonArray("orders")
                .size());
    }

    @Test
    void aReboundNetworkCannotAdmitSelectionsFromAnEarlierInventory() throws Exception {
        String path = "/api/grids/" + gridKey;
        assertEquals(HTTP_OK, request("GET", path + "/items", OWNER, "").status());
        ItemIdentityRequestTest.Grid replacement = new ItemIdentityRequestTest.Grid(771301);
        assertEquals(gridKey, TestGridFixtures.resolvedKey(replacement));
        assertRejected(post(OWNER, platesBelow(def -> {})), HTTP_NOT_FOUND, "ITEM_NOT_FOUND", null, null);
        assertEquals(HTTP_OK, request("GET", path + "/items", OWNER, "").status());
        assertEquals(gridKey, TestGridFixtures.resolvedKey(grid));
        JsonObject selected = platesBelow(def -> object(def, "action").addProperty("resource", key(dust)));
        assertRejected(post(OWNER, selected), HTTP_NOT_FOUND, "ITEM_NOT_FOUND", null, null);
    }

    @Test
    void aNewNetworkKeyCannotInheritAPreviousListingOnTheSameGridObject() throws Exception {
        assertEquals(HTTP_OK, request("GET", "/api/grids/" + gridKey + "/items", OWNER, "").status());
        CoreEngine.GRID_IDENTITIES.controllerRemoved(grid.position());
        StableKey next = TestGridFixtures.resolvedKey(grid);
        assertNotEquals(gridKey, next);
        JsonObject selected = platesBelow(def -> {});
        assertRejected(
            request("POST", "/api/grids/" + next + "/standing-orders", OWNER, selected.toString()),
            HTTP_NOT_FOUND,
            "ITEM_NOT_FOUND",
            null,
            null);
    }

    @Test
    void aPlainReadKeepsTheSelectionWhenTheLiveSnapshotItSharedIsRetired() throws Exception {
        Config.INSTANCE.resourceTracking.activeIntervalMillis = 60000;
        CoreEngine.prepareTerminal(grid);
        TerminalRegistry terminals = CoreEngine.getTerminalRegistry();
        assertNotNull(terminals);
        StorageSnapshot active = terminals.snapshot(gridKey);
        assertNotNull(active);
        assertEquals(HTTP_OK, request("GET", "/api/grids/" + gridKey + "/items", OWNER, "").status());
        terminals.retire(gridKey, active.generation());
        assertNull(terminals.snapshot(gridKey));
        int reads = grid.storageReads;
        JsonObject selected = platesBelow(def -> object(def, "action").addProperty("resource", key(dust)));
        assertEquals(
            1,
            data(post(OWNER, selected)).getAsJsonArray("orders")
                .size());
        assertEquals(reads, grid.storageReads);
    }

    @Test
    void listingOtherNetworksCannotEvictSelectionsOnAStillLoadedGrid() throws Exception {
        ItemIdentityRequestTest.Grid[] networks = new ItemIdentityRequestTest.Grid[9];
        for (int i = 0; i < networks.length; i++) {
            networks[i] = new ItemIdentityRequestTest.Grid(771400 + i, plate);
            String path = "/api/grids/" + TestGridFixtures.resolvedKey(networks[i]) + "/items";
            assertEquals(HTTP_OK, request("GET", path, OWNER, "").status());
        }
        for (ItemIdentityRequestTest.Grid network : networks) {
            String path = "/api/grids/" + CoreEngine.GRID_IDENTITIES.getKey(network) + "/standing-orders";
            data(request("POST", path, OWNER, platesBelow("Keep plates")));
            assertEquals(1, network.storageReads);
        }
    }

    @Test
    void onlyTheLastSuccessfulListingCanAdmitNewSelections() throws Exception {
        String path = "/api/grids/" + gridKey + "/items";
        JsonObject selected = platesBelow(def -> object(def, "action").addProperty("resource", key(dust)));
        assertEquals(HTTP_OK, request("GET", path, OWNER, "").status());
        grid.rows.set(2, new ItemIdentityRequestTest.Resource(dust.id, 0, false));
        assertEquals(HTTP_OK, request("GET", path, OWNER, "").status());
        assertRejected(post(OWNER, selected), HTTP_NOT_FOUND, "ITEM_NOT_FOUND", null, null);

        grid.rows.set(2, dust);
        assertEquals(HTTP_OK, request("GET", path, OWNER, "").status());
        grid.rows.remove(dust);
        Config.INSTANCE.resourceTracking.maxResourcesPerGrid = 1;
        assertEquals(HTTP_INTERNAL_ERROR, request("GET", path, OWNER, "").status());
        int reads = grid.storageReads;
        assertEquals(HTTP_INTERNAL_ERROR, request("GET", path, OWNER, "").status());
        data(post(OWNER, selected));
        assertEquals(reads, grid.storageReads, "A failed refresh backs off and leaves the previous selection usable");
    }

    @Test
    void plainItemsAdmitNewPicksAfterTheTerminalClosesWithoutKeepingNativeObservationAlive() throws Exception {
        String items = "/api/grids/" + gridKey + "/items";
        JsonObject selected = platesBelow(
            definition -> object(definition, "action").addProperty("resource", key(dust)));
        assertRejected(post(OWNER, selected), HTTP_NOT_FOUND, "ITEM_NOT_FOUND", null, null);
        JsonObject snapshot = request("GET", items, OWNER, "").json();
        assertEquals(
            3,
            snapshot.getAsJsonArray("data")
                .size());
        assertNull(grid.web$getStorageCapture(), "The editor is not a live terminal viewer");
        TerminalRegistry terminals = CoreEngine.getTerminalRegistry();
        assertNotNull(terminals);
        terminals.retire(gridKey, 1);
        int reads = grid.storageReads;
        ItemIdentityRequestTest.Grid other = new ItemIdentityRequestTest.Grid(771302, plate, dust);
        String otherOrders = "/api/grids/" + TestGridFixtures.resolvedKey(other) + "/standing-orders";
        assertRejected(
            request("POST", otherOrders, OWNER, selected.toString()),
            HTTP_NOT_FOUND,
            "ITEM_NOT_FOUND",
            null,
            null);
        assertEquals(
            1,
            data(post(OWNER, selected)).getAsJsonArray("orders")
                .size());
        assertEquals(reads, grid.storageReads, "Saving uses detached catalogue metadata");
    }

    @Test
    void aNetworkHoldsAtMostTheConfiguredNumberOfOrders() throws Exception {
        Config.INSTANCE.standingOrders.maxOrdersPerGrid = 1;
        StandingOrderStore.Valid seeded = seed("Seeded", true, plate.web$getKey());
        assertEquals(
            1,
            list(OWNER).get("maxOrders")
                .getAsInt());
        assertRejected(
            post(OWNER, platesBelow(definition -> {})),
            HTTP_CONFLICT,
            "STANDING_ORDER_LIMIT_REACHED",
            null,
            null);
        assertEquals(
            Collections.singletonList(seeded),
            CoreEngine.getStandingOrderStore()
                .list(gridKey));
        assertEquals(
            HTTP_OK,
            request(
                "PATCH",
                orders + "/" + seeded.key(),
                OWNER,
                platesBelow(definition -> definition.addProperty("name", "Edit at capacity")).toString()).status());
    }

    // ----- Authorization -----

    @Test
    void readingNeedsNetworkAccessButNeitherThePlayersSettingNorTheSwitches() throws Exception {
        seed("Seeded", true, plate.web$getKey());
        assertRejected(request("GET", orders, STRANGER, ""), HTTP_FORBIDDEN, "NO_PERMISSIONS", null, null);
        assertRejected(request("GET", orders, "", ""), HTTP_UNAUTHORIZED, "UNAUTHORIZED", null, null);
        Config.INSTANCE.standingOrders.allowPlayers = false;
        JsonObject asOwner = list(OWNER);
        assertFalse(
            asOwner.get("canEdit")
                .getAsBoolean());
        assertTrue(
            asOwner.get("serverEnabled")
                .getAsBoolean());
        assertTrue(
            list(ADMIN).get("canEdit")
                .getAsBoolean());
        Config.INSTANCE.standingOrders.enabled = false;
        for (String headers : new String[] { OWNER, ADMIN }) {
            JsonObject listing = list(headers);
            assertFalse(
                listing.get("serverEnabled")
                    .getAsBoolean());
            assertEquals(
                headers.equals(ADMIN),
                listing.get("canEdit")
                    .getAsBoolean(),
                "canEdit is the account's permission; serverEnabled tells what the server accepts");
            assertEquals(
                1,
                listing.getAsJsonArray("orders")
                    .size());
        }
        Config.INSTANCE.standingOrders.enabled = true;
        GridSwitch.set(gridKey, false);
        assertFalse(
            list(OWNER).get("gridEnabled")
                .getAsBoolean());
    }

    @Test
    void changingNeedsNetworkAccessAndThePlayersSettingUnlessTheAccountIsAnAdministrator() throws Exception {
        StandingOrderStore.Valid seeded = seed("Seeded", true, plate.web$getKey());
        String order = orders + "/" + seeded.key();
        String valid = platesBelow(definition -> {}).toString();
        assertRejected(request("POST", orders, STRANGER, valid), HTTP_FORBIDDEN, "NO_PERMISSIONS", null, null);
        assertRejected(request("PATCH", order, STRANGER, valid), HTTP_FORBIDDEN, "NO_PERMISSIONS", null, null);
        assertRejected(request("DELETE", order, STRANGER, ""), HTTP_FORBIDDEN, "NO_PERMISSIONS", null, null);
        assertRejected(request("POST", order + "/run", STRANGER, ""), HTTP_FORBIDDEN, "NO_PERMISSIONS", null, null);
        Config.INSTANCE.standingOrders.allowPlayers = false;
        String invalid = platesBelow(definition -> definition.addProperty("name", "")).toString();
        assertRejected(request("POST", orders, OWNER, valid), HTTP_FORBIDDEN, "NO_PERMISSIONS", null, null);
        assertRejected(request("POST", orders, OWNER, invalid), HTTP_FORBIDDEN, "NO_PERMISSIONS", null, null);
        assertRejected(request("PATCH", order, OWNER, valid), HTTP_FORBIDDEN, "NO_PERMISSIONS", null, null);
        assertRejected(request("DELETE", order, OWNER, ""), HTTP_FORBIDDEN, "NO_PERMISSIONS", null, null);
        assertRejected(request("POST", order + "/run", OWNER, ""), HTTP_FORBIDDEN, "NO_PERMISSIONS", null, null);
        assertEquals(
            Collections.singletonList(seeded),
            CoreEngine.getStandingOrderStore()
                .list(gridKey));
        assertEquals(HTTP_OK, request("PATCH", order, ADMIN, valid).status());
        assertEquals(HTTP_ACCEPTED, request("POST", order + "/run", ADMIN, "").status());
        assertEquals(HTTP_OK, request("DELETE", order, ADMIN, "").status());
    }

    @Test
    void anAdministratorMayCreateOrdersWhenPlayersMayNot() throws Exception {
        Config.INSTANCE.standingOrders.allowPlayers = false;
        assertRejected(post(OWNER, platesBelow(definition -> {})), HTTP_FORBIDDEN, "NO_PERMISSIONS", null, null);
        assertEquals(
            1,
            data(post(ADMIN, platesBelow(definition -> {}))).getAsJsonArray("orders")
                .size());
    }

    @Test
    void aDisabledServerFeatureStillAllowsCleaningUpButRefusesCreatingRunningAndEnabling() throws Exception {
        StandingOrderStore.Valid on = seed("On", true, plate.web$getKey());
        StandingOrderStore.Valid off = seed("Off", false, ingot.web$getKey());
        String valid = platesBelow(definition -> {}).toString();
        Config.INSTANCE.standingOrders.enabled = false;
        for (String headers : new String[] { OWNER, ADMIN }) {
            assertRejected(
                request("POST", orders, headers, valid),
                HTTP_FORBIDDEN,
                "STANDING_ORDERS_DISABLED",
                null,
                null);
            assertRejected(
                request("POST", order(on) + "/run", headers, ""),
                HTTP_FORBIDDEN,
                "STANDING_ORDERS_DISABLED",
                null,
                null);
            assertRejected(
                request("PATCH", order(off), headers, "{\"enabled\":true}"),
                HTTP_FORBIDDEN,
                "STANDING_ORDERS_DISABLED",
                null,
                null);
        }
        assertFalse(
            ((StandingOrderStore.Valid) CoreEngine.getStandingOrderStore()
                .get(gridKey, off.key())).definition()
                .enabled(),
            "A refused enabling changes nothing");
        assertEquals(
            2,
            CoreEngine.getStandingOrderStore()
                .list(gridKey)
                .size());

        assertEquals(HTTP_OK, request("PATCH", order(on), OWNER, "{\"name\":\"Renamed\"}").status());
        assertEquals(HTTP_OK, request("PATCH", order(off), OWNER, "{\"name\":\"Renamed too\"}").status());
        assertEquals(HTTP_OK, request("PATCH", order(on), OWNER, "{\"enabled\":false}").status());
        assertEquals(HTTP_OK, request("PATCH", order(on), ADMIN, "{\"enabled\":false}").status(), "Already off");
        assertEquals(HTTP_OK, request("DELETE", order(on), OWNER, "").status());
        assertEquals(HTTP_OK, request("DELETE", order(off), ADMIN, "").status());
        assertTrue(
            CoreEngine.getStandingOrderStore()
                .list(gridKey)
                .isEmpty());
        assertRejected(request("DELETE", order(on), OWNER, ""), HTTP_NOT_FOUND, "STANDING_ORDER_NOT_FOUND", null, null);

        Config.INSTANCE.standingOrders.enabled = true;
        assertEquals(HTTP_OK, post(OWNER, platesBelow(definition -> {})).status());
    }

    @Test
    void aDisabledServerFeatureStillHonoursThePlayersSettingForCleaningUp() throws Exception {
        StandingOrderStore.Valid seeded = seed("Seeded", true, plate.web$getKey());
        Config.INSTANCE.standingOrders.enabled = false;
        Config.INSTANCE.standingOrders.allowPlayers = false;
        assertRejected(request("DELETE", order(seeded), OWNER, ""), HTTP_FORBIDDEN, "NO_PERMISSIONS", null, null);
        assertRejected(
            request("PATCH", order(seeded), OWNER, "{\"enabled\":false}"),
            HTTP_FORBIDDEN,
            "NO_PERMISSIONS",
            null,
            null);
        assertEquals(HTTP_OK, request("DELETE", order(seeded), ADMIN, "").status());
    }

    @Test
    void cookieAndLocalMutationsNeedTheRequestMarkerLikeEveryOtherMutation() throws Exception {
        StandingOrderStore.Valid seeded = seed("Seeded", true, plate.web$getKey());
        String order = orders + "/" + seeded.key();
        String valid = platesBelow(definition -> {}).toString();
        String cookie = "Cookie: authenticationToken=owner\r\n" + JSON;
        assertRejected(request("POST", orders, cookie, valid), HTTP_FORBIDDEN, "CSRF_REJECTED", null, null);
        assertRejected(request("PATCH", order, cookie, valid), HTTP_FORBIDDEN, "CSRF_REJECTED", null, null);
        assertRejected(request("DELETE", order, cookie, ""), HTTP_FORBIDDEN, "CSRF_REJECTED", null, null);
        assertRejected(request("POST", order + "/run", cookie, ""), HTTP_FORBIDDEN, "CSRF_REJECTED", null, null);
        assertEquals(
            Collections.singletonList(seeded),
            CoreEngine.getStandingOrderStore()
                .list(gridKey));
        assertEquals(HTTP_OK, request("GET", orders, cookie, "").status());
        assertEquals(HTTP_OK, request("PATCH", order, cookie + "X-AE2-Request: true\r\n", valid).status());
    }

    @Test
    void bodiesMustBeJsonAndSmall() throws Exception {
        String valid = platesBelow(definition -> {}).toString();
        assertRejected(
            request("POST", orders, "Authorization: Bearer owner\r\nContent-Type: text/plain\r\n", valid),
            HTTP_UNSUPPORTED_TYPE,
            "UNSUPPORTED_MEDIA_TYPE",
            null,
            null);
        assertRejected(
            request("POST", orders, OWNER, String.join("", Collections.nCopies(8193, " "))),
            HTTP_ENTITY_TOO_LARGE,
            "REQUEST_TOO_LARGE",
            null,
            null);
        assertEquals(
            0,
            list(OWNER).getAsJsonArray("orders")
                .size());
    }

    @Test
    void aFullSizeDefinitionFitsBothCreationAndConditionalEditing() throws Exception {
        StringBuilder children = new StringBuilder();
        for (int index = 0; index < 31; index++) {
            if (index > 0) children.append(',');
            children.append("{\"type\":\"stockRatioAtLeast\",\"resource\":\"")
                .append(key(plate))
                .append("\",\"reference\":\"")
                .append(key(ingot))
                .append("\",\"numerator\":9223372036854775807,\"denominator\":9223372036854775807}");
        }
        JsonObject largest = platesBelow(definition -> {
            definition.add("trigger", new JsonParser().parse("{\"type\":\"any\",\"children\":[" + children + "]}"));
            definition.addProperty("name", String.join("", Collections.nCopies(128, "é")));
        });
        assertTrue(
            largest.toString()
                .getBytes(UTF_8).length < 8192);
        String key = orderKey(data(post(OWNER, largest)));
        JsonObject updated = copy(largest);
        child(trigger(updated), 30).addProperty("numerator", 3);
        JsonObject guarded = copy(updated);
        guarded.add("expected", largest);
        assertTrue(
            guarded.toString()
                .getBytes(UTF_8).length > 8192);
        assertEquals(updated, withoutNulls(patched(key, guarded.toString())));
        assertRejected(
            request("PATCH", orders + "/" + key, OWNER, String.join("", Collections.nCopies(16385, " "))),
            HTTP_ENTITY_TOO_LARGE,
            "REQUEST_TOO_LARGE",
            null,
            null);
    }

    // ----- Plumbing -----

    private Reply request(String method, String path, String headers, String body) throws Exception {
        try (Socket socket = new Socket(
            InetAddress.getLoopbackAddress(),
            server.getAddress()
                .getPort())) {
            socket.setSoTimeout(5000);
            byte[] payload = body.getBytes(UTF_8);
            OutputStream output = socket.getOutputStream();
            output.write(
                (method + " "
                    + path
                    + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                    + headers
                    + "Content-Length: "
                    + payload.length
                    + "\r\n\r\n").getBytes(UTF_8));
            output.write(payload);
            output.flush();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            InputStream input = socket.getInputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) >= 0) bytes.write(buffer, 0, count);
            String response = new String(bytes.toByteArray(), UTF_8);
            return new Reply(
                Integer.parseInt(response.split(" ", 3)[1]),
                response.substring(response.indexOf("\r\n\r\n") + 4));
        }
    }

    @Desugar
    private record Reply(int status, String body) {

        JsonObject json() {
            return new JsonParser().parse(body)
                .getAsJsonObject();
        }
    }

    /** Switches standing orders on or off for one network, the way its settings endpoint does. */
    private static final class GridSwitch {

        static void set(@NotNull StableKey gridKey, boolean enabled) throws IOException {
            synchronized (CoreEngine.GRID_IDENTITIES) {
                CoreEngine.GRID_IDENTITIES.getPersistentData(gridKey)
                    .getSettings()
                    .setStandingOrdersEnabled(enabled);
                CoreEngine.GRID_IDENTITIES.saveIfDirty();
            }
        }
    }

    @Desugar
    private record Platform(File configDirectory) implements IServerPlatform {

        @Override
        public Path getModFile() {
            return null;
        }

        @Override
        public boolean isSingleplayer() {
            return false;
        }

        @Override
        public @NotNull String getModVersion() {
            return "test-version";
        }

        @Override
        public @NotNull String getLoader() {
            return "forge";
        }

        @Override
        public @NotNull String getMinecraftVersion() {
            return "1.20.1";
        }

        @Override
        public @NotNull String getIconPackCompatibilityVersion() {
            return "test-compatibility";
        }

        @Override
        public UUID getOnlinePlayerUUID(String username) {
            return null;
        }

        @Override
        public ILegacyConfigProvider getLegacyConfig() {
            return null;
        }

        @Override
        public File getConfigDirectory() {
            return configDirectory;
        }

        @Override
        public File getWorldDirectory() {
            return new File(configDirectory, "test-save");
        }
    }
}
