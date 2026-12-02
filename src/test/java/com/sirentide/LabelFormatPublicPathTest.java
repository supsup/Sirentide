package com.sirentide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sirentide.api.Sirentide;
import com.sirentide.emit.SvgEmitter;
import com.sirentide.font.EmittedText;
import com.sirentide.font.FontMetrics;
import com.sirentide.ir.Pie;
import com.sirentide.ir.Timeline;
import com.sirentide.layout.GlyphRun;
import com.sirentide.layout.Group;
import com.sirentide.layout.LaidOut;
import com.sirentide.layout.PieLayout;
import com.sirentide.layout.Rect;
import com.sirentide.layout.TimelineLayout;
import com.sirentide.parse.DslParser;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/// Plan 55246f8b, acceptance item 1: "tests drive each site through its public path where one
/// exists". LabelFormatSaturationTest calls the 14 formatter bodies by reflection; this class drives,
/// from the outside, every formatter that a public path reaches with an arbitrary double, and reads
/// the value back out of the output.
///
/// Diagram source (user data) reaches three formatters:
/// - PieLayout.formatValue: the `pie legend` key row text, label + two spaces + value (PieLayout:346).
/// - TimelineLayout.num: an event's value text when the token is not an ISO date (TimelineLayout:108).
/// - A11yDescriber.num: the `<desc>` text for sankey flows (A11yDescriber:214), pie slices (:713),
///   timeline events (:904) and gantt starts and ends (:925-926).
///
/// Public programmatic methods reach two more with a caller's double (no diagram source does):
/// - SvgEmitter.fmt through SvgEmitter.emit(LaidOut) (every emitted coordinate).
/// - FontMetrics.fmt through FontMetrics.textPathD (the glyph outline coordinates from its origin).
///
/// The other nine (Sankey, LabelPlate, RootSystem, Dynkin, Sequence, Knot, ClassDiagram, Flowchart,
/// StateDiagram) format only geometry their own layout derives; LabelFormatSaturationTest covers them.
///
/// How a value is located in the output:
/// - Glyph text (pie key row, timeline value). Text is baked as glyph outlines, never as text, so the
///   test arms the glyph-emission tap (EmittedText, which records every run FontMetrics.textPathD
///   bakes) around the public layout (PieLayout.layout, TimelineLayout.layout) of the parsed source
///   and picks the run by its label: the pie key row is the run starting "Q  ", the timeline value is
///   the run that is not the label "Q". It also requires one outline per distinct run and every
///   outline of that layout to appear verbatim in Sirentide.render of the same source, so the scene
///   tapped is the scene the public facade bakes.
/// - Description text. Sirentide.render's `<desc>` with one element per diagram is a fixed sentence;
///   the value is what lies between that sentence's fixed prefix and its final `.` (or `to`).
/// - SvgEmitter: the `x` attribute of the one `<rect>`. FontMetrics: the first coordinate after `M`.
///
/// Every located value must parse back (Double.parseDouble) to exactly the input, the whole output
/// must carry no saturated long, and beyond the long range (|v| >= 2^63) the value must be
/// Double.toString's form, as the plan's acceptance names. Each site also has in-range controls whose
/// text is what main (5c4e1797) prints, so the fix leaves ordinary values alone.
class LabelFormatPublicPathTest {

    /// What a saturated long path prints: Long.MAX_VALUE, Long.MAX_VALUE / 1000 (the three-decimal
    /// rounding's saturation, as printed back through the cast), Long.MIN_VALUE.
    private static final String[] SATURATED = {
        "9223372036854775807", "9223372036854776", "-9223372036854775808"};

    /// Source tokens past the old exact ranges: 1e16 * 1000 is past 2^63 (the rounding saturated);
    /// 1e19 and up are past 2^63 itself (the cast saturated).
    private static final String[] HUGE = {"1e16", "1e19", "1e20", "1e300"};

    private static final String[] HUGE_SIGNED = {
        "1e16", "1e19", "1e20", "1e300", "-1e16", "-1e19", "-1e20", "-1e300"};

    // ---- assertions ------------------------------------------------------------------------------

