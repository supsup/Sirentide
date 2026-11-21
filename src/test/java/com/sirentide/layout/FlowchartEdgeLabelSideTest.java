package com.sirentide.layout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sirentide.api.Sirentide;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/// Plan 8657189c: an edge label is drawn beside its own edge, never beyond the node the edge enters.
///
/// The reproduction is the plan's 17-line lane-live-acceptance flowchart (the test resource
/// `flowchart-diamond-lane-live.mmd`, byte-identical to it). At Sirentide main 5c4e1797 the label
/// `stop or removal unknown` (edge X to CU) collides at its natural place with the padded ink box
/// of the earlier label `stop and removal confirmed` (edge X to CA). The de-collider's only escape
/// was the same-target fan-down, whose first clear slot is under node CU (105 px down), so the
/// label read as a caption under a box. The fix keeps the fan-down for labels converging on one
/// target and gives a collision with another edge's label or an arrowhead a near-side escape.
///
/// Every measurement here is read from the EMITTED SVG: a label is the glyph `<path>` in its edge's
/// `<g>` (not the plate, not the triangle arrowhead), the drawn path is that group's `<line>`s plus
/// its arrowhead, a node is the first shape of its `<g>`.
///
/// "Beside" is stated here, independently of the layout code: the label's ink box comes within
/// {@link #BESIDE} px of its own drawn path in the max-norm (the box grown by BESIDE on every side
/// meets a line or the arrowhead). It is measured by sampling each segment, not by the layout's
/// clipping test. CU is a two-line wrapped node, which is the plan's "long multi-line target".
///
/// The controls pin main's own output: label boxes and SHA-256 of the label `d` strings rendered
/// by the build at 5c4e1797 (the CLI, `render -`) for the same inputs.
class FlowchartEdgeLabelSideTest {

    /// The stated distance for "beside its own edge", in px.
    private static final double BESIDE = 10;
    private static final String REPRO = "/flowchart-diamond-lane-live.mmd";
    private static final String CA_LINE = "  X -->|stop and removal confirmed| CA[cancelled]\n";
    private static final String CU_NODE = "cancel-unconfirmedcontainerandch";
    /// A label plate's padding around its ink box (LabelPlate.PAD), px.
    private static final double PAD = 2;
    private static final Pattern NUM = Pattern.compile("-?[0-9]+(?:\\.[0-9]+)?");
    private static final Pattern TRIANGLE =
        Pattern.compile("^M [-0-9.]+ [-0-9.]+ L [-0-9.]+ [-0-9.]+ L [-0-9.]+ [-0-9.]+ Z$");

    /// One edge group as emitted: its label glyph boxes and `d` strings, drawn segments
    /// ({x1, y1, x2, y2, stroke width}: each `<line>`, and the three sides of the arrowhead with
    /// width 0) and the arrowhead tip (null for an open link).
    private record EdgeGeom(List<double[]> labels, List<String> labelDs, List<double[]> segments,
                            double[] tip) {}

    private record Geom(Map<String, EdgeGeom> edges, Map<String, double[]> nodes) {}

    // ---- the reproduction (red at 5c4e1797) --------------------------------------------------

    /// Both labels leaving `Cancelled?` sit beside their own edges, neither overlaps the other or
    /// any node, and the CU label is not below node CU (its box top is not below CU's top).
    /// At 5c4e1797 this fails: X-CU's label is [710.37, 300.97, 818.94, 310.23], under CU
    /// [639.173, 236.798, 845.553, 287.798] and about 70 px from its own edge.
    @Test
    void bothCancelledLabelsSitBesideTheirOwnEdgesAndNotUnderCu() throws Exception {
        Geom g = geom(Sirentide.render(resource(REPRO)));
        EdgeGeom ca = g.edges().get("X-CA");
        EdgeGeom cu = g.edges().get("X-CU");
        assertNotNull(ca, "edge X-CA is baked");
        assertNotNull(cu, "edge X-CU is baked");
        assertEquals(1, ca.labels().size(), "X-CA has one label glyph run");
        assertEquals(1, cu.labels().size(), "X-CU has one label glyph run");
        double[] caBox = ca.labels().get(0);
        double[] cuBox = cu.labels().get(0);
        double[] cuNode = g.nodes().get(CU_NODE);
        assertNotNull(cuNode, "node CU is baked");
        List<String> found = new ArrayList<>();
        double dCa = maxNormDistance(caBox, ca.segments());
        double dCu = maxNormDistance(cuBox, cu.segments());
        if (dCa > BESIDE) {
            found.add("X-CA label " + str(caBox) + " is " + f(dCa) + " px from its own edge");
        }
        if (dCu > BESIDE) {
            found.add("X-CU label " + str(cuBox) + " is " + f(dCu) + " px from its own edge");
        }
        if (overlaps(caBox, cuBox)) {
            found.add("X-CA label " + str(caBox) + " overlaps X-CU label " + str(cuBox));
        }
        for (var n : g.nodes().entrySet()) {
            if (overlaps(caBox, n.getValue())) {
                found.add("X-CA label overlaps node " + n.getKey() + " " + str(n.getValue()));
            }
            if (overlaps(cuBox, n.getValue())) {
                found.add("X-CU label overlaps node " + n.getKey() + " " + str(n.getValue()));
            }
        }
        if (cuBox[1] > cuNode[1]) {
            found.add("X-CU label " + str(cuBox) + " is below node CU " + str(cuNode)
                + " (box top below CU's top)");
        }
        found.addAll(otherLinesCrossed(g, "X-CU", cuBox));
        assertEquals("", String.join("\n", found));
    }

