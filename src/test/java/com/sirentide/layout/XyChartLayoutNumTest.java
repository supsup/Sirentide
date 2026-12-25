package com.sirentide.layout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sirentide.ir.XyChart;
import com.sirentide.parse.DslParser;
import java.lang.reflect.Method;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/// Plan ac536457: the private tick/value label formatter `XyChartLayout.num` cast an integral double
/// to `long`, which saturates, so 1e20 printed as 9223372036854775807. num is private and its only
/// public path emits glyph outlines, so the formatter is driven by reflection.
class XyChartLayoutNumTest {

    private static String num(double v) throws Exception {
        Method m = XyChartLayout.class.getDeclaredMethod("num", double.class);
        m.setAccessible(true);
        return (String) m.invoke(null, v);
    }

    @Test
    void neverEmitsASaturatedLong() throws Exception {
        double[] big = {1e19, 1e20, -1e20, 1e300, -1e300, 0x1p63, -0x1p64, Double.MAX_VALUE};
        for (double v : big) {
            String s = num(v);
            assertFalse(s.contains("9223372036854775807"), v + " -> " + s);
            assertFalse(s.contains("9223372036854775808"), v + " -> " + s);
            assertEquals(v, Double.parseDouble(s), v + " -> " + s + " must round-trip");
        }
        assertEquals("1.0E20", num(1e20));
        assertEquals("-1.0E20", num(-1e20));
    }

    @Test
    void inRangeValuesFormatAsBefore() throws Exception {
        assertEquals("0", num(0.0));
        assertEquals("5", num(5.0));
        assertEquals("-12", num(-12.0));
        assertEquals("0.5", num(0.5));
        assertEquals("1000000000000", num(1e12));
        assertEquals("4611686018427387904", num(0x1p62));
        assertEquals("2.0E-15", num(2e-15));
    }

    /// Plan 7c22510a: Double.toString turns to E-notation below 1e-3 and, for a fraction, at 1e7.
    @Test
    void smallAndLargeFractionsArePlainDecimals() throws Exception {
        assertEquals("0.0002", num(2e-4));
        assertEquals("-0.0004", num(-4e-4));
        assertEquals("0.000123", num(0.000123));
        assertEquals("0.000000000001", num(1e-12));
        assertEquals("12345678.5", num(12345678.5));
        assertEquals("-98765432.25", num(-98765432.25));
        // The band's edges: just outside it the scientific form is kept on purpose.
        assertEquals("9.0E-13", num(9e-13));
        assertEquals("0.001", num(1e-3));
        assertEquals("9999999.5", num(9999999.5));
        for (double v : new double[] {2e-4, 1.1e-7, 3.3333333333333335e-5, 12345678.9, 1e-12}) {
            assertEquals(v, Double.parseDouble(num(v)), "the plain digits are the same double");
        }
    }

    /// The longer digits must not run off the canvas: every tick label starts at x >= 0, in the bar
    /// layout and in the series layout, and an ordinary chart keeps the fixed margin.
    @Test
    void theLeftMarginGrowsOnlyForLongTickLabels() {
        for (String body : new String[] {
                "xychart\n A : 0.000000000002\n B : 0.000000000009\n",
                "xychart\n A : 20000000\n B : 90000000\n",
                "xychart line\n series: one, two\n A : 0.000002 0.000004\n B : 0.000009 0.000001\n"}) {
            LaidOut laid = XyChartLayout.layout((XyChart) DslParser.parse(body));
            assertTrue(Double.isFinite(minGlyphX(laid)), body + " draws no label at all");
            assertTrue(minGlyphX(laid) >= 0, body + " leftmost label x " + minGlyphX(laid));
            assertTrue(yAxisX(laid) > 40, body + " y axis at " + yAxisX(laid));
        }
        for (String body : new String[] {
                "xychart\n A : 3\n B : 7\n", "xychart\n A : 9000000\n B : 1\n", "xychart\n A : 0.02\n"}) {
            assertEquals(40, yAxisX(XyChartLayout.layout((XyChart) DslParser.parse(body))), body);
        }
    }

    private static double yAxisX(LaidOut laid) {
        for (Shape s : laid.shapes()) {
            if (s instanceof Group g && g.members().getFirst() instanceof Line l && l.x1() == l.x2()) {
                return l.x1();
            }
        }
        throw new AssertionError("no y axis");
    }

    /// The leftmost x of the ungrouped text runs, which are the tick labels and category labels.
    private static double minGlyphX(LaidOut laid) {
        double min = Double.POSITIVE_INFINITY;
        for (Shape s : laid.shapes()) {
            if (s instanceof GlyphRun g) {
                Matcher m = Pattern.compile("[MLQC]\\s*(-?[0-9.]+)").matcher(g.pathD());
                while (m.find()) {
                    min = Math.min(min, Double.parseDouble(m.group(1)));
                }
            }
        }
        return min;
    }
}
