package com.sirentide.layout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/// Control arm for plan ac536457: wherever the OLD ticks() (main at 5c4e17972ab9, copied verbatim
/// below) was already sound AND the domain lies in the PRECISE-SNAPPING region (every tick is snapped
/// to the step's decimals exactly: at most 12 decimals and |tick * 10^decimals| < 9e15), the fixed
/// ticks() must emit the same values, value for value. Outside that region the fixed code uses the raw
/// multiple of the step instead of an imprecise rounding, so a sound old output may differ; that is
/// intended and pinned below (Sirentide 1541: [1e15, 1e15 + 2]).
class AxisScaleOldTicksControlTest {

    private static double niceNum(double x, boolean round) {
        if (x <= 0) {
            return 0;
        }
        double exp = Math.floor(Math.log10(x));
        double f = x / Math.pow(10, exp);
        double nf;
        if (round) {
            nf = f < 1.5 ? 1 : f < 3 ? 2 : f < 7 ? 5 : 10;
        } else {
            nf = f <= 1 ? 1 : f <= 2 ? 2 : f <= 5 ? 5 : 10;
        }
        return nf * Math.pow(10, exp);
    }

    /// Verbatim body of the old AxisScale.ticks() over a [min, max] domain.
    private static List<Double> oldTicks(double min, double max) {
        List<Double> out = new ArrayList<>();
        double s = max - min;
        if (s == 0.0) {
            out.add(min);
            return out;
        }
        double step = niceNum(s / 5.0, true);
        if (step <= 0 || !Double.isFinite(step)) {
            out.add(min);
            out.add(max);
            return out;
        }
        double start = Math.ceil(min / step) * step;
        int decimals = Math.min(12, Math.max(0, (int) Math.ceil(-Math.log10(step) - 1e-9)));
        double pow = Math.pow(10, decimals);
        for (int k = 0; k <= 1000; k++) {
            double tick = Math.round((start + k * step) * pow) / pow;
            if (tick > max + step * 1e-9) {
                break;
            }
            out.add(Math.abs(tick) < step * 1e-9 ? 0.0 : tick);
        }
        if (out.isEmpty()) {
            out.add(min);
            out.add(max);
        }
        return out;
    }

    /// An old output counts as sound only if every tick is finite, strictly increasing and inside
    /// the EXACT domain (Sirentide 1508): equality is required only where the old code was right.
    private static boolean sound(List<Double> t, double min, double max) {
        if (t.isEmpty() || t.size() > 20) {
            return false;
        }
        for (int i = 0; i < t.size(); i++) {
            if (!Double.isFinite(t.get(i)) || t.get(i) < min || t.get(i) > max
                    || (i > 0 && t.get(i) <= t.get(i - 1))) {
                return false;
            }
        }
        return true;
    }

    /// The fixed ticks() snaps a tick only while `decimals <= 12` and `|raw * 10^decimals| < 9e15`
    /// (AxisScale.ticks). A domain is in the precise-snapping region when every tick it can produce
    /// (all within one step of the domain) meets that condition; only there is old-for-new equality
    /// the contract (Sirentide 1541).
    private static boolean preciseSnapping(double min, double max) {
        double step = niceNum((max - min) / 5.0, true);
        if (!(step > 0) || !Double.isFinite(step)) {
            return false;
        }
        int decimals = (int) Math.ceil(-Math.log10(step) - 1e-9);
        if (decimals > 12) {
            return false;
        }
        double pow = Math.pow(10, Math.max(0, decimals));
        return (Math.max(Math.abs(min), Math.abs(max)) + step) * pow < 9.0e15;
    }

    /// Sirentide 1541 (Lattice): a large offset with a small span is OUTSIDE the precise-snapping
    /// region. The old code rounded through `Math.round` there and emitted sound but imprecise ticks
    /// (offsets 0, 0.375, 1, 1.625, 2 from 1e15); the fixed code emits the raw multiples of the step
    /// (0, 0.5, 1, 1.5, 2). The change is intended and pinned here, with both outputs checked sound.
    @Test
    void aLargeOffsetSmallSpanDomainIsOutsideTheEqualityContractAndItsNewTicksArePinned() {
        double x = 1e15;
        List<Double> old = oldTicks(x, x + 2);
        List<Double> now = new AxisScale(x, x + 2).ticks();
        assertTrue(sound(old, x, x + 2), "the old output was sound: " + old);
        assertTrue(sound(now, x, x + 2), "the new output is sound: " + now);
        assertEquals(List.of(x, x + 0.375, x + 1, x + 1.625, x + 2), old, "the old output, as reproduced in 1541");
        assertEquals(List.of(x, x + 0.5, x + 1, x + 1.5, x + 2), now, "the intended new output");
        assertTrue(!preciseSnapping(x, x + 2), "the domain is outside the region the equality contract covers");
        assertTrue(preciseSnapping(0.0, 0.7), "control: an ordinary domain is inside it");
    }

    private static int compared;

    private static void same(double a, double b) {
        double min = Math.min(a, b);
        double max = Math.max(a, b);
        if (!(max > min) || !Double.isFinite(max - min)) {
            return;
        }
        List<Double> old = oldTicks(min, max);
        if (!sound(old, min, max) || !preciseSnapping(min, max)) {
            return;
        }
        compared++;
        assertEquals(old, new AxisScale(min, max).ticks(), "domain [" + min + ", " + max + "]");
    }

    @Test
    void domainsWithAMaxJustBelowARoundNumber() {
        same(0.0, 0.6999999999999998);
        same(0.0, 0.29999999999999993);
        same(0.0, 99.99999999999999);
    }

    @Test
    void endpointsOneAndTwoUlpsEitherSideOfRoundNumbers() {
        double[] rounds = {0.3, 0.7, 1, 10, 100, 1000};
        for (double r : rounds) {
            for (double sign : new double[] {1, -1}) {
                double v = sign * r;
                double[] near = {v, Math.nextUp(v), Math.nextDown(v),
                    Math.nextUp(Math.nextUp(v)), Math.nextDown(Math.nextDown(v))};
                for (double n : near) {
                    same(0.0, n);
                    same(n, 0.0);
                    same(-1.0, n);
                    same(n, 2000.0);
                    same(n, n + 5);
                }
            }
        }
    }

    @Test
    void logSpacedWidthsFromOneMillionthToOneBillion() {
        for (double e = -6; e <= 9; e += 0.1) {
            double w = Math.pow(10, e);
            same(0, w);
            same(-w, 0);
            same(-w / 3, 2 * w / 3);
            same(w, 2.5 * w);
            same(-7.3 * w, -2.1 * w);
            same(0, Math.nextDown(w));
            same(0, Math.nextUp(w));
        }
        assertTrue(compared > 1000, "control compared " + compared + " sound domains");
    }
}
