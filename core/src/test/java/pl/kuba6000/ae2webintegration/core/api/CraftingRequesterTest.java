package pl.kuba6000.ae2webintegration.core.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static pl.kuba6000.ae2webintegration.core.CompatibilityTags.GSON;
import static pl.kuba6000.ae2webintegration.core.utils.GSONUtils.GSON_BUILDER;

import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

import pl.kuba6000.ae2webintegration.core.identity.StableKey;

@SuppressWarnings("PMD.AvoidMagicNumbers") // Arbitrary fixture values.
class CraftingRequesterTest {

    private final PlayerIdentity alice = new PlayerIdentity(new UUID(0, 1), "Alice");
    private final StableKey orderKey = StableKey.random();

    @ParameterizedTest
    @ValueSource(strings = { "PLAYER", "AUTOMATION", "WEB", "STANDING_ORDER" })
    @Tag(GSON)
    void everySourceKeepsItsJsonShape(String name) {
        CraftingRequester.Source source = CraftingRequester.Source.valueOf(name);
        CraftingRequester requester = switch (source) {
            case PLAYER -> CraftingRequester.player(alice);
            case STANDING_ORDER -> CraftingRequester.standingOrder(orderKey, "Order");
            case AUTOMATION -> CraftingRequester.automation();
            case WEB -> CraftingRequester.web();
        };
        Gson gson = GSON_BUILDER.create();
        JsonObject json = gson.toJsonTree(requester)
            .getAsJsonObject();
        assertEquals(
            name,
            json.get("source")
                .getAsString());
        assertEquals(
            source == CraftingRequester.Source.PLAYER,
            json.get("player")
                .isJsonObject());
        assertEquals(
            source == CraftingRequester.Source.STANDING_ORDER ? orderKey.toString() : null,
            json.get("orderKey")
                .isJsonNull() ? null
                    : json.get("orderKey")
                        .getAsString());
        assertEquals(
            source == CraftingRequester.Source.STANDING_ORDER ? "Order" : null,
            json.get("orderName")
                .isJsonNull() ? null
                    : json.get("orderName")
                        .getAsString());
    }
}
