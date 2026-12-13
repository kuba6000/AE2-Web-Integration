package pl.kuba6000.ae2webintegration.core.json;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonPrimitive;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

/** Old Gson convenience parsers enable lenient syntax. Requests and stored JSON require strict input. */
public final class StrictJson {

    // A guarded edit can nest nine containers: the body, expected, four condition levels and three group lists.
    // Leave room for the validator to report overly deep trees.
    private static final int MAX_NESTING = 16;

    private StrictJson() {}

    /** Reject duplicate keys, trailing input and excessive nesting before binding a typed object. */
    public static JsonObject readObject(String json) {
        try (JsonReader reader = new JsonReader(new StringReader(json))) {
            JsonObject object = readObject(reader, 0);
            if (reader.peek() != JsonToken.END_DOCUMENT) throw new JsonParseException("Trailing JSON input");
            return object;
        } catch (IOException | IllegalStateException | IllegalArgumentException exception) {
            throw new JsonParseException(exception);
        }
    }

    private static JsonObject readObject(JsonReader reader, int depth) throws IOException {
        if (depth >= MAX_NESTING) throw new JsonParseException("JSON nesting limit exceeded");
        JsonObject object = new JsonObject();
        reader.beginObject();
        while (reader.hasNext()) {
            String name = reader.nextName();
            if (object.has(name)) throw new JsonParseException("Duplicate JSON member: " + name);
            object.add(name, readValue(reader, depth));
        }
        reader.endObject();
        return object;
    }

    private static JsonArray readArray(JsonReader reader, int depth) throws IOException {
        if (depth >= MAX_NESTING) throw new JsonParseException("JSON nesting limit exceeded");
        JsonArray array = new JsonArray();
        reader.beginArray();
        while (reader.hasNext()) array.add(readValue(reader, depth));
        reader.endArray();
        return array;
    }

    /** Containers count toward the nesting bound; the typed binding decides which members may be lists. */
    private static JsonElement readValue(JsonReader reader, int depth) throws IOException {
        return switch (reader.peek()) {
            case BEGIN_OBJECT -> readObject(reader, depth + 1);
            case BEGIN_ARRAY -> readArray(reader, depth + 1);
            case STRING -> new JsonPrimitive(reader.nextString());
            case BOOLEAN -> new JsonPrimitive(reader.nextBoolean());
            case NUMBER -> new JsonPrimitive(new BigDecimal(reader.nextString()));
            case NULL -> {
                reader.nextNull();
                yield JsonNull.INSTANCE;
            }
            default -> throw new JsonParseException("Expected a JSON value");
        };
    }
}
