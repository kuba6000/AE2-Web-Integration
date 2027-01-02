package pl.kuba6000.ae2webintegration.core.identity;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;

import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEKey;
import pl.kuba6000.ae2webintegration.core.interfaces.IIdentityHolder;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceDescriptor;

/** Shared identities. All operations except getDescription run on the server thread. */
public final class ItemIdentityRegistry {

    private static final Logger LOG = LogManager.getLogger("ae2webintegration");
    private static final long WARNING_INTERVAL = TimeUnit.MINUTES.toNanos(1);
    private final LongSupplier clock;
    private final Consumer<String> warning;
    private long nextWarning;

    public ItemIdentityRegistry() {
        this(
            System::nanoTime,
            type -> LOG.warn(
                "Skipping resource without a safe stable identity ({}). Further warnings suppressed for one minute.",
                type));
    }

    ItemIdentityRegistry(LongSupplier clock, Consumer<String> warning) {
        this.clock = clock;
        this.warning = warning;
        nextWarning = clock.getAsLong();
    }

    /** One warning per registry per minute, without retaining native data or formatting arbitrary addon payloads. */
    public void reportUnsupported(@NotNull IAEKey resource) {
        long now = clock.getAsLong();
        if (now - nextWarning < 0) return;
        nextWarning = now + WARNING_INTERVAL;
        warning.accept(
            resource.getClass()
                .getName());
    }

    // Values must not refer back to their owner: that would defeat the weak owner key.
    private final Cache<IIdentityHolder, Map<StableKey, Entry>> owners = CacheBuilder.newBuilder()
        .weakKeys()
        .build();
    private final Cache<StableKey, Entry> entries = CacheBuilder.newBuilder()
        .weakValues()
        .build();
    private final Cache<IAEKey, Entry> reverse = CacheBuilder.newBuilder()
        .weakValues()
        .build();
    // Remember observed conflicts until world teardown, without retaining native resource data.
    private final Set<StableKey> ambiguous = new HashSet<>();

    /** Retain an encodable identity until the next owner snapshot; known unsupported resources return null. */
    public @Nullable StableKey remember(@NotNull IIdentityHolder owner, @NotNull IAEKey resource) {
        Entry entry = findOrCreate(resource);
        if (entry == null) return null;
        owners.asMap()
            .computeIfAbsent(owner, ignored -> new HashMap<>())
            .put(entry.key, entry);
        return entry.key;
    }

    /** Release one owner's need without invalidating another owner or an in-progress listing. */
    public void release(@NotNull IIdentityHolder owner, @NotNull StableKey key) {
        Map<StableKey, Entry> retained = owners.getIfPresent(owner);
        if (retained != null) retained.remove(key);
    }

    /** End an owner's lifetime without invalidating another owner or an in-progress listing. */
    public void release(@NotNull IIdentityHolder owner) {
        owners.invalidate(owner);
    }

    /** Start a replacement list; the previous list stays owned until commit succeeds. */
    public @NotNull Listing beginListing(@NotNull IIdentityHolder owner) {
        return new Listing(owner);
    }

    /** Resolve the optional base variant once per retained identity, including absence or normalization failure. */
    public @Nullable StableKey resolveBaseKey(@NotNull StableKey key) {
        if (ambiguous.contains(key)) throw new Ambiguous(key);
        Entry entry = entries.getIfPresent(key);
        if (entry == null) return null;
        return resolveBaseKey(entry);
    }

    private static @Nullable StableKey resolveBaseKey(Entry entry) {
        if (!entry.baseComputed) {
            try {
                entry.base = entry.identity.web$getBaseKey();
            } catch (RuntimeException unavailable) {
                // A failing optional native normalizer must neither break the listing nor run every poll.
                entry.base = null;
            }
            entry.baseComputed = true;
        }
        return entry.base;
    }

    /**
     * HTTP readers can use detached descriptions from the grid's last completed inventory.
     * Grid owners publish whole maps via commit. Incremental CPU and capture maps stay server-thread only.
     */
    public @Nullable ResourceDescriptor getDescription(@NotNull IAEGrid owner, @NotNull StableKey key) {
        Map<StableKey, Entry> listing = owners.getIfPresent(owner);
        Entry entry = listing == null ? null : listing.get(key);
        return entry != null && entries.getIfPresent(key) == entry ? entry.description : null;
    }

    /** Detached metadata shared by retained consumers, including the optional base variant. */
    public @Nullable ResourceDescriptor describe(@NotNull StableKey key) {
        if (ambiguous.contains(key)) throw new Ambiguous(key);
        Entry entry = entries.getIfPresent(key);
        if (entry == null) return null;
        return describe(entry, entry.identity);
    }

    /** Capture detached metadata without retaining native data; skip unavailable identities. */
    public @Nullable ResourceDescriptor describe(@NotNull IAEKey resource) {
        Entry entry;
        try {
            entry = findOrCreate(resource);
        } catch (Ambiguous | UnsupportedOperationException unavailable) {
            return null;
        }
        return entry == null ? null : describe(entry, entry.identity);
    }

    private static @NotNull ResourceDescriptor describe(Entry entry, IAEKey source) {
        if (entry.description == null) {
            entry.description = ResourceDescriptor.capture(source, entry.key, resolveBaseKey(entry));
        }
        return entry.description;
    }

