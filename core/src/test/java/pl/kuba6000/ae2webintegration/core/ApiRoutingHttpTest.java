package pl.kuba6000.ae2webintegration.core;

import static java.net.HttpURLConnection.HTTP_BAD_METHOD;
import static java.net.HttpURLConnection.HTTP_BAD_REQUEST;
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
import static pl.kuba6000.ae2webintegration.core.CoreEngine.GRID_IDENTITIES;
import static pl.kuba6000.ae2webintegration.core.TestGridFixtures.OWNER_ID;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Path;
import java.util.AbstractCollection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.github.bsideup.jabel.Desugar;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;

import pl.kuba6000.ae2webintegration.core.ae2request.async.IAsyncRequest;
import pl.kuba6000.ae2webintegration.core.ae2request.sync.ISyncedRequest;
import pl.kuba6000.ae2webintegration.core.config.Config;
import pl.kuba6000.ae2webintegration.core.config.ConfigSettings;
import pl.kuba6000.ae2webintegration.core.grid.GridPersistentData;
import pl.kuba6000.ae2webintegration.core.grid.GridSettingsData;
import pl.kuba6000.ae2webintegration.core.http.ApiRouter;
import pl.kuba6000.ae2webintegration.core.http.IResponseBody;
import pl.kuba6000.ae2webintegration.core.http.contract.Authentication;
import pl.kuba6000.ae2webintegration.core.http.contract.Body;
import pl.kuba6000.ae2webintegration.core.http.contract.Endpoint;
import pl.kuba6000.ae2webintegration.core.http.contract.HttpMethod;
import pl.kuba6000.ae2webintegration.core.http.contract.OptionalInput;
import pl.kuba6000.ae2webintegration.core.http.contract.PathParam;
import pl.kuba6000.ae2webintegration.core.http.endpoint.grid.GetGridSettings;
import pl.kuba6000.ae2webintegration.core.http.endpoint.grid.PatchGridSettings;
import pl.kuba6000.ae2webintegration.core.http.endpoint.tracking.GetResourceHistory;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.persistence.WorldGridStore;

@Tag(GSON)
class ApiRoutingHttpTest extends GridTestScope {

    private HttpServer server;
    private ExecutorService gameThread;
    // The production registry is weak; the fixture owns the live grid until HTTP requests finish.
    private TestGridFixtures.TestGrid grid;
    private volatile boolean localAccess;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        gameThread = Executors.newSingleThreadExecutor();
        ApiRouter router = new ApiRouter(exchange -> {
            if (localAccess) return new AE2Controller.RequestContext(exchange, WebPrincipal.localhost());
            String bearer = exchange.getRequestHeaders()
                .getFirst("Authorization");
            if ("Bearer owner".equals(bearer))
                return new AE2Controller.RequestContext(exchange, TestGridFixtures.principal(OWNER_ID));
            if ("Bearer stranger".equals(bearer))
                return new AE2Controller.RequestContext(exchange, TestGridFixtures.principal(42));
            boolean identified = "Bearer valid".equals(
                exchange.getRequestHeaders()
                    .getFirst("Authorization"))
                || "authenticationToken=valid".equals(
                    exchange.getRequestHeaders()
                        .getFirst("Cookie"));
            return identified ? new AE2Controller.RequestContext(exchange, WebPrincipal.admin()) : null;
        }, exchange -> false, request -> {
            try {
                gameThread.submit(request::handle)
                    .get(5, SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread()
                    .interrupt();
                throw new IllegalStateException(exception);
            } catch (ExecutionException | TimeoutException exception) {
                throw new IllegalStateException(exception);
            }
        });
        router.register(Echo.class);
        router.register(EchoTree.class);
        router.register(Read.class);
        router.register(FailingRead.class);
        router.register(DetachedRead.class);
        router.register(PublicIdentity.class);
        router.register(OptionalIdentity.class);
        router.register(GetGridSettings.class);
        router.register(PatchGridSettings.class);
        router.register(GetResourceHistory.class);
        server.createContext("/api", router);
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
        gameThread.shutdownNow();
        grid = null;
    }