    /// Records why `token` (located in `output`) is not a faithful print of `v`, or nothing.
    private static void faithful(List<String> failures, String where, String output, String token,
                                 double v) {
        for (String s : SATURATED) {
            if (output.contains(s)) {
                failures.add(where + ": saturated long " + s + " in output: " + output);
                return;
            }
        }
        double back;
        try {
            back = Double.parseDouble(token);
        } catch (NumberFormatException e) {
            failures.add(where + ": value text \"" + token + "\" does not parse; output: " + output);
            return;
        }
        if (Double.doubleToLongBits(back) != Double.doubleToLongBits(v)) {
            failures.add(where + ": value text \"" + token + "\" parses to " + back + ", not " + v);
            return;
        }
        if (Math.abs(v) >= 0x1p63 && !token.equals(Double.toString(v))) {
            failures.add(where + ": value text \"" + token + "\" is not Double.toString's \""
                + Double.toString(v) + "\"");
        }
    }

    private static void assertNoFailures(List<String> failures, int checked) {
        assertTrue(failures.isEmpty(),
            failures.size() + " of " + checked + " values failed:\n" + String.join("\n", failures));
    }

    // ---- glyph text: the emission tap around a public layout, bound to the facade's SVG ----------

    /// The distinct text runs the public layout of `src` bakes, after checking that the facade bakes
    /// the same scene: every GlyphRun outline of that layout appears verbatim in Sirentide.render(src),
    /// and there is one outline per distinct run. Distinct, because TimelineLayout passes each label
    /// through textPathD twice (once to measure its box, once to emit it), so its tap holds every run
    /// twice; the pie legend holds each once.
    private static List<String> bake(String src, Supplier<LaidOut> layout) {
        LaidOut laid;
        List<String> runs;
        EmittedText.arm();
        try {
            laid = layout.get();
            runs = EmittedText.collected().lines().filter(r -> !r.isEmpty()).distinct().toList();
        } finally {
            EmittedText.disarm();
        }
        List<GlyphRun> glyphs = Group.flatten(laid.shapes()).stream()
            .filter(GlyphRun.class::isInstance).map(GlyphRun.class::cast).toList();
        assertEquals(runs.size(), glyphs.size(), "one outline per distinct baked run: " + runs);
        String svg = Sirentide.render(src);
        for (GlyphRun g : glyphs) {
            assertTrue(svg.contains("d=\"" + g.pathD() + "\""),
                "Sirentide.render bakes the same outlines as the public layout (runs " + runs + "): "
                    + src);
        }
        return runs;
    }

    /// The `pie legend` key row for the slice labelled Q: the one run starting "Q  " (PieLayout:346).
    private static String pieKeyRow(String src) {
        Pie pie = (Pie) DslParser.parse(src);
        List<String> rows = bake(src, () -> PieLayout.layout(pie)).stream()
            .filter(r -> r.startsWith("Q  ")).toList();
        assertEquals(1, rows.size(), "exactly one key row for slice Q: " + rows);
        return rows.get(0);
    }

    /// The value run of a one-event timeline labelled Q: the one baked run that is not the label.
    private static String timelineValueRun(String src) {
        Timeline tl = (Timeline) DslParser.parse(src);
        List<String> runs = bake(src, () -> TimelineLayout.layout(tl));
        List<String> values = runs.stream().filter(r -> !r.equals("Q")).toList();
        assertTrue(runs.contains("Q") && values.size() == 1,
            "a one-event timeline bakes its label Q and one value run: " + runs);
        return values.get(0);
    }

    /// 1e19, 1e20 and 1e300. 1e16 has its own test below.
    @Test
    void pieLegendKeyRowPrintsHugeSliceValuesFaithfully() {
        List<String> failures = new ArrayList<>();
        // Positive only: the legend skips a slice with value <= 0 (see the negative-slice test).
        String[] toks = {"1e19", "1e20", "1e300"};
        for (String tok : toks) {
            String row = pieKeyRow("pie legend\n  \"Q\" : " + tok + "\n");
            faithful(failures, "pie legend key row, slice " + tok, row, row.substring(3),
                Double.parseDouble(tok));
        }
        assertNoFailures(failures, toks.length);
    }

    /// 1e16 is past the three-decimal rounding's exact range (1e16 * 1000 > 2^63). The key row must
    /// still carry a value that parses back to 1e16. The row is ellipsized to the key column
    /// (PieLayout:345-346), which holds "Q  " and 16 digits, so a 17-digit form loses its tail there.
    @Test
    void pieLegendKeyRowPrints1e16Faithfully() {
        List<String> failures = new ArrayList<>();
        String row = pieKeyRow("pie legend\n  \"Q\" : 1e16\n");
        faithful(failures, "pie legend key row, slice 1e16", row, row.substring(3), 1e16);
        assertNoFailures(failures, 1);
    }

