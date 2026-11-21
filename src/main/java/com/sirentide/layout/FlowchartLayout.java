package com.sirentide.layout;

import com.sirentide.api.MathFragmentRenderer;
import com.sirentide.contract.SirentideRole;
import com.sirentide.font.EmittedText;
import com.sirentide.font.FontMetrics;
import com.sirentide.ir.EdgeStyle;
import com.sirentide.ir.FlowCluster;
import com.sirentide.ir.FlowEdge;
import com.sirentide.ir.FlowNode;
import com.sirentide.ir.Flowchart;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/// Pure flowchart layout: a layered top-down (TD) drawing of a directed graph. The first diagram
/// type with real graph structure, so this is a genuine layout engine (not the earlier types' pure
/// arithmetic): a cycle-safe longest-path layering (docs/DESIGN.md §5/§6).
///
/// Robustness is the point (DESIGN §6 — never throw, always terminate). Back-edges (an edge that
/// would close a cycle) are detected by a DFS and EXCLUDED from layering but STILL DRAWN, so a
/// cyclic graph lays out in bounded work instead of looping forever.
///
/// Flowchart-quality routing (M2, Sugiyama): a FORWARD edge spanning more than one layer is split
/// into a chain through one VIRTUAL waypoint per crossed layer (no box/label drawn, a ~12px slot).
/// The waypoints (a) give the long edge bend points so it routes AROUND the intermediate boxes
/// instead of grazing them, and (b) participate — as first-class vertices alongside the real nodes —
/// in BARYCENTER crossing-minimization, which reorders each layer by the mean position of its
/// neighbours in the adjacent layer (down/up sweeps, stable first-seen tiebreak). Both are computed
/// direction-independently, so TD and LR benefit identically; back-edges keep their lanes unchanged.
public final class FlowchartLayout {

    private FlowchartLayout() {}

    private static final double MARGIN = 24;
    private static final double NODE_H = 36;
    private static final double LAYER_GAP = 48;    // vertical gap between layers
    private static final double NODE_GAP = 28;     // horizontal gap between nodes in a layer
    private static final double PAD_X = 14;         // horizontal padding inside a node box
    private static final double MIN_BOX_W = 44;
    private static final double MAX_LABEL_W = 180;  // labels ellipsize past this
    private static final double MIN_W = 120;        // minimal blank-canvas width (0 nodes)
    private static final double MIN_H = 60;

    private static final FontMetrics FONT = FontMetrics.bundled();
    private static final double LABEL_SIZE = 12;

    private static final String NODE_FILL = "#dbe4ff";
    // The classDef border width used when a `stroke:` is set but no `stroke-width:` was (mermaid parity —
    // a bare `stroke` still draws a visible 1px border). Plan sirentide-node-edge-styling.
    private static final double DEFAULT_NODE_STROKE_W = 1;
    // The built-in edge colour — used for BOTH the line segments and the arrowhead fill when an edge
    // carries no `linkStyle` override (plan sirentide-node-edge-styling; the arrowhead always matches
    // its line, so the former separate ARROW_FILL is gone — a styled edge recolours head + line together).
    private static final String EDGE_STROKE = "#94a3b8";
    private static final double EDGE_WIDTH = 1.5;
    // Edge-variant styling (plan flowchart-edge-types). THICK edges (`==>`/`===`) draw at a wider
    // stroke so they read heavier than a solid `-->`. DOTTED edges (`-.->`/`-.-`) are drawn as short
    // solid Line segments (the `<line>` contract has NO stroke-dasharray — dashes are geometry, like
    // the sequence alt/loop/par dividers), striding DASH-on + DASH-gap along the edge vector.
    private static final double EDGE_WIDTH_THICK = 3.0;   // thick-edge stroke width (vs EDGE_WIDTH 1.5)
    private static final double EDGE_DASH = 4;            // dotted-edge dash (drawn-segment) length
    private static final double EDGE_DASH_GAP = 3;        // dotted-edge gap length between segments
    // Dotted-edge piece cap (robustness plan fe8c5bbc #1): a dotted segment emits one Line per
    // EDGE_DASH+GAP stride, so a canvas-spanning dotted edge (× up to MAX_EDGES of them) forces
    // millions of Lines with no backstop (the 5 MB emit cap fires only AFTER layout). Past this many
    // pieces a segment draws ONE solid line instead — a legit dotted edge on a normal canvas is well
    // under it. Public + mutable so a test can force the cap without a giant canvas. This is a
    // PER-SEGMENT cap and says nothing about the SUM — 1000 legal edges each just UNDER it still
    // retain ~550k Lines. That aggregate is bounded by the cross-diagram {@link LayoutWorkBudget}
    // (plan fe8c5bbc slice 2), armed at the Sirentide layout dispatch seam; the two are complementary.
    public static int MAX_DASH_PIECES = 1000;
    private static final double ARROW_LEN = 10;     // arrowhead length (px back from the dst anchor)
    private static final double ARROW_HALF_W = 3.5; // arrowhead half-width (perpendicular)
    private static final double BACK_LANE_GAP = 18; // spacing between right-side back-edge lanes (M1.1)
    // Back-edge RAIL node-obstacle avoidance (plan e7144b77 #1; review sir297). A back-edge's
    // horizontal (TD) / vertical (LR) rail leaves a node at its mid-edge and runs out to a far lane; a
    // straight rail at that mid-coordinate slices through a same-rank SIBLING node's fill (the sibling
    // sits between the node and the lane), so the drawing asserts a false data path. The rail is
    // DETOURED to a coordinate DERIVED FROM THE OBSTACLE EXTENTS — the clear gaps between the boxes and
    // the regions just beyond the outermost box (each box top/bottom, TD, or left/right, LR, offset by
    // RAIL_CLEARANCE). Because those candidates are read from the actual box list, a clear rail always
    // exists in principle, so the detour NEVER falls back to the known-colliding straight rail (the
    // sir297 defect: a fixed 240px offset scan could not reach a tall/wide sibling's far edge and
    // returned the colliding mid-coordinate). When the only clear coordinate lies past the current
    // canvas, the canvas GROWS to contain it (mirror of the back-edge lane grow) rather than clipping.
    // The detour engages ONLY when the straight rail actually crosses a non-endpoint box, so an
    // already-clear back-edge (every existing golden) is byte-identical. Same containment class as
    // {@link EdgeRouter} (edges-vs-nodes); deterministic (nearest clear candidate, above/left before
    // below/right on a tie).
    private static final double RAIL_OBSTACLE_INSET = 1.0; // shrink a box to its interior for the CROSSING test (matches the geometry oracle)
    private static final double RAIL_CLEARANCE = 6;        // grow a box by this for the DETOUR target so the rerouted rail sits clear of the fill
    // A derived candidate sits this far PAST a box edge — strictly BEYOND the RAIL_CLEARANCE-grown box
    // used by the crossing test, so the candidate never lands on the (inclusive) grown boundary and is
    // provably clear of that box. Kept tiny so the detour hugs the gap it routes through.
    private static final double RAIL_CANDIDATE_PAD = RAIL_CLEARANCE + 1;
    private static final double EDGE_LABEL_SIZE = 10;   // edge-label font size (M1.2, `-->|yes|`)
    private static final double MAX_EDGE_LABEL_W = 120; // edge labels ellipsize past this width
    private static final double EDGE_LABEL_GAP = 5;     // gap between an edge line and its label
    // Convergent-edge label de-collision (label-legibility plan ea20153b part 2; guard-measured by
    // confluence/flowchart-label-guard @ 277f3f1c, withdrawal premise retracted at sirentide/514).
    // Two labeled edges reaching the same TARGET from nearby sources place their labels at nearly the
    // same midpoint, so their RENDERED BOXES overprint in BOTH axes (a label is a box around its
    // midpoint — anchor-x separation is NOT rendered-box-x separation; that conflation was the
    // withdrawal's error). When the later label's actual glyph box overlaps an already-placed
    // same-target box, it is STACKED one line below — this is the minimal vertical offset.
    private static final double EDGE_LABEL_STACK = EDGE_LABEL_SIZE * 1.5;
    private static final int MAX_LABEL_STACK = 16;      // bound the greedy fan-down (deterministic, no runaway)
    // Near-side escape (plan 8657189c). The fan-down above is for labels converging on ONE target;
    // a label that collides only with ANOTHER edge's label or arrowhead used to take it too, and
    // its first clear slot could lie under the node its edge enters (the lane-live-acceptance X-CU
    // label, 105 px down, under CU). Such a label instead tries offsets on a NEAR_STEP lattice,
    // NEAR_STEPS steps (60 px) up and down and NEAR_STEPS_X steps sideways along its own text line,
    // nearest first, and keeps the first that stays inside the canvas, beside its own edge
    // (BESIDE_REACH), not beyond its target's near edge, clear of every placed label, node box and
    // arrowhead, and whose plate no OTHER edge's line or arrowhead reaches (slice 2: a label on
    // another edge's line reads as that edge's) (LabelDecollider#resolve with a NearSide).
    private static final double NEAR_STEP = EDGE_LABEL_GAP;           // lattice step, px
    private static final int NEAR_STEPS = 12;                          // vertical half-width in steps
    // A label box is BESIDE its own edge when the box grown by this on every side meets the drawn
    // part of the edge's anchor segment (max-norm distance <= BESIDE_REACH). Every natural placement
    // qualifies: a TD label sits EDGE_LABEL_GAP from its line, an LR label over a flat edge about
    // 8.5 px above it.
    private static final double BESIDE_REACH = 2 * EDGE_LABEL_GAP;
    // Sideways half-width in steps (28, so 140 px): far enough for the widest label
    // (MAX_EDGE_LABEL_W) to cross to the OTHER side of a steep own line and still come within
    // BESIDE_REACH of it, when the near side is taken by another edge's line (plan 8657189c slice 2).
    private static final int NEAR_STEPS_X = (int) ((MAX_EDGE_LABEL_W + 2 * BESIDE_REACH) / NEAR_STEP);
    // The lattice offsets {dx, dy}, (0, 0) excluded, nearest first: by distance, then the smaller
    // sideways move, then up before down, then left before right (deterministic, label-independent).
    private static final double[][] NEAR_OFFSETS = nearOffsets();
    private static final java.util.regex.Pattern LABEL_NUM = java.util.regex.Pattern.compile("[-0-9.]+");
    private static final double CLAMP_MARGIN = 2;       // min gap kept between a glyph box and the canvas edge

    /// The {@link #NEAR_OFFSETS} lattice, nearest first (plan 8657189c).
    private static double[][] nearOffsets() {
        List<int[]> cells = new ArrayList<>();
        for (int i = -NEAR_STEPS_X; i <= NEAR_STEPS_X; i++) {
            for (int j = -NEAR_STEPS; j <= NEAR_STEPS; j++) {
                if (i != 0 || j != 0) {
                    cells.add(new int[] {i, j});
                }
            }
        }
        cells.sort((a, b) -> {
            int c = Integer.compare(a[0] * a[0] + a[1] * a[1], b[0] * b[0] + b[1] * b[1]);
            if (c == 0) {
                c = Integer.compare(Math.abs(a[0]), Math.abs(b[0]));
            }
            if (c == 0) {
                c = Integer.compare(a[1], b[1]);
            }
            if (c == 0) {
                c = Integer.compare(a[0], b[0]);
            }
            return c;
        });
        double[][] out = new double[cells.size()][];
        for (int k = 0; k < out.length; k++) {
            out[k] = new double[] {cells.get(k)[0] * NEAR_STEP, cells.get(k)[1] * NEAR_STEP};
        }
        return out;
    }

    /// The side of its target node an edge enters: TOP for a TD forward edge, LEFT for an LR
    /// forward edge, RIGHT for a TD back-edge (it comes in from the right-hand lane), BOTTOM for an
    /// LR back-edge (it comes up from the lane below). Plan 8657189c.
    enum Entry { TOP, LEFT, RIGHT, BOTTOM }

    /// A label's own edge, for the near-side escape (plan 8657189c): the drawn segment
    /// (`x0`,`y0`)-(`x1`,`y1`) the label is anchored beside (a straight edge's line up to its
    /// arrowhead base, a long edge's first segment, a back-edge's lane run) and its stroke `width`,
    /// the side `entry` of the target the edge enters, and `near`, that side's coordinate (TOP: the
    /// target's top y, LEFT: its left x, RIGHT: its right x, BOTTOM: its bottom y).
    record LabelEdge(double x0, double y0, double x1, double y1, double width, Entry entry, double near) {}

    /// Every edge's drawn geometry as the label pass sees it (plan 8657189c slice 2), one list per
    /// edge in edge order: `lines`, each {@link Line} of the edge's shape list as {x1, y1, x2, y2,
    /// stroke width} (solid lines, dotted dash pieces, polyline segments, back-edge rails), and
    /// `heads`, its arrowhead boxes ({@link LabelPlate#arrowheadBoxes}).
    record DrawnEdges(List<List<double[]>> lines, List<List<double[]>> heads) {}

    /// One label's near-side escape inputs (plan 8657189c): its own edge, every edge's drawn
    /// geometry and the label's own edge index in it (its own arrowheads keep the fan-down; every
    /// OTHER edge's lines and arrowheads must not reach a candidate's plate), the ink boxes of the
    /// labels emitted before it (its line is broken around them, so "beside" is measured to what is
    /// left), and the allowed offsets that keep it in the canvas: dx in [`minDx`, `maxDx`],
    /// dy >= `minDy`.
    record NearSide(LabelEdge edge, DrawnEdges drawn, int index, List<double[]> earlierInks,
                    double minDx, double maxDx, double minDy) {
        /// The label's own edge's arrowhead boxes.
        List<double[]> ownHeads() {
            return drawn.heads().get(index);
        }
    }

    // -- subgraph CLUSTER frames. A titled bounding box (a stroke-only rectangle = four Lines, so no
    // new emitter surface; a filled top BAND holds the title) enclosing a cluster's member node rects
    // with padding. Drawn UNDER the edges/nodes so a frame never occludes the content it wraps. Nested
    // clusters TIGHTEN their padding by depth·CLUSTER_INSET so the inner frame insets inside its
    // parent (whose transitive members it encloses). A frame that escapes above/left of the canvas is
    // caught by the shift+grow-to-fit pass (a top/left-escaping frame shifts every vertex and the
    // canvas grows), so CLUSTER_PAD is free to give the members real breathing room past the tight
    // ≤ MARGIN bound — the widest member no longer hugs the border.
    private static final String CLUSTER_STROKE = "#94a3b8";  // frame border (in-palette slate)
    private static final String CLUSTER_BAND_FILL = "#eef2ff"; // pale-indigo title-band background
    private static final double CLUSTER_STROKE_W = 1;
    private static final double CLUSTER_PAD = 14;      // padding beyond the member node bbox (depth 0)
    private static final double CLUSTER_INSET = 4;     // each nesting depth tightens the padding this far
    private static final double CLUSTER_MIN_PAD = 4;   // padding never drops below this, however deep
    private static final double CLUSTER_BAND_H = 14;   // title-band height above the member nodes
    private static final double CLUSTER_TITLE_SIZE = 10;   // title glyph size
    private static final double CLUSTER_TITLE_PAD = 5;      // horizontal padding inside the band
    private static final double CLUSTER_MAX_TITLE_W = 220;  // titles ellipsize past this (before band-fit)
    // Gap between two DISCONNECTED layout components' frame-inclusive bounding boxes when they are
    // packed apart (plan ffee1a55). The layered engine assigns ranks GLOBALLY, so two components that
    // share no edge still land in the same layers and stack with only NODE_GAP between rows — less than
    // a cluster frame's title band (CLUSTER_BAND_H) + padding (CLUSTER_PAD), so the second subgraph's
    // frame draws INSIDE the first's. Packing separates each component along the cross-flow axis by this
    // gap. Matched to NODE_GAP so an already-separated free-node component (which sits exactly NODE_GAP
    // apart with no frame) never moves — that case stays byte-identical.
    private static final double COMPONENT_GAP = NODE_GAP;

    /// A Sugiyama VIRTUAL waypoint's slot width — a thin, invisible placeholder (no box, no label)
    /// that a long edge routes THROUGH and that occupies an ordering slot in barycenter sweeps.
    private static final double VIRTUAL_W = 12;
    /// Barycenter crossing-minimization sweeps: down, up, down, up (4). Each sweep re-orders a layer
    /// by the mean position of its neighbours in the just-fixed adjacent layer; a STABLE sort keeps
    /// first-seen order on ties (deterministic bakes, DESIGN §6).
    private static final int SWEEP_PASSES = 4;

    /// One laid-out edge: endpoint node indices `u`→`v`, the (already-ellipsized) `label` (`null`
    /// when unlabeled), `dataIdx` — the edge's index into {@code fc.edges()} BEFORE the
    /// unknown-endpoint filter, so downstream (Confluence fx-readiness) can map a drawn edge back to
    /// its source authoring row — plus the edge-variant `style` ({@link EdgeStyle}) and `arrow`
    /// (has-arrowhead) carried through from the {@link FlowEdge}. Replaces the old parallel `List<int[]>`
    /// + `List<String>` pair.
    /// `stroke`/`width` are the RESOLVED per-edge presentation (plan sirentide-node-edge-styling): a
    /// `linkStyle` colour/width override if the {@link FlowEdge} carried one, else the built-in
    /// {@link #EDGE_STROKE} and the style-derived {@link #strokeFor} width — so an edge WITHOUT a
    /// linkStyle is byte-identical (the resolved values equal the old constants). Both the line
    /// segments AND the arrowhead fill draw with `stroke`, at `width`.
    private record Edge(int u, int v, String label, int dataIdx, EdgeStyle style, boolean arrow,
                        String stroke, double width) {}

    /// Shared in-frame clamp: keep a label's whole glyph box in [CLAMP_MARGIN, canvasW-CLAMP_MARGIN-w].
    /// The outside-of-edge origin rule keeps its natural value; the clamp only engages at the boundary
    /// (GEOMETRY-ESCAPE #3: a left-going forward edge subtracting the full label width went negative).
    private static double clampLabelX(double x, double w, double canvasW) {
        return Math.max(CLAMP_MARGIN, Math.min(x, canvasW - CLAMP_MARGIN - w));
    }

    /// Bound an edge label to the CANVAS width before placing it. Parse-side ellipsization caps the
    /// label at MAX_EDGE_LABEL_W — a canvas-INDEPENDENT bound — so when the canvas is NARROWER than the
    /// label (two tiny nodes + a long `-->|label|`), the label is still wider than canvasW-2·CLAMP.
    /// Then {@link #clampLabelX}'s [CLAMP, canvasW-CLAMP-w] interval INVERTS (max < min) and pins x to
    /// CLAMP with w unchanged → x+w escapes off the right edge (the TD clamp-floor regression). Fix:
    /// re-ellipsize to the canvas-relative bound (`min(MAX_EDGE_LABEL_W, canvasW-2·CLAMP)`, since the
    /// label already ≤ MAX_EDGE_LABEL_W) so the width itself fits before clamping. May return "" when
    /// even an ellipsis won't fit a hair-thin canvas — the caller then skips the glyph (edge still
    /// draws). Shared by TD + LR, forward + back edges.
    private static String boundLabelToCanvas(String label, double canvasW) {
        return FONT.ellipsize(label, canvasW - 2 * CLAMP_MARGIN, EDGE_LABEL_SIZE);
    }

