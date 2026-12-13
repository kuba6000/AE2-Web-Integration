package pl.kuba6000.ae2webintegration.bindings;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.ServiceLoader;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.TypeAdapter;

import pl.kuba6000.ae2webintegration.core.AE2Controller;
import pl.kuba6000.ae2webintegration.core.WebPrincipal;
import pl.kuba6000.ae2webintegration.core.ae2request.async.IAsyncRequest;
import pl.kuba6000.ae2webintegration.core.binding.BindingCatalog;
import pl.kuba6000.ae2webintegration.core.http.InputValues;

class HttpBindingProcessorTest {

    @TempDir
    Path directory;

    @Test
    void endpointDeclarationAloneGeneratesDefaultedQueryBinding() throws Exception {
        assertCompiles("  @QueryParam(\"limit\") int limit = 200;");
    }

    @Test
    void separatelyCompiledCatalogCanConstructAPackageAccessibleNestedEndpoint() throws Exception {
        Compilation result = compileSource(
            "package fixture;\n" + "import pl.kuba6000.ae2webintegration.core.http.contract.*;\n"
                + "import java.util.ServiceLoader;\n"
                + "import pl.kuba6000.ae2webintegration.core.http.*;\n"
                + "import pl.kuba6000.ae2webintegration.core.binding.BindingCatalog;\n"
                + "import pl.kuba6000.ae2webintegration.core.ae2request.async.IAsyncRequest;\n"
                + "class Owner {\n"
                + " @Endpoint(method=HttpMethod.GET,path=\"/api/nested\")\n"
                + " static final class Nested extends IAsyncRequest { public void handle() { done(); } }\n"
                + "}\n"
                + "public final class Example {\n"
                + " public static Object create() {\n"
                + "  for (BindingCatalog catalog : ServiceLoader.load(BindingCatalog.class, Example.class.getClassLoader())) {\n"
                + "   HttpBinding binding = catalog.get(Owner.Nested.class);\n"
                + "   if (binding != null) return binding.factory().get();\n"
                + "  }\n"
                + "  throw new AssertionError(\"No catalog binding\");\n"
                + " }\n"
                + "}");
        assertTrue(
            result.success(),
            result.diagnostics()
                .getDiagnostics()
                .toString());
        try (URLClassLoader loader = new URLClassLoader(
            new URL[] { directory.toUri()
                .toURL() },
            getClass().getClassLoader())) {
            Object request = loader.loadClass("fixture.Example")
                .getMethod("create")
                .invoke(null);
            assertInstanceOf(IAsyncRequest.class, request);
        }
    }

    @Test
    void compilesNestedBodyShapesWithOptionalMembers() throws Exception {
        assertCompiles(
            "  @Body Input input;\n" + "  public record Input(long quantity, @OptionalInput Details details) {}\n"
                + "  public record Details(boolean enabled, String name) {}");
    }

    @Test
    @SuppressWarnings("unchecked") // The generated lookup returns the adapter for this exact fixture type.
    void outputOnlyProjectionGeneratesAUsableCatalogWithoutAnyEndpoint() throws Exception {
        Compilation result = compileSource("""
            package fixture;
            import java.lang.annotation.Retention;
            import java.lang.annotation.RetentionPolicy;
            import pl.kuba6000.ae2webintegration.core.json.JsonProjection;
            public final class Example {
              @Retention(RetentionPolicy.RUNTIME)
              public @interface Hidden {}
              public static final class Value { public long amount = 7; @Hidden public String secret = "hidden"; }
              @JsonProjection(value=Value.class, excludeFieldsAnnotatedWith=Hidden.class)
              public record Projection(Value value) {}
            }
            """);
        assertTrue(
            result.success(),
            result.diagnostics()
                .getDiagnostics()
                .toString());
        try (URLClassLoader loader = new URLClassLoader(
            new URL[] { directory.toUri()
                .toURL() },
            getClass().getClassLoader())) {
            Class<?> wrapper = loader.loadClass("fixture.Example$Projection");
            Class<?> value = loader.loadClass("fixture.Example$Value");
            Object instance = wrapper.getConstructor(value)
                .newInstance(
                    value.getConstructor()
                        .newInstance());
            TypeAdapter<Object> adapter = null;
            for (BindingCatalog catalog : ServiceLoader.load(BindingCatalog.class, loader)) {
                TypeAdapter<?> candidate = catalog.adapter(wrapper);
                if (candidate != null) adapter = (TypeAdapter<Object>) candidate;
            }
            assertNotNull(adapter);
            JsonObject json = adapter.toJsonTree(instance)
                .getAsJsonObject();
            assertEquals(
                7L,
                json.get("amount")
                    .getAsLong());
            assertFalse(json.has("secret"));
            Object decoded = adapter.fromJsonTree(JsonParser.parseString("{\"amount\":9,\"secret\":\"bad\"}"));
            Object decodedValue = wrapper.getMethod("value")
                .invoke(decoded);
            assertEquals(
                9L,
                value.getField("amount")
                    .get(decodedValue));
            assertEquals(
                "hidden",
                value.getField("secret")
                    .get(decodedValue));
        }
    }

