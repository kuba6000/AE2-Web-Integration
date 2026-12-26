package pl.kuba6000.ae2webintegration.core.api;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

import pl.kuba6000.ae2webintegration.core.identity.StableKey;

/**
 * Who requested a crafting job.
 * 
 * @param source    player, native automation, web submission without a Minecraft identity, or a standing order
 * @param player    Minecraft UUID and last observed name; present only for PLAYER
 * @param orderKey  key of the standing order; present only for STANDING_ORDER
 * @param orderName name of the standing order when the job was submitted; present only for STANDING_ORDER
 */
@Desugar
public record CraftingRequester(@NotNull Source source, @Nullable PlayerIdentity player, @Nullable StableKey orderKey,
    @Nullable String orderName) {

    public enum Source {
        PLAYER,
        AUTOMATION,
        WEB,
        STANDING_ORDER
    }

    public static @NotNull CraftingRequester player(@NotNull PlayerIdentity player) {
        return new CraftingRequester(Source.PLAYER, player, null, null);
    }

    public static @NotNull CraftingRequester automation() {
        return new CraftingRequester(Source.AUTOMATION, null, null, null);
    }

    public static @NotNull CraftingRequester web() {
        return new CraftingRequester(Source.WEB, null, null, null);
    }

    public static @NotNull CraftingRequester standingOrder(@NotNull StableKey orderKey, @NotNull String orderName) {
        return new CraftingRequester(Source.STANDING_ORDER, null, orderKey, orderName);
    }
}
