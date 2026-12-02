package com.sirentide.layout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sirentide.api.MathFragment;
import com.sirentide.api.MathFragmentRenderer;
import com.sirentide.api.Outcome;
import com.sirentide.api.RenderResult;
import com.sirentide.api.Sirentide;
import com.sirentide.font.FontMetrics;
import com.sirentide.ir.Pie;
import com.sirentide.ir.Slice;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/// Plan 262a35f4: an inside pie math label whose measured box would leave the canvas (or exceed the
/// room a plain inside label gets) falls back to the plain label and is named through the
/// fragment-guard refusal channel; a fitting one is emitted exactly as before. Thin-slice (leader)
/// and legend labels never reach the math seam, and the tests pin that.
class PieMathLabelFitTest {

    private static final double SIZE = 240;
    private static final FontMetrics FONT = FontMetrics.bundled();

    /// Stub renderer: every `$…$` run becomes a rect of the given box. Counts calls.
    private static final class Stub implements MathFragmentRenderer {
        final double w;
        final double h;
        final double d;
        final AtomicInteger calls = new AtomicInteger();

        Stub(double w, double h, double d) {
            this.w = w;
            this.h = h;
            this.d = d;
        }

        @Override
        public Optional<MathFragment> render(String latex, double fontSizePx) {
            calls.incrementAndGet();
            return Optional.of(new MathFragment(
                "<rect width=\"" + w + "\" height=\"" + (h + d) + "\" y=\"" + (-h) + "\"/>", w, h, d));
        }
    }

    private static Pie single(String label) {
        return new Pie(List.of(new Slice(label, 1)), false, null);
    }

    private static List<Shape> flat(LaidOut l) {
        return Group.flatten(l.shapes());
    }

    private static List<MathBox> mathBoxes(LaidOut l) {
        List<MathBox> out = new ArrayList<>();
        for (Shape s : flat(l)) {
            if (s instanceof MathBox m) {
                out.add(m);
            }
        }
        return out;
    }

    /// Asserts every emitted label glyph and (given the stub's box) every math box is inside the canvas.
    private static void assertContained(LaidOut l, Stub stub) {
        for (Shape s : flat(l)) {
            if (s instanceof GlyphRun g) {
                Matcher m = Pattern.compile("-?\\d+(?:\\.\\d+)?").matcher(g.pathD());
                int i = 0;
                while (m.find()) {
                    double v = Double.parseDouble(m.group());
                    assertTrue(v >= 0 && v <= (i % 2 == 0 ? l.width() : l.height()),
                        "glyph coordinate " + v + " (index " + i + ") must be inside the canvas");
                    i++;
                }
            } else if (s instanceof MathBox b) {
                assertTrue(b.x() >= 0 && b.x() + stub.w <= l.width(),
                    "math box x-extent " + b.x() + ".." + (b.x() + stub.w) + " must be inside 0.." + l.width());
                assertTrue(b.y() - stub.h >= 0 && b.y() + stub.d <= l.height(),
                    "math box y-extent " + (b.y() - stub.h) + ".." + (b.y() + stub.d) + " must be inside 0.." + l.height());
            }
        }
    }

    private record Armed(LaidOut laid, List<String> unfit) {}

    /// Lays out ONCE and returns the layout plus the fallbacks that same layout recorded (Sirentide
    /// 1509 and 1519: no replay). Asserts the record matches the drawing: a math slice is either
    /// drawn as a MathBox or recorded as a fallback, and the recording layout draws exactly what the
    /// plain entry point draws.
    private static Armed layoutArmed(Pie pie, MathFragmentRenderer math) {
        List<String> unfit = new ArrayList<>();
        LaidOut l = PieLayout.layout(pie, math, unfit);
        long mathSlices = pie.slices().stream().filter(x -> MathLabel.hasMath(x.label())).count();
        assertEquals(mathSlices - unfit.size(), mathBoxes(l).size(),
            "record and drawing agree: every math slice is either drawn as a MathBox or recorded as unfit");
        assertEquals(PieLayout.layout(pie, math), l, "recording does not change the layout");
        return new Armed(l, unfit);
    }

    /// A renderer whose fragment width changes from call to call (Lattice's probe in 1509): the
    /// public seam promises no stability, so a second measurement could describe another render.
    private static final class Changing implements MathFragmentRenderer {
        final double[] widths;
        final AtomicInteger calls = new AtomicInteger();

        Changing(double... widths) {
            this.widths = widths;
        }

        @Override
        public Optional<MathFragment> render(String latex, double fontSizePx) {
            int i = calls.getAndIncrement();
            double w = widths[Math.min(i, widths.length - 1)];
            return Optional.of(new MathFragment(
                "<rect width=\"" + w + "\" height=\"11\" y=\"-9\"/>", w, 9, 2));
        }
    }

