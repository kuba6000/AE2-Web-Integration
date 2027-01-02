package pl.kuba6000.ae2webintegration.ae2interface.legacy;

import java.util.IdentityHashMap;
import java.util.Map;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import appeng.api.storage.IStorageChannel;
import appeng.api.storage.channels.IFluidStorageChannel;
import appeng.api.storage.channels.IItemStorageChannel;
import pl.kuba6000.ae2webintegration.core.api.AddonType;

/** Reverse index for one UEL storage API. Registration is append-only during mod initialization. */
public final class ChannelTypes {

    public interface Provider {

        @NotNull
        ChannelTypes web$getChannelTypes();
    }

    private final Map<IStorageChannel<?>, AddonType> types = new IdentityHashMap<>();

    public void register(@NotNull Class<?> contract, @NotNull IStorageChannel<?> channel) {
        // Several registered contracts can refer to the same instance. Neither has precedence.
        if (types.containsKey(channel) || contract == IItemStorageChannel.class
            || contract == IFluidStorageChannel.class
            || contract.isAnonymousClass()
            || contract.isLocalClass()
            || contract.isSynthetic()) {
            types.put(channel, null);
            return;
        }
        String label = contract.getSimpleName()
            .replaceFirst("^I(?=[A-Z])", "")
            .replaceFirst("StorageChannel$", "");
        types.put(channel, AddonType.of(contract.getName(), label));
    }

    public @Nullable AddonType lookup(@Nullable IStorageChannel<?> channel) {
        return types.get(channel);
    }
}