    @Test
    @Tag(SQLITE)
    void settingsExposeActiveServerBoundsAndRejectWholeInvalidUpdates() throws Exception {
        ConfigSettings previous = Config.INSTANCE;
        try {
            ConfigSettings configured = new ConfigSettings();
            configured.resourceHistory.stockSampleIntervalSeconds = new ConfigSettings.Range(10, 600, 120);
            configured.resourceHistory.flowFlushIntervalSeconds = new ConfigSettings.Range(20, 900, 180);
            configured.resourceHistory.historyRetentionDays = new ConfigSettings.Range(2, 30, 14);
            Config.INSTANCE = configured;
            worlds.close(TestGridFixtures.Worlds.source(gridSave));
            worlds.initialize(gridSave);
            grid = TestGridFixtures.grid(1);
            StableKey key = GRID_IDENTITIES.getKey(grid);
            String path = "/api/grids/" + key + "/settings";
            String headers = "Authorization: Bearer valid\r\nContent-Type: application/json\r\n";
            Config.INSTANCE = new ConfigSettings();
            JsonObject data = request("GET", path, headers, "").json()
                .getAsJsonObject("data");
            assertEquals(
                180,
                data.get("flowFlushIntervalSeconds")
                    .getAsInt());
            assertEquals(
                14,
                data.get("historyRetentionDays")
                    .getAsInt());
            JsonObject limits = data.getAsJsonObject("limits");
            assertNotNull(limits);
            assertEquals(
                10,
                limits.getAsJsonObject("stockSampleIntervalSeconds")
                    .get("min")
                    .getAsInt());
            assertEquals(
                900,
                limits.getAsJsonObject("flowFlushIntervalSeconds")
                    .get("max")
                    .getAsInt());
            assertEquals(
                14,
                limits.getAsJsonObject("historyRetentionDays")
                    .get("defaultValue")
                    .getAsInt());
            for (String invalid : new String[] { "{\"name\":\"Wrong\",\"flowFlushIntervalSeconds\":19}",
                "{\"name\":\"Wrong\",\"historyRetentionDays\":31}",
                "{\"name\":\"Wrong\",\"stockSampleIntervalSeconds\":9}" }) {
                assertEquals(400, request("PATCH", path, headers, invalid).status());
                assertEquals(
                    "",
                    request("GET", path, headers, "").json()
                        .getAsJsonObject("data")
                        .get("name")
                        .getAsString());
            }
            Reply saved = request(
                "PATCH",
                path,
                headers,
                "{\"flowFlushIntervalSeconds\":240,\"stockSampleIntervalSeconds\":90}");
            assertEquals(200, saved.status());
            assertEquals(
                240,
                saved.json()
                    .getAsJsonObject("data")
                    .get("flowFlushIntervalSeconds")
                    .getAsInt());
            assertEquals(
                limits,
                saved.json()
                    .getAsJsonObject("data")
                    .getAsJsonObject("limits"));
        } finally {
            Config.INSTANCE = previous;
        }
    }

    @Test
    void resourceHistoryRequiresAccessAndRejectsUnboundedQueries() throws Exception {
        grid = TestGridFixtures.grid(781012);
        String path = "/api/grids/" + TestGridFixtures.resolvedKey(grid) + "/resource-history";
        assertEquals(401, request("GET", path, "", "").status());
        assertEquals(403, request("GET", path, "Authorization: Bearer stranger\r\n", "").status());
        for (String query : new String[] { "limit=0", "limit=10001", "from=-1", "from=1.5", "itemKey=bad" }) {
            assertEquals(400, request("GET", path + "?" + query, "Authorization: Bearer owner\r\n", "").status());
        }
        assertEquals(503, request("GET", path + "?limit=20&from=0", "Authorization: Bearer owner\r\n", "").status());
    }

    @Endpoint(method = HttpMethod.PATCH, path = "/api/echo/{name}")
    public static class Echo extends ISyncedRequest {

        @PathParam("name")
        String name;
        @Body
        Input input;

        @Desugar
        public record Input(long count, @OptionalInput Boolean enabled) {}

        @Desugar
        public record Output(String name, long count, Boolean enabled) {}

        @Override
        public void handle() {
            succeed(new Output(name, input.count(), input.enabled()));
        }
    }

    @Endpoint(method = HttpMethod.POST, path = "/api/echo-tree")
    public static class EchoTree extends ISyncedRequest {

        @Body
        Node root;

        @Desugar
        public record Node(@NotNull String label, @OptionalInput List<Node> children) {}

        private static int count(Node node) {
            int total = 1;
            if (node.children() != null) for (Node child : node.children()) total += count(child);
            return total;
        }

        @Override
        public void handle() {
            succeed(count(root));
        }
    }

    @Endpoint(method = HttpMethod.GET, path = "/api/echo/{name}")
    public static class Read extends ISyncedRequest {

        @PathParam("name")
        String name;

        @Override
        public void handle() {
            succeed(Collections.singletonMap("name", name));
        }
    }

    @Test
    void handlerArgumentFailureIsAnInternalErrorRatherThanInvalidClientInput() throws Exception {
        Reply response = request("GET", "/api/failing", "Authorization: Bearer valid\r\n", "");
        assertEquals(HTTP_INTERNAL_ERROR, response.status());
        assertEquals(
            "INTERNAL_ERROR",
            response.json()
                .get("status")
                .getAsString());
    }

    @Endpoint(method = HttpMethod.GET, path = "/api/failing")
    public static class FailingRead extends IAsyncRequest {

        @Override
        public void handle() {
            throw new IllegalArgumentException("Internal data cannot be processed");
        }
    }

    @Endpoint(method = HttpMethod.GET, path = "/api/detached/{mode}")
    public static class DetachedRead extends ISyncedRequest {

        @PathParam("mode")
        String mode;

        @Override
        public void handle() {
            respondDetached(HTTP_OK, new DetachedBody("fail".equals(mode)));
        }
    }

    private static final class DetachedBody extends AbstractCollection<String> implements IResponseBody {

        private final Thread producer = Thread.currentThread();
        private final boolean fail;

        private DetachedBody(boolean fail) {
            this.fail = fail;
        }

