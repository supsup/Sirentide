package com.sirentide.parse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sirentide.api.Outcome;
import com.sirentide.api.RenderResult;
import com.sirentide.api.Sirentide;
import com.sirentide.ir.Diagram;
import com.sirentide.ir.FlowEdge;
import com.sirentide.ir.FlowNode;
import com.sirentide.ir.Flowchart;
import java.util.List;
import org.junit.jupiter.api.Test;

/// Plan 233e942e: three non-Mermaid flowchart lines each minted ONE drawn node whose id was the
/// entire source line, at outcome=OK, with no caveat:
///
///     status A danger   ->  node [status A danger]
///     A <               ->  node [A <]
///     + B               ->  node [+ B]
///
/// The ruled fix is the drop-and-name convention {@link UnknownDirectiveShapeTest} pins for the
/// directive shape: the line is DROPPED (no node) and NAMED on the existing OK-with-caveats
/// surface (`droppedStatementCaveat`), and the rest of the diagram still renders. Each form is a
/// NAMED control, one family per test, never asserted as a group: a combined case would leave the
/// other families unproven.
///
/// THE OBSERVABLES ARE THE NODE ID LIST AND THE CAVEAT, NOT A COUNT. A count cannot tell a dropped
/// phantom from a mis-named one (`OperatorResidueNoPhantomTest` states why). The id list is read
/// off the RENDERING parse ({@link DslParser#parse}, no census sink); the caveat is read off the
/// census parse and the API verdict. Both parses ride the same loop, so both are asserted.
class NonMermaidBareLineCaveatTest {

    /// Line 1 is the header and line 2 the valid edge, so the form under test is PHYSICAL line 3.
    private static final String VALID = "flowchart TD\n    A[One] --> B[Two]\n";

    // ---- one named control per family --------------------------------------------------------

    @Test
    void statusKeywordLine_isDroppedAndNamed() {
        // Guards the STATUS-KEYWORD arm of DslParser.unreadBareLineReason. Before the fix the ids
        // read [A, B, status A danger]. The supported spelling is `class A status-danger`.
        assertDroppedAndNamed("status A danger", DslParser.REASON_STATUS_LINE);
    }

    @Test
    void trailingOperator_isDroppedAndNamed() {
        // Guards the TRAILING `<` arm. Before the fix the ids read [A, B, A <] — the same phantom
        // name the bidirectional guard killed for `A <--> B`, arriving with no arrow at all.
        assertDroppedAndNamed("A <", DslParser.REASON_TRAILING_LT);
    }

    @Test
    void leadingOperator_isDroppedAndNamed() {
        // Guards the LEADING `+` arm. Before the fix the ids read [A, B, + B].
        assertDroppedAndNamed("+ B", DslParser.REASON_LEADING_PLUS);
    }

    // ---- the whitespace the forms are split on ---------------------------------------------

    @Test
    void aTabBetweenTokensDoesNotRestoreTheMint() {
        // The forms are matched on Character.isWhitespace runs, not on a space. A tab once
        // restored the `A <` phantom through the bidirectional guard (Lattice 7141 finding 2);
        // this pins that the same spelling cannot reopen it here. One spelling per family, each
        // checked on its own.
        assertDroppedAndNamed("status\tA\tdanger", DslParser.REASON_STATUS_LINE);
        assertDroppedAndNamed("A\t<", DslParser.REASON_TRAILING_LT);
        assertDroppedAndNamed("+\tB", DslParser.REASON_LEADING_PLUS);
    }

    // ---- the controls on the other axis: legal lines stay nodes and say nothing ---------------

