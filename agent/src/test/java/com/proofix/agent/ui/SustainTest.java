package com.proofix.agent.ui;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.function.DoubleFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A cold app was once measured too early, and "No" was said about an app that got six times faster a minute later. */
class SustainTest {

    /** An app that needs {@code cold} rounds to warm up and then answers up to {@code limit} requests per second. */
    private static final class App implements Sustain.Load {
        final double limit;
        final Deque<Double> warming;
        final List<Double> sent = new ArrayList<>();
        DoubleFunction<Sustain.Step> special;
        boolean testLimited;
        double cpu = 0.5;

        App(double limit, Double... warming) {
            this.limit = limit;
            this.warming = new ArrayDeque<>(List.of(warming));
        }

        @Override
        public Sustain.Warm warm() {
            return new Sustain.Warm(warming.size() > 1 ? warming.poll() : warming.peek(), 0);
        }

        @Override
        public Sustain.Step at(double rate, Duration time) {
            assertTrue(warming.size() == 1, "measured before it was warm");
            sent.add(rate);
            Sustain.Step s = special == null ? null : special.apply(rate);
            if (s != null) return s;
            boolean fits = rate <= limit;
            return new Sustain.Step(rate, fits ? rate : limit, fits ? 20 : 5000, 0, null, testLimited && !fits, cpu);
        }

        @Override
        public void rest() {}
    }

    private static Sustain.Result ask(App app, long users, String instead) throws Exception {
        return new Sustain(app, 1000).run(users, instead);
    }

    @Test
    void aColdAppIsWarmedUpFirstAndTheRealRateIsSentTwice() throws Exception {
        App app = new App(4000, 77.0, 140.0, 290.0, 480.0, 2000.0, 2050.0, 2000.0);
        Sustain.Result r = ask(app, 10_000, null);
        assertEquals(Sustain.Answer.CAN, r.answer(), r.toString());
        assertEquals(List.of(250.0, 500.0, 1000.0, 1000.0), app.sent);
        assertTrue(r.headline().startsWith("CAN SUSTAIN 10,000 users"), r.headline());
        assertEquals(77, r.firstRps());
    }

    @Test
    void anAppThatIsTooSlowIsToldWhereItEnds() throws Exception {
        App app = new App(600, 700.0);
        app.cpu = 0.97;
        Sustain.Result r = ask(app, 10_000, null);
        assertEquals(Sustain.Answer.CANNOT, r.answer());
        assertTrue(r.safeRate() >= 500 && r.safeRate() <= 600, r.toString());
        assertTrue(r.reason().contains("processor was 97% busy") && r.reason().contains("the slowest 5% took 5.0 seconds"), r.reason());
        assertTrue(new Sustain(app, 1000).details(r).contains("went well"));
        assertEquals(Sustain.Answer.CANNOT, ask(new App(1, 1.0), 10_000, null).answer(), "not even the smallest step");
    }

    @Test
    void anAppWithNoRoomLeftOnlyJustSustainsIt() throws Exception {
        App app = new App(4000, 2000.0);
        assertFalse(ask(app, 10_000, null).headline().contains("only just"));
        app.cpu = 0.98;
        Sustain.Result r = ask(app, 10_000, null);
        assertEquals("CAN SUSTAIN 10,000 users, but only just, for this page on this computer.", r.headline());
        assertTrue(r.reason().contains("98% busy"), r.reason());
        app.cpu = 0.5;
        app.special = rate -> new Sustain.Step(rate, rate, 710, 0, null, false, 0.5);
        assertTrue(ask(app, 10_000, null).reason().contains("close to your target"));
    }

    @Test
    void anAppThatStillGetsFasterDuringTheTestIsNotCalledTooSlow() throws Exception {
        App app = new App(9000, 900.0);
        app.special = rate -> app.sent.size() <= 4 && rate >= 500 ? new Sustain.Step(rate, 100, 8000, 0.4, "no connection to the app", false, 0.9) : null;
        Sustain.Result r = ask(app, 10_000, null);
        assertEquals(Sustain.Answer.CAN, r.answer(), r.toString());
        assertEquals(List.of(1000.0, 1000.0), app.sent.subList(app.sent.size() - 2, app.sent.size()));
        assertTrue(ask(new App(100, 100.0), 20, null).reason().startsWith("20 users make about 2 requests per second; DevBuddy sent 5."));
    }

    @Test
    void whatIsNotKnownIsNeverAnAnswer() throws Exception {
        assertTrue(ask(new App(90, 90.0), 10_000, "Build it").headline().contains("development mode"));
        App laptop = new App(600, 600.0);
        laptop.testLimited = true;
        assertEquals(Sustain.Answer.NOT_KNOWN, ask(laptop, 10_000, null).answer());

        App twoFaces = new App(9000, 900.0);
        int[] times = {0};
        twoFaces.special = rate -> rate == 1000 && times[0]++ == 0 ? new Sustain.Step(rate, 700, 40, 0.3, "no connection to the app", false, 0.5) : null;
        Sustain.Result r = ask(twoFaces, 10_000, null);
        assertEquals(Sustain.Answer.NOT_KNOWN, r.answer());
        assertTrue(r.reason().contains("30% of the requests failed (no connection to the app)"), r.reason());

        Sustain.Result lakhs = ask(new App(1e9, 9000.0), 1_000_000, null);
        assertEquals(Sustain.Answer.NOT_KNOWN, lakhs.answer());
        assertTrue(lakhs.reason().contains("about 50,000 users"), lakhs.reason());
    }

    @Test
    void oneBadShortStepIsMeasuredAgain() throws Exception {
        App app = new App(5000, 5000.0);
        int[] times = {0};
        app.special = rate -> rate == 250 && times[0]++ == 0 ? new Sustain.Step(rate, 100, 3000, 0, null, false, 0.9) : null;
        assertEquals(Sustain.Answer.CAN, ask(app, 10_000, null).answer());
        assertEquals(Sustain.Answer.CAN, ask(new App(100, 100.0), 20, null).answer());
    }

    @Test
    void onlyAQuestionAboutUsersStartsIt() {
        assertEquals(10_000, Capacity.sustained("can this app check out 10000 users ."));
        assertEquals(20, Capacity.sustained("can this app sustain 20 users?"));
        assertEquals(0, Capacity.sustained("test 50 users"));
        assertFalse(Capacity.sustained("is this page fast?") > 0);
    }
}
