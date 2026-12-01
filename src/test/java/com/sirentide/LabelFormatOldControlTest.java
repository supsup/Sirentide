package com.sirentide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.DoubleFunction;
import org.junit.jupiter.api.Test;

/// THE CONTROL ARM for plan 55246f8b. Each formatter below is a VERBATIM copy of main's formatter at
/// 5c4e17972ab91d54de1e5ba8a41ffaa43502a19d (git show of the file at that sha). Over a sweep of
/// in-range values the new formatter must print exactly what the old one printed, string for string.
/// The sweep keeps non-integers under 9e12 (scaled 9e15, inside the exact rounding range) and
/// integers up to 1e15.
class LabelFormatOldControlTest {

    // ---- verbatim old bodies -------------------------------------------------------------------

    /// Sankey, LabelPlate, Sequence, ClassDiagram, Flowchart, StateDiagram.
    static String oldGuardedFmt(double v) {
        if (!Double.isFinite(v)) {
            v = 0.0;
        }
        double r = Math.round(v * 1000.0) / 1000.0;
        return r == Math.rint(r) ? Long.toString((long) r) : Double.toString(r);
    }

    /// PieLayout.formatValue.
    static String oldPie(double v) {
        double r = Math.round(v * 1000.0) / 1000.0;
        return r == Math.rint(r) ? Long.toString((long) r) : Double.toString(r);
    }

    /// TimelineLayout.num.
    static String oldTimeline(double v) {
        return v == Math.rint(v) ? Long.toString((long) v) : Double.toString(v);
    }

    /// RootSystemLayout.fmt.
    static String oldRootSystem(double value) {
        double rounded = Math.round(value * 1000.0) / 1000.0;
        return rounded == Math.rint(rounded)
            ? Long.toString((long) rounded)
            : Double.toString(rounded);
    }

    /// DynkinDiagramLayout.fmt.
    static String oldDynkin(double v) {
        if (v == Math.rint(v) && !Double.isInfinite(v)) {
            return Long.toString((long) v);
        }
        return Double.toString(Math.round(v * 1000.0) / 1000.0);
    }

    /// KnotDiagramLayout.fmt.
    static String oldKnot(double v) {
        if (!Double.isFinite(v)) {
            return "0";
        }
        double r = Math.round(v * 1000.0) / 1000.0;
        if (r == Math.rint(r) && !Double.isInfinite(r)) {
            return Long.toString((long) r);
        }
        return Double.toString(r);
    }

    /// A11yDescriber.num.
    static String oldA11y(double v) {
        if (!Double.isFinite(v)) {
            return "0";
        }
        double r = Math.round(v * 1000.0) / 1000.0;
        return r == Math.rint(r) ? Long.toString((long) r) : Double.toString(r);
    }

    /// SvgEmitter.fmt (finite inputs only; the non-finite arm throws and is untouched).
    static String oldSvgEmitter(double v) {
        double r = Math.round(v * 1000.0) / 1000.0;
        return r == Math.rint(r)
            ? Long.toString((long) r)
            : Double.toString(r);
    }

    /// FontMetrics.fmt (two decimals).
    static String oldFontMetrics(double v) {
        double r = Math.round(v * 100.0) / 100.0;
        return r == Math.rint(r) && !Double.isInfinite(r) ? Long.toString((long) r) : Double.toString(r);
    }

    record Site(String cls, String method, DoubleFunction<String> old) {}

    static final List<Site> SITES = List.of(
        new Site("com.sirentide.layout.SankeyLayout", "fmt", LabelFormatOldControlTest::oldGuardedFmt),
        new Site("com.sirentide.layout.PieLayout", "formatValue", LabelFormatOldControlTest::oldPie),
        new Site("com.sirentide.layout.LabelPlate", "fmt", LabelFormatOldControlTest::oldGuardedFmt),
        new Site("com.sirentide.layout.TimelineLayout", "num", LabelFormatOldControlTest::oldTimeline),
        new Site("com.sirentide.layout.RootSystemLayout", "fmt", LabelFormatOldControlTest::oldRootSystem),
        new Site("com.sirentide.layout.DynkinDiagramLayout", "fmt", LabelFormatOldControlTest::oldDynkin),
        new Site("com.sirentide.layout.SequenceLayout", "fmt", LabelFormatOldControlTest::oldGuardedFmt),
        new Site("com.sirentide.layout.KnotDiagramLayout", "fmt", LabelFormatOldControlTest::oldKnot),
        new Site("com.sirentide.layout.ClassDiagramLayout", "fmt", LabelFormatOldControlTest::oldGuardedFmt),
        new Site("com.sirentide.layout.FlowchartLayout", "fmt", LabelFormatOldControlTest::oldGuardedFmt),
        new Site("com.sirentide.layout.StateDiagramLayout", "fmt", LabelFormatOldControlTest::oldGuardedFmt),
        new Site("com.sirentide.a11y.A11yDescriber", "num", LabelFormatOldControlTest::oldA11y),
        new Site("com.sirentide.emit.SvgEmitter", "fmt", LabelFormatOldControlTest::oldSvgEmitter),
        new Site("com.sirentide.font.FontMetrics", "fmt", LabelFormatOldControlTest::oldFontMetrics));