    @Test
    void legalNearMissesBesideTheFormsAreUntouchedAndOnlyTheFormsAreNamed() {
        // Each near miss shares a feature with one form and is a LEGAL multi-word bare node here
        // (UnknownDirectiveShapeTest control 1). Each one kills an over-wide mutant of one arm:
        //   status report        two tokens, not the three-token status form
        //   status page updated  three tokens, third is not a status word
        //   Build looks ok       ends in a status word, but does not start with `status`
        //   x < y                a lone `<` that is not the LAST token (LabelMarkup keeps this legal)
        //   Tax + fees           a lone `+` that is not the FIRST token
        //   C++ build            a `+` glued into a token, not a lone one
        // and the three forms sit between them, so a revert of the fix fails this test too.
        String dsl = VALID
            + "    status A danger\n"         // line 3: dropped
            + "    status report\n"           // line 4
            + "    status page updated\n"     // line 5
            + "    A <\n"                     // line 6: dropped
            + "    Build looks ok\n"          // line 7
            + "    x < y\n"                   // line 8
            + "    + B\n"                     // line 9: dropped
            + "    Tax + fees\n"              // line 10
            + "    C++ build\n";              // line 11
        Flowchart fc = parseFlowchart(dsl);
        assertEquals(List.of("A", "B", "status report", "status page updated", "Build looks ok",
                "x < y", "Tax + fees", "C++ build"),
            ids(fc), "every legal near miss is still a node; no form minted one");
        assertEquals(List.of("A->B"), edges(fc), "the valid edge is untouched");

        DslParser.FlowchartBodyCensus census = DslParser.flowchartBodyCensus(dsl);
        assertEquals(List.of(
                new DslParser.DroppedStatement(3, "status A danger", DslParser.REASON_STATUS_LINE, false),
                new DslParser.DroppedStatement(6, "A <", DslParser.REASON_TRAILING_LT, false),
                new DslParser.DroppedStatement(9, "+ B", DslParser.REASON_LEADING_PLUS, false)),
            census.dropped(), "exactly the three forms are named, and no near miss is");
        assertEquals(3, census.droppedTotal());
        assertEquals(0, census.alterations().total(), "and no near miss is reported as altered");

        RenderResult r = Sirentide.renderWithDiagnostics(dsl);
        assertEquals(Outcome.OK, r.diagnostics().outcome());
        assertTrue(r.diagnostics().detail().contains(
                "dropped statement(s): 3; line 3: status A danger; line 6: A <; line 9: + B"),
            "the caveat lists the three forms and nothing else: " + r.diagnostics().detail());
    }

    @Test
    void aBodyOfOnlyLegalNearMissesCarriesNoCaveat() {
        // THE CONTROL for a caveat that fires on every bare line. It passes on the base too, by
        // design: it guards over-triggering, the family tests guard under-triggering.
        String dsl = VALID
            + "    status\n"
            + "    status report\n"
            + "    status page updated\n"
            + "    Build looks ok\n"
            + "    x < y\n"
            + "    Tax + fees\n"
            + "    C++ build\n";
        Flowchart fc = parseFlowchart(dsl);
        assertEquals(List.of("A", "B", "status", "status report", "status page updated",
                "Build looks ok", "x < y", "Tax + fees", "C++ build"), ids(fc));
        assertEquals(0, DslParser.flowchartBodyCensus(dsl).droppedTotal());
        RenderResult r = Sirentide.renderWithDiagnostics(dsl);
        assertEquals(Outcome.OK, r.diagnostics().outcome());
        assertTrue(r.diagnostics().detail().isEmpty(),
            "a clean body carries no caveat: " + r.diagnostics().detail());
        assertFalse(r.diagnostics().message().contains("dropped"),
            "and its message claims no loss: " + r.diagnostics().message());
    }

    // ---- the edges of each arm: one assertion per boundary -----------------------------------

    @Test
    void aSingleTokenIsANodeEvenWhenItIsTheOperator() {
        // The `tokens.size() < 2` guard. Without it a lone `+` or `<` matches its own arm.
        assertStaysANode("+");
        assertStaysANode("<");
    }

    @Test
    void anOperatorGluedToANameIsNotALoneOperator() {
        // equals, not startsWith / endsWith. Two tokens each: a single glued token (`+B`) returns at
        // the size guard, so on its own it cannot tell the two apart.
        assertStaysANode("+B side");
        assertStaysANode("side A<");
        assertStaysANode("+B");
        assertStaysANode("A<");
    }

    @Test
    void theStatusFormIsExactInCaseCountAndWord() {
        assertStaysANode("Status A danger");        // the keyword is case-sensitive
        assertStaysANode("status A Danger");        // and so is the status word
        assertStaysANode("status A danger zone");   // exactly three tokens, not three or more
        assertStaysANode("status A critical");      // only the four built-in status words
    }

    @Test
    void theOtherLoneOperatorsAreStillDrawn() {
        // The release note's "Not covered" list, and each covered operator at its uncovered end.
        assertStaysANode("A >");
        assertStaysANode("> B");
        assertStaysANode("A -");
        assertStaysANode("- B");
        assertStaysANode("< B");
        assertStaysANode("A +");
    }

    @Test
    void aNodeWithItsOwnLabelIsNotABareLine() {
        // `+ A[Start]` mints id `+ A` labelled `Start`, as it did before plan 233e942e: the reason
        // "a node named after the whole line" would be false for it.
        assertStaysANode("+ A[Start]", "+ A", "Start");
        // The escape the release note gives for a name that is exactly one of the forms.
        assertStaysANode("n1[status is ok]", "n1", "status is ok");
        assertStaysANode("n2[+ Add item]", "n2", "+ Add item");
        assertStaysANode("n3[Is count <]", "n3", "Is count <");
    }

