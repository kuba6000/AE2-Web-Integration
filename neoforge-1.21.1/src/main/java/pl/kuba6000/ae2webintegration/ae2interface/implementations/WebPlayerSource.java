package pl.kuba6000.ae2webintegration.ae2interface.implementations;

import net.minecraft.world.entity.player.Player;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import appeng.api.networking.security.IActionHost;
import appeng.me.helpers.PlayerSource;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEActionSource;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGridNode;

public final class WebPlayerSource extends PlayerSource implements IAEActionSource {

    public WebPlayerSource(@NotNull Player player, @Nullable IActionHost host) {
        super(player, host);
    }

    // AE2 borrows a host for grid context. No physical device initiated the web request.
    @Override
    public @Nullable IAEGridNode web$getMachineNode(@NotNull IAEGrid grid) {
        return null;
    }
}