    @Test
    void pieLegendKeyRowInRangeControlsMatchMain() {
        assertEquals("Q  1234.5", pieKeyRow("pie legend\n  \"Q\" : 1234.5\n"));
        assertEquals("Q  42", pieKeyRow("pie legend\n  \"Q\" : 42\n"));
        assertEquals("Q  0.123", pieKeyRow("pie legend\n  \"Q\" : 0.1234\n"));
    }

    /// Evidence for the claim "no public path carries a NEGATIVE value to PieLayout.formatValue": the
    /// legend layout skips a slice with value <= 0 before building its key row (PieLayout:329), so a
    /// negative slice bakes no key row. Its value still reaches the description (pie desc test below).
    @Test
    void pieLegendBakesNoKeyRowForANegativeSlice() {
        String src = "pie legend\n  \"P\" : 1\n  \"Q\" : -1e20\n";
        Pie pie = (Pie) DslParser.parse(src);
        assertEquals(2, pie.slices().size(), "the parser keeps the negative slice in the IR");
        assertEquals(List.of("P  1"), bake(src, () -> PieLayout.layout(pie)));
    }

    @Test
    void timelineEventValuePrintsHugeValuesFaithfully() {
        List<String> failures = new ArrayList<>();
        for (String tok : HUGE_SIGNED) {
            String run = timelineValueRun("timeline\n  \"Q\" : " + tok + "\n");
            faithful(failures, "timeline event value " + tok, run, run, Double.parseDouble(tok));
        }
        assertNoFailures(failures, HUGE_SIGNED.length);
    }

    @Test
    void timelineEventValueInRangeControlsMatchMain() {
        assertEquals("42", timelineValueRun("timeline\n  \"Q\" : 42\n"));
        assertEquals("1234.5", timelineValueRun("timeline\n  \"Q\" : 1234.5\n"));
        assertEquals("-7", timelineValueRun("timeline\n  \"Q\" : -7\n"));
    }

    // ---- description text: Sirentide.render's <desc> --------------------------------------------

    private static String desc(String src) {
        String svg = Sirentide.render(src);
        int a = svg.indexOf("<desc>");
        int b = svg.indexOf("</desc>");
        assertTrue(a >= 0 && b > a, "the bake carries a <desc> (it did not degrade): " + svg);
        return svg.substring(a + "<desc>".length(), b);
    }

    /// The text between `prefix` and the final `.` of the desc, or null with a recorded failure.
    private static String between(List<String> failures, String where, String desc, String prefix) {
        if (!desc.startsWith(prefix) || !desc.endsWith(".")) {
            failures.add(where + ": desc is not \"" + prefix + "<value>.\": " + desc);
            return null;
        }
        return desc.substring(prefix.length(), desc.length() - 1);
    }

    private static final String PIE_DESC = "Pie chart with 1 slice: Q ";
    private static final String TIMELINE_DESC = "Timeline with 1 event: Q ";
    private static final String GANTT_DESC = "Gantt chart with 1 task: Q ";
    private static final String SANKEY_DESC = "Sankey diagram with 2 nodes and 1 flow. Flows: A to B ";

    @Test
    void descPrintsHugeSliceEventTaskAndFlowValuesFaithfully() {
        List<String> failures = new ArrayList<>();
        int checked = 0;
        for (String tok : HUGE_SIGNED) {
            double v = Double.parseDouble(tok);
            // Pie: the description lists every slice, a negative one included (A11yDescriber:713).
            String d = desc("pie\n  \"Q\" : " + tok + "\n");
            String t = between(failures, "pie desc " + tok, d, PIE_DESC);
            if (t != null) {
                faithful(failures, "pie desc " + tok, d, t, v);
            }
            // Timeline (A11yDescriber:904).
            d = desc("timeline\n  \"Q\" : " + tok + "\n");
            t = between(failures, "timeline desc " + tok, d, TIMELINE_DESC);
            if (t != null) {
                faithful(failures, "timeline desc " + tok, d, t, v);
            }
            // Gantt, start and end both `tok` (A11yDescriber:925-926); ` - ` splits a signed range.
            d = desc("gantt\n  \"Q\" : " + tok + " - " + tok + "\n");
            t = between(failures, "gantt desc " + tok, d, GANTT_DESC);
            if (t != null) {
                String[] span = t.split(" to ", -1);
                if (span.length != 2) {
                    failures.add("gantt desc " + tok + ": not \"<start> to <end>\": " + d);
                } else {
                    faithful(failures, "gantt desc start " + tok, d, span[0], v);
                    faithful(failures, "gantt desc end " + tok, d, span[1], v);
                }
            }
            checked += 4;   // pie, timeline, gantt start, gantt end
        }
        // Sankey: positive only, the parser drops a non-positive flow (see the refusal test below).
        for (String tok : HUGE) {
            String d = desc("sankey\n  A,B," + tok + "\n");
            String t = between(failures, "sankey desc " + tok, d, SANKEY_DESC);
            if (t != null) {
                faithful(failures, "sankey desc " + tok, d, t, Double.parseDouble(tok));
            }
            checked++;
        }
        assertNoFailures(failures, checked);
    }

