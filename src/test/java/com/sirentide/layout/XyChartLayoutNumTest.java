package com.sirentide.layout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.lang.reflect.Method;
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
}
