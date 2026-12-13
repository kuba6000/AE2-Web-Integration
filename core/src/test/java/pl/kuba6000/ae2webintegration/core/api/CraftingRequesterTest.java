package pl.kuba6000.ae2webintegration.core.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static pl.kuba6000.ae2webintegration.core.CompatibilityTags.GSON;
import static pl.kuba6000.ae2webintegration.core.utils.GSONUtils.GSON_BUILDER;

import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

import pl.kuba6000.ae2webintegration.core.identity.StableKey;

@SuppressWarnings("PMD.AvoidMagicNumbers") // Arbitrary fixture values.
class CraftingRequesterTest {

    private final PlayerIdentity alice = new PlayerIdentity(new UUID(0, 1), "Alice");
    private final StableKey orderKey = StableKey.random();

    @Test
    void standingOrderCarriesTheOrderIdentityAndNoPlayer() {
        CraftingRequester requester = CraftingRequester.standingOrder(orderKey, "Keep plastic");
        assertEquals(CraftingRequester.Source.STANDING_ORDER, requester.source());
        assertEquals(orderKey, requester.orderKey());
        assertEquals("Keep plastic", requester.orderName());
        assertNull(requester.player());
    }

    @Test
    void otherSourcesCarryNoOrderIdentity() {
        for (CraftingRequester requester : new CraftingRequester[] { CraftingRequester.player(alice),
            CraftingRequester.automation(), CraftingRequester.web() }) {
            assertNull(requester.orderKey());
            assertNull(requester.orderName());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "PLAYER", "AUTOMATION", "WEB", "STANDING_ORDER" })
    @Tag(GSON)
    void everySourceKeepsItsJsonShape(String name) {
        CraftingRequester.Source source = CraftingRequester.Source.valueOf(name);
        CraftingRequester requester = source == CraftingRequester.Source.PLAYER ? CraftingRequester.player(alice)
            : source == CraftingRequester.Source.STANDING_ORDER ? CraftingRequester.standingOrder(orderKey, "Order")
                : new CraftingRequester(source, null, null, null);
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

    @Test
    void sameRequesterComparesPlayersByUuidAndOrdersByKey() {
        PlayerIdentity renamed = new PlayerIdentity(alice.uuid, "Renamed");
        PlayerIdentity other = new PlayerIdentity(new UUID(0, 2), "Alice");
        StableKey otherKey = StableKey.random();
        assertTrue(
            CraftingRequester.player(alice)
                .isSameRequester(CraftingRequester.player(renamed)));
        assertFalse(
            CraftingRequester.player(alice)
                .isSameRequester(CraftingRequester.player(other)));
        assertTrue(
            CraftingRequester.standingOrder(orderKey, "Old")
                .isSameRequester(CraftingRequester.standingOrder(orderKey, "New")));
        assertFalse(
            CraftingRequester.standingOrder(orderKey, "Same")
                .isSameRequester(CraftingRequester.standingOrder(otherKey, "Same")));
        assertTrue(
            CraftingRequester.web()
                .isSameRequester(CraftingRequester.web()));
        assertTrue(
            CraftingRequester.automation()
                .isSameRequester(CraftingRequester.automation()));
        assertFalse(
            CraftingRequester.web()
                .isSameRequester(CraftingRequester.automation()));
        assertFalse(
            CraftingRequester.player(alice)
                .isSameRequester(CraftingRequester.standingOrder(orderKey, "Order")));
        assertFalse(
            CraftingRequester.standingOrder(orderKey, "Order")
                .isSameRequester(CraftingRequester.web()));
    }
}