    @Test
    void descInRangeControlsMatchMain() {
        assertEquals("Pie chart with 1 slice: Q 1234.5.", desc("pie\n  \"Q\" : 1234.5\n"));
        assertEquals("Pie chart with 1 slice: Q 0.123.", desc("pie\n  \"Q\" : 0.1234\n"));
        assertEquals("Timeline with 1 event: Q 42.", desc("timeline\n  \"Q\" : 42\n"));
        assertEquals("Gantt chart with 1 task: Q 2 to 5.5.", desc("gantt\n  \"Q\" : 2-5.5\n"));
        assertEquals(SANKEY_DESC + "42.", desc("sankey\n  A,B,42\n"));
    }

    /// Evidence for the claim "no diagram source carries a NEGATIVE value to the sankey description":
    /// the parser drops a flow whose value is not positive (DslParser:4859), so no flow is described.
    @Test
    void sankeyParserDropsANegativeFlowBeforeTheDescription() {
        assertEquals("Sankey diagram with 0 nodes and 0 flows.", desc("sankey\n  A,B,-1e20\n"));
    }

    // ---- public programmatic methods ---------------------------------------------------------------

    private static String emittedRectX(double x) {
        String svg = SvgEmitter.emit(new LaidOut(10, 10, List.of(new Rect(x, 0, 1, 1, "#000000"))));
        int a = svg.indexOf("<rect x=\"");
        assertTrue(a >= 0, "one <rect> emitted: " + svg);
        a += "<rect x=\"".length();
        return svg.substring(a, svg.indexOf('"', a));
    }

    @Test
    void svgEmitterPrintsHugeCoordinatesFaithfully() {
        List<String> failures = new ArrayList<>();
        for (String tok : HUGE_SIGNED) {
            double v = Double.parseDouble(tok);
            String x = emittedRectX(v);
            faithful(failures, "SvgEmitter.emit rect x " + tok, x, x, v);
        }
        assertNoFailures(failures, HUGE_SIGNED.length);
    }

    @Test
    void svgEmitterInRangeControlsMatchMain() {
        assertEquals("1234.5", emittedRectX(1234.5));
        assertEquals("42", emittedRectX(42));
        assertEquals("0.123", emittedRectX(0.1234));
    }

    private static String firstPathX(double originX) {
        String d = FontMetrics.bundled().textPathD("l", originX, 0, 12);
        assertTrue(d.startsWith("M "), "a glyph outline starts with M: " + d);
        return d.substring(2, d.indexOf(' ', 2));
    }

    /// From 1e19 the glyph's own offset from its origin (under 12 px at 12 px) is below half a unit in
    /// the last place of the origin, so the first coordinate is the origin exactly. 1e16 is left out:
    /// there the offset is representable and the coordinate is not the origin.
    @Test
    void fontMetricsTextPathPrintsHugeOriginsFaithfully() {
        List<String> failures = new ArrayList<>();
        String[] toks = {"1e19", "1e20", "1e300", "-1e19", "-1e20", "-1e300"};
        for (String tok : toks) {
            double v = Double.parseDouble(tok);
            String x = firstPathX(v);
            faithful(failures, "FontMetrics.textPathD first x, origin " + tok, x, x, v);
        }
        assertNoFailures(failures, toks.length);
    }

    /// The literals were read from the lane; the red run at main (5c4e1797) prints the same.
    @Test
    void fontMetricsTextPathInRangeControlsMatchMain() {
        assertEquals("3.12", firstPathX(0));
        assertEquals("1003.12", firstPathX(1000));
    }
}
