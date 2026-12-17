package pl.kuba6000.ae2webintegration.core.standingorders;

import org.jetbrains.annotations.NotNull;

import pl.kuba6000.ae2webintegration.core.identity.StableKey;

/** The observed state a {@link Condition} is evaluated against. */
public interface ConditionInput {

    /** Stored amount of a resource in the complete observation for this order. */
    long storedAmount(@NotNull StableKey resource);

    /** Idle crafting CPUs that a standing order's submission may use. */
    int eligibleIdleCpus(boolean playerOnly);
}