    /// Emit an edge/transition label, routing any `$…$` run through the shared {@link MathLabel} seam
    /// when a renderer is present (plan sirentide-math-in-all-label-types). `anchorX`/`gap` +
    /// `subtractWidth` reproduce each call site's outside-of-edge origin rule (a left-going edge's
    /// label right-aligns: its RIGHT edge sits `gap` left of the anchor; every other case left-aligns
    /// `gap` right of it). `baselineY` is the pre-computed label baseline. A `null`/`hasMath`-false
    /// label takes the EXACT legacy path — canvas-relative ellipsize, `runWidth`, `clampLabelX`,
    /// `textPathD` — so a plain-text edge label is byte-identical to the inline emission it replaced.
    /// A math label SKIPS the canvas ellipsize (a formula must not be cut mid-run) and is measured on
    /// its composite width, then clamped in-frame the same way.
    ///
    /// `painted` is the diagram's shape list so far (clusters and earlier edges). EVERY plain label
    /// gets a backing plate and the plate's contrast colour, whether or not its ink crosses anything
    /// (plan 5ce905a8, {@link LabelPlate}; plan 3e1104cf: an uncrossed label used to draw its own
    /// colour straight on the page, unreadable on a dark host). The plate goes above the edge lines
    /// the ink crosses (none, for a label beside its edge) and below the arrowhead, and the glyphs
    /// come last ({@link LabelPlate} paint order, review 1335).
    ///
    /// `heads` are the de-collider's obstacle boxes: EVERY arrowhead in the diagram, this edge's own
    /// and later edges' included (review 1337 F1), and every earlier label's ink box grown by
    /// {@link LabelPlate#PAD} (review 1341). A plain label's ink box is placed clear of them.
    /// `earlierInks` are the ink boxes of the labels already emitted; they are cut out of
    /// this label's plate (review 1337 F2). Returns this plain label's final ink box, or `null`
    /// (no label, a math label, or nothing drawn).
    ///
    /// `own` is the label's own edge, `drawn` every edge's drawn geometry and `edge` the label's
    /// edge index in it (plan 8657189c): a plain label that collides with ANOTHER edge's arrowhead
    /// or label, and not with a label converging on its target or its own arrowhead, escapes to the
    /// nearest clear place beside `own` on the near side of its target, off every other edge's
    /// line, shifted sideways along its text line and/or vertically. `own` `null` keeps today's
    /// fan-down for every collision.
    private static double[] emitEdgeLabel(List<Shape> shapes, String raw, double anchorX, double baselineY,
                                          boolean subtractWidth, double gap, double canvasW,
                                          LabelDecollider dec, int target, String color,
                                          MathFragmentRenderer math, List<Shape> painted,
                                          List<double[]> heads, List<double[]> earlierInks,
                                          LabelEdge own, DrawnEdges drawn, int edge) {
        if (raw == null) {
            return null;
        }
        if (math != null && MathLabel.hasMath(raw)) {
            MathLabel.Measured mm = MathLabel.measure(raw, EDGE_LABEL_SIZE, FONT, math);
            double w = mm.width();
            double lblX = subtractWidth ? anchorX - gap - w : anchorX + gap;
            lblX = clampLabelX(lblX, w, canvasW);
            // Nominal box for a composite math run (glyphs sit above the baseline); de-collide against
            // same-target labels, then emit at the resolved baseline (dy==0 => byte-identical).
            double dy = dec.resolve(target,
                new double[] {lblX, baselineY - EDGE_LABEL_SIZE, lblX + w, baselineY});
            MathLabel.emit(mm, lblX, baselineY + dy, color, EDGE_LABEL_SIZE, FONT, shapes);
            return null;
        }
        String fl = boundLabelToCanvas(raw, canvasW);
        if (fl.isBlank()) {
            return null;
        }
        double w = FONT.runWidth(fl, EDGE_LABEL_SIZE);
        double lblX = subtractWidth ? anchorX - gap - w : anchorX + gap;
        lblX = clampLabelX(lblX, w, canvasW);
        // Measuring is not emission: the natural-position outline only feeds the de-collider, so it
        // is built with the diagnostics tap suspended, and the one emitted run below is the label's
        // only EmittedText record (a moved label used to be recorded twice, once per position).
        String ld;
        boolean suspended = EmittedText.enterPlainRender();
        try {
            ld = FONT.textPathD(fl, lblX, baselineY, EDGE_LABEL_SIZE);
        } finally {
            EmittedText.exitPlainRender(suspended);
        }
        if (ld.isBlank()) {
            return null;
        }
        // Rendered-box de-collision (plan ea20153b part 2): use the ACTUAL emitted glyph bbox — a
        // label is a box around its midpoint, so two convergent same-target labels can share a
        // rectangle even when their anchor x's differ (the sirentide/514 finding). A same-target
        // both-axes overlap stacks this label a line down; NO overlap leaves dy==0 and the emission
        // byte-identical to the pre-fix path.
        // Review 1337 F1 and 1341: the box also moves off any arrowhead or earlier label's padded ink
        // box it would sit on (dy==0 when clear).
        // Plan 8657189c: that move is the near-side escape unless the collision is with a label of
        // the same target or the label's own arrowhead (then the fan-down above). The escape keeps
        // the pen origin inside the clampLabelX interval and the box top inside the canvas margin;
        // dx = 0 and dy = 0 are always allowed, so a clamped natural position is never pushed
        // further out.
        double[] natural = pathBBox(ld);
        double[] off = dec.resolve(target, natural, heads, own == null ? null : new NearSide(own,
            drawn, edge, earlierInks, Math.min(0, CLAMP_MARGIN - lblX),
            Math.max(0, canvasW - CLAMP_MARGIN - w - lblX), Math.min(0, CLAMP_MARGIN - natural[1])));
        double dx = off[0];
        double dy = off[1];
        ld = FONT.textPathD(fl, lblX + dx, baselineY + dy, EDGE_LABEL_SIZE);
        if (ld.isBlank()) {
            return null;
        }
        double[] ink = LabelPlate.inkBox(List.of(ld));
        // Plan 3e1104cf: every plain label is plated, crossed or not (only an unreadable outline,
        // with no ink box, is not).
        boolean plated = ink != null;
        if (plated) {   // unless the cut-outs are too many to compose (review 1381): then unplated
            // Plan 5ce905a8, review 1335 F1: the plate goes BEFORE this edge's own arrowhead (the
            // trailing Path run) and above the edge lines the ink crosses, at the active frame's
            // doubled width (LabelPlate.place). In the legacy flat path `shapes` is the whole
            // diagram, so no line is reordered.
            int headAt = shapes.size();
            while (headAt > 0 && shapes.get(headAt - 1) instanceof Path) {
                headAt--;
            }
            plated = LabelPlate.place(shapes, shapes == painted ? headAt : 0, headAt, ink, painted,
                LabelPlate.ACTIVE_REACH, earlierInks);
        }
        shapes.add(plated ? LabelPlate.text(ld) : new GlyphRun(ld, color));
        return ink;
    }

    /// One edge label waiting for {@link #emitEdgeLabels}: the edge's index and shape list plus
    /// the {@link #emitEdgeLabel} arguments that vary per edge (`own`: plan 8657189c).
    private record EdgeLabelJob(int edge, List<Shape> group, String raw, double anchorX,
                                double baselineY, boolean subtractWidth, int target, String color,
                                LabelEdge own) {}

    /// Queues an edge label for the pass after every edge's lines and arrowheads exist (review 1337),
    /// or, on the never-taken legacy flat path (`!anchored`, `group` is the diagram list), emits it
    /// at once exactly as before.
    private static void edgeLabel(boolean anchored, List<EdgeLabelJob> jobs, EdgeLabelJob job,
                                  double canvasW, LabelDecollider dec, MathFragmentRenderer math,
                                  List<Shape> shapes) {
        if (anchored) {
            jobs.add(job);
        } else {
            emitEdgeLabel(job.group(), job.raw(), job.anchorX(), job.baselineY(), job.subtractWidth(),
                EDGE_LABEL_GAP, canvasW, dec, job.target(), job.color(), math, shapes, List.of(),
                List.of(), null, null, -1);
        }
    }

    /// The edge-label pass (plan 5ce905a8, review 1337 F1 and F2). It runs once every edge's
    /// lines and arrowhead are in `groups` (one shape list per edge, emit order) and before they are
    /// wrapped into their `<g>`s, so each label sees the WHOLE diagram's edge geometry, not only what
    /// came before it:
    ///   - every label is placed with all arrowheads as obstacles, its own included, so no glyph
    ///     sits on or under an arrowhead (F1);
    ///   - labels are emitted in edge order against `base` plus the earlier edges (what is painted
    ///     under them); every earlier label's ink box, grown by {@link LabelPlate#PAD}, is an
    ///     obstacle too (review 1341), so no two edge labels' ink boxes overlap and no later plate
    ///     reaches an earlier label's ink; each plate still has the earlier labels' ink cut out of
    ///     it as a safety net for the all-slots-blocked fallback;
    ///   - then every edge's lines are broken around the labels of EARLIER edges, which that edge
    ///     is painted over (F2, {@link LabelPlate#gap}).
    /// Each label still lives in its own edge's group, painted last there, so the one-group-per-
    /// element anchor contract is unchanged.
    private static void emitEdgeLabels(List<Shape> base, List<List<Shape>> groups,
                                       List<EdgeLabelJob> jobs, double canvasW, LabelDecollider dec,
                                       MathFragmentRenderer math) {
        // Obstacles for the de-collider: every arrowhead (F1), then each placed label's padded ink
        // box as it is emitted (review 1341).
        List<double[]> obstacles = new ArrayList<>();
        // Plan 8657189c: every edge's arrowheads and lines, read from the shape lists the emitter
        // built, before any label (plate, glyphs) is added and before LabelPlate.gap breaks a line.
        List<List<double[]>> headsByEdge = new ArrayList<>();
        List<List<double[]>> linesByEdge = new ArrayList<>();
        for (List<Shape> g : groups) {
            List<double[]> own = LabelPlate.arrowheadBoxes(g);
            headsByEdge.add(own);
            obstacles.addAll(own);
            List<double[]> lines = new ArrayList<>();
            for (Shape s : g) {
                if (s instanceof Line l) {
                    lines.add(new double[] {l.x1(), l.y1(), l.x2(), l.y2(), l.strokeWidth()});
                }
            }
            linesByEdge.add(lines);
        }
        DrawnEdges drawn = new DrawnEdges(linesByEdge, headsByEdge);
        List<List<double[]>> inksByEdge = new ArrayList<>();
        for (int i = 0; i < groups.size(); i++) {
            inksByEdge.add(new ArrayList<>());
        }
        List<Shape> painted = new ArrayList<>(base);
        List<double[]> earlierInks = new ArrayList<>();
        int next = 0;
        for (int i = 0; i < groups.size(); i++) {
            while (next < jobs.size() && jobs.get(next).edge() == i) {
                EdgeLabelJob job = jobs.get(next++);
                double[] ink = emitEdgeLabel(job.group(), job.raw(), job.anchorX(), job.baselineY(),
                    job.subtractWidth(), EDGE_LABEL_GAP, canvasW, dec, job.target(), job.color(), math,
                    painted, obstacles, List.copyOf(earlierInks), job.own(), drawn, i);
                if (ink != null) {
                    inksByEdge.get(i).add(ink);
                    earlierInks.add(ink);
                    double pad = LabelPlate.PAD;
                    double[] padded = {ink[0] - pad, ink[1] - pad, ink[2] + pad, ink[3] + pad};
                    obstacles.add(padded);
                    // Plan 8657189c: the de-collider tells a same-target label from another edge's.
                    dec.notePlacedInk(job.target(), padded);
                }
            }
            painted.addAll(groups.get(i));
        }
        List<double[]> protect = new ArrayList<>();
        for (int i = 0; i < groups.size(); i++) {
            LabelPlate.gap(groups.get(i), protect);
            protect.addAll(inksByEdge.get(i));
        }
    }

    /// Axis-aligned bounding box [minX, minY, maxX, maxY] of an SVG path `d` string. Glyph-outline
    /// and textPath `d`s carry only coordinate PAIRS (M/L/C/Q/Z), so every number is an x or y in
    /// sequence — the same pairwise read the convergent-label guard uses on the emitted SVG, so the
    /// de-collision measures exactly the geometry the guard checks.
    private static double[] pathBBox(String d) {
        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
        java.util.List<Double> nums = new ArrayList<>();
        java.util.regex.Matcher m = LABEL_NUM.matcher(d);
        while (m.find()) {
            nums.add(Double.parseDouble(m.group()));
        }
        for (int i = 0; i + 1 < nums.size(); i += 2) {
            double x = nums.get(i), y = nums.get(i + 1);
            minX = Math.min(minX, x);   maxX = Math.max(maxX, x);
            minY = Math.min(minY, y);   maxY = Math.max(maxY, y);
        }
        return new double[] {minX, minY, maxX, maxY};
    }

    /// Convergent-edge label de-collision (label-legibility plan ea20153b part 2). Keyed by shared
    /// TARGET (v2 design, re-derived on today's FlowchartLayout): labels reaching DIFFERENT targets
    /// never interact, so at most the convergent fan into one node can move. For each label it takes
    /// the ACTUAL rendered box and, if that box overprints a same-target box already placed (overlap
    /// in BOTH axes — the property the withdrawal wrongly assumed was impossible), returns the minimal
    /// vertical offset that clears every same-target box AND every NODE box (so stacking never shoves
    /// a label into a node — it takes the next slot instead). A non-colliding label returns dy==0 and
    /// emits byte-identically. Greedy single pass, order-stable: the same edge set yields the same
    /// offsets regardless of nothing but authored order (which the guard's reordered variant pins).
    static final class LabelDecollider {
        private final Map<Integer, List<double[]>> byTarget = new HashMap<>();
        // Padded ink boxes of the labels emitted per target (plan 8657189c, notePlacedInk).
        private final Map<Integer, List<double[]>> inkByTarget = new HashMap<>();
        private final List<double[]> nodeBoxes;   // [x0, y0, x1, y1]
        // Lowest box-bottom of any label this pass actually MOVED (dy > 0). Natural (dy == 0) label
        // extents are already inside canvasH by the pre-emit sizing, so only a STACKED label can push
        // past the bottom (the sirentide/523 B1 mode); the caller grows canvasH to this. Stays
        // NEGATIVE_INFINITY when nothing stacked, so a non-colliding diagram's canvasH is untouched.
        private double stackedBottom = Double.NEGATIVE_INFINITY;

        LabelDecollider(List<double[]> obstacles) {
            this.nodeBoxes = new ArrayList<>(obstacles.size());
            for (double[] o : obstacles) {
                // nodeObstacles yields [x, y, w, h]; normalize to [x0, y0, x1, y1].
                nodeBoxes.add(new double[] {o[0], o[1], o[0] + o[2], o[1] + o[3]});
            }
        }

        /// Resolve the vertical offset (>= 0) for a label whose natural rendered box is {@code box}
        /// ([x0, y0, x1, y1]) and that reaches {@code target}. Records the placed (shifted) box so the
        /// next same-target label stacks below it. dy==0 whenever the natural box is already clear —
        /// the byte-identity guarantee for non-colliding diagrams.
        double resolve(int target, double[] box) {
            return resolve(target, box, List.of());
        }

        /// {@link #resolve(int, double[])} with obstacle boxes `heads` ([x0, y0, x1, y1]: every
        /// arrowhead of the diagram, review 1337 F1, and the label pass adds every earlier label's
        /// padded ink box, review 1341) as obstacles too: a label whose natural box
        /// overlaps an arrowhead also moves, and a stack slot must clear the arrowheads as well as
        /// the same-target labels and the nodes. With no arrowhead in the way this is exactly
        /// {@link #resolve(int, double[])}.
        double resolve(int target, double[] box, List<double[]> heads) {
            List<double[]> placed = byTarget.computeIfAbsent(target, k -> new ArrayList<>());
            double dy = 0;
            if (overlapsAny(box, placed, 0) || overlapsAny(box, heads, 0)) {
                // Greedy fan-down: first slot clear of same-target labels, node boxes and arrowheads.
                // Node avoidance applies ONLY here (while moving) — the natural position is never
                // rejected for grazing a node, so untouched labels stay byte-identical.
                for (int k = 1; k <= MAX_LABEL_STACK; k++) {
                    dy = k * EDGE_LABEL_STACK;
                    if (!overlapsAny(box, placed, dy) && !overlapsAny(box, nodeBoxes, dy)
                        && !overlapsAny(box, heads, dy)) {
                        break;
                    }
                }
            }
            placed.add(new double[] {box[0], box[1] + dy, box[2], box[3] + dy});
            if (dy > 0) {
                stackedBottom = Math.max(stackedBottom, box[3] + dy);
            }
            return dy;
        }

        /// Records the padded ink box of a label emitted for `target` (the same box the label pass
        /// adds to `heads`), so {@link #resolve(int, double[], List, NearSide)} can tell a collision
        /// with a label converging on the SAME target, which keeps the fan-down, from one with
        /// another edge's label, which takes the near-side escape (plan 8657189c).
        void notePlacedInk(int target, double[] paddedInk) {
            inkByTarget.computeIfAbsent(target, k -> new ArrayList<>()).add(paddedInk);
        }

        /// Plan 8657189c: {@link #resolve(int, double[], List)} for a label that may take the
        /// near-side escape described by `near`. Returns the offset {dx, dy} to emit the label at.
        ///   - Natural box clear of every placed same-target box and every `heads` box: {0, 0}, the
        ///     natural position, byte-identical.
        ///   - The natural box overlaps a placed box of this target, a padded ink box
        ///     {@link #notePlacedInk} recorded for this target, or one of the label's OWN arrowheads
        ///     (`near.ownHeads()`): today's fan-down, exactly. The escape is only for a collision with
        ///     ANOTHER edge's label or arrowhead. (A label's own head is where review 1337 F1 moved a
        ///     convergent label off; an LR convergent pair, `A -->|resume| X`, `B -->|exit| X`, stacks
        ///     through it, not through each other.)
        ///   - Otherwise the label takes the first {@link #NEAR_OFFSETS} offset that keeps it in the
        ///     canvas (dx in [`minDx`, `maxDx`], the caller's clamp interval, and dy >= `minDy`, its
        ///     box top at or below the canvas margin), is not {@link #beyondNearEdge}, is
        ///     {@link #besideOwnEdge}, is clear of every placed same-target box, node box and
        ///     `heads` box, and whose plate no other edge's line or arrowhead reaches
        ///     ({@link #reachesPlate}). If no offset qualifies (or `near` is null), today's fan-down.
        double[] resolve(int target, double[] box, List<double[]> heads, NearSide near) {
            List<double[]> placed = byTarget.computeIfAbsent(target, k -> new ArrayList<>());
            boolean fanDown = near == null || overlapsAny(box, placed, 0)
                || overlapsAny(box, inkByTarget.getOrDefault(target, List.of()), 0)
                || overlapsAny(box, near.ownHeads(), 0);
            if (!fanDown && overlapsAny(box, heads, 0)) {
                double[] off = nearSideEscape(box, placed, heads, near);
                if (off != null) {
                    placed.add(new double[] {box[0] + off[0], box[1] + off[1], box[2] + off[0],
                        box[3] + off[1]});
                    if (off[1] > 0) {
                        stackedBottom = Math.max(stackedBottom, box[3] + off[1]);
                    }
                    return off;
                }
            }
            return new double[] {0, resolve(target, box, heads)};
        }

        /// The first lattice offset that qualifies for the near-side escape, or null (see
        /// {@link #resolve(int, double[], List, NearSide)}).
        private double[] nearSideEscape(double[] box, List<double[]> placed, List<double[]> heads,
                                        NearSide nearSide) {
            LabelEdge own = nearSide.edge();
            // Only a box that meets the lattice's reach can block a candidate: collect them once.
            double rx = NEAR_STEPS_X * NEAR_STEP;
            double ry = NEAR_STEPS * NEAR_STEP;
            double[] window = {box[0] - rx, box[1] - ry, box[2] + rx, box[3] + ry};
            List<double[]> near = new ArrayList<>();
            for (List<double[]> src : List.of(placed, nodeBoxes, heads)) {
                for (double[] o : src) {
                    if (window[0] < o[2] && o[0] < window[2] && window[1] < o[3] && o[1] < window[3]) {
                        near.add(o);
                    }
                }
            }
            // Slice 2: every OTHER edge's lines and arrowhead boxes that could reach a candidate's
            // plate (the label's own edge is excluded, all of it).
            List<double[]> otherLines = new ArrayList<>();
            List<double[]> otherHeads = new ArrayList<>();
            DrawnEdges drawn = nearSide.drawn();
            for (int e = 0; e < drawn.lines().size(); e++) {
                if (e == nearSide.index()) {
                    continue;
                }
                for (double[] l : drawn.lines().get(e)) {
                    double g = LabelPlate.PAD + strokeReach(l[4]);
                    if (window[0] - g <= Math.max(l[0], l[2]) && Math.min(l[0], l[2]) <= window[2] + g
                        && window[1] - g <= Math.max(l[1], l[3]) && Math.min(l[1], l[3]) <= window[3] + g) {
                        otherLines.add(l);
                    }
                }
                otherHeads.addAll(drawn.heads().get(e));
            }
            List<double[]> cuts = lineCuts(own, nearSide.earlierInks());
            for (double[] off : NEAR_OFFSETS) {
                double dx = off[0];
                double dy = off[1];
                if (dx < nearSide.minDx() || dx > nearSide.maxDx() || dy < nearSide.minDy()
                    || beyondNearEdge(box, dx, dy, own) || !besideOwnEdge(box, dx, dy, own, cuts)
                    || overlapsAt(box, near, dx, dy) || reachesPlate(box, dx, dy, otherLines, otherHeads)) {
                    continue;
                }
                return new double[] {dx, dy};
            }
            return null;
        }

        /// Slice 2 of plan 8657189c: true iff another edge reaches the plate of the label box
        /// shifted by (dx, dy). The plate is the box grown by {@link LabelPlate#PAD}. A line reaches
        /// it when the segment meets the plate grown further by {@link #strokeReach} of its width
        /// (its painted stroke in the widest frame state); an arrowhead when its box overlaps the
        /// plate (edge-touching counts as clear, as in {@link #overlapsAny}).
        private static boolean reachesPlate(double[] box, double dx, double dy, List<double[]> lines,
                                            List<double[]> arrowheads) {
            double x0 = box[0] + dx - LabelPlate.PAD;
            double y0 = box[1] + dy - LabelPlate.PAD;
            double x1 = box[2] + dx + LabelPlate.PAD;
            double y1 = box[3] + dy + LabelPlate.PAD;
            for (double[] l : lines) {
                double g = strokeReach(l[4]);
                if (segmentClip(l[0], l[1], l[2], l[3], x0 - g, y0 - g, x1 + g, y1 + g) != null) {
                    return true;
                }
            }
            for (double[] h : arrowheads) {
                if (x0 < h[2] && h[0] < x1 && y0 < h[3] && h[1] < y1) {
                    return true;
                }
            }
            return false;
        }

