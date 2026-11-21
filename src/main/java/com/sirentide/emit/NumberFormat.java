package com.sirentide.emit;

/// The shared guard for every label and coordinate formatter that rounds a double to a fixed number
/// of decimals and prints a whole value without a fraction (plan 55246f8b). The old shape,
/// `Math.round(v * 1000.0) / 1000.0` then `Long.toString((long) r)`, goes through `long`, which
/// saturates: a value beyond about 9.2e15 printed as a wrong rounded number, and one beyond 9.2e18
/// printed as `9223372036854775807`. Each helper here keeps the long path only where it is exact and
/// falls back to the double itself (so `Double.toString`'s scientific form) beyond it. Inside the
/// exact range the output is identical to the old code, pinned by LabelFormatOldControlTest.
public final class NumberFormat {

    /// 2^53: from here a double is already an integer, so a three-decimal (or two-decimal) rounding
    /// has no tail to remove and routing it through long is only a hazard.
    private static final double EXACT = 0x1p53;

    private NumberFormat() {
    }

    /// {@code Math.round(v * 1000.0) / 1000.0}, skipped when {@code |v * 1000|} reaches 2^53. NaN is
    /// rounded exactly as before (to 0).
    public static double round3(double v) {
        return roundScaled(v, 1000.0);
    }

    /// {@code Math.round(v * 100.0) / 100.0}, skipped when {@code |v * 100|} reaches 2^53.
    public static double round2(double v) {
        return roundScaled(v, 100.0);
    }

    private static double roundScaled(double v, double scale) {
        double scaled = v * scale;
        if (Math.abs(scaled) >= EXACT) {
            return v;
        }
        return Math.round(scaled) / scale;
    }

    /// {@code Long.toString((long) r)} for a whole value strictly inside the long range, else
    /// {@code Double.toString(r)} (scientific form for huge values; infinities stay "Infinity").
    public static String whole(double r) {
        return Math.abs(r) < 0x1p63 ? Long.toString((long) r) : Double.toString(r);
    }
}