        @Override
        public @NotNull Iterator<String> iterator() {
            if (fail || Thread.currentThread() == producer) {
                throw new IllegalStateException("Body cannot be serialized on this thread");
            }
            return Collections.singletonList("Żelazo")
                .iterator();
        }

        @Override
        public int size() {
            return 1;
        }
    }

    @Test
    void detachedBodyIsEncodedAsUtf8OutsideTheGameThread() throws Exception {
        Reply response = request("GET", "/api/detached/ok", "Authorization: Bearer valid\r\n", "");
        assertEquals(HTTP_OK, response.status());
        assertEquals("[\"Żelazo\"]", response.body());
    }

    @Test
    void detachedSerializationFailureProducesAnInternalErrorResponse() throws Exception {
        Reply response = request("GET", "/api/detached/fail", "Authorization: Bearer valid\r\n", "");
        assertEquals(HTTP_INTERNAL_ERROR, response.status());
        assertEquals(
            "INTERNAL_ERROR",
            response.json()
                .get("status")
                .getAsString());
    }

    @Endpoint(method = HttpMethod.POST, path = "/api/public-identity", authentication = Authentication.NONE)
    public static class PublicIdentity extends IAsyncRequest {

        @Override
        public void handle() {
            succeed(
                Collections.singletonMap(
                    "isAdmin",
                    context.getPrincipal()
                        .isAdmin()));
        }
    }

    @Endpoint(method = HttpMethod.POST, path = "/api/optional-identity", authentication = Authentication.OPTIONAL)
    public static class OptionalIdentity extends IAsyncRequest {

        @Override
        public void handle() {
            succeed(
                Collections.singletonMap(
                    "isAdmin",
                    context.getPrincipal()
                        .isAdmin()));
        }
    }

    @Test
    void publicEndpointDoesNotInheritAnExistingAuthenticatedPrincipal() throws Exception {
        for (String credentials : new String[] { "", "Authorization: Bearer valid\r\n",
            "Cookie: authenticationToken=valid\r\n" }) {
            Reply reply = request("POST", "/api/public-identity", credentials, "");
            assertEquals(HTTP_OK, reply.status());
            assertFalse(
                reply.json()
                    .getAsJsonObject("data")
                    .get("isAdmin")
                    .getAsBoolean());
        }
        localAccess = true;
        assertFalse(
            request("POST", "/api/public-identity", "", "").json()
                .getAsJsonObject("data")
                .get("isAdmin")
                .getAsBoolean());
    }

    @Test
    void optionalAuthenticationProtectsAuthenticatedCookieMutations() throws Exception {
        Reply anonymous = request("POST", "/api/optional-identity", "", "");
        assertEquals(HTTP_OK, anonymous.status());
        assertFalse(
            anonymous.json()
                .getAsJsonObject("data")
                .get("isAdmin")
                .getAsBoolean());
        String cookie = "Cookie: authenticationToken=valid\r\n";
        assertEquals(HTTP_FORBIDDEN, request("POST", "/api/optional-identity", cookie, "").status());
        for (String credentials : new String[] { cookie + "X-AE2-Request: true\r\n",
            "Authorization: Bearer valid\r\n" }) {
            Reply identified = request("POST", "/api/optional-identity", credentials, "");
            assertEquals(HTTP_OK, identified.status());
            assertTrue(
                identified.json()
                    .getAsJsonObject("data")
                    .get("isAdmin")
                    .getAsBoolean());
        }
        assertEquals(HTTP_UNAUTHORIZED, request("GET", "/api/echo/example", "", "").status());
        localAccess = true;
        assertEquals(HTTP_FORBIDDEN, request("POST", "/api/optional-identity", "", "").status());
        Reply local = request("POST", "/api/optional-identity", "X-AE2-Request: true\r\n", "");
        assertEquals(HTTP_OK, local.status());
        assertTrue(
            local.json()
                .getAsJsonObject("data")
                .get("isAdmin")
                .getAsBoolean());
    }

    @Test
    void samePathDispatchesByMethodAndBindsStrictJson() throws Exception {
        Reply read = request("GET", "/api/echo/example", "Authorization: Bearer valid\r\n", "");
        assertEquals(HTTP_OK, read.status());
        assertEquals(
            "example",
            read.json()
                .getAsJsonObject("data")
                .get("name")
                .getAsString());
        Reply patch = request(
            "PATCH",
            "/api/echo/example",
            "Authorization: Bearer valid\r\nContent-Type: application/json\r\n",
            "{\"count\":7}");
        assertEquals(HTTP_OK, patch.status());
        assertEquals(
            7,
            patch.json()
                .getAsJsonObject("data")
                .get("count")
                .getAsLong());
        assertTrue(
            patch.json()
                .getAsJsonObject("data")
                .get("enabled")
                .isJsonNull());
        for (String body : new String[] { "{\"count\":\"7\"}", "{\"count\":7,\"enabled\":null}",
            "{\"count\":7,\"other\":0}", "{}" }) {
            assertEquals(
                HTTP_BAD_REQUEST,
                request(
                    "PATCH",
                    "/api/echo/example",
                    "Authorization: Bearer valid\r\nContent-Type: application/json\r\n",
                    body).status());
        }
    }