    /// Slice 2: the only clear place is over or across the label's OWN line. `S` fans out to l, m
    /// and r; the label of S to m collides with the earlier S to r label, so it escapes. Its natural
    /// side (right of its vertical line, natural box [123.32, 75.44, 175.06, 82.6], the
    /// de-collider's input) is crossed everywhere within reach by S to r's line or taken by that
    /// label, and the band above node m is the only room on the near side. The label must leave its
    /// natural side (its box reaches its own line or lies beyond it), stay beside its own line,
    /// cross no other edge's line, and not go past m's top. At slice 1 it moved 10 px up, still
    /// wholly on its natural side, onto S to r's line ([123.32, 65.44, 175.06, 72.60]).
    @Test
    void aLabelWhoseOwnSideIsTakenMovesOverItsOwnLine() throws Exception {
        String dsl = "flowchart TD\nS[a wide source node here]\nL[l]\nM[m]\nR[r]\nS --> L\n"
            + "S -->|right branch label| R\nS -->|middle label| M\n";
        Geom g = geom(Sirentide.render(dsl));
        EdgeGeom sm = g.edges().get("S-M");
        assertNotNull(sm, "edge S-M is baked");
        assertEquals(1, sm.labels().size(), "S-M has one label glyph run");
        double[] own = sm.segments().get(0);
        assertEquals(own[0], own[2], "fixture check: S-M's line is vertical");
        double[] natural = {123.32, 75.44, 175.06, 82.6};
        assertTrue(natural[0] > own[0], "fixture check: the natural box is wholly right of S-M's line");
        double[] box = sm.labels().get(0);
        double[] m = nodeAt(g, sm.tip());
        assertNotNull(m, "fixture check: node m holds S-M's arrowhead tip");
        List<String> found = new ArrayList<>();
        if (box[0] > own[0]) {
            found.add("S-M label " + str(box) + " is still wholly on its natural side of its line x="
                + f(own[0]));
        }
        double d = maxNormDistance(box, sm.segments());
        if (d > BESIDE) {
            found.add("S-M label " + str(box) + " is " + f(d) + " px from its own edge");
        }
        if (box[1] > m[1]) {
            found.add("S-M label " + str(box) + " is beyond m's top " + f(m[1]));
        }
        for (var n : g.nodes().entrySet()) {
            if (overlaps(box, n.getValue())) {
                found.add("S-M label overlaps node " + n.getKey() + " " + str(n.getValue()));
            }
        }
        found.addAll(otherLinesCrossed(g, "S-M", box));
        assertEquals("", String.join("\n", found));
    }

    /// The plan's general property over the whole reproduction: EVERY labelled edge's label is
    /// beside its own drawn path and not beyond its target's near edge (TD: box top not below the
    /// target's top; the target is the node whose box holds the arrowhead tip). At 5c4e1797 this
    /// fails on X-CU only.
    @Test
    void everyLabelInTheReproductionIsBesideItsEdgeOnTheTargetsNearSide() throws Exception {
        List<String> found = new ArrayList<>();
        assertEquals(6, besideAndNearSide(Sirentide.render(resource(REPRO)), found),
            "the reproduction has six labelled edges (non-vacuous)");
        assertEquals("", String.join("\n", found));
    }

