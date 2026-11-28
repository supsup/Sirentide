package com.sirentide.layout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/// Control arm for plan ac536457: wherever the OLD ticks() (main at 5c4e17972ab9, copied verbatim
/// below) was already sound, the fixed ticks() must emit the same values, value for value.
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

    private static int compared;

    private static void same(double a, double b) {
        double min = Math.min(a, b);
        double max = Math.max(a, b);
        if (!(max > min) || !Double.isFinite(max - min)) {
            return;
        }
        List<Double> old = oldTicks(min, max);
        if (!sound(old, min, max)) {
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