    @Test
    void listsBindOnlyWhereTheTypedBodyDeclaresThemAndNestingIsBounded() throws Exception {
        String headers = "Authorization: Bearer valid\r\nContent-Type: application/json\r\n";
        Reply tree = request(
            "POST",
            "/api/echo-tree",
            headers,
            "{\"label\":\"a\",\"children\":[{\"label\":\"b\"},{\"label\":\"c\",\"children\":[]},"
                + "{\"label\":\"d\",\"children\":[{\"label\":\"e\"}]}]}");
        assertEquals(HTTP_OK, tree.status());
        assertEquals(
            5,
            tree.json()
                .get("data")
                .getAsInt());
        // Every level is an object holding a list: seven levels and the leaf are 15 nested containers, eight are 17,
        // past the 16 the router accepts, the body itself included.
        assertEquals(HTTP_OK, request("POST", "/api/echo-tree", headers, nested(7)).status());
        assertEquals(HTTP_BAD_REQUEST, request("POST", "/api/echo-tree", headers, nested(8)).status());
        for (String body : new String[] { "{\"label\":\"a\",\"children\":{}}", "{\"label\":\"a\",\"children\":[1]}",
            "{\"label\":\"a\",\"children\":[{\"label\":\"b\",\"label\":\"c\"}]}", "{\"label\":[\"a\"]}",
            "[{\"label\":\"a\"}]", "{\"label\":\"a\",\"children\":[{}]}" }) {
            assertEquals(HTTP_BAD_REQUEST, request("POST", "/api/echo-tree", headers, body).status(), body);
        }
        assertEquals(
            HTTP_BAD_REQUEST,
            request("PATCH", "/api/echo/example", headers, "{\"count\":[7]}").status(),
            "A list is not a scalar member");
    }

    private static String nested(int levels) {
        StringBuilder body = new StringBuilder();
        for (int level = 0; level < levels; level++) body.append("{\"label\":\"n\",\"children\":[");
        body.append("{\"label\":\"leaf\"}");
        for (int level = 0; level < levels; level++) body.append("]}");
        return body.toString();
    }

    @Test
    void rejectsMalformedTransportAndProtectsCookieMutations() throws Exception {
        String bearer = "Authorization: Bearer valid\r\n";
        assertEquals(
            HTTP_UNSUPPORTED_TYPE,
            request("PATCH", "/api/echo/example", bearer + "Content-Type: text/plain\r\n", "{\"count\":7}").status());
        assertEquals(
            HTTP_BAD_REQUEST,
            request("PATCH", "/api/echo/example", bearer + "Content-Type: application/json\r\n", "{count:7}").status());
        assertEquals(
            HTTP_ENTITY_TOO_LARGE,
            request(
                "PATCH",
                "/api/echo/example",
                bearer + "Content-Type: application/json\r\n",
                String.join("", Collections.nCopies(8193, " "))).status());
        String cookie = "Cookie: authenticationToken=valid\r\nContent-Type: application/json\r\n";
        assertEquals(HTTP_FORBIDDEN, request("PATCH", "/api/echo/example", cookie, "{\"count\":7}").status());
        assertEquals(
            HTTP_OK,
            request("PATCH", "/api/echo/example", cookie + "X-AE2-Request: true\r\n", "{\"count\":7}").status());
        assertEquals(HTTP_NOT_FOUND, request("GET", "/api/echo/example/extra", bearer, "").status());
        assertEquals(HTTP_BAD_METHOD, request("DELETE", "/api/echo/example", bearer, "").status());
    }

    @Test
    void networkNameCanBeSavedReadAndClearedWithoutEnablingTracking() throws Exception {
        grid = TestGridFixtures.grid(1);
        StableKey key = GRID_IDENTITIES.getKey(grid);
        String path = "/api/grids/" + key + "/settings";
        String headers = "Authorization: Bearer valid\r\nContent-Type: application/json\r\n";
        Reply saved = request("PATCH", path, headers, "{\"name\":\"  Factory  \"}");
        assertEquals(HTTP_OK, saved.status());
        assertEquals(
            "Factory",
            saved.json()
                .getAsJsonObject("data")
                .get("name")
                .getAsString());
        assertFalse(
            saved.json()
                .getAsJsonObject("data")
                .get("isTracked")
                .getAsBoolean());
        assertEquals(
            "Factory",
            request("GET", path, headers, "").json()
                .getAsJsonObject("data")
                .get("name")
                .getAsString());
        Reply unchanged = request("PATCH", path, headers, "{\"isTracked\":true}");
        assertEquals(
            "Factory",
            unchanged.json()
                .getAsJsonObject("data")
                .get("name")
                .getAsString());
        Reply cleared = request("PATCH", path, headers, "{\"name\":\"\"}");
        assertEquals(
            "",
            cleared.json()
                .getAsJsonObject("data")
                .get("name")
                .getAsString());
        assertTrue(
            cleared.json()
                .getAsJsonObject("data")
                .get("isTracked")
                .getAsBoolean());
    }

