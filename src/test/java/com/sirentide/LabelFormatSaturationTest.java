package com.sirentide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/// Plan 55246f8b: every label and coordinate formatter that went through `long` (a `(long)` cast or
/// `Math.round(v * 1000.0)`) saturated for huge values, printing 9223372036854775807 or a wrongly
/// rounded number. Each formatter is private, so this test calls all 14 bodies directly by
/// reflection. Five of them also have a public path that reaches them with an arbitrary double, and
/// LabelFormatPublicPathTest drives those through it: diagram source reaches PieLayout.formatValue
/// (the pie legend key row), TimelineLayout.num (an event value) and A11yDescriber.num (the desc for
/// sankey, pie, timeline and gantt values); the public SvgEmitter.emit and FontMetrics.textPathD
/// reach SvgEmitter.fmt and FontMetrics.fmt with a caller's coordinates. The other nine format only
/// geometry their own layout derives, so reflection is their only direct drive. A huge value must
/// round-trip through Double.parseDouble to the input, and the named acceptance magnitudes must
/// print in Double.toString's scientific form.
class LabelFormatSaturationTest {

    /// {class, method} for the 14 formatters (13 three-decimal ones plus FontMetrics' two-decimal one).
    static final String[][] SITES = {
        {"com.sirentide.layout.SankeyLayout", "fmt"},
        {"com.sirentide.layout.PieLayout", "formatValue"},
        {"com.sirentide.layout.LabelPlate", "fmt"},
        {"com.sirentide.layout.TimelineLayout", "num"},
        {"com.sirentide.layout.RootSystemLayout", "fmt"},
        {"com.sirentide.layout.DynkinDiagramLayout", "fmt"},
        {"com.sirentide.layout.SequenceLayout", "fmt"},
        {"com.sirentide.layout.KnotDiagramLayout", "fmt"},
        {"com.sirentide.layout.ClassDiagramLayout", "fmt"},
        {"com.sirentide.layout.FlowchartLayout", "fmt"},
        {"com.sirentide.layout.StateDiagramLayout", "fmt"},
        {"com.sirentide.a11y.A11yDescriber", "num"},
        {"com.sirentide.emit.SvgEmitter", "fmt"},
        {"com.sirentide.font.FontMetrics", "fmt"},
    };

    static String call(String cls, String name, double v) throws Exception {
        Method m = Class.forName(cls).getDeclaredMethod(name, double.class);
        m.setAccessible(true);
        return (String) m.invoke(null, v);
    }

    @Test
    void hugeValuesNeverSaturateAndRoundTrip() throws Exception {
        double[] mags = {9.1e15, 1e16, 1e17, 1e18, 9.3e18, 1e19, 1e20, 1e300};
        List<String> failures = new ArrayList<>();
        int checked = 0;
        for (String[] site : SITES) {
            for (double mag : mags) {
                for (double v : new double[] {mag, -mag}) {
                    String s = call(site[0], site[1], v);
                    checked++;
                    String where = site[0] + "." + site[1] + "(" + v + ") = " + s;
                    if (s.contains("9223372036854775807") || s.contains("-9223372036854775808")) {
                        failures.add("saturated: " + where);
                        continue;
                    }
                    double back = Double.parseDouble(s);
                    if (back != v) {
                        failures.add("does not round-trip: " + where);
                    }
                }
            }
            // The named acceptance magnitudes must be in scientific form, not a long.
            for (double v : new double[] {1e19, 1e20, 1e300, -1e20}) {
                String s = call(site[0], site[1], v);
                if (!s.contains("E")) {
                    failures.add("not scientific: " + site[0] + "." + site[1] + "(" + v + ") = " + s);
                }
            }
        }
        assertTrue(checked >= SITES.length * 16, "checked " + checked);
        assertTrue(failures.isEmpty(), failures.size() + " failures:\n" + String.join("\n", failures));
    }

    @Test
    void largestLongNeighbourhoodIsNotWronglyRounded() throws Exception {
        // 2^53 / 1000 < |v| < 2^63: the rounding form used to scale into the saturating range.
        for (String[] site : SITES) {
            for (double v : new double[] {1.0E13, 1.5E15, 4.0E15, 9.0E15, 0x1p62}) {
                String s = call(site[0], site[1], v);
                assertFalse(s.contains("9223372036854775807"), site[0] + " " + v + " -> " + s);
                assertEquals(v, Double.parseDouble(s), site[0] + "." + site[1] + "(" + v + ") = " + s);
            }
        }
    }

    /// The whole-value rule. A formatter that rounds before printing (the 11 three-decimal ones and
    /// FontMetrics' two-decimal one) prints a whole value's long digits only below 2^53, where every
    /// integer is a double, and Double.toString's form at or beyond it. TimelineLayout.num and
    /// DynkinDiagramLayout.fmt print a whole value without rounding it, so main's cast was exact up to
    /// 2^63, and they keep main's long digits up to there. Every expectation is a literal; where it
    /// says main, the formatter must also equal main's verbatim copy in LabelFormatOldControlTest.
    @Test
    void wholeValuesPrintDigitsBelow2To53OrUpTo2To63ForTimelineAndDynkin() throws Exception {
        double below53 = Math.nextDown(0x1p53);   // 9007199254740991
        double below63 = Math.nextDown(0x1p63);   // 9223372036854774784
        // {value, expected text, 1 when main printed the same}
        Object[][] rounding = {
            {below53, "9007199254740991", 1}, {-below53, "-9007199254740991", 1},
            {0x1p53, "9.007199254740992E15", 0}, {-0x1p53, "-9.007199254740992E15", 0},
            {1e16, "1.0E16", 0}, {-1e16, "-1.0E16", 0},
        };
        Object[][] upToLong = {
            {below53, "9007199254740991", 1}, {-below53, "-9007199254740991", 1},
            {0x1p53, "9007199254740992", 1}, {-0x1p53, "-9007199254740992", 1},
            {1e16, "10000000000000000", 1}, {-1e16, "-10000000000000000", 1},
            {below63, "9223372036854774784", 1}, {-below63, "-9223372036854774784", 1},
        };
        List<String> failures = new ArrayList<>();
        int checked = 0;
        for (LabelFormatOldControlTest.Site site : LabelFormatOldControlTest.SITES) {
            boolean keepsLong = site.cls().endsWith(".TimelineLayout")
                || site.cls().endsWith(".DynkinDiagramLayout");
            for (Object[] c : keepsLong ? upToLong : rounding) {
                double v = (Double) c[0];
                String expected = (String) c[1];
                String actual = call(site.cls(), site.method(), v);
                String main = site.old().apply(v);
                checked++;
                String where = site.cls() + "." + site.method() + "(" + v + ") = " + actual
                    + " (main printed " + main + ")";
                if (!expected.equals(actual)) {
                    failures.add("expected " + expected + ": " + where);
                } else if ((Integer) c[2] == 1 && !main.equals(actual)) {
                    failures.add("differs from main: " + where);
                }
            }
        }
        assertEquals(12 * 6 + 2 * 8, checked, "12 rounding sites and 2 long-keeping sites");
        assertTrue(failures.isEmpty(), failures.size() + " of " + checked + " failed:\n"
            + String.join("\n", failures));
    }
}
