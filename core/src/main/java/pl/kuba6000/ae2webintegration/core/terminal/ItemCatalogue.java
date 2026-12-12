package pl.kuba6000.ae2webintegration.core.terminal;

import static java.util.concurrent.TimeUnit.SECONDS;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ObjLongConsumer;

import org.apache.logging.log4j.LogManager;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

import pl.kuba6000.ae2webintegration.core.AE2Controller;
import pl.kuba6000.ae2webintegration.core.config.Config;
import pl.kuba6000.ae2webintegration.core.http.dto.StoredResource;
import pl.kuba6000.ae2webintegration.core.icons.IconMappings;
import pl.kuba6000.ae2webintegration.core.identity.ItemIdentityRegistry;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGenericStack;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEKey;
import pl.kuba6000.ae2webintegration.core.interfaces.IIdentityHolder;
import pl.kuba6000.ae2webintegration.core.interfaces.IStackList;
import pl.kuba6000.ae2webintegration.core.interfaces.service.IAECraftingGrid;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceDescriptor;
import pl.kuba6000.ae2webintegration.core.tracking.storage.RecentResourceActivity;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageSnapshot;

/** Latest plain listing for one native grid. Never holds the grid, amounts or a live subscription. */
public final class ItemCatalogue implements IIdentityHolder {

    final StableKey gridKey;
    private volatile Map<StableKey, ResourceDescriptor> descriptions = Collections.emptyMap();
    private long retryAfter;

    ItemCatalogue(@NotNull StableKey gridKey) {
        this.gridKey = gridKey;
    }

    @Desugar
    public record Result(@NotNull List<StoredResource> items, @Nullable RecentResourceActivity.Summary recent) {}

    @Nullable
    ResourceDescriptor description(@NotNull StableKey key) {
        return descriptions.get(key);
    }

    /** Game thread only. A failed traversal leaves the previous complete listing available for selections. */
    public static @Nullable Result read(@Nullable ItemCatalogue catalogue, @NotNull IAEGrid grid,
        @Nullable StorageSnapshot active, @Nullable IconMappings mappings,
        @Nullable RecentResourceActivity.Summary recent) {
        if (catalogue != null && active == null && System.currentTimeMillis() < catalogue.retryAfter) return null;
        ItemIdentityRegistry.Listing listing = AE2Controller.itemIdentities
            .beginListing(catalogue == null ? grid : catalogue);
        Map<StableKey, ResourceDescriptor> descriptions;
        List<StoredResource> items;
        if (active == null) {
            descriptions = new HashMap<>();
            try {
                items = readItems(grid, listing, descriptions, mappings);
            } catch (RuntimeException failure) {
                if (catalogue == null) throw failure;
                catalogue.retryAfter = System.currentTimeMillis() + SECONDS.toMillis(30);
                LogManager.getLogger("ae2webintegration")
                    .warn("Failed to read the resource catalogue", failure);
                return null;
            }
        } else {
            descriptions = active.descriptions();
            items = StorageTopic.resources(active.rows(), descriptions, active.unkeyed(), mappings);
            for (StableKey key : descriptions.keySet()) listing.retain(key);
        }
        listing.commit();
        if (catalogue != null) {
            catalogue.descriptions = descriptions;
            catalogue.retryAfter = 0;
        }
        return new Result(items, recent == null ? null : StorageTopic.visibleRecent(recent, descriptions.keySet()));
    }

    private static @NotNull List<StoredResource> readItems(@NotNull IAEGrid grid,
        @NotNull ItemIdentityRegistry.Listing listing, @NotNull Map<StableKey, ResourceDescriptor> descriptions,
        @Nullable IconMappings mappings) {
        List<StoredResource> items = new ArrayList<>();
        IStackList storage = grid.web$getStorageGrid()
            .web$getStorageSnapshot();
        IAECraftingGrid crafting = grid.web$getCraftingGrid();
        int limit = Config.INSTANCE.resourceTracking.maxResourcesPerGrid;
        ObjLongConsumer<IAEKey> add = (key, amount) -> {
            ResourceDescriptor description = listing.describe(key);
            StableKey item = description.itemKey();
            boolean craftable = item == null ? key.web$isCraftable(grid) : crafting.web$isCurrentlyCraftable(key);
            if (amount == 0 && !craftable) return;
            if (item != null) {
                descriptions.put(item, description);
                if (descriptions.size() > limit) throw new IllegalStateException("Storage resource capacity reached");
            }
            items.add(new StoredResource(description, amount, craftable, mappings));
        };
        // Legacy grids already include recipes in storage. Only index extra craftables.
        Set<IAEKey> missing = new LinkedHashSet<>(crafting.web$getCraftables(null));
        for (IAEGenericStack stack : storage.web$stacks()) {
            IAEKey key = stack.web$what();
            if (!missing.isEmpty()) missing.remove(key);
            add.accept(key, stack.web$amount());
        }
        for (IAEKey key : missing) add.accept(key, 0);
        return items;
    }
}
