package com.sirentide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sirentide.api.Sirentide;
import com.sirentide.font.EmittedText;
import com.sirentide.ir.StateDiagram;
import com.sirentide.layout.StateDiagramLayout;
import com.sirentide.parse.DslParser;
import org.junit.jupiter.api.Test;

/// State-diagram no-space colon labels — the sirentide/35 regression (the same
/// class Lattice caught for sequence at /33, which did not propagate to the new
/// state type). Pinned via the shared {@link com.sirentide.parse.DslParser}
/// peelLabel helper. The three spacing forms MEAN the same diagram, so they must
/// render byte-identically; the broken code split only on " : ", turning the
/// no-space forms into a phantom state named "B: go" with the label lost.
class StateColonLabelTest {

    @Test
    void allColonSpacingsAreTheSameDiagram() {
        String spaced   = Sirentide.render("state\nA --> B : go\nB --> [*]\n");
        String noBefore = Sirentide.render("state\nA --> B: go\nB --> [*]\n");
        String noAfter  = Sirentide.render("state\nA --> B :go\nB --> [*]\n");
        // the spaced form always worked; the others must now match it exactly
        assertEquals(spaced, noBefore, "'B: go' must render identically to 'B : go'");
        assertEquals(spaced, noAfter,  "'B :go' must render identically to 'B : go'");
        // and it's a real diagram (two state boxes), not the inert shell. State boxes are now
        // rounded-rect <path>s (H/V sides + Q corners); the H/V commands are emitted ONLY by that box,
        // so a path carrying " H " is exactly one state box (glyph/arrowhead paths use only M/L/Q/A/Z).
        assertFalse(spaced.contains("width=\"120\""), "must not be the blank degrade shell");
        assertEquals(2, stateBoxes(spaced), "two state boxes: A and B");
    }

    /// Count rounded-rect state boxes: each is a single <path> whose data carries a horizontal-lineto
    /// (" H "), a command only the state box emits (never a glyph or arrowhead path).
    private static int stateBoxes(String svg) {
        int n = 0;
        for (int i = svg.indexOf("<path"); i >= 0; i = svg.indexOf("<path", i + 1)) {
            int end = svg.indexOf("/>", i);
            if (end > 0 && svg.substring(i, end).contains(" H ")) {
                n++;
            }
        }
        return n;
    }

    @Test
    void quotedAliasNamesTheSameStateAsItsTransitionId() {
        String dsl = "state\nA --> Z: go\nstate \"Ready {now}\" as Z\n";
        StateDiagram state = (StateDiagram) DslParser.parse(dsl);
        assertEquals(2, state.graph().nodes().size());
        assertEquals("Z", state.graph().edges().getFirst().to());
        var alias = state.graph().nodes().get(1);
        assertEquals("Z", alias.id());
        assertEquals("Ready {now}", alias.label());
        var rendered = Sirentide.renderWithDiagnostics(dsl);
        assertEquals(2, stateBoxes(rendered.svg()));
        assertTrue(rendered.diagnostics().detail().isEmpty(), rendered.diagnostics().toString());
    }

    @Test
    void legacyBareColonStillRenamesItsState() {
        String dsl = "state\nOpen --> Closed: done\nOpen: the open state\n";
        StateDiagram state = (StateDiagram) DslParser.parse(dsl);
        assertEquals(2, state.graph().nodes().size());
        assertEquals("Open", state.graph().nodes().getFirst().id());
        assertEquals("the open state", state.graph().nodes().getFirst().label());
        assertTrue(Sirentide.renderWithDiagnostics(dsl).diagnostics().detail().isEmpty());
    }

