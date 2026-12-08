package com.sirentide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sirentide.api.Outcome;
import com.sirentide.api.Sirentide;
import com.sirentide.ir.Flowchart;
import com.sirentide.parse.DslParser;
import java.util.List;
import org.junit.jupiter.api.Test;

class GraphBodyLossTest {
    private record Case(String body, int line, String reason) {}

    @Test
    void partialFlowchartLossesNameTheBranchAndPhysicalLine() {
        for (Case fixture : List.of(
            new Case("direction LR\n", 5, "unsupported flowchart directive"),
            new Case("end stale caption\n", 5, "an unmatched subgraph end"),
            new Case("subgraph S [Group] ignored\nC\nend\n", 5, "text after a subgraph title"),
            new Case("subgraph S\nC\n", 5, "subgraph has no end"),
            new Case("subgraph S\nend\nA --> S\n", 7, "an edge to an empty subgraph"),
            new Case("subgraph S\nC\nend\nC --> S\n", 8, "a subgraph edge collapsed"),
            new Case("classDef theme fill:#abc,stroke-width:wat\nclass A theme\n", 5,
                "invalid or unsupported classDef properties"),
            new Case("class A unknown\n", 5, "a class assignment names an undeclared"),
            new Case("class A\n", 5, "class needs node ids and a class name"),
            new Case("linkStyle 0,none stroke:#abc\n", 5, "one or more linkStyle indices were invalid"),
            new Case("linkStyle 12 stroke:#abc\n", 5, "linkStyle names an edge that was not drawn"),
            new Case("linkStyle 0 fill:#abc\n", 5, "invalid or unsupported linkStyle properties"),
            new Case("C[First]\nC[Different]\n", 6, "conflicting flowchart node decorations"),
            new Case("C[First]\nC[Different] --> B\n", 6, "conflicting flowchart node decorations"),
            new Case("C[" + "w".repeat(DslParser.MAX_LABEL_LEN + 1) + "]\n", 5, "node id or label was shortened"),
            new Case("A -->|" + "w".repeat(DslParser.MAX_LABEL_LEN + 1) + "| B\n", 5,
                "node label or edge label was shortened")
        )) {
            String source = "\n%% title: Flow\nflowchart TD\nA --> B\n" + fixture.body();
            var census = DslParser.flowchartBodyCensus(source);
            assertEquals(0, census.droppedTotal(), "partial loss remains separate from whole-statement drops");
            assertTrue(census.alterations().sample().stream()
                .anyMatch(loss -> loss.line() == fixture.line() && loss.reason().contains(fixture.reason())),
                () -> fixture.reason() + " absent from " + census.alterations());
            var render = Sirentide.renderWithDiagnostics(source);
            assertEquals(Outcome.OK, render.diagnostics().outcome(), fixture.reason());
            assertTrue(render.diagnostics().detail().contains(fixture.reason()), render.diagnostics().detail());
            assertEquals(Sirentide.render(source), render.svg(), "diagnostics leave the baked SVG intact");
        }
        String valid = "flowchart TD\nA --> B\nclassDef theme fill:#abc, stroke:#123 color:#ddd\n"
            + "class A, B theme\nlinkStyle 0 stroke:#abc, stroke-width:2px\n";
        var clean = Sirentide.renderWithDiagnostics(valid);
        assertTrue(clean.diagnostics().detail().isEmpty(), clean.diagnostics().toString());
        assertTrue(clean.svg().contains("#aabbcc"), "valid style properties still reach the SVG");
        assertTrue(clean.svg().contains("#112233"), "multiple legal properties still apply");
    }