    @ParameterizedTest
    @ValueSource(
        strings = { "null", "true", "123", "[]", "{}", "\"bad\\nname\"", "\"\\tname\"", "\"name\\u0000\"",
            "\"name\\u007f\"", "\"name\\u0085\"", "\"name\\u009f\"" })
    void invalidNameRejectsTheWholeSettingsUpdate(String nameJson) throws Exception {
        grid = TestGridFixtures.grid(1);
        StableKey key = GRID_IDENTITIES.getKey(grid);
        String path = "/api/grids/" + key + "/settings";
        String headers = "Authorization: Bearer valid\r\nContent-Type: application/json\r\n";
        assertEquals(HTTP_OK, request("PATCH", path, headers, "{\"name\":\"Factory\"}").status());
        Reply invalid = request("PATCH", path, headers, "{\"isTracked\":true,\"name\":" + nameJson + "}");
        assertEquals(HTTP_BAD_REQUEST, invalid.status());
        JsonObject settings = request("GET", path, headers, "").json()
            .getAsJsonObject("data");
        assertEquals(
            "Factory",
            settings.get("name")
                .getAsString());
        assertFalse(
            settings.get("isTracked")
                .getAsBoolean());
    }

    @Test
    void nameTrimsUnicodeWhitespaceAndLimitsUtf16UnitsBeforeMutating() throws Exception {
        grid = TestGridFixtures.grid(1);
        StableKey key = GRID_IDENTITIES.getKey(grid);
        String path = "/api/grids/" + key + "/settings";
        String headers = "Authorization: Bearer valid\r\nContent-Type: application/json\r\n";
        String limit = String.join("", Collections.nCopies(64, "\ud83d\ude80"));
        JsonObject input = new JsonObject();
        input.addProperty("name", "\u00a0\u2003\ufeff" + limit + "\u2028\u2029\u3000");
        Reply saved = request("PATCH", path, headers, input.toString());
        assertEquals(HTTP_OK, saved.status());
        assertEquals(
            limit,
            saved.json()
                .getAsJsonObject("data")
                .get("name")
                .getAsString());
        input.addProperty("name", limit + "a");
        input.addProperty("isTracked", true);
        assertEquals(HTTP_BAD_REQUEST, request("PATCH", path, headers, input.toString()).status());
        JsonObject settings = request("GET", path, headers, "").json()
            .getAsJsonObject("data");
        assertEquals(
            limit,
            settings.get("name")
                .getAsString());
        assertFalse(
            settings.get("isTracked")
                .getAsBoolean());
    }

    @Test
    @Tag(SQLITE)
    void craftingRetentionIsIndependentDurableAndValidatesBeforeMutation() throws Exception {
        grid = TestGridFixtures.grid(1);
        StableKey key = GRID_IDENTITIES.getKey(grid);
        assertNotNull(key);
        String path = "/api/grids/" + key + "/settings";
        String headers = "Authorization: Bearer valid\r\nContent-Type: application/json\r\n";
        JsonObject initial = request("GET", path, headers, "").json()
            .getAsJsonObject("data");
        int max = initial.getAsJsonObject("craftingLimits")
            .getAsJsonObject("historyRetentionDays")
            .get("max")
            .getAsInt();
        Reply saved = request("PATCH", path, headers, "{\"craftingHistoryRetentionDays\":" + max + "}");
        assertEquals(HTTP_OK, saved.status());
        JsonObject current = saved.json()
            .getAsJsonObject("data");
        assertEquals(
            max,
            current.get("craftingHistoryRetentionDays")
                .getAsInt());
        assertEquals(initial.get("historyRetentionDays"), current.get("historyRetentionDays"));
        assertFalse(
            current.get("isTracked")
                .getAsBoolean());
        GridPersistentData restored = new WorldGridStore(worlds.database(TestGridFixtures.Worlds.source(gridSave)))
            .load(
                TestGridFixtures.Worlds.source(gridSave)
                    .toPath())
            .get(key);
        assertNotNull(restored);
        assertEquals(
            max,
            restored.getSettings()
                .getCraftingHistoryRetentionDays());
        for (String invalid : new String[] { "null", "0", Integer.toString(max + 1), "1.5", "\"7\"", "{}" }) {
            assertEquals(
                HTTP_BAD_REQUEST,
                request("PATCH", path, headers, "{\"isTracked\":true,\"craftingHistoryRetentionDays\":" + invalid + "}")
                    .status());
        }
        JsonObject unchanged = request("GET", path, headers, "").json()
            .getAsJsonObject("data");
        assertFalse(
            unchanged.get("isTracked")
                .getAsBoolean());
        assertEquals(
            max,
            unchanged.get("craftingHistoryRetentionDays")
                .getAsInt());
        ConfigSettings.CraftingHistory tighter = new ConfigSettings.CraftingHistory();
        tighter.historyRetentionDays = new ConfigSettings.Range(1, 3, 2);
        assertTrue(
            worlds.database(TestGridFixtures.Worlds.source(gridSave))
                .applyPolicy(Config.INSTANCE.resourceHistory, tighter));
        JsonObject clamped = request("GET", path, headers, "").json()
            .getAsJsonObject("data");
        assertEquals(
            3,
            clamped.get("craftingHistoryRetentionDays")
                .getAsInt());
        assertEquals(
            3,
            clamped.getAsJsonObject("craftingLimits")
                .getAsJsonObject("historyRetentionDays")
                .get("max")
                .getAsInt());
    }

