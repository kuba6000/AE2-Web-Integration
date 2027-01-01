package pl.kuba6000.ae2webintegration.ae2interface.mixins.AE2;

import org.jetbrains.annotations.NotNull;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import appeng.api.storage.IStorageChannel;
import appeng.core.api.ApiStorage;
import pl.kuba6000.ae2webintegration.ae2interface.legacy.ChannelTypes;

@Mixin(value = ApiStorage.class, remap = false)
public abstract class ApiStorageMixin implements ChannelTypes.Provider {

    @Unique
    private final ChannelTypes web$channelTypes = new ChannelTypes();

    @Inject(method = "registerStorageChannel", at = @At("RETURN"))
    private void web$registered(Class<?> contract, IStorageChannel<?> channel, CallbackInfo callback) {
        web$channelTypes.register(contract, channel);
    }

    @Override
    public @NotNull ChannelTypes web$getChannelTypes() {
        return web$channelTypes;
    }
}
