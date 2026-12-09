package com.sirentide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sirentide.api.MathFragmentRenderer;
import com.sirentide.api.Sirentide;
import com.sirentide.ir.Diagram;
import com.sirentide.ir.SeqMessage;
import com.sirentide.ir.Sequence;
import com.sirentide.math.LatteXMathFragmentRenderer;
import com.sirentide.parse.DslParser;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/// Sirentide's sixth diagram type: a sequence diagram — actor heads + lifelines + arrowed labeled
/// messages, laid out by pure grid arithmetic (docs/DESIGN.md §M1, the founding go/no-go
/// demonstrator). Tests parse (first-seen actors, the reply arrow, optional labels, malformed drops,
/// self-messages), the contract-clean render (rects + lifelines + message lines/arrowheads + glyph
/// labels, no <text>), and the containment invariant (no x escapes the declared canvas width).
class SequenceTest {

    private static int count(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) {
            n++;
        }
        return n;
    }

    private static Sequence parse(String dsl) {
        Diagram d = DslParser.parse(dsl);
        assertTrue(d instanceof Sequence, "parses to a Sequence, not " + d.getClass().getSimpleName());
        return (Sequence) d;
    }

    // -- parse ----------------------------------------------------------------

    @Test
    void noSpaceColonLabelParses() {
        // REGRESSION (Lattice, sirentide/33): the verdict-fix batch split labels at " : "
        // (space-colon-space), silently breaking the common no-space form — `A ->> B: hi`
        // parsed as a bogus actor "B: hi" with NO label. The delimiter is the FIRST colon,
        // any spacing; the label is stripped BEFORE the arrow scan so arrows-in-labels stay inert.
        Sequence s = (Sequence) DslParser.parse("sequence\nA ->> B: hi\n");
        assertEquals(java.util.List.of("A", "B"), s.actors(), "B, not 'B: hi'");
        assertEquals("hi", s.messages().get(0).label());
        Sequence tight = (Sequence) DslParser.parse("sequence\nA ->> B:hi\nB -->> A : ok: sure\n");
        assertEquals("hi", tight.messages().get(0).label(), "tight colon form");
        assertEquals("ok: sure", tight.messages().get(1).label(), "a colon INSIDE the label survives");
    }

    @Test
    void parsesActorsFirstSeenIncludingBothEndpoints() {
        Sequence s = parse("sequence\nAlice ->> Bob : Request token\nBob -->> Alice : Token\n"
            + "Carol ->> Alice : Ping\n");
        // First-seen order across BOTH endpoints: Alice, Bob (from msg1), then Carol (from msg3).
        assertEquals(List.of("Alice", "Bob", "Carol"), s.actors());
    }

    @Test
    void replyArrowSetsReplyAndCallDoesNot() {
        Sequence s = parse("sequence\nAlice ->> Bob : Request token\nBob -->> Alice : Token\n");
        assertEquals(2, s.messages().size());
        assertFalse(s.messages().get(0).reply(), "->> is a call");
        assertEquals("Request token", s.messages().get(0).label());
        assertTrue(s.messages().get(1).reply(), "-->> is a reply");
        assertEquals("Token", s.messages().get(1).label());
        // The longer -->> wins even though it contains ->> as a substring.
        assertEquals("Bob", s.messages().get(1).from());
        assertEquals("Alice", s.messages().get(1).to());
    }

    @Test
    void labelIsOptional() {
        Sequence s = parse("sequence\nAlice ->> Bob\n");
        assertEquals(1, s.messages().size());
        assertNull(s.messages().get(0).label(), "no colon → no label");
        assertEquals("Alice", s.messages().get(0).from());
        assertEquals("Bob", s.messages().get(0).to());
    }

    @Test
    void malformedLinesAreDroppedNotThrown() {
        Sequence s = parse("sequence\nA ->> B : x\nno arrow here\n ->> B\nA ->> \nC ->> D : y\n");
        // Dropped: no-arrow line, empty-from " ->> B", empty-to "A ->> ". Kept: A→B and C→D.
        assertEquals(2, s.messages().size(), "only the two well-formed messages");
        assertEquals(List.of("A", "B", "C", "D"), s.actors());
    }

    @Test
    void participantAliasAndCapitalNotePreserveRoutingAndDrawBothLabels() {
        String messages = "A ->> B: request\nNote over A,B: retry ->> after a delay\n";
        String dsl = "sequence\nparticipant A as \"Alice Jones\"\nparticipant B\n" + messages;
        Sequence seq = parse(dsl);
        assertEquals(List.of("A", "B"), seq.actors());
        assertEquals("Alice Jones", seq.labelFor("A"));
        assertEquals("B", seq.labelFor("B"));
        assertEquals("A", seq.messages().getFirst().from());
        assertEquals("B", seq.messages().getFirst().to());
        assertEquals("retry ->> after a delay", seq.notes().getFirst().text());

        var result = Sirentide.renderWithDiagnostics(dsl);
        assertTrue(result.diagnostics().detail().isEmpty(), result.diagnostics().toString());
        assertTrue(result.svg().contains("Alice Jones to B"));
        String control = Sirentide.render("sequence\n" + messages);
        assertFalse(result.svg().replaceFirst("(?s)<desc>.*?</desc>", "")
            .equals(control.replaceFirst("(?s)<desc>.*?</desc>", "")),
            "the alias also changes drawn geometry, not just the accessible description");
    }

    @Test
    void aliasArrowsAreLiteralAndAParticipantNamedActorCanSend() {
        Sequence seq = parse("sequence\nparticipant A as \"Left -> right\"\nparticipant -> A: hi\n");
        assertEquals(List.of("A", "participant"), seq.actors());
        assertEquals("Left -> right", seq.labelFor("A"));
        assertEquals("participant", seq.messages().getFirst().from());
    }

    @Test
    void unsupportedNestedFrameDoesNotCloseTheEnclosingAlt() {
        String source = "\n%% title: Nested frame\nsequence\nalt outer\nA ->> B: first\n"
            + "opt optional\nB -->> A: inside\nend\nA ->> B: after\nend\n";
        Sequence seq = parse(source);
        assertEquals(3, seq.messages().size());
        assertEquals(1, seq.blocks().size());
        assertEquals("alt", seq.blocks().getFirst().kind());
        assertEquals(0, seq.blocks().getFirst().fromMsg());
        assertEquals(2, seq.blocks().getFirst().toMsg(),
            "the opt end must not close the alt before the last message");
        var diagnostics = Sirentide.renderWithDiagnostics(source).diagnostics();
        assertEquals(6, diagnostics.line(), "the caveat names the physical opt line");
        assertTrue(diagnostics.detail().contains("unsupported sequence frame opt"));
    }

    @Test
    void participantAliasUsesTheExistingMarkupPolicy() {
        var result = Sirentide.renderWithDiagnostics("sequence\nparticipant A as <br/>\nA ->> B: hi\n");
        assertEquals(com.sirentide.api.Outcome.PARSE_ERROR, result.diagnostics().outcome());
        assertTrue(result.diagnostics().detail().contains("sequence.actor[0]"));
    }

    @Test
    void reportsMalformedSequenceStatementsWithABoundedSample() {
        String source = "sequence\nA ->> B: visible\nparticipant C as\nNote over Missing: hidden\n"
            + "else outside a frame\nend\nA ->>++ B: other\ndestroy Missing\nunknown line\n";
        var losses = DslParser.graphStatementLosses(source);
        assertEquals(7, losses.total());
        assertEquals(List.of(3, 4, 5, 6, 7),
            losses.sample().stream().map(DslParser.DroppedStatement::line).toList());
        var result = Sirentide.renderWithDiagnostics(source);
        assertTrue(result.svg().contains("visible"));
        assertTrue(result.diagnostics().detail().contains("2 more not listed"));
    }

    @Test
    void selfMessageParses() {
        Sequence s = parse("sequence\nAlice ->> Alice : Validate locally\n");
        assertEquals(List.of("Alice"), s.actors(), "a self-message registers the actor once");
        SeqMessage m = s.messages().get(0);
        assertEquals(m.from(), m.to(), "a self-message has from == to");
        assertEquals("Validate locally", m.label());
    }

    @Test
    void emptyBodyIsASequenceNotEmpty() {
        Sequence s = parse("sequence\n");
        assertEquals(0, s.actors().size());
        assertEquals(0, s.messages().size());
    }

    // -- FIX 1: arrow aliases `->` / `-->` ------------------------------------

    @Test
    void bareArrowAliasesAreAcceptedAsCallAndReply() {
        // `->` == `->>` (call), `-->` == `-->>` (reply). Both used to render SILENTLY EMPTY.
        Sequence s = parse("sequence\nA -> B : hi\nA --> B : ok\n");
        assertEquals(2, s.messages().size(), "both alias forms parse to a message");
        assertFalse(s.messages().get(0).reply(), "-> is a call");
        assertEquals("hi", s.messages().get(0).label());
        assertTrue(s.messages().get(1).reply(), "--> is a reply");
        assertEquals("ok", s.messages().get(1).label());
    }

    @Test
    void aliasScanIsLongestFirstSoLongerFormsNeverMisSplit() {
        // `->>` contains `->`; `-->>` contains `-->`/`->>`/`->`. The scan must not mis-split them.
        Sequence s = parse("sequence\nAlice -->> Bob : reply\nBob ->> Alice : call\n");
        assertEquals("Alice", s.messages().get(0).from());
        assertEquals("Bob", s.messages().get(0).to());
        assertTrue(s.messages().get(0).reply(), "-->> stays a reply, not mis-split to ->>");
        assertFalse(s.messages().get(1).reply(), "->> stays a call, not mis-split to ->");
    }

    // -- FIX 4: operator-scan (arrow in the label is inert) -------------------

    @Test
    void arrowInsideTheLabelIsInertOneMessageLabelIntact() {
        // Split at the FIRST " : " first, THEN scan the HEAD — so the `->` inside the post-colon
        // label is never treated as the message arrow (a blind indexOf would mis-split here).
        Sequence s = parse("sequence\nA ->> B : retry -> escalate\n");
        assertEquals(1, s.messages().size(), "exactly ONE message");
        SeqMessage m = s.messages().get(0);
        assertEquals("A", m.from());
        assertEquals("B", m.to());
        assertFalse(m.reply(), "the head arrow ->> is a call");
        assertEquals("retry -> escalate", m.label(), "the label (with its arrow) is intact");
    }

    // -- FIX 2: non-empty malformed body degrades VISIBLY --------------------

    @Test
    void allMalformedBodyDegradesVisiblyNotToInertShell() {
        // Every line malformed → zero actors, but the body was NON-EMPTY: render a visible message,
        // never the inert blank shell (width 0).
        String svg = Sirentide.render("sequence\ngarbage line\nmore garbage\n");
        assertTrue(svg.startsWith("<svg") && svg.endsWith("</svg>"), "well-formed");
        assertTrue(svg.contains("<path"), "the degrade message renders as glyph paths");
        assertFalse(svg.contains("width=\"0\""), "NOT the inert width-0 shell");
    }

    @Test
    void emptyBodyStaysAMinimalBlankCanvasNotADegradeMessage() {
        // A bare `sequence` header (no body) is an intentional empty diagram → no degrade message.
        String svg = Sirentide.render("sequence\n");
        assertFalse(svg.contains("<path"), "no degrade message for an intentionally empty body");
    }

    // -- render ---------------------------------------------------------------

    @Test
    void nActorsRenderNRectsAndNLifelines() {
        String svg = Sirentide.render("sequence\nA ->> B : x\nB ->> C : y\n");
        assertTrue(svg.startsWith("<svg") && svg.endsWith("</svg>"), "well-formed");
        // Head boxes carry the head fill; activation bars (M2) add their own ACT_FILL rects, so count
        // HEAD rects by fill — one per actor (the two calls here also open two activation bars).
        assertEquals(3, count(svg, "fill=\"#dbe4ff\""), "one head box per actor");
        // Lifelines are the ONLY light-stroke lines; 3 actors → 3 lifelines (message lines add more).
        assertEquals(3, count(svg, "stroke=\"#cbd5e1\""), "one lifeline per actor");
        assertFalse(svg.contains("<text"), "labels are glyph paths, never <text>");
    }

    @Test
    void callAndReplyRenderDistinctArrowheads() {
        // A call adds a FILLED-triangle <path>; a reply adds an OPEN V (two extra <line>s, no path).
        String call = Sirentide.render("sequence\nA ->> B\n");
        String reply = Sirentide.render("sequence\nA -->> B\n");
        // Same actors → same 2 head-label glyph paths + 2 lifelines. The call's message is 1 line +
        // 1 arrow path; the reply's is 1 line + 2 V lines + 0 path.
        assertEquals(3, count(call, "<line"), "2 lifelines + 1 call line");
        assertEquals(5, count(reply, "<line"), "2 lifelines + 1 reply line + 2 open-V lines");
        assertEquals(count(call, "<line") + 2, count(reply, "<line"), "the open V is two extra lines");
        assertEquals(count(reply, "<path") + 1, count(call, "<path"), "only the call has a filled head");
    }

    @Test
    void messageLabelAddsGlyphPaths() {
        String labeled = Sirentide.render("sequence\nA ->> B : hello there\n");
        String plain = Sirentide.render("sequence\nA ->> B\n");
        assertTrue(count(labeled, "<path") > count(plain, "<path"), "the message label adds glyph paths");
    }

    @Test
    void selfMessageRendersAHookAndArrowhead() {
        String svg = Sirentide.render("sequence\nAlice ->> Alice : loop\n");
        assertTrue(svg.startsWith("<svg"), "well-formed");
        // One actor head (by head fill); the self-CALL also opens an activation bar (Mermaid semantics
        // — a self `->>` activates the actor), which adds its own ACT_FILL rect, so don't count raw rects.
        assertEquals(1, count(svg, "fill=\"#dbe4ff\""), "one actor head");
        // The self-hook is 3 segments (out, down, back-to-base) + 1 lifeline = 4 call-coloured/light
        // lines; plus the filled-triangle arrowhead path.
        assertTrue(count(svg, "<line") >= 4, "hook segments + lifeline");
        assertTrue(count(svg, "<path") >= 1, "a filled arrowhead + label glyphs");
    }

    @Test
    void aliasFormsRenderDistinctArrowheadsLikeTheirDoubleForms() {
        // `->` renders a call (filled-triangle <path>); `-->` a reply (open-V, two extra <line>s, no
        // extra path) — the same heads that `->>` / `-->>` produce. Both label-free so the ONLY delta
        // is the arrowhead geometry (matching callAndReplyRenderDistinctArrowheads for the alias forms).
        String call = Sirentide.render("sequence\nA -> B\n");
        String reply = Sirentide.render("sequence\nA --> B\n");
        assertEquals(count(call, "<line") + 2, count(reply, "<line"), "the open V is two extra lines");
        assertEquals(count(reply, "<path") + 1, count(call, "<path"), "only the call has a filled head");
    }

    @Test
    void renderIsDeterministic() {
        String dsl = "sequence\nA ->> B : go\nB -->> A : ok\nA ->> A : self\n";
        assertEquals(Sirentide.render(dsl), Sirentide.render(dsl));
    }

    // -- geometry -------------------------------------------------------------

    private static double svgWidth(String svg) {
        Matcher w = Pattern.compile("<svg[^>]*\\swidth=\"([0-9.]+)\"").matcher(svg);
        assertTrue(w.find(), "svg root has a width");
        return Double.parseDouble(w.group(1));
    }

    private static double svgHeight(String svg) {
        Matcher h = Pattern.compile("<svg[^>]*\\sheight=\"([0-9.]+)\"").matcher(svg);
        assertTrue(h.find(), "svg root has a height");
        return Double.parseDouble(h.group(1));
    }

    @Test
    void moreMessagesGrowTheCanvasTaller() {
        double one = svgHeight(Sirentide.render("sequence\nA ->> B : x\n"));
        double three = svgHeight(Sirentide.render("sequence\nA ->> B : x\nB ->> A : y\nA ->> B : z\n"));
        assertTrue(three > one, "3 messages are taller than 1: " + three + " vs " + one);
    }

    @Test
    void everyEmittedXStaysInsideTheCanvasWidth() {
        // A long label (must ellipsize + clamp) plus a trailing-actor SELF-message (must widen the
        // canvas) — the geometry-escape class. Scan every emitted x (line x1/x2, rect x/x+width,
        // and the x of each coordinate PAIR in a path d) and assert it lands in [0, width].
        String svg = Sirentide.render(
            "sequence\nAlice ->> Bob : A very very long message label that would overrun the canvas edge\n"
                + "Bob ->> Bob : self loop with its own long trailing label to force a widen\n");
        double w = svgWidth(svg);
        // <line> x1/x2
        Matcher line = Pattern.compile("<line x1=\"([\\-0-9.]+)\" y1=\"[\\-0-9.]+\" x2=\"([\\-0-9.]+)\"")
            .matcher(svg);
        while (line.find()) {
            assertInRange(Double.parseDouble(line.group(1)), w, "line x1");
            assertInRange(Double.parseDouble(line.group(2)), w, "line x2");
        }
        // <rect> x and x+width
        Matcher rect = Pattern.compile("<rect x=\"([\\-0-9.]+)\" y=\"[\\-0-9.]+\" width=\"([\\-0-9.]+)\"")
            .matcher(svg);
        while (rect.find()) {
            double x = Double.parseDouble(rect.group(1));
            assertInRange(x, w, "rect x");
            assertInRange(x + Double.parseDouble(rect.group(2)), w, "rect x+width");
        }
        // <path d="..."> — every command in this layout takes coordinate PAIRS, so the numbers come
        // in (x, y) order: even-indexed numeric tokens are x's.
        Matcher path = Pattern.compile("<path d=\"([^\"]*)\"").matcher(svg);
        Pattern num = Pattern.compile("-?[0-9]+(?:\\.[0-9]+)?");
        while (path.find()) {
            Matcher nums = num.matcher(path.group(1));
            int idx = 0;
            while (nums.find()) {
                if (idx % 2 == 0) {
                    assertInRange(Double.parseDouble(nums.group()), w, "path x");
                }
                idx++;
            }
        }
    }

    private static void assertInRange(double x, double width, String what) {
        assertTrue(x >= 0 && x <= width, what + " " + x + " escapes canvas width " + width);
    }

    // -- M2: activation bars ---------------------------------------------------

    private static final String ACT_FILL = "#c7d2fe";     // the subtle activation-bar fill
    private static final String CALL_STROKE = "#64748b";  // a call `->>` message line
    private static final String REPLY_STROKE = "#94a3b8"; // a reply `-->>` message line
    private static final String LIFELINE = "#cbd5e1";     // a lifeline vertical
    private static final double ACT_OFFSET = 4;           // the nesting x-step

    /// Every activation-bar rect as `{x, y, width, height}` — the ONLY rects filled ACT_FILL (head
    /// boxes use the head fill), so the fill cleanly discriminates them from the actor heads.
    private static List<double[]> activationRects(String svg) {
        Matcher m = Pattern.compile("<rect x=\"([\\-0-9.]+)\" y=\"([\\-0-9.]+)\" width=\"([\\-0-9.]+)\""
            + " height=\"([\\-0-9.]+)\" fill=\"" + ACT_FILL + "\"").matcher(svg);
        List<double[]> out = new java.util.ArrayList<>();
        while (m.find()) {
            out.add(new double[] {Double.parseDouble(m.group(1)), Double.parseDouble(m.group(2)),
                Double.parseDouble(m.group(3)), Double.parseDouble(m.group(4))});
        }
        return out;
    }

    /// The y of the first HORIZONTAL line (y1 == y2) drawn with `stroke` — the message line for a
    /// call/reply (an open-V reply also emits two non-horizontal lines with the reply stroke, which
    /// this skips). Used to pin an activation bar's span to the actual call/reply y's, not to
    /// brittle layout constants.
    private static double horizontalLineY(String svg, String stroke) {
        Matcher m = Pattern.compile("<line x1=\"[\\-0-9.]+\" y1=\"([\\-0-9.]+)\" x2=\"[\\-0-9.]+\""
            + " y2=\"([\\-0-9.]+)\" stroke=\"" + stroke + "\"").matcher(svg);
        while (m.find()) {
            double y1 = Double.parseDouble(m.group(1));
            double y2 = Double.parseDouble(m.group(2));
            if (y1 == y2) {
                return y1;
            }
        }
        throw new AssertionError("no horizontal line with stroke " + stroke);
    }

    /// The rightmost lifeline x (a VERTICAL line, x1 == x2, LIFELINE stroke) — the callee's lifeline
    /// in a two-actor A→B diagram (B is declared second → laid out to the right).
    private static double rightmostLifelineX(String svg) {
        Matcher m = Pattern.compile("<line x1=\"([\\-0-9.]+)\" y1=\"([\\-0-9.]+)\" x2=\"([\\-0-9.]+)\""
            + " y2=\"([\\-0-9.]+)\" stroke=\"" + LIFELINE + "\"").matcher(svg);
        double max = Double.NEGATIVE_INFINITY;
        while (m.find()) {
            double x1 = Double.parseDouble(m.group(1));
            double x2 = Double.parseDouble(m.group(3));
            if (x1 == x2) {
                max = Math.max(max, x1);
            }
        }
        assertTrue(Double.isFinite(max), "at least one lifeline");
        return max;
    }

    @Test
    void aCallReplyPairProducesOneActivationBarOnTheCalleeSpanningCallToReply() {
        // A CALL `->>` activates its callee (B); the matching REPLY `-->>` from B deactivates it. So
        // exactly ONE activation bar, on B's lifeline, spanning the call y down to the reply y.
        String svg = Sirentide.render("sequence\nA ->> B : go\nB -->> A : ok\n");
        List<double[]> bars = activationRects(svg);
        assertEquals(1, bars.size(), "one call/reply pair → exactly one activation bar");
        double[] bar = bars.get(0);
        double callY = horizontalLineY(svg, CALL_STROKE);
        double replyY = horizontalLineY(svg, REPLY_STROKE);
        assertEquals(callY, bar[1], 1e-6, "the bar starts at the call's y");
        assertEquals(replyY, bar[1] + bar[3], 1e-6, "the bar ends at the reply's y");
        assertTrue(bar[3] > 0, "positive height");
        // Centred on the callee's (B's, rightmost) lifeline.
        double center = bar[0] + bar[2] / 2;
        assertEquals(rightmostLifelineX(svg), center, 1e-6, "the bar sits on the callee's lifeline");
    }

    @Test
    void nestedActivationsStackWithAnXOffset() {
        // Two concurrent calls to B (before either reply) open TWO activations on B; each deactivates
        // in LIFO order. The two bars stack with an ACT_OFFSET x-step so the overlap stays visible.
        String svg = Sirentide.render("sequence\nA ->> B : c1\nA ->> B : c2\n"
            + "B -->> A : r2\nB -->> A : r1\n");
        List<double[]> bars = activationRects(svg);
        assertEquals(2, bars.size(), "two concurrent activations → two stacked bars");
        double x0 = bars.get(0)[0];
        double x1 = bars.get(1)[0];
        assertEquals(ACT_OFFSET, Math.abs(x0 - x1), 1e-6, "the nested bar steps ACT_OFFSET to the right");
        // The inner (2nd) activation opens later and closes earlier → its bar is shorter and sits
        // strictly inside the outer's y-span (LIFO nesting).
        double[] outer = bars.get(0)[3] >= bars.get(1)[3] ? bars.get(0) : bars.get(1);
        double[] inner = bars.get(0)[3] >= bars.get(1)[3] ? bars.get(1) : bars.get(0);
        assertTrue(inner[1] > outer[1], "the inner activation opens after the outer");
        assertTrue(inner[1] + inner[3] < outer[1] + outer[3], "the inner closes before the outer");
    }

    @Test
    void anUnbalancedCallEndsAsAStubBelowItsOwnRowWithoutThrowing() {
        // A call with NO matching reply still renders cleanly (malformed→inert, never throw), and
        // its bar no longer runs to the diagram bottom (plan bdd2b2a8): B never appears again, so
        // the bar is a short stub (10: the frame bottom pad minus 2) below the call row, above the
        // lifeline's bottom.
        String svg = Sirentide.render("sequence\nA ->> B : go\n");
        assertTrue(svg.startsWith("<svg") && svg.endsWith("</svg>"), "well-formed, no throw");
        List<double[]> bars = activationRects(svg);
        assertEquals(1, bars.size(), "the unbalanced call still draws its bar");
        double[] bar = bars.get(0);
        // The lifeline's bottom y (y2 of a vertical LIFELINE line) is the diagram content bottom.
        Matcher m = Pattern.compile("<line x1=\"([\\-0-9.]+)\" y1=\"[\\-0-9.]+\" x2=\"([\\-0-9.]+)\""
            + " y2=\"([\\-0-9.]+)\" stroke=\"" + LIFELINE + "\"").matcher(svg);
        assertTrue(m.find(), "a lifeline exists");
        double lifelineBottom = Double.parseDouble(m.group(3));
        double callY = horizontalLineY(svg, CALL_STROKE);
        assertEquals(callY, bar[1], 1e-6, "the bar starts at the call's y");
        assertEquals(callY + 10, bar[1] + bar[3], 1e-6, "the unbalanced bar ends as a stub below its row");
        assertTrue(bar[1] + bar[3] < lifelineBottom, "the unbalanced bar no longer closes at the diagram bottom");
    }

    @Test
    void activationSigilAfterArrowIsConsumedNeverAWrongActor() {
        // REGRESSION (playground silent-mint finding, plan 66572bcd slice 1): mermaid activation
        // syntax `A ->>+ B` swallowed the `+` into the actor name and minted a WRONG actor
        // literally named "+ B". Here the sigils agree with the implicit bars, so they preserve the
        // actors, the messages and the emitted SVG.
        Sequence s = parse("sequence\nFixpoint ->>+ Metastore : recall query\n"
            + "Metastore -->>- Fixpoint : hits\n");
        assertEquals(List.of("Fixpoint", "Metastore"), s.actors(),
            "no '+ Metastore' / '- Fixpoint' phantom actors");
        assertEquals(2, s.messages().size());
        assertEquals("Metastore", s.messages().get(0).to());
        assertEquals("Fixpoint", s.messages().get(1).to());
        // The attached (no-space) form parses the same way.
        Sequence tight = parse("sequence\nA ->>+B : q\nB -->>-A : r\n");
        assertEquals(List.of("A", "B"), tight.actors(), "tight sigil form");
        assertEquals("B", tight.messages().get(0).to());
        assertEquals("A", tight.messages().get(1).to());
        String explicit = "sequence\nA ->>+B : q\nB -->>-A : r\n";
        String implicit = "sequence\nA ->> B : q\nB -->> A : r\n";
        assertEquals(0, DslParser.graphStatementLosses(explicit).total());
        assertEquals(Sirentide.render(implicit), Sirentide.render(explicit));
    }

    @Test
    void disagreeingActivationOperationsReportOnlyTheAffectedMessages() {
        String source = "sequence\nA ->>-B : call cannot close\n"
            + "B -->>-A : closes B\nB -->>-A : no open call\nB -->>+A : reply cannot open\n";
        var loss = DslParser.graphStatementLosses(source);
        assertEquals(3, loss.total());
        assertTrue(loss.sample().stream().allMatch(issue ->
            issue.reason().equals("explicit sequence activation disagrees with implicit bars")));
        assertEquals(List.of(2, 4, 5), loss.sample().stream()
            .map(DslParser.DroppedStatement::line).toList());
    }

    @Test
    void malformedRepeatedActivationSigilDropsNeverMintsPhantom() {
        // REGRESSION (Lattice 7141 finding 3): a well-formed activation carries exactly ONE sigil.
        // Stripping only the first left `->>++C` minting an actor named "+C". A repeated (`++`/`--`)
        // or no-target sigil is malformed activation grammar → the whole message drops, and only
        // the good line survives.
        Sequence s = parse("sequence\nA ->>+ : no target\nB ->>++C : malformed\n"
            + "E -->>--F : also malformed\nD ->> G : good\n");
        assertEquals(List.of("D", "G"), s.actors(),
            "no '+C' / '-F' phantom actors, no empty-target actor — only the good line's actors");
        assertEquals(1, s.messages().size(), "only D ->> G survives");
        assertEquals("D", s.messages().get(0).from());
        assertEquals("G", s.messages().get(0).to());
    }

    // -- math message-label width cap (fe8c5bbc #3, Fix sirentide/256) ---------
    // A $…$ label skips mid-run ellipsize (a formula can't be cut), so the plain cap left the MATH
    // path uncapped — a wide composite rendered span-independent thousands of px. Now an over-wide
    // math label degrades WHOLE to its raw source ellipsized to the cap. The mutation-surviving tell:
    // DOUBLING the formula length changes NOTHING (the cap makes the render length-independent); an
    // uncapped composite would scale with the term count. These are headless (no BrewShot needed).

    private static final MathFragmentRenderer MATH = new LatteXMathFragmentRenderer();

    /// The drawn GEOMETRY only — the a11y {@code <title>}/{@code <desc>} faithfully echo the full
    /// message text (that is screen-reader content, not a visual run), so strip them; the width cap
    /// is about the drawn label, which this isolates.
    private static String visualOnly(String svg) {
        return svg.replaceAll("(?s)<title>.*?</title>", "").replaceAll("(?s)<desc>.*?</desc>", "");
    }

    @Test
    void aWideMathMessageLabelIsCappedIndependentOfFormulaLength() {
        String svg400 = Sirentide.render("sequence\nAlice ->> Bob : $" + "a+".repeat(200) + "b$", MATH);
        String svg800 = Sirentide.render("sequence\nAlice ->> Bob : $" + "a+".repeat(400) + "b$", MATH);
        assertEquals(visualOnly(svg800), visualOnly(svg400),
            "an over-wide math message label is capped — doubling the formula doesn't grow the DRAWN render");
        // And the capped render is bounded near a capped PLAIN label, not a full composite run.
        String plain = Sirentide.render("sequence\nAlice ->> Bob : " + "x".repeat(400), MATH);
        assertTrue(visualOnly(svg400).length() < visualOnly(plain).length() * 2,
            "capped math label ~ a capped plain label, not formula-proportional; got "
                + visualOnly(svg400).length() + " vs plain " + visualOnly(plain).length());
    }

    @Test
    void aWideMathSelfMessageLabelIsAlsoCapped() {
        // The second hole Fix flagged: emitSelfMessage's math path AND selfLabelWidth (which drives
        // the canvas) were both uncapped, so a wide self-message math label blew the canvas at layout.
        String svg400 = Sirentide.render("sequence\nAlice ->> Alice : $" + "a+".repeat(200) + "b$", MATH);
        String svg800 = Sirentide.render("sequence\nAlice ->> Alice : $" + "a+".repeat(400) + "b$", MATH);
        assertEquals(visualOnly(svg800), visualOnly(svg400),
            "the self-message math path (emit + canvas-sizing) is capped too — length-independent");
        // The canvas width itself is bounded (the selfLabelWidth hole would have blown it).
        assertEquals(svgWidthAttr(svg400), svgWidthAttr(svg800), 0.001,
            "the canvas width does not grow with the formula length");
    }

    private static double svgWidthAttr(String svg) {
        int i = svg.indexOf("width=\"") + 7;
        return Double.parseDouble(svg.substring(i, svg.indexOf('"', i)));
    }

    @Test
    void aNormalMathMessageLabelStillRendersInCap() {
        // Guard the common case: an in-cap formula ($O(n)$) renders as math (not degraded) and bakes
        // a valid, bounded SVG — the cap only bites the pathological wide composite.
        String svg = Sirentide.render("sequence\nAlice ->> Bob : $O(n)$", MATH);
        assertTrue(svg.startsWith("<svg"), "well-formed");
        assertFalse(svg.contains("width=\"0\""), "not the inert shell");
    }
}