    @Test
    @Tag(SQLITE)
    void machineCraftingSettingIsOptionalValidatedAndDurableWithoutMasterTracking() throws Exception {
        grid = TestGridFixtures.grid(1);
        StableKey key = GRID_IDENTITIES.getKey(grid);
        assertNotNull(key);
        String path = "/api/grids/" + key + "/settings";
        String headers = "Authorization: Bearer valid\r\nContent-Type: application/json\r\n";
        JsonObject initial = request("GET", path, headers, "").json()
            .getAsJsonObject("data");
        assertTrue(initial.has("trackMachineCrafting"));
        assertFalse(
            initial.get("trackMachineCrafting")
                .getAsBoolean());
        Reply saved = request("PATCH", path, headers, "{\"trackMachineCrafting\":true}");
        assertEquals(HTTP_OK, saved.status());
        assertTrue(
            saved.json()
                .getAsJsonObject("data")
                .get("trackMachineCrafting")
                .getAsBoolean());
        assertFalse(
            saved.json()
                .getAsJsonObject("data")
                .get("isTracked")
                .getAsBoolean());
        GridPersistentData restored = worlds.registry(
            gridSave.toPath()
                .resolve("ae2webintegration/grid-identities.json")
                .toFile())
            .getPersistentData(key);
        assertNotNull(restored);
        assertTrue(
            restored.getSettings()
                .isTrackMachineCrafting());
        for (String invalid : new String[] { "null", "1", "\"true\"", "{}" }) {
            assertEquals(
                HTTP_BAD_REQUEST,
                request("PATCH", path, headers, "{\"isTracked\":true,\"trackMachineCrafting\":" + invalid + "}")
                    .status());
        }
        JsonObject unchanged = request("GET", path, headers, "").json()
            .getAsJsonObject("data");
        assertFalse(
            unchanged.get("isTracked")
                .getAsBoolean());
        assertTrue(
            unchanged.get("trackMachineCrafting")
                .getAsBoolean());
        Reply omitted = request("PATCH", path, headers, "{\"isTracked\":true}");
        assertEquals(HTTP_OK, omitted.status());
        assertTrue(
            omitted.json()
                .getAsJsonObject("data")
                .get("trackMachineCrafting")
                .getAsBoolean());
        Reply cleared = request("PATCH", path, headers, "{\"trackMachineCrafting\":false}");
        assertEquals(HTTP_OK, cleared.status());
        assertFalse(
            cleared.json()
                .getAsJsonObject("data")
                .get("trackMachineCrafting")
                .getAsBoolean());
    }

    @Test
    @Tag(SQLITE)
    void standingOrdersSettingIsOptionalValidatedAndDurable() throws Exception {
        grid = TestGridFixtures.grid(1);
        StableKey key = GRID_IDENTITIES.getKey(grid);
        assertNotNull(key);
        String path = "/api/grids/" + key + "/settings";
        String headers = "Authorization: Bearer owner\r\nContent-Type: application/json\r\n";
        String stranger = "Authorization: Bearer stranger\r\nContent-Type: application/json\r\n";
        assertEquals(HTTP_FORBIDDEN, request("PATCH", path, stranger, "{\"standingOrdersEnabled\":false}").status());
        JsonObject initial = request("GET", path, headers, "").json()
            .getAsJsonObject("data");
        assertTrue(
            initial.get("standingOrdersEnabled")
                .getAsBoolean());
        Reply disabled = request("PATCH", path, headers, "{\"standingOrdersEnabled\":false}");
        assertEquals(HTTP_OK, disabled.status());
        assertFalse(
            disabled.json()
                .getAsJsonObject("data")
                .get("standingOrdersEnabled")
                .getAsBoolean());
        GridPersistentData restored = worlds.registry(
            gridSave.toPath()
                .resolve("ae2webintegration/grid-identities.json")
                .toFile())
            .getPersistentData(key);
        assertNotNull(restored);
        assertFalse(
            restored.getSettings()
                .isStandingOrdersEnabled());
        for (String invalid : new String[] { "null", "1", "\"true\"", "{}" }) {
            assertEquals(
                HTTP_BAD_REQUEST,
                request("PATCH", path, headers, "{\"isTracked\":true,\"standingOrdersEnabled\":" + invalid + "}")
                    .status());
        }
        JsonObject unchanged = request("PATCH", path, headers, "{\"isTracked\":true}").json()
            .getAsJsonObject("data");
        assertTrue(
            unchanged.get("isTracked")
                .getAsBoolean());
        assertFalse(
            unchanged.get("standingOrdersEnabled")
                .getAsBoolean());
        Reply enabled = request("PATCH", path, headers, "{\"standingOrdersEnabled\":true}");
        assertEquals(HTTP_OK, enabled.status());
        assertTrue(
            enabled.json()
                .getAsJsonObject("data")
                .get("standingOrdersEnabled")
                .getAsBoolean());
    }