    /// Where the old rounding form (scaled by 1000, so by 2^53 / 1000) is still exact.
    static final double RANGE_LIMIT = 9e12;

    static List<Double> sweep() {
        List<Double> out = new ArrayList<>();
        double[] specials = {0.0, -0.0, 0.0005, -0.0005, 0.0015, 0.005, 0.015, 0.125, 0.5, 2.5};
        for (double s : specials) {
            out.add(s);
        }
        for (int i = -3000; i <= 3000; i++) {
            out.add((double) i);
            out.add(i / 1000.0);
            out.add(i / 100.0);
            out.add(i / 7.0);
            out.add(i * 0.1);
        }
        for (double p = 1.0; p <= 1e15; p *= 10.0) {
            for (double base : new double[] {p, 2 * p, 5 * p, 9 * p, p + 0.5, p + 0.125}) {
                if (base >= 9e12 && base != Math.rint(base)) {
                    continue;
                }
                for (double x : new double[] {base, Math.nextUp(base), Math.nextDown(base)}) {
                    if (Math.abs(x) >= 9e12 && x != Math.rint(x)) {
                        continue;
                    }
                    out.add(x);
                    out.add(-x);
                }
            }
        }
        Random rnd = new Random(55246L);
        for (int i = 0; i < 4000; i++) {
            double v = (rnd.nextDouble() - 0.5) * Math.pow(10, rnd.nextInt(13));
            out.add(v);
            out.add(Math.rint(v * 1000.0) / 1000.0);
            out.add(Math.rint(v));
        }
        for (int i = 0; i < 500; i++) {
            out.add((double) (rnd.nextLong() % 1_000_000_000_000_000L));
        }
        return out;
    }

    @Test
    void everySiteMatchesTheOldFormatterInRange() throws Exception {
        List<Double> values = sweep();
        for (Site site : SITES) {
            Method m = Class.forName(site.cls()).getDeclaredMethod(site.method(), double.class);
            m.setAccessible(true);
            int compared = 0;
            boolean rounds = !site.cls().endsWith("TimelineLayout");
            for (double v : values) {
                if (rounds && Math.abs(v) >= RANGE_LIMIT) {
                    continue; // old rounding form is not exact here; see integersBeyondTheOldExactRangeStayWhole
                }
                String expected = site.old().apply(v);
                String actual = (String) m.invoke(null, v);
                assertEquals(expected, actual, site.cls() + "." + site.method() + "(" + v + ")");
                compared++;
            }
            assertTrue(compared > 1000, site.cls() + " compared only " + compared);
        }
    }

    /// Between 9e12 and 1e15 the old rounding form scaled an integer past 2^53 and could print noise
    /// (183249910043254 came out as 1.8324991004325403E14). The new output for a whole value is its
    /// exact long digits.
    @Test
    void integersBeyondTheOldExactRangeStayWhole() throws Exception {
        Random rnd = new Random(7L);
        int compared = 0;
        for (Site site : SITES) {
            Method m = Class.forName(site.cls()).getDeclaredMethod(site.method(), double.class);
            m.setAccessible(true);
            for (int i = 0; i < 1100; i++) {
                double v = (double) (9_000_000_000_000L + (long) (rnd.nextDouble() * 991_000_000_000_000L));
                assertEquals(Long.toString((long) v), m.invoke(null, v), site.cls() + "(" + v + ")");
                compared++;
            }
        }
        assertTrue(compared > 1000 * SITES.size());
    }
}
