package pl.kuba6000.ae2webintegration.core.standingorders;

import static java.util.concurrent.TimeUnit.MINUTES;
import static java.util.concurrent.TimeUnit.SECONDS;

import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Future;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

import pl.kuba6000.ae2webintegration.core.api.ServerCapability;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;
import pl.kuba6000.ae2webintegration.core.interfaces.IAECraftingJob;
import pl.kuba6000.ae2webintegration.core.interfaces.ICraftingCPUCluster;
import pl.kuba6000.ae2webintegration.core.tracking.ResourceSnapshot;

/** Server-thread state of one order. The engine owns scheduling and all native operations. */
final class StandingOrderState {

    private static final long BACKOFF_FIRST_MILLIS = SECONDS.toMillis(30);
    private static final long BACKOFF_MAX_MILLIS = MINUTES.toMillis(10);

    final StableKey key;
    final StableKey grid;
    @Nullable
    Cause unsupported;
    @Nullable
    StandingOrderDefinition definition;
    Set<StableKey> resources = Collections.emptySet();
    boolean waitingForManualRead;
    boolean idleOnStock;
    /** Sort key owned by the engine. Change only when outside its timer set. */
    long wakeAt;

    @Nullable
    Future<IAECraftingJob> calculation;
    long calculationStartedAt;
    /** Stock observation the running calculation was last checked against. */
    long calculationBaselineAt;
    @Nullable
    IAECraftingJob job;
    long plannedAmount;

    private StandingOrderStatus status = StandingOrderStatus.IDLE;
    private @Nullable Cause cause;
    private long changedAt;
    private @Nullable ActiveCraft activeCraft;
    private boolean disabledWhileCrafting;
    private long lastSubmittedAmount;
    private long cooldownUntil;
    private long backoffUntil;
    private long retryDelay;
    private @Nullable Cause failure;

    StandingOrderState(StableKey key, StableKey grid) {
        this.key = key;
        this.grid = grid;
    }

    /** Returns false for a rename, which preserves the calculation and any previous failure. */
    boolean define(StandingOrderStore.Entry entry, Map<ServerCapability, Boolean> capabilities, long now) {
        StandingOrderDefinition previous = definition;
        definition = entry instanceof StandingOrderStore.Valid valid ? valid.definition() : null;
        if (previous != null && definition != null
            && previous.enabled() == definition.enabled()
            && previous.cooldownSeconds() == definition.cooldownSeconds()
            && previous.action()
                .equals(definition.action())
            && previous.trigger()
                .equals(definition.trigger()))
            return false;

        unsupported = null;
        if (definition != null) {
            try {
                StandingOrderValidator.validateCapabilities(definition, capabilities);
            } catch (InvalidStandingOrderException invalid) {
                unsupported = Cause.unsupported(invalid.path());
            }
        }
        resources = definition == null ? Collections.emptySet() : definition.resources();
        clearFailure();
        if (previous == null || definition == null
            || !previous.action()
                .resource()
                .equals(
                    definition.action()
                        .resource())) {
            activeCraft = null;
            disabledWhileCrafting = false;
            cooldownUntil = 0;
            switch (status) {
                case CRAFTING, CRAFTING_LONG, WAITING_FOR_CRAFTING, COOLDOWN -> setStatus(
                    StandingOrderStatus.IDLE,
                    null,
                    now);
                default -> {
                }
            }
        }
        return true;
    }

    boolean enabled() {
        return definition != null && definition.enabled() && unsupported == null;
    }

    void requestRun() {
        waitingForManualRead = true;
        idleOnStock = false;
        backoffUntil = 0;
        cooldownUntil = 0;
    }

    void disable(long now) {
        // Re-enabling must still notice a job that ended while the order was off.
        disabledWhileCrafting = activeCraft != null;
        cooldownUntil = 0;
        clearFailure();
        setStatus(StandingOrderStatus.DISABLED, null, now);
    }

    @Nullable
    ActiveCraft activeCraft() {
        return activeCraft;
    }

    void submitted(ActiveCraft craft, long now) {
        lastSubmittedAmount = plannedAmount;
        clearFailure();
        activeCraft = craft;
        setStatus(StandingOrderStatus.CRAFTING, null, now);
    }

    void waitForCraft(ActiveCraft craft, long now) {
        activeCraft = craft;
        disabledWhileCrafting = false;
        setStatus(StandingOrderStatus.WAITING_FOR_CRAFTING, null, now);
    }

    void stillCrafting(ActiveCraft craft, long now, long longRunningMillis) {
        disabledWhileCrafting = false;
        if (craft.submittedAt == 0) setStatus(StandingOrderStatus.WAITING_FOR_CRAFTING, null, now);
        else if (now - craft.submittedAt >= longRunningMillis) setStatus(StandingOrderStatus.CRAFTING_LONG, null, now);
        else setStatus(StandingOrderStatus.CRAFTING, null, now);
    }

    /** Only our own job earns a cooldown, and only if the order was active when it finished. */
    boolean finishCraft(ActiveCraft craft, long cooldownSeconds, long now) {
        boolean finishedWhileDisabled = disabledWhileCrafting;
        disabledWhileCrafting = false;
        activeCraft = null;
        long cooldown = finishedWhileDisabled || craft.submittedAt == 0 ? 0 : SECONDS.toMillis(cooldownSeconds);
        cooldownUntil = now + cooldown;
        setStatus(cooldown > 0 ? StandingOrderStatus.COOLDOWN : StandingOrderStatus.IDLE, null, now);
        return finishedWhileDisabled;
    }