    @Test
    void aNodeNameThatIsExactlyAFormIsDroppedAndNamed() {
        // The release note's three examples of the cost: legal-looking names, dropped, never silently.
        assertDroppedAndNamed("status is ok", DslParser.REASON_STATUS_LINE);
        assertDroppedAndNamed("+ Add item", DslParser.REASON_LEADING_PLUS);
        assertDroppedAndNamed("Is count <", DslParser.REASON_TRAILING_LT);
    }

    @Test
    void theSameSpellingsInsideAnEdgeLineAreStillDrawn() {
        // Not covered, and said so in the release note: the check is on arrowless lines only.
        assertEdgeLineUntouched("+ A --> B", "+ A->B");
        assertEdgeLineUntouched("A --> B <", "A->B <");
    }

    // ---- helpers -----------------------------------------------------------------------------

    /// A bare line that must still mint exactly one node named by the whole line, with no caveat.
    private static void assertStaysANode(String line) {
        assertStaysANode(line, line, null);
    }

    private static void assertStaysANode(String line, String id, String label) {
        String dsl = VALID + "    " + line + "\n";
        Flowchart fc = parseFlowchart(dsl);
        assertEquals(List.of("A", "B", id), ids(fc), "[" + line + "] is still a node");
        if (label != null) {
            assertEquals(label, fc.nodes().getLast().label(), "[" + line + "] keeps its own label");
        }
        assertNoCaveat(line, dsl);
    }

    private static void assertEdgeLineUntouched(String line, String edge) {
        String dsl = "flowchart TD\n    " + line + "\n";
        assertEquals(List.of(edge), edges(parseFlowchart(dsl)), "[" + line + "] is still an edge");
        assertNoCaveat(line, dsl);
    }

    private static void assertNoCaveat(String line, String dsl) {
        assertEquals(0, DslParser.flowchartBodyCensus(dsl).droppedTotal(), "[" + line + "] nothing dropped");
        RenderResult r = Sirentide.renderWithDiagnostics(dsl);
        assertEquals(Outcome.OK, r.diagnostics().outcome(), "[" + line + "]");
        assertTrue(r.diagnostics().detail().isEmpty(),
            "[" + line + "] carries no caveat: " + r.diagnostics().detail());
    }

    /// One form on physical line 3, beside a valid edge on line 2.
    private static void assertDroppedAndNamed(String form, String reason) {
        String dsl = VALID + "    " + form + "\n";
        String shown = form.replace("\t", "\\t");

        // The RENDERING parse: no node for the form, and the valid line's nodes and edge intact.
        Flowchart fc = parseFlowchart(dsl);
        assertEquals(List.of("A", "B"), ids(fc),
            "[" + shown + "] must not mint a node, and A and B must still render");
        assertEquals(List.of("A->B"), edges(fc), "[" + shown + "] the valid edge is untouched");

        // The CENSUS parse: the drop is recorded once, on the right line, with this family's reason.
        DslParser.FlowchartBodyCensus census = DslParser.flowchartBodyCensus(dsl);
        assertEquals(1, census.droppedTotal(), "[" + shown + "] " + census);
        assertEquals(new DslParser.DroppedStatement(3, form, reason, false), census.dropped().getFirst(),
            "[" + shown + "] the drop names the line and this family's reason");

        // The API verdict: OK with a caveat naming the line and why, on real content.
        RenderResult r = Sirentide.renderWithDiagnostics(dsl);
        assertEquals(Outcome.OK, r.diagnostics().outcome(),
            "[" + shown + "] line-scoped: the diagram still rendered");
        assertTrue(r.diagnostics().message().startsWith("Rendered successfully."),
            "[" + shown + "] the caveat is appended to the verdict, never substituted: "
                + r.diagnostics().message());
        assertTrue(r.diagnostics().message().contains("line 3 uses " + reason + "."),
            "[" + shown + "] the message says which line and why: " + r.diagnostics().message());
        assertEquals(3, r.diagnostics().line(), "[" + shown + "] and points at the physical line");
        assertTrue(r.diagnostics().detail().contains("dropped statement(s): 1; line 3: " + form),
            "[" + shown + "] the detail echoes the dropped text: " + r.diagnostics().detail());
        assertTrue(String.valueOf(r.svg()).contains("<path"),
            "[" + shown + "] and the SVG is real content, never the inert shell");
    }

    private static Flowchart parseFlowchart(String dsl) {
        Diagram d = DslParser.parse(dsl);
        assertTrue(d instanceof Flowchart, "expected a Flowchart, got " + d.getClass().getSimpleName());
        return (Flowchart) d;
    }

    private static List<String> ids(Flowchart fc) {
        return fc.nodes().stream().map(FlowNode::id).toList();
    }

    private static List<String> edges(Flowchart fc) {
        return fc.edges().stream().map(NonMermaidBareLineCaveatTest::edge).toList();
    }

    private static String edge(FlowEdge e) {
        return e.from() + "->" + e.to();
    }
}
