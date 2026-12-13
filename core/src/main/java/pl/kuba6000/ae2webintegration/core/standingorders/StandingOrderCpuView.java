package pl.kuba6000.ae2webintegration.core.standingorders;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

import pl.kuba6000.ae2webintegration.core.api.CpuSelectionMode;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.interfaces.IAECraftingJob;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGenericStack;
import pl.kuba6000.ae2webintegration.core.interfaces.ICraftingCPUCluster;
import pl.kuba6000.ae2webintegration.core.interfaces.service.IAECraftingGrid;

/** The CPUs of one network. Shared until the tick ends or a successful submission changes the pool. */
final class StandingOrderCpuView {

    /** A zero submission time identifies a job seen on the network without a submission by this order. */
    @Desugar
    record ActiveCraft(WeakReference<ICraftingCPUCluster> cpu, @Nullable StableKey cpuKey, long submittedAt) {

        /** Without a unique CPU, any completion of this output requires a fresh check. */
        boolean detach(ICraftingCPUCluster ended) {
            ICraftingCPUCluster followed = cpu.get();
            if (followed != null && followed != ended) return false;
            cpu.clear();
            return true;
        }
    }

    /** A null value means that several CPUs are making the same output. */
    private final Map<StableKey, ICraftingCPUCluster> finalOutputs = new HashMap<>();
    private int eligibleIdle;
    private int playerOnlyIdle;
    private final List<ICraftingCPUCluster> dedicated = new ArrayList<>();
    private final List<ICraftingCPUCluster> mixed = new ArrayList<>();
    private final Map<StableKey, ICraftingCPUCluster> byKey = new HashMap<>();

    StandingOrderCpuView(IAECraftingGrid crafting) {
        for (ICraftingCPUCluster cpu : crafting.web$getCPUs()) {
            byKey.put(cpu.web$getKey(), cpu);
            if (cpu.web$isBusy()) {
                StableKey output = finalOutput(cpu);
                if (output != null) finalOutputs.put(output, finalOutputs.containsKey(output) ? null : cpu);
            } else {
                addIdle(cpu);
            }
        }
    }

    private void addIdle(ICraftingCPUCluster cpu) {
        CpuSelectionMode mode = cpu.web$getSelectionMode();
        if (acceptsPlayerOrder(cpu, mode)) {
            eligibleIdle++;
            if (mode == CpuSelectionMode.PLAYER_ONLY) playerOnlyIdle++;
        }
        if (!cpu.web$acceptsMachineOrders()) return;
        if (mode == CpuSelectionMode.AUTOMATION_ONLY) dedicated.add(cpu);
        else mixed.add(cpu);
    }

    int eligibleIdleCpus(boolean playerOnly) {
        return playerOnly ? playerOnlyIdle : eligibleIdle;
    }

    @Nullable
    StandingOrderReason unavailable(CpuTarget selection, boolean hasSelectionMode) {
        if (selection.machine()) {
            return dedicated.isEmpty() && mixed.isEmpty() ? StandingOrderReason.NO_IDLE_MACHINE_CPU : null;
        }
        if (selection.cpu() != null) {
            ICraftingCPUCluster cpu = byKey.get(selection.cpu());
            return cpu != null && !cpu.web$isBusy() && acceptsPlayerOrder(cpu, cpu.web$getSelectionMode()) ? null
                : StandingOrderReason.SELECTED_CPU_UNAVAILABLE;
        }
        if (eligibleIdle > 0) return null;
        return hasSelectionMode ? StandingOrderReason.NO_IDLE_PLAYER_CPU : StandingOrderReason.NO_IDLE_CPU;
    }

    /** Automatic player selection is left to AE2. Machine jobs prefer the smallest fitting dedicated CPU. */
    @Nullable
    ICraftingCPUCluster target(CpuTarget selection, IAECraftingJob plan) {
        if (!selection.machine()) return selection.cpu() == null ? null : byKey.get(selection.cpu());
        long bytes = plan.web$getByteTotal();
        ICraftingCPUCluster cpu = smallestFit(dedicated, bytes);
        return cpu != null ? cpu : smallestFit(mixed, bytes);
    }

    private static @Nullable ICraftingCPUCluster smallestFit(List<ICraftingCPUCluster> candidates, long bytes) {
        ICraftingCPUCluster best = null;
        long smallest = Long.MAX_VALUE;
        for (ICraftingCPUCluster cpu : candidates) {
            long capacity = cpu.web$getAvailableStorage();
            if (capacity >= bytes && (best == null || capacity < smallest)) {
                best = cpu;
                smallest = capacity;
                if (capacity == bytes) break;
            }
        }
        return best;
    }

    @Nullable
    ActiveCraft existingCraft(StableKey resource) {
        return finalOutputs.containsKey(resource) ? activeCraft(finalOutputs.get(resource), 0) : null;
    }

    /** A targeted submission identifies its CPU even before AE2 exposes the output. */
    @NotNull
    ActiveCraft submittedCraft(StableKey resource, @Nullable ICraftingCPUCluster target, long now) {
        return activeCraft(target == null ? finalOutputs.get(resource) : target, now);
    }

    private ActiveCraft activeCraft(@Nullable ICraftingCPUCluster cpu, long submittedAt) {
        StableKey cpuKey = cpu == null ? null : cpu.web$getKey();
        StableKey link = cpuKey != null && byKey.get(cpuKey) == cpu ? cpuKey : null;
        return new ActiveCraft(new WeakReference<>(cpu), link, submittedAt);
    }

    private static boolean acceptsPlayerOrder(ICraftingCPUCluster cpu, @Nullable CpuSelectionMode mode) {
        return mode != CpuSelectionMode.AUTOMATION_ONLY && cpu.web$acceptsPlayerJobs();
    }

    static @Nullable StableKey finalOutput(ICraftingCPUCluster cpu) {
        IAEGenericStack output = cpu.web$getFinalOutput();
        return output == null ? null
            : output.web$what()
                .web$getKey();
    }
}