    /// A second shape of the defect: one source fanning out to five targets with labelled edges,
    /// where neighbouring edges' labels (different targets) collide. At 5c4e1797 three of them
    /// (S-B, S-D, S-E) are fanned down under their own targets (b, d, e) and the canvas grows from
    /// 168 to 202.12. With the near-side escape S-B and S-E sit beside their own lines, on the near
    /// side, crossing no other edge's line. S-D has no qualifying place (every spot within reach of
    /// its line is crossed by S-E's line or taken by S-C's label), so it keeps today's fan-down, at
    /// main's box exactly (rule 3 of the owner's fix shape: no candidate, today's behaviour).
    @Test
    void aLabelledFanOutEscapesWhereItCanAndKeepsTheFanDownWhereItCannot() throws Exception {
        String fanOut = "flowchart TD\nS[source] -->|alpha label here| A[a]\nS -->|beta label here| B[b]\n"
            + "S -->|gamma label here| C[c]\nS -->|delta label here| D[d]\nS -->|epsilon label here| E[e]\n";
        String svg = Sirentide.render(fanOut);
        Geom g = geom(svg);
        List<String> found = new ArrayList<>();
        for (String id : new String[] {"S-B", "S-E"}) {
            EdgeGeom e = g.edges().get(id);
            assertNotNull(e, id + " is baked");
            double[] box = e.labels().get(0);
            double d = maxNormDistance(box, e.segments());
            if (d > BESIDE) {
                found.add(id + " label " + str(box) + " is " + f(d) + " px from its edge");
            }
            double[] target = nodeAt(g, e.tip());
            assertNotNull(target, id + ": a node holds the arrowhead tip");
            if (box[1] > target[1]) {
                found.add(id + " label " + str(box) + " is beyond its target's top " + f(target[1]));
            }
            found.addAll(otherLinesCrossed(g, id, box));
        }
        found.addAll(diffAgainstMain(fanOut, new String[] {
            "S-D 227.17 152.67 291.22 159.83 a7af00d1b93da9711221e18cc0a05d7bbcf16330a1686c689b4ac0a2227159b5"}));
        assertEquals("", String.join("\n", found));
    }

    /// Adds to `found` every TD edge label that is more than {@link #BESIDE} from its own drawn path
    /// or whose box top is below its target's top (the target is the node holding the arrowhead
    /// tip); returns how many labels were checked.
    private static int besideAndNearSide(String svg, List<String> found) throws Exception {
        Geom g = geom(svg);
        int labelled = 0;
        for (var e : g.edges().entrySet()) {
            EdgeGeom eg = e.getValue();
            for (double[] box : eg.labels()) {
                labelled++;
                double d = maxNormDistance(box, eg.segments());
                if (d > BESIDE) {
                    found.add(e.getKey() + " label " + str(box) + " is " + f(d) + " px from its edge");
                }
                double[] target = nodeAt(g, eg.tip());
                assertNotNull(target, e.getKey() + ": a node holds the arrowhead tip " + str(eg.tip()));
                if (box[1] > target[1]) {
                    found.add(e.getKey() + " label " + str(box) + " is beyond its target's top "
                        + f(target[1]));
                }
            }
        }
        return labelled;
    }

    // ---- controls (green at 5c4e1797 and at the fix) ------------------------------------------

