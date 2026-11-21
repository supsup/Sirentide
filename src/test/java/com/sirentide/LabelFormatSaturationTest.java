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
/// rounded number. Each formatter is private with no public path that reaches it with an arbitrary
/// double, so each is driven by reflection. A huge value must print in Double.toString's scientific
/// form and round-trip through Double.parseDouble to the input.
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
}