        /// How far a stroke of width `width` reaches from its centre line in the widest frame state
        /// (half of {@link LabelPlate#ACTIVE_REACH} times the width; the rule of {@link LabelPlate#gap}).
        private static double strokeReach(double width) {
            return Math.max(0, width) * LabelPlate.ACTIVE_REACH / 2;
        }

        /// "Beyond its target's near edge" (plan 8657189c): the box shifted by (dx, dy) lies wholly
        /// past the side its edge enters, on the target's side of that side's line. TOP (TD
        /// forward): its top is below the target's top. LEFT (LR forward): its left is right of
        /// the target's left. RIGHT (TD back-edge): its right is left of the target's right.
        /// BOTTOM (LR back-edge): its bottom is above the target's bottom.
        static boolean beyondNearEdge(double[] box, double dx, double dy, LabelEdge own) {
            return switch (own.entry()) {
                case TOP -> box[1] + dy > own.near();
                case LEFT -> box[0] + dx > own.near();
                case RIGHT -> box[2] + dx < own.near();
                case BOTTOM -> box[3] + dy < own.near();
            };
        }

        /// "Beside its own edge" (plan 8657189c): the box shifted by (dx, dy) and grown by
        /// {@link #BESIDE_REACH} on every side meets (touching counts) a DRAWN part of the label's
        /// own anchor segment: the segment's parameter interval inside that grown box is not wholly
        /// inside the `cuts` ({@link #lineCuts}, where the line will be broken around earlier
        /// labels). So the box is within BESIDE_REACH, in the max-norm, of its own visible line.
        static boolean besideOwnEdge(double[] box, double dx, double dy, LabelEdge own,
                                     List<double[]> cuts) {
            double[] in = segmentClip(own, box[0] + dx - BESIDE_REACH, box[1] + dy - BESIDE_REACH,
                box[2] + dx + BESIDE_REACH, box[3] + dy + BESIDE_REACH);
            if (in == null) {
                return false;
            }
            List<double[]> keep = new ArrayList<>();
            keep.add(in);
            for (double[] c : cuts) {
                List<double[]> next = new ArrayList<>();
                for (double[] k : keep) {
                    if (c[1] <= k[0] || c[0] >= k[1]) {
                        next.add(k);
                        continue;
                    }
                    if (c[0] > k[0]) {
                        next.add(new double[] {k[0], c[0]});
                    }
                    if (c[1] < k[1]) {
                        next.add(new double[] {c[1], k[1]});
                    }
                }
                keep = next;
            }
            return !keep.isEmpty();
        }

        /// The parameter intervals of `own`'s segment that the label pass will cut out of its line
        /// around the earlier labels' ink boxes `earlierInks` (the rule of {@link LabelPlate#gap}:
        /// an ink box the stroke reaches at {@link LabelPlate#ACTIVE_REACH} times its width cuts
        /// the line where it runs through that box grown by {@link LabelPlate#PAD} plus the reach).
        static List<double[]> lineCuts(LabelEdge own, List<double[]> earlierInks) {
            double reach = strokeReach(own.width());
            List<double[]> cuts = new ArrayList<>();
            for (double[] ink : earlierInks) {
                if (segmentClip(own, ink[0] - reach, ink[1] - reach, ink[2] + reach, ink[3] + reach) == null) {
                    continue;
                }
                double g = LabelPlate.PAD + reach;
                double[] c = segmentClip(own, ink[0] - g, ink[1] - g, ink[2] + g, ink[3] + g);
                if (c != null) {
                    cuts.add(c);
                }
            }
            return cuts;
        }

        /// The parameter interval [t0, t1] of `own`'s segment inside the closed rectangle
        /// [rx0, rx1] x [ry0, ry1], or null when it misses.
        private static double[] segmentClip(LabelEdge own, double rx0, double ry0, double rx1, double ry1) {
            return segmentClip(own.x0(), own.y0(), own.x1(), own.y1(), rx0, ry0, rx1, ry1);
        }

        /// The parameter interval [t0, t1] of segment (sx0, sy0)-(sx1, sy1) inside the closed
        /// rectangle [rx0, rx1] x [ry0, ry1], or null when it misses (Liang-Barsky clip).
        private static double[] segmentClip(double sx0, double sy0, double sx1, double sy1,
                                            double rx0, double ry0, double rx1, double ry1) {
            double dx = sx1 - sx0;
            double dy = sy1 - sy0;
            double[] p = {-dx, dx, -dy, dy};
            double[] q = {sx0 - rx0, rx1 - sx0, sy0 - ry0, ry1 - sy0};
            double t0 = 0;
            double t1 = 1;
            for (int i = 0; i < 4; i++) {
                if (p[i] == 0) {
                    if (q[i] < 0) {
                        return null;   // parallel to this slab and outside it
                    }
                } else {
                    double t = q[i] / p[i];
                    if (p[i] < 0) {
                        t0 = Math.max(t0, t);
                    } else {
                        t1 = Math.min(t1, t);
                    }
                    if (t0 > t1) {
                        return null;
                    }
                }
            }
            return Double.isFinite(t0) && Double.isFinite(t1) ? new double[] {t0, t1} : null;
        }

        /// True iff {@code box} shifted by (dx, dy) overlaps any box in {@code others} in BOTH axes
        /// (edge-touching counts as disjoint, as in {@link #overlapsAny}).
        private static boolean overlapsAt(double[] box, List<double[]> others, double dx, double dy) {
            double x0 = box[0] + dx;
            double x1 = box[2] + dx;
            double y0 = box[1] + dy;
            double y1 = box[3] + dy;
            for (double[] o : others) {
                if (x0 < o[2] && o[0] < x1 && y0 < o[3] && o[1] < y1) {
                    return true;
                }
            }
            return false;
        }

        /// The lowest box-bottom of any STACKED label (dy > 0), or {@link Double#NEGATIVE_INFINITY} if
        /// none stacked. The caller grows canvasH to `stackedBottom() + MARGIN` after the emit pass so a
        /// deep convergent fan (sirentide/523) cannot push a stacked label off the bottom of the canvas.
        double stackedBottom() {
            return stackedBottom;
        }

        /// True iff {@code box} (shifted down by {@code dy}) overlaps any box in {@code others} in BOTH
        /// axes. Edge-touching (<=) counts as disjoint — a label abutting another does not overprint.
        private static boolean overlapsAny(double[] box, List<double[]> others, double dy) {
            double y0 = box[1] + dy, y1 = box[3] + dy;
            for (double[] o : others) {
                if (box[0] < o[2] && o[0] < box[2] && y0 < o[3] && o[1] < y1) {
                    return true;
                }
            }
            return false;
        }
    }

    /// The stroke width for an edge STYLE: THICK draws heavier, everything else at the normal width.
    /// (A DOTTED edge still uses the normal width — its distinction is the gapped geometry, not weight.)
    private static double strokeFor(EdgeStyle style) {
        return style == EdgeStyle.THICK ? EDGE_WIDTH_THICK : EDGE_WIDTH;
    }

    /// Emit ONE edge segment (x1,y1)→(x2,y2) honouring its STYLE, with NO arrowhead. A SOLID/THICK
    /// edge is a single {@link Line} (SOLID at EDGE_WIDTH is byte-identical to the pre-feature emission);
    /// a DOTTED edge is a walk of short {@link #emitDashedSegment} pieces. Shared by every edge shape —
    /// TD/LR, straight/polyline/back-edge — so a style is applied uniformly in one place.
    private static void emitEdgeLine(List<Shape> shapes, double x1, double y1, double x2, double y2,
                                     EdgeStyle style, String stroke, double width) {
        if (style == EdgeStyle.DOTTED) {
            emitDashedSegment(shapes, x1, y1, x2, y2, width, stroke);
        } else {
            shapes.add(new Line(x1, y1, x2, y2, stroke, width));
        }
    }

    /// A DASHED segment along an ARBITRARY vector (x1,y1)→(x2,y2), approximated as short solid
    /// {@link Line} pieces (the `<line>` contract has no stroke-dasharray, mirroring the sequence
    /// dashed dividers). Walks the unit direction in EDGE_DASH-on + EDGE_DASH_GAP-off strides, emitting
    /// a piece per stride. DETERMINISTIC + bounded (piece count = length / stride, itself bounded by the
    /// canvas). A degenerate (zero/NaN-length) span emits nothing (never NaN geometry, DESIGN §6).
    private static void emitDashedSegment(List<Shape> shapes, double x1, double y1, double x2, double y2,
                                          double width, String stroke) {
        double dx = x2 - x1;
        double dy = y2 - y1;
        double len = Math.hypot(dx, dy);
        if (!Double.isFinite(len) || len < 1e-6) {
            return;
        }
        double ux = dx / len;
        double uy = dy / len;
        double stride = EDGE_DASH + EDGE_DASH_GAP;
        if (len / stride > MAX_DASH_PIECES) {
            // robustness fe8c5bbc #1: an over-long segment collapses to ONE solid line instead of
            // emitting thousands of dash pieces (still visible as an edge, just not dotted).
            shapes.add(new Line(x1, y1, x2, y2, stroke, width));
            return;
        }
        for (double d = 0; d < len; d += stride) {
            double end = Math.min(d + EDGE_DASH, len);
            shapes.add(new Line(x1 + ux * d, y1 + uy * d, x1 + ux * end, y1 + uy * end,
                stroke, width));
        }
    }

    /// The default node styler: a rect box, or a diamond `<path>` for a `{Label}` decision node —
    /// byte-for-byte the emission that used to be inline in both the TD and LR passes, so every
    /// flowchart golden is unchanged by the styler seam. State diagrams pass a different styler
    /// ({@link StateDiagramLayout}) to reskin the SAME boxes (discs for pseudostates) without forking
    /// this engine.
    /// Inner-bar inset for a subroutine (`[[Label]]`) box — the vertical bar sits this far in from each
    /// short side (inside the PAD_X padding, so it never overlaps the centered label).
    private static final double SUBROUTINE_BAR = 6;
    /// Lid depth (vertical semi-axis) of a cylinder's (`[(Label)]`) top/bottom ellipse rims.
    private static final double CYL_LID = 6;
    /// Line-segment count approximating a cylinder's visible front lid rim (a smooth-enough arc).
    private static final int CYL_LID_SEGS = 10;

    static final NodeStyler DEFAULT_STYLER = (shapes, i, x, y, w, h, shape, fill, stroke, strokeWidth) -> {
        // The OPTIONAL classDef border (plan sirentide-node-edge-styling) rides the node's PRIMARY
        // box shape (the rect / the silhouette path); a null stroke → the borderless box drawn before
        // (byte-identical). The subroutine bars / cylinder rim keep their own contrast colour.
        switch (shape == null ? "rect" : shape) {
            case "diamond" -> {
                double cx = x + w / 2;
                double cy = y + h / 2;
                String d = "M " + fmt(cx) + " " + fmt(y)
                    + " L " + fmt(x + w) + " " + fmt(cy)
                    + " L " + fmt(cx) + " " + fmt(y + h)
                    + " L " + fmt(x) + " " + fmt(cy)
                    + " Z";
                shapes.add(Path.silhouette(d, fill, stroke, strokeWidth));
            }
            // Fully-rounded-ends pill: straight top/bottom + a semicircle cap (r = h/2) on each side.
            case "stadium" -> shapes.add(Path.silhouette(stadiumPath(x, y, w, h), fill, stroke, strokeWidth));
            // A ring — a full ellipse traced as two arcs (a true circle when the box is square).
            case "circle" -> shapes.add(Path.silhouette(ellipsePath(x, y, w, h), fill, stroke, strokeWidth));
            // A 6-point hexagon: flat top/bottom, a point on each side (all straight L segments).
            case "hexagon" -> shapes.add(Path.silhouette(hexagonPath(x, y, w, h), fill, stroke, strokeWidth));
            // A soft-cornered box (Q-quadratic corners, no arcs) — distinct from the sharp default rect.
            case "rounded" -> shapes.add(Path.silhouette(roundedRectPath(x, y, w, h), fill, stroke, strokeWidth));
            // Subroutine: the plain box PLUS an inner vertical bar just in from each short side.
            case "subroutine" -> {
                shapes.add(new Rect(x, y, w, h, fill, stroke, strokeWidth));
                String bar = Colors.contrastFill(fill);
                shapes.add(new Line(x + SUBROUTINE_BAR, y, x + SUBROUTINE_BAR, y + h, bar, 1));
                shapes.add(new Line(x + w - SUBROUTINE_BAR, y, x + w - SUBROUTINE_BAR, y + h, bar, 1));
            }
            // Database can: a filled silhouette (elliptical top + bottom) + a lid rim front-arc.
            case "cylinder" -> emitCylinder(shapes, x, y, w, h, fill, stroke, strokeWidth);
            // Default is the sharp RECT (`[Label]` + every bare node) — byte-identical to before.
            default -> shapes.add(new Rect(x, y, w, h, fill, stroke, strokeWidth));
        }
    };

    /// A pill/stadium (`([Label])`) outline: straight top and bottom edges joined by a semicircular cap
    /// (radius h/2) at each short end. The caps are SVG elliptical arcs — `A r r 0 0 1 …` bulging out —
    /// so the ends are fully round; the left/right vertices still sit on the box's mid-height edge
    /// anchors, so edge routing is unchanged. Requires w >= h (always true: MIN_BOX_W 44 > NODE_H 36).
    private static String stadiumPath(double x, double y, double w, double h) {
        double r = h / 2;
        return "M " + fmt(x + r) + " " + fmt(y)
            + " L " + fmt(x + w - r) + " " + fmt(y)
            + " A " + fmt(r) + " " + fmt(r) + " 0 0 1 " + fmt(x + w - r) + " " + fmt(y + h)
            + " L " + fmt(x + r) + " " + fmt(y + h)
            + " A " + fmt(r) + " " + fmt(r) + " 0 0 1 " + fmt(x + r) + " " + fmt(y)
            + " Z";
    }

    /// A full ellipse (`((Label))` circle node) traced as two half-arcs — bottom half left→right, top
    /// half right→left — filling the box [x,x+w]×[y,y+h]. rx = w/2, ry = h/2, so a SQUARE box (the
    /// short-label case, w == h == NODE_H) bakes a true circle; a wider box is a horizontal ellipse.
    /// The left/right/top/bottom extremes sit on the box edges, so edge anchors are unchanged.
    private static String ellipsePath(double x, double y, double w, double h) {
        double rx = w / 2;
        double ry = h / 2;
        double cy = y + ry;
        return "M " + fmt(x) + " " + fmt(cy)
            + " A " + fmt(rx) + " " + fmt(ry) + " 0 0 1 " + fmt(x + w) + " " + fmt(cy)
            + " A " + fmt(rx) + " " + fmt(ry) + " 0 0 1 " + fmt(x) + " " + fmt(cy)
            + " Z";
    }

    /// A 6-point hexagon (`{{Label}}`): a flat top and bottom edge, a single point on each side. The
    /// side notch = min(h/2, w/4), so the left/right points sit on the box's mid-height edge anchors
    /// (edge routing unchanged) and the top/bottom edges stay wide enough for the label. All straight
    /// L segments (no curves), which is exactly what distinguishes it from the arc/curve shapes.
    private static String hexagonPath(double x, double y, double w, double h) {
        double notch = Math.min(h / 2, w / 4);
        double cy = y + h / 2;
        return "M " + fmt(x + notch) + " " + fmt(y)
            + " L " + fmt(x + w - notch) + " " + fmt(y)
            + " L " + fmt(x + w) + " " + fmt(cy)
            + " L " + fmt(x + w - notch) + " " + fmt(y + h)
            + " L " + fmt(x + notch) + " " + fmt(y + h)
            + " L " + fmt(x) + " " + fmt(cy)
            + " Z";
    }

    /// A soft-cornered rectangle (`(Label)` rounded node): straight H/V edges with a Q quadratic at
    /// each corner (radius min(8, w/2, h/2)). Q corners (no arcs, no `<rect>`) distinguish it from both
    /// the sharp default rect and the arc-based stadium/circle.
    private static String roundedRectPath(double x, double y, double w, double h) {
        double r = Math.min(8, Math.min(w, h) / 2);
        return "M " + fmt(x + r) + " " + fmt(y)
            + " L " + fmt(x + w - r) + " " + fmt(y)
            + " Q " + fmt(x + w) + " " + fmt(y) + " " + fmt(x + w) + " " + fmt(y + r)
            + " L " + fmt(x + w) + " " + fmt(y + h - r)
            + " Q " + fmt(x + w) + " " + fmt(y + h) + " " + fmt(x + w - r) + " " + fmt(y + h)
            + " L " + fmt(x + r) + " " + fmt(y + h)
            + " Q " + fmt(x) + " " + fmt(y + h) + " " + fmt(x) + " " + fmt(y + h - r)
            + " L " + fmt(x) + " " + fmt(y + r)
            + " Q " + fmt(x) + " " + fmt(y) + " " + fmt(x + r) + " " + fmt(y)
            + " Z";
    }

    /// A database CYLINDER (`[(Label)]`): a filled silhouette (top back-arc bulging up, straight sides,
    /// bottom front-arc bulging down) plus the visible FRONT rim of the top lid drawn as a short
    /// line-segment polyline (a Path fills but can't stroke a hairline arc, so the rim rides {@link Line}
    /// segments — the same many-segment-line approximation ER's rings use). Both rims are shallow (semi-
    /// axis {@link #CYL_LID}); the left/right of the body sit on the box edges so edge anchors hold.
    private static void emitCylinder(List<Shape> shapes, double x, double y, double w, double h,
                                     String fill, String stroke, double strokeWidth) {
        double rx = w / 2;
        double ry = Math.min(CYL_LID, h / 4);
        double cx = x + rx;
        // Silhouette (filled): top back-arc up, right side down, bottom front-arc down, left side up.
        String d = "M " + fmt(x) + " " + fmt(y + ry)
            + " A " + fmt(rx) + " " + fmt(ry) + " 0 0 0 " + fmt(x + w) + " " + fmt(y + ry)
            + " L " + fmt(x + w) + " " + fmt(y + h - ry)
            + " A " + fmt(rx) + " " + fmt(ry) + " 0 0 0 " + fmt(x) + " " + fmt(y + h - ry)
            + " Z";
        shapes.add(Path.silhouette(d, fill, stroke, strokeWidth));
        // The lid rim: the front half of the top ellipse (dips to y+2·ry), as CYL_LID_SEGS line segments.
        String rim = Colors.contrastFill(fill);
        double px = x;
        double py = y + ry;
        for (int k = 1; k <= CYL_LID_SEGS; k++) {
            double t = Math.PI * k / CYL_LID_SEGS;         // 0..π sweeps the front rim left→right
            double nx = cx - rx * Math.cos(t);             // x (k=0) → x+w (k=CYL_LID_SEGS)
            double ny = (y + ry) + ry * Math.sin(t);       // dips down to y + 2·ry at the middle
            shapes.add(new Line(px, py, nx, ny, rim, 1));
            px = nx;
            py = ny;
        }
    }

    public static LaidOut layout(Flowchart fc) {
        return layout(fc, DEFAULT_STYLER, null);
    }

    /// Inline-math entry: node labels containing `$…$` render through `math` (RFC sirentide/39).
    /// A null `math` is identical to {@link #layout(Flowchart)}.
    public static LaidOut layout(Flowchart fc, MathFragmentRenderer math) {
        return layout(fc, DEFAULT_STYLER, math);
    }

    /// Styler entry with no math (the state-diagram driver's path). Byte-identical to before.
    static LaidOut layout(Flowchart fc, NodeStyler styler) {
        return layout(fc, styler, null);
    }

