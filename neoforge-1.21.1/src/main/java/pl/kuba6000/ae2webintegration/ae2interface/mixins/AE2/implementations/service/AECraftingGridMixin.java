package pl.kuba6000.ae2webintegration.ae2interface.mixins.AE2.implementations.service;

import static appeng.api.networking.crafting.CalculationStrategy.REPORT_MISSING_ITEMS;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.function.Function;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import com.google.common.collect.ImmutableSet;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import appeng.api.networking.IGrid;
import appeng.api.networking.crafting.ICraftingCPU;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.networking.crafting.ICraftingProvider;
import appeng.api.networking.crafting.ICraftingSubmitResult;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.storage.AEKeyFilter;
import appeng.crafting.execution.CraftingSubmitResult;
import appeng.me.cluster.implementations.CraftingCPUCluster;
import appeng.me.helpers.PlayerSource;
import appeng.me.service.CraftingService;
import appeng.me.service.helpers.NetworkCraftingProviders;
import pl.kuba6000.ae2webintegration.ae2interface.accessors.ICraftingCPUNameIndex;
import pl.kuba6000.ae2webintegration.ae2interface.accessors.ICraftingMediumTracker;
import pl.kuba6000.ae2webintegration.ae2interface.accessors.ICraftingRevision;
import pl.kuba6000.ae2webintegration.ae2interface.accessors.IGridPlayerSource;
import pl.kuba6000.ae2webintegration.ae2interface.accessors.ITargetedOrderCpu;
import pl.kuba6000.ae2webintegration.core.api.CraftingOptions;
import pl.kuba6000.ae2webintegration.core.api.CraftingSource;
import pl.kuba6000.ae2webintegration.core.interfaces.IAECraftingJob;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEKey;
import pl.kuba6000.ae2webintegration.core.interfaces.ICraftingCPUCluster;
import pl.kuba6000.ae2webintegration.core.interfaces.IPatternProviderViewable;
import pl.kuba6000.ae2webintegration.core.interfaces.service.IAECraftingGrid;
import pl.kuba6000.ae2webintegration.core.interfaces.service.IAEStorageGrid;
import pl.kuba6000.ae2webintegration.core.tracking.storage.StorageCapture;

@Mixin(value = CraftingService.class, remap = false)
public abstract class AECraftingGridMixin implements IAECraftingGrid, ICraftingMediumTracker {

    @Shadow
    @Final
    private NetworkCraftingProviders craftingProviders;

    @Shadow
    @Final
    private IGrid grid;

    @Unique
    private long web$lastObservedCraftingRevision = Long.MIN_VALUE;

    @WrapMethod(method = "onServerEndTick")
    private void web$craftingChanged(Operation<Void> original) {
        long modified = ((ICraftingRevision) craftingProviders).web$getCraftingRevision();
        if (modified != web$lastObservedCraftingRevision) {
            web$lastObservedCraftingRevision = modified;
            StorageCapture capture = ((IAEStorageGrid) grid.getStorageService()).web$getStorageCapture();
            if (capture != null) capture.invalidate();
        }
        original.call();
    }

    @Override
    public boolean web$isCurrentlyCraftable(IAEKey key) {
        return craftingProviders.getCraftableKeys()
            .contains(key)
            || craftingProviders.getEmittableKeys()
                .contains(key);
    }

    @Shadow
    public abstract boolean canEmitFor(AEKey key);

    @Override
    public boolean web$canEmitFor(IAEKey key) {
        return canEmitFor((AEKey) key);
    }

    @Shadow
    public abstract Set<AEKey> getCraftables(AEKeyFilter filter);

    @Override
    public IPatternProviderViewable web$getViewableForCraftingMedium(ICraftingProvider medium) {
        return ((ICraftingMediumTracker) craftingProviders).web$getViewableForCraftingMedium(medium);
    }

    @Override
    public int web$getCPUCount() {
        return ((CraftingService) (Object) this).getCpus()
            .size();
    }