    /// Same-target stacking is unchanged: the convergent cases of plan ea20153b (sirentide 514 and
    /// 523, FlowchartConvergentLabelGuardTest's inputs) give exactly main's label positions. Each
    /// row is edge id, main's ink box, and the SHA-256 of main's label `d`.
    @Test
    void sameTargetStackingGivesExactlyMainsLabelPositions() throws Exception {
        Map<String, String[]> cases = new LinkedHashMap<>();
        cases.put("flowchart TD\nA[a] -->|resume| X[x]\nB[b] -->|exit| X\n", new String[] {
            "A-X 66.29 78.62 96.95 83.61 71199cbecc3262a9704009d99ae45cc2631ee961b77b045de66c4be77ac9c40e",
            "B-X 82.91 151.77 97.97 158.6 1b676876c2cd755820f186e5ced888fe37906bc4839564641567aab7db509045"});
        cases.put("flowchart TD\nB[b] -->|exit| X[x]\nA[a] -->|resume| X\n", new String[] {
            "B-X 66.34 76.77 81.4 83.6 8fb279c55341730e84f2d10286bb1b3badd4bb416cc5469c689204e0429648d6",
            "A-X 67.04 153.62 97.7 158.61 c0fbfff54f4a56013c656588132afde579a68174fdeba6391ac3da140ee6db2c"});
        cases.put("flowchart LR\nA[a] -->|resume| X[x]\nB[b] -->|exit| X\n", new String[] {
            "A-X 93.13 92.35 123.79 97.34 4fe52444eb288dfbc44b72b67b36487054d91bce8d67a3410a3b8acd84d46b9b",
            "B-X 93.18 107.54 108.24 114.37 d74a6e78be40fc8865cfb1ec182673cfcaf318da157d0f2c9a692a2424b18f85"});
        cases.put("flowchart TD\nOpen[Open] --> Review[Review]\nReview -->|approved| Merged[Merged]\n"
            + "Rework[Rework] -->|reinstated| Merged\n", new String[] {
            "Review-Merged 93.19 159.82 131.88 169.08 9199e8033b481573d6181c845eba363fa6e1e70071bf2796111331fd54c152a3",
            "Rework-Merged 149.28 89.44 190.87 96.61 7a56bc2148e0dd43a1e7cb0ea70e5d2424a41bb153cc493266023133b5a83ecd"});
        cases.put("flowchart TD\nA[A] -->|provisioning| S[Sink]\nB[B] -->|invalidating| S\n"
            + "C[C] -->|transitioning| S\nD[D] -->|reactivating| S\nE[E] -->|deprovisioning| S\n", new String[] {
            "A-S 118.48 79.19 171.26 88.27 49520d75b3ac365aeda32b5c981419a96a645b5db63ef2b9cac8af85f337cbee",
            "B-S 155.16 152.67 205.41 162.08 791f42c07f971772f8a8e951129357dbadee170bb0ad9c8b9cd102cfeb1c29fb",
            "C-S 195.37 75.77 249.54 84.85 5f712ff8a5be1d98664b667e2318d11616a75f285f07f6c8b2189f26f1335875",
            "D-S 175.54 168.0 225.04 177.08 e779e9bb40aaf75b63113dee35dc0f2488525517da1b7d424b37d7bbe061da10",
            "E-S 198.92 183.86 261.62 193.27 365071e9c041076513a5383c8c5549c8c045085a4bd868d376d37ea24861ec02"});
        List<String> found = new ArrayList<>();
        for (var c : cases.entrySet()) {
            found.addAll(diffAgainstMain(c.getKey(), c.getValue()));
        }
        assertEquals("", String.join("\n", found));
    }

    /// A label whose natural position is clear is byte-identical to main. In the variant without
    /// the X to CA edge (the plan's decisive variant, d.mmd) nothing collides, so every label,
    /// X-CU included, is main's byte for byte; in the reproduction itself every label other than
    /// X-CU (X-CA, the earlier one of the pair, included) is main's byte for byte.
    @Test
    void aLabelWhoseNaturalPositionIsClearIsByteIdenticalToMain() throws Exception {
        String repro = resource(REPRO);
        String variant = repro.replace(CA_LINE, "");
        assertNotEquals(repro, variant, "fixture check: the X to CA line was removed");
        List<String> found = new ArrayList<>(diffAgainstMain(variant, new String[] {
            "C-P 322.98 214.08 336.25 221.28 242c592a1bd0c883d9673d8ffe3523ac59c6eca6e81731140417f06f0bc098c5",
            "C-F 366.87 212.16 485.56 221.57 e261259e9e4ed5207401768d902ad11af5593294c18ecfe11a0d67c1e2d5658b",
            "X-CU 684.61 196.42 793.18 205.68 13f6ecec1277d2cb48dad4f7e790471a67f7b341f9e4f47f4499eacee73d5bc1",
            "D-COUNT 545.85 417.88 559.12 425.08 97f427046f2b5d62d1a997a84163b55dc7f35b61616e2f9488878860dffefa66",
            "D-RET 651.15 418.02 661.39 422.97 efae3f875188cf3a1d401d81263860f1e879dc1e051d155c87ce6365833dfa6b"}));
        found.addAll(diffAgainstMain(repro, new String[] {
            "C-P 297.11 213.8 310.38 221.0 1010ca693e63f75859d2c39c3cba537b21306e172ecc151162df1f6692de7f39",
            "C-F 340.95 212.01 459.64 221.42 d04d21210656fd9bd5554fadb747873faabf5b11285f76c427a042726e88d1ae",
            "X-CA 616.54 200.55 734.68 209.88 b432cac847591ce198cf570e9b51c0ad893c80eea373d7bd909fda2bd182c264",
            "D-COUNT 545.85 417.88 559.12 425.08 97f427046f2b5d62d1a997a84163b55dc7f35b61616e2f9488878860dffefa66",
            "D-RET 651.15 418.02 661.39 422.97 efae3f875188cf3a1d401d81263860f1e879dc1e051d155c87ce6365833dfa6b"}));
        assertEquals("", String.join("\n", found));
    }

