package com.sirentide.emit;

/// The shared guard for every label and coordinate formatter that rounds a double to a fixed number
/// of decimals and prints a whole value without a fraction (plan 55246f8b). The old shape,
/// `Math.round(v * 1000.0) / 1000.0` then `Long.toString((long) r)`, goes through `long`, which
/// saturates: once the scaled value passed 2^63 the rounding returned Long.MAX_VALUE, so the value
/// printed as Long.MAX_VALUE over the scale (9223372036854776 for three decimals), and once a whole
/// value itself passed 2^63 the cast printed 9223372036854775807. Between 2^53 / 1000 and 2^53 the
/// scaled value is no longer exact, so an integer could come back as a nearby double and print as
/// noise.
///
/// The rules, in one place:
/// - Rounding ({@code round3}, {@code round2}) is skipped once the scaled value reaches 2^53: from
///   there the scaled value is not exact, and a value that large has no fractional tail to remove.
/// - {@code whole} prints a whole value's long digits only while {@code |r| < 2^53}, where every
///   integer is a double, and `Double.toString(r)` at or beyond 2^53 (1e16 prints as 1.0E16). It
///   serves the formatters that round first: the eleven three-decimal ones and FontMetrics. At or
///   beyond 2^53 their old output was digits only up to the scale's saturation point (about 9.2e15
///   for three decimals, 9.2e16 for two) and a saturated long past it; this rule gives that whole
///   band one form, so 2^53 itself now prints as 9.007199254740992E15 where the old code printed
///   9007199254740992.
/// - {@code wholeUpToLong} prints the long digits while {@code |r| < 2^63} and `Double.toString(r)`
///   beyond. It serves TimelineLayout.num and DynkinDiagramLayout.fmt's whole branch, which print a
///   whole value without rounding it: their old cast was exact all the way to 2^63, so up to there
///   they print exactly what the old code printed.
///
/// Never a saturated long, never a wrongly rounded number. Inside the old exact range the output is
/// identical to the old code, pinned by LabelFormatOldControlTest; the 2^53 and 2^63 boundaries are
/// pinned by LabelFormatSaturationTest.
public final class NumberFormat {

    /// 2^53: from here every double is an integer and not every integer is a double.
    private static final double EXACT = 0x1p53;

    /// 2^63: the first magnitude a `(long)` cast cannot hold.
    private static final double LONG_LIMIT = 0x1p63;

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

    /// For a formatter that rounds first: {@code Long.toString((long) r)} for a whole value with
    /// {@code |r| < 2^53}, else {@code Double.toString(r)} (infinities stay "Infinity").
    public static String whole(double r) {
        return Math.abs(r) < EXACT ? Long.toString((long) r) : Double.toString(r);
    }

    /// For a formatter that prints a whole value without rounding it (TimelineLayout.num,
    /// DynkinDiagramLayout.fmt): {@code Long.toString((long) r)} for a whole value with
    /// {@code |r| < 2^63}, where the cast is exact, else {@code Double.toString(r)}.
    public static String wholeUpToLong(double r) {
        return Math.abs(r) < LONG_LIMIT ? Long.toString((long) r) : Double.toString(r);
    }
}