    @Test
    void generatedBodyBindingDecodesOnlyStrictValidShapes() throws Exception {
        assertCompiles(
            "  @Body Input input;\n"
                + "  public static final class Input { long quantity; @OptionalInput Details details; }\n"
                + "  public static final class Details { boolean enabled; @NotNull String name; }\n"
                + "  public long quantity() { return input.quantity; }");
        try (URLClassLoader loader = new URLClassLoader(
            new URL[] { directory.toUri()
                .toURL() },
            getClass().getClassLoader())) {
            Class<?> endpoint = loader.loadClass("fixture.Example");
            Object request = endpoint.getConstructor()
                .newInstance();
            Method bind = endpoint.getMethod("bind", InputValues.class);
            bind.invoke(request, inputs("{\"quantity\":7}"));
            assertEquals(
                7L,
                endpoint.getMethod("quantity")
                    .invoke(request));
            bind.invoke(request, inputs("{\"quantity\":8,\"details\":{\"enabled\":true,\"name\":\"example\"}}"));
            assertEquals(
                8L,
                endpoint.getMethod("quantity")
                    .invoke(request));
            for (String invalid : Arrays.asList(
                "{\"quantity\":\"7\"}",
                "{\"quantity\":1.5}",
                "{\"quantity\":9223372036854775808}",
                "{\"quantity\":7,\"other\":true}",
                "{\"quantity\":7,\"details\":null}",
                "{\"quantity\":7,\"details\":{\"enabled\":1,\"name\":\"x\"}}")) {
                InvocationTargetException failure = assertThrows(
                    InvocationTargetException.class,
                    () -> bind.invoke(request, inputs(invalid)),
                    invalid);
                assertInstanceOf(IllegalArgumentException.class, failure.getCause());
            }
        }
    }

    @Test
    void sharedJsonInputValidatesListsOfRecursiveObjectsAtEveryLevel() throws Exception {
        assertCompiles(
            "  @Body Node root;\n"
                + "  @JsonInput public static final class Node { @NotNull String type; @OptionalInput List<Node> children; @OptionalInput Node child; }\n"
                + "  public int children() { return root.children == null ? -1 : root.children.size(); }");
        try (URLClassLoader loader = new URLClassLoader(
            new URL[] { directory.toUri()
                .toURL() },
            getClass().getClassLoader())) {
            Class<?> endpoint = loader.loadClass("fixture.Example");
            Object request = endpoint.getConstructor()
                .newInstance();
            Method bind = endpoint.getMethod("bind", InputValues.class);
            bind.invoke(request, inputs("{\"type\":\"all\",\"children\":[]}"));
            assertEquals(
                0,
                endpoint.getMethod("children")
                    .invoke(request));
            bind.invoke(
                request,
                inputs(
                    "{\"type\":\"all\",\"children\":[{\"type\":\"any\",\"children\":[{\"type\":\"leaf\"}]},"
                        + "{\"type\":\"not\",\"child\":{\"type\":\"leaf\"}}]}"));
            assertEquals(
                2,
                endpoint.getMethod("children")
                    .invoke(request));
            for (String invalid : Arrays.asList(
                "{\"type\":\"all\",\"children\":null}",
                "{\"type\":\"all\",\"children\":{}}",
                "{\"type\":\"all\",\"children\":\"leaf\"}",
                "{\"type\":\"all\",\"children\":[1]}",
                "{\"type\":\"all\",\"children\":[[]]}",
                "{\"type\":\"all\",\"children\":[{}]}",
                "{\"type\":\"all\",\"children\":[{\"type\":\"leaf\",\"other\":1}]}",
                "{\"type\":\"all\",\"children\":[{\"type\":\"any\",\"children\":[{\"type\":5}]}]}")) {
                InvocationTargetException failure = assertThrows(
                    InvocationTargetException.class,
                    () -> bind.invoke(request, inputs(invalid)),
                    invalid);
                assertInstanceOf(IllegalArgumentException.class, failure.getCause());
            }
        }
    }

