package pl.kuba6000.ae2webintegration.core.standingorders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static pl.kuba6000.ae2webintegration.core.standingorders.StandingOrderTestData.key;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;

import pl.kuba6000.ae2webintegration.core.identity.StableKey;

@SuppressWarnings("PMD.AvoidMagicNumbers") // Arbitrary fixture amounts.
class ConditionEvaluationTest {

    private static final StableKey PLATES = key(10);

    @Test
    void ratioComparisonKeepsTheFractionAndUsesAnInclusiveLowerBound() {
        StockRatio ratio = new StockRatio(key(11), 2, 3);
        Condition atLeast = new Condition.StockRatioAtLeast(PLATES, ratio);
        Condition below = new Condition.Not(atLeast);
        StandingOrderTestData.Stock stock = new StandingOrderTestData.Stock(0).with(PLATES, 2)
            .with(ratio.reference(), 4);
        assertTrue(below.evaluate(stock));
        assertFalse(atLeast.evaluate(stock));
        stock.with(ratio.reference(), 3);
        assertFalse(below.evaluate(stock));
        assertTrue(atLeast.evaluate(stock));
    }

    @Test
    void stockAtLeastIsInclusive() {
        Condition atLeast = new Condition.StockAtLeast(PLATES, 10);

        assertFalse(atLeast.evaluate(new StandingOrderTestData.Stock(0).with(PLATES, 9)));
        assertTrue(atLeast.evaluate(new StandingOrderTestData.Stock(0).with(PLATES, 10)));
        assertTrue(atLeast.evaluate(new StandingOrderTestData.Stock(0).with(PLATES, 11)));
    }

    @Test
    void stockOfOtherResourcesDoesNotAnswerForThisOne() {
        StandingOrderTestData.Stock stock = new StandingOrderTestData.Stock(0).with(key(11), 10)
            .with(PLATES, 0);

        assertTrue(new Condition.Not(new Condition.StockAtLeast(PLATES, 1)).evaluate(stock));
    }

    @Test
    void idleCpusAtLeastComparesEligibleIdleCount() {
        Condition two = new Condition.IdleCpusAtLeast(2);

        assertFalse(two.evaluate(new StandingOrderTestData.Stock(1)));
        assertTrue(two.evaluate(new StandingOrderTestData.Stock(2)));
        assertTrue(two.evaluate(new StandingOrderTestData.Stock(3)));
    }

    @Test
    void amountsAtTheLongLimitsCompareWithoutOverflow() {
        StandingOrderTestData.Stock full = new StandingOrderTestData.Stock(0).with(PLATES, Long.MAX_VALUE);

        assertTrue(new Condition.StockAtLeast(PLATES, Long.MAX_VALUE).evaluate(full));
    }

    @Test
    void nestedGroupsComposeAcrossKinds() {
        // plastic < 10 AND (ethylene >= 50 OR NOT idle CPUs >= 2)
        StableKey plastic = key(20);
        StableKey ethylene = key(21);
        Condition condition = new Condition.All(
            Arrays.asList(
                new Condition.Not(new Condition.StockAtLeast(plastic, 10)),
                new Condition.Any(
                    Arrays.asList(
                        new Condition.StockAtLeast(ethylene, 50),
                        new Condition.Not(new Condition.IdleCpusAtLeast(2))))));

        assertTrue(
            condition.evaluate(
                new StandingOrderTestData.Stock(1).with(plastic, 5)
                    .with(ethylene, 10)));
        assertFalse(
            condition.evaluate(
                new StandingOrderTestData.Stock(2).with(plastic, 5)
                    .with(ethylene, 10)));
        assertTrue(
            condition.evaluate(
                new StandingOrderTestData.Stock(2).with(plastic, 5)
                    .with(ethylene, 50)));
        assertTrue(
            condition.evaluate(
                new StandingOrderTestData.Stock(1).with(plastic, 5)
                    .with(ethylene, 50)));
        assertFalse(
            condition.evaluate(
                new StandingOrderTestData.Stock(2).with(plastic, 10)
                    .with(ethylene, 50)));
    }

    @Test
    void groupsDoNotAliasTheListTheyWereBuiltFrom() {
        Condition stock = new Condition.StockAtLeast(PLATES, 1);
        List<Condition> children = new ArrayList<>(Collections.singletonList(stock));
        Condition.All all = new Condition.All(children);

        children.add(new Condition.Not(stock));

        assertEquals(Collections.singletonList(stock), all.children());
        assertTrue(all.evaluate(new StandingOrderTestData.Stock(0).with(PLATES, 1)));
    }
}