    /// The parameterized engine: identical layered-graph layout for every caller, with only the
    /// final node-drawing step delegated to `styler` (DESIGN §5 — one graph engine, two presentations).
    /// `math` (nullable) renders `$…$` runs in node labels; when null every label is plain text and
    /// the output is byte-identical to the pre-feature engine.
    static LaidOut layout(Flowchart fc, NodeStyler styler, MathFragmentRenderer math) {
        List<FlowNode> nodes = fc.nodes();
        int n = nodes.size();
        // 0 nodes → a small blank-but-valid canvas (a bare `flowchart` still round-trips as one).
        if (n == 0) {
            return LaidOut.of(MIN_W, MIN_H);
        }

        // Semantic-anchor gate (plan sirentide-semantic-anchor-g, slice 2): EVERY caller of this engine
        // now wraps each node/edge in a `<g data-sirentide-*>`. The real flowchart (DEFAULT_STYLER) and
        // the STATE diagram (its own styler, states→node / transitions→edge) both anchor — the node
        // base-id (label else DSL id) and the from-to edge id are styler-independent, so a state's
        // `[*]` pseudostate (empty label) falls back to its `__start__`/`__end__` id. Unconditional now
        // (slice 1 gated on the styler to keep state byte-identical; slice 2 anchors it too).
        boolean anchored = true;

        // id → index (first-seen order). A duplicate id can't occur — the parser deduped on it.
        Map<String, Integer> index = new HashMap<>();
        for (int i = 0; i < n; i++) {
            index.put(nodes.get(i).id(), i);
        }

        // Edge endpoints as indices, label + source-row index carried in the Edge record; drop any
        // edge whose endpoint isn't a known node (defensive — the parser already guards this, but
        // layout must tolerate a stray reference, never throw). dataIdx is the PRE-filter index.
        List<Edge> edges = new ArrayList<>();
        List<FlowEdge> fcEdges = fc.edges();
        for (int di = 0; di < fcEdges.size(); di++) {
            FlowEdge e = fcEdges.get(di);
            Integer u = index.get(e.from());
            Integer v = index.get(e.to());
            if (u != null && v != null) {
                String lbl = e.label() == null ? null
                    : FONT.ellipsize(e.label(), MAX_EDGE_LABEL_W, EDGE_LABEL_SIZE);
                // Resolve the linkStyle override (null → the built-in colour / style-derived width),
                // so every downstream emit reads one value and a no-linkStyle edge stays byte-identical.
                String estroke = e.stroke() != null ? e.stroke() : EDGE_STROKE;
                double ewidth = e.strokeWidth() != null ? e.strokeWidth() : strokeFor(e.style());
                edges.add(new Edge(u, v, lbl, di, e.style(), e.arrow(), estroke, ewidth));
            }
        }

        // -- back-edge detection (DFS): an edge to a node currently ON the recursion stack (GRAY) is
        // a back-edge → it closes a cycle. Excluded from layering (below) but still drawn. This is
        // what makes layering TERMINATE on ANY input: the graph fed to layering is a DAG.
        List<List<Integer>> adj = new ArrayList<>();   // per source: edge indices out of it
        for (int i = 0; i < n; i++) {
            adj.add(new ArrayList<>());
        }
        for (int ei = 0; ei < edges.size(); ei++) {
            adj.get(edges.get(ei).u()).add(ei);
        }
        boolean[] isBack = new boolean[edges.size()];
        int[] state = new int[n];   // 0=white(unseen), 1=gray(on stack), 2=black(done)
        for (int s = 0; s < n; s++) {
            if (state[s] == 0) {
                dfsClassify(s, edges, adj, state, isBack);
            }
        }

        // -- longest-path layering over the DAG (forward = non-back edges). layer(v)=0 if it has no
        // forward in-edge, else max(layer(u)+1) over forward predecessors. Memoized recursion over
        // predecessors terminates because the forward graph is acyclic (back-edges removed).
        List<List<Integer>> preds = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            preds.add(new ArrayList<>());
        }
        for (int ei = 0; ei < edges.size(); ei++) {
            if (!isBack[ei]) {
                preds.get(edges.get(ei).v()).add(edges.get(ei).u());
            }
        }
        int[] layer = new int[n];
        Arrays.fill(layer, -1);
        int maxLayer = 0;
        for (int v = 0; v < n; v++) {
            int lv = layerOf(v, preds, layer);
            maxLayer = Math.max(maxLayer, lv);
        }
        int layerCount = maxLayer + 1;

        // Node box sizes (wrapped label → width + line count). Group node indices by layer, in
        // first-seen order.
        String[] labels = new String[n];
        // Per-node wrapped lines for a PLAIN-TEXT label (null for a math node). A label that fits one
        // line yields a single-element array whose sole line == the old ellipsized text, so the box
        // stays NODE_H and the emit path is byte-identical; a longer label wraps to <=WRAP_MAX_LINES
        // lines instead of ellipsizing to one (plan sirentide-label-legibility).
        String[][] wrapped = new String[n][];
        double[] boxW = new double[n];
        // Composite measures for nodes whose label carries `$…$` math AND a renderer was provided;
        // null for every plain-text node, which keeps the existing text path (byte-identical) below.
        MathLabel.Measured[] measures = new MathLabel.Measured[n];
        List<List<Integer>> byLayer = new ArrayList<>();
        for (int i = 0; i < layerCount; i++) {
            byLayer.add(new ArrayList<>());
        }
        for (int i = 0; i < n; i++) {
            String raw = nodes.get(i).label();
            double lw;
            if (math != null && MathLabel.hasMath(raw)) {
                // Math labels SKIP ellipsization — a formula must not be cut mid-run (parse-side
                // label length caps still bound the input). Size the box on the composite width.
                MathLabel.Measured m = MathLabel.measure(raw, LABEL_SIZE, FONT, math);
                measures[i] = m;
                labels[i] = raw;
                lw = m.width();
            } else {
                // Word-wrap to MAX_LABEL_W instead of ellipsizing to one line. measureWrapped
                // returns ONE line (== the whole text) when the label already fits or has no space,
                // so a short label keeps its exact old width + a single-line box (byte-identical).
                // A decision must retain its full condition. Keep the shared wrapping oracle,
                // but grow the diamond around every line (including an unbreakable word) rather
                // than applying the ordinary nodes' three-line/ellipsis display limit.
                String[] lines = "diamond".equals(nodes.get(i).shape())
                    ? FONT.measureWrapped(raw, MAX_LABEL_W, LABEL_SIZE).lines().toArray(String[]::new)
                    : wrapLabel(raw);
                wrapped[i] = lines;
                labels[i] = lines.length == 1 ? lines[0] : raw;
                lw = 0;
                for (String ln : lines) {
                    lw = Math.max(lw, FONT.runWidth(ln, LABEL_SIZE));
                }
            }
            // Initial per-shape width. Diamonds start at their legacy width, then the actual-ink
            // containment pass below grows them when their sloping sides require more room.
            // Rect is label+padding. A HEXAGON
            // widens (1.4×) so its left/right side-points don't clip the inscribed label; a CIRCLE is
            // sized SQUARISH (floored at NODE_H, no MIN_BOX_W floor) so a short label bakes a true
            // 36×36 ring (a wide label degrades to an ellipse — the label still fits the inscribed box).
            // STADIUM/ROUNDED/SUBROUTINE/CYLINDER fit the label the same as a rect (their extra chrome —
            // pill caps, corners, inner bars, the DB lid — lives in the padding, not the text column).
            String sh = nodes.get(i).shape();
            double w;
            switch (sh) {
                case "diamond" -> w = Math.max(MIN_BOX_W, 1.5 * lw + 2 * PAD_X);
                case "hexagon" -> w = Math.max(MIN_BOX_W, 1.4 * lw + 2 * PAD_X);
                case "circle" -> w = Math.max(NODE_H, lw + 2 * PAD_X);   // square for a short label
                default -> w = Math.max(MIN_BOX_W, lw + 2 * PAD_X);      // rect + stadium/rounded/sub/cyl
            }
            boxW[i] = w;
            byLayer.get(layer[i]).add(i);   // first-seen order preserved (i ascends)
        }

        // Per-node box HEIGHT. NODE_H for every SINGLE-LINE plain-text / short-math node — so a node
        // whose label fits one line is byte-identical to the fixed-height engine. A GROWN height for:
        // a TALL multi-row MATH fragment (matrix / cases / stacked fraction — the MathLabel seam owns
        // that policy), OR a plain-text label that WRAPPED to >1 line (plan sirentide-label-legibility)
        // — one NODE_H-worth of chrome around `lines * lineHeight` of stacked text. `boxH[i] != NODE_H`
        // iff node i grew.
        double lineH = FONT.lineHeight(LABEL_SIZE);
        double[] boxH = new double[n];
        for (int i = 0; i < n; i++) {
            if (measures[i] != null) {
                boxH[i] = MathLabel.boxHeight(measures[i], NODE_H, LABEL_SIZE, FONT);
            } else if (wrapped[i] != null && wrapped[i].length > 1) {
                // Stacked text height + the same vertical breathing room a 1-line box has
                // (NODE_H - lineH, split top/bottom), floored at NODE_H so a 2-line box never shrinks.
                boxH[i] = Math.max(NODE_H, wrapped[i].length * lineH + (NODE_H - lineH));
            } else {
                boxH[i] = NODE_H;
            }
        }

        // Resolve diamond sizes before routing: both TD and LR then place their nodes, edges and
        // cluster frames around the final boxes. A rectangle's independent width/height bounds
        // cannot establish containment in a rhombus, especially for stacked or tall math labels.
        for (int i = 0; i < n; i++) {
            if ("diamond".equals(nodes.get(i).shape())) {
                double scale = diamondLabelScale(boxW[i], boxH[i], measures[i], wrapped[i]);
                if (scale > 1) {
                    boxW[i] = Math.ceil(boxW[i] * scale * 1000) / 1000;
                    boxH[i] = Math.ceil(boxH[i] * scale * 1000) / 1000;
                }
            }
        }

        // Resolve each node's BOX fill once (direction-independent): the author's per-node colour
        // wins, else the header `nodecolor=` default, else the built-in NODE_FILL. This fill is what
        // the box is drawn with AND what its label contrasts against — an author's dark box gets a
        // white label automatically (Colors.contrastFill), so a custom colour is always legible.
        String headerFill = fc.nodeColor();   // canonical #rrggbb or null (→ NODE_FILL)
        String[] nodeFill = new String[n];
        // classDef-driven border + label colour (plan sirentide-node-edge-styling). All null for an
        // unstyled node → the borderless, contrast-labelled box drawn before (byte-identical). A
        // node's stroke width defaults to DEFAULT_NODE_STROKE_W when a stroke is set but no width was.
        String[] nodeStroke = new String[n];
        double[] nodeStrokeW = new double[n];
        String[] nodeText = new String[n];
        for (int i = 0; i < n; i++) {
            FlowNode nd = nodes.get(i);
            String perNode = nd.color();
            nodeFill[i] = perNode != null ? perNode : (headerFill != null ? headerFill : NODE_FILL);
            nodeStroke[i] = nd.stroke();   // null → no border
            Double sw = nd.strokeWidth();
            nodeStrokeW[i] = sw != null ? sw : DEFAULT_NODE_STROKE_W;
            nodeText[i] = nd.textColor();  // null → auto-contrast label
        }

        // -- Sugiyama routing (M2): split each FORWARD edge spanning >1 layer into a chain through one
        // VIRTUAL waypoint per crossed layer, then barycenter-order every layer (real + virtual). Pure
        // combinatorics over `layer`/`byLayer` — direction-independent, so TD and LR share it. When no
        // forward edge is long AND no layer reorders (single-node or stable-tie layers), `order` equals
        // `byLayer` and no virtual exists → every existing bake is byte-identical.
        Routing rt = route(n, edges, isBack, layer, layerCount, boxW, byLayer);

        // Layering/box-sizing above is direction-INDEPENDENT. TD (below) draws layers as ROWS flowing
        // top→down; LR draws them as COLUMNS flowing left→right — a genuinely different coordinate +
        // emission pass (glyph paths can't be transposed after the fact), so it forks here. The TD
        // path stays byte-identical (all existing goldens unchanged).
        if ("LR".equals(fc.direction())) {
            return layoutLr(fc, nodes, n, layerCount, rt, boxW, boxH, labels, wrapped, nodeFill,
                nodeStroke, nodeStrokeW, nodeText, edges, isBack, styler, measures, math, anchored);
        }

        // Full per-VERTEX heights (real nodes + virtual waypoints); a virtual is always NODE_H. Used
        // to grow each LAYER band to its tallest member and to center every box in its band.
        double[] boxHFull = fullHeights(n, rt.vTotal, boxH);
        double[] layerH = new double[layerCount];
        for (int L = 0; L < layerCount; L++) {
            double h = NODE_H;
            for (int idx : rt.order.get(L)) {
                h = Math.max(h, boxHFull[idx]);
            }
            layerH[L] = h;   // == NODE_H for every all-fixed-height layer → byte-identical positions
        }

        // Canvas width = widest layer (real + virtual slots) + margins.
        double maxLayerWidth = 0;
        for (List<Integer> row : rt.order) {
            maxLayerWidth = Math.max(maxLayerWidth, rowWidth(row, rt.vWidth));
        }
        double contentW = maxLayerWidth + 2 * MARGIN;
        // Each layer band is as tall as its tallest member (NODE_H for an all-fixed layer). The band
        // tops march down cumulatively — for an all-NODE_H chart this reduces to the old
        // `MARGIN + L*(NODE_H+LAYER_GAP)`, so every existing golden is byte-identical.
        double[] layerY = new double[layerCount];
        double cursorY = MARGIN;
        for (int L = 0; L < layerCount; L++) {
            layerY[L] = cursorY;
            cursorY += layerH[L] + LAYER_GAP;
        }
        double canvasH = cursorY - LAYER_GAP + MARGIN;

        // Assign coordinates: each layer centered horizontally on the CONTENT width (the back-edge
        // lanes extend the canvas to the right without shifting the graph), laid left→right. Real and
        // virtual vertices share the vx/vy arrays; a virtual's waypoint POINT is its slot centre.
        // Vertically, each box is CENTERED in its (possibly grown) layer band — a fixed-height box in
        // an all-fixed band gets offset 0, so it lands exactly where the old top-aligned pass put it.
        double[] vx = new double[rt.vTotal];
        double[] vy = new double[rt.vTotal];
        for (int L = 0; L < layerCount; L++) {
            List<Integer> row = rt.order.get(L);
            double lw = rowWidth(row, rt.vWidth);
            double startX = (contentW - lw) / 2;
            double cursor = startX;
            for (int idx : row) {
                vx[idx] = cursor;
                vy[idx] = layerY[L] + (layerH[L] - boxHFull[idx]) / 2;
                cursor += rt.vWidth[idx] + NODE_GAP;
            }
        }

        // -- pack DISCONNECTED components apart (plan ffee1a55) BEFORE building frames: components that
        // share no edge are stacked in the same layers with only NODE_GAP between them, so their cluster
        // frames overlap. TD separates them along X (side by side). A single-component / already-clear
        // chart offsets nothing → byte-identical.
        double packedRight = packDisconnectedComponents(false, n, index, fc.clusters(), edges, isBack,
            rt, vx, vy, boxW, boxH);

        // Back-edges route through vertical LANES reserved to the RIGHT of their component (M1.1):
        // the straight up-line overlapped the forward chain, so a cycle looked like a plain chain.
        // One lane per back-edge, so multiple cycles don't overdraw each other. The lane base is
        // COMPONENT-LOCAL ({@link #backEdgeLanes} — must read the PACKED coordinates, so this sits
        // after the packer): a packed component's lanes translate with it instead of staying where the
        // component USED to be. Single component → the exact pre-fix global-base math (bit-identical).
        BackLanes lanes = backEdgeLanes(false, n, index, fc.clusters(), edges, isBack, rt,
            vx, vy, boxW, boxH, contentW);
        double canvasW = lanes.canvasReach();

        // -- subgraph cluster frames (drawn UNDER everything). Empty for a cluster-free chart, so the
        // shift is 0 and the canvas is unchanged (byte-identical bake). A frame that would escape ABOVE
        // or LEFT of the canvas shifts EVERY vertex (real + virtual) right/down by the deficit so the
        // containment invariant holds; the canvas then GROWS to fit the shifted content + frame extent.
        List<ClusterFrame> frames = buildClusterFrames(fc.clusters(), index, vx, vy, boxW, boxH);
        double offX = 0;
        double offY = 0;
        for (ClusterFrame f : frames) {
            offX = Math.max(offX, MARGIN - f.left());
            offY = Math.max(offY, MARGIN - f.top());
        }
        if (offX > 0 || offY > 0) {
            for (int i = 0; i < rt.vTotal; i++) {
                vx[i] += offX;
                vy[i] += offY;
            }
            frames = buildClusterFrames(fc.clusters(), index, vx, vy, boxW, boxH);
        }
        double maxFrameRight = 0;
        double maxFrameBottom = 0;
        for (ClusterFrame f : frames) {
            maxFrameRight = Math.max(maxFrameRight, f.right());
            maxFrameBottom = Math.max(maxFrameBottom, f.bottom());
        }
        canvasW = Math.max(canvasW + offX, maxFrameRight + MARGIN);
        canvasH = Math.max(canvasH + offY, maxFrameBottom + MARGIN);
        // Grow to contain a component packed past the natural content (a free-node component has no
        // frame, so maxFrameRight would miss it). packedRight is pre-escape-shift, so add offX. No-ops
        // (NEGATIVE_INFINITY) when nothing was packed → byte-identical.
        if (packedRight > Double.NEGATIVE_INFINITY) {
            canvasW = Math.max(canvasW, packedRight + offX + MARGIN);
        }

        // -- emit order matters (readability + the containment audit): cluster frames UNDER edges,
        // edges UNDER nodes, then boxes, then labels on top.
        List<Shape> shapes = new ArrayList<>();
        // One assigner spans the WHOLE diagram: cluster frames emit first, then edges, then nodes.
        // Sharing it keeps ids page-local unique even when (for example) a cluster id matches a node
        // label, and keeps seq equal to semantic-group emit order.
        AnchorAssigner assigner = new AnchorAssigner();
        for (ClusterFrame f : frames) {
            emitClusterFrame(shapes, f, canvasW, assigner);
        }