    /** Allows snapshot readers to skip collision cleanup in worlds with no observed conflicts. */
    public boolean hasAmbiguities() {
        return !ambiguous.isEmpty();
    }

    /** Monotonic for one world, so captures can avoid repeat sweeps at capacity. */
    public int ambiguityCount() {
        return ambiguous.size();
    }

    /** True when different native identities have collided on this key. */
    public boolean isAmbiguous(@NotNull StableKey key) {
        return ambiguous.contains(key);
    }

    public @Nullable IAEKey resolve(@NotNull StableKey key) {
        if (ambiguous.contains(key)) throw new Ambiguous(key);
        Entry entry = entries.getIfPresent(key);
        return entry == null ? null : entry.identity;
    }

    public void clear() {
        owners.invalidateAll();
        entries.invalidateAll();
        reverse.invalidateAll();
        ambiguous.clear();
        nextWarning = clock.getAsLong();
    }

    /** Probe the reverse cache without copying or retaining new entries at the storage capacity limit. */
    public @Nullable StableKey knownKey(@NotNull IAEKey resource) {
        Entry entry = reverse.getIfPresent(resource);
        return entry == null ? null : entry.key;
    }

    private @Nullable Entry findOrCreate(@NotNull IAEKey resource) {
        Entry entry;
        try {
            entry = identify(resource);
        } catch (UnsupportedOperationException invalid) {
            reportUnsupported(resource);
            throw invalid;
        }
        if (entry == null) reportUnsupported(resource);
        return entry;
    }

    private @Nullable Entry identify(@NotNull IAEKey resource) {
        Entry remembered = reverse.getIfPresent(resource);
        if (remembered != null) {
            if (ambiguous.contains(remembered.key)) throw new Ambiguous(remembered.key);
            return remembered;
        }
        if (!resource.web$supportsStableIdentity()) return null;
        IAEKey copy = resource.web$copyIdentity();
        if (copy == null) return null;
        StableKey key = copy.web$getCopiedKey();
        if (key == null) return null;
        if (ambiguous.contains(key)) throw new Ambiguous(key);
        Entry existing = entries.getIfPresent(key);
        if (existing != null) {
            if (!existing.identity.equals(copy)) {
                entries.invalidate(key);
                reverse.invalidate(existing.identity);
                ambiguous.add(key);
                throw new Ambiguous(key);
            }
            return existing;
        }
        Entry entry = new Entry(key, copy);
        entries.put(key, entry);
        reverse.put(copy, entry);
        return entry;
    }

    /** Periodic server-thread maintenance, independent of resource lookups and transfers. */
    public void cleanUp() {
        // Weak owner keys use instance identity. Remove collected owners before cleaning global
        // weak-value indexes; neither operation scans the live item catalogues.
        owners.cleanUp();
        entries.cleanUp();
        reverse.cleanUp();
    }

    /** Temporary ownership for one synchronous server-thread traversal; never retain across world cleanup. */
    public final class Listing {

        private IIdentityHolder owner;
        private Map<StableKey, Entry> collected = new HashMap<>();

        private Listing(@NotNull IIdentityHolder owner) {
            this.owner = owner;
        }

        /** Share an already registered identity without reading or copying native resource data. */
        public void retain(@NotNull StableKey key) {
            requireOpen();
            Entry entry = entries.getIfPresent(key);
            if (entry != null) collected.put(key, entry);
        }

        /** Capture display metadata from the listed stack before its transient fields are lost. */
        public @Nullable ResourceDescriptor describe(@NotNull IAEKey resource) {
            requireOpen();
            Entry entry;
            try {
                entry = findOrCreate(resource);
            } catch (Ambiguous | UnsupportedOperationException unavailable) {
                entry = null;
            }
            if (entry == null) return null;
            collected.put(entry.key, entry);
            return ItemIdentityRegistry.describe(entry, resource);
        }

        public void exclude(@NotNull StableKey key) {
            requireOpen();
            collected.remove(key);
        }

        /** Read-only view for the listing's resource limit and recent activity. */
        public @NotNull Set<StableKey> keys() {
            requireOpen();
            return Collections.unmodifiableSet(collected.keySet());
        }

        public @Nullable StableKey remember(@NotNull IAEKey resource) {
            requireOpen();
            Entry entry = findOrCreate(resource);
            if (entry == null) return null;
            collected.put(entry.key, entry);
            return entry.key;
        }

        public void commit() {
            requireOpen();
            owners.put(owner, collected);
            collected = null;
            owner = null;
        }

        private void requireOpen() {
            if (collected == null) throw new IllegalStateException("Listing already committed");
        }
    }

    /** An observed conflict must never silently select either resource. */
    public static final class Ambiguous extends IllegalArgumentException {

        @SuppressWarnings("MissingSerialAnnotation") // @Serial is unavailable on Java 8.
        private static final long serialVersionUID = 1L;

        private final transient StableKey key;

        public Ambiguous(@NotNull StableKey key) {
            super("Ambiguous resource identity");
            this.key = key;
        }

        public @NotNull StableKey key() {
            return key;
        }
    }

    private static final class Entry {

        private final StableKey key;
        private final IAEKey identity;
        private @Nullable ResourceDescriptor description;
        private boolean baseComputed;
        private @Nullable StableKey base;

        private Entry(@NotNull StableKey key, @NotNull IAEKey identity) {
            this.key = key;
            this.identity = identity;
        }
    }
}