    @Test
    @Tag(SQLITE)
    void storageHistorySettingIsIndependentAndPersists() throws Exception {
        grid = TestGridFixtures.grid(1);
        StableKey key = GRID_IDENTITIES.getKey(grid);
        assertNotNull(key);
        String path = "/api/grids/" + key + "/settings";
        String headers = "Authorization: Bearer valid\r\nContent-Type: application/json\r\n";
        Reply saved = request("PATCH", path, headers, "{\"isStorageTracked\":true}");
        assertEquals(HTTP_OK, saved.status());
        JsonObject settings = saved.json()
            .getAsJsonObject("data");
        assertTrue(
            settings.get("isStorageTracked")
                .getAsBoolean());
        assertFalse(
            settings.get("isTracked")
                .getAsBoolean());
        Path file = gridSave.toPath()
            .resolve("ae2webintegration/grid-identities.json");
        GridPersistentData restored = worlds.registry(file.toFile())
            .getPersistentData(key);
        assertNotNull(restored);
        JsonObject loaded = new Gson().toJsonTree(restored.getSettings())
            .getAsJsonObject();
        assertTrue(
            loaded.get("isStorageTracked")
                .getAsBoolean());
        assertEquals(HTTP_BAD_REQUEST, request("PATCH", path, headers, "{\"isStorageTracked\":null}").status());
        assertEquals(HTTP_OK, request("PATCH", path, headers, "{\"isTracked\":true}").status());
        JsonObject current = request("GET", path, headers, "").json()
            .getAsJsonObject("data");
        assertTrue(
            current.get("isStorageTracked")
                .getAsBoolean());
        assertTrue(
            current.get("isTracked")
                .getAsBoolean());
    }

    @Test
    @Tag(SQLITE)
    void deviceFlowOptInPersistsIndependentlyWhileFlowIsPaused() throws Exception {
        grid = TestGridFixtures.grid(1);
        StableKey key = GRID_IDENTITIES.getKey(grid);
        assertNotNull(key);
        String path = "/api/grids/" + key + "/settings";
        String headers = "Authorization: Bearer valid\r\nContent-Type: application/json\r\n";
        JsonObject initial = request("GET", path, headers, "").json()
            .getAsJsonObject("data");
        assertFalse(
            initial.get("deviceFlowTracked")
                .getAsBoolean());
        assertEquals(HTTP_BAD_REQUEST, request("PATCH", path, headers, "{\"deviceFlowTracked\":null}").status());
        assertEquals(HTTP_OK, request("PATCH", path, headers, "{\"deviceFlowTracked\":true}").status());
        Path file = gridSave.toPath()
            .resolve("ae2webintegration/grid-identities.json");
        GridPersistentData restored = worlds.registry(file.toFile())
            .getPersistentData(key);
        assertNotNull(restored);
        GridSettingsData settings = restored.getSettings();
        assertFalse(settings.isFlowTracked());
        assertTrue(settings.isDeviceFlowTracked());
        assertFalse(settings.isDefault());
        assertTrue(
            settings.copy()
                .isDeviceFlowTracked());
        assertEquals(HTTP_OK, request("PATCH", path, headers, "{\"isFlowTracked\":true}").status());
        JsonObject paused = request("PATCH", path, headers, "{\"isFlowTracked\":false}").json()
            .getAsJsonObject("data");
        assertTrue(
            paused.get("deviceFlowTracked")
                .getAsBoolean());
    }

    @Test
    @Tag(SQLITE)
    void flowAndStockSettingsPersistIndependentlyAndInvalidIntervalsDoNotPartiallyApply() throws Exception {
        grid = TestGridFixtures.grid(1);
        StableKey key = GRID_IDENTITIES.getKey(grid);
        assertNotNull(key);
        String path = "/api/grids/" + key + "/settings";
        String headers = "Authorization: Bearer valid\r\nContent-Type: application/json\r\n";
        Reply saved = request("PATCH", path, headers, "{\"isFlowTracked\":true,\"stockSampleIntervalSeconds\":60}");
        assertEquals(HTTP_OK, saved.status());
        JsonObject data = saved.json()
            .getAsJsonObject("data");
        assertTrue(
            data.get("isFlowTracked")
                .getAsBoolean());
        assertFalse(
            data.get("isStorageTracked")
                .getAsBoolean());
        assertFalse(
            data.get("isTracked")
                .getAsBoolean());
        assertEquals(
            60,
            data.get("stockSampleIntervalSeconds")
                .getAsInt());
        assertEquals(HTTP_OK, request("PATCH", path, headers, "{\"isStorageTracked\":true}").status());
        for (String invalid : new String[] { "0", "-1", "86401", "1.5", "null" }) {
            assertEquals(
                HTTP_BAD_REQUEST,
                request(
                    "PATCH",
                    path,
                    headers,
                    "{\"isFlowTracked\":false,\"name\":\"Invalid update\",\"stockSampleIntervalSeconds\":" + invalid
                        + "}")
                    .status());
        }
        JsonObject current = request("GET", path, headers, "").json()
            .getAsJsonObject("data");
        assertTrue(
            current.get("isFlowTracked")
                .getAsBoolean());
        assertTrue(
            current.get("isStorageTracked")
                .getAsBoolean());
        assertEquals(
            "",
            current.get("name")
                .getAsString());
        assertEquals(
            60,
            current.get("stockSampleIntervalSeconds")
                .getAsInt());
        Path file = gridSave.toPath()
            .resolve("ae2webintegration/grid-identities.json");
        GridPersistentData restored = worlds.registry(file.toFile())
            .getPersistentData(key);
        assertNotNull(restored);
        JsonObject loaded = new Gson().toJsonTree(restored.getSettings())
            .getAsJsonObject();
        assertTrue(
            loaded.get("isFlowTracked")
                .getAsBoolean());
        assertEquals(
            60,
            loaded.get("stockSampleIntervalSeconds")
                .getAsInt());
    }