    // ---- helpers ---------------------------------------------------------------------------

    /// Compares the rendered labels of `dsl` with main's rows (`id x0 y0 x1 y1 sha256`). Every
    /// listed edge must exist with exactly one label whose box and `d` hash equal main's.
    private static List<String> diffAgainstMain(String dsl, String[] mainRows) throws Exception {
        Geom g = geom(Sirentide.render(dsl));
        List<String> found = new ArrayList<>();
        String head = dsl.substring(0, dsl.indexOf('\n', dsl.indexOf('\n') + 1)).replace('\n', ' ');
        for (String row : mainRows) {
            String[] p = row.split(" ");
            EdgeGeom e = g.edges().get(p[0]);
            if (e == null || e.labels().size() != 1) {
                found.add(head + "| " + p[0] + ": expected one label, found "
                    + (e == null ? "no edge" : e.labels().size()));
                continue;
            }
            double[] b = e.labels().get(0);
            String box = f(b[0]) + " " + f(b[1]) + " " + f(b[2]) + " " + f(b[3]);
            String want = p[1] + " " + p[2] + " " + p[3] + " " + p[4];
            String sha = sha256(e.labelDs().get(0));
            if (!box.equals(norm(want)) || !sha.equals(p[5])) {
                found.add(head + "| " + p[0] + ": main [" + want + "], now [" + box + "]"
                    + (sha.equals(p[5]) ? "" : " (label d differs from main's)"));
            }
        }
        return found;
    }

    private static String norm(String row) {
        StringBuilder sb = new StringBuilder();
        for (String v : row.split(" ")) {
            sb.append(sb.length() == 0 ? "" : " ").append(f(Double.parseDouble(v)));
        }
        return sb.toString();
    }

    /// The max-norm distance from `box` to the nearest of `segments`, sampled at 4000 points per
    /// segment (0 when a sample lies inside the box).
    private static double maxNormDistance(double[] box, List<double[]> segments) {
        double best = Double.POSITIVE_INFINITY;
        for (double[] s : segments) {
            for (int i = 0; i <= 4000; i++) {
                double t = i / 4000.0;
                double x = s[0] + (s[2] - s[0]) * t;
                double y = s[1] + (s[3] - s[1]) * t;
                double dx = Math.max(0, Math.max(box[0] - x, x - box[2]));
                double dy = Math.max(0, Math.max(box[1] - y, y - box[3]));
                best = Math.min(best, Math.max(dx, dy));
            }
        }
        return best;
    }

    /// Every drawn segment of an edge OTHER than `ownEdge` whose stroke reaches the plate of a
    /// label with ink box `box`: some point of the segment (sampled at 4000 points) lies inside the
    /// box grown by the plate padding plus the segment's stroke width (its half-width doubled, as
    /// in a play-through frame's active state; 0 for an arrowhead side).
    private static List<String> otherLinesCrossed(Geom g, String ownEdge, double[] box) {
        List<String> found = new ArrayList<>();
        for (var e : g.edges().entrySet()) {
            if (e.getKey().equals(ownEdge)) {
                continue;
            }
            for (double[] s : e.getValue().segments()) {
                double grow = PAD + s[4];
                for (int i = 0; i <= 4000; i++) {
                    double t = i / 4000.0;
                    double x = s[0] + (s[2] - s[0]) * t;
                    double y = s[1] + (s[3] - s[1]) * t;
                    if (x >= box[0] - grow && x <= box[2] + grow && y >= box[1] - grow && y <= box[3] + grow) {
                        found.add(ownEdge + " label " + str(box) + " crosses edge " + e.getKey()
                            + "'s segment " + str(s));
                        break;
                    }
                }
            }
        }
        return found;
    }

    /// Which side of segment `s` the centre of `box` lies on (the sign of the cross product).
    private static double side(double[] s, double[] box) {
        double cx = (box[0] + box[2]) / 2;
        double cy = (box[1] + box[3]) / 2;
        return (s[2] - s[0]) * (cy - s[1]) - (s[3] - s[1]) * (cx - s[0]);
    }

    private static boolean overlaps(double[] a, double[] b) {
        return a[0] < b[2] && b[0] < a[2] && a[1] < b[3] && b[1] < a[3];
    }