    @Override
    public Set<ICraftingCPUCluster> web$getCPUs() {
        final ImmutableSet<ICraftingCPU> aecpus = ((CraftingService) (Object) this).getCpus();
        final ArrayList<ICraftingCPU> sortedCpus = new ArrayList<>(aecpus);
        sortedCpus.sort((c1, c2) -> {
            final int a = Long.compare(c2.getCoProcessors(), c1.getCoProcessors());
            if (a != 0) {
                return a;
            }
            return Long.compare(c2.getAvailableStorage(), c1.getAvailableStorage());
        });
        final Set<ICraftingCPUCluster> cpus = new LinkedHashSet<>(aecpus.size());
        int i = 1;
        for (ICraftingCPU cpu : sortedCpus) {
            cpus.add((ICraftingCPUCluster) cpu);
            ((ICraftingCPUNameIndex) cpu).web$setInternalID(i++);
        }
        return cpus;
    }

    @Override
    public Future<IAECraftingJob> web$beginCraftingJob(IAEGrid grid, IAEKey stack, long amount,
        @NotNull CraftingOptions options) {
        PlayerSource actionSrc = ((IGridPlayerSource) grid).web$getPlayerSource();
        final Future<ICraftingPlan> job = ((CraftingService) (Object) this).beginCraftingCalculation(
            actionSrc.player()
                .get()
                .level(),
            () -> actionSrc,
            (AEKey) stack,
            amount,
            REPORT_MISSING_ITEMS);
        return (Future<IAECraftingJob>) (Object) job;
    }

    @Override
    public @Nullable String web$submitJob(@NotNull IAECraftingJob job, @Nullable ICraftingCPUCluster target,
        @NotNull IAEGrid grid, @NotNull CraftingSource source) {
        if (source == CraftingSource.MACHINE) {
            if (!(target instanceof ITargetedOrderCpu cpu) || job.web$isSimulation()
                || !target.web$acceptsMachineOrders()
                || !target.web$isValidForGrid(grid)) return "No suitable automation CPU.";
            return web$submissionError(cpu.web$submitToCluster((IGrid) grid, (ICraftingPlan) job, null));
        }
        PlayerSource player = ((IGridPlayerSource) grid).web$getPlayerSource();
        ICraftingCPU nativeTarget = (ICraftingCPU) target;
        // CraftingService treats a virtual CPU wrapper as a request for automatic selection.
        if (nativeTarget != null && !(nativeTarget instanceof CraftingCPUCluster)) {
            if (job.web$isSimulation()) return web$submissionError(CraftingSubmitResult.INCOMPLETE_PLAN);
            if (!(target instanceof ITargetedOrderCpu cpu) || !target.web$isValidForGrid(grid))
                return web$submissionError(CraftingSubmitResult.CPU_OFFLINE);
            if (!target.web$acceptsPlayerJobs()) return "Selected CPU does not accept player jobs.";
            return web$submissionError(cpu.web$submitToCluster((IGrid) grid, (ICraftingPlan) job, player));
        }
        ICraftingSubmitResult result = ((CraftingService) (Object) this)
            .submitJob((ICraftingPlan) job, null, nativeTarget, true, player);
        return web$submissionError(result);
    }

    @Unique
    private static String web$submissionError(ICraftingSubmitResult result) {
        if (result.successful()) return null;
        String errorMessage = "";
        switch (result.errorCode()) {
            case INCOMPLETE_PLAN -> errorMessage += "Crafting plan is incomplete.";
            case NO_CPU_FOUND -> errorMessage += "No CPU found for the crafting job.";
            case NO_SUITABLE_CPU_FOUND -> errorMessage += "No suitable CPU found for the crafting job.";
            case CPU_BUSY -> errorMessage += "CPU is busy with another job.";
            case CPU_OFFLINE -> errorMessage += "CPU is offline.";
            case CPU_TOO_SMALL -> errorMessage += "CPU is too small for the crafting job.";
            case MISSING_INGREDIENT -> {
                Object detail = result.errorDetail();
                String detailString = "";
                if (detail instanceof GenericStack) {
                    detailString += ((GenericStack) detail).what()
                        .getId()
                        .toString();
                } else detailString = "UNKNOWN";
                errorMessage += "Ingredient went missing: " + detailString;
            }
            default -> errorMessage += "Unknown error occurred during crafting job submission.";
        }
        return errorMessage;
    }

    @Override
    public Set<IAEKey> web$getCraftables(Function<IAEKey, Boolean> filter) {
        return (Set<IAEKey>) (Object) getCraftables(
            filter == null ? g -> true : (AEKey key) -> filter.apply((IAEKey) key));
    }
}