    @Test
    void rejectsListsOfScalarsAndEnumsAtCompilation() throws Exception {
        for (String member : Arrays
            .asList("List<String> names;", "List<Long> counts;", "List<Mode> modes;\n  public enum Mode { A }")) {
            Compilation result = compile("  @Body Input input;\n  public static final class Input { " + member + " }");
            assertFalse(result.success(), member);
            assertTrue(
                result.diagnostics()
                    .getDiagnostics()
                    .stream()
                    .anyMatch(
                        diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR && diagnostic.getMessage(null)
                            .contains("JSON lists must contain object types")),
                member);
        }
    }

    @Test
    void projectedBodyShapesExcludeMarkedFieldsRecursivelyWithoutChangingOrdinaryShapes() throws Exception {
        assertCompiles("""
              @Body Input input;
              public static final class Input { Projected projected; Source ordinary; }
              @Retention(RetentionPolicy.RUNTIME)
              @Target(ElementType.FIELD)
              public @interface Hidden {}
              @JsonProjection(value=Source.class, excludeFieldsAnnotatedWith=Hidden.class)
              public record Projected(Source value) {}
              public static final class Source { long amount; Nested child; @Hidden String secret; }
              public static final class Nested { boolean enabled; @Hidden String secret; }
              public long amount() { return input.ordinary.amount; }
            """);
        try (URLClassLoader loader = new URLClassLoader(
            new URL[] { directory.toUri()
                .toURL() },
            getClass().getClassLoader())) {
            Class<?> endpoint = loader.loadClass("fixture.Example");
            Object request = endpoint.getConstructor()
                .newInstance();
            Method bind = endpoint.getMethod("bind", InputValues.class);
            String projected = "{\"amount\":7,\"child\":{\"enabled\":true}}";
            String ordinary = "{\"amount\":8,\"child\":{\"enabled\":false,\"secret\":\"nested\"},\"secret\":\"root\"}";
            bind.invoke(request, inputs("{\"projected\":" + projected + ",\"ordinary\":" + ordinary + "}"));
            assertEquals(
                8L,
                endpoint.getMethod("amount")
                    .invoke(request));
            for (String invalid : Arrays.asList(
                "{\"projected\":" + projected.replace("\"amount\":7", "\"amount\":7,\"secret\":\"x\"")
                    + ",\"ordinary\":"
                    + ordinary
                    + "}",
                "{\"projected\":" + projected.replace("\"enabled\":true", "\"enabled\":true,\"secret\":\"x\"")
                    + ",\"ordinary\":"
                    + ordinary
                    + "}",
                "{\"projected\":" + projected + ",\"ordinary\":" + projected + "}",
                "{\"projected\":" + projected
                    + ",\"ordinary\":"
                    + ordinary.replace(",\"secret\":\"nested\"", "")
                    + "}")) {
                InvocationTargetException failure = assertThrows(
                    InvocationTargetException.class,
                    () -> bind.invoke(request, inputs(invalid)),
                    invalid);
                assertInstanceOf(IllegalArgumentException.class, failure.getCause());
            }
        }
    }

    @Test
    void rejectsNonObjectJsonProjectionTargetsAtCompilation() throws Exception {
        Compilation result = compile("""
              @Body Input input;
              @JsonProjection(value=int.class, excludeFieldsAnnotatedWith=Deprecated.class)
              public static final class Input {}
            """);
        assertFalse(result.success());
        assertTrue(
            result.diagnostics()
                .getDiagnostics()
                .stream()
                .anyMatch(
                    diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR && diagnostic.getMessage(null)
                        .contains("JsonProjection requires a class or record")));
    }

    @Test
    void rejectsJsonProjectionWithoutOneMatchingRecordComponent() throws Exception {
        Compilation result = compile("""
              @JsonProjection(value=Value.class, excludeFieldsAnnotatedWith=Deprecated.class)
              public record Projection(Value value, String extra) {}
              public static final class Value { long amount; }
            """);
        assertFalse(result.success());
        assertTrue(
            result.diagnostics()
                .getDiagnostics()
                .stream()
                .anyMatch(
                    diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR && diagnostic.getMessage(null)
                        .contains("one record component")));
    }

