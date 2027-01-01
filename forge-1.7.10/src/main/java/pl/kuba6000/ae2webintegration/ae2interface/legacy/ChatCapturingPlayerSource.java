package pl.kuba6000.ae2webintegration.ae2interface.legacy;

import net.minecraft.world.World;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import appeng.api.networking.security.IActionHost;
import appeng.api.networking.security.PlayerSource;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEActionSource;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGridNode;

/** Keeps the legacy chat-error channel local to the platform adapter instead of the shared core API. */
public final class ChatCapturingPlayerSource extends PlayerSource implements IAEActionSource {

    private final ChatCapturingFakePlayer capturingPlayer;

    public ChatCapturingPlayerSource(ChatCapturingFakePlayer player, IActionHost actionHost) {
        super(player, actionHost);
        this.capturingPlayer = player;
    }

    // AE2 borrows a host for grid context. No physical device initiated the web request.
    @Override
    public @Nullable IAEGridNode web$getMachineNode(@NotNull IAEGrid grid) {
        return null;
    }

    public void clearLastMessage() {
        capturingPlayer.clearLastMessage();
    }

    public String takeLastMessage() {
        return capturingPlayer.takeLastMessage();
    }

    public boolean isForWorld(World world) {
        return capturingPlayer.worldObj == world;
    }

    public void dispose() {
        capturingPlayer.dispose();
    }
}
