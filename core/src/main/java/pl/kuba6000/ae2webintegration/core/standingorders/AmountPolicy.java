package pl.kuba6000.ae2webintegration.core.standingorders;

import java.math.BigInteger;

import org.jetbrains.annotations.NotNull;

import com.github.bsideup.jabel.Desugar;

/** How much a standing order crafts per submission. The implementations below are the complete set. */
public interface AmountPolicy {

    /**
     * @param stored current stored amount of the crafted resource; ignored by {@link Fixed}
     * @param stock  quantities from the same observation, used by relative targets
     * @return the batch to craft, or zero when the target is met
     * @throws ArithmeticException if the fill-to shortfall overflows before capping
     */
    long orderAmount(long stored, @NotNull ConditionInput stock);

    /** Fill up to the scaled reference stock, rounded up, subject to the batch cap. */
    @Desugar
    record FillToRatio(@NotNull StockRatio ratio, long maxBatch) implements AmountPolicy {

        @Override
        public long orderAmount(long stored, @NotNull ConditionInput stock) {
            BigInteger deficit = ratio.target(stock.storedAmount(ratio.reference()))
                .subtract(BigInteger.valueOf(stored));
            if (deficit.signum() <= 0) return 0;
            return deficit.min(BigInteger.valueOf(maxBatch))
                .longValueExact();
        }
    }

    /** Always the same batch. */
    @Desugar
    record Fixed(long batch) implements AmountPolicy {

        @Override
        public long orderAmount(long stored, @NotNull ConditionInput stock) {
            return batch;
        }
    }

    /** The shortfall to {@code target}, at most {@code maxBatch} per submission. */
    @Desugar
    record FillTo(long target, long maxBatch) implements AmountPolicy {

        @Override
        public long orderAmount(long stored, @NotNull ConditionInput stock) {
            long missing = Math.subtractExact(target, stored);
            return missing <= 0 ? 0 : Math.min(missing, maxBatch);
        }
    }
}