    @Test
    void explicitDescriptionRendersOnASeparateRowInTheOriginalState() {
        String original = "state\nOpen --> Closed: done\n";
        String dsl = original + "state Open : ready for work\n";
        StateDiagram state = (StateDiagram) DslParser.parse(dsl);
        assertEquals("Open", state.graph().nodes().getFirst().label());
        assertEquals("ready for work", state.graph().nodes().getFirst().description());
        assertEquals("Open", state.graph().edges().getFirst().from());
        var rendered = Sirentide.renderWithDiagnostics(dsl);
        assertEquals(2, stateBoxes(rendered.svg()));
        assertTrue(rendered.svg().contains("data-sirentide-id=\"Open\""));
        assertTrue(Sirentide.render(original).contains("data-sirentide-id=\"Open\""));
        assertTrue(rendered.diagnostics().detail().isEmpty(), rendered.diagnostics().toString());

        EmittedText.arm();
        try {
            StateDiagramLayout.layout(state);
            assertTrue(EmittedText.collected().contains("Open\nready for work\n"),
                "the actual glyph stream carries both rows in order");
        } finally {
            EmittedText.disarm();
        }
        var originalNodes = SvgTestInk.nodes(Sirentide.render(original));
        var describedNodes = SvgTestInk.nodes(rendered.svg());
        assertEquals(originalNodes.getFirst().ink().size() + 1, describedNodes.getFirst().ink().size());
        assertEquals(2, describedNodes.size());
    }

    @Test
    void conflictingDescriptionsAndUnsupportedMarkupHaveNamedDiagnostics() {
        String dsl = "state\nOpen --> Closed\nstate Open : first\nstate Open : second\n";
        var conflict = Sirentide.renderWithDiagnostics(dsl);
        assertEquals(4, conflict.diagnostics().line());
        assertTrue(conflict.diagnostics().detail().contains("conflicting state descriptions"));
        var markup = Sirentide.renderWithDiagnostics("state\nstate Open : $<br/>$\n", (text, size) -> {
            throw new AssertionError("state descriptions are plain glyphs");
        });
        assertTrue(markup.diagnostics().detail().contains("node-description:Open"));
    }

    @Test
    void diagnosticsReportActualClippingOnEdgesAndTransitions() {
        String label = "Wide ".repeat(34).strip();
        String flowchart = "flowchart TD\nA -->|" + label + "| B\n";
        String transition = "state\nA --> B: " + label + "\n";
        var fromFlowchart = Sirentide.renderWithDiagnostics(flowchart);
        var fromState = Sirentide.renderWithDiagnostics(transition);
        assertTrue(fromFlowchart.diagnostics().detail().contains("edge or transition label"));
        assertTrue(fromState.diagnostics().detail().contains("edge or transition label"));
        assertEquals(Sirentide.render(transition), fromState.svg(), "the caveat is a side channel");
        assertTrue(Sirentide.renderWithDiagnostics("state\nA --> B: short\n")
            .diagnostics().detail().isEmpty());
    }

    @Test
    void accessibilityDirectivesKeepTheirColonAndNeverRegisterStates() {
        String control = "state\nOpen --> Closed: accTitle: go\nOpen : accDescr: open\n";
        String source = control + "accTitle: My title\naccDescr:My description\n";
        assertEquals(DslParser.parse(control), DslParser.parse(source));
        var losses = DslParser.graphStatementLosses(source);
        assertEquals(2, losses.total());
        assertEquals(4, losses.sample().getFirst().line());
        assertEquals(5, losses.sample().getLast().line());
        assertTrue(losses.sample().stream()
            .allMatch(loss -> loss.reason().contains("unsupported state directive")));
        assertTrue(Sirentide.renderWithDiagnostics(control).diagnostics().detail().isEmpty());
    }

    @Test
    void firstColonDelimitsSoAColonInsideTheLabelSurvives() {
        // only the FIRST colon peels; 'note: detail' stays one label, no crash
        String svg = Sirentide.render("state\nA --> B : note: detail\nB --> [*]\n");
        assertFalse(svg.contains("width=\"120\""), "colon-in-label must still render a real diagram");
    }
}