    @Test
    void rejectsJsonProjectionExclusionsWithoutRuntimeRetention() throws Exception {
        Compilation result = compile("""
              @Retention(RetentionPolicy.SOURCE)
              public @interface Hidden {}
              @JsonProjection(value=Value.class, excludeFieldsAnnotatedWith=Hidden.class)
              public record Projection(Value value) {}
              public static final class Value { long amount; }
            """);
        assertFalse(result.success());
        assertTrue(
            result.diagnostics()
                .getDiagnostics()
                .stream()
                .anyMatch(
                    diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR && diagnostic.getMessage(null)
                        .contains("RUNTIME retention")));
    }

    private InputValues inputs(String body) {
        return new InputValues(
            new AE2Controller.RequestContext(
                null,
                WebPrincipal.admin(),
                Collections.emptyMap(),
                JsonParser.parseString(body)
                    .getAsJsonObject()),
            "/api/example");
    }

    @Test
    void rejectsPrivateInputWithAFieldDiagnostic() throws Exception {
        Compilation result = compile("  @QueryParam(\"limit\") private int limit;");
        assertFalse(result.success());
        assertTrue(
            result.diagnostics()
                .getDiagnostics()
                .stream()
                .anyMatch(
                    diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR && diagnostic.getMessage(null)
                        .contains("accessible")
                        && diagnostic.getMessage(null)
                            .contains("limit")));
    }

    @Test
    void rejectsUnsupportedQueryTypesAtCompilation() throws Exception {
        Compilation result = compile("  @QueryParam(\"values\") List<String> values;");
        assertFalse(result.success());
        assertTrue(
            result.diagnostics()
                .getDiagnostics()
                .stream()
                .anyMatch(
                    diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR && diagnostic.getMessage(null)
                        .contains("Unsupported HTTP parameter type")));
    }

    @Test
    void rejectsAnInputWithConflictingTransportAnnotations() throws Exception {
        Compilation result = compile("  @QueryParam(\"value\") @PathParam(\"value\") int value;");
        assertFalse(result.success());
        assertTrue(
            result.diagnostics()
                .getDiagnostics()
                .stream()
                .anyMatch(
                    diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR && diagnostic.getMessage(null)
                        .contains("one transport annotation")));
    }

    private void assertCompiles(String inputs) throws Exception {
        Compilation result = compile(inputs);
        assertTrue(
            result.success(),
            result.diagnostics()
                .getDiagnostics()
                .toString());
    }

    private Compilation compile(String inputs) throws Exception {
        return compileSource(
            String.join(
                "\n",
                Arrays.asList(
                    "package fixture;",
                    "import java.lang.annotation.ElementType;",
                    "import java.lang.annotation.Retention;",
                    "import java.lang.annotation.RetentionPolicy;",
                    "import java.lang.annotation.Target;",
                    "import java.util.List;",
                    "import org.jetbrains.annotations.NotNull;",
                    "import pl.kuba6000.ae2webintegration.core.http.contract.*;",
                    "import pl.kuba6000.ae2webintegration.core.http.InputValues;",
                    "import pl.kuba6000.ae2webintegration.core.json.JsonInput;",
                    "import pl.kuba6000.ae2webintegration.core.json.JsonProjection;",
                    "import pl.kuba6000.ae2webintegration.core.ae2request.async.IAsyncRequest;",
                    "@Endpoint(method=HttpMethod.GET,path=\"/api/example\")",
                    "public final class Example extends IAsyncRequest {",
                    inputs,
                    "  public void bind(InputValues values) { Example_HttpBinding.bind(this, values); }",
                    "  public void handle() {}",
                    "}")));
    }

    private Compilation compileSource(String sourceText) throws Exception {
        Path source = directory.resolve("Example.java");
        Files.write(source, sourceText.getBytes(UTF_8));
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager files = compiler.getStandardFileManager(diagnostics, null, UTF_8)) {
            boolean compiled = compiler
                .getTask(
                    null,
                    files,
                    diagnostics,
                    Arrays.asList(
                        "-classpath",
                        System.getProperty("java.class.path"),
                        "-d",
                        directory.toString(),
                        "-processor",
                        "pl.kuba6000.ae2webintegration.bindings.HttpBindingProcessor",
                        "-Abindings.catalog=fixture.GeneratedBindings"),
                    null,
                    files.getJavaFileObjects(source.toFile()))
                .call();
            return new Compilation(compiled, diagnostics);
        }
    }

    private record Compilation(boolean success, DiagnosticCollector<JavaFileObject> diagnostics) {}
}