    boolean coolingDown(long now) {
        if (now >= cooldownUntil) return false;
        setStatus(StandingOrderStatus.COOLDOWN, null, now);
        return true;
    }

    void triggerFalse(boolean checkedCpus, long now) {
        idleOnStock = !checkedCpus;
        clearFailure();
        setStatus(StandingOrderStatus.IDLE, null, now);
    }

    private void clearFailure() {
        retryDelay = 0;
        backoffUntil = 0;
        failure = null;
    }

    void fail(Cause reason, long now) {
        retryDelay = retryDelay == 0 ? BACKOFF_FIRST_MILLIS : Math.min(retryDelay * 2, BACKOFF_MAX_MILLIS);
        backoffUntil = now + retryDelay;
        failure = reason;
        backingOff(now);
    }

    boolean backingOff(long now) {
        if (failure == null || now >= backoffUntil) return false;
        StandingOrderStatus blocked = failure.reason() == StandingOrderReason.MISSING_INGREDIENTS
            ? StandingOrderStatus.BLOCKED_MISSING
            : StandingOrderStatus.SUBMIT_FAILED;
        setStatus(blocked, failure, now);
        return true;
    }

    boolean queued() {
        return status == StandingOrderStatus.QUEUED;
    }

    void waitForStock(StandingOrderReason reason, long now) {
        setStatus(StandingOrderStatus.WAITING_FOR_STOCK, Cause.of(reason), now);
    }

    void setStatus(StandingOrderStatus next, @Nullable Cause reason, long now) {
        if (status == next && Objects.equals(cause, reason)) return;
        status = next;
        cause = reason;
        changedAt = now;
    }

    /** An order can have just one scheduled wakeup, owned by its current status. */
    long deadline(long longRunningMillis) {
        return switch (status) {
            case CRAFTING -> activeCraft == null ? 0 : activeCraft.submittedAt + longRunningMillis;
            case COOLDOWN -> cooldownUntil;
            case BLOCKED_MISSING, SUBMIT_FAILED -> backoffUntil;
            default -> 0;
        };
    }

    @NotNull
    StandingOrderSnapshot snapshot(long nextStockRead) {
        ActiveCraft craft = switch (status) {
            case CRAFTING, CRAFTING_LONG, WAITING_FOR_CRAFTING -> activeCraft;
            default -> null;
        };
        long nextCheck = switch (status) {
            case COOLDOWN -> cooldownUntil;
            case BLOCKED_MISSING, SUBMIT_FAILED -> backoffUntil;
            case CALCULATING, DISABLED, SWITCHED_OFF, GRID_UNAVAILABLE -> 0;
            default -> nextStockRead;
        };
        return new StandingOrderSnapshot(
            status,
            cause == null ? null : cause.reason(),
            cause == null ? null : cause.resource(),
            cause == null ? null : cause.path(),
            cause == null ? null : cause.submitError(),
            cause == null ? Collections.emptyList() : cause.missing(),
            changedAt,
            lastSubmittedAmount,
            nextCheck,
            craft == null ? 0 : craft.submittedAt,
            craft == null ? null : craft.cpuKey);
    }

    static final class ActiveCraft {

        final WeakReference<ICraftingCPUCluster> cpu;
        final @Nullable StableKey cpuKey;
        /** Zero for a job observed on the network without a submission by this order. */
        final long submittedAt;
        boolean completionReported;

        ActiveCraft(@Nullable ICraftingCPUCluster cpu, @Nullable StableKey cpuKey, long submittedAt) {
            this.cpu = new WeakReference<>(cpu);
            this.cpuKey = cpuKey;
            this.submittedAt = submittedAt;
        }

        /** Without a unique CPU, any completion of this output requires a fresh check. */
        boolean detach(ICraftingCPUCluster ended) {
            if (completionReported) return false;
            ICraftingCPUCluster followed = cpu.get();
            if (followed == null) return true;
            if (followed != ended) return false;
            completionReported = true;
            cpu.clear();
            return true;
        }
    }

    /** Why an order has its status, as published in the snapshot. */
    @Desugar
    record Cause(StandingOrderReason reason, @Nullable StableKey resource, @Nullable String path,
        @Nullable String submitError, List<ResourceSnapshot> missing) {

        static Cause of(StandingOrderReason reason) {
            return new Cause(reason, null, null, null, Collections.emptyList());
        }

        static Cause ambiguous(StableKey resource) {
            return new Cause(StandingOrderReason.AMBIGUOUS_RESOURCE, resource, null, null, Collections.emptyList());
        }

        static Cause unsupported(String path) {
            return new Cause(StandingOrderReason.CAPABILITY_UNAVAILABLE, null, path, null, Collections.emptyList());
        }

        static Cause submitError(String error) {
            return new Cause(StandingOrderReason.SUBMIT_REJECTED, null, null, error, Collections.emptyList());
        }

        static Cause missing(List<ResourceSnapshot> missing) {
            return new Cause(StandingOrderReason.MISSING_INGREDIENTS, null, null, null, missing);
        }
    }
}