    @Test
    void wholeAndPartiallyAcceptedRowsRemainDistinctAtTheirCaps() {
        StringBuilder nodes = new StringBuilder("flowchart TD\n");
        for (int i = 0; i <= DslParser.MAX_NODES; i++) {
            nodes.append("N").append(i).append('\n');
        }
        var atNodeCap = DslParser.flowchartBodyCensus(nodes.toString());
        assertEquals(1, atNodeCap.droppedTotal());
        assertEquals(DslParser.MAX_NODES + 2, atNodeCap.dropped().getFirst().line());
        assertTrue(atNodeCap.dropped().getFirst().reason().contains("node limit"));

        String source = "flowchart TD\n" + "A --> B\n".repeat(DslParser.MAX_EDGES) + "B --> C\n";
        var atEdgeCap = DslParser.flowchartBodyCensus(source);
        assertEquals(0, atEdgeCap.droppedTotal());
        assertEquals(1, atEdgeCap.alterations().total());
        assertEquals(DslParser.MAX_EDGES + 2, atEdgeCap.alterations().sample().getFirst().line());
        assertTrue(atEdgeCap.alterations().sample().getFirst().reason().contains("edge limit"));
        Flowchart parsed = (Flowchart) DslParser.parse(source);
        assertTrue(parsed.nodes().stream().anyMatch(node -> node.id().equals("C")));
        assertFalse(parsed.edges().stream().anyMatch(edge -> edge.to().equals("C")));
    }

    @Test
    void aSubgraphPastTheCapCannotCloseTheLastAcceptedFrame() {
        StringBuilder source = new StringBuilder("flowchart TD\n");
        for (int i = 0; i <= DslParser.MAX_BLOCK_DEPTH; i++) {
            source.append("subgraph S").append(i).append('\n');
        }
        source.append("Inside\nend\nAfter\n").append("end\n".repeat(DslParser.MAX_BLOCK_DEPTH));
        var census = DslParser.flowchartBodyCensus(source.toString());
        assertEquals(1, census.droppedTotal());
        assertEquals(DslParser.MAX_BLOCK_DEPTH + 2, census.dropped().getFirst().line());
        assertEquals(0, census.alterations().total());
        Flowchart parsed = (Flowchart) DslParser.parse(source.toString());
        assertEquals(DslParser.MAX_BLOCK_DEPTH, parsed.clusters().size());
        assertEquals(List.of("Inside", "After"), parsed.clusters().getFirst().memberNodeIds());
    }

    @Test
    void stateAndSequenceCensusesNameAdditionalDiscardedDirectives() {
        String state = "state\nA #abc\nA #bcd\nstate A :\n[*] #def --> A\n";
        var stateLosses = DslParser.graphStatementLosses(state);
        assertEquals(3, stateLosses.total());
        assertEquals(List.of(3, 4, 5), stateLosses.sample().stream()
            .map(DslParser.DroppedStatement::line).toList());
        assertTrue(stateLosses.sample().get(1).reason().contains("description has no text"));
        assertTrue(stateLosses.sample().getLast().reason().contains("pseudostate colour"));

        String sequence = "sequence\ncreate participant A\nB -> A: one\ncreate A\n"
            + "A --> B: two\ndestroy A\ndestroy participant A\n";
        var life = DslParser.graphStatementLosses(sequence);
        assertEquals(2, life.total());
        assertEquals(List.of(4, 7), life.sample().stream().map(DslParser.DroppedStatement::line).toList());
        assertTrue(life.sample().getFirst().reason().contains("repeated create"));
        assertTrue(life.sample().getLast().reason().contains("repeated destroy"));
    }

    @Test
    void frameDiagnosticsCarryTheSameInputAndWidthCaveats() {
        String source = "sequence\nA -> B: request\nopt dropped\n"
            + "Note over A,B: " + "extra width ".repeat(28) + "\nB --> A: reply\nend\n";
        var still = Sirentide.renderWithDiagnostics(source).diagnostics();
        var deck = Sirentide.renderFramesWithDiagnostics(source).diagnostics();
        assertEquals(Outcome.OK, still.outcome());
        assertEquals(still.detail(), deck.detail());
        assertTrue(deck.detail().contains("unsupported sequence frame opt"));
        assertTrue(deck.detail().contains("sequence note"));
    }
}
