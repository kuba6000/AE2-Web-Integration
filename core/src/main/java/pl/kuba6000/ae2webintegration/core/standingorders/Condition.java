package pl.kuba6000.ae2webintegration.core.standingorders;

import java.math.BigInteger;
import java.util.List;

import org.jetbrains.annotations.NotNull;

import com.github.bsideup.jabel.Desugar;
import com.google.common.collect.ImmutableList;

import pl.kuba6000.ae2webintegration.core.identity.StableKey;

/**
 * The validator and JSON mapping handle every condition declared here.
 */
public interface Condition {

    boolean evaluate(@NotNull ConditionInput input);

    /** Stored amount of the resource is at least {@code amount}. */
    @Desugar
    record StockAtLeast(@NotNull StableKey resource, long amount) implements Condition {

        @Override
        public boolean evaluate(@NotNull ConditionInput input) {
            return input.storedAmount(resource) >= amount;
        }
    }

    /** Stock meets or exceeds the scaled stock of another resource in the same observation. */
    @Desugar
    record StockRatioAtLeast(@NotNull StableKey resource, @NotNull StockRatio ratio) implements Condition {

        @Override
        public boolean evaluate(@NotNull ConditionInput input) {
            return BigInteger.valueOf(input.storedAmount(resource))
                .compareTo(ratio.target(input.storedAmount(ratio.reference()))) >= 0;
        }
    }

    /** At least {@code count} eligible crafting CPUs are idle. */
    @Desugar
    record IdleCpusAtLeast(long count, boolean playerOnly) implements Condition {

        public IdleCpusAtLeast(long count) {
            this(count, false);
        }

        @Override
        public boolean evaluate(@NotNull ConditionInput input) {
            return input.eligibleIdleCpus(playerOnly) >= count;
        }
    }

    /** Every child holds. */
    @Desugar
    record All(@NotNull List<Condition> children) implements Condition {

        public All {
            children = ImmutableList.copyOf(children);
        }

        @Override
        public boolean evaluate(@NotNull ConditionInput input) {
            for (Condition child : children) {
                if (!child.evaluate(input)) return false;
            }
            return true;
        }
    }

    /** At least one child holds. */
    @Desugar
    record Any(@NotNull List<Condition> children) implements Condition {

        public Any {
            children = ImmutableList.copyOf(children);
        }

        @Override
        public boolean evaluate(@NotNull ConditionInput input) {
            for (Condition child : children) {
                if (child.evaluate(input)) return true;
            }
            return false;
        }
    }

    /** The child does not hold. */
    @Desugar
    record Not(@NotNull Condition child) implements Condition {

        @Override
        public boolean evaluate(@NotNull ConditionInput input) {
            return !child.evaluate(input);
        }
    }
}