        // 1) edges: forward = a straight line (or, when routed through waypoints, a POLYLINE) from the
        // src bottom-center to the dst top-center + a triangle arrowhead on the FINAL segment; BACK-
        // edges = an orthogonal detour through a right-side lane (M1.1) — out the source's right side,
        // up the lane, back into the target's right side.
        // Per-diagram anchor factory (plan sirentide-semantic-anchor-g): assigns every cluster/edge/node
        // its role+unique-id+seq. Cluster frames consumed the first C values above (internal emit-order
        // counter). Play-through seq for edges/nodes follows READING order, not further emit order (plan
        // sirentide-play-through-reading-order): a source node, then its out-edges, then their targets —
        // continuing the counter from C so cluster and reading-order seq never collide. Ids are still
        // minted in emit order (edges here, nodes below) so id bytes are unchanged — only the seq
        // attribute moves. Unused when !anchored (legacy path): shapes stay flat and byte-identical.
        int[][] ord = readingOrderSeq(n, edges, frames.size());
        int[] nodeSeq = ord[0];
        int[] edgeSeq = ord[1];
        // Node fills as obstacles for the back-edge rail detour (plan e7144b77 #1) — coordinates are
        // final here (post cluster-shift), so the rects match what draws.
        List<double[]> obstacles = nodeObstacles(n, vx, vy, boxW, boxH);
        // Per-diagram convergent-edge label de-collision (plan ea20153b part 2). Node boxes double as
        // no-stack zones so a de-collided label never lands on a node.
        LabelDecollider labelDecollider = new LabelDecollider(obstacles);
        // Pre-pass (review sir297): derive every back-edge's detour rail y FIRST and GROW the canvas
        // DOWN so a rail forced past the current content bottom stays contained (mirror of the lane
        // grow above; a rail is never routed above MARGIN). clearRailY is a pure function of the attach
        // point + obstacles — independent of canvasH — so the emit pass below recomputes byte-identical
        // values. railMaxY stays 0 for a chart with no detour (no back-edge crosses a box), so canvasH
        // and every existing golden are unchanged.
        double railMaxY = 0;
        for (int ei = 0; ei < edges.size(); ei++) {
            if (!isBack[ei]) {
                continue;
            }
            Edge e = edges.get(ei);
            int u = e.u();
            int v = e.v();
            double laneX = lanes.base()[ei] + offX + BACK_LANE_GAP * lanes.k()[ei];
            double approachX = e.arrow() ? vx[v] + boxW[v] + ARROW_LEN : vx[v] + boxW[v];
            railMaxY = Math.max(railMaxY,
                clearRailY(vx[u] + boxW[u], vy[u] + boxH[u] / 2, laneX, obstacles, u, v));
            railMaxY = Math.max(railMaxY,
                clearRailY(approachX, vy[v] + boxH[v] / 2, laneX, obstacles, u, v));
        }
        canvasH = Math.max(canvasH, railMaxY + MARGIN);
        // Edge shape lists, their anchors and their labels, kept until every edge's lines and
        // arrowhead exist (the label pass, review 1337).
        List<List<Shape>> edgeGroups = new ArrayList<>();
        List<Anchor> edgeAnchors = new ArrayList<>();
        List<EdgeLabelJob> labelJobs = new ArrayList<>();
        for (int ei = 0; ei < edges.size(); ei++) {
            Edge e = edges.get(ei);
            int u = e.u();
            int v = e.v();
            // When anchored, an edge's shapes collect into `tgt` and are wrapped in ONE `<g>`; when
            // not, `tgt` IS the flat list, so the emission order/bytes are exactly the pre-anchor path.
            List<Shape> tgt = anchored ? new ArrayList<>() : shapes;
            if (isBack[ei]) {
                // The lane base tracks the (possibly cluster-shifted, packed) COMPONENT, so a back-edge
                // lane still clears its own nodes after a subgraph shift or a component pack (offX is 0
                // for a cluster-free chart; the base equals contentW - MARGIN for a single component).
                double laneX = lanes.base()[ei] + offX + BACK_LANE_GAP * lanes.k()[ei];
                double sy = vy[u] + boxH[u] / 2;        // source right-middle
                double sx = vx[u] + boxW[u];
                double ty = vy[v] + boxH[v] / 2;        // target right-middle
                double tx = vx[v] + boxW[v];
                double approachX = e.arrow() ? tx + ARROW_LEN : tx;   // where the back-in rail ends
                // Detour each mid-height rail into the clear inter-layer gap iff it slices a SIBLING's
                // fill (plan e7144b77 #1). Clear rails keep railY==attach → byte-identical emission.
                double railYs = clearRailY(sx, sy, laneX, obstacles, u, v);
                double railYt = clearRailY(approachX, ty, laneX, obstacles, u, v);
                if (railYs != sy) {
                    emitEdgeLine(tgt, sx, sy, sx, railYs, e.style(), e.stroke(), e.width());  // connector down the source's own right edge (clear)
                }
                emitEdgeLine(tgt, sx, railYs, laneX, railYs, e.style(), e.stroke(), e.width());    // out right (in the gap)
                emitEdgeLine(tgt, laneX, railYs, laneX, railYt, e.style(), e.stroke(), e.width()); // up the lane
                emitEdgeLine(tgt, laneX, railYt, approachX, railYt, e.style(), e.stroke(), e.width()); // back in (in the gap)
                if (railYt != ty) {
                    emitEdgeLine(tgt, approachX, railYt, approachX, ty, e.style(), e.stroke(), e.width()); // connector to the target attach y (clear)
                }
                if (e.arrow()) {
                    // Left-pointing arrowhead, tip on the target's right edge (unchanged).
                    String bd = "M " + fmt(tx) + " " + fmt(ty)
                        + " L " + fmt(tx + ARROW_LEN) + " " + fmt(ty - ARROW_HALF_W)
                        + " L " + fmt(tx + ARROW_LEN) + " " + fmt(ty + ARROW_HALF_W)
                        + " Z";
                    tgt.add(new Path(bd, e.stroke()));
                }
                // Edge label (M1.2): beside the lane's vertical run (the canvas was widened for it).
                // Its own edge (plan 8657189c) is that run; the edge enters the target's right side.
                edgeLabel(anchored, labelJobs, new EdgeLabelJob(ei, tgt, e.label(), laneX,
                    (sy + ty) / 2 + EDGE_LABEL_SIZE * 0.35, false, v, fc.textColor(),
                    new LabelEdge(laneX, railYs, laneX, railYt, e.width(), Entry.RIGHT, tx)),
                    canvasW, labelDecollider, math, shapes);
            } else {
                int[] chain = rt.chain.get(ei);
                double scx = vx[u] + boxW[u] / 2;
                double sBottom = vy[u] + boxH[u];
                double dcx = vx[v] + boxW[v] / 2;
                double dTop = vy[v];
                if (chain.length == 2) {
                    // Straight span-1 edge. A SOLID+arrow edge is byte-for-byte the original emission
                    // (all existing goldens); the STYLE routes the line through emitEdgeLine (dotted =
                    // dashed pieces, thick = wider) and an OPEN edge (`---`/`-.-`/`===`) omits the head.
                    double dx = dcx - scx;
                    double dy = dTop - sBottom;
                    double len = Math.hypot(dx, dy);
                    if (Double.isFinite(len) && len >= 1e-6) {
                        double ux = dx / len;
                        double uy = dy / len;
                        double lblAx;
                        double lblAy;
                        double lineEndX;   // where the drawn line ends (plan 8657189c: the label's own edge)
                        double lineEndY;
                        if (e.arrow()) {
                            // Arrowhead: tip at the dst anchor, base ARROW_LEN back along the edge; the
                            // line stops at the base so it doesn't overshoot the filled triangle.
                            double baseCx = dcx - ARROW_LEN * ux;
                            double baseCy = dTop - ARROW_LEN * uy;
                            double px = -uy;   // unit perpendicular
                            double py = ux;
                            emitEdgeLine(tgt, scx, sBottom, baseCx, baseCy, e.style(), e.stroke(), e.width());
                            String d = "M " + fmt(dcx) + " " + fmt(dTop)
                                + " L " + fmt(baseCx + ARROW_HALF_W * px) + " " + fmt(baseCy + ARROW_HALF_W * py)
                                + " L " + fmt(baseCx - ARROW_HALF_W * px) + " " + fmt(baseCy - ARROW_HALF_W * py)
                                + " Z";
                            tgt.add(new Path(d, e.stroke()));
                            lblAx = (scx + baseCx) / 2;
                            lblAy = (sBottom + baseCy) / 2;
                            lineEndX = baseCx;
                            lineEndY = baseCy;
                        } else {
                            // OPEN link: the line runs to the dst anchor itself, NO arrowhead path.
                            emitEdgeLine(tgt, scx, sBottom, dcx, dTop, e.style(), e.stroke(), e.width());
                            lblAx = (scx + dcx) / 2;
                            lblAy = (sBottom + dTop) / 2;
                            lineEndX = dcx;
                            lineEndY = dTop;
                        }
                        // Edge label (M1.2): on the OUTSIDE of the edge at its midpoint — a right-going
                        // edge's label sits right of the line, a left-going one's left of it.
                        edgeLabel(anchored, labelJobs, new EdgeLabelJob(ei, tgt, e.label(), lblAx,
                            lblAy + EDGE_LABEL_SIZE * 0.35, dx < 0, v, fc.textColor(),
                            new LabelEdge(scx, sBottom, lineEndX, lineEndY, e.width(), Entry.TOP, dTop)),
                            canvasW, labelDecollider, math, shapes);
                    }
                    // else: degenerate anchor pair — skip (never emit NaN geometry). The (possibly
                    // empty) edge group is still emitted below so seq stays aligned with the edge set.
                } else {
                    // LONG edge: route as a POLYLINE src-anchor → waypoint centres → dst-anchor. Each
                    // virtual slot sits BESIDE the intermediate boxes so the polyline bends AROUND
                    // them. Arrowhead ONLY on the final segment.
                    int k = chain.length;
                    double[] xs = new double[k];
                    double[] ys = new double[k];
                    xs[0] = scx;
                    ys[0] = sBottom;
                    for (int j = 1; j < k - 1; j++) {
                        int w = chain[j];
                        // Use the routed virtual width (matches the LR path) so a future variable-width
                        // virtual can't make TD and LR waypoints diverge (Conf sirentide/44 #5).
                        xs[j] = vx[w] + rt.vWidth[w] / 2;
                        ys[j] = vy[w] + NODE_H / 2;
                    }
                    xs[k - 1] = dcx;
                    ys[k - 1] = dTop;
                    emitPolyline(tgt, xs, ys, e.style(), e.arrow(), e.stroke(), e.width());
                    // Edge label anchors on the FIRST segment's midpoint (outside rule + clamp, as today).
                    edgeLabel(anchored, labelJobs, new EdgeLabelJob(ei, tgt, e.label(), (xs[0] + xs[1]) / 2,
                        (ys[0] + ys[1]) / 2 + EDGE_LABEL_SIZE * 0.35, (xs[1] - xs[0]) < 0, v, fc.textColor(),
                        new LabelEdge(xs[0], ys[0], xs[1], ys[1], e.width(), Entry.TOP, dTop)),
                        canvasW, labelDecollider, math, shapes);
                }
            }
            if (anchored) {
                // The anchor is minted here, in edge order as before; the group is built after the
                // label pass below has added the edge's label (review 1337).
                edgeGroups.add(tgt);
                edgeAnchors.add(assigner.assign(SirentideRole.EDGE, edgeBaseId(nodes, e), edgeSeq[ei]));
            }
        }
        if (anchored) {
            emitEdgeLabels(shapes, edgeGroups, labelJobs, canvasW, labelDecollider, math);
            for (int ei = 0; ei < edgeGroups.size(); ei++) {
                shapes.add(new Group(edgeAnchors.get(ei), edgeGroups.get(ei)));
            }
        }

        // 2) node boxes (STYLER seam) + 3) centered labels. Each node's box AND label are collected
        // into ONE `<g data-sirentide-role="node">` (emit-order per node index) — the label rides inside
        // its node's group. (The `else` two-pass path is now a never-taken legacy fallback — `anchored`
        // is unconditionally true; kept only so the geometry is trivially auditable side by side.) A
        // node label never extends beyond its own box (box width = label + padding), so the box/label
        // interleave introduces no cross-node z-order change: visually identical, geometry byte-identical.
        if (anchored) {
            for (int i = 0; i < n; i++) {
                List<Shape> ng = new ArrayList<>();
                styler.emitNode(ng, i, vx[i], vy[i], boxW[i], boxH[i], nodes.get(i).shape(),
                    nodeFill[i], nodeStroke[i], nodeStrokeW[i]);
                emitNodeLabel(ng, vx[i] + boxW[i] / 2,
                    labelBaseline(measures[i], vy[i], boxH[i], wrapped[i] == null ? 1 : wrapped[i].length),
                    measures[i], wrapped[i], nodeFill[i], nodeText[i]);
                shapes.add(new Group(
                    assigner.assign(SirentideRole.NODE, nodeBaseId(nodes.get(i)), nodeSeq[i]), ng));
            }
        } else {
            for (int i = 0; i < n; i++) {
                styler.emitNode(shapes, i, vx[i], vy[i], boxW[i], boxH[i], nodes.get(i).shape(),
                    nodeFill[i], nodeStroke[i], nodeStrokeW[i]);
            }
            for (int i = 0; i < n; i++) {
                emitNodeLabel(shapes, vx[i] + boxW[i] / 2,
                    labelBaseline(measures[i], vy[i], boxH[i], wrapped[i] == null ? 1 : wrapped[i].length),
                    measures[i], wrapped[i], nodeFill[i], nodeText[i]);
            }
        }

        // Contain a deep convergent fan (sirentide/523 B1 mode): a STACKED edge label (dy > 0) can be
        // pushed PAST the pre-emit canvasH — nothing bounded the stack against canvas HEIGHT. ONLY when
        // the lowest stacked label actually exceeds the canvas do we grow DOWN to fit it + MARGIN,
        // mirroring the frame/rail grows above (a Math.max to a content bottom). Firing only on genuine
        // overflow is deliberate: a diagram whose stacked labels already fit inside canvasH — and every
        // non-stacking diagram (stackedBottom == NEGATIVE_INFINITY) — keeps its EXACT canvasH, so no
        // non-overflowing diagram moves and every existing golden stays byte-identical.
        if (labelDecollider.stackedBottom() > canvasH) {
            canvasH = labelDecollider.stackedBottom() + MARGIN;
        }

