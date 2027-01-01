package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Checker.Answer;
import com.proofix.agent.consistency.Checker.Bucket;
import com.proofix.agent.consistency.Checker.Judged;
import com.proofix.agent.consistency.Checker.Reading;
import com.proofix.agent.consistency.Checker.Reference;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** Known good and known bad end states. */
class CheckerTest {

    private static Map<String, Reading> state(int stock, int uses) {
        return Map.of("stock", new Reading(stock < 0 ? 1 : 0, List.of(String.valueOf(stock))),
                "voucher", new Reading(uses > 1 ? 1 : 0, uses == 0 ? List.of() : List.of(String.valueOf(uses))));
    }

    /** Two sales of a stock of 10. */
    private static final Reference SALES = new Reference(List.of(state(8, 0), state(8, 0)), state(9, 0), state(9, 0), state(10, 0));
    /** One voucher, two people: the second is told no and buys nothing. */
    private static final Reference VOUCHER = new Reference(List.of(state(9, 1), state(9, 1)), state(9, 1), state(9, 1), state(10, 0));

    private static void is(Bucket bucket, List<String> rules, Reference right, Map<String, Reading> end, Answer a, Answer b) {
        Judged j = Checker.judge(right, end, a, b);
        assertEquals(bucket, j.bucket());
        assertEquals(rules, j.rules().stream().sorted().toList());
        Judged other = Checker.judge(new Reference(right.both(), right.onlyB(), right.onlyA(), right.none()), end, b, a);
        assertEquals(bucket, other.bucket(), "the same the other way round");
    }

    @Test
    void whatAnOrderGivesIsConsistent() {
        is(Bucket.CONSISTENT, List.of(), SALES, state(8, 0), Answer.DONE, Answer.DONE);
        is(Bucket.CONSISTENT, List.of(), VOUCHER, state(9, 1), Answer.DONE, Answer.DECLINED);
        is(Bucket.CONSISTENT, List.of(), SALES, state(9, 0), Answer.DONE, Answer.DECLINED);
    }

    @Test
    void aBrokenRuleIsInconsistent() {
        is(Bucket.INCONSISTENT, List.of("stock", "voucher"), VOUCHER, state(8, 2), Answer.DONE, Answer.DONE);
        Reference last = new Reference(List.of(state(0, 0), state(0, 0)), state(0, 0), state(0, 0), state(1, 0));
        is(Bucket.INCONSISTENT, List.of("stock"), last, state(-1, 0), Answer.DONE, Answer.DONE);
    }

    /** 10, two sales said yes, and 9 are left: no rule about "never negative" is broken, but one sale is lost. */
    @Test
    void aLostChangeIsInconsistent() {
        is(Bucket.INCONSISTENT, List.of("stock"), SALES, state(9, 0), Answer.DONE, Answer.DONE);
        is(Bucket.INCONSISTENT, List.of("stock"), SALES, state(10, 0), Answer.DONE, Answer.DECLINED);
    }

    /** Buy and add another item: closed cart, order and open cart each look like one of the two orders, but not like the same one. */
    @Test
    void oneOrderMustExplainEverythingTogether() {
        Reference right = new Reference(List.of(shop("1", "1", "2"), shop("1, 2", "1, 2", "none")), shop("1", "1", "none"), shop("none", "none", "1, 2"), shop("none", "none", "1"));
        is(Bucket.CONSISTENT, List.of(), right, shop("1", "1", "2"), Answer.DONE, Answer.DONE);
        is(Bucket.CONSISTENT, List.of(), right, shop("1, 2", "1, 2", "none"), Answer.DONE, Answer.DONE);
        is(Bucket.INCONSISTENT, List.of(), right, shop("1, 2", "1", "none"), Answer.DONE, Answer.DONE);
        assertEquals(List.of("closed", "open", "order"), Checker.judge(right, shop("1, 2", "1", "none"), Answer.DONE, Answer.DONE).together());
        is(Bucket.HALF_DONE, List.of(), right, shop("1, 2", "1", "none"), Answer.DONE, Answer.ERROR);
        is(Bucket.ERROR, List.of(), right, shop("1", "1", "none"), Answer.DONE, Answer.ERROR);
    }

    private static Map<String, Reading> shop(String closed, String order, String open) {
        return Map.of("closed", new Reading(0, List.of(closed)), "order", new Reading(0, List.of(order)), "open", new Reading(0, List.of(open)));
    }

    @Test
    void aRefusalIsNeitherConsistentNorInconsistent() {
        is(Bucket.LOCKED, List.of(), SALES, state(9, 0), Answer.DONE, Answer.LOCKED);
        is(Bucket.CONFLICT, List.of(), SALES, state(9, 0), Answer.CONFLICT, Answer.DONE);
        is(Bucket.HALF_DONE, List.of("stock"), SALES, state(7, 0), Answer.CONFLICT, Answer.DONE);
        is(Bucket.LOCKED, List.of(), SALES, state(10, 0), Answer.LOCKED, Answer.LOCKED);
        is(Bucket.LOCKED, List.of(), SALES, state(8, 0), Answer.DONE, Answer.LOCKED); // it said no and did it
        is(Bucket.LIMITED, List.of(), SALES, state(9, 0), Answer.DONE, Answer.LIMITED);
        is(Bucket.LIMITED, List.of(), SALES, state(10, 0), Answer.LIMITED, Answer.LIMITED);
        is(Bucket.ERROR, List.of(), SALES, state(9, 0), Answer.DONE, Answer.ERROR);
        is(Bucket.LOCKED, List.of(), SALES, state(10, 0), Answer.LOCKED, Answer.LIMITED);
    }

    @Test
    void aRefusalThatLeavesAnImpossibleStateHasItsOwnBucket() {
        is(Bucket.HALF_DONE, List.of("stock"), SALES, state(7, 0), Answer.DONE, Answer.LOCKED);
        is(Bucket.HALF_DONE, List.of("stock"), SALES, state(10, 0), Answer.DONE, Answer.LOCKED);
        is(Bucket.HALF_DONE, List.of("voucher"), VOUCHER, state(9, 2), Answer.DONE, Answer.ERROR);
    }

    @Test
    void onlyTheWordsForRefusalsSayRefused() {
        assertEquals("the app refused the overlap: database is locked", Bucket.LOCKED.words);
        assertEquals("the app refused the overlap: request limit", Bucket.LIMITED.words);
        for (Bucket b : List.of(Bucket.LOCKED, Bucket.LIMITED, Bucket.HALF_DONE, Bucket.ERROR)) {
            assertFalse(b.words.contains("consistent") || b.words.contains("clean"), b.words);
        }
    }

    @Test
    void aRuleBrokenWithoutOverlapIsAnOrdinaryBug() {
        Reference bug = new Reference(List.of(state(-1, 0), state(-1, 0)), state(0, 0), state(0, 0), state(1, 0));
        assertEquals(List.of("stock"), Checker.brokenAnyway(bug));
        is(Bucket.CONSISTENT, List.of(), bug, state(-1, 0), Answer.DONE, Answer.DONE);
        assertEquals(List.of(), Checker.brokenAnyway(SALES));
    }
}