    @Test
    void aNarrowFirstRenderIsEmittedAndNotNamedEvenIfALaterCallWouldBeWide() {
        Changing r = new Changing(20, 500);
        RenderResult res = Sirentide.renderWithDiagnostics("pie\n  \"$x$\" : 1\n", r);
        assertEquals(1, r.calls.get(), "the renderer is called once: no second measurement");
        assertTrue(res.svg().contains("<rect width=\"20.0\""), "the narrow math was emitted: " + res.svg());
        assertEquals(Outcome.OK, res.diagnostics().outcome());
        assertEquals("", res.diagnostics().detail(), "no fallback is claimed for a label baked as math");
    }

    @Test
    void aWideFirstRenderFallsBackAndIsNamedEvenIfALaterCallWouldBeNarrow() {
        Changing r = new Changing(500, 20);
        RenderResult res = Sirentide.renderWithDiagnostics("pie\n  \"$x$\" : 1\n", r);
        assertEquals(1, r.calls.get(), "the renderer is called once: no second measurement");
        assertFalse(res.svg().contains("<rect width="), "no math fragment was emitted: " + res.svg());
        assertEquals("pie math-label fallback: $x$", res.diagnostics().detail(),
            "the fallback the bake took is named");
    }

    @Test
    void wideMathLabelFallsBackToPlainAndIsNamed() {
        Stub stub = new Stub(500, 10, 0);   // Pip's ST-04 case
        Armed a = layoutArmed(single("$x$"), stub);
        assertTrue(mathBoxes(a.laid()).isEmpty(), "a 500-wide fragment must not be emitted as a MathBox");
        assertTrue(flat(a.laid()).stream().anyMatch(s -> s instanceof GlyphRun),
            "the plain label (raw source) is drawn instead");
        assertContained(a.laid(), stub);
        assertEquals(List.of("$x$"), a.unfit(), "the replay names the fallback");
    }

    @Test
    void tallMathLabelFallsBackToPlainAndIsNamed() {
        Stub stub = new Stub(10, 500, 0);
        Armed a = layoutArmed(single("$x$"), stub);
        assertTrue(mathBoxes(a.laid()).isEmpty(), "a 500-tall fragment must not be emitted as a MathBox");
        assertTrue(flat(a.laid()).stream().anyMatch(s -> s instanceof GlyphRun));
        assertContained(a.laid(), stub);
        assertEquals(List.of("$x$"), a.unfit(), "the replay names the fallback");
    }

    @Test
    void deepMathLabelBelowTheBaselineFallsBack() {
        // Deep fragment: descends 500 below the baseline.
        Stub stub = new Stub(10, 5, 500);
        Armed a = layoutArmed(single("$x$"), stub);
        assertTrue(mathBoxes(a.laid()).isEmpty());
        assertContained(a.laid(), stub);
        assertEquals(List.of("$x$"), a.unfit());
    }

    @Test
    void wideButCanvasSizedFragmentStillFallsBackBecausePlainRoomIsTheTighterBound() {
        // 150 wide fits 0..240 when centred (lx=120) but is wider than the 100px a plain label gets.
        Stub stub = new Stub(150, 10, 0);
        Armed a = layoutArmed(single("$x$"), stub);
        assertTrue(mathBoxes(a.laid()).isEmpty());
        assertEquals(List.of("$x$"), a.unfit());
    }

    @Test
    void fittingMathLabelIsEmittedExactlyAsBefore() {
        Stub stub = new Stub(20, 9, 2);
        Armed a = layoutArmed(single("$x$"), stub);
        assertTrue(a.unfit().isEmpty(), "a fitting label is not named");
        assertContained(a.laid(), stub);

        // Verbatim copy of main's behaviour for this input: one slice, mid = 6 o'clock, centred on
        // its composite width at LABEL_RADIUS (0.62 * 100), baseline = y + 0.35 * 11.
        double lx = 120 + 100 * 0.62 * Math.cos(Math.PI / 2);
        double ly = 120 + 100 * 0.62 * Math.sin(Math.PI / 2);
        String fill = Colors.contrastFill(Colors.PALETTE[0]);
        MathLabel.Measured mm = MathLabel.measure("$x$", 11, FONT, stub);
        List<Shape> expected = new ArrayList<>();
        MathLabel.emit(mm, lx - mm.width() / 2, ly + 11 * 0.35, fill, 11, FONT, expected);
        List<Shape> actual = new ArrayList<>(flat(a.laid()));
        actual.removeIf(s -> s instanceof Wedge);
        assertEquals(expected, actual, "fitting math label geometry is unchanged");
        assertEquals(1, mathBoxes(a.laid()).size());
    }

    @Test
    void fittingFragmentMatchesTheNullRendererFreePathForPlainLabels() {
        // A plain label never touches the math seam: output identical with and without a renderer.
        Pie pie = single("Plain");
        assertEquals(PieLayout.layout(pie), PieLayout.layout(pie, new Stub(500, 10, 0)));
    }