    @Test
    void namingAndMachineCraftingUseExistingGridAuthorizationAndCsrfProtection() throws Exception {
        grid = TestGridFixtures.grid(1);
        StableKey key = GRID_IDENTITIES.getKey(grid);
        String path = "/api/grids/" + key + "/settings";
        String json = "Content-Type: application/json\r\n";
        String body = "{\"name\":\"Factory\",\"isTracked\":true,\"trackMachineCrafting\":true}";
        assertEquals(HTTP_UNAUTHORIZED, request("PATCH", path, json, body).status());
        assertEquals(
            HTTP_FORBIDDEN,
            request("PATCH", path, "Authorization: Bearer stranger\r\n" + json, body).status());
        assertEquals(
            HTTP_FORBIDDEN,
            request("PATCH", path, "Cookie: authenticationToken=valid\r\n" + json, body).status());
        String ownerHeaders = "Authorization: Bearer owner\r\n" + json;
        JsonObject initial = request("GET", path, ownerHeaders, "").json()
            .getAsJsonObject("data");
        assertFalse(
            initial.get("trackMachineCrafting")
                .getAsBoolean());
        assertEquals(
            "",
            initial.get("name")
                .getAsString());
        assertFalse(
            initial.get("isTracked")
                .getAsBoolean());
        assertEquals(HTTP_OK, request("PATCH", path, ownerHeaders, body).status());
        grid.withoutSources();
        assertEquals(
            HTTP_FORBIDDEN,
            request("PATCH", path, ownerHeaders, "{\"name\":\"Changed\",\"trackMachineCrafting\":false}").status());
        JsonObject current = request("GET", path, "Authorization: Bearer valid\r\n", "").json()
            .getAsJsonObject("data");
        assertTrue(
            current.get("trackMachineCrafting")
                .getAsBoolean());
        assertEquals(
            "Factory",
            current.get("name")
                .getAsString());
        assertTrue(
            current.get("isTracked")
                .getAsBoolean());
    }

    @Test
    void nameKeepsMongolianVowelSeparatorOnEverySupportedJavaRuntime() throws Exception {
        grid = TestGridFixtures.grid(1);
        StableKey key = GRID_IDENTITIES.getKey(grid);
        Reply response = request(
            "PATCH",
            "/api/grids/" + key + "/settings",
            "Authorization: Bearer valid\r\nContent-Type: application/json\r\n",
            "{\"name\":\"\u180eFactory\u180e\"}");
        assertEquals(HTTP_OK, response.status());
        assertEquals(
            "\u180eFactory\u180e",
            response.json()
                .getAsJsonObject("data")
                .get("name")
                .getAsString());
    }

    @Test
    @Tag(SQLITE)
    void failedNameSaveReturnsErrorAndRetryAfterRestartPersists() throws Exception {
        grid = TestGridFixtures.grid(1);
        StableKey key = GRID_IDENTITIES.getKey(grid);
        GRID_IDENTITIES.saveIfDirty();
        String path = "/api/grids/" + key + "/settings";
        String headers = "Authorization: Bearer valid\r\nContent-Type: application/json\r\n";
        Path file = gridSave.toPath()
            .resolve("ae2webintegration/grid-identities.json");
        worlds.close(file.toFile());
        String body = "{\"name\":\"Factory\"}";
        assertEquals(HTTP_INTERNAL_ERROR, request("PATCH", path, headers, body).status());
        GridPersistentData unsaved = worlds.registry(file.toFile())
            .getPersistentData(key);
        assertNotNull(unsaved);
        assertEquals(
            "",
            unsaved.getSettings()
                .getName());
        worlds.initialize(gridSave);
        GRID_IDENTITIES.controllerValidated(grid);
        assertEquals(HTTP_OK, request("PATCH", path, headers, body).status());
        worlds.initialize(gridSave);
        grid = TestGridFixtures.grid(1);
        JsonObject loaded = request("GET", path, headers, "").json()
            .getAsJsonObject("data");
        assertEquals(
            "Factory",
            loaded.get("name")
                .getAsString());
        assertFalse(
            loaded.get("isTracked")
                .getAsBoolean());
    }

    private Reply request(String method, String path, String headers, String body) throws Exception {
        try (Socket socket = new Socket(
            InetAddress.getLoopbackAddress(),
            server.getAddress()
                .getPort())) {
            socket.setSoTimeout(3000);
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
            return new Gson().fromJson(body, JsonObject.class);
        }
    }
}