    /// The node box holding point `p` (within half a pixel), or null.
    private static double[] nodeAt(Geom g, double[] p) {
        if (p == null) {
            return null;
        }
        for (double[] n : g.nodes().values()) {
            if (p[0] >= n[0] - 0.5 && p[0] <= n[2] + 0.5 && p[1] >= n[1] - 0.5 && p[1] <= n[3] + 0.5) {
                return n;
            }
        }
        return null;
    }

    private static Geom geom(String svg) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        Document doc = f.newDocumentBuilder()
            .parse(new ByteArrayInputStream(svg.getBytes(StandardCharsets.UTF_8)));
        Map<String, EdgeGeom> edges = new LinkedHashMap<>();
        Map<String, double[]> nodes = new LinkedHashMap<>();
        NodeList gs = doc.getElementsByTagName("g");
        for (int i = 0; i < gs.getLength(); i++) {
            Element g = (Element) gs.item(i);
            String role = g.getAttribute("data-sirentide-role");
            String id = g.getAttribute("data-sirentide-id");
            List<Element> kids = children(g);
            if ("edge".equals(role)) {
                List<double[]> labels = new ArrayList<>();
                List<String> ds = new ArrayList<>();
                List<double[]> segs = new ArrayList<>();
                double[] tip = null;
                for (Element c : kids) {
                    if ("line".equals(c.getTagName())) {
                        segs.add(new double[] {num(c, "x1"), num(c, "y1"), num(c, "x2"), num(c, "y2"),
                            num(c, "stroke-width")});
                    } else if ("path".equals(c.getTagName()) && !"#f5f7ff".equals(c.getAttribute("fill"))) {
                        String d = c.getAttribute("d").trim();
                        double[] n = nums(d);
                        if (TRIANGLE.matcher(d).matches()) {
                            tip = new double[] {n[0], n[1]};
                            segs.add(new double[] {n[0], n[1], n[2], n[3], 0});
                            segs.add(new double[] {n[2], n[3], n[4], n[5], 0});
                            segs.add(new double[] {n[4], n[5], n[0], n[1], 0});
                        } else {
                            labels.add(box(n));
                            ds.add(c.getAttribute("d"));
                        }
                    }
                }
                edges.put(id, new EdgeGeom(labels, ds, segs, tip));
            } else if ("node".equals(role) && !kids.isEmpty()) {
                Element s = kids.get(0);
                if ("rect".equals(s.getTagName())) {
                    double x = num(s, "x");
                    double y = num(s, "y");
                    nodes.put(id, new double[] {x, y, x + num(s, "width"), y + num(s, "height")});
                } else {
                    nodes.put(id, box(nums(s.getAttribute("d"))));
                }
            }
        }
        assertFalse(edges.isEmpty(), "the render has edge groups");
        return new Geom(edges, nodes);
    }

    private static List<Element> children(Element g) {
        List<Element> out = new ArrayList<>();
        for (Node n = g.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e) {
                out.add(e);
            }
        }
        return out;
    }

    private static double num(Element e, String attr) {
        return Double.parseDouble(e.getAttribute(attr));
    }

    private static double[] nums(String d) {
        List<Double> out = new ArrayList<>();
        Matcher m = NUM.matcher(d);
        while (m.find()) {
            out.add(Double.parseDouble(m.group()));
        }
        double[] a = new double[out.size()];
        for (int i = 0; i < a.length; i++) {
            a[i] = out.get(i);
        }
        return a;
    }

    private static double[] box(double[] n) {
        double x0 = Double.POSITIVE_INFINITY;
        double y0 = Double.POSITIVE_INFINITY;
        double x1 = Double.NEGATIVE_INFINITY;
        double y1 = Double.NEGATIVE_INFINITY;
        for (int i = 0; i + 1 < n.length; i += 2) {
            x0 = Math.min(x0, n[i]);
            x1 = Math.max(x1, n[i]);
            y0 = Math.min(y0, n[i + 1]);
            y1 = Math.max(y1, n[i + 1]);
        }
        return new double[] {x0, y0, x1, y1};
    }

    private static String sha256(String s) throws Exception {
        return HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    private static String f(double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }

    private static String str(double[] b) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < b.length; i++) {
            sb.append(i == 0 ? "" : ", ").append(f(b[i]));
        }
        return sb.append(']').toString();
    }

    private static String resource(String path) throws Exception {
        try (InputStream in = FlowchartEdgeLabelSideTest.class.getResourceAsStream(path)) {
            assertNotNull(in, "test resource " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