        return new LaidOut(canvasW, canvasH, shapes);
    }

    /// Grow-only size factor for a diamond's actual label ink. A centered rhombus contains a point
    /// iff {@code 2*abs(x)/width + 2*abs(y)/height <= 1}. Bounding the control-point hull is
    /// conservative for the bundled font's quadratic curves. Scaling both box axes by the maximal
    /// normalized bound therefore contains the whole label without shrinking its font. One pixel
    /// of clearance per axis exceeds the glyph/outline coordinate rounding reserve; final dimensions
    /// round outward to the outline's three-decimal precision. Already-fitting boxes stay unchanged.
    private static double diamondLabelScale(double width, double height,
                                             MathLabel.Measured measure, String[] lines) {
        LabelIntervalPacker.Box ink = diamondLabelInk(measure, lines);
        if (ink == null) {
            return 1; // A blank decision has no drawable label to fit.
        }
        int count = lines == null ? 1 : lines.length;
        double baseline = labelBaseline(measure, -height / 2, height, count);
        double rx = Math.max(Math.abs(ink.minX()), Math.abs(ink.maxX()));
        double ry = Math.max(Math.abs(ink.minY() + baseline), Math.abs(ink.maxY() + baseline));
        double scale = 2 * (rx + 1) / width + 2 * (ry + 1) / height;
        if (scale <= 1) {
            return 1;
        }
        if (measure != null && height == NODE_H) {
            // Growing a short math box switches labelBaseline to the centered-math branch.
            // Include that final footprint too; proving only the old 4.2px offset is insufficient.
            double grownBaseline = (measure.ascent() - measure.descent()) / 2;
            ry = Math.max(ry, Math.max(Math.abs(ink.minY() + grownBaseline),
                Math.abs(ink.maxY() + grownBaseline)));
            scale = 2 * (rx + 1) / width + 2 * (ry + 1) / height;
        }
        return scale;
    }

    /// Label bounds relative to its horizontal center and first baseline. Sizing is not emission:
    /// suspend the diagnostics tap while measuring strings, and restore it even on a tag refusal.
    /// The ordinary final emission remains the sole contributor to EmittedText and shape budgets.
    /// Math callbacks were resolved once already; reuse their runs and contractual fragment extents.
    /// As throughout MathLabel, a renderer must honor its declared box; this is not a validator of
    /// arbitrary foreign SVG geometry or transforms.
    private static LabelIntervalPacker.Box diamondLabelInk(MathLabel.Measured measure, String[] lines) {
        boolean suspended = EmittedText.enterPlainRender();
        try {
            LabelIntervalPacker.Box ink = null;
            if (measure != null) {
                double pen = -measure.width() / 2;
                for (MathLabel.Resolved run : measure.runs()) {
                    LabelIntervalPacker.Box part;
                    if (run.fragment() != null) {
                        var fragment = run.fragment();
                        part = new LabelIntervalPacker.Box(pen, -fragment.heightPx(),
                            pen + fragment.widthPx(), fragment.depthPx());
                    } else {
                        part = LabelIntervalPacker.pathBounds(
                            FONT.textPathD(run.text(), pen, 0, LABEL_SIZE));
                    }
                    if (part != null) {
                        ink = ink == null ? part : ink.union(part);
                    }
                    pen += run.advance();
                }
            } else {
                double lineH = FONT.lineHeight(LABEL_SIZE);
                for (int i = 0; i < lines.length; i++) {
                    String line = lines[i];
                    LabelIntervalPacker.Box part = LabelIntervalPacker.pathBounds(FONT.textPathD(
                        line, -FONT.runWidth(line, LABEL_SIZE) / 2, i * lineH, LABEL_SIZE));
                    if (part != null) {
                        ink = ink == null ? part : ink.union(part);
                    }
                }
            }
            return ink;
        } finally {
            EmittedText.exitPlainRender(suspended);
        }
    }

    /// Max wrapped lines for an ordinary node label before the last line ellipsizes — bounds the box height so a
    /// pathologically long label can't grow an enormous box (plan sirentide-label-legibility).
    private static final int WRAP_MAX_LINES = 3;

    /// Word-wrap a plain-text node label to at most {@link #WRAP_MAX_LINES} lines at {@link #MAX_LABEL_W}.
    /// A label that fits one line (or has no spaces) returns a single-element array whose sole element is
    /// the text unchanged — so a short label is byte-identical to the pre-wrap engine. When wrapping
    /// would exceed the line cap, the final line is ellipsized to {@link #MAX_LABEL_W} so overflow still
    /// clips legibly (the old behaviour, now only for the genuinely-too-long tail).
    private static String[] wrapLabel(String raw) {
        java.util.List<String> lines = FONT.measureWrapped(raw, MAX_LABEL_W, LABEL_SIZE).lines();
        if (lines.size() <= WRAP_MAX_LINES) {
            // Ellipsize EACH line to MAX_LABEL_W. `ellipsize` returns the line UNCHANGED when it
            // already fits (FontMetrics:113 — runWidth <= maxWidth ⇒ no-op), so a normal label stays
            // byte-identical; but a single line that measureWrapped could NOT break — a spaceless
            // label (a URL) or a word wider than MAX_LABEL_W has no break point — would otherwise
            // overflow the box unclipped (Confluence review sirentide/159). Clipping every line closes
            // that: word-wrap handles the breakable case, per-line ellipsize backstops the unbreakable.
            String[] out = new String[lines.size()];
            for (int i = 0; i < out.length; i++) {
                out[i] = FONT.ellipsize(lines.get(i), MAX_LABEL_W, LABEL_SIZE);
            }
            return out;
        }
        String[] capped = new String[WRAP_MAX_LINES];
        for (int i = 0; i < WRAP_MAX_LINES - 1; i++) {
            // Same per-line ellipsize backstop for the kept lines (a giant unbreakable word could
            // land on any of them, not just the tail).
            capped[i] = FONT.ellipsize(lines.get(i), MAX_LABEL_W, LABEL_SIZE);
        }
        // Join the overflow tail and ellipsize it so the last line carries as much as fits.
        StringBuilder tail = new StringBuilder(lines.get(WRAP_MAX_LINES - 1));
        for (int i = WRAP_MAX_LINES; i < lines.size(); i++) {
            tail.append(' ').append(lines.get(i));
        }
        capped[WRAP_MAX_LINES - 1] = FONT.ellipsize(tail.toString(), MAX_LABEL_W, LABEL_SIZE);
        return capped;
    }

    /// Emit one node's centered label (glyph paths — never `<text>`) into `tgt`. A node label sits ON
    /// its box, so it fills with the CONTRAST of the box colour (dark on a light box, white on a dark
    /// one). Extracted from the label pass so the anchored (per-node group) and unanchored (flat two-
    /// pass) paths share EXACTLY the same label bytes. `lines` carries the wrapped plain-text lines
    /// (single-element for a fits-one-line label ⇒ byte-identical single GlyphRun); it is null for a
    /// math node, which routes through the {@link MathLabel} seam instead.
    private static void emitNodeLabel(List<Shape> tgt, double cx, double baseline,
                                      MathLabel.Measured measure, String[] lines, String nodeFill,
                                      String textColor) {
        // The label colour: an author classDef `color:` override (plan sirentide-node-edge-styling)
        // wins, else the auto-contrast of the box fill (dark-on-light / white-on-dark) as before. A
        // null override keeps the EXACT legacy `Colors.contrastFill(nodeFill)` → byte-identical.
        String labelFill = textColor != null ? textColor : Colors.contrastFill(nodeFill);
        if (measure != null) {
            MathLabel.emit(measure, cx - measure.width() / 2, baseline,
                labelFill, LABEL_SIZE, FONT, tgt);
        } else if (lines.length == 1) {
            // Single line: the EXACT legacy path — one GlyphRun at the shared baseline (byte-identical).
            double w = FONT.runWidth(lines[0], LABEL_SIZE);
            String d = FONT.textPathD(lines[0], cx - w / 2, baseline, LABEL_SIZE);
            if (!d.isBlank()) {
                tgt.add(new GlyphRun(d, labelFill));
            }
        } else {
            // Multi-line: `baseline` is the FIRST line's baseline (top-anchored by labelBaseline for a
            // grown box); each subsequent line drops one lineHeight. Each line centered on cx.
            double lineH = FONT.lineHeight(LABEL_SIZE);
            String fill = labelFill;
            for (int k = 0; k < lines.length; k++) {
                double w = FONT.runWidth(lines[k], LABEL_SIZE);
                String d = FONT.textPathD(lines[k], cx - w / 2, baseline + k * lineH, LABEL_SIZE);
                if (!d.isBlank()) {
                    tgt.add(new GlyphRun(d, fill));
                }
            }
        }
    }

    /// The label baseline y for a node whose box top is `boxTop` and (possibly grown) height `boxH`.
    /// A GROWN math box (`boxH != NODE_H`, only reachable for a tall multi-row fragment) centers the
    /// fragment ink in the box via {@link MathLabel#baselineInBox}; every other node — plain text,
    /// short inline math, a fixed-height box — keeps the EXACT legacy formula (`top + NODE_H/2 +
    /// LABEL_SIZE*0.35`), so its bytes are unchanged. Shared by TD + LR, anchored + legacy paths.
    private static double labelBaseline(MathLabel.Measured measure, double boxTop, double boxH, int lines) {
        if (measure != null && boxH != NODE_H) {
            return MathLabel.baselineInBox(measure, boxTop, boxH);
        }
        // Center a stack of `lines` text rows in the box: the first row's baseline. For lines==1 and
        // boxH==NODE_H this reduces to `boxTop + NODE_H/2 + LABEL_SIZE*0.35` — the exact legacy formula,
        // so a single-line node is byte-identical. For a grown multi-line box the whole block centers.
        double lineH = FONT.lineHeight(LABEL_SIZE);
        return boxTop + boxH / 2 - (lines - 1) * lineH / 2 + LABEL_SIZE * 0.35;
    }

    /// Full per-VERTEX heights: `boxH` for the real nodes `[0,n)`, `NODE_H` for every virtual waypoint
    /// `[n,vTotal)` (a waypoint is always a thin fixed-height slot). Lets the TD/LR passes grow a layer
    /// band / column slot to its tallest real member while a waypoint's centre stays a NODE_H slot.
    private static double[] fullHeights(int n, int vTotal, double[] boxH) {
        double[] f = new double[vTotal];
        for (int i = 0; i < vTotal; i++) {
            f[i] = i < n ? boxH[i] : NODE_H;
        }
        return f;
    }

    /// The stacked height of one LR column: the sum of its members' (possibly grown) heights plus a
    /// NODE_GAP between each. An empty column is 0; an all-fixed column of `cnt` members reduces to
    /// `cnt*NODE_H + (cnt-1)*NODE_GAP` (the pre-growth formula), so an all-fixed LR chart is unchanged.
    private static double columnStackH(List<Integer> col, double[] boxHFull) {
        if (col.isEmpty()) {
            return 0;
        }
        double sum = (col.size() - 1) * NODE_GAP;
        for (int idx : col) {
            sum += boxHFull[idx];
        }
        return sum;
    }

    /// The `data-sirentide-id` base for a NODE: its human label (SANITIZED downstream), so a label
    /// with spaces/symbols yields a legal id and two same-label nodes get uniquified. Falls back to the
    /// DSL id when the label is blank (never the case for a real flowchart node; defensive).
    private static String nodeBaseId(FlowNode node) {
        String label = node.label();
        return label != null && !label.isBlank() ? label : node.id();
    }

    /// The `data-sirentide-id` base for an EDGE: `<fromId>-<toId>` from the endpoint node DSL ids —
    /// stable, always present, and narratable ("A-B"). Uniquified downstream for parallel edges.
    private static String edgeBaseId(List<FlowNode> nodes, Edge e) {
        return nodes.get(e.u()).id() + "-" + nodes.get(e.v()).id();
    }

    /// LEFT-RIGHT geometry: layers become COLUMNS, flow runs left→right. A full mirror of the TD
    /// pass with the axes swapped — columns (not rows), vertical centering within the tallest column,
    /// forward edges out the RIGHT side into the next column's LEFT side, and back-edges detouring
    /// through horizontal lanes BELOW the content (mirror of TD's right-side vertical lanes). The
    /// diamond path is untouched: its left/right vertices already land on the LR side anchors. Long
    /// forward edges route through the SAME virtual waypoints (computed direction-independently); only
    /// the coordinates differ.
    private static LaidOut layoutLr(Flowchart fc, List<FlowNode> nodes, int n, int layerCount,
                                    Routing rt, double[] boxW, double[] boxH, String[] labels,
                                    String[][] wrapped, String[] nodeFill, String[] nodeStroke,
                                    double[] nodeStrokeW, String[] nodeText, List<Edge> edges,
                                    boolean[] isBack, NodeStyler styler, MathLabel.Measured[] measures,
                                    MathFragmentRenderer math, boolean anchored) {
        // Full per-VERTEX heights (real nodes + virtual waypoints); a tall multi-row math node grows
        // its slot in the column stack, a waypoint stays NODE_H. All-fixed columns → byte-identical.
        double[] boxHFull = fullHeights(n, rt.vTotal, boxH);
        // -- columns: colW[L] = widest slot (real box or virtual) in layer L; colX marches left→right.
        double[] colW = new double[layerCount];
        for (int L = 0; L < layerCount; L++) {
            double w = 0;
            for (int idx : rt.order.get(L)) {
                w = Math.max(w, rt.vWidth[idx]);
            }
            colW[L] = w;
        }
        double[] colX = new double[layerCount];
        double maxColumnStackH = 0;   // tallest column's stacked height → the vertical-centering datum
        for (int L = 0; L < layerCount; L++) {
            colX[L] = L == 0 ? MARGIN : colX[L - 1] + colW[L - 1] + LAYER_GAP;
            maxColumnStackH = Math.max(maxColumnStackH, columnStackH(rt.order.get(L), boxHFull));
        }
        double contentW = (layerCount == 0 ? MARGIN : colX[layerCount - 1] + colW[layerCount - 1]) + MARGIN;
        double contentH = maxColumnStackH + 2 * MARGIN;

        // Assign coordinates: within a column, vertices stack top→down in barycenter order, and the
        // whole stack is CENTERED VERTICALLY on the tallest column (mirror of TD's per-row horizontal
        // centering). Each vertex is centered horizontally within its column's width. Real + virtual
        // share vx/vy; a virtual's waypoint POINT is its slot centre.
        double[] vx = new double[rt.vTotal];
        double[] vy = new double[rt.vTotal];
        for (int L = 0; L < layerCount; L++) {
            List<Integer> col = rt.order.get(L);
            double stackH = columnStackH(col, boxHFull);
            double startY = (contentH - stackH) / 2;
            double cursor = startY;
            for (int idx : col) {
                vx[idx] = colX[L] + (colW[L] - rt.vWidth[idx]) / 2;
                vy[idx] = cursor;
                cursor += boxHFull[idx] + NODE_GAP;
            }
        }

        // -- subgraph cluster frames (drawn UNDER everything). Same shift/grow discipline as the TD
        // path: empty for a cluster-free chart (offX/offY = 0 → byte-identical); a top/left-escaping
        // frame shifts every vertex right/down and the canvas grows to fit.
        // id → index for member lookup (LR builds no `index` map of its own — rebuild the small one).
        Map<String, Integer> lrIndex = new HashMap<>();
        for (int i = 0; i < n; i++) {
            lrIndex.put(nodes.get(i).id(), i);
        }
        // Pack DISCONNECTED components apart (plan ffee1a55) BEFORE frames: LR separates them along Y
        // (components stack vertically). Single-component / already-clear → byte-identical.
        double packedBottom = packDisconnectedComponents(true, n, lrIndex, fc.clusters(), edges, isBack,
            rt, vx, vy, boxW, boxH);
        // Back-edge lane placement is COMPONENT-LOCAL ({@link #backEdgeLanes}) and reads the PACKED
        // coordinates, so it must sit after the packer: a packed component's below-content lanes
        // translate with it (pre-fix the global `contentH - MARGIN` base left them where the component
        // USED to be — the packed cycle's back edge collapsed onto its forward edge). Single component
        // → the exact pre-fix global-base math (bit-identical).
        BackLanes lanes = backEdgeLanes(true, n, lrIndex, fc.clusters(), edges, isBack, rt,
            vx, vy, boxW, boxH, contentH);
        List<ClusterFrame> frames = buildClusterFrames(fc.clusters(), lrIndex, vx, vy, boxW, boxH);
        double offX = 0;
        double offY = 0;
        for (ClusterFrame f : frames) {
            offX = Math.max(offX, MARGIN - f.left());
            offY = Math.max(offY, MARGIN - f.top());
        }
        if (offX > 0 || offY > 0) {
            for (int i = 0; i < rt.vTotal; i++) {
                vx[i] += offX;
                vy[i] += offY;
            }
            frames = buildClusterFrames(fc.clusters(), lrIndex, vx, vy, boxW, boxH);
        }
        double maxFrameRight = 0;
        double maxFrameBottom = 0;
        for (ClusterFrame f : frames) {
            maxFrameRight = Math.max(maxFrameRight, f.right());
            maxFrameBottom = Math.max(maxFrameBottom, f.bottom());
        }

        // Back-edges route through horizontal LANES reserved BELOW their component (mirror of TD's
        // right-side vertical lanes); a labeled back-edge's label sits just below its lane, so the
        // canvas grows DOWNWARD to fit the deepest component-local lane stack + label (canvasReach ==
        // the pre-fix `contentH + backCount·BACK_LANE_GAP + maxLabel` for a single component).
        double canvasW = contentW;
        double canvasH = lanes.canvasReach();
        canvasW = Math.max(canvasW + offX, maxFrameRight + MARGIN);
        canvasH = Math.max(canvasH + offY, maxFrameBottom + MARGIN);
        // Grow to contain a component packed past the natural content DOWNWARD (a free-node component
        // has no frame, so maxFrameBottom would miss it). packedBottom is pre-escape-shift, so add offY.
        // No-ops (NEGATIVE_INFINITY) when nothing was packed → byte-identical.
        if (packedBottom > Double.NEGATIVE_INFINITY) {
            canvasH = Math.max(canvasH, packedBottom + offY + MARGIN);
        }

        // Node fills as obstacles for the back-edge rail detour (plan e7144b77 #1), coordinates final here.
        List<double[]> obstacles = nodeObstacles(n, vx, vy, boxW, boxH);
        // Per-diagram convergent-edge label de-collision (plan ea20153b part 2; LR transpose of TD).
        LabelDecollider labelDecollider = new LabelDecollider(obstacles);
        // Pre-pass (review sir297): derive every back-edge's detour rail x FIRST and GROW the canvas
        // RIGHT so a rail forced past the current content edge stays contained (LR transpose of the TD
        // grow; a rail is never routed left of MARGIN). Done BEFORE the cluster frames emit because they
        // read canvasW. clearRailX is a pure function of the attach point + obstacles, so the emit pass
        // recomputes identical values. railMaxX stays 0 for a chart with no detour → byte-identical.
        double railMaxX = 0;
        for (int ei = 0; ei < edges.size(); ei++) {
            if (!isBack[ei]) {
                continue;
            }
            Edge e = edges.get(ei);
            int u = e.u();
            int v = e.v();
            double laneY = lanes.base()[ei] + offY + BACK_LANE_GAP * lanes.k()[ei];
            double approachY = e.arrow() ? vy[v] + boxH[v] + ARROW_LEN : vy[v] + boxH[v];
            railMaxX = Math.max(railMaxX,
                clearRailX(vx[u] + boxW[u] / 2, vy[u] + boxH[u], laneY, obstacles, u, v));
            railMaxX = Math.max(railMaxX,
                clearRailX(vx[v] + boxW[v] / 2, approachY, laneY, obstacles, u, v));
        }
        canvasW = Math.max(canvasW, railMaxX + MARGIN);

        // -- emit order (readability + containment audit): cluster frames under edges, edges under
        // nodes, then boxes, then labels.
        List<Shape> shapes = new ArrayList<>();
        // Mirror TD: cluster frames, edges, and nodes share one page-local id/seq namespace.
        AnchorAssigner assigner = new AnchorAssigner();
        for (ClusterFrame f : frames) {
            emitClusterFrame(shapes, f, canvasW, assigner);
        }
        String textColor = fc.textColor();

        // 1) edges. forward = right-middle → left-middle straight line (or a POLYLINE through waypoint
        // centres) + a triangle arrowhead on the FINAL segment; back = a detour DOWN out the source's
        // bottom, along a lane below the content, UP into the target's bottom with an up arrowhead.
        // Per-diagram anchor factory (mirror of TD): clusters first (internal counter), then edges/nodes
        // in READING order continuing the counter from C — same decoupling as the TD path; ids stay in
        // emit order, only seq moves.
        int[][] ord = readingOrderSeq(n, edges, frames.size());
        int[] nodeSeq = ord[0];
        int[] edgeSeq = ord[1];
        // Mirror TD: edge shape lists, anchors and labels wait for the label pass (review 1337).
        List<List<Shape>> edgeGroups = new ArrayList<>();
        List<Anchor> edgeAnchors = new ArrayList<>();
        List<EdgeLabelJob> labelJobs = new ArrayList<>();
        for (int ei = 0; ei < edges.size(); ei++) {
            Edge e = edges.get(ei);
            int u = e.u();
            int v = e.v();
            // Anchored → collect into `tgt`, wrap in one `<g>`; else `tgt` IS the flat list (byte-identical).
            List<Shape> tgt = anchored ? new ArrayList<>() : shapes;
            if (isBack[ei]) {
                // The lane base tracks the (possibly cluster-shifted, packed) COMPONENT (offY is 0 for
                // a cluster-free chart and the base equals contentH - MARGIN for a single component, so
                // the byte-identical bake holds).
                double laneY = lanes.base()[ei] + offY + BACK_LANE_GAP * lanes.k()[ei];
                double sx = vx[u] + boxW[u] / 2;       // source bottom-middle
                double sy = vy[u] + boxH[u];
                double tx = vx[v] + boxW[v] / 2;        // target bottom-middle
                double ty = vy[v] + boxH[v];
                double approachY = e.arrow() ? ty + ARROW_LEN : ty;   // where the up-in rail ends
                // Detour each mid-width rail sideways into the clear inter-column gap iff it slices a
                // same-column node's fill (plan e7144b77 #1; LR transpose of the TD detour). Clear
                // rails keep railX==attach → byte-identical emission.
                double railXs = clearRailX(sx, sy, laneY, obstacles, u, v);
                double railXt = clearRailX(tx, approachY, laneY, obstacles, u, v);
                if (railXs != sx) {
                    emitEdgeLine(tgt, sx, sy, railXs, sy, e.style(), e.stroke(), e.width());  // connector along the source's own bottom edge (clear)
                }
                emitEdgeLine(tgt, railXs, sy, railXs, laneY, e.style(), e.stroke(), e.width());    // down out (in the gap)
                emitEdgeLine(tgt, railXs, laneY, railXt, laneY, e.style(), e.stroke(), e.width()); // along the lane
                emitEdgeLine(tgt, railXt, laneY, railXt, approachY, e.style(), e.stroke(), e.width()); // up in (in the gap)
                if (railXt != tx) {
                    emitEdgeLine(tgt, railXt, approachY, tx, approachY, e.style(), e.stroke(), e.width()); // connector to the target attach x (clear)
                }
                if (e.arrow()) {
                    // Up-pointing arrowhead, tip on the target's bottom edge (unchanged).
                    String bd = "M " + fmt(tx) + " " + fmt(ty)
                        + " L " + fmt(tx - ARROW_HALF_W) + " " + fmt(ty + ARROW_LEN)
                        + " L " + fmt(tx + ARROW_HALF_W) + " " + fmt(ty + ARROW_LEN)
                        + " Z";
                    tgt.add(new Path(bd, e.stroke()));
                }
                // Edge label: just below the lane's horizontal run (the canvas was grown for it).
                // Its own edge (plan 8657189c) is that run; the edge enters the target's bottom.
                edgeLabel(anchored, labelJobs, new EdgeLabelJob(ei, tgt, e.label(), (sx + tx) / 2,
                    laneY + EDGE_LABEL_GAP + EDGE_LABEL_SIZE * 0.7, false, v, textColor,
                    new LabelEdge(railXs, laneY, railXt, laneY, e.width(), Entry.BOTTOM, ty)),
                    canvasW, labelDecollider, math, shapes);
            } else {
                int[] chain = rt.chain.get(ei);
                double sx = vx[u] + boxW[u];             // source right-middle
                double sy = vy[u] + boxH[u] / 2;
                double tx = vx[v];                        // target left-middle
                double ty = vy[v] + boxH[v] / 2;
                if (chain.length == 2) {
                    // Straight span-1 edge. SOLID+arrow is byte-for-byte the original LR emission; the
                    // STYLE routes the line through emitEdgeLine and an OPEN edge omits the arrowhead.
                    double dx = tx - sx;
                    double dy = ty - sy;
                    double len = Math.hypot(dx, dy);
                    if (Double.isFinite(len) && len >= 1e-6) {
                        double ux = dx / len;
                        double uy = dy / len;
                        double endX;
                        double endY;
                        if (e.arrow()) {
                            // Arrowhead: tip at the dst anchor, base ARROW_LEN back along the edge.
                            double baseX = tx - ARROW_LEN * ux;
                            double baseY = ty - ARROW_LEN * uy;
                            double px = -uy;   // unit perpendicular
                            double py = ux;
                            emitEdgeLine(tgt, sx, sy, baseX, baseY, e.style(), e.stroke(), e.width());
                            String d = "M " + fmt(tx) + " " + fmt(ty)
                                + " L " + fmt(baseX + ARROW_HALF_W * px) + " " + fmt(baseY + ARROW_HALF_W * py)
                                + " L " + fmt(baseX - ARROW_HALF_W * px) + " " + fmt(baseY - ARROW_HALF_W * py)
                                + " Z";
                            tgt.add(new Path(d, e.stroke()));
                            endX = baseX;
                            endY = baseY;
                        } else {
                            // OPEN link: the line runs to the dst anchor itself, NO arrowhead path.
                            emitEdgeLine(tgt, sx, sy, tx, ty, e.style(), e.stroke(), e.width());
                            endX = tx;
                            endY = ty;
                        }
                        // Edge label: on the OUTSIDE of the edge at its midpoint (transpose of TD) — an
                        // edge going DOWN sits BELOW the midpoint, one going UP or flat sits ABOVE it.
                        double lblY = dy > 0
                            ? (sy + endY) / 2 + EDGE_LABEL_GAP + EDGE_LABEL_SIZE * 0.7
                            : (sy + endY) / 2 - EDGE_LABEL_GAP - EDGE_LABEL_SIZE * 0.35;
                        edgeLabel(anchored, labelJobs, new EdgeLabelJob(ei, tgt, e.label(), (sx + endX) / 2,
                            lblY, false, v, textColor, new LabelEdge(sx, sy, endX, endY, e.width(), Entry.LEFT, tx)),
                            canvasW, labelDecollider, math, shapes);
                    }
                    // else degenerate — skip; the (possibly empty) group still emits so seq stays aligned.
                } else {
                    // LONG edge: POLYLINE right-anchor → waypoint centres → left-anchor, head on the last.
                    int k = chain.length;
                    double[] xs = new double[k];
                    double[] ys = new double[k];
                    xs[0] = sx;
                    ys[0] = sy;
                    for (int j = 1; j < k - 1; j++) {
                        int w = chain[j];
                        xs[j] = vx[w] + rt.vWidth[w] / 2;
                        ys[j] = vy[w] + NODE_H / 2;
                    }
                    xs[k - 1] = tx;
                    ys[k - 1] = ty;
                    emitPolyline(tgt, xs, ys, e.style(), e.arrow(), e.stroke(), e.width());
                    // Edge label anchors on the FIRST segment's midpoint (LR outside rule + clamp).
                    double lblY = (ys[1] - ys[0]) > 0
                        ? (ys[0] + ys[1]) / 2 + EDGE_LABEL_GAP + EDGE_LABEL_SIZE * 0.7
                        : (ys[0] + ys[1]) / 2 - EDGE_LABEL_GAP - EDGE_LABEL_SIZE * 0.35;
                    edgeLabel(anchored, labelJobs, new EdgeLabelJob(ei, tgt, e.label(), (xs[0] + xs[1]) / 2,
                        lblY, false, v, textColor, new LabelEdge(xs[0], ys[0], xs[1], ys[1], e.width(), Entry.LEFT, tx)),
                        canvasW, labelDecollider, math, shapes);
                }
            }
            if (anchored) {
                // The anchor is minted here, in edge order as before; the group is built after the
                // label pass below has added the edge's label (review 1337).
                edgeGroups.add(tgt);
                edgeAnchors.add(assigner.assign(SirentideRole.EDGE, edgeBaseId(nodes, e), edgeSeq[ei]));
            }
        }
        if (anchored) {
            emitEdgeLabels(shapes, edgeGroups, labelJobs, canvasW, labelDecollider, math);
            for (int ei = 0; ei < edgeGroups.size(); ei++) {
                shapes.add(new Group(edgeAnchors.get(ei), edgeGroups.get(ei)));
            }
        }

        // 2) node boxes (STYLER seam) + 3) centered labels. One `<g role="node">` per node (box + label
        // together); the `else` two-pass path is the never-taken legacy fallback (anchored is always
        // true now). See the TD path for the geometry-unchanged rationale.
        if (anchored) {
            for (int i = 0; i < n; i++) {
                List<Shape> ng = new ArrayList<>();
                styler.emitNode(ng, i, vx[i], vy[i], boxW[i], boxH[i], nodes.get(i).shape(),
                    nodeFill[i], nodeStroke[i], nodeStrokeW[i]);
                emitNodeLabel(ng, vx[i] + boxW[i] / 2,
                    labelBaseline(measures[i], vy[i], boxH[i], wrapped[i] == null ? 1 : wrapped[i].length),
                    measures[i], wrapped[i], nodeFill[i], nodeText[i]);
                shapes.add(new Group(
                    assigner.assign(SirentideRole.NODE, nodeBaseId(nodes.get(i)), nodeSeq[i]), ng));
            }
        } else {
            for (int i = 0; i < n; i++) {
                styler.emitNode(shapes, i, vx[i], vy[i], boxW[i], boxH[i], nodes.get(i).shape(),
                    nodeFill[i], nodeStroke[i], nodeStrokeW[i]);
            }
            for (int i = 0; i < n; i++) {
                emitNodeLabel(shapes, vx[i] + boxW[i] / 2,
                    labelBaseline(measures[i], vy[i], boxH[i], wrapped[i] == null ? 1 : wrapped[i].length),
                    measures[i], wrapped[i], nodeFill[i], nodeText[i]);
            }
        }

        // Contain a deep convergent fan (sirentide/523 B1 mode): a STACKED edge label (dy > 0) can be
        // pushed PAST the pre-emit canvasH — nothing bounded the stack against canvas HEIGHT. ONLY when
        // the lowest stacked label actually exceeds the canvas do we grow DOWN to fit it + MARGIN,
        // mirroring the frame/rail grows above (a Math.max to a content bottom). Firing only on genuine
        // overflow is deliberate: a diagram whose stacked labels already fit inside canvasH — and every
        // non-stacking diagram (stackedBottom == NEGATIVE_INFINITY) — keeps its EXACT canvasH, so no
        // non-overflowing diagram moves and every existing golden stays byte-identical.
        if (labelDecollider.stackedBottom() > canvasH) {
            canvasH = labelDecollider.stackedBottom() + MARGIN;
        }

        return new LaidOut(canvasW, canvasH, shapes);
    }

    /// The Sugiyama result shared by TD + LR: the barycenter-ordered layers of ALL vertices (real +
    /// virtual), a per-vertex slot width, the total vertex count, and each edge's routing chain
    /// (`[u, w1, …, wk, v]`; length 2 for a straight span-1 edge; unused/`[u,v]` for a back-edge).
    private record Routing(List<List<Integer>> order, double[] vWidth, int vTotal, List<int[]> chain) {}

    /// Split long forward edges into virtual-waypoint chains, then barycenter-order every layer.
    private static Routing route(int n, List<Edge> edges, boolean[] isBack, int[] layer,
                                 int layerCount, double[] boxW, List<List<Integer>> byLayer) {
        // 1) build chains + mint virtual vertices (ids ≥ n), one per layer a forward edge SKIPS.
        List<int[]> chain = new ArrayList<>(edges.size());
        List<Integer> virtualLayer = new ArrayList<>();   // layer of virtual (n + k)
        int vNext = n;
        for (int ei = 0; ei < edges.size(); ei++) {
            Edge e = edges.get(ei);
            if (isBack[ei]) {
                chain.add(new int[] {e.u(), e.v()});   // back-edge: not routed through waypoints
                continue;
            }
            int lu = layer[e.u()];
            int lv = layer[e.v()];
            if (lv - lu <= 1) {
                chain.add(new int[] {e.u(), e.v()});
                continue;
            }
            int[] c = new int[lv - lu + 1];
            c[0] = e.u();
            for (int L = lu + 1; L < lv; L++) {
                int vid = vNext++;
                virtualLayer.add(L);
                c[L - lu] = vid;
            }
            c[lv - lu] = e.v();
            chain.add(c);
        }
        int vTotal = vNext;

        double[] vWidth = new double[vTotal];
        int[] vLayer = new int[vTotal];
        for (int i = 0; i < n; i++) {
            vWidth[i] = boxW[i];
            vLayer[i] = layer[i];
        }
        for (int k = 0; k < virtualLayer.size(); k++) {
            int vid = n + k;
            vWidth[vid] = VIRTUAL_W;
            vLayer[vid] = virtualLayer.get(k);
        }

        // 2) initial order = real nodes (first-seen, from byLayer) then virtuals appended in mint order.
        List<List<Integer>> order = new ArrayList<>();
        for (int L = 0; L < layerCount; L++) {
            order.add(new ArrayList<>(byLayer.get(L)));
        }
        for (int vid = n; vid < vTotal; vid++) {
            order.get(vLayer[vid]).add(vid);
        }

        // 3) adjacency between consecutive-layer vertices, from chain links only (back-edges excluded
        // from the sweeps — they keep their lanes). up[b] = neighbours a layer ABOVE; down[a] = below.
        List<List<Integer>> up = new ArrayList<>();
        List<List<Integer>> down = new ArrayList<>();
        for (int i = 0; i < vTotal; i++) {
            up.add(new ArrayList<>());
            down.add(new ArrayList<>());
        }
        for (int ei = 0; ei < edges.size(); ei++) {
            if (isBack[ei]) {
                continue;
            }
            int[] c = chain.get(ei);
            for (int j = 0; j + 1 < c.length; j++) {
                down.get(c[j]).add(c[j + 1]);
                up.get(c[j + 1]).add(c[j]);
            }
        }

        // 4) barycenter sweeps (down, up, down, up). A STABLE sort keeps first-seen order on ties.
        int[] pos = new int[vTotal];
        for (List<Integer> row : order) {
            for (int p = 0; p < row.size(); p++) {
                pos[row.get(p)] = p;
            }
        }
        for (int sweep = 0; sweep < SWEEP_PASSES; sweep++) {
            if (sweep % 2 == 0) {
                for (int L = 1; L < layerCount; L++) {
                    sortLayerByBarycenter(order.get(L), up, pos);
                }
            } else {
                for (int L = layerCount - 2; L >= 0; L--) {
                    sortLayerByBarycenter(order.get(L), down, pos);
                }
            }
        }

        return new Routing(order, vWidth, vTotal, chain);
    }

    /// Re-order one layer by the barycenter (mean neighbour position) of each vertex against the
    /// just-fixed adjacent layer. A vertex with no neighbour keeps its current slot (key = current
    /// index), so it never jumps. A STABLE sort resolves equal barycenters to the prior (ultimately
    /// first-seen) order — the determinism the byte-goldens require. `pos` is refreshed for this layer.
    private static void sortLayerByBarycenter(List<Integer> row, List<List<Integer>> neighbors,
                                              int[] pos) {
        if (row.size() > 1) {
            Map<Integer, Double> key = new HashMap<>();
            for (int p = 0; p < row.size(); p++) {
                int v = row.get(p);
                List<Integer> nb = neighbors.get(v);
                double k;
                if (nb.isEmpty()) {
                    k = p;                       // no neighbour → keep the current slot
                } else {
                    double sum = 0;
                    for (int u : nb) {
                        sum += pos[u];
                    }
                    k = sum / nb.size();
                }
                key.put(v, k);
            }
            row.sort((a, b) -> Double.compare(key.get(a), key.get(b)));   // stable (TimSort)
        }
        for (int p = 0; p < row.size(); p++) {
            pos[row.get(p)] = p;
        }
    }

    /// Emit a routed polyline honouring the edge STYLE + arrow: every segment but the last through
    /// {@link #emitEdgeLine} (dotted = dashed pieces, thick = wider, SOLID+arrow = byte-for-byte the
    /// original {@link Line} emission), then — when `arrow` — the final segment truncated at the arrow
    /// base with a triangle arrowhead at its tip (reuses the straight-edge arrowhead math), or — when
    /// OPEN — the final segment simply run to the tip with no head. Points are (xs[i], ys[i]); the arrow
    /// points into (xs[last], ys[last]).
    private static void emitPolyline(List<Shape> shapes, double[] xs, double[] ys,
                                     EdgeStyle style, boolean arrow, String stroke, double width) {
        int last = xs.length - 1;
        for (int j = 0; j < last - 1; j++) {
            emitEdgeLine(shapes, xs[j], ys[j], xs[j + 1], ys[j + 1], style, stroke, width);
        }
        double px0 = xs[last - 1];
        double py0 = ys[last - 1];
        double tx = xs[last];
        double ty = ys[last];
        if (!arrow) {
            emitEdgeLine(shapes, px0, py0, tx, ty, style, stroke, width);   // OPEN edge — final segment, no head
            return;
        }
        double dx = tx - px0;
        double dy = ty - py0;
        double len = Math.hypot(dx, dy);
        if (!Double.isFinite(len) || len < 1e-6) {
            emitEdgeLine(shapes, px0, py0, tx, ty, style, stroke, width);   // degenerate — no head
            return;
        }
        double ux = dx / len;
        double uy = dy / len;
        double baseX = tx - ARROW_LEN * ux;
        double baseY = ty - ARROW_LEN * uy;
        double px = -uy;   // unit perpendicular
        double py = ux;
        emitEdgeLine(shapes, px0, py0, baseX, baseY, style, stroke, width);
        String d = "M " + fmt(tx) + " " + fmt(ty)
            + " L " + fmt(baseX + ARROW_HALF_W * px) + " " + fmt(baseY + ARROW_HALF_W * py)
            + " L " + fmt(baseX - ARROW_HALF_W * px) + " " + fmt(baseY - ARROW_HALF_W * py)
            + " Z";
        shapes.add(new Path(d, stroke));
    }

    /// The per-node obstacle rectangles `[x, y, w, h]` (indexed by node index, virtual waypoints
    /// EXCLUDED — a thin waypoint slot is never a fill to avoid), used by the back-edge rail-detour to
    /// treat node boxes as obstacles. Built once per layout pass after coordinates settle (post
    /// cluster-shift), so the rects match what actually draws.
    private static List<double[]> nodeObstacles(int n, double[] vx, double[] vy, double[] boxW,
                                                double[] boxH) {
        List<double[]> boxes = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            boxes.add(new double[] {vx[i], vy[i], boxW[i], boxH[i]});
        }
        return boxes;
    }

    /// True if segment (x1,y1)-(x2,y2) crosses any obstacle box OTHER than `exclU`/`exclV` (the edge's
    /// own endpoints), each box inflated/shrunk by `inset` (positive shrinks to the interior for the
    /// crossing test; negative GROWS it so a detour target clears the fill with margin).
    private static boolean segCrossesBoxes(double x1, double y1, double x2, double y2,
                                           List<double[]> boxes, int exclU, int exclV, double inset) {
        for (int i = 0; i < boxes.size(); i++) {
            if (i == exclU || i == exclV) {
                continue;
            }
            double[] b = boxes.get(i);
            if (segIntersectsRect(x1, y1, x2, y2,
                b[0] + inset, b[1] + inset, b[0] + b[2] - inset, b[1] + b[3] - inset)) {
                return true;
            }
        }
        return false;
    }

    /// Candidate detour coordinates DERIVED FROM THE OBSTACLE EXTENTS (review sir297): for every
    /// non-endpoint box, the coordinate just BEFORE its low edge and just AFTER its high edge — grown by
    /// {@link #RAIL_CLEARANCE} — along the axis of interest (`vertical` = box top/bottom → y candidates
    /// for the TD horizontal rail; else box left/right → x candidates for the LR vertical rail). These
    /// are exactly the clear gaps BETWEEN the boxes plus the regions just beyond the outermost box (the
    /// smallest/largest candidate), so a coordinate whose rail clears every fill provably exists — the
    /// derivation never has to return the known-colliding attach coordinate. Sorted nearest-to-`attach`
    /// first, ties broken toward the SMALLER coordinate (above/left before below/right) — deterministic.
    private static List<Double> railCandidates(double attach, List<double[]> boxes,
                                               int exclU, int exclV, boolean vertical) {
        List<Double> out = new ArrayList<>(boxes.size() * 2);
        for (int i = 0; i < boxes.size(); i++) {
            if (i == exclU || i == exclV) {
                continue;
            }
            double[] b = boxes.get(i);
            double lo = vertical ? b[1] : b[0];
            double hi = vertical ? b[1] + b[3] : b[0] + b[2];
            out.add(lo - RAIL_CANDIDATE_PAD);
            out.add(hi + RAIL_CANDIDATE_PAD);
        }
        out.sort((a, c) -> {
            double da = Math.abs(a - attach);
            double dc = Math.abs(c - attach);
            int byDist = Double.compare(da, dc);
            return byDist != 0 ? byDist : Double.compare(a, c);
        });
        return out;
    }

    /// The y at which a TD back-edge's HORIZONTAL rail from a node (`attachX`,`attachY`) out to the
    /// vertical lane at `laneX` crosses no non-endpoint node fill. Returns `attachY` unchanged when the
    /// straight rail is already clear (byte-identical to the pre-fix bake). Otherwise picks the nearest
    /// obstacle-extent-derived y ({@link #railCandidates}) whose horizontal rail AND the short vertical
    /// connector back to the attach point both clear every OTHER box by {@link #RAIL_CLEARANCE} — a
    /// clear rail always exists (route beyond the outermost box), so this NEVER returns the colliding
    /// `attachY` (review sir297); the caller has grown the canvas so a below-content y stays contained.
    /// A y above the top MARGIN is rejected (that would need a global shift, not a grow). The rail
    /// invariant is absolute: if some candidate's rail is clear but its connector is not (not observed
    /// in practice), the nearest rail-clear y is returned rather than the proven-colliding straight rail.
    private static double clearRailY(double attachX, double attachY, double laneX,
                                     List<double[]> boxes, int u, int v) {
        if (!segCrossesBoxes(attachX, attachY, laneX, attachY, boxes, u, v, RAIL_OBSTACLE_INSET)) {
            return attachY;
        }
        double railOnly = Double.NaN;   // nearest y whose RAIL is clear (rail-invariant last resort)
        for (double y : railCandidates(attachY, boxes, u, v, true)) {
            if (y < MARGIN) {
                continue;   // never route above the top margin (a grow adds room below, not above)
            }
            if (segCrossesBoxes(attachX, y, laneX, y, boxes, u, v, -RAIL_CLEARANCE)) {
                continue;   // the horizontal rail itself still slices a fill — reject
            }
            if (Double.isNaN(railOnly)) {
                railOnly = y;
            }
            if (!segCrossesBoxes(attachX, attachY, attachX, y, boxes, u, v, -RAIL_CLEARANCE)) {
                return y;   // rail AND connector clear — the derived detour
            }
        }
        return Double.isNaN(railOnly) ? attachY : railOnly;
    }

    /// The LR transpose of {@link #clearRailY}: the x at which a back-edge's VERTICAL rail from a node
    /// (`attachX`,`attachY`) down to the horizontal lane at `laneY` clears every non-endpoint fill.
    /// Returns `attachX` unchanged when already clear (byte-identical); else the nearest obstacle-extent-
    /// derived x whose vertical rail + horizontal connector clear the boxes. A clear rail always exists
    /// (route beyond the outermost box), so this NEVER returns the colliding `attachX`; the caller grew
    /// the canvas so a past-content x stays contained. Same rail-invariant last resort as the TD twin.
    private static double clearRailX(double attachX, double attachY, double laneY,
                                     List<double[]> boxes, int u, int v) {
        if (!segCrossesBoxes(attachX, attachY, attachX, laneY, boxes, u, v, RAIL_OBSTACLE_INSET)) {
            return attachX;
        }
        double railOnly = Double.NaN;
        for (double x : railCandidates(attachX, boxes, u, v, false)) {
            if (x < MARGIN) {
                continue;   // never route left of the margin (a grow adds room to the right)
            }
            if (segCrossesBoxes(x, attachY, x, laneY, boxes, u, v, -RAIL_CLEARANCE)) {
                continue;   // the vertical rail itself still slices a fill — reject
            }
            if (Double.isNaN(railOnly)) {
                railOnly = x;
            }
            if (!segCrossesBoxes(attachX, attachY, x, attachY, boxes, u, v, -RAIL_CLEARANCE)) {
                return x;
            }
        }
        return Double.isNaN(railOnly) ? attachX : railOnly;
    }

    /// Liang-Barsky segment-vs-axis-aligned-rect overlap (inclusive) — true if any part of the segment
    /// lies within `[xmin,xmax]x[ymin,ymax]`. Local twin of {@link EdgeRouter}'s test (the two routers
    /// stay decoupled: this one avoids back-edge rails, that one avoids grid straight edges).
    private static boolean segIntersectsRect(double x1, double y1, double x2, double y2,
                                             double xmin, double ymin, double xmax, double ymax) {
        if (xmax <= xmin || ymax <= ymin) {
            return false;
        }
        double dx = x2 - x1;
        double dy = y2 - y1;
        double[] p = {-dx, dx, -dy, dy};
        double[] q = {x1 - xmin, xmax - x1, y1 - ymin, ymax - y1};
        double u1 = 0;
        double u2 = 1;
        for (int k = 0; k < 4; k++) {
            if (p[k] == 0) {
                if (q[k] < 0) {
                    return false;
                }
            } else {
                double t = q[k] / p[k];
                if (p[k] < 0) {
                    u1 = Math.max(u1, t);
                } else {
                    u2 = Math.min(u2, t);
                }
            }
        }
        return u1 <= u2;
    }

    /// A layer's laid width: sum of its slot widths + NODE_GAP between consecutive slots.
    private static double rowWidth(List<Integer> row, double[] vWidth) {
        double lw = 0;
        for (int idx : row) {
            lw += vWidth[idx];
        }
        if (row.size() > 1) {
            lw += (row.size() - 1) * NODE_GAP;
        }
        return lw;
    }

    /// DFS classification of back-edges: mark any out-edge that targets a GRAY (on-stack) node.
    private static void dfsClassify(int u, List<Edge> edges, List<List<Integer>> adj,
                                    int[] state, boolean[] isBack) {
        state[u] = 1;   // gray
        for (int ei : adj.get(u)) {
            int v = edges.get(ei).v();
            if (state[v] == 1) {
                isBack[ei] = true;         // target is on the recursion stack → back-edge (cycle)
            } else if (state[v] == 0) {
                dfsClassify(v, edges, adj, state, isBack);
            }
            // state[v] == 2 (black): a forward/cross edge — kept for layering, not a back-edge.
        }
        state[u] = 2;   // black
    }

    /// READING-ORDER play-through seq for the graph engine (plan sirentide-play-through-reading-order).
    /// The `data-sirentide-seq` a flowchart/state element carries drives the play-through (the sole
    /// anchor consumer: {@code Sirentide.renderFrames} narrates groups in ascending seq). It must follow
    /// how a reader WALKS THE FLOW — a source NODE, then each edge LEAVING it, then that edge's target —
    /// NOT the emit/z-order. Groups are still EMITTED edges-under-nodes (correct layering), which alone
    /// would number every edge before its endpoints and make the first frame accent a dangling edge
    /// while both its endpoints are still dimmed. This decouples the two: a DFS from the in-degree-0
    /// SOURCES (node-index order; then any remaining cycle-only / back-edge-only reached node in index
    /// order) assigns a single startSeq..(startSeq+n+E-1) numbering — visit a node (stamp its seq), then
    /// for each of its out-edges in DECLARATION order stamp the edge's seq and descend into the target.
    /// Component-by-component reveal falls out of the DFS exhausting each reachable set before the next
    /// source seeds. `startSeq` lets a caller reserve a lower seq range for elements assigned OUTSIDE
    /// this numbering — FlowchartLayout passes the cluster-frame count, since cluster anchors are minted
    /// first off the SAME per-diagram {@link AnchorAssigner}'s internal emit-order counter (0..C-1); the
    /// reading-order walk then continues from C so no two groups in the diagram ever share a seq.
    /// Returns {@code {nodeSeq[0..n-1], edgeSeq[0..E-1]}}, values in
    /// {@code [startSeq, startSeq+n+E-1]}. Pure + deterministic (same graph + startSeq → same seqs).
    static int[][] readingOrderSeq(int n, List<Edge> edges, int startSeq) {
        List<List<Integer>> adj = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            adj.add(new ArrayList<>());
        }
        int[] indeg = new int[n];
        for (int ei = 0; ei < edges.size(); ei++) {
            adj.get(edges.get(ei).u()).add(ei);
            indeg[edges.get(ei).v()]++;
        }
        int[] nodeSeq = new int[n];
        int[] edgeSeq = new int[edges.size()];
        Arrays.fill(nodeSeq, -1);
        Arrays.fill(edgeSeq, -1);
        boolean[] visited = new boolean[n];
        int[] counter = {startSeq};
        // Pass 1: DFS from every in-degree-0 SOURCE (the flow's entry points), in node-index order.
        for (int i = 0; i < n; i++) {
            if (indeg[i] == 0) {
                visitReading(i, adj, edges, visited, nodeSeq, edgeSeq, counter);
            }
        }
        // Pass 2: any node not reachable from a source — a pure cycle, or a node reachable ONLY via a
        // back-edge — seeds from its lowest index, so every node (and thus every out-edge) is numbered.
        for (int i = 0; i < n; i++) {
            visitReading(i, adj, edges, visited, nodeSeq, edgeSeq, counter);
        }
        return new int[][] {nodeSeq, edgeSeq};
    }

    /// One DFS step of {@link #readingOrderSeq}: stamp `u`'s node seq, then for each out-edge (in
    /// declaration order) stamp the edge seq (once) and descend into its target. Recursive, mirroring
    /// {@link #dfsClassify} over the same adjacency — so the depth profile matches the already-shipped
    /// back-edge/layering traversals (the never-throw bake guard degrades a pathological depth anyway).
    private static void visitReading(int u, List<List<Integer>> adj, List<Edge> edges, boolean[] visited,
                                     int[] nodeSeq, int[] edgeSeq, int[] counter) {
        if (visited[u]) {
            return;
        }
        visited[u] = true;
        nodeSeq[u] = counter[0]++;
        for (int ei : adj.get(u)) {
            if (edgeSeq[ei] < 0) {
                edgeSeq[ei] = counter[0]++;
            }
            visitReading(edges.get(ei).v(), adj, edges, visited, nodeSeq, edgeSeq, counter);
        }
    }

    /// Longest-path layer of `v`: 0 with no forward predecessor, else max(layer(pred)+1). Memoized;
    /// terminates because the forward (back-edge-free) graph is acyclic.
    private static int layerOf(int v, List<List<Integer>> preds, int[] layer) {
        if (layer[v] >= 0) {
            return layer[v];
        }
        // Provisionally 0 before recursing so a (theoretically impossible) forward cycle can't loop.
        layer[v] = 0;
        int best = 0;
        for (int u : preds.get(v)) {
            best = Math.max(best, layerOf(u, preds, layer) + 1);
        }
        layer[v] = best;
        return best;
    }

    /// One resolved subgraph cluster frame: the stable DSL `id`, the (ellipsized) `title`, plus the
    /// border rectangle `[left,right]×[top,bottom]` (the top band occupies
    /// `[top, top+CLUSTER_BAND_H]`). Layout-internal
    /// — {@link #emitClusterFrame} turns it into four border lines + a title band + a title glyph run.
    private record ClusterFrame(String id, String title,
                                double left, double top, double right, double bottom) {}

    /// Resolves each {@link FlowCluster} to a pixel {@link ClusterFrame}: the union of its member node
    /// rects (from `vx`/`vy`/`boxW`), grown by a depth-tightened padding, with a title band reserved
    /// ABOVE the members. A cluster with NO placed member (empty subgraph, or every member filtered)
    /// yields no frame — degenerate → inert (DESIGN §6). Frames are emitted OUTERMOST-first (sorted by
    /// depth) so a nested frame's border/band draws ON TOP of its parent's, never occluded. Returns an
    /// EMPTY list for a cluster-free flowchart, so the emit path adds nothing (byte-identical bake).
    private static List<ClusterFrame> buildClusterFrames(List<FlowCluster> clusters,
                                                         Map<String, Integer> index,
                                                         double[] vx, double[] vy, double[] boxW,
                                                         double[] boxH) {
        if (clusters.isEmpty()) {
            return List.of();   // no subgraphs → no frames, byte-identical to the pre-cluster bake
        }
        List<FlowCluster> ordered = new ArrayList<>(clusters);
        ordered.sort((a, b) -> Integer.compare(a.depth(), b.depth()));   // stable: outer under inner
        List<ClusterFrame> out = new ArrayList<>();
        for (FlowCluster c : ordered) {
            double[] b = frameBox(c, index, vx, vy, boxW, boxH);
            if (b == null) {
                continue;   // empty cluster → no frame (inert)
            }
            double left = b[0];
            double top = b[1];
            double right = b[2];
            double bottom = b[3];
            String title = FONT.ellipsize(c.title(),
                Math.min(CLUSTER_MAX_TITLE_W, right - left - 2 * CLUSTER_TITLE_PAD), CLUSTER_TITLE_SIZE);
            out.add(new ClusterFrame(c.id(), title, left, top, right, bottom));
        }
        return out;
    }

    /// The pixel bounding box `[left, top, right, bottom]` of one cluster's frame — the union of its
    /// placed member node rects, grown by the depth-tightened padding, with the title band reserved
    /// ABOVE (so `top` already includes {@link #CLUSTER_BAND_H}). Returns {@code null} for a cluster
    /// with NO placed member (empty subgraph or every member filtered) — degenerate → inert. The single
    /// source of truth for the frame geometry, shared by {@link #buildClusterFrames} (which draws it)
    /// and {@link #packDisconnectedComponents} (which reads its extent to separate components), so the
    /// two can never drift.
    private static double[] frameBox(FlowCluster c, Map<String, Integer> index,
                                     double[] vx, double[] vy, double[] boxW, double[] boxH) {
        double minX = Double.MAX_VALUE;
        double minY = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE;
        double maxY = -Double.MAX_VALUE;
        boolean any = false;
        for (String id : c.memberNodeIds()) {
            Integer i = index.get(id);
            if (i == null) {
                continue;   // a member that never placed (defensive) — never throw
            }
            any = true;
            minX = Math.min(minX, vx[i]);
            minY = Math.min(minY, vy[i]);
            maxX = Math.max(maxX, vx[i] + boxW[i]);
            maxY = Math.max(maxY, vy[i] + boxH[i]);
        }
        if (!any) {
            return null;
        }
        double pad = Math.max(CLUSTER_MIN_PAD, CLUSTER_PAD - c.depth() * CLUSTER_INSET);
        return new double[] {minX - pad, minY - pad - CLUSTER_BAND_H, maxX + pad, maxY + pad};
    }

    /// Pack DISCONNECTED layout components apart so their frame-inclusive bounding boxes never overlap
    /// (plan ffee1a55 — the disconnected-subgraph-overlap defect). The layered engine assigns ranks
    /// GLOBALLY (longest-path over the whole node set), so two components sharing NO edge still land in
    /// the same layers and get stacked (LR) / columned (TD) with only NODE_GAP between them — less than
    /// a cluster frame's chrome, so two disconnected subgraphs' frames collide (the second's title band
    /// renders inside the first's box). A COMPONENT is a connected component of the UNDIRECTED graph
    /// (edges) UNIONED with same-cluster membership (a subgraph whose members carry no internal edge is
    /// still one component). Each component is a rigid body: translating ALL its vertices (real nodes +
    /// its forward edges' virtual waypoints) along the cross-flow axis — Y for LR (components stack
    /// vertically), X for TD (side by side) — preserves every internal edge and frame. Components are
    /// ordered by their natural min along the axis and packed forward from the first component's natural
    /// position; a component moves ONLY when its natural min would fall inside the prior component's
    /// extent + {@link #COMPONENT_GAP}. So a single-component chart, and any component the layered pass
    /// already separated by ≥ the gap (every existing golden), is byte-identical (offset 0). The
    /// downstream shift+grow-to-fit pass contains the now-taller/wider packed content on the canvas.
    ///
    /// Returns the maximum PACKED coordinate along the packing axis (the far edge of the most-pushed
    /// component, node, frame AND back-edge-lane inclusive) so the caller can GROW the canvas to
    /// contain a component pushed past the natural content extent — a FREE-node component carries no
    /// frame, so the frame-based canvas grow would miss it and its geometry would escape (INV-4).
    /// Returns {@link Double#NEGATIVE_INFINITY} when nothing was packed, so the caller's
    /// {@code Math.max} no-ops and the bake is byte-identical. A component's BACK-EDGE lane region
    /// ({@link #backEdgeLanes} — component-local when 2+ components exist) counts into its extent, so
    /// the next component packs past the lanes, not just past the frame.
    private static double packDisconnectedComponents(boolean lr, int n, Map<String, Integer> index,
                                                     List<FlowCluster> clusters, List<Edge> edges,
                                                     boolean[] isBack, Routing rt,
                                                     double[] vx, double[] vy,
                                                     double[] boxW, double[] boxH) {
        if (n <= 1) {
            return Double.NEGATIVE_INFINITY;   // 0/1 node → at most one component, nothing to separate
        }
        int[] parent = unionComponents(n, index, clusters, edges);
        // Per-component extent [min,max] along the packing axis — from node boxes AND cluster frames
        // (the frame chrome, not just the nodes, is what overlaps, so it must drive the separation).
        Map<Integer, double[]> ext = new HashMap<>();
        for (int i = 0; i < n; i++) {
            double lo = lr ? vy[i] : vx[i];
            double hi = lr ? vy[i] + boxH[i] : vx[i] + boxW[i];
            mergeExtent(ext, find(parent, i), lo, hi);
        }
        for (FlowCluster c : clusters) {
            double[] b = frameBox(c, index, vx, vy, boxW, boxH);
            if (b == null) {
                continue;   // empty/unplaced cluster → no frame extent
            }
            int r = clusterComponentRoot(c, index, parent);
            if (r < 0) {
                continue;
            }
            // b = [left, top, right, bottom]; the packing axis reads top/bottom (LR) or left/right (TD).
            mergeExtent(ext, r, lr ? b[1] : b[0], lr ? b[3] : b[2]);
        }
        if (ext.size() <= 1) {
            return Double.NEGATIVE_INFINITY;   // a single component → no packing, byte-identical bake
        }
        // Reserve each component's BACK-EDGE LANE region past its far edge: with 2+ components the
        // lanes are COMPONENT-LOCAL ({@link #backEdgeLanes}), stacking `count·BACK_LANE_GAP` (+ the
        // label extent) beyond the component's outermost vertex along the SAME axis packing separates
        // on. Without this the next component packs to node/frame clearance only and its frame lands
        // ON the prior component's lanes. Components without a back-edge reserve nothing (unchanged).
        Map<Integer, Double> laneDepth = backLaneDepths(lr, edges, isBack, parent);
        if (!laneDepth.isEmpty()) {
            Map<Integer, Double> far = componentFarEdge(lr, n, parent, edges, rt, vx, vy, boxW, boxH);
            for (Map.Entry<Integer, Double> en : laneDepth.entrySet()) {
                int r = en.getKey();
                mergeExtent(ext, r, far.get(r), far.get(r) + en.getValue());
            }
        }
        List<Integer> roots = new ArrayList<>(ext.keySet());
        roots.sort((a, b) -> {
            int byMin = Double.compare(ext.get(a)[0], ext.get(b)[0]);
            return byMin != 0 ? byMin : Integer.compare(a, b);   // deterministic tie-break by root id
        });
        Map<Integer, Double> off = new HashMap<>();
        double cursor = -Double.MAX_VALUE;
        for (int r : roots) {
            double[] mm = ext.get(r);
            double desiredMin = Math.max(mm[0], cursor);
            off.put(r, desiredMin - mm[0]);   // ≥ 0; 0 when this component was already clear
            cursor = desiredMin + (mm[1] - mm[0]) + COMPONENT_GAP;
        }
        // Apply each component's offset to its REAL nodes...
        for (int i = 0; i < n; i++) {
            double o = off.get(find(parent, i));
            if (lr) {
                vy[i] += o;
            } else {
                vx[i] += o;
            }
        }
        // ...and to the VIRTUAL waypoints of its forward edges. A chain's endpoints are real nodes in
        // one component, so every interior waypoint inherits that component's offset — the routed
        // polyline shifts rigidly with the boxes it threads between.
        for (int ei = 0; ei < edges.size(); ei++) {
            int[] ch = rt.chain().get(ei);
            if (ch.length <= 2) {
                continue;   // straight span-1 or back edge → no interior waypoint to move
            }
            double o = off.get(find(parent, ch[0]));
            for (int j = 1; j < ch.length - 1; j++) {
                int vid = ch[j];
                if (lr) {
                    vy[vid] += o;
                } else {
                    vx[vid] += o;
                }
            }
        }
        // The far edge of the packed content along the axis (each component's shifted max). The caller
        // grows the canvas to this so a pushed FREE-node component (no frame) stays contained (INV-4).
        double packedMax = Double.NEGATIVE_INFINITY;
        for (int r : roots) {
            packedMax = Math.max(packedMax, off.get(r) + ext.get(r)[1]);
        }
        return packedMax;
    }

    /// Build the union-find PARENT array joining the `n` real nodes into disconnected-layout
    /// components: an edge joins its endpoints (undirected connectivity — back-edges included), and
    /// every member of one subgraph cluster shares a component. Shared by
    /// {@link #packDisconnectedComponents} (which separates the components) and
    /// {@link #backEdgeLanes} (which places each component's lanes locally), so the two can never
    /// disagree about what a component is.
    private static int[] unionComponents(int n, Map<String, Integer> index,
                                         List<FlowCluster> clusters, List<Edge> edges) {
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) {
            parent[i] = i;
        }
        for (Edge e : edges) {
            union(parent, e.u(), e.v());   // an edge joins its endpoints (undirected connectivity)
        }
        for (FlowCluster c : clusters) {
            int first = -1;
            for (String id : c.memberNodeIds()) {
                Integer i = index.get(id);
                if (i == null) {
                    continue;
                }
                if (first < 0) {
                    first = i;
                } else {
                    union(parent, first, i);   // every member of one subgraph shares a component
                }
            }
        }
        return parent;
    }

    /// Per-component FAR edge along the cross-flow axis (max box BOTTOM for LR, max box RIGHT for TD)
    /// — the coordinate a component-local back-edge lane stack grows out from. Reads the REAL node
    /// boxes AND the forward edges' VIRTUAL waypoints (a waypoint can be the outermost vertex of its
    /// component; each inherits the component of its chain's endpoints), at the coordinates currently
    /// in `vx`/`vy` — call it post-pack so the base rides the packed position.
    private static Map<Integer, Double> componentFarEdge(boolean lr, int n, int[] parent,
                                                         List<Edge> edges, Routing rt,
                                                         double[] vx, double[] vy,
                                                         double[] boxW, double[] boxH) {
        Map<Integer, Double> far = new HashMap<>();
        for (int i = 0; i < n; i++) {
            double f = lr ? vy[i] + boxH[i] : vx[i] + boxW[i];
            far.merge(find(parent, i), f, Math::max);
        }
        for (int ei = 0; ei < edges.size(); ei++) {
            int[] ch = rt.chain.get(ei);
            if (ch.length <= 2) {
                continue;   // straight span-1 or back edge → no interior waypoint
            }
            int r = find(parent, ch[0]);
            for (int j = 1; j < ch.length - 1; j++) {
                int vid = ch[j];
                double f = lr ? vy[vid] + NODE_H : vx[vid] + rt.vWidth[vid];
                far.merge(r, f, Math::max);
            }
        }
        return far;
    }

    /// Per-component back-edge lane DEPTH past the component's far edge: `count·BACK_LANE_GAP` of
    /// stacked lanes plus the label extent (LR: a label sits BELOW its lane → EDGE_LABEL_GAP + font
    /// size; TD: RIGHT of it → run width + EDGE_LABEL_GAP) — the per-component mirror of the pre-fix
    /// global canvas grow. Empty when the chart has no back-edge; components without one carry no key.
    private static Map<Integer, Double> backLaneDepths(boolean lr, List<Edge> edges, boolean[] isBack,
                                                       int[] parent) {
        Map<Integer, Integer> count = new HashMap<>();
        Map<Integer, Double> label = new HashMap<>();
        for (int ei = 0; ei < edges.size(); ei++) {
            if (!isBack[ei]) {
                continue;
            }
            Edge e = edges.get(ei);
            int r = find(parent, e.u());
            count.merge(r, 1, Integer::sum);
            String bl = e.label();
            if (bl != null) {
                double lext = lr ? EDGE_LABEL_GAP + EDGE_LABEL_SIZE
                    : FONT.runWidth(bl, EDGE_LABEL_SIZE) + EDGE_LABEL_GAP;
                label.merge(r, lext, Double::max);
            }
        }
        Map<Integer, Double> depth = new HashMap<>();
        for (Map.Entry<Integer, Integer> en : count.entrySet()) {
            depth.put(en.getKey(),
                en.getValue() * BACK_LANE_GAP + label.getOrDefault(en.getKey(), 0.0));
        }
        return depth;
    }

    /// Per-back-edge LANE placement: back-edge ei's lane coordinate is
    /// `base[ei] + off + BACK_LANE_GAP · k[ei]` (y for LR, x for TD; `off` = the caller's frame-escape
    /// shift, added at emit exactly as pre-fix). `canvasReach` is the coordinate the canvas must
    /// extend to along the lane axis (content, lanes and labels inclusive; pre-shift).
    ///
    /// <p>The packed-component back-edge defect (plan ffee1a55 follow-up): the base used to be GLOBAL
    /// (`content - MARGIN`, below/right of the WHOLE chart) with one global lane index, so when
    /// {@link #packDisconnectedComponents} translated a component, its back edges kept routing where
    /// the component USED to be — the packed cycle's back edge collapsed onto its forward edge, and an
    /// earlier component's "global" lane cut through the packed component's band. With 2+ components
    /// each component's lanes now stack out from ITS OWN far edge ({@link #componentFarEdge}, read
    /// POST-pack so the base rides the packed position) with a per-component 1-based lane index — the
    /// single-component rendering, rigidly translated. A SINGLE-component chart takes the EXACT
    /// pre-fix arithmetic (base = `naturalContent - MARGIN`, global index, the old canvas expression
    /// `content + backCount·BACK_LANE_GAP + maxLabel`) — same operations in the same order, no float
    /// reassociation — so every existing golden is bit-identical. No back-edges → `canvasReach ==
    /// naturalContent` exactly (adding zero terms), also bit-identical.
    private record BackLanes(double[] base, int[] k, double canvasReach) {}

    private static BackLanes backEdgeLanes(boolean lr, int n, Map<String, Integer> index,
                                           List<FlowCluster> clusters, List<Edge> edges,
                                           boolean[] isBack, Routing rt, double[] vx, double[] vy,
                                           double[] boxW, double[] boxH, double naturalContent) {
        double[] base = new double[edges.size()];
        int[] k = new int[edges.size()];
        int[] parent = unionComponents(n, index, clusters, edges);
        int components = 0;
        for (int i = 0; i < n; i++) {
            if (find(parent, i) == i) {
                components++;
            }
        }
        if (components <= 1) {
            // Single component → the pre-fix global math, bit-for-bit (see the record doc).
            int idx = 0;
            double maxLabel = 0;
            for (int ei = 0; ei < edges.size(); ei++) {
                if (!isBack[ei]) {
                    continue;
                }
                base[ei] = naturalContent - MARGIN;
                k[ei] = ++idx;
                String bl = edges.get(ei).label();
                if (bl != null) {
                    maxLabel = Math.max(maxLabel, lr ? EDGE_LABEL_GAP + EDGE_LABEL_SIZE
                        : FONT.runWidth(bl, EDGE_LABEL_SIZE) + EDGE_LABEL_GAP);
                }
            }
            return new BackLanes(base, k, naturalContent + idx * BACK_LANE_GAP + maxLabel);
        }
        Map<Integer, Double> far = componentFarEdge(lr, n, parent, edges, rt, vx, vy, boxW, boxH);
        Map<Integer, Integer> cnt = new HashMap<>();
        for (int ei = 0; ei < edges.size(); ei++) {
            if (!isBack[ei]) {
                continue;
            }
            int r = find(parent, edges.get(ei).u());
            k[ei] = cnt.merge(r, 1, Integer::sum);   // 1-based lane index WITHIN the component
            base[ei] = far.get(r);
        }
        double reach = naturalContent;
        for (Map.Entry<Integer, Double> en : backLaneDepths(lr, edges, isBack, parent).entrySet()) {
            reach = Math.max(reach, far.get(en.getKey()) + en.getValue() + MARGIN);
        }
        return new BackLanes(base, k, reach);
    }

    /// The union-find ROOT of the component a cluster belongs to — the root of its first placed member
    /// (all members were unioned together above). {@code -1} when the cluster placed no member.
    private static int clusterComponentRoot(FlowCluster c, Map<String, Integer> index, int[] parent) {
        for (String id : c.memberNodeIds()) {
            Integer i = index.get(id);
            if (i != null) {
                return find(parent, i);
            }
        }
        return -1;
    }

    /// Fold `[lo,hi]` into the running [min,max] extent for `root` (creating it on first sight).
    private static void mergeExtent(Map<Integer, double[]> ext, int root, double lo, double hi) {
        double[] cur = ext.get(root);
        if (cur == null) {
            ext.put(root, new double[] {lo, hi});
        } else {
            cur[0] = Math.min(cur[0], lo);
            cur[1] = Math.max(cur[1], hi);
        }
    }

    /// Union-find find with path-halving (bounded, deterministic — DESIGN §6).
    private static int find(int[] parent, int x) {
        while (parent[x] != x) {
            parent[x] = parent[parent[x]];
            x = parent[x];
        }
        return x;
    }

    /// Union-find union (attach a's root under b's root).
    private static void union(int[] parent, int a, int b) {
        int ra = find(parent, a);
        int rb = find(parent, b);
        if (ra != rb) {
            parent[ra] = rb;
        }
    }

    /// Emits one cluster {@link ClusterFrame}: a STROKE-ONLY border (four {@link Line}s — a
    /// {@link Rect} carries fill only), a filled top BAND {@link Rect} holding the (contrast-filled)
    /// title glyph run, all inside the svg/rect/line/path alphabet and clamped in-canvas. The complete
    /// frame is wrapped in ONE `role=cluster` group whose id comes from the stable `subgraph <id>`
    /// token (not its display title). Emitted BEFORE the edges/nodes so the frame sits behind the
    /// content it wraps.
    private static void emitClusterFrame(List<Shape> shapes, ClusterFrame f, double canvasW,
                                         AnchorAssigner assigner) {
        List<Shape> members = new ArrayList<>();
        members.add(new Line(f.left(), f.top(), f.right(), f.top(), CLUSTER_STROKE, CLUSTER_STROKE_W));
        members.add(new Line(f.left(), f.bottom(), f.right(), f.bottom(), CLUSTER_STROKE, CLUSTER_STROKE_W));
        members.add(new Line(f.left(), f.top(), f.left(), f.bottom(), CLUSTER_STROKE, CLUSTER_STROKE_W));
        members.add(new Line(f.right(), f.top(), f.right(), f.bottom(), CLUSTER_STROKE, CLUSTER_STROKE_W));
        // Title band — a filled rect across the frame top holding the cluster title.
        members.add(new Rect(f.left(), f.top(), f.right() - f.left(), CLUSTER_BAND_H, CLUSTER_BAND_FILL));
        if (f.title() != null && !f.title().isBlank()) {
            double tw = FONT.runWidth(f.title(), CLUSTER_TITLE_SIZE);
            double x = clampLabelX(f.left() + CLUSTER_TITLE_PAD, tw, canvasW);
            double baseline = f.top() + CLUSTER_BAND_H / 2 + CLUSTER_TITLE_SIZE * 0.35;
            String d = FONT.textPathD(f.title(), x, baseline, CLUSTER_TITLE_SIZE);
            if (!d.isBlank()) {
                members.add(new GlyphRun(d, Colors.contrastFill(CLUSTER_BAND_FILL)));
            }
        }
        shapes.add(new Group(assigner.assign(SirentideRole.CLUSTER, f.id()), members));
    }

    /// Deterministic 3-dp number formatting for arrowhead path data (byte-identical bakes, DESIGN §6).
    private static String fmt(double v) {
        if (!Double.isFinite(v)) {
            v = 0.0;
        }
        double r = Math.round(v * 1000.0) / 1000.0;
        return r == Math.rint(r) ? Long.toString((long) r) : Double.toString(r);
    }
}
