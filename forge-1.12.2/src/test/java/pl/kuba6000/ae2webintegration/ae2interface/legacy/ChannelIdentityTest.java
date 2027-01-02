package pl.kuba6000.ae2webintegration.ae2interface.legacy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;

import appeng.api.config.FuzzyMode;
import appeng.api.storage.IStorageChannel;
import appeng.api.storage.channels.IFluidStorageChannel;
import appeng.api.storage.channels.IItemStorageChannel;
import appeng.api.storage.data.IItemList;
import appeng.core.api.ApiStorage;
import appeng.util.item.AEStack;
import io.netty.buffer.ByteBuf;
import pl.kuba6000.ae2webintegration.ae2interface.mixins.AE2.implementations.AEStackMixin;
import pl.kuba6000.ae2webintegration.core.api.AddonType;
import pl.kuba6000.ae2webintegration.core.identity.ItemIdentityRegistry;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.interfaces.IIdentityHolder;

class ChannelIdentityTest {

    @Test
    void builtInChannelsNeverSupplyAddonTypesEvenWithAnAlias() {
        ApiStorage storage = new ApiStorage();
        ChannelTypes types = new ChannelTypes();
        IItemStorageChannel items = storage.getStorageChannel(IItemStorageChannel.class);
        IFluidStorageChannel fluids = storage.getStorageChannel(IFluidStorageChannel.class);
        types.register(IItemStorageChannel.class, items);
        types.register(IFluidStorageChannel.class, fluids);
        assertNull(types.lookup(items));
        assertNull(types.lookup(fluids));
        types.register(items.getClass(), items);
        assertNull(types.lookup(items));
    }

    @Test
    void codecRejectionsReturnNullButCanonicalWriterErrorsPropagate() {
        ChannelTypes types = new ChannelTypes();
        Channel channel = new Channel(types);
        types.register(IEssentiaStorageChannel.class, channel);
        assertThrows(IllegalArgumentException.class, () -> new Aspect(channel, "\uD800").web$getKey());
        channel.writeFailure = true;
        assertNull(new Aspect(channel, "aer").web$getKey());
    }

    @Test
    void registryReusesNormalizedChannelCopiesAcrossOwnersAndReloadsByContract() {
        ChannelTypes types = new ChannelTypes();
        Channel channel = new Channel(types);
        Channel other = new Channel(types);
        types.register(IEssentiaStorageChannel.class, channel);
        types.register(OtherChannel.class, other);
        Aspect live = new Aspect(channel, "Aa").setStackSize(73).setCraftable(true).setCountRequestable(8);
        assertEquals(new AddonType(IEssentiaStorageChannel.class.getName(), "Essentia"), live.web$getAddonType());
        assertEquals("Essentia", live.web$getDisplayName());
        ItemIdentityRegistry registry = new ItemIdentityRegistry();
        IIdentityHolder first = new IIdentityHolder() {};
        IIdentityHolder second = new IIdentityHolder() {};
        StableKey key = registry.remember(first, live);
        assertNotNull(key);
        assertEquals(key, registry.remember(second, new Aspect(channel, "Aa")));
        assertEquals(1, channel.copies);
        assertEquals(1, channel.writes);
        assertEquals(key, live.web$getKey());
        assertEquals(73, live.getStackSize());
        assertTrue(live.isCraftable());
        assertEquals(8, live.getCountRequestable());
        StableKey collision = registry.remember(first, new Aspect(channel, "BB"));
        StableKey otherContract = registry.remember(first, new Aspect(other, "Aa"));
        assertNotNull(collision);
        assertNotNull(otherContract);
        assertNotEquals(key, collision);
        assertNotEquals(key, otherContract);

        NBTTagCompound saved = new NBTTagCompound();
        live.writeToNBT(saved);
        registry.clear();
        ChannelTypes reloaded = new ChannelTypes();
        Channel replacement = new Channel(reloaded);
        reloaded.register(OtherChannel.class, new Channel(reloaded));
        reloaded.register(IEssentiaStorageChannel.class, replacement);
        Aspect restored = replacement.createFromNBT(saved);
        assertNotNull(restored);
        assertEquals(key, registry.remember(first, restored));
    }

    @Test
    void missingAmbiguousAndLossyChannelsRemainDisplayOnly() {
        ChannelTypes types = new ChannelTypes();
        Channel channel = new Channel(types);
        Aspect live = new Aspect(channel, "aer");
        assertNull(live.web$getKey());
        types.register(IEssentiaStorageChannel.class, channel);
        channel.aliasedCopy = true;
        live.setStackSize(73);
        assertNull(live.web$getKey());
        assertEquals(73, live.getStackSize());
        channel.aliasedCopy = false;
        channel.lossy = true;
        assertNull(live.web$getKey());
        channel.lossy = false;
        types.register(OtherChannel.class, channel);
        assertNull(live.web$getKey());
        assertNull(live.web$getAddonType());
    }

    private interface IEssentiaStorageChannel extends IStorageChannel<Aspect> {}

    private interface OtherChannel extends IStorageChannel<Aspect> {}

    private static final class Channel implements IEssentiaStorageChannel, OtherChannel {

        final ChannelTypes types;
        int copies;
        int writes;
        boolean lossy;
        boolean aliasedCopy;
        boolean writeFailure;

        Channel(ChannelTypes types) {
            this.types = types;
        }

        @Override
        public Aspect createFromNBT(NBTTagCompound tag) {
            return new Aspect(this, lossy ? "" : tag.getString("Aspect")).setStackSize(tag.getLong("Count"))
                .setCraftable(tag.getBoolean("Craftable")).setCountRequestable(tag.getLong("Request"));
        }

        @Override
        public @NotNull IItemList<Aspect> createList() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Aspect createStack(@NotNull Object input) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Aspect readFromPacket(@NotNull ByteBuf input) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class Aspect extends AEStack<Aspect> implements AEStackMixin<Aspect> {

        final Channel channel;
        final String aspect;

        Aspect(Channel channel, String aspect) {
            this.channel = channel;
            this.aspect = aspect;
        }

        @Override
        public AddonType web$getAddonType() {
            return channel.types.lookup(channel);
        }

        @Override
        public Aspect copy() {
            channel.copies++;
            if (channel.aliasedCopy) return this;
            return new Aspect(channel, aspect).setStackSize(getStackSize()).setCraftable(isCraftable())
                .setCountRequestable(getCountRequestable());
        }

        @Override
        public void writeToNBT(NBTTagCompound tag) {
            if (channel.writeFailure) throw new IllegalArgumentException("Unencodable variant");
            channel.writes++;
            tag.setString("Aspect", aspect);
            tag.setLong("Count", getStackSize());
            tag.setBoolean("Craftable", isCraftable());
            tag.setLong("Request", getCountRequestable());
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Aspect && channel == ((Aspect) other).channel && aspect.equals(((Aspect) other).aspect);
        }

        @Override
        public int hashCode() {
            return aspect.hashCode();
        }

        @Override
        public Channel getChannel() {
            return channel;
        }

        @Override
        public ItemStack asItemStackRepresentation() {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean isFluid() {
            return false;
        }

        @Override
        public boolean isItem() {
            return false;
        }

        @Override
        protected boolean hasTagCompound() {
            return true;
        }

        @Override
        public void add(Aspect other) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean fuzzyComparison(Aspect other, FuzzyMode mode) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void writeToPacket(ByteBuf output) {
            throw new UnsupportedOperationException();
        }
    }
}