    @Test
    void thinSliceLeaderLabelsNeverReachTheMathSeam() {
        // 99 : 1 -> the second slice sweeps ~3.6 degrees, below THIN_SLICE (15 degrees).
        Pie pie = new Pie(List.of(new Slice("Big", 99), new Slice("$t$", 1)), false, null);
        Stub stub = new Stub(500, 10, 0);
        LaidOut l = PieLayout.layout(pie, stub);
        assertEquals(0, stub.calls.get(), "no math render for a thin slice's outside label");
        assertTrue(mathBoxes(l).isEmpty(), "no math fragment emitted on the leader-label path");
        assertContained(l, stub);
        assertTrue(flat(l).stream().anyMatch(s -> s instanceof Line), "control: the leader line was drawn");
    }

    @Test
    void legendRowsNeverReachTheMathSeam() {
        Pie pie = new Pie(List.of(new Slice("$x$", 1), new Slice("$y$", 2)), true, null);
        Stub stub = new Stub(500, 10, 0);
        LaidOut l = PieLayout.layout(pie, stub);
        assertEquals(0, stub.calls.get(), "no math render for legend rows");
        assertTrue(mathBoxes(l).isEmpty(), "no math fragment emitted in legend mode");
        assertEquals(PieLayout.layout(pie), l, "legend output is renderer-independent");
    }

    private static final String GUARD_TEXT = "failed the fragment guard";

    @Test
    void theFallbackIsNamedOnTheDiagnosticsResultAndTheSvgStaysInsideTheViewBox() {
        Stub stub = new Stub(500, 10, 0);
        RenderResult r = Sirentide.renderWithDiagnostics("pie\n  \"$x$\" : 1\n", stub);
        assertEquals(Outcome.OK, r.diagnostics().outcome(), "the bake still succeeds: " + r.diagnostics().message());
        assertEquals("Rendered, but 1 math label did not fit inside its slice and was baked as the plain "
            + "label ($x$). Use a shorter formula or `pie legend`.", r.diagnostics().message());
        assertEquals("pie math-label fallback: $x$", r.diagnostics().detail());
        assertFalse(r.diagnostics().message().contains(GUARD_TEXT), "a fit fallback is not a guard failure");
        assertFalse(r.svg().contains("<rect width=\"500"), "the 500-wide fragment is not in the SVG");
        assertTrue(r.svg().contains("viewBox=\"0 0 240 240\""), r.svg());
    }

    @Test
    void severalFallbacksAreCountedAndNamed() {
        Stub stub = new Stub(500, 10, 0);
        RenderResult r = Sirentide.renderWithDiagnostics("pie\n  \"$a$\" : 1\n  \"$b$\" : 1\n", stub);
        assertEquals("Rendered, but 2 math labels did not fit inside their slice and were baked as the "
            + "plain label ($a$, $b$). Use a shorter formula or `pie legend`.", r.diagnostics().message());
        assertEquals("pie math-label fallback: $a$; $b$", r.diagnostics().detail());
        assertFalse(r.diagnostics().message().contains(GUARD_TEXT));
    }

    @Test
    void aDroppedThinSliceAndAMathFallbackShareOneDiagnostics() {
        Stub stub = new Stub(500, 10, 0);
        // PieTest's drop fixture with its first slice made a (too wide) math label.
        String dsl = "pie\n\"$w$\" : 25\n\"right outside label that should clip\" : 1\n\"rest\" : 74";
        String dropOnly = Sirentide.renderWithDiagnostics(dsl).diagnostics().message();
        assertTrue(dropOnly.startsWith("Rendered, but 1 thin-slice label"), "control: the thin slice drops: " + dropOnly);
        RenderResult both = Sirentide.renderWithDiagnostics(dsl, stub);
        String msg = both.diagnostics().message();
        assertTrue(msg.startsWith(dropOnly), "existing drop sentence byte-identical, new one appended: " + msg);
        assertEquals(dropOnly + " Also, 1 math label did not fit inside its slice and was baked as the plain "
            + "label ($w$). Use a shorter formula or `pie legend`.", msg);
        assertEquals("pie outside-label drop: right outside label that should clip; pie math-label fallback: $w$",
            both.diagnostics().detail());
        assertFalse(msg.contains(GUARD_TEXT));
    }

    @Test
    void aPieWithNoFallbackGetsExactlyTheDiagnosticsMainGives() {
        String dsl = "pie\n  \"$x$\" : 1\n";
        Stub fits = new Stub(20, 9, 2);
        assertEquals(Sirentide.renderWithDiagnostics("pie\n  \"Plain\" : 1\n").diagnostics(),
            Sirentide.renderWithDiagnostics("pie\n  \"Plain\" : 1\n", new Stub(500, 10, 0)).diagnostics());
        assertEquals("", Sirentide.renderWithDiagnostics(dsl, fits).diagnostics().detail(),
            "a fitting math label adds no caveat");
        List<String> recorded = new ArrayList<>();
        PieLayout.layout(single("$x$"), null, recorded);
        assertEquals(List.of(), recorded, "null renderer: nothing recorded");
    }
}
