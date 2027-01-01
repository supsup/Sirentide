package com.sirentide.parse;

import com.sirentide.ir.ClassBox;
import com.sirentide.ir.ClassDiagram;
import com.sirentide.ir.ClassRelation;
import com.sirentide.ir.Matrix;
import com.sirentide.ir.Diagram;
import com.sirentide.ir.DiagramConfig;
import com.sirentide.ir.EdgeStyle;
import com.sirentide.ir.Empty;
import com.sirentide.ir.ErAttribute;
import com.sirentide.ir.ErCardinality;
import com.sirentide.ir.ErDiagram;
import com.sirentide.ir.ErEntity;
import com.sirentide.ir.ErRelation;
import com.sirentide.ir.FlowCluster;
import com.sirentide.ir.RelationKind;
import com.sirentide.ir.RootSystem;
import com.sirentide.ir.FlowEdge;
import com.sirentide.ir.FlowNode;
import com.sirentide.ir.Flowchart;
import com.sirentide.ir.Gantt;
import com.sirentide.ir.GitGraph;
import com.sirentide.ir.Heatmap;
import com.sirentide.ir.GitOp;
import com.sirentide.ir.Journey;
import com.sirentide.ir.Knot;
import com.sirentide.ir.JourneySection;
import com.sirentide.ir.JourneyTask;
import com.sirentide.ir.MathBlock;
import com.sirentide.ir.Mindmap;
import com.sirentide.ir.MindmapNode;
import com.sirentide.ir.Pie;
import com.sirentide.ir.Point;
import com.sirentide.ir.QuadrantChart;
import com.sirentide.ir.Sankey;
import com.sirentide.ir.SankeyFlow;
import com.sirentide.ir.TensorNetwork;
import com.sirentide.ir.Divider;
import com.sirentide.ir.Dynkin;
import com.sirentide.ir.DynkinCartan;
import com.sirentide.ir.SeqBlock;
import com.sirentide.ir.SeqLifecycle;
import com.sirentide.ir.SeqMessage;
import com.sirentide.ir.SeqNote;
import com.sirentide.ir.Sequence;
import com.sirentide.ir.Slice;
import com.sirentide.ir.Snake;
import com.sirentide.ir.StateDiagram;
import com.sirentide.ir.Task;
import com.sirentide.ir.Theme;
import com.sirentide.ir.Timeline;
import com.sirentide.ir.XyChart;
import com.sirentide.ir.YoungDiagram;
import com.sirentide.contract.SirentideContract;
import com.sirentide.layout.AxisScale;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// The Sirentide DSL parser (its own language, not a mermaid subset — docs/DESIGN.md §8). M0
/// recognizes the empty diagram and `pie`. Malformed input degrades to the empty diagram or
/// skips the bad row — it never throws (§6: never fail the bake).
///
/// Pie form:
/// ```
/// pie
///   "Reviews" : 40
///   "Builds"  : 30
/// ```
public final class DslParser {

    private DslParser() {}

    /// Input-trust caps (DESIGN §6/§7: malformed/oversized → inert, never throw, never OOM). Past
    /// a cap the parser degrades to an inert/empty diagram rather than allocating unboundedly.
    /// `MAX_SOURCE_BYTES` is also the read bound the CLI enforces on stdin.
    public static final int MAX_SOURCE_BYTES = 1_000_000;   // 1 MB of DSL source
    public static final int MAX_DATA_ROWS = 10_000;         // rows past this are dropped
    public static final int MAX_LABEL_LEN = 512;            // labels are truncated to this
    // Matrix column cap (robustness plan fe8c5bbc #4): rows are bounded by MAX_DATA_ROWS but the
    // `cols:` header token count — and each row's cell count — were uncapped, so `cols: a,a,…×500k`
    // (or a 500k-cell row) forced a cols×rows grid that OOMs in layout before the emit cap can fire.
    // A matrix wider than this is unreadable anyway; extra columns/cells past it are dropped.
    public static final int MAX_COLUMNS = 200;
    // XyChart series cap (robustness plan fe8c5bbc #5): rows are bounded by MAX_DATA_ROWS but the
    // per-row numeric value-token count (each token = one SERIES) and the `series:` name row were
    // uncapped, so `x: 1 1 …×500k` grew maxSeries to 500k → a seriesCount×KEY_ROW_HEIGHT legend +
    // that many bars/points per row. A chart with more series than this is unreadable; extra series
    // per row and extra names are dropped, never laid out.
    public static final int MAX_SERIES = 100;
    // Flowchart graph caps (DESIGN §6/§7): past these, extra nodes/edges are dropped rather than
    // laid out — bounds the layering work + the shape count on a pathological graph, never throws.
    public static final int MAX_NODES = 500;
    public static final int MAX_EDGES = 1000;
    // Sequence-diagram cap (DESIGN §6/§7): a pathological actor count would blow up the lifeline
    // grid; extra first-seen actors past this are dropped (their messages then skip in layout).
    public static final int MAX_ACTORS = 50;
    // Sequence NOTE cap: messages already stop at MAX_DATA_ROWS, but note directives used to remain
    // uncapped and each one emits a multi-shape annotation band. Keep the two time-axis row kinds
    // symmetric. Unlike a silently-truncated diagram, the first valid note past this cap is retained
    // as the Sequence IR's single MAX_NOTES+1 overflow marker and parsing stops. SequenceLayout
    // rejects that marker before geometry; the diagnostics API reports the named cap degrade.
    public static final int MAX_SEQUENCE_NOTES = Sequence.MAX_NOTES;
    // Sequence block-nesting cap (M2): a pathological `alt`/`loop`/`par` nesting depth would stack
    // unboundedly; opens past this are swallowed (their `end` hits an empty/other stack, inert).
    public static final int MAX_BLOCK_DEPTH = 64;
    // Mindmap depth cap (DESIGN §6/§7): a pathological indentation chain would nest the tree — and the
    // recursive layout/a11y traversal — unboundedly; a node deeper than this is dropped (its subtree
    // then re-parents to the last valid ancestor). Bounds the recursion depth, never throws/OOMs.
    public static final int MAX_MINDMAP_DEPTH = 64;
    // Mindmap tab-indent width: a leading tab counts as this many indent columns (spaces count 1
    // each). A fixed, documented width keeps depth deterministic when tabs + spaces mix.
    public static final int MINDMAP_TAB_WIDTH = 4;
    // Snake-graph continued-fraction caps (plan sirentide-snake-graph-primitive). The COUNT of partial
    // quotients is bounded, each quotient VALUE is clamped, and the running QUOTIENT SUM (which bounds
    // the emitted tile count sum − 1) is bounded by MAX_DATA_ROWS — so a huge CF (`cf: 1000000, …`)
    // can't build a runaway tile list before the output-cap degrade ever runs (mirrors the per-path
    // cap discipline; the quotient sum drives the emitted shape count).
    public static final int MAX_SNAKE_QUOTIENTS = 500;
    public static final int MAX_SNAKE_QUOTIENT = 1000;
    // Tensor-network core cap (mirrors MAX_COLUMNS/MAX_NODES discipline): a `mps`/`mpo` line names a
    // ROW of cores whose canvas width grows linearly with the count, so a pathological chain is
    // bounded here — cores past this are dropped, never OOMs the layout/emit.
    public static final int MAX_TENSOR_CORES = 500;
    // Young-diagram partition caps (plan sirentide-young-diagram-primitive). The COUNT of rows (parts)
    // is bounded by MAX_YOUNG_ROWS, and each part (row length, = box count in that row) is clamped to
    // MAX_YOUNG_PART — so a pathological `rows: 1000000, …` can't OOM the box grid. The running box
    // total is additionally bounded by MAX_DATA_ROWS (mirrors the snake square-total discipline).
    public static final int MAX_YOUNG_ROWS = 500;
    public static final int MAX_YOUNG_PART = 1000;
    // Compatibility alias for the established Dynkin-diagram/shared-catalog boundary. RootSystem
    // independently applies its lower rank-24 closure/pair-work cap after catalog validation.
    public static final int MAX_DYNKIN_RANK = DynkinCartan.MAX_RANK;

    /// True when `src` exceeds {@link #MAX_SOURCE_BYTES} measured in UTF-8 BYTES — the ONE source-cap
    /// envelope, shared by {@link #parse}, {@link #parseConfig} and {@link #detectUnsupportedConstruct}
    /// (plan 933eed50, Marlow sirentide/706 Finding 3). The cheap `length()` guard is a fast reject on
    /// UTF-16 code units (always ≤ the UTF-8 byte count for BMP, but multi-byte chars mean length()
    /// UNDER-counts bytes — a 600k-char `é` string is 1.2 MB of UTF-8 yet only 600k code units), so
    /// this ALSO scans the true UTF-8 byte length with a no-alloc code-point walk (never materializes
    /// a byte[]). Before extraction the detector held only the length() half, so an over-cap multibyte
    /// source was size-rejected by parse and then MISCLASSIFIED by the detector as an unsupported
    /// construct — two hand-maintained copies of one bound, drifted. One envelope, three callers.
    static boolean exceedsSourceCap(String src) {
        if (src.length() > MAX_SOURCE_BYTES) {
            return true;
        }
        long utf8Bytes = 0;
        for (int i = 0, n = src.length(); i < n; ) {
            int cp = src.codePointAt(i);
            utf8Bytes += cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            if (utf8Bytes > MAX_SOURCE_BYTES) {
                return true;
            }
            i += Character.charCount(cp);
        }
        return false;
    }

    public static Diagram parse(String src) {
        if (src == null || src.isBlank()) {
            return new Empty();
        }
        // Oversized source degrades to inert (never parse a runaway input into millions of shapes).
        if (exceedsSourceCap(src)) {
            return new Empty();
        }
        String[] rawLines = src.strip().split("\\R");
        // Strip the OPTIONAL leading CONFIG BLOCK (an optional `sirentide` marker + `%% key: value`
        // directive lines) so the body parse below is unchanged. With no config block the slice is a
        // no-op (bodyStart == 0 ⇒ lines == rawLines) so a no-config bake is BYTE-IDENTICAL (option A).
        // The directives themselves are read by the sibling {@link #parseConfig} (title/theme/direction).
        int bodyStart = preambleEnd(rawLines);
        if (bodyStart >= rawLines.length) {
            return new Empty();   // a config block with no diagram body → inert (never throws)
        }
        String[] lines = bodyLines(rawLines, bodyStart);
        // The header is a TYPE token plus optional whitespace-split MODIFIER tokens (e.g.
        // `pie legend`). Bare `pie`/`xychart`/… stay exactly as before (a lone type token, no
        // modifiers). Unknown/malformed modifiers are simply ignored — the diagram still bakes
        // (DESIGN §6: never fail the bake).
        String[] header = lines[0].strip().split("\\s+");
        String type = canonicalDiagramType(header[0]);
        // THE ALIAS TABLE IS THE ONLY DOOR TO THE DISPATCH SWITCH (plan 8a991947; Fixpoint's
        // attack at sirentide/853).
        //
        // Without this line, a token wired into the switch but ABSENT from the table dispatches
        // when spelled exactly and renders a BLANK SVG at exit 0 on any other casing — which is
        // verbatim the `stateDiagram-v2` defect this plan exists to kill, and it is how the defect
        // arose in the first place: a new SPELLING for an EXISTING type.
        //
        // I first tried to DETECT that with a test that read the switch's case labels out of the
        // source. Fixpoint defeated it in one move — the extractor's regex was line-anchored, so a
        // formatter-realistic wrap (`case "journey"` / newline / `-> …`) silently dropped a token
        // from its own corpus while my positive control still passed, and the same wrap readmitted
        // the defect past the test built to catch it. The lesson I took is not "write a better
        // regex": source-parsing a switch from a test is an arms race the test loses, because the
        // attacker is a formatter.
        //
        // So the property is now STRUCTURAL rather than detected. An un-tabled token cannot reach
        // the switch at all, which makes a switch arm without a table entry DEAD CODE — a
        // maintenance smell — instead of a silent case-sensitivity regression. Behaviour-preserving
        // as of this commit: the completeness suite proves every current switch token is in the
        // table, so nothing reachable today becomes unreachable.
        if (!DIAGRAM_TYPE_ALIASES.containsValue(type)) {
            return new Empty();
        }
        // The off-slice text colour (page-background labels). `color=<value>` overrides the default;
        // an unparseable/illegal colour falls back to the default (never fails the bake).
        String textColor = parseTextColor(header);
        return switch (type) {
            // pie/xychart values are magnitudes → plain numeric parse. `pie legend` (or the `pie
            // key` alias) opts into the left-side colour key; a bare `pie` is legend-off.
            case "pie" -> new Pie(parseData(lines, false), hasLegendModifier(header), textColor);
            case "xychart" -> parseXyChart(lines, header, textColor);
            // timeline values are moments → date-aware parse (bare years stay numeric, ISO dates
            // map to epoch-day) so events place proportionally in time, not evenly by index.
            case "timeline" -> new Timeline(parseData(lines, true), textColor);
            case "gantt" -> parseGantt(lines, textColor);
            case "flowchart" -> parseFlowchart(lines, header, textColor, parseConfig(src).direction());
            case "sequence" -> parseSequence(lines, header, textColor, null);
            // A mermaid-style state diagram — reuses the flowchart graph engine (§5); `statediagram`
            // is an accepted alias of `state`.
            case "state", "statediagram" -> parseStateDiagram(lines, header, textColor, null);
            // A 2×2 positioning matrix — axis-end labels, per-quadrant labels, and `[x,y]` points.
            case "quadrant" -> parseQuadrant(lines, textColor);
            // A categorical comparison / verdict matrix — `cols:` headers + `"row" : v1, v2, …`
            // fixed-vocabulary verdict cells (plan sirentide-comparison-matrix-type). `comparison`
            // is an accepted alias.
            case "matrix", "comparison" -> parseMatrix(lines, textColor);
            // A continuous-score grid — matrix's grammar with 0..1 magnitude cells on a sequential
            // ramp, plus a `scale:` legend-ends directive (plan sirentide-heatmap-type).
            case "heatmap" -> parseHeatmap(lines, textColor);
            // A mermaid-style UML class diagram — `class X { members }` blocks + typed relationships.
            case "classDiagram" -> parseClassDiagram(lines, textColor);
            // A mermaid-style entity-relationship diagram — `ENTITY { rows }` tables + crow-foot
            // cardinality relationships (`A ||--o{ B : label`).
            case "erDiagram" -> parseErDiagram(lines, textColor);
            // A standalone full-size display-math block: the WHOLE body is ONE LaTeX expression
            // (no `$` delimiters), baked centered through the MathFragment seam.
            case "mathblock" -> parseMathBlock(lines);
            // A mermaid-style git commit graph — commit dots on a time axis, one lane per branch, with
            // branch/merge connectors. `gitgraph` is an accepted lowercase alias of `gitGraph`.
            case "gitGraph", "gitgraph" -> parseGitGraph(lines, textColor);
            // A mermaid-style user-journey satisfaction map — an optional `title`, `section` groups,
            // and `<task>: <score 1-5>: <actor>[, …]` rows; tasks plot along x, score on a 1..5 y-axis.
            case "journey" -> parseJourney(lines, textColor);
            // A mermaid-style mindmap — an INDENTATION-defined hierarchy tree. The first (shallowest)
            // body line is the root; each deeper line is a child of the nearest shallower line.
            case "mindmap" -> parseMindmap(lines, textColor);
            // A mermaid-style weighted-flow diagram — CSV-ish `source,target,value` rows; a flow draws
            // as a band whose width tracks its value. `sankey-beta` is mermaid's spelling; `sankey` is
            // the short alias.
            case "sankey", "sankey-beta" -> parseSankey(lines, textColor);
            // A continued-fraction snake graph — a `cf:` line of positive-integer partial quotients
            // `[a1; a2, …]` renders as the canonical Çanakçı–Schiffler square snake (sum − 1 tiles).
            case "snake" -> parseSnake(lines, textColor);
            // A tensor-network diagram (Penrose graphical notation) — a `mps`/`mpo` body line names a
            // chain of tensor cores; layout derives the bond edges + dangling physical legs.
            case "tensornetwork" -> parseTensorNetwork(lines, textColor);
            // A Young diagram — a `rows:` line of positive-integer partition parts `[λ0, λ1, …]` renders
            // as left-justified rows of unit boxes (English convention: longest row on top, stacked down).
            case "young" -> parseYoung(lines, textColor);
            // A classical knot diagram — a `type: trefoil` / `unknot` / `figure8` line selects a
            // built-in alternating knot, drawn as one closed curve with over/under crossings.
            case "knot" -> parseKnot(lines, textColor);
            // A Dynkin diagram — a `type: <X><rank>` line (e.g. `B4`, `E8`, `G2`) renders the named
            // finite-type semisimple-Lie-algebra classification; an unknown/out-of-range type degrades
            // to the inert shell (never throws).
            case "dynkin" -> parseDynkin(lines, textColor);
            // All roots of a finite crystallographic type projected onto a deterministic Coxeter
            // (Petrie) plane. Optional bounded ambient-minimal-distance links are all-or-none.
            case "rootsystem" -> parseRootSystem(lines, textColor);
            default -> new Empty();
        };
    }

    /// Every accepted spelling of a diagram-type header, keyed by its LOWERCASED form, mapped to
    /// the canonical token the dispatch switch keys on (plan 8a991947 slice 1).
    ///
    /// TWO DEFECTS THIS CLOSES, both measured against the shipped 0.6.0 jar. The dispatch was an
    /// exact, case-SENSITIVE match, so (a) `stateDiagram` — real Mermaid, and the spelling an
    /// author copying from Mermaid actually writes — missed the `statediagram` arm by one capital
    /// and rendered a 0x0 SVG at exit 0, and (b) `sequenceDiagram`/`quadrantChart` had no alias at
    /// ALL, so lowercasing alone would not have saved them. Both were silent blanks, via the CLI's
    /// no-args stdin path, which is the README's own documented default Docker invocation.
    ///
    /// The inconsistency is what made it a trap rather than a limitation: `classDiagram`,
    /// `erDiagram` and `gitGraph` already matched Mermaid 1:1, so the surface TAUGHT authors that
    /// Mermaid spellings work — and then three of them silently did not.
    ///
    /// FAIL-CLOSED ON MISS: an unrecognised token is returned UNCHANGED, so it still falls to the
    /// switch's `default` arm. Normalisation must never fuzzy-match a near-miss onto a real type —
    /// silently rendering the WRONG diagram would be a far worse defect than the blank this
    /// replaces. (Making the blank itself loud is slice 2 of the plan; it needs a typed
    /// unsupported-header result the CLI can exit non-zero on, and is deliberately NOT bundled
    /// into this parse-only change.)
    static final java.util.Map<String, String> DIAGRAM_TYPE_ALIASES = java.util.Map.ofEntries(
        // Mermaid spellings whose canonical Sirentide token differs.
        // `graph` is mermaid's ORIGINAL flowchart spelling and still the most-copied one; a
        // snippet pasted from anywhere older than a couple of years opens with it. It resolved to
        // nothing and the whole diagram degraded, which is the same first-contact failure the
        // statediagram/sequencediagram/quadrantchart aliases were added to end.
        //
        // THE HONEST CAVEAT, and the reason this alias is defensible only NOW: mermaid's `graph`
        // and `flowchart` are not the same dialect, and Sirentide's flowchart does not carry
        // mermaid's full shape set or its auto-layout. Accepting the spelling therefore promises
        // a fidelity we do not have — which is exactly why it lands in the same change that
        // corrects README's "full mermaid node-shape set" claim to the named eight. A silent
        // blank teaches nothing; a render plus a documented dialect boundary teaches what is
        // actually true.
        //
        // Followup F1 (sirentide/1009). This comment used to say "to eight of fourteen and names
        // the missing forms" — asserting the very denominator the README correction deliberately
        // REFUSES. The page names the eight it supports and names forms it does not, and claims
        // no total, because "fourteen" is a count of mermaid's set that this parser cannot verify
        // and that moves whenever mermaid moves. Stating it here re-committed, one layer down and
        // in the same change, the exact defect that change fixes. Name what is verifiable; do not
        // restore a denominator to this comment.
        java.util.Map.entry("graph", "flowchart"),
        // `xychart-beta` is mermaid's actual spelling. `sankey-beta` was already admitted (in the
        // switch, at the `case "sankey", "sankey-beta"` arm), so the -beta convention was
        // considered and then applied unevenly — this is the missing half of a decision already
        // taken, not a new one.
        java.util.Map.entry("xychart-beta", "xychart"),
        java.util.Map.entry("statediagram", "state"),
        java.util.Map.entry("statediagram-v2", "state"),
        java.util.Map.entry("sequencediagram", "sequence"),
        java.util.Map.entry("quadrantchart", "quadrant"),
        // Canonical tokens that carry capitals — listed so the lookup is uniformly
        // case-insensitive rather than case-insensitive only for the types that were broken.
        java.util.Map.entry("classdiagram", "classDiagram"),
        java.util.Map.entry("erdiagram", "erDiagram"),
        java.util.Map.entry("gitgraph", "gitGraph"),
        // All-lowercase canonical tokens, mapped to themselves so a SHOUTED or MixedCase header
        // resolves too. Enumerated rather than derived: the switch labels are the contract, and a
        // derived list would drift silently the day a new type is added without one.
        java.util.Map.entry("pie", "pie"),
        java.util.Map.entry("xychart", "xychart"),
        java.util.Map.entry("timeline", "timeline"),
        java.util.Map.entry("gantt", "gantt"),
        java.util.Map.entry("flowchart", "flowchart"),
        java.util.Map.entry("sequence", "sequence"),
        java.util.Map.entry("state", "state"),
        java.util.Map.entry("quadrant", "quadrant"),
        java.util.Map.entry("matrix", "matrix"),
        java.util.Map.entry("comparison", "comparison"),
        java.util.Map.entry("heatmap", "heatmap"),
        java.util.Map.entry("mathblock", "mathblock"),
        java.util.Map.entry("journey", "journey"),
        java.util.Map.entry("mindmap", "mindmap"),
        java.util.Map.entry("sankey", "sankey"),
        java.util.Map.entry("sankey-beta", "sankey-beta"),
        java.util.Map.entry("snake", "snake"),
        java.util.Map.entry("tensornetwork", "tensornetwork"),
        java.util.Map.entry("young", "young"),
        java.util.Map.entry("knot", "knot"),
        java.util.Map.entry("dynkin", "dynkin"),
        java.util.Map.entry("rootsystem", "rootsystem"));

    /// Resolve a header token to its canonical dispatch key, case-insensitively. An unrecognised
    /// token is returned VERBATIM so it reaches `default` — see the fail-closed note above.
    static String canonicalDiagramType(String raw) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        return DIAGRAM_TYPE_ALIASES.getOrDefault(raw.toLowerCase(java.util.Locale.ROOT), raw);
    }

    /// The optional leading marker line that names the DSL (accepted + ignored, mermaid-`sirentide`
    /// style). It never carries data — it is a human affordance at the top of a config block.
    private static final String CONFIG_MARKER = "sirentide";

    /// The leading token of a config DIRECTIVE line: `%% key: value` (mermaid's comment prefix, reused
    /// as the config channel). A line in the preamble that starts with this + has a `key: value` body
    /// is a directive; anything else in the preamble (a blank line, the marker) is skipped.
    private static final String CONFIG_DIRECTIVE = "%%";

    /// The index where the diagram BODY starts — i.e. the count of leading preamble lines (blank lines,
    /// the optional `sirentide` marker, and `%% …` config directives). Scans from the top and stops at
    /// the FIRST line that is none of those — the diagram's type header. With no preamble this returns 0
    /// (so the body is the whole source, byte-identical to the pre-config parser). Shared by
    /// {@link #parse} (which slices the preamble off) and {@link #parseConfig} (which reads it). A body
    /// line spelled like a directive is NOT at risk: the scan only consumes preamble UP TO the first
    /// non-preamble (type) line, so a `%%` inside the body (after the type line) is left to the type
    /// parser exactly as before.
    /// The diagram BODY: the source minus the preamble, with `%%` COMMENT lines blanked.
    ///
    /// <p>Mermaid's comment syntax is `%% text`. Sirentide honors `%%` in the PREAMBLE as its config
    /// channel ({@link #parseConfig}), and until now left a `%%` line in the body to the type parser —
    /// which is how the most-copied line in any mermaid snippet became a DRAWN NODE wearing the comment
    /// as its name. Measured before the fix: flowchart, stateDiagram-v2 and mindmap all leaked it at
    /// outcome=OK; sequence and pie already dropped it. A comment rendering as content is the
    /// silent-WRONG class this parser keeps closing one member at a time.
    ///
    /// <p>BLANKED, NOT REMOVED, and that is load-bearing: diagnostics report 1-based PHYSICAL line
    /// numbers, so deleting a line would silently shift every later line's reported position. Blank
    /// lines are already skipped by every type parser, so blanking is a no-op for them.
    ///
    /// <p>ONE PRODUCER for all three public entry points ({@link #parse}, {@link
    /// #detectUnsupportedConstruct}, {@link #flowchartBodyCensus}) so they cannot disagree about what
    /// the body IS. That matters beyond tidiness: the census feeds the dropped-statement caveat, so a
    /// comment visible to the census but not to the parse would report a phantom "1 statement was
    /// dropped" on every commented diagram. A comment is intentional syntax, not a lost statement.
    ///
    /// <p>Returns the INPUT array unchanged when there is no preamble and no comment, so a plain source
    /// still bakes byte-identically.
    private static String[] bodyLines(String[] rawLines, int bodyStart) {
        String[] sliced = bodyStart == 0
            ? rawLines
            : java.util.Arrays.copyOfRange(rawLines, bodyStart, rawLines.length);
        String[] out = null;
        for (int i = 0; i < sliced.length; i++) {
            if (sliced[i].strip().startsWith(CONFIG_DIRECTIVE)) {
                if (out == null) {
                    out = sliced.clone();   // copy-on-first-write: never mutate the caller's array
                }
                out[i] = "";
            }
        }
        return out == null ? sliced : out;
    }

    private static int preambleEnd(String[] lines) {
        int i = 0;
        while (i < lines.length) {
            String s = lines[i].strip();
            if (s.isEmpty() || s.equals(CONFIG_MARKER) || s.startsWith(CONFIG_DIRECTIVE)) {
                i++;
            } else {
                break;
            }
        }
        return i;
    }

    /// Parses the leading CONFIG BLOCK into a {@link DiagramConfig} — the type-agnostic directive
    /// header (`%% title:` / `%% theme:` / `%% direction:`) that precedes the diagram body, for ANY
    /// type. Read INDEPENDENTLY of {@link #parse} (which strips the same preamble) so the render entry
    /// can thread title/theme/direction into a11y + emit while the body parse stays untouched.
    ///
    /// Robustness (DESIGN §6): a null/blank/oversized source, an unknown key, an unrecognized value, or
    /// a malformed directive (no colon) ALL degrade to the relevant default — this NEVER throws + never
    /// fails the bake. No config block at all → {@link DiagramConfig#DEFAULT}. `%%{init:{…}}%%`
    /// (mermaid's own init syntax) parses to key `{init…` which is unknown → ignored (inert), so a
    /// mermaid-style block is harmless rather than an error.
    public static DiagramConfig parseConfig(String src) {
        if (src == null || src.isBlank() || exceedsSourceCap(src)) {
            return DiagramConfig.DEFAULT;
        }
        String[] lines = src.strip().split("\\R");
        int bodyStart = preambleEnd(lines);
        String title = null;
        Theme theme = Theme.DEFAULT;
        String direction = null;
        String caption = null;
        for (int i = 0; i < bodyStart; i++) {
            String s = lines[i].strip();
            if (!s.startsWith(CONFIG_DIRECTIVE)) {
                continue;   // a blank line or the `sirentide` marker — not a directive
            }
            String rest = s.substring(CONFIG_DIRECTIVE.length()).strip();
            int colon = rest.indexOf(':');
            if (colon < 0) {
                continue;   // a `%%` with no `key: value` → malformed, ignored (never throws)
            }
            String key = rest.substring(0, colon).strip().toLowerCase(java.util.Locale.ROOT);
            String value = rest.substring(colon + 1).strip();
            switch (key) {
                case "title" -> {
                    if (!value.isEmpty()) {
                        title = cap(value);   // capped like every label (bounded, never blows up output)
                    }
                }
                case "theme" -> theme = Theme.fromToken(value);   // unknown value → DEFAULT (inert)
                case "caption", "note" -> {
                    // A visible annotation rendered below the diagram (plan
                    // sirentide-caption-note-directive). `note` is an alias. Capped like a label.
                    if (!value.isEmpty()) {
                        caption = cap(value);
                    }
                }
                case "direction" -> {
                    String d = value.toUpperCase(java.util.Locale.ROOT);
                    if (d.equals("TD") || d.equals("LR")) {
                        direction = d;
                    }
                    // An unknown direction stays null (ignored) rather than failing the bake.
                }
                default -> {
                    // An unknown key is IGNORED (inert) — a typo/forward key never fails the bake.
                }
            }
        }
        return new DiagramConfig(title, theme, direction, caption);
    }

    /// The off-slice text fill from an optional `color=<value>` header modifier. The value must
    /// match the SirentideContract COLOR grammar (`#rrggbb` | `currentColor` | `none`); an invalid
    /// or unparseable colour degrades to the default `currentColor` rather than failing the bake
    /// (DESIGN §6). Order-independent with `legend`/`key` — it is just another header token.
    private static String parseTextColor(String[] header) {
        for (int i = 1; i < header.length; i++) {
            String tok = header[i];
            if (tok.startsWith("color=")) {
                String value = tok.substring("color=".length());
                if (SirentideContract.isColor(value)) {
                    // Normalize so a 3-digit `color=#333` reaches the emitter as `#333333`.
                    return SirentideContract.normalizeColor(value);
                }
                // Illegal colour → stop looking and use the default (a typo never fails the bake).
                return "currentColor";
            }
        }
        return "currentColor";
    }

    /// The default node/head box fill from an optional `nodecolor=<hex>` header modifier (flowchart
    /// nodes, state boxes, sequence actor heads). HEX-ONLY (like a per-item fill: a box needs a
    /// concrete swatch — `currentColor`/`none` are meaningless and are the H1 contrast footgun), so a
    /// non-hex value degrades to `null` = the layout's built-in default (never fails the bake, DESIGN
    /// §6). Normalized to canonical `#rrggbb`. Order-independent with the other header tokens.
    private static String parseNodeColor(String[] header) {
        for (int i = 1; i < header.length; i++) {
            String tok = header[i];
            if (tok.startsWith("nodecolor=")) {
                String value = tok.substring("nodecolor=".length());
                if (SirentideContract.isHexColor(value)) {
                    return SirentideContract.normalizeColor(value);
                }
                return null;   // invalid → the built-in default fill (a typo never fails the bake)
            }
        }
        return null;
    }

    /// True iff a pie header carries the `legend` modifier (alias `key`). Any other modifier token
    /// is ignored (degrade gracefully → plain pie), so a typo never fails the bake.
    private static boolean hasLegendModifier(String[] header) {
        for (int i = 1; i < header.length; i++) {
            if (header[i].equals("legend") || header[i].equals("key")) {
                return true;
            }
        }
        return false;
    }

    /// The xychart render mode from an optional header modifier: `line` or `scatter`; anything else
    /// (or absent) is the default `bars`. Order-independent with `legend`/`key`/`color=` — just
    /// another header token, so a typo degrades to bars rather than failing the bake (DESIGN §6).
    private static String parseXyMode(String[] header) {
        for (int i = 1; i < header.length; i++) {
            if (header[i].equals("line")) {
                return "line";
            }
            if (header[i].equals("scatter")) {
                return "scatter";
            }
        }
        return "bars";
    }

    /// Parses an xychart: single-series bars (the default, byte-identical to before) OR a
    /// multi-series line/scatter/grouped-bars chart.
    ///
    /// A category row is `"label" : v1 [v2 v3 …] [#hex]`. Whitespace-split numeric tokens after the
    /// colon are the per-series values (series count = the MAX row's length); a shorter row means the
    /// trailing series have NO point at that category (a gap, skipped — never zeroed). A trailing
    /// `#hex` is honoured as the per-item bar colour ONLY on a single-value (single-series) row —
    /// with more than one value there are no per-item colours (series colours come from the palette
    /// by series index). An optional FIRST body line `series: A, B, C` names the legend series
    /// (comma-split, `cap()`'d); otherwise the legend labels default to `Series 1..N`.
    ///
    /// BYTE-COMPAT: a single-series `bars` chart routes through the LEGACY {@link XyChart} shape
    /// (a `Slice` list, `series == null`) so its layout/emit is unchanged.
    ///
    /// A `numeric` header modifier hands the body to {@link #parseXyNumeric} instead (a continuous x
    /// axis; grammar and row-problem list in {@link XyChart}'s class note). Without it nothing here
    /// changed.
    private static Diagram parseXyChart(String[] lines, String[] header, String textColor) {
        String mode = parseXyMode(header);
        boolean legend = hasLegendModifier(header);
        if (hasNumericModifier(header)) {
            return parseXyNumeric(lines, mode, legend, textColor, null);
        }

        List<String> seriesNames = null;
        List<String> labels = new ArrayList<>();
        List<double[]> rows = new ArrayList<>();
        List<String> singleColors = new ArrayList<>();   // per-row single-series colour (else null)
        int maxSeries = 0;

        for (int i = 1; i < lines.length && rows.size() < MAX_DATA_ROWS; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            int colon = line.lastIndexOf(':');
            if (colon < 0) {
                continue;
            }
            String key = line.substring(0, colon).strip();
            String rest = line.substring(colon + 1).strip();
            // An optional `series: A, B, C` naming row — only when it is the FIRST body row seen.
            if (seriesNames == null && rows.isEmpty() && key.equals("series")) {
                seriesNames = new ArrayList<>();
                for (String name : rest.split(",")) {
                    if (seriesNames.size() >= MAX_SERIES) {
                        break;   // robustness fe8c5bbc #5: bound the series-name row
                    }
                    String s = cap(name.strip());
                    if (!s.isEmpty()) {
                        seriesNames.add(s);
                    }
                }
                continue;
            }
            String label = cap(unquote(key));
            // Walk the whitespace-split value tokens: leading NUMERIC tokens are the series values;
            // the FIRST non-numeric token stops the scan, and if it is the LAST token and a hex
            // colour it becomes the (single-series-only) per-item fill.
            String[] toks = rest.split("\\s+");
            List<Double> vals = new ArrayList<>();
            String color = null;
            for (int t = 0; t < toks.length && vals.size() < MAX_SERIES; t++) {
                if (toks[t].isEmpty()) {
                    continue;
                }
                double v;
                try {
                    v = Double.parseDouble(toks[t]);
                } catch (NumberFormatException e) {
                    // A trailing hex token → candidate per-item colour (kept only if single-series
                    // below); any other non-numeric token just ends the value scan (never throws).
                    if (t == toks.length - 1 && SirentideContract.isHexColor(toks[t])) {
                        color = SirentideContract.normalizeColor(toks[t]);
                    }
                    break;
                }
                if (!Double.isFinite(v)) {
                    break;   // NaN/Infinity (incl. "1e400") ends the scan — never reaches layout
                }
                vals.add(v);
            }
            if (vals.isEmpty()) {
                continue;   // no numeric value → malformed row, skip (never fail the bake)
            }
            double[] arr = new double[vals.size()];
            for (int k = 0; k < arr.length; k++) {
                arr[k] = vals.get(k);
            }
            labels.add(label);
            rows.add(arr);
            singleColors.add(vals.size() == 1 ? color : null);
            maxSeries = Math.max(maxSeries, arr.length);
        }

        // Single-series BARS → the legacy Slice-list shape (byte-identical output). A single-series
        // line/scatter chart still routes through the multi path (it is a NEW render mode, not the
        // pinned bar golden).
        if (mode.equals("bars") && maxSeries <= 1) {
            List<Slice> bars = new ArrayList<>();
            for (int i = 0; i < rows.size(); i++) {
                bars.add(new Slice(labels.get(i), rows.get(i)[0], singleColors.get(i), null));
            }
            return new XyChart(bars, textColor);
        }

        // Multi-series (or line/scatter): `bars` carries only the category LABELS (its value slot
        // holds series 0 for convenience, unused by the multi layout); `series` carries the grid.
        List<Slice> bars = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            bars.add(new Slice(labels.get(i), rows.get(i)[0], null, null));
        }
        return new XyChart(bars, rows, seriesNames, mode, legend, textColor);
    }

    // ---- numeric-x xychart (plan c880b12e, numeric-x slice) -----------------------------------

    /// The header modifier that puts an xychart on a NUMERIC x axis. Order-free beside `line`,
    /// `scatter`, `legend`/`key` and `color=`, like every other xychart modifier.
    static final String XY_NUMERIC = "numeric";

    /// A numeric x or y value outside this magnitude band (other than 0) is refused with a caveat:
    /// past 1e15 a plain-decimal tick label stops being exact and grows past any axis; below 1e-12 it
    /// needs more than a dozen leading zeros. Both ends keep every tick label a legible plain decimal.
    static final double XY_NUMERIC_MAX_MAGNITUDE = 1e15;
    static final double XY_NUMERIC_MIN_MAGNITUDE = 1e-12;

    /// A plain decimal number token: no hex float, no `d`/`f` suffix, no `NaN`/`Infinity` (which
    /// `Double.parseDouble` all accept).
    private static final java.util.regex.Pattern XY_DECIMAL =
        java.util.regex.Pattern.compile("[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?");

    private static boolean hasNumericModifier(String[] header) {
        for (int i = 1; i < header.length; i++) {
            if (header[i].equals(XY_NUMERIC)) {
                return true;
            }
        }
        return false;
    }

    /// One problem the numeric-x parse found with a row: `line` is a 0-based BODY index while the
    /// parse runs (the census converts it to the 1-based physical line), `text` the row as written
    /// (bounded), `issue` an author-facing clause that says what happened to the row.
    public record XyRowIssue(int line, String text, String issue) {}

    /// Every row problem a numeric-x xychart parse found, in line order. `total` is exact; `issues`
    /// keeps the first {@link #MAX_DROPS_REPORTED}, the same bound the flowchart census uses.
    public record XyNumericCensus(int total, List<XyRowIssue> issues) {
        public XyNumericCensus {
            issues = List.copyOf(issues);
        }
    }

    /// The observer {@link #parseXyNumeric} reports to when the diagnostics entry asks for a census.
    /// Null on a rendering parse, so the bake does no extra work. CONTRACT FOR FUTURE EDITS: every
    /// path in that parse that drops, truncates, reorders or partially draws an authored row must
    /// call {@link #issue}; a path the sink cannot see is a silent loss.
    private static final class XyRowSink {
        private final int bodyStart;
        private final List<XyRowIssue> issues = new ArrayList<>();

        XyRowSink(int bodyStart) {
            this.bodyStart = bodyStart;
        }

        /// The 1-based physical line of body index `i`, for a message that cites another row.
        int physical(int i) {
            return bodyStart + i + 1;
        }

        void issue(int i, String text, String issue) {
            String shown = text.length() > MAX_DROPPED_TEXT ? text.substring(0, MAX_DROPPED_TEXT) + "..." : text;
            issues.add(new XyRowIssue(physical(i), shown, issue));
        }
    }

    /// Census a NUMERIC-x xychart source: every row the parse could not draw as written (plan
    /// c880b12e). Returns null when `src` is not an `xychart … numeric` source (or is blank or over
    /// the source cap). Re-runs the real parse with an observing sink, like
    /// {@link #flowchartBodyCensus}, so the census cannot disagree with what rendered. Never throws.
    public static XyNumericCensus xyNumericCensus(String src) {
        if (src == null || src.isBlank() || exceedsSourceCap(src)) {
            return null;
        }
        String[] rawLines = src.split("\\R");
        int bodyStart = preambleEnd(rawLines);
        if (bodyStart >= rawLines.length) {
            return null;
        }
        String[] lines = bodyLines(rawLines, bodyStart);
        String[] header = lines[0].strip().split("\\s+");
        if (!canonicalDiagramType(header[0]).equals("xychart") || !hasNumericModifier(header)) {
            return null;
        }
        XyRowSink sink = new XyRowSink(bodyStart);
        parseXyNumeric(lines, parseXyMode(header), false, null, sink);
        List<XyRowIssue> all = new ArrayList<>(sink.issues);
        all.sort(java.util.Comparator.comparingInt(XyRowIssue::line));   // stable: same-line order kept
        return new XyNumericCensus(all.size(), all.subList(0, Math.min(all.size(), MAX_DROPS_REPORTED)));
    }

    /// A parsed numeric token, or the reason it is not one (exactly one of the two is set).
    private record XyNum(double value, String problem) {}

    private static XyNum xyNumber(String tok) {
        if (!XY_DECIMAL.matcher(tok).matches()) {
            String t = tok.toLowerCase(java.util.Locale.ROOT).replaceFirst("^[+-]", "");
            if (t.equals("nan") || t.equals("infinity") || t.equals("inf")) {
                return new XyNum(0, "which is not finite");
            }
            return new XyNum(0, "which is not a number");
        }
        double v = Double.parseDouble(tok);
        if (!Double.isFinite(v)) {
            return new XyNum(0, "which is not finite (it overflows a double)");
        }
        double a = Math.abs(v);
        // UNDERFLOW: `1e-400` parses to exactly 0, which the band below would take as a legal 0 and
        // draw at 0. A zero is a zero only when its token says so: no nonzero digit in the mantissa
        // (`0`, `-0`, `0.000`, `0e5`). Any other token that came out as 0 was below the band.
        if (a > XY_NUMERIC_MAX_MAGNITUDE || (a != 0 && a < XY_NUMERIC_MIN_MAGNITUDE)
                || (a == 0 && mantissaHasNonzeroDigit(tok))) {
            return new XyNum(0, "which is outside the supported magnitude range (0, or 1e-12 to 1e15)");
        }
        return new XyNum(v, null);
    }

    /// True when the part of a decimal token before its exponent holds a digit other than 0.
    private static boolean mantissaHasNonzeroDigit(String tok) {
        for (int i = 0; i < tok.length(); i++) {
            char c = tok.charAt(i);
            if (c == 'e' || c == 'E') {
                return false;
            }
            if (c >= '1' && c <= '9') {
                return true;
            }
        }
        return false;
    }

    /// One accepted row while the numeric parse runs: its x, the x token as written, its values, and
    /// its body index (for issues found after the walk).
    private record XyNumRow(double x, String label, double[] values, int line, String text) {}

    /// The explicit GAP token (ruling R2): a y value written `na` (exactly; `NA`, `Na` and `-` are not
    /// it) says the series has no value at that x, so the line breaks there and nothing is drawn. It
    /// is silent, because the author stated it; an implicit short row stays caveated.
    static final String XY_GAP = "na";

    /// One numeric parse pass: the chart, and whether it put an `na` in the only series a
    /// single-series chart has (which the caller answers by re-running the pass to refuse those rows).
    private record XyNumericPass(XyChart chart, boolean loneSeriesGap) {}

    /// Parses an `xychart … numeric` body (see {@link XyChart}'s class note for the grammar and the
    /// row-problem list). `sink` is null on a rendering parse.
    ///
    /// TWO PASSES ONLY FOR `na` IN A SINGLE-SERIES CHART. Whether a chart has one series is known only
    /// after every row is read (an unnamed chart counts its widest row), and a refused row must not
    /// count toward the row cap or claim its x for the duplicate check. So the first pass reads `na`
    /// as a gap everywhere; if the chart turned out to have one series and some row's series-1 value
    /// was `na`, the body is parsed again with those rows refused as they are met. Every other source
    /// takes the first pass, whose issues are handed to `sink` unchanged.
    private static Diagram parseXyNumeric(String[] lines, String mode, boolean legend, String textColor,
                                          XyRowSink sink) {
        XyRowSink trial = sink == null ? null : new XyRowSink(sink.bodyStart);
        XyNumericPass first = parseXyNumericPass(lines, mode, legend, textColor, trial, false);
        if (!first.loneSeriesGap()) {
            if (sink != null) {
                sink.issues.addAll(trial.issues);
            }
            return first.chart();
        }
        return parseXyNumericPass(lines, mode, legend, textColor, sink, true).chart();
    }

    private static XyNumericPass parseXyNumericPass(String[] lines, String mode, boolean legend,
                                                    String textColor, XyRowSink sink, boolean refuseLoneGap) {
        if (mode.equals("bars")) {
            mode = "line";   // no numeric bar mode: a numeric chart without `scatter` is a line
        }
        boolean line = mode.equals("line");
        List<String> seriesNames = null;
        List<XyNumRow> rows = new ArrayList<>();
        Map<Double, Integer> firstAt = new java.util.HashMap<>();
        boolean firstBodyRow = true;
        double maxX = Double.NEGATIVE_INFINITY;
        for (int i = 1; i < lines.length; i++) {
            String text = lines[i].strip();
            if (text.isEmpty()) {
                continue;
            }
            boolean wasFirst = firstBodyRow;
            firstBodyRow = false;
            if (rows.size() >= MAX_DATA_ROWS) {
                if (sink != null) {
                    sink.issue(i, text, "is past the " + MAX_DATA_ROWS
                        + "-row cap, so it and every later row were dropped");
                }
                break;
            }
            int colon = text.lastIndexOf(':');
            if (colon < 0) {
                if (sink != null) {
                    sink.issue(i, text, "has no `:` between its x and its y values, so the row was dropped");
                }
                continue;
            }
            String key = text.substring(0, colon).strip();
            String rest = text.substring(colon + 1).strip();
            if (key.equals("series")) {
                if (wasFirst) {
                    seriesNames = new ArrayList<>();
                    for (String name : rest.split(",")) {
                        if (seriesNames.size() >= MAX_SERIES) {
                            break;
                        }
                        String n = cap(name.strip());
                        if (!n.isEmpty()) {
                            seriesNames.add(n);
                        }
                    }
                } else if (sink != null) {
                    sink.issue(i, text, "is a `series:` row but not the first row (only the first row can "
                        + "name the series), so it was dropped");
                }
                continue;
            }
            String xTok = unquote(key).strip();
            XyNum x = xyNumber(xTok);
            if (x.problem() != null) {
                if (sink != null) {
                    String why = xTok.equals(XY_GAP)
                        ? "which marks a missing y value and cannot stand for an x" : x.problem();
                    sink.issue(i, text, "has x `" + xTok + "`, " + why + ", so the row was dropped");
                }
                continue;
            }
            if (rest.isEmpty()) {
                if (sink != null) {
                    sink.issue(i, text, "has no y value, so the row was dropped");
                }
                continue;
            }
            String[] toks = rest.split("\\s+");
            double[] vals = new double[Math.min(toks.length, MAX_SERIES)];
            String bad = null;
            for (int t = 0; t < vals.length && bad == null; t++) {
                if (toks[t].equals(XY_GAP)) {
                    if (refuseLoneGap && t == 0) {
                        bad = "has `" + XY_GAP + "` for its y, but the chart has one series and `" + XY_GAP
                            + "` marks a series missing at an x where another series has a value, so the row"
                            + " was dropped";
                    } else {
                        vals[t] = Double.NaN;   // a gap: no point, and the line breaks here
                    }
                    continue;
                }
                XyNum y = xyNumber(toks[t]);
                if (y.problem() != null) {
                    String hint = toks[t].equalsIgnoreCase(XY_GAP) ? " (the gap token is lowercase `"
                        + XY_GAP + "`)" : "";
                    bad = "has y value `" + toks[t] + "` (series " + (t + 1) + "), " + y.problem() + hint
                        + ", so the row was dropped";
                } else {
                    vals[t] = y.value();
                }
            }
            if (bad != null) {
                if (sink != null) {
                    sink.issue(i, text, bad);
                }
                continue;
            }
            if (toks.length > MAX_SERIES && sink != null) {
                sink.issue(i, text, "has " + toks.length + " values, past the " + MAX_SERIES
                    + "-series cap, so the values past " + MAX_SERIES + " were dropped");
            }
            double xv = x.value() == 0 ? 0.0 : x.value();   // -0 and 0 are one x
            if (line) {
                Integer first = firstAt.get(xv);
                if (first != null) {
                    if (sink != null) {
                        sink.issue(i, text, "repeats x " + xTok + " from line " + sink.physical(first)
                            + " (a line has one y per x), so the later row was dropped");
                    }
                    continue;
                }
                firstAt.put(xv, i);
                if (xv < maxX && sink != null) {
                    sink.issue(i, text, "has x " + xTok + " out of order (an earlier row has a larger x); "
                        + "the line is drawn with its rows sorted by x");
                }
                maxX = Math.max(maxX, xv);
            }
            rows.add(new XyNumRow(xv, cap(xTok), vals, i, text));
        }

        int named = seriesNames == null ? 0 : seriesNames.size();
        int seriesCount = named;
        if (named == 0) {
            for (XyNumRow r : rows) {
                seriesCount = Math.max(seriesCount, r.values().length);
            }
        }
        List<XyNumRow> kept = new ArrayList<>(rows.size());
        for (XyNumRow r : rows) {
            double[] v = r.values();
            if (v.length > seriesCount) {
                if (sink != null) {
                    sink.issue(r.line(), r.text(), "has " + v.length + " values but `series:` names "
                        + seriesCount + ", so the extra value" + (v.length - seriesCount == 1 ? " was" : "s were")
                        + " dropped");
                }
                v = java.util.Arrays.copyOf(v, seriesCount);
            } else if (v.length < seriesCount && sink != null) {
                sink.issue(r.line(), r.text(), "has " + v.length + " of " + seriesCount
                    + " series values, so series " + (v.length + 1)
                    + (v.length + 1 == seriesCount ? "" : ".." + seriesCount) + " "
                    + (v.length + 1 == seriesCount ? "has" : "have") + " no point at x " + r.label());
            }
            kept.add(new XyNumRow(r.x(), r.label(), v, r.line(), r.text()));
        }
        // Rows ascend in x (stable, so a scatter's repeated x keep their written order).
        kept.sort(java.util.Comparator.comparingDouble(XyNumRow::x));
        List<Slice> labels = new ArrayList<>(kept.size());
        List<double[]> grid = new ArrayList<>(kept.size());
        double[] xs = new double[kept.size()];
        boolean loneSeriesGap = false;
        for (int k = 0; k < kept.size(); k++) {
            XyNumRow r = kept.get(k);
            double first = r.values().length > 0 ? r.values()[0] : 0;
            if (Double.isNaN(first)) {
                loneSeriesGap |= seriesCount <= 1;
                first = 0;   // the Slice carries the row's label; a gap has no value to give it
            }
            labels.add(new Slice(r.label(), first, null, null));
            grid.add(r.values());
            xs[k] = r.x();
        }
        return new XyNumericPass(new XyChart(labels, grid, seriesNames, mode, legend, textColor, xs),
            loneSeriesGap);
    }

    /// Parses gantt rows: `"Task" : start-end` (two numbers on a shared time axis). A malformed
    /// row is skipped (never fails the bake).
    private static Diagram parseGantt(String[] lines, String textColor) {
        List<Task> tasks = new ArrayList<>();
        for (int i = 1; i < lines.length && tasks.size() < MAX_DATA_ROWS; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            int colon = line.lastIndexOf(':');
            if (colon < 0) {
                continue;
            }
            String label = cap(unquote(line.substring(0, colon).strip()));
            // Peel an OPTIONAL trailing `#hex` colour token off the END first, BEFORE the range
            // split — so `"Design" : 0-3 #4e79a7` gives range=`0-3` (the numeric dash still splits
            // cleanly) and colour=`#4e79a7`, and an ISO `2020-01-01 - 2020-06-01 #abcdef` keeps its
            // ` - ` delimiter intact. A non-colour trailing token is left on the range (palette).
            String[] pc = peelColor(line.substring(colon + 1).strip());
            String range = pc[0];
            String color = pc[1];
            // Split start from end. ISO date ranges use a ` - ` delimiter (so the dashes INSIDE a
            // `2020-01-01` date are not mistaken for the range separator — the old first-dash split
            // broke absolute dates); the bare-numeric `start-end` form still splits on its lone dash.
            String startTok;
            String endTok;
            int sep = range.indexOf(" - ");
            if (sep >= 0) {
                startTok = range.substring(0, sep).strip();
                endTok = range.substring(sep + 3).strip();
            } else {
                int dash = range.indexOf('-', 1);   // skip a leading sign; find the numeric separator
                if (dash <= 0) {
                    continue;
                }
                startTok = range.substring(0, dash).strip();
                endTok = range.substring(dash + 1).strip();
            }
            try {
                double start = AxisScale.parseDomainValue(startTok);
                double end = AxisScale.parseDomainValue(endTok);
                // Non-finite (NaN / Infinity, incl. Double.parseDouble("1e400") == Infinity, which
                // throws NO exception) must not reach layout/emit — skip the row (never fail bake).
                if (!Double.isFinite(start) || !Double.isFinite(end)) {
                    continue;
                }
                tasks.add(new Task(label, start, end, color));
            } catch (NumberFormatException e) {
                // Skip a malformed / unparseable-date row (loud-not-silent: dropped, never misplaced).
            }
        }
        return new Gantt(tasks, textColor);
    }

    /// Parses a flowchart: a directed graph, one edge (or one lone node) per body line.
    /// ```
    /// flowchart TD
    ///   A[Start] --> B[Process]
    ///   B --> C[End]
    /// ```
    /// Header: `flowchart` optionally followed by a `TD` or `LR` direction token. Precedence:
    /// an EXPLICIT header token wins; with no header token the `%% direction:` config directive
    /// (`configDirection`, {@code null} when absent/unknown) is the fallback; with neither it is `TD`.
    /// So `flowchart LR` is always LR, a bare `flowchart` under `%% direction: LR` is LR, and a bare
    /// `flowchart` with no config stays TD (byte-identical to before this fallback existed). Each
    /// body line is a `-->`-separated CHAIN of endpoints where an endpoint is a bare `id`,
    /// `id[Label]`, or `id{Label}`; a line with no top-level `-->` is a lone node declaration. A
    /// chained `A --> B --> C` expands to edges A→B and B→C (any length); an edge label rides its
    /// OWN hop (`A -->|yes| B -->|no| C` = A-yes→B, B-no→C). A node's label is its FIRST decorated
    /// occurrence (a node that is never bracketed uses its id as its label). Nodes register in
    /// first-seen order.
    ///
    /// The `-->` split is OPERATOR-SCANNED, not a blind `indexOf`: it only splits on a `-->` that is
    /// OUTSIDE any `[...]`, `{...}`, or `|...|` span (see {@link #topLevelEdges}). So `A[a-->b] --> C`
    /// is one edge A→C with A labeled `a-->b` (the bracket-embedded arrow is NOT a separator), and a
    /// label-embedded `|a-->b|` is inert. A malformed line drops WHOLE (loud-not-silent, DESIGN §6),
    /// never half-drawn: an unterminated `A[Start` (no `]`), trailing junk after a closed delimiter
    /// (`A[Start] junk`), a nested/unbalanced bracket (`A[Start --> B[End]`), an empty endpoint, or a
    /// missing closing edge-label pipe all drop the line. Caps: {@link #MAX_NODES}/{@link #MAX_EDGES}
    /// bound the graph. Empty body → a Flowchart with no nodes (still a flowchart, so `flowchart`
    /// round-trips — NOT degraded to Empty).
    private static Diagram parseFlowchart(String[] lines, String[] header, String textColor,
            String configDirection) {
        return parseFlowchart(lines, header, textColor, configDirection, null);
    }

    /// The flowchart parse, with an OPTIONAL {@link BodySink} that OBSERVES the walk (plan 650d6425).
    /// `sink` is `null` for every rendering parse, so the bake is byte-identical; the diagnostics
    /// entry passes one to learn WHY a body produced an empty graph. The sink rides the REAL loop on
    /// purpose: a second scanner that re-derived "which lines drop" would be a copy of this method's
    /// control flow and would drift from it the day a drop rule moves (the same one-envelope-three-
    /// callers discipline {@link #exceedsSourceCap} exists for).
    private static Diagram parseFlowchart(String[] lines, String[] header, String textColor,
            String configDirection, BodySink sink) {
        // An unsupported Mermaid construct anywhere in the body (a top-level `&` fan-out, a `~~~`
        // invisible link, a `<br/>` in a label, or a `style`/`click` directive) makes the whole bake
        // untrustworthy: `A & B --> C` used to mint ONE literal node named `A & B`, a `<br/>` baked as
        // literal glyphs, a `style`/`click` directive silently vanished. Degrade the WHOLE diagram to
        // the inert shell rather than render a misleading partial — the theme: silent-WRONG becomes a
        // LOUD signal (the diagnostic channel names the token via {@link #detectUnsupportedConstruct}).
        // Never throws (DESIGN §6). Detection keys on statement-level positions only, so a sigil inside
        // a quoted/bracketed label (`A[Tom & Jerry]`) is legal content and does NOT trip this.
        if (firstUnsupportedFlowToken(lines) != null) {
            return new Empty();
        }
        // An explicit header token (`flowchart LR`) always wins; leave direction null until one is
        // seen so a defaulted header is distinguishable from an explicit `TD`.
        String direction = null;
        for (int i = 1; i < header.length; i++) {
            if (header[i].equals("LR")) {
                direction = "LR";
            } else if (header[i].equals("TD")) {
                direction = "TD";
            }
        }
        if (direction == null) {
            // No explicit header direction — honor the `%% direction:` config directive as the
            // fallback (it is already validated to TD|LR|null by parseConfig), else the TD default.
            direction = (configDirection != null) ? configDirection : "TD";
        }
        // Insertion-ordered id → label map: preserves first-seen node order and lets the first
        // decorated occurrence win the label (a later bare mention never overwrites it). Shapes
        // ride a parallel map (absent = rect).
        // The header `nodecolor=#hex` default box fill (null → the layout's built-in default). A
        // per-node `#hex` always overrides it; an invalid value degrades to the default (never fails).
        String nodeColor = parseNodeColor(header);
        LinkedHashMap<String, String> nodeLabels = new LinkedHashMap<>();
        Map<String, String> nodeShapes = new java.util.HashMap<>();
        Map<String, String> nodeColors = new java.util.HashMap<>();
        // Semantic color classes (plan sirentide-semantic-color-classes + sirentide-node-edge-styling):
        // `classDef <name> fill:#hex,stroke:#hex,stroke-width:Npx,color:#hex` defines a named box style;
        // `class <id>[,<id>…] <name>` assigns nodes to it. A node's fill resolves per-node #hex FIRST,
        // else its class fill, else the header nodecolor=, else the built-in default; its stroke/
        // stroke-width/text-colour come from the class. EVERY colour goes through the SAME isHexColor
        // gate as a per-node colour and each stroke-width through a bounded-numeric gate, so no
        // unvalidated value ever reaches the emitter (the security-first #rrggbb-only invariant holds).
        Map<String, ClassStyle> classStyles = new java.util.HashMap<>();
        // Seed the four BUILT-IN semantic status classes (plan fa3ccf16 wish A) so `class X status-danger`
        // resolves without a hand-written classDef. Additive: a chart that assigns none is byte-identical.
        // An explicit `classDef status-danger …` later in the body restyles it by FACET-MERGE — only the
        // author-supplied props override (see parseClassDef), so a fill-only override KEEPS the canonical
        // severity border (review sirentide/482 F2).
        classStyles.putAll(STATUS_CLASSES);
        Map<String, ClassAssignment> nodeClass = new LinkedHashMap<>();
        // Per-edge styling (plan sirentide-node-edge-styling): a `linkStyle <index[,index…]> …` maps a
        // drawn-edge index to a stroke override; `linkStyle default …` applies to every edge without an
        // index-specific override. Both are resolved AFTER the whole body is parsed (indices reference
        // authoring order, which linkStyle may precede or follow), then stamped onto the FlowEdges.
        Map<Integer, StrokeStyle> linkStyleByIndex = new java.util.HashMap<>();
        StrokeStyle[] linkStyleDefault = new StrokeStyle[1];   // holder so the parse helper can set it
        List<FlowEdge> edges = new ArrayList<>();
        List<Integer> edgeSources = sink == null ? null : new ArrayList<>();
        // subgraph/end CLUSTER tracking (mirrors the sequence alt/loop/par block stack): a stack of
        // OPEN clusters (innermost on top) whose member lists grow as nodes are FIRST SEEN inside
        // them, plus the closed clusters ready for the IR. A node newly registered while clusters are
        // open joins EVERY open cluster (transitive membership → the outer box encloses inner members).
        Deque<OpenCluster> clusterStack = new ArrayDeque<>();
        List<FlowCluster> clusters = new ArrayList<>();
        int clusterCounter = 0;
        int excessClusterDepth = 0;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            // A NON-BLANK body line: the author wrote a statement here. Counted before any drop
            // decision, so `statements > 0` means "this body was not empty" no matter what the
            // statement turned out to be (plan 650d6425 — the honesty trigger is non-empty-BODY,
            // never merely empty-graph).
            if (sink != null) {
                sink.statement(i);
            }
            // FAIL-CLOSED ON PARTIAL CONSUMPTION (plan c46d3c51). Before anything is built from
            // this line, refuse an operator run longer than any form we know. `A ---> B` matched
            // the 3-char `---` and stranded `> B`, which then minted a drawn node named `> B` at
            // outcome=OK. Ordered FIRST among the line's own checks so the residue is caught at
            // the point of the partial consumption rather than downstream, where it is
            // indistinguishable from a legal bare id.
            if (firstOperatorResidue(line) >= 0) {
                if (sink != null) {
                    sink.drop(i, line, REASON_OPERATOR_RESIDUE, true);
                }
                continue;
            }
            // Operator-scan for the top-level edge operators (outside every bracket/brace/pipe span).
            // Each carries its byte offset, its length, and its (style, arrow) — the 6 mermaid forms.
            List<EdgeOp> arrows = topLevelEdges(line);
            if (arrows.isEmpty()) {
                // A leading `subgraph`/`end` keyword on an ARROWLESS line is a CLUSTER directive, not a
                // node (the no-arrow guard keeps a real node spelled `end`/`subgraph` — vanishingly
                // rare — parsing normally). `subgraph <id> [title]` opens; `end` closes the innermost.
                String[] kwRest = splitKeyword(line);
                if (kwRest[0].equals(KW_SUBGRAPH)) {
                    if (clusterStack.size() < MAX_BLOCK_DEPTH) {
                        clusterStack.push(parseSubgraphOpen(kwRest[1], clusterStack.size(),
                            ++clusterCounter, sink, i, line));
                    } else {
                        excessClusterDepth++;
                        if (sink != null) {
                            sink.drop(i, line, "a subgraph beyond the nesting limit", false);
                        }
                    }
                    continue;
                }
                if (kwRest[0].equals(KW_END)) {
                    if (excessClusterDepth > 0) {
                        excessClusterDepth--;
                    } else if (clusterStack.isEmpty()) {
                        if (sink != null) {
                            sink.altered(i, line, "an unmatched subgraph end");
                        }
                    } else {
                        finishCluster(clusterStack.pop(), clusters, sink, lines);
                    }
                    if (sink != null && !kwRest[1].isEmpty()) {
                        sink.altered(i, line, "text after a subgraph end was ignored");
                    }
                    continue;
                }
                if (kwRest[0].equals(KW_CLASSDEF)) {
                    parseClassDef(kwRest[1], classStyles, sink, i, line);   // `classDef <name> fill:#hex,stroke:…,…`
                    continue;
                }
                if (kwRest[0].equals(KW_CLASS)) {
                    parseClassAssign(kwRest[1], nodeClass, sink, i, line);   // `class <id>[,<id>…] <name>`
                    continue;
                }
                if (kwRest[0].equals(KW_LINKSTYLE)) {
                    // `linkStyle <index[,index…]|default> stroke:#hex,stroke-width:Npx`
                    parseLinkStyle(kwRest[1], linkStyleByIndex, linkStyleDefault, sink, i, line);
                    continue;
                }
                if (isReservedDirectiveLine(kwRest)) {
                    // A directive-SHAPED line whose keyword is recognized mermaid vocabulary this
                    // parser does not implement (`style`, `click`, `direction`, and the colon-form
                    // `accTitle:`/`accDescr:`) is DROPPED inert — never minted as a lone node
                    // wearing its own directive text as a name (the playground silent-mint finding:
                    // `classDef …` on a pre-classDef parser rendered a phantom node named
                    // `classDef critical fill:#fee2e2…`). A deliberate bare node named `style` (no
                    // rest, no colon) still parses as a node — only the directive SHAPE is reserved.
                    if (sink != null) {
                        sink.altered(i, line, "an unsupported flowchart directive was ignored");
                    }
                    continue;
                }
                // The FORWARD-COMPAT SHAPE RULE, ordered AFTER the allowlist above so a KNOWN
                // keyword keeps its own already-decided treatment and only an UNKNOWN one falls
                // here (ruling sirentide/923 answer 1c). It sits BEFORE parseEndpoint because the
                // line IS a syntactically valid node — that is precisely why it mints — so asking
                // the endpoint validator first would answer "valid" and settle nothing.
                if (isUnknownDirectiveShape(kwRest)) {
                    if (sink != null) {
                        sink.drop(i, line, REASON_DIRECTIVE_SHAPE, false);
                    }
                    continue;
                }
                // No edge operator at top level → the whole line is a lone node declaration. A
                // bracket-swallowed arrow (`A[Start --> B[End]`) lands here too and drops via the
                // endpoint validator (nested `[` → malformed), NOT as a plausible node.
                Endpoint node = parseEndpoint(line, false);
                if (node == null) {
                    if (sink != null) {
                        sink.drop(i, line, unreadReason(line, line, null, REASON_NODE), false);
                    }
                    continue;
                }
                // THREE NAMED NON-MERMAID FORMS (plan 233e942e): `status A danger`, `A <` and
                // `+ B`. parseEndpoint ACCEPTS each one as a bare id, which is why it minted a node
                // named after the whole line at outcome=OK. Ordered AFTER the endpoint validator on
                // purpose: only a line that would otherwise MINT reaches this check, so a line the
                // validator already drops keeps its existing reason. BARE ids only (a null shape):
                // `+ A[Start]` carries its own label, is not one of the named forms, and still mints
                // id `+ A`. Named forms, not a general predicate — see unreadBareLineReason for why.
                String unread = node.shape() == null ? unreadBareLineReason(line) : null;
                if (unread != null) {
                    if (sink != null) {
                        sink.drop(i, line, unread, false);
                    }
                    continue;
                }
                if (registerNode(nodeLabels, nodeShapes, nodeColors, node)) {
                    joinOpenClusters(clusterStack, node.id());
                }
                if (sink != null) {
                    if (!nodeLabels.containsKey(node.id())) {
                        sink.drop(i, line, "a node beyond the flowchart node limit", false);
                    } else {
                        if (node.shortened()) {
                            sink.altered(i, line, "a flowchart node id or label was shortened");
                        }
                        if (hasConflictingNodeDecoration(node, nodeLabels, nodeShapes, nodeColors)) {
                            sink.altered(i, line, "conflicting flowchart node decorations were ignored");
                        }
                    }
                }
                continue;
            }
            // Bidirectional-operator guard: a `<` immediately preceding any matched operator
            // (`A <--> B`, `A <-.-> B`, `A <==> B`) is mermaid's unsupported both-ends arrow. The
            // old behavior swallowed the `<` into the head endpoint and minted a phantom node
            // named `A <` (the playground silent-mint finding). Until bidirectional edges are a
            // real feature, the whole line DROPS — loud-not-silent, same convention as a
            // malformed endpoint (never half-drawn, never a phantom).
            if (anyArrowPrecededByLt(line, arrows)) {
                if (sink != null) {
                    sink.drop(i, line, REASON_BIDIRECTIONAL, true);
                }
                continue;
            }
            // Tokenize the chain: endpoints[0..k] separated by k arrows, each arrow carrying an
            // OPTIONAL leading `|label|` that annotates only its hop. The head endpoint precedes the
            // first arrow; each subsequent segment is `[|label|] endpoint`.
            String headText = line.substring(0, arrows.get(0).pos());
            Endpoint head = holdsEdgeText(headText, line, arrows.get(0))
                ? null : parseEndpoint(headText, true);
            if (head == null) {
                if (sink != null) {
                    sink.drop(i, line,
                        unreadReason(headText, line, arrows.get(0), REASON_ENDPOINT), false);
                }
                continue;   // malformed head endpoint → drop the whole line
            }
            List<Endpoint> endpoints = new ArrayList<>();
            List<String> hopLabels = new ArrayList<>();
            endpoints.add(head);
            boolean shortened = head.shortened();
            boolean dropped = false;
            String dropReason = null;   // which of the two chain drops fired (for the sink only)
            for (int k = 0; k < arrows.size(); k++) {
                // The segment starts AFTER this operator (its own length, not a fixed 3 — `-.->` is 4).
                int segStart = arrows.get(k).pos() + arrows.get(k).len();
                boolean beforeEdge = k + 1 < arrows.size();
                int segEnd = beforeEdge ? arrows.get(k + 1).pos() : line.length();
                String seg = line.substring(segStart, segEnd).strip();
                String label = null;
                if (seg.startsWith("|")) {
                    int close = seg.indexOf('|', 1);
                    if (close < 0) {
                        dropped = true;   // missing closing pipe → drop the whole line
                        dropReason = REASON_EDGE_LABEL;
                        break;
                    }
                    String raw = seg.substring(1, close).strip();
                    label = raw.isEmpty() ? null : cap(raw);
                    shortened |= raw.length() > MAX_LABEL_LEN;
                    seg = seg.substring(close + 1).strip();
                }
                Endpoint ep = beforeEdge && holdsEdgeText(seg, line, arrows.get(k + 1))
                    ? null : parseEndpoint(seg, beforeEdge);
                if (ep == null) {
                    dropped = true;   // any malformed endpoint drops the whole line (never half-drawn)
                    dropReason = unreadReason(seg, line,
                        beforeEdge ? arrows.get(k + 1) : null, REASON_ENDPOINT);
                    break;
                }
                hopLabels.add(label);
                endpoints.add(ep);
                shortened |= ep.shortened();
            }
            if (dropped) {
                if (sink != null) {
                    sink.drop(i, line, dropReason, false);
                }
                continue;
            }
            // Register every endpoint (only after the whole chain validated — a partial line never
            // half-registers), then wire one edge per hop with that hop's own label. A newly-seen
            // endpoint joins every open cluster (transitive membership).
            boolean conflicting = false;
            for (Endpoint endpoint : endpoints) {
                if (registerNode(nodeLabels, nodeShapes, nodeColors, endpoint)) {
                    joinOpenClusters(clusterStack, endpoint.id());
                }
                if (sink != null && nodeLabels.containsKey(endpoint.id())) {
                    conflicting |= hasConflictingNodeDecoration(endpoint, nodeLabels, nodeShapes, nodeColors);
                }
            }
            if (sink != null && conflicting) {
                sink.altered(i, line, "conflicting flowchart node decorations were ignored");
            }
            boolean skippedHop = false;
            for (int k = 0; k < hopLabels.size(); k++) {
                String from = endpoints.get(k).id();
                String to = endpoints.get(k + 1).id();
                // Only draw an edge whose BOTH endpoints actually registered (a node past MAX_NODES is
                // dropped, so its edges are too) and while under the edge cap.
                if (edges.size() < MAX_EDGES
                    && nodeLabels.containsKey(from) && nodeLabels.containsKey(to)) {
                    EdgeOp op = arrows.get(k);   // hop k's operator carries its style + arrow
                    edges.add(new FlowEdge(from, to, hopLabels.get(k), op.style(), op.arrow()));
                    if (edgeSources != null) {
                        edgeSources.add(i);
                    }
                } else {
                    skippedHop = true;
                }
            }
            if (sink != null && skippedHop) {
                sink.altered(i, line, "one or more edges exceeded the flowchart node or edge limit");
            }
            if (sink != null && shortened) {
                sink.altered(i, line, "a flowchart id, node label or edge label was shortened");
            }
        }
        while (!clusterStack.isEmpty()) {
            OpenCluster cluster = clusterStack.pop();
            if (sink != null) {
                sink.altered(cluster.sourceLine, lines[cluster.sourceLine].strip(), "subgraph has no end");
            }
            finishCluster(cluster, clusters, sink, lines);
        }
        // Subgraph-id edge routing (plan ea20153b part 3). In v1 a cluster id was never an edge
        // endpoint — an edge to a subgraph id (`EPR --> PROJ` where PROJ is a subgraph) minted a
        // SEPARATE empty "PROJ" node (a phantom wearing the group's name). Now such an endpoint
        // routes INTO the cluster: it retargets to the cluster's representative member (its first-
        // seen member) so the edge visibly connects to the group's content, and the phantom node is
        // dropped. An endpoint naming an EMPTY cluster (no members → no representative) drops the
        // whole edge — loud-or-dropped, the same convention as a malformed endpoint, never a phantom.
        // Runs BEFORE the linkStyle pass below so drawn-edge indices reflect the final edge set.
        if (!clusters.isEmpty()) {
            Map<String, String> clusterRep = new java.util.HashMap<>();
            for (FlowCluster c : clusters) {
                if (!c.memberNodeIds().isEmpty()) {
                    // Ids are unique per open, but a defensive putIfAbsent keeps the first member.
                    clusterRep.putIfAbsent(c.id(), c.memberNodeIds().get(0));
                }
            }
            // A cluster id ROUTES (edges to it retarget into the cluster, its phantom node drops)
            // ONLY when it is not ALSO a real, explicitly-declared node. A subgraph open never
            // registers its id as a node, so a bare cluster id in the node maps is a phantom minted
            // by a reference (`EPR --> PROJ`). But an author may have declared a REAL node sharing a
            // subgraph's id (`PROJ[Real] --> Y`); that node is DECORATED (a custom label, or a
            // shape/colour/class), and a collision with it is the author's ambiguity — keep the node
            // and point edges at it, never silently reroute or delete it (7c… B2).
            Set<String> clusterIds = new java.util.HashSet<>();
            for (FlowCluster c : clusters) {
                clusterIds.add(c.id());
            }
            Set<String> routingIds = new java.util.HashSet<>();
            for (String cid : clusterIds) {
                boolean realNode = nodeLabels.containsKey(cid)
                    && (!cid.equals(nodeLabels.get(cid))    // a custom label ≠ the bare id
                        || nodeShapes.containsKey(cid)
                        || nodeColors.containsKey(cid)
                        || nodeClass.containsKey(cid));
                if (!realNode) {
                    routingIds.add(cid);
                    nodeLabels.remove(cid);   // drop the phantom (if a bare reference registered one)
                    nodeShapes.remove(cid);
                    nodeColors.remove(cid);
                    nodeClass.remove(cid);
                }
            }
            List<FlowEdge> routed = new ArrayList<>(edges.size());
            for (int index = 0; index < edges.size(); index++) {
                FlowEdge e = edges.get(index);
                boolean fromR = routingIds.contains(e.from());
                boolean toR = routingIds.contains(e.to());
                String from = fromR ? clusterRep.get(e.from()) : e.from();
                String to = toR ? clusterRep.get(e.to()) : e.to();
                if (from == null || to == null || ((fromR || toR) && from.equals(to))) {
                    if (sink != null) {
                        int lineIndex = edgeSources.get(index);
                        String reason = from == null || to == null
                            ? "an edge to an empty subgraph was dropped"
                            : "a subgraph edge collapsed to its own representative";
                        sink.altered(lineIndex, lines[lineIndex].strip(), reason);
                    }
                    continue;
                }
                // A literal author-written self-loop (`A --> A`, no remap) is preserved unchanged.
                routed.add((fromR || toR) ? e.withEndpoints(from, to) : e);
            }
            edges.clear();
            edges.addAll(routed);
        }
        if (sink != null) {
            reportUnusedFlowStyles(sink, lines, nodeLabels.keySet(), classStyles, nodeClass,
                linkStyleByIndex, linkStyleDefault[0], edges.size());
        }
        // Apply per-edge linkStyle overrides by DRAWN-edge index (authoring order of the edges that
        // actually registered). An index-specific override wins over `default`; an edge matched by
        // neither keeps its built-in colour/width. All values were validated at parse time.
        if (!linkStyleByIndex.isEmpty() || linkStyleDefault[0] != null) {
            for (int ei = 0; ei < edges.size(); ei++) {
                StrokeStyle st = linkStyleByIndex.getOrDefault(ei, linkStyleDefault[0]);
                if (st != null) {
                    edges.set(ei, edges.get(ei).withStroke(st.stroke(), st.width()));
                }
            }
        }
        List<FlowNode> nodes = new ArrayList<>();
        for (Map.Entry<String, String> e : nodeLabels.entrySet()) {
            // Fill resolution: per-node #hex wins, else the node's class fill, else null (the layout
            // then falls back to the header nodecolor= / built-in default). Stroke / stroke-width /
            // text colour come ONLY from the assigned class (all null when unclassed → the borderless,
            // contrast-labelled box drawn before). Every value was validated when the classDef parsed.
            String explicit = nodeColors.get(e.getKey());
            ClassAssignment assignment = nodeClass.get(e.getKey());
            String cls = assignment == null ? null : assignment.name();
            ClassStyle style = cls != null ? classStyles.get(cls) : null;
            String color = explicit != null ? explicit
                : (style != null ? style.fill() : null);
            String stroke = style != null ? style.stroke() : null;
            Double strokeWidth = style != null ? style.strokeWidth() : null;
            String nodeText = style != null ? style.textColor() : null;
            // Semantic status role (plan fa3ccf16 wish A): the spoken word for a built-in status-* class,
            // bound to the class NAME (not the fill) so a fill-override still speaks the status. null for
            // every non-status class → the a11y desc is byte-identical to before.
            String status = cls != null ? STATUS_WORDS.get(cls) : null;
            nodes.add(new FlowNode(e.getKey(), e.getValue(),
                nodeShapes.getOrDefault(e.getKey(), "rect"), color, stroke, strokeWidth, nodeText, status));
        }
        return new Flowchart(nodes, edges, direction, textColor, nodeColor, clusters);
    }

    /// Recognized-but-UNIMPLEMENTED mermaid flowchart directive keywords (the loud-or-dropped
    /// forward-compat rule, plan 66572bcd slice 1). A two-token arrowless line whose first token
    /// is one of these is a DIRECTIVE the author meant for a richer parser — dropping it inert is
    /// honest ("that decoration didn't apply"); minting it as a node is silent corruption. Grow
    /// this set whenever mainline gains a directive keyword, so an OLDER vendored parser fed the
    /// newer syntax degrades to a missing decoration, never a phantom node.
    private static final Set<String> RESERVED_FLOW_DIRECTIVES = Set.of(
        "style", "click", "direction", "accTitle", "accDescr");

    /// True when an arrowless flowchart line is a recognized-but-unimplemented directive that must
    /// drop inert. Two shapes, because {@code splitKeyword} cuts only on whitespace:
    ///   - SPACE form (`style A fill:…`, `direction LR`): first token is the bare keyword and a
    ///     non-empty rest follows — the two-token directive shape. A bare keyword alone stays a node.
    ///   - COLON form (`accTitle: text`, `accTitle:text`): the keyword is glued to `:` (with or
    ///     without a following space), so the first token carries the colon (`accTitle:` /
    ///     `accTitle:text`). Cut at the colon and match the prefix — this covers Mermaid's canonical
    ///     accessibility directives, which the whitespace-only space-form check missed
    ///     (Lattice 7141 finding 1). A colon inside a NON-reserved first token (`A[label:` , `foo:`)
    ///     is not a directive and falls through to the node parse.
    private static boolean isReservedDirectiveLine(String[] kwRest) {
        String kw0 = kwRest[0];
        int colon = kw0.indexOf(':');
        if (colon >= 0) {
            return RESERVED_FLOW_DIRECTIVES.contains(kw0.substring(0, colon));
        }
        return RESERVED_FLOW_DIRECTIVES.contains(kw0) && !kwRest[1].isEmpty();
    }

    /// True when any matched edge operator is immediately preceded (spaces skipped) by a `<` —
    /// the unsupported mermaid bidirectional form (`<-->`/`<-.->`/`<==>`). The caller drops the
    /// whole line. A `<` inside a bracket/brace/pipe span never reaches here (the ops themselves
    /// are top-level, and the char BEFORE a top-level op is by construction outside any span,
    /// where `]`/`}`/`|` — not `<` — would appear for a delimited endpoint).
    private static boolean anyArrowPrecededByLt(String line, List<EdgeOp> arrows) {
        for (EdgeOp op : arrows) {
            int j = op.pos() - 1;
            // Skip ANY parser-recognized whitespace (space, tab, …) — not just ASCII space, or a
            // `A <\t--> B` tab restores the `A <` phantom (Lattice 7141 finding 2).
            while (j >= 0 && Character.isWhitespace(line.charAt(j))) {
                j--;
            }
            if (j >= 0 && line.charAt(j) == '<') {
                return true;
            }
        }
        return false;
    }

    /// A recognized-but-UNSUPPORTED Mermaid construct found at a STATEMENT-LEVEL syntax position in a
    /// flowchart body (plan 933eed50 F2). `token` is the offending sigil/keyword (`&`, `~~~`, `<br/>`,
    /// `style`, `click`); `line` is its 1-based PHYSICAL line counted from the top of the author's
    /// raw source — leading blank/preamble lines keep their numbers (706 Finding 3: the old
    /// `src.strip()` renumbered a physical-line-4 token as line 2); `message` is the author-facing
    /// sentence. It exists so the diagnostic render entry can turn the silent inert-shell degrade —
    /// which used to mint a literal WRONG node (`A & B --> C` → one node named `A & B`) — into a
    /// NAMED signal on the {@link com.sirentide.api.Outcome#UNSUPPORTED_CONSTRUCT} channel.
    public record UnsupportedConstruct(String token, int line, String message) {}

    /// Detect the FIRST recognized-but-unsupported Mermaid construct in a FLOWCHART source, or `null`
    /// when the source is not a flowchart / uses no such construct (plan 933eed50 F2). PURE + separate
    /// from {@link #parse} (mirrors {@link #parseConfig}): the diagnostic render entry calls it to NAME
    /// the offending token, while {@link #parseFlowchart} calls the shared {@link
    /// #firstUnsupportedFlowToken} scanner to route the WHOLE diagram to the inert shell rather than
    /// render a misleading partial. Detection keys ONLY on statement-level positions — a sigil INSIDE a
    /// quoted/bracketed label (`A[Tom & Jerry]`, `A[x ~~~ y]`) is legal content and never trips it.
    /// Never throws (DESIGN §6).
    public static UnsupportedConstruct detectUnsupportedConstruct(String src) {
        // The SAME UTF-8 envelope parse uses (706 Finding 3): an over-cap source is a cap rejection,
        // never a construct claim — the old length()-only half let an over-cap multibyte source fall
        // through to the scan and come back misclassified as UNSUPPORTED_CONSTRUCT.
        if (src == null || src.isBlank() || exceedsSourceCap(src)) {
            return null;
        }
        // NO strip() before the split (706 Finding 3): leading blank lines are part of the author's
        // physical line numbering — preambleEnd already SKIPS them without renumbering, so stripping
        // here made a physical-line-4 token report as line 2. Split the raw source.
        String[] rawLines = src.split("\\R");
        int bodyStart = preambleEnd(rawLines);
        if (bodyStart >= rawLines.length) {
            return null;
        }
        String[] lines = bodyLines(rawLines, bodyStart);
        // CANONICALIZE the header token rather than string-matching it. `stateDiagram-v2`,
        // `stateDiagram` and `state` are the same diagram type, and the alias table is the single
        // place that knows so — matching the raw spelling here would silently cover one spelling of
        // state diagrams and miss the two the Mermaid docs actually teach.
        String rawType = lines[0].strip().split("\\s+")[0];
        String type = canonicalDiagramType(rawType.toLowerCase(java.util.Locale.ROOT));
        UnsupportedConstruct u;
        if (type.equals("flowchart")) {
            u = firstUnsupportedFlowToken(lines);
        } else if (type.equals("state") || type.equals("statediagram")) {
            u = firstUnsupportedStateToken(lines);
        } else {
            return null;   // no other parse path has a construct detector yet
        }
        if (u == null) {
            return null;
        }
        // The scanner reports a 0-based index into the body-relative `lines`; add the preamble
        // offset back and convert to 1-based, so the number the author sees is the PHYSICAL line
        // counted from the top of their raw source (706 Finding 3).
        return new UnsupportedConstruct(u.token(), bodyStart + u.line() + 1, u.message());
    }

    // ---- emptied-body census (plan 650d6425) ---------------------------------------------------

    /// Author-facing NOUN PHRASES for the flowchart drop paths, one per `continue` in
    /// {@link #parseFlowchart}'s body loop that discards an author statement whole. They are
    /// constants rather than inline literals so a new drop site is a compile-visible choice
    /// ("which of these is it, or is it a new one?") rather than a silently unnamed drop.
    static final String REASON_BIDIRECTIONAL =
        "a bidirectional arrow (`<-->`, `<-.->`, `<==>`), which the Sirentide DSL does not support";
    static final String REASON_ENDPOINT =
        "an endpoint the parser could not read (an unterminated `[`/`{`, a nested bracket, trailing "
            + "text after a closed label, or an empty endpoint)";
    static final String REASON_EDGE_TEXT =
        "edge text between dashes, equals signs or dots, or a dotted link longer than `-.-` or "
            + "`-.->`, which this parser does not read (write an edge label as `A -->|text| B`, "
            + "with the arrow that you want, and a "
            + "node name that holds such a run as a bracketed label, `n1[a -- b]`)";
    static final String REASON_EDGE_LABEL =
        "an edge label with no closing `|`";
    static final String REASON_NODE =
        "a node declaration the parser could not read (an unterminated `[`/`{`, a nested bracket, or "
            + "trailing text after a closed label)";
    static final String REASON_OPERATOR_RESIDUE =
        "an edge operator longer than any this parser supports (an extra `-`, `=`, `.` or `>` after "
            + "a recognized arrow) — consuming only the part it knows would strand the rest as a "
            + "node name";
    static final String REASON_DIRECTIVE_SHAPE =
        "a directive-shaped line whose keyword this parser does not know (a bare first word carrying "
            + "no `[`/`{`/`(`/`\"` delimiter, followed by a `key:value` payload) — it would otherwise "
            + "mint a node wearing its own directive text as a name";
    // The three named non-Mermaid forms of plan 233e942e, one phrase per family. See
    // unreadBareLineReason for what each matches and why the matches are this narrow.
    static final String REASON_STATUS_LINE =
        "a `status <id> <danger|warn|ok|neutral>` line, which this parser does not understand "
            + "(`status` is not a flowchart statement; a status colour is assigned with "
            + "`class <id> status-danger`, `status-warn`, `status-ok` or `status-neutral`) — it would "
            + "otherwise mint a node named after the whole line";
    static final String REASON_TRAILING_LT =
        "a lone `<` at the end of a line with no arrow, which this parser does not understand (it "
            + "is not an edge operator, and the bidirectional `<-->` is not supported) — it would "
            + "otherwise mint a node named after the whole line";
    static final String REASON_LEADING_PLUS =
        "a lone `+` at the start of a line with no arrow, which this parser does not understand "
            + "(`+` is not a flowchart operator) — it would otherwise mint a node named after the "
            + "whole line";

    /// How many dropped statements a census RETAINS. The count is exact; only the retained sample is
    /// bounded — the same cap discipline every other list in this parser follows, so a 10k-line body
    /// of dropped statements cannot build a runaway diagnostic.
    static final int MAX_DROPS_REPORTED = 5;

    /// How much of a dropped source line the census echoes back. The text lands in
    /// {@link com.sirentide.api.Diagnostics#detail()} (the log-facing field), never in the
    /// author-facing message, and it is bounded so one pathological 1 MB line cannot become a 1 MB
    /// diagnostic string.
    static final int MAX_DROPPED_TEXT = 60;

    /// One body statement with discarded author content — the loud-not-silent convention
    /// (DESIGN §6) seen from the diagnostics side. `line` is the 1-based PHYSICAL line of the
    /// author's raw source (same numbering as {@link UnsupportedConstruct#line()}); `text` is that
    /// line stripped and truncated to {@link #MAX_DROPPED_TEXT}; `reason` is one of the `REASON_*`
    /// phrases; `unsupported` is true when the construct is RECOGNIZED-but-unsupported (the
    /// {@link com.sirentide.api.Outcome#UNSUPPORTED_CONSTRUCT} channel) rather than unparseable
    /// (which is a {@link com.sirentide.api.Outcome#PARSE_ERROR}).
    public record DroppedStatement(int line, String text, String reason, boolean unsupported) {}

    /// What a FLOWCHART body actually contributed, as observed BY the parse itself (plan 650d6425).
    /// `statements` counts the non-blank body lines the author wrote — the "was this body empty?"
    /// question, which the IR alone cannot answer: `flowchart TD` and `flowchart TD` + `A <--> B`
    /// produce the SAME zero-node, zero-edge Flowchart and the SAME 174-byte SVG. `droppedTotal` is
    /// how many of those statements were discarded whole, and `dropped` is the first
    /// {@link #MAX_DROPS_REPORTED} of them. `firstStatementLine` is the 1-based physical line of the
    /// first non-blank body line, or -1 for an empty body.
    public record FlowchartBodyCensus(int statements, int firstStatementLine, int droppedTotal,
                                      List<DroppedStatement> dropped, StatementLosses alterations) {
        public FlowchartBodyCensus {
            dropped = List.copyOf(dropped);
        }

        public FlowchartBodyCensus(int statements, int firstStatementLine, int droppedTotal,
                                  List<DroppedStatement> dropped) {
            this(statements, firstStatementLine, droppedTotal, dropped, new StatementLosses(0, List.of()));
        }
    }

    /// The mutable collector {@link #parseFlowchart} writes into when the diagnostics entry asks for
    /// a census. Package-private and never allocated on a rendering parse (the sink is `null` there,
    /// so the bake is byte-identical). CONTRACT FOR FUTURE EDITS, and it belongs here where the drop
    /// sites are: every `continue` in that loop that discards author content must call
    /// {@link #drop} with a `REASON_*` phrase — a drop the sink cannot see becomes an unexplained
    /// empty diagram, which is the exact defect this census exists to close.
    private static final class BodySink {
        private int statements;
        private int firstStatementLine = -1;
        private final LossCollector dropped = new LossCollector();
        private final LossCollector altered = new LossCollector();

        /// A non-blank body line at 0-based body index `i` (converted to a physical line by the
        /// public entry point, which owns the preamble offset).
        void statement(int i) {
            statements++;
            if (firstStatementLine < 0) {
                firstStatementLine = i;
            }
        }

        void drop(int i, String text, String reason, boolean unsupported) {
            dropped.add(i, text, reason, unsupported);
        }

        void altered(int i, String text, String reason) {
            altered.add(i, text, reason, false);
        }
    }

    private static final class LossCollector {
        private int total;
        private final List<DroppedStatement> sample = new ArrayList<>();

        void add(int bodyIndex, String text, String reason, boolean unsupported) {
            total++;
            // Some losses are recognized after the body is complete. Retain the earliest source
            // examples even when facts about them become available out of order.
            int insertAt = sample.size();
            while (insertAt > 0 && sample.get(insertAt - 1).line() > bodyIndex) {
                insertAt--;
            }
            if (insertAt < MAX_DROPS_REPORTED) {
                String shown = text.length() > MAX_DROPPED_TEXT
                    ? text.substring(0, MAX_DROPPED_TEXT) + "..."
                    : text;
                sample.add(insertAt, new DroppedStatement(bodyIndex, shown, reason, unsupported));
                if (sample.size() > MAX_DROPS_REPORTED) {
                    sample.removeLast();
                }
            }
        }

        StatementLosses physical(int bodyStart) {
            List<DroppedStatement> physical = new ArrayList<>(sample.size());
            for (DroppedStatement d : sample) {
                physical.add(new DroppedStatement(bodyStart + d.line() + 1, d.text(), d.reason(),
                    d.unsupported()));
            }
            return new StatementLosses(total, physical);
        }
    }

    /// Census the body of a FLOWCHART source: how many statements the author wrote, and which of
    /// them the parse dropped whole (plan 650d6425). Returns `null` when `src` is not a flowchart,
    /// is blank, or is over the source cap — there is then nothing this can honestly say.
    ///
    /// It exists because a DROPPED statement leaves NO trace in the IR. A flowchart body that drops
    /// to zero nodes and zero edges is byte-for-byte the same Flowchart — and the same SVG — as a
    /// body the author never wrote, so the render entry reported "Rendered successfully." for a
    /// diagram the author watched vanish. The census is the missing half of that verdict: it is the
    /// only place that can tell an EMPTY body (legitimately empty — it must keep reporting success)
    /// from an EMPTIED one.
    ///
    /// PURE and separate from {@link #parse}, mirroring {@link #parseConfig} and
    /// {@link #detectUnsupportedConstruct}: it re-runs the real body walk with an observing sink
    /// rather than re-deriving the drop rules, so the census cannot disagree with the parse.
    /// `textColor`/`configDirection` are irrelevant to which statements drop, so the re-run passes
    /// neither. Never throws (DESIGN §6).
    public static FlowchartBodyCensus flowchartBodyCensus(String src) {
        if (src == null || src.isBlank() || exceedsSourceCap(src)) {
            return null;
        }
        // The SAME envelope as detectUnsupportedConstruct — no strip() before the split, so the
        // reported line is the author's PHYSICAL line (706 Finding 3).
        String[] rawLines = src.split("\\R");
        int bodyStart = preambleEnd(rawLines);
        if (bodyStart >= rawLines.length) {
            return null;
        }
        String[] lines = bodyLines(rawLines, bodyStart);
        String[] header = lines[0].strip().split("\\s+");
        // Canonicalize rather than string-match the raw spelling: `Flowchart`/`FLOWCHART` are the
        // same type and the alias table is the only thing that knows so.
        if (!canonicalDiagramType(header[0]).equals("flowchart")) {
            return null;
        }
        BodySink sink = new BodySink();
        parseFlowchart(lines, header, null, null, sink);
        // Convert the sink's 0-based body indices to 1-based physical lines (bodyStart + i + 1),
        // exactly as detectUnsupportedConstruct does.
        StatementLosses dropped = sink.dropped.physical(bodyStart);
        return new FlowchartBodyCensus(sink.statements,
            sink.firstStatementLine < 0 ? -1 : bodyStart + sink.firstStatementLine + 1,
            dropped.total(), dropped.sample(), sink.altered.physical(bodyStart));
    }

    public record StatementLosses(int total, List<DroppedStatement> sample) {
        public StatementLosses {
            sample = List.copyOf(sample);
        }
    }

    /// Observes the real sequence or state parse instead of maintaining a second grammar.
    public static StatementLosses graphStatementLosses(String src) {
        if (src == null || src.isBlank() || exceedsSourceCap(src)) {
            return null;
        }
        String[] rawLines = src.split("\\R");
        int bodyStart = preambleEnd(rawLines);
        if (bodyStart >= rawLines.length) {
            return null;
        }
        String[] lines = bodyLines(rawLines, bodyStart);
        String[] header = lines[0].strip().split("\\s+");
        BodySink sink = new BodySink();
        switch (canonicalDiagramType(header[0])) {
            case "sequence" -> parseSequence(lines, header, null, sink);
            case "state", "statediagram" -> parseStateDiagram(lines, header, null, sink);
            default -> {
                return null;
            }
        }
        return sink.dropped.physical(bodyStart);
    }

    /// Scan a FLOWCHART body for the first statement-level unsupported construct (plan 933eed50 F2),
    /// returning its {@link UnsupportedConstruct} (with a 0-BASED `line` index into `lines`) or `null`.
    /// Shared by {@link #detectUnsupportedConstruct} (which names it) and {@link #parseFlowchart}
    /// (which degrades on it). `lines[0]` is the header; the body is `lines[1..]`. Two position
    /// classes:
    ///   - a leading `style`/`click` DIRECTIVE on an arrowless line (its very presence means the
    ///     author's styling/interaction silently vanished) — matched via {@link #splitKeyword}. A BARE
    ///     `style`/`click` with no rest stays a legal node (only the two-token directive SHAPE trips),
    ///     mirroring {@link #isReservedDirectiveLine}.
    ///   - an in-line sigil scanned OUTSIDE every `[]`/`{}`/`()`/`||` span ({@link
    ///     #firstUnsupportedSigil}): a top-level `&` (edge fan-out) or `~~~` (invisible link), or a
    ///     `<br…>` line-break tag anywhere on the statement line — span content AND bare-endpoint
    ///     labels bake it as literal glyphs (Marlow sirentide/706 Finding 2).
    ///
    /// The scan's boundary is VISIBLE content (Marlow sirentide/712 HIGH 2): an arrowless line that
    /// {@link #isReservedDirectiveLine} recognizes (`accTitle:`/`accDescr:`/`direction …`) is DROPPED
    /// inert by {@link #parseFlowchart} — nothing on it ever renders — so its content cannot be an
    /// unsupported VISIBLE construct and the sigil scan skips it. Without the skip, a `<br/>` inside
    /// dropped a11y metadata degraded the whole healthy diagram to the inert shell. The
    /// `style`/`click` naming stays AHEAD of the skip: those two are named unsupported constructs in
    /// their own right, never silently-ignorable rows.
    private static UnsupportedConstruct firstUnsupportedFlowToken(String[] lines) {
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            if (topLevelEdges(line).isEmpty()) {
                String[] kw = splitKeyword(line);
                if ((kw[0].equals("style") || kw[0].equals("click")) && !kw[1].isEmpty()) {
                    return new UnsupportedConstruct(kw[0], i, unsupportedMessage(kw[0]));
                }
                if (isReservedDirectiveLine(kw)) {
                    continue;
                }
            }
            String sigil = firstUnsupportedSigil(line);
            if (sigil != null) {
                return new UnsupportedConstruct(sigil, i, unsupportedMessage(sigil));
            }
        }
        return null;
    }

    /// Walk a flowchart body line tracking `[]`/`{}`/`()` bracket spans and `||` pipe spans (the same
    /// span notion {@link #topLevelEdges} uses, widened to the `()` shape delimiters), returning the
    /// first unsupported in-line sigil — a TOP-LEVEL `&` (fan-out) or `~~~` (invisible link), or a
    /// `<br…>` tag ANYWHERE on the line (inside a span it is label content, at top level a bare
    /// endpoint like `A<br/>B` is a parser-accepted visible label too; the span was never the
    /// boundary that mattered — Marlow sirentide/706 Finding 2) — or `null`. The `&`/`~~~` checks
    /// stay statement-level only: those sigils inside a span are legal label content and never trip.
    /// Non-nesting by design (a label holds an operator, not a nested span), mirroring
    /// {@link #topLevelEdges}. The caller has already skipped reserved (dropped, never-rendered)
    /// directive rows — see {@link #firstUnsupportedFlowToken}.
    private static String firstUnsupportedSigil(String line) {
        char bracketClose = 0;   // 0 = outside a []/{}/() span, else the awaited ']' '}' or ')'
        boolean inPipe = false;
        int n = line.length();
        int i = 0;
        while (i < n) {
            char c = line.charAt(i);
            if (bracketClose != 0) {
                if (c == bracketClose) {
                    bracketClose = 0;
                }
            } else if (inPipe) {
                if (c == '|') {
                    inPipe = false;
                }
            } else if (c == '[') {
                bracketClose = ']';
            } else if (c == '{') {
                bracketClose = '}';
            } else if (c == '(') {
                bracketClose = ')';
            } else if (c == '|') {
                inPipe = true;
            } else if (c == '&') {
                return "&";                        // a top-level `&` — edge fan-out
            } else if (c == '~' && i + 2 < n && line.charAt(i + 1) == '~' && line.charAt(i + 2) == '~') {
                return "~~~";                       // a top-level `~~~` — invisible link
            }
            // A `<br…>` line-break tag trips ONLY at STRUCTURAL (top-level) positions — a bare
            // endpoint (`A<br/>B --> C`, Marlow sirentide/706 Finding 2) or stray top-level
            // token — where no later classifier will ever run, so token+line naming here is
            // load-bearing. INSIDE a bracket/pipe span it is label CONTENT, and content belongs
            // to the emission-point tag fence (LabelMarkup + guardPlainGlyphs): the fence checks
            // the string that is ACTUALLY emitted (TOCTOU-free), speaks with the label identity,
            // and correctly exempts a `$…$` run consumed by a live math renderer — a parse-level
            // claim on content refused that exact legal case. Precedence agreed at
            // sirentide/725 (proposal) and 726 (Marlow's typed ruling). matchesBrTag stays
            // precise: `a<b` and `x < y` never trip.
            if (bracketClose == 0 && !inPipe && matchesBrTag(line, i)) {
                return "<br/>";
            }
            i++;
        }
        return null;
    }

    /// True iff `line` at `i` begins a Mermaid `<br>` line-break tag: `<br`, optional whitespace, an
    /// optional `/`, optional whitespace, then `>` — i.e. `<br>`, `<br/>`, `<br />`, `<br >` (case-
    /// insensitive). Precise so a label word like `<brave>` (no `/`/`>` right after `br`) never trips.
    private static boolean matchesBrTag(String line, int i) {
        int n = line.length();
        if (!line.regionMatches(true, i, "<br", 0, 3)) {
            return false;
        }
        int j = i + 3;
        while (j < n && Character.isWhitespace(line.charAt(j))) {
            j++;
        }
        if (j < n && line.charAt(j) == '/') {
            j++;
            while (j < n && Character.isWhitespace(line.charAt(j))) {
                j++;
            }
        }
        return j < n && line.charAt(j) == '>';
    }

    /// The author-facing sentence for an unsupported flowchart token (plan 933eed50 F2) — names the
    /// construct and states WHY the diagram degraded to the inert shell (so the signal is actionable,
    /// not a silently-wrong render).
    private static String unsupportedMessage(String token) {
        String what = switch (token) {
            case "&" -> "an `&` edge fan-out (e.g. `A & B --> C`)";
            case "~~~" -> "a `~~~` invisible link";
            case "<br/>" -> "a `<br/>` line break inside a label";
            case "style" -> "a `style` directive";
            case "click" -> "a `click` directive";
            default -> "the `" + token + "` construct";
        };
        return "This flowchart uses " + what + ", which the Sirentide DSL does not support. Rather "
            + "than silently render a misleading diagram, it degraded to the inert shell. Rewrite it "
            + "with supported syntax (see the flowchart reference).";
    }

    /// The reserved leading COLOR-CLASS keywords (plan sirentide-semantic-color-classes): `classDef`
    /// defines a named box fill, `class` assigns nodes to one. Like `subgraph`/`end`, an arrowless line
    /// whose first token is one of these is a directive, not a node (a node literally named `class` is
    /// vanishingly rare and consistent with the existing subgraph/end treatment).
    private static final String KW_CLASSDEF = "classDef";
    // KW_CLASS ("class") is defined once for the whole parser (reused here + by the class diagram).
    /// The per-edge styling directive (plan sirentide-node-edge-styling): `linkStyle <index|default> …`.
    private static final String KW_LINKSTYLE = "linkStyle";

    /// A resolved `classDef` box style (plan sirentide-node-edge-styling). Every field is already
    /// PARSE-VALIDATED and canonicalized (colours are HEX-ONLY `#rrggbb` — the shared {@link
    /// SirentideContract#isHexColor} guard; `currentColor`/`none` are NOT admitted by classDef;
    /// `strokeWidth` a bounded finite non-negative number) or
    /// `null` when the classDef omitted / malformed that property — so the IR/emitter never sees an
    /// unvalidated value. `textColor` is the label (`color:`) override.
    private record ClassStyle(String fill, String stroke, Double strokeWidth, String textColor) {}

    /// The FOUR BUILT-IN semantic status classes (plan fa3ccf16 wish A). An author assigns one with the
    /// EXISTING `class <id> status-danger` assignment shape — no new grammar — and the node picks up a
    /// CLOSED, theme-DURABLE status vocabulary instead of a hand-picked hex. Theme-DURABLE means ONE
    /// palette chosen to stay readable on both the light and the dark canvas — `%% theme:` flips only
    /// the page-level background/`currentColor` text and NEVER remaps a shape fill ({@link Theme}'s
    /// contract), so `%% theme: dark` emits the SAME status fill/stroke set. This is deliberately NOT
    /// theme-ADAPTIVE: a renderer-owned light/dark status pair is a named FUTURE slice (plan fa3ccf16).
    /// The FILLS mirror
    /// {@code MatrixLayout}'s verdict palette (the house comparison-status vocabulary): danger=#fecaca
    /// (FAIL red), warn=#fef9c3 (PARTIAL amber), ok=#dcfce7 (PASS green), neutral=#f1f5f9 (NA slate).
    /// The SECONDARY, NON-COLOR channel is the border STROKE-WIDTH severity ramp (drawn on the box's
    /// existing rect/path border — no new SVG attribute): danger thickest → neutral thinnest, so the
    /// four stay distinguishable in grayscale / under CVD when the pastel fills flatten. The stroke
    /// COLOUR is a same-family darker border (a redundant colour cue, never the sole channel). Every
    /// value is a canonical `#rrggbb` / bounded width — the SAME contract a hand-written classDef must
    /// pass. Seeded into a chart's `classStyles` before parsing, so an author MAY still restyle one with
    /// an explicit `classDef status-danger …` — which FACET-MERGES (only the author-supplied props
    /// override; a fill-only override keeps the canonical severity border, review sirentide/482 F2);
    /// the spoken status WORD stays bound to the class NAME regardless (see {@link #STATUS_WORDS}).
    private static final Map<String, ClassStyle> STATUS_CLASSES = Map.of(
        "status-danger",  new ClassStyle("#fecaca", "#dc2626", 3.0,  null),
        "status-warn",    new ClassStyle("#fef9c3", "#ca8a04", 2.0,  null),
        "status-ok",      new ClassStyle("#dcfce7", "#16a34a", 1.25, null),
        "status-neutral", new ClassStyle("#f1f5f9", "#64748b", 0.75, null));

    /// The status WORD each built-in `status-*` class speaks in the a11y `<desc>` ("HOSTROOT (danger)")
    /// — the non-color a11y channel. Keyed by the class NAME (not the fill), so the spoken semantic
    /// survives an author overriding the visual fill of a `status-*` classDef. A node whose assigned
    /// class is not one of these stamps a `null` status → the desc is byte-identical to before.
    private static final Map<String, String> STATUS_WORDS = Map.of(
        "status-danger", "danger",
        "status-warn", "warn",
        "status-ok", "ok",
        "status-neutral", "neutral");

    /// A resolved stroke override for a `linkStyle` edge (plan sirentide-node-edge-styling): a
    /// parse-validated `stroke` colour and/or a bounded `width`; either may be `null` (that facet keeps
    /// its default). Never both-null (the parser drops an all-empty directive).
    private record StrokeStyle(String stroke, Double width, int sourceLine) {}

    private record ClassAssignment(String name, int sourceLine) {}

    /// The upper bound on a parsed `stroke-width` (px). A width beyond this is REJECTED (drops to the
    /// default) rather than clamped — a fail-closed guard so no absurd/hostile magnitude reaches an
    /// attribute. 40px is far past any legible diagram border/edge weight.
    private static final double MAX_STROKE_WIDTH = 40.0;

    /// Parse a `classDef <name> <prop>[,<prop>…]` body into `classStyles[name]`. Reads `fill:`,
    /// `stroke:`, `stroke-width:`, and `color:` (mermaid's node-styling props). Colours route through
    /// the SHARED {@link SirentideContract#isHexColor} guard (hex-only) + {@link
    /// SirentideContract#normalizeColor} (the exact path a per-node fill uses) — a non-conforming value
    /// is DROPPED (that property stays null → the default), never forwarded. `stroke-width` routes
    /// through {@link #parseStrokeWidth} (bounded finite non-negative). A classDef with no valid prop
    /// still registers (all-null style) so an assigned node simply falls through to the defaults.
    /// Malformed never throws (DESIGN §6). LAST occurrence of a prop wins (mermaid).
    ///
    /// REGISTRATION contract (review sirentide/482 F2): a NON-built-in name REPLACES wholesale (the
    /// pre-existing last-wins-put semantics — a second `classDef mine …` drops every prop of the
    /// first). A BUILT-IN `status-*` name instead FACET-MERGES: only the author-supplied props override
    /// the currently registered style (initially the {@link #STATUS_CLASSES} seed), so a fill-only
    /// `classDef status-danger fill:#450a0a` keeps the canonical danger stroke + severity stroke-width
    /// — the "never color-only" API promise survives the supported override. Successive built-in-name
    /// classDefs accumulate facets (each merges over the current style, per-prop last-wins).
    private static void parseClassDef(String body, Map<String, ClassStyle> classStyles,
                                      BodySink sink, int lineIndex, String line) {
        String[] fields = splitKeyword(body);
        String name = fields[0];
        if (name.isEmpty() || fields[1].isEmpty()) {
            flowStyleCaveat(sink, lineIndex, line, "classDef needs a name and properties");
            return;
        }
        ClassStyle next = readStyleProperties(fields[1], true, sink, lineIndex, line);
        if (STATUS_CLASSES.containsKey(name)) {
            // Built-in status styles keep their default facets unless the author replaces them.
            ClassStyle base = classStyles.getOrDefault(name, STATUS_CLASSES.get(name));
            next = new ClassStyle(
                next.fill() != null ? next.fill() : base.fill(),
                next.stroke() != null ? next.stroke() : base.stroke(),
                next.strokeWidth() != null ? next.strokeWidth() : base.strokeWidth(),
                next.textColor() != null ? next.textColor() : base.textColor());
        }
        classStyles.put(name, next);
    }

    /// Parse a `linkStyle <index[,index…]|default> <prop>[,<prop>…]` directive. The first
    /// whitespace-separated token is the target (`default` or a comma-separated list of non-negative
    /// drawn-edge indices); the rest is the stroke props ({@link #readStyleProperties}). A directive with
    /// no valid prop is inert. Unparseable indices are skipped; `default` sets the fallback. Malformed
    /// never throws (DESIGN §6).
    private static void parseLinkStyle(String body, Map<Integer, StrokeStyle> byIndex,
                                       StrokeStyle[] defaultHolder, BodySink sink, int lineIndex, String line) {
        String[] fields = splitKeyword(body);
        String target = fields[0];
        if (target.isEmpty() || fields[1].isEmpty()) {
            flowStyleCaveat(sink, lineIndex, line, "linkStyle needs an edge target and properties");
            return;
        }
        ClassStyle properties = readStyleProperties(fields[1], false, sink, lineIndex, line);
        if (properties.stroke() == null && properties.strokeWidth() == null) {
            return;
        }
        StrokeStyle style = new StrokeStyle(properties.stroke(), properties.strokeWidth(), lineIndex);
        if (target.equalsIgnoreCase("default")) {
            defaultHolder[0] = style;
            return;
        }
        boolean invalid = false;
        for (String token : target.split(",", -1)) {
            try {
                int index = Integer.parseInt(token.strip());
                if (index >= 0) {
                    byIndex.put(index, style);
                } else {
                    invalid = true;
                }
            } catch (NumberFormatException ignored) {
                invalid = true;
            }
        }
        if (invalid) {
            flowStyleCaveat(sink, lineIndex, line, "one or more linkStyle indices were invalid");
        }
    }

    /// Read both style directives through the same colour and width guards. Class definitions
    /// also accept node fill and text colour. The last valid property of a given kind wins.
    private static ClassStyle readStyleProperties(String body, boolean nodeStyle, BodySink sink,
                                                  int lineIndex, String line) {
        String fill = null;
        String stroke = null;
        Double width = null;
        String textColor = null;
        boolean invalid = false;
        for (String property : body.split("[,\\s]+")) {
            int colon = property.indexOf(':');
            if (colon < 0) {
                invalid = true;
                continue;
            }
            String key = property.substring(0, colon).strip();
            String value = property.substring(colon + 1).strip();
            if (key.equalsIgnoreCase("stroke-width")) {
                Double candidate = parseStrokeWidth(value);
                if (candidate == null) {
                    invalid = true;
                } else {
                    width = candidate;
                }
                continue;
            }
            if (!SirentideContract.isHexColor(value)) {
                invalid = true;
                continue;
            }
            String color = SirentideContract.normalizeColor(value);
            if (key.equalsIgnoreCase("stroke")) {
                stroke = color;
            } else if (nodeStyle && key.equalsIgnoreCase("fill")) {
                fill = color;
            } else if (nodeStyle && key.equalsIgnoreCase("color")) {
                textColor = color;
            } else {
                invalid = true;
            }
        }
        if (invalid || (fill == null && stroke == null && width == null && textColor == null)) {
            String directive = nodeStyle ? "classDef" : "linkStyle";
            flowStyleCaveat(sink, lineIndex, line, "invalid or unsupported " + directive + " properties were ignored");
        }
        return new ClassStyle(fill, stroke, width, textColor);
    }

    /// Parse a `stroke-width` value into a bounded, finite, NON-NEGATIVE number of pixels, or `null`
    /// when it does not conform (the caller then drops the override → the default width). A trailing
    /// `px` unit is tolerated and stripped. The finiteness check REUSES {@link
    /// SirentideContract#isFiniteNumber} (so `NaN`/`Infinity`/`1e400`/junk all fail); a negative or
    /// out-of-range magnitude ({@link #MAX_STROKE_WIDTH}) is rejected. This is the parse-boundary guard
    /// that keeps a raw author string from ever being appended as a `stroke-width` attribute.
    private static Double parseStrokeWidth(String raw) {
        String v = raw.strip();
        if (v.length() >= 2 && (v.endsWith("px") || v.endsWith("PX")
                || v.endsWith("Px") || v.endsWith("pX"))) {
            v = v.substring(0, v.length() - 2).strip();
        }
        if (!SirentideContract.isFiniteNumber(v)) {
            return null;
        }
        double w = Double.parseDouble(v.trim());
        if (w < 0 || w > MAX_STROKE_WIDTH) {
            return null;
        }
        return w;
    }

    /// Parse a `class <id>[,<id>…] <name>` assignment into `nodeClass[id] = name` for each id. The LAST
    /// whitespace-separated token is the class name; everything before it is the comma-separated id
    /// list. An empty id list or missing name is inert. A later assignment for an id overrides an
    /// earlier one (last-wins), mirroring mermaid.
    private static void parseClassAssign(String body, Map<String, ClassAssignment> nodeClass,
                                         BodySink sink, int lineIndex, String line) {
        int lastSpace = Math.max(body.lastIndexOf(' '), body.lastIndexOf('\t'));
        if (lastSpace < 0) {
            flowStyleCaveat(sink, lineIndex, line, "class needs node ids and a class name");
            return;
        }
        String name = body.substring(lastSpace + 1).strip();
        String ids = body.substring(0, lastSpace).strip();
        boolean present = false;
        boolean shortened = false;
        for (String id : ids.split("[,\\s]+")) {
            if (!name.isEmpty() && !id.isBlank()) {
                present = true;
                shortened |= id.length() > MAX_LABEL_LEN;
                nodeClass.put(cap(id), new ClassAssignment(name, lineIndex));
            }
        }
        if (!present) {
            flowStyleCaveat(sink, lineIndex, line, "class needs node ids and a class name");
        } else if (shortened) {
            flowStyleCaveat(sink, lineIndex, line, "a node id in a class assignment was shortened");
        }
    }

    private static void reportUnusedFlowStyles(BodySink sink, String[] lines, Set<String> nodeIds,
            Map<String, ClassStyle> defined, Map<String, ClassAssignment> assignments,
            Map<Integer, StrokeStyle> indexed, StrokeStyle fallback, int edges) {
        Set<Integer> unmatchedClasses = new LinkedHashSet<>();
        for (var entry : assignments.entrySet()) {
            ClassAssignment assignment = entry.getValue();
            if (!nodeIds.contains(entry.getKey()) || !defined.containsKey(assignment.name())) {
                unmatchedClasses.add(assignment.sourceLine());
            }
        }
        for (int line : unmatchedClasses) {
            sink.altered(line, lines[line].strip(), "a class assignment names an undeclared node or class");
        }
        Set<Integer> unmatchedStyles = new LinkedHashSet<>();
        indexed.forEach((index, style) -> {
            if (index >= edges) {
                unmatchedStyles.add(style.sourceLine());
            }
        });
        if (fallback != null && edges == 0) {
            unmatchedStyles.add(fallback.sourceLine());
        }
        for (int line : unmatchedStyles) {
            sink.altered(line, lines[line].strip(), "linkStyle names an edge that was not drawn");
        }
    }

    private static void flowStyleCaveat(BodySink sink, int lineIndex, String line, String reason) {
        if (sink != null) {
            sink.altered(lineIndex, line, reason);
        }
    }

    /// The reserved leading CLUSTER keywords: `subgraph <id> [title]` opens a cluster box, `end`
    /// closes the innermost open one (shared with the sequence block `end`). A line whose first token
    /// is one of these AND which carries no top-level arrow is a cluster directive, never a node.
    private static final String KW_SUBGRAPH = "subgraph";

    /// Parses a `subgraph` directive's tail into an {@link OpenCluster}. Accepted forms (the rest is
    /// everything after the `subgraph` keyword): `id`, `id [Free title]`, `id ["Quoted title"]`, a
    /// bare `"Quoted title"` (id == title), or empty (an anonymous cluster, id `__cluster_N__`). The
    /// FIRST `[` (with a matching `]`) delimits an explicit title; before it is the id. Without a
    /// bracket the whole tail is the (unquoted) title and its first whitespace token is the id.
    /// Title/id are `cap()`'d; a missing title defaults to the id (mermaid semantics). Never throws.
    private static OpenCluster parseSubgraphOpen(String rest, int depth, int counter, BodySink sink,
                                                 int lineIndex, String line) {
        String id;
        String title;
        int open = rest.indexOf('[');
        int close = open >= 0 ? rest.indexOf(']', open + 1) : -1;
        if (open >= 0 && close > open) {
            title = unquote(rest.substring(open + 1, close).strip());
            String idPart = rest.substring(0, open).strip();
            id = idPart.isEmpty() ? (title.isEmpty() ? autoClusterId(counter) : title) : idPart;
            if (sink != null && !rest.substring(close + 1).isBlank()) {
                sink.altered(lineIndex, line, "text after a subgraph title was ignored");
            }
        } else if (rest.isEmpty()) {
            id = autoClusterId(counter);
            title = "";
        } else {
            title = unquote(rest);
            int sp = rest.indexOf(' ');
            String idPart = (rest.startsWith("\"") || sp < 0) ? title : rest.substring(0, sp).strip();
            id = idPart.isEmpty() ? autoClusterId(counter) : idPart;
            if (sink != null && open >= 0) {
                sink.altered(lineIndex, line, "a bracketed subgraph title has no closing bracket");
            }
        }
        // A blank title falls back to the id so the frame's top band always says something.
        if (title.isEmpty()) {
            title = id;
        }
        if (sink != null && (id.length() > MAX_LABEL_LEN || title.length() > MAX_LABEL_LEN)) {
            sink.altered(lineIndex, line, "a flowchart subgraph id or title was shortened");
        }
        return new OpenCluster(cap(id), cap(title), depth, lineIndex);
    }

    private static void finishCluster(OpenCluster cluster, List<FlowCluster> clusters, BodySink sink,
                                      String[] lines) {
        if (sink != null && cluster.members.isEmpty()) {
            sink.altered(cluster.sourceLine, lines[cluster.sourceLine].strip(),
                "an empty subgraph has no drawn frame");
        }
        clusters.add(cluster.freeze());
    }

    private static String autoClusterId(int counter) {
        return "__cluster_" + counter + "__";
    }

    /// Adds a node id to EVERY currently-open cluster (transitive membership: the node belongs to the
    /// innermost open cluster and all its ancestors, so an outer frame encloses inner members). A
    /// bounded per-cluster member list guards against a pathological node count (DESIGN §6/§7).
    private static void joinOpenClusters(Deque<OpenCluster> stack, String nodeId) {
        for (OpenCluster c : stack) {
            if (c.members.size() < MAX_NODES) {
                c.members.add(nodeId);
            }
        }
    }

    /// A mutable open-cluster accumulator on the parse stack: id/title/depth fixed at open time,
    /// `members` grow as nodes are first seen inside; `freeze` snapshots it to an immutable
    /// {@link FlowCluster}. Parse-internal, never surfaced in the IR.
    private static final class OpenCluster {
        final String id;
        final String title;
        final int depth;
        final List<String> members = new ArrayList<>();
        final int sourceLine;

        OpenCluster(String id, String title, int depth, int sourceLine) {
            this.id = id;
            this.title = title;
            this.depth = depth;
            this.sourceLine = sourceLine;
        }

        FlowCluster freeze() {
            return new FlowCluster(id, title, members, depth);
        }
    }

    /// One recognized top-level edge operator: its byte `pos` in the line, its `len` (3 for every
    /// form but `-.->`, which is 4), and its decoded `style` + `arrow` (has-arrowhead). Parse-internal.
    private record EdgeOp(int pos, int len, EdgeStyle style, boolean arrow) {}

    /// Scans a body line for every top-level edge OPERATOR — one that lies OUTSIDE any `[...]` /
    /// `{...}` / `|...|` span — so brackets, braces, and edge-label pipes never poison the split (the
    /// old blind `indexOf("-->")` minted a phantom node from `A[a-->b]`). A tiny state machine walks
    /// the line: a `[`/`{` opens a bracket span until its matching closer; a `|` TOGGLES a pipe span;
    /// while inside either span the scanner ignores everything but the span terminator. Outside a span,
    /// {@link #matchEdgeOp} tries — LONGEST/most-specific first — to read one of the six mermaid forms
    /// at the cursor; a match records the op and skips its whole length so a `-.->` (4 chars) is never
    /// re-scanned as `-->` + a stray `.` (the classic disambiguation bug). An unterminated span at
    /// end-of-line simply yields no further ops (the endpoint validator then drops the malformed line).
    /// Non-nesting by design — a label may contain an operator but not a nested delimiter.
    private static List<EdgeOp> topLevelEdges(String line) {
        return scanTopLevel(line, null);
    }

    /// The 0-based offset of the first edge-operator run this parser could only PARTIALLY consume,
    /// or -1. See {@link #hasOperatorResidue}. Shares {@link #scanTopLevel} with
    /// {@link #topLevelEdges} deliberately: a second span walk would be a second answer to "where
    /// are the top-level operators", and two answers drift — the same one-producer rule the body
    /// slice and the substitution transform already follow.
    static int firstOperatorResidue(String line) {
        int[] out = {-1};
        scanTopLevel(line, out);
        return out[0];
    }

    /// ONE span walk, two views: collect the operators, and (when {@code residueOut} is non-null)
    /// report the first partially-consumed operator run into {@code residueOut[0]}.
    private static List<EdgeOp> scanTopLevel(String line, int[] residueOut) {
        List<EdgeOp> arrows = new ArrayList<>();
        char bracketClose = 0;   // 0 = not in a bracket/brace span, else the awaited ']' or '}'
        boolean inPipe = false;
        int n = line.length();
        int i = 0;
        while (i < n) {
            char c = line.charAt(i);
            if (bracketClose != 0) {
                if (c == bracketClose) {
                    bracketClose = 0;
                }
                i++;
            } else if (inPipe) {
                if (c == '|') {
                    inPipe = false;
                }
                i++;
            } else if (c == '[') {
                bracketClose = ']';
                i++;
            } else if (c == '{') {
                bracketClose = '}';
                i++;
            } else if (c == '|') {
                inPipe = true;
                i++;
            } else {
                EdgeOp op = matchEdgeOp(line, i);
                if (op != null) {
                    if (residueOut != null && residueOut[0] < 0
                            && hasOperatorResidue(line, i, op.len())) {
                        residueOut[0] = i;
                    }
                    arrows.add(op);
                    i += op.len();   // skip the WHOLE operator (never re-scan a `-.->` tail as `-->`)
                } else {
                    i++;
                }
            }
        }
        return arrows;
    }

    /// Tries to read a mermaid edge operator at offset `i`, LONGEST/most-specific first, returning its
    /// decoded {@link EdgeOp} or `null` when the cursor is not an operator. The six forms, disambiguated
    /// purely by the char pattern (never by re-scanning a suffix):
    ///   `-.->` (len 4) DOTTED + arrow   ·   `-.-`  (len 3) DOTTED + open
    ///   `-->`  (len 3) SOLID  + arrow   ·   `---`  (len 3) SOLID  + open
    ///   `==>`  (len 3) THICK  + arrow   ·   `===`  (len 3) THICK  + open
    /// A dash cursor branches on the SECOND char: `.` → the dotted family (a 4th char `>` ⇒ `-.->`, else
    /// `-.-`); `-` → the solid family (a 3rd char `>` ⇒ `-->`, `-` ⇒ `---`). An `=` cursor is the thick
    /// family (`==>` vs `===`). A two-char run that is neither (a bare `--`, `-.`, `==`, a single `-`
    /// inside a node id like `A-B`) returns `null` so it stays inert — byte-identical to the old scanner
    /// for `-->`, and for `A-B`/`A--B` which never matched an operator before and still do not.
    /// True when an edge-operator match at {@code i} of length {@code len} left OPERATOR RESIDUE —
    /// the source's operator run is longer than any form this parser knows, so consuming a prefix
    /// would strand the rest as endpoint text.
    ///
    /// <p>THE PARSER-CONSUMPTION BOUNDARY (plan c46d3c51; Marlow's binding condition on the crew
    /// RFC, stafficy/16762). {@link #matchEdgeOp} matches FIXED lengths, so {@code A ---> B} matches
    /// the 3-char {@code ---} and leaves {@code > B}, which {@link #parseEndpoint} then accepts as a
    /// bare node id — minting a drawn node literally named {@code > B}, at {@code outcome=OK}.
    /// Confirmed by execution before this guard existed.
    ///
    /// <p>The residue IS the detector, which is why this is a class-level fix rather than a fifth
    /// entry in a growing blacklist: any operator run longer than a recognized form trips it,
    /// including spellings nobody has enumerated ({@code ---->}, {@code -->>}, {@code ==>>}).
    /// Marlow's other half is equally binding and is why this is NOT a character guard: a line
    /// whose operators are all fully consumed is untouched, so legal syntax cannot be caught by
    /// widening. A lone {@code -} inside an id ({@code A-B}) is not an operator at all and never
    /// reaches here.
    private static boolean hasOperatorResidue(String line, int i, int len) {
        int after = i + len;
        if (after >= line.length()) {
            return false;
        }
        char c = line.charAt(after);
        return c == '-' || c == '=' || c == '>' || c == '.';
    }

    private static EdgeOp matchEdgeOp(String line, int i) {
        int n = line.length();
        char c = line.charAt(i);
        char c1 = i + 1 < n ? line.charAt(i + 1) : 0;
        char c2 = i + 2 < n ? line.charAt(i + 2) : 0;
        if (c == '-') {
            if (c1 == '.') {
                // Dotted family: `-.->` (arrow) or `-.-` (open); a bare `-.` with no closing dash inert.
                if (c2 == '-') {
                    char c3 = i + 3 < n ? line.charAt(i + 3) : 0;
                    if (c3 == '>') {
                        return new EdgeOp(i, 4, EdgeStyle.DOTTED, true);    // -.->
                    }
                    return new EdgeOp(i, 3, EdgeStyle.DOTTED, false);       // -.-
                }
                return null;
            }
            if (c1 == '-') {
                // Solid family: `-->` (arrow) or `---` (open link); a bare `--` (`A--B`) inert as before.
                if (c2 == '>') {
                    return new EdgeOp(i, 3, EdgeStyle.SOLID, true);         // -->
                }
                if (c2 == '-') {
                    return new EdgeOp(i, 3, EdgeStyle.SOLID, false);        // ---
                }
                return null;
            }
            return null;   // a lone `-` (a node id like `A-B`) is not an operator
        }
        if (c == '=') {
            // Thick family: `==>` (arrow) or `===` (open); a bare `==` inert.
            if (c1 == '=') {
                if (c2 == '>') {
                    return new EdgeOp(i, 3, EdgeStyle.THICK, true);         // ==>
                }
                if (c2 == '=') {
                    return new EdgeOp(i, 3, EdgeStyle.THICK, false);        // ===
                }
            }
            return null;
        }
        return null;
    }

    /// State-diagram transition scan: the byte offsets of every top-level SOLID `-->` (a state diagram
    /// uses ONLY the plain transition arrow — the flowchart edge-variant operators are not state
    /// syntax). Delegates to {@link #topLevelEdges} and keeps only the `-->` (SOLID + arrow, length 3)
    /// ops, so a `---`/`-.->`/`==>` on a state line stays inert exactly as before this feature (its
    /// position was never a `-->`, so the line degrades to a bare state declaration as it always did).
    private static List<Integer> topLevelArrows(String line) {
        List<Integer> out = new ArrayList<>();
        for (EdgeOp op : topLevelEdges(line)) {
            if (op.style() == EdgeStyle.SOLID && op.arrow()) {
                out.add(op.pos());
            }
        }
        return out;
    }

    /// Parses one flowchart endpoint token into `{id, labelOrNull, shapeOrNull, colorOrNull}`. A bare
    /// `id` returns null label/shape/colour (the id becomes its own label, shape defaults to rect);
    /// `id[Label]` claims a rect box, `id{Label}` a DIAMOND decision node (M1.3) — whichever delimiter
    /// appears first wins. A closed delimiter may be followed by exactly ONE trailing `#hex` COLOUR
    /// token (`A[Start] #22c55e`, normalized to `#rrggbb`) that overrides the node's default box fill;
    /// ANY OTHER trailing junk still DROPS the whole line (the hardening pin stays green — the colour
    /// is the sole recognized trailing token, so a typo can't sneak a phantom node through). Id and
    /// label are `cap()`'d. Returns `null` (→ caller drops the whole line, loud-not-silent) for any
    /// malformed endpoint: an empty token or id, an UNTERMINATED delimiter (`A[Start` with no `]`),
    /// NON-COLOUR trailing junk after a closed delimiter (`A[Start] junk`), a NESTED/unbalanced
    /// delimiter inside the label (`A[Start --> B[End]`), or a BARE id with a trailing `#hex`
    /// (`A #22c55e` — ambiguous with a multi-word id, so it drops rather than guessing).
    ///
    /// MATH-SPAN EXCEPTION (the moat, sirentide/39): `{`/`}`/`[`/`]` INSIDE a well-formed `$…$`
    /// inline-math span in the label are LaTeX structure (`\frac{a}{b}`, `\sqrt{2}`, `x^{2n}`,
    /// `\left[…\right]`), NOT DSL delimiters, so a braced math label (`A[$\frac{a}{b}$]`) is NO LONGER
    /// dropped — it bakes. Two seams enforce this with the exact unescaped-`$` notion {@link LabelRuns}
    /// splits on: the closer scan ({@link #shapeCloser}) skips a closer that falls inside a span, and
    /// the nesting check ({@link #hasDslDelimiterOutsideMath}) tests only the TEXT (non-math) runs.
    /// The malformed→inert invariant holds: an UNTERMINATED `$` is NOT a span (its `$` stays literal),
    /// so a stray dollar in prose (`A[Cost $5]`) still finds its real closer exactly as before, and any
    /// stray delimiter OUTSIDE a span still drops the line. An unterminated node delimiter whose closer
    /// only appears inside a span (`A[$x`) still drops (closer scan returns -1).
    /// Peel a trailing `: label` off a diagram line at the FIRST colon (any
    /// surrounding spacing), returning {@code [preColonHead, label]} where label
    /// is null when absent/empty. Only the first colon delimits, so a colon
    /// INSIDE the label survives; an arrow token in the pre-colon head stays
    /// inert (callers scan the head). THE single colon-peel every label-carrying
    /// diagram type uses — so the no-space-colon regression class (sirentide/33
    /// sequence, /35 state) cannot be reintroduced one type at a time. Label is
    /// stripped but NOT capped (callers cap).
    static String[] peelLabel(String line) {
        int colon = line.indexOf(':');
        if (colon < 0) {
            return new String[] {line, null};
        }
        String raw = line.substring(colon + 1).strip();
        return new String[] {line.substring(0, colon), raw.isEmpty() ? null : raw};
    }

    private record Endpoint(String id, String label, String shape, String color, boolean shortened) {
        Endpoint(String id, String label, String shape, String color) {
            this(cap(id), label == null ? null : cap(label), shape, color,
                id.length() > MAX_LABEL_LEN || (label != null && label.length() > MAX_LABEL_LEN));
        }
    }

    // Bare graph ids may contain spaces and hyphens. Reserve statement punctuation and the
    // distinguishable shapes of unsupported edge operators without mistaking A--B for an edge.
    private static final Pattern UNPARSED_EDGE = Pattern.compile(
        "(?<!\\S)(?:--[ox]|[ox]--|(?:--|-\\.|==)(?!\\S))|--[ox](?=\\s|[A-Z]|$)");

    // Before another edge operator, a two-character opener attached to the id can start an
    // unsupported edge-text clause (A-- text -->B). Keep the same spelling in a standalone id.
    private static final Pattern ATTACHED_EDGE_TEXT = Pattern.compile("(?:--|-\\.|==)(?=\\s+\\S)");

    private static boolean hasUnparsedGraphSyntax(String id) {
        return id.indexOf(';') >= 0 || id.contains(":::") || UNPARSED_EDGE.matcher(id).find();
    }

    private static boolean hasUnparsedFlowEndpointSyntax(String id, boolean beforeEdge) {
        // The dotted text form ends with .-> rather than a complete -.-> operator.
        return hasUnparsedGraphSyntax(id) || id.contains(".->") || holdsDottedLink(id)
            || (beforeEdge && ATTACHED_EDGE_TEXT.matcher(id).find());
    }

    private static final Pattern QUOTED_TEXT = Pattern.compile("\"[^\"]*\"");

    /// True when `id` holds a dotted link this parser does not read: `-.` and, after it, `.-`, with
    /// edge text between them (`P -.Q.- R`, `P-. Q .- R`) or only more dots (`C -..- D`). Both halves
    /// are required, so `A-.B` and `X -.. Y` stay names. Spaces make no difference, so a name with both
    /// halves in it (`1-...-9`, `a-.b.-c`) is a dotted link too, also on a line of its own: that is a
    /// choice, made because a longer run of dots is an edge in Mermaid. Quoted text is not searched.
    private static boolean holdsDottedLink(String id) {
        String bare = QUOTED_TEXT.matcher(id).replaceAll("\"\"");
        int open = bare.indexOf("-.");
        return open >= 0 && bare.indexOf(".-", open + 2) >= 0;
    }

    /// True when the bare endpoint before the operator `closer` is a node followed by edge text, as in
    /// `A--yes-->B`, and not a node name that holds a dash pair, as in `A--B --> D`.
    ///
    /// THE RULE. Only the pair that opens the same kind of edge as `closer` counts (`--`, `==` or
    /// `-.`), with text on both sides of it. A pair touching the text after it opens edge text when
    /// there is a space BEFORE THE PAIR (`A --yes--> B`, `A --yes --> B`) or no space BEFORE THE
    /// OPERATOR (`A--yes-->B`), or when that text starts with a quote (`A--"yes" --> B`), as a quote
    /// there starts edge text in Mermaid. So a name holding a pair needs text tight on both sides of the pair
    /// and a space before the operator: `A--B --> D` is a name. `A--B-->D` has the shape of
    /// `A--yes-->B`, nothing in the line tells them apart, and both count as edge text. A pair with
    /// a space after it (`phase 1 -- draft --> D`) is refused by {@link #UNPARSED_EDGE} and
    /// {@link #ATTACHED_EDGE_TEXT}. Quoted text is not searched, and an endpoint with a bracketed
    /// label is not judged here: in `A--B[Label]-->D` the bracket already ends the id.
    private static boolean holdsEdgeText(String endpoint, String line, EdgeOp closer) {
        if (labelStart(endpoint) < endpoint.length()) {
            return false;
        }
        String pair = switch (closer.style()) {
            case SOLID -> "--";
            case THICK -> "==";
            case DOTTED -> "-.";
        };
        boolean touchesOperator = closer.pos() > 0
            && !Character.isWhitespace(line.charAt(closer.pos() - 1));
        String bare = QUOTED_TEXT.matcher(endpoint.strip()).replaceAll("\"\"");
        for (int at = bare.indexOf(pair, 1); at >= 0; at = bare.indexOf(pair, at + 1)) {
            if (at + 2 == bare.length() || Character.isWhitespace(bare.charAt(at + 2))) {
                continue;
            }
            boolean afterSpace = Character.isWhitespace(bare.charAt(at - 1));
            boolean quotedText = bare.charAt(at + 2) == '"';
            if (touchesOperator || afterSpace || quotedText) {
                return true;
            }
        }
        return false;
    }

    /// The offset of the first `[`, `{` or `(` in `endpoint`, or its length when it has none.
    private static int labelStart(String endpoint) {
        int at = 0;
        while (at < endpoint.length() && "[{(".indexOf(endpoint.charAt(at)) < 0) {
            at++;
        }
        return at;
    }

    /// The reason for an endpoint that was not read: {@link #REASON_EDGE_TEXT} when its id holds edge
    /// text or a dotted link, else `otherwise`. `closer` is the operator after the endpoint, or null
    /// when none follows. A dash pair inside quotes is not edge text, and edge text after a closed
    /// label (`A[x] -- text --> B`) is reported as text after a closed label.
    private static String unreadReason(String endpoint, String line, EdgeOp closer, String otherwise) {
        String id = endpoint.substring(0, labelStart(endpoint)).strip();
        String bare = QUOTED_TEXT.matcher(id).replaceAll("\"\"");
        boolean edgeText = holdsDottedLink(id)
            || (closer != null && (holdsEdgeText(endpoint, line, closer)
                || ATTACHED_EDGE_TEXT.matcher(bare).find()));
        return edgeText ? REASON_EDGE_TEXT : otherwise;
    }

    private static Endpoint parseEndpoint(String tok, boolean beforeEdge) {
        tok = tok.strip();
        if (tok.isEmpty()) {
            return null;
        }
        // The FAMILY is the earliest opening delimiter char in the token — `[` (rect/subroutine/
        // cylinder), `{` (diamond/hexagon), or `(` (rounded/circle/stadium) — mirroring the old
        // `[` vs `{` earliest-index tie-break (now widened to `(`). Whichever family opens FIRST wins.
        int openB = tok.indexOf('[');
        int openC = tok.indexOf('{');
        int openP = tok.indexOf('(');
        int open = -1;
        if (openB >= 0) {
            open = openB;
        }
        if (openC >= 0 && (open < 0 || openC < open)) {
            open = openC;
        }
        if (openP >= 0 && (open < 0 || openP < open)) {
            open = openP;
        }
        if (open < 0) {
            // Bare id: no delimiter. A trailing `#hex` on a bare id is ambiguous (a colour, or part of
            // a multi-word id?) → DROP rather than guess. Any other bare token stays a plain id.
            if (trailingHex(tok) != null || hasUnparsedFlowEndpointSyntax(tok, beforeEdge)) {
                return null;
            }
            return new Endpoint(tok, null, null, null);   // bare id, default colour
        }
        // The SHAPE within the family is decided LONGEST-DELIMITER-FIRST off the char that FOLLOWS the
        // opener: `([`→stadium before `[`→rect, `((`→circle before `(`→rounded, `{{`→hexagon before
        // `{`→diamond, `[[`→subroutine and `[(`→cylinder before `[`→rect. Rect + diamond stay EXACTLY
        // as before (a lone `[`/`{`), so their bake is byte-identical. `closeStr` is the matching closer
        // (its length == the opener's length, 1 or 2), so id/label/trailing slicing is uniform.
        char oc = tok.charAt(open);
        char nx = open + 1 < tok.length() ? tok.charAt(open + 1) : 0;
        String shape;
        String closeStr;
        switch (oc) {
            case '(' -> {
                if (nx == '[') {
                    shape = "stadium";
                    closeStr = "])";
                } else if (nx == '(') {
                    shape = "circle";
                    closeStr = "))";
                } else {
                    shape = "rounded";
                    closeStr = ")";
                }
            }
            case '[' -> {
                if (nx == '(') {
                    shape = "cylinder";
                    closeStr = ")]";
                } else if (nx == '[') {
                    shape = "subroutine";
                    closeStr = "]]";
                } else {
                    shape = "rect";
                    closeStr = "]";
                }
            }
            default -> {   // '{'
                if (nx == '{') {
                    shape = "hexagon";
                    closeStr = "}}";
                } else {
                    shape = "diamond";
                    closeStr = "}";
                }
            }
        }
        int openLen = closeStr.length();   // the opener is the same length as its closer (1 or 2)
        String id = tok.substring(0, open).strip();
        if (id.isEmpty() || hasUnparsedFlowEndpointSyntax(id, beforeEdge)) {
            return null;
        }
        int close = shapeCloser(tok, open + openLen, closeStr);
        if (close < 0) {
            // Unterminated OR MISMATCHED delimiter (`([x` / `([x}` never yield the `])` closer), or the
            // closer only appears inside a $…$ span → drop the whole line (malformed→inert, DESIGN §6).
            return null;
        }
        String color = null;
        String trailing = tok.substring(close + closeStr.length()).strip();
        if (!trailing.isEmpty()) {
            // AFTER the closer, ONLY a single `#hex` colour token is allowed; anything else drops the
            // whole line (never mint a plausible-but-wrong node from `A[Start] junk`).
            if (SirentideContract.isHexColor(trailing)) {
                color = SirentideContract.normalizeColor(trailing);
            } else {
                return null;   // trailing junk after the closer → drop (keeps the hardening pin green)
            }
        }
        String label = tok.substring(open + openLen, close);
        // A nested/unbalanced DSL delimiter inside the label means the operator-scan swallowed an arrow
        // (or the box is unbalanced) — malformed, drop rather than mint a plausible-but-wrong node.
        // EXCEPTION: braces/brackets INSIDE a well-formed `$…$` math span are LaTeX, not DSL structure,
        // so test only the TEXT runs (everything OUTSIDE math) — the moat feature (sirentide/39).
        if (hasDslDelimiterOutsideMath(label)) {
            return null;
        }
        return new Endpoint(id, label.strip(), shape, color);
    }

    /// Finds the node-shape closer: the first `closeCh` at or after `from` that is NOT inside a
    /// well-formed `$…$` inline-math span — so a `]`/`}` that is really LaTeX (a `{…}` diamond wrapping
    /// `\frac{a}{b}`, or a `$\left]…$`) does not prematurely end the label. Mirrors {@link LabelRuns}
    /// EXACTLY: `\$` is a literal dollar (never a toggle); an unescaped `$` opens a span the next
    /// unescaped `$` closes and its interior is skipped whole; an UNCLOSED or EMPTY `$$` is NOT math
    /// (the `$` is literal, the scan continues), so a stray dollar in prose (`A[Cost $5]`) finds its
    /// real closer exactly as the old `indexOf(closeCh)` did. With no `$` at all the scan IS
    /// `indexOf(closeCh, from)` (byte-parity). Returns -1 when no such closer exists (→ the caller
    /// drops the line: an unterminated delimiter).
    private static int shapeCloser(String tok, int from, String close) {
        int n = tok.length();
        char c0 = close.charAt(0);
        char c1 = close.length() > 1 ? close.charAt(1) : 0;   // 0 = single-char closer
        int i = from;
        while (i < n) {
            char c = tok.charAt(i);
            if (c == '\\' && i + 1 < n && tok.charAt(i + 1) == '$') {
                i += 2;   // \$ is a literal dollar (LabelRuns rule) — neither a span toggle nor a closer
                continue;
            }
            if (c == '$') {
                int mathClose = LabelRuns.indexOfUnescapedDollar(tok, i + 1);
                if (mathClose > i + 1) {
                    i = mathClose + 1;   // skip the whole well-formed span (its closers are LaTeX)
                    continue;
                }
                // Unclosed or empty `$$` → not math; the `$` is literal — fall through and keep scanning.
            }
            // A single-char closer matches on `c0` alone (byte-identical to the old `c == closeCh`); a
            // two-char closer additionally requires the NEXT char to be `c1` (`])`, `))`, `}}`, `]]`,
            // `)]`) — so a lone `]`/`)`/`}` inside the label never prematurely ends a paired shape.
            if (c == c0 && (c1 == 0 || (i + 1 < n && tok.charAt(i + 1) == c1))) {
                return i;
            }
            i++;
        }
        return -1;
    }

    /// True iff the label carries a DSL delimiter (`[`/`]`/`{`/`}`) OUTSIDE every well-formed `$…$`
    /// math span — a nested/unbalanced node delimiter, which drops the line (loud-not-silent). Braces
    /// inside a math span are LaTeX and are IGNORED. Reuses {@link LabelRuns#split} so the notion of
    /// "inside math" is byte-for-byte the moat splitter's: an unterminated `$` is NOT a span (its `$`
    /// stays in a {@link LabelRuns.Text} run), so a stray delimiter next to it is still caught here. A
    /// label with no `$` is one Text run, so this is exactly the old four-char scan (byte-parity).
    private static boolean hasDslDelimiterOutsideMath(String label) {
        for (LabelRuns.Run run : LabelRuns.split(label)) {
            if (run instanceof LabelRuns.Text text) {
                String s = text.s();
                if (s.indexOf('[') >= 0 || s.indexOf(']') >= 0
                    || s.indexOf('{') >= 0 || s.indexOf('}') >= 0) {
                    return true;
                }
            }
        }
        return false;
    }

    /// If `tok`'s LAST whitespace-separated token is a contract-legal `#hex` colour, returns that
    /// (raw, un-normalized); else `null`. Used to detect a colour suffix on a bare-id / state endpoint.
    private static String trailingHex(String tok) {
        int start = tok.length();
        while (start > 0 && !Character.isWhitespace(tok.charAt(start - 1))) {
            start--;
        }
        if (start > 0) {
            String tail = tok.substring(start).strip();
            if (SirentideContract.isHexColor(tail)) {
                return tail;
            }
        }
        return null;
    }

    /// Registers a node in first-seen order. A brand-new id enters with its decorated label (or the
    /// id itself when bare), subject to {@link #MAX_NODES}. An already-seen id UPGRADES from a
    /// default (label == id) to its first decorated label; the first DECORATED occurrence also sets
    /// the shape AND the colour (a later mention never changes any of them — first decoration wins).
    /// Returns true IFF this call NEWLY registered the id (so the caller assigns cluster membership on
    /// first sight only) — false for an already-seen id or one dropped past the node cap.
    private static boolean registerNode(LinkedHashMap<String, String> map, Map<String, String> shapes,
                                        Map<String, String> colors, Endpoint node) {
        String id = node.id();
        String decoratedLabel = node.label();
        String shape = node.shape();
        String color = node.color();
        boolean newlyRegistered = false;
        if (!map.containsKey(id)) {
            if (map.size() >= MAX_NODES) {
                return false;   // drop past the node cap (never throw / never allocate unboundedly)
            }
            map.put(id, decoratedLabel != null ? decoratedLabel : id);
            newlyRegistered = true;
        } else if (decoratedLabel != null && map.get(id).equals(id)) {
            map.put(id, decoratedLabel);   // first decorated occurrence upgrades a bare default
        }
        if (shape != null && map.containsKey(id) && !shapes.containsKey(id)) {
            shapes.put(id, shape);   // first decorated occurrence wins the shape too
        }
        if (color != null && map.containsKey(id) && !colors.containsKey(id)) {
            colors.put(id, color);   // first colour-bearing occurrence wins the colour
        }
        return newlyRegistered;
    }

    private static boolean hasConflictingNodeDecoration(Endpoint node, Map<String, String> labels,
            Map<String, String> shapes, Map<String, String> colors) {
        return (node.label() != null && !node.label().equals(labels.get(node.id())))
            || (node.shape() != null && !node.shape().equals(shapes.get(node.id())))
            || (node.color() != null && !node.color().equals(colors.get(node.id())));
    }

    /// Parses a sequence diagram: actors across the top and time-ordered messages between them.
    /// ```
    /// sequence
    /// Alice ->> Bob   : Request token
    /// Bob  -->> Alice : Token
    /// Alice ->> Alice : Validate locally
    /// ```
    /// Each body line is `FROM ARROW TO : label`. The ARROW is a CALL — `->>` or its alias `->`
    /// (solid, filled-triangle head) — or a REPLY — `-->>` or its alias `-->` (lighter, open-V head).
    ///
    /// SPLIT DISCIPLINE (mirrors the flowchart operator-scan): split at the FIRST ` : ` first — that
    /// is the OPTIONAL label delimiter, and the label follows the whole arrow region — then scan the
    /// pre-colon HEAD for the arrow token. So an arrow INSIDE the label (`A ->> B : retry -> escalate`)
    /// is inert (post-colon), never a mis-split. The head scan is LEFTMOST + LONGEST-at-position
    /// ({@link #scanSeqArrow}): at each offset it tries `-->>` (len 4) before `->>`/`-->` (len 3)
    /// before `->` (len 2), so a longer form never mis-splits (`->>` is a substring of `-->>`; `->` of
    /// all of them). CONSEQUENCE: actor names cannot contain an arrow token or ` : ` (documented).
    ///
    /// Both endpoints auto-register in first-seen order (a self-message `A ->> A` registers `A` once).
    /// A malformed line — no arrow token in the head, or an empty endpoint — is DROPPED whole (never
    /// throws, DESIGN §6). Caps: {@link #MAX_ACTORS} actors, {@link #MAX_DATA_ROWS} messages, and
    /// {@link #MAX_SEQUENCE_NOTES} notes; ids/labels `cap()`'d. Messages past their cap are inert as
    /// before, while the first VALID note past its cap is retained as a single bounded overflow marker
    /// on the Sequence IR. Layout rejects that marker before producing geometry, so the cap reason
    /// survives the parse boundary and no author-visible annotation is silently omitted. A bare
    /// `sequence` body (no non-blank lines) → a Sequence with no actors and `bodyHadContent=false` (an
    /// intentional blank canvas). A NON-EMPTY body that parses to zero actors (every line malformed)
    /// sets `bodyHadContent=true` so layout degrades VISIBLY.
    ///
    /// BLOCK KEYWORDS (M2 — alt/loop/par frames). A line whose FIRST token is `alt`/`loop`/`par`,
    /// `else`/`and`, or `end` AND which carries NO arrow token is a BLOCK DIRECTIVE, not a message
    /// (the no-arrow guard keeps a real message whose sender is spelled like a keyword — vanishingly
    /// rare — parsing as a message, and keeps the split robust). We track a STACK of open blocks:
    ///   • `alt`/`loop`/`par <label>` opens a block at the next message index, `depth` = the current
    ///     open count (so nesting insets in layout).
    ///   • `else <label>` (only when the innermost open block is an `alt`) / `and <label>` (only for
    ///     `par`) records a {@link Divider} at the next message index. A stray `else`/`and` — none
    ///     open, or the innermost block is the wrong kind — is IGNORED (malformed→inert, never throws).
    ///   • `end` closes the innermost open block, spanning to the last message so far. A stray `end`
    ///     (no open block) is IGNORED.
    /// Any block still open at end-of-input is closed at the last message (never throws). `else`/`and`
    /// on a block that ends up EMPTY, or a divider past the last message, is skipped in layout.
    private static Diagram parseSequence(String[] lines, String[] header, String textColor,
                                         BodySink sink) {
        String nodeColor = parseNodeColor(header);
        LinkedHashSet<String> actors = new LinkedHashSet<>();
        Map<String, String> actorLabels = new LinkedHashMap<>();
        List<SeqMessage> messages = new ArrayList<>();
        List<SeqBlock> blocks = new ArrayList<>();
        List<SeqNote> notes = new ArrayList<>();
        List<SeqLifecycle> lifecycles = new ArrayList<>();
        Set<LifecycleKind> observedLifecycles = sink == null ? null : new LinkedHashSet<>();
        Map<String, Integer> openActivations = sink == null ? null : new java.util.HashMap<>();
        SequenceFrames frames = new SequenceFrames();
        boolean bodyHadContent = false;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            bodyHadContent = true;
            if (declareSequenceParticipant(line, actors, actorLabels, sink, i)) {
                continue;
            }
            // Colons belong to the message/directive grammar. Arrows in a label or note body
            // must not turn its head into a message.
            String[] peeled = peelLabel(line);
            String head = peeled[0];
            SeqArrow arrow = scanSeqArrow(head);
            if (arrow == null || hasCreateAlias(line)) {
                if (arrow == null && frames.consume(line, messages.size(), blocks, sink, i)) {
                    continue;
                }
                SeqDirectiveResult directive = handleNoteOrLifecycle(
                    line, actors, actorLabels, notes, lifecycles, messages.size(), observedLifecycles, sink, i);
                if (directive == SeqDirectiveResult.NOTE_CAP_EXCEEDED) {
                    // Keep only the first excess note as the existing typed layout cap marker.
                    return new Sequence(new ArrayList<>(actors), messages, textColor, nodeColor,
                        bodyHadContent, blocks, notes, lifecycles, actorLabels);
                }
                if (directive == SeqDirectiveResult.NOT_DIRECTIVE) {
                    sequenceLoss(sink, i, line, "no recognized sequence message or directive", false);
                }
                continue;
            }

            String fromRaw = head.substring(0, arrow.pos()).strip();
            String toRaw = head.substring(arrow.pos() + arrow.len()).strip();
            // A single Mermaid activation sigil is syntax, not part of an actor's id. Layout
            // derives its existing implicit activation bars from the messages.
            char activation = toRaw.isEmpty() ? 0 : toRaw.charAt(0);
            if (activation == '+' || activation == '-') {
                toRaw = toRaw.substring(1).strip();
                if (toRaw.isEmpty() || toRaw.charAt(0) == '+' || toRaw.charAt(0) == '-') {
                    sequenceLoss(sink, i, line, "malformed sequence activation target", false);
                    continue;
                }
            }
            if (fromRaw.isEmpty() || toRaw.isEmpty()) {
                sequenceLoss(sink, i, line, "a sequence message is missing an endpoint", false);
                continue;
            }
            String from = cap(fromRaw);
            String to = cap(toRaw);
            registerActor(actors, from);
            registerActor(actors, to);
            if (messages.size() >= MAX_DATA_ROWS || !actors.contains(from) || !actors.contains(to)) {
                sequenceLoss(sink, i, line, "sequence actor or message limit exceeded", false);
                continue;
            }
            String label = peeled[1];
            if (fromRaw.length() > MAX_LABEL_LEN || toRaw.length() > MAX_LABEL_LEN
                || (label != null && label.length() > MAX_LABEL_LEN)) {
                sequenceLoss(sink, i, line, "a sequence actor id or message label was shortened", false);
            }
            if (openActivations != null) {
                // Mirrors SequenceLayout: calls open the callee, replies close the sender's last
                // open bar. A matching sigil has no author-visible effect to report as lost.
                if (arrow.reply()) {
                    int open = openActivations.getOrDefault(from, 0);
                    if (activation == '+' || (activation == '-' && open == 0)) {
                        sequenceLoss(sink, i, line, "explicit sequence activation disagrees with implicit bars", true);
                    }
                    if (open > 0) {
                        openActivations.put(from, open - 1);
                    }
                } else {
                    if (activation == '-') {
                        sequenceLoss(sink, i, line, "explicit sequence activation disagrees with implicit bars", true);
                    }
                    openActivations.merge(to, 1, Integer::sum);
                }
            }
            messages.add(new SeqMessage(from, to, label == null ? null : cap(label), arrow.reply()));
        }
        frames.finish(messages.size(), blocks, sink);
        return new Sequence(new ArrayList<>(actors), messages, textColor, nodeColor, bodyHadContent,
            blocks, notes, lifecycles, actorLabels);
    }

    private static void sequenceLoss(BodySink sink, int line, String text, String reason,
                                     boolean unsupported) {
        if (sink != null) {
            sink.drop(line, text, reason, unsupported);
        }
    }

    /// The reserved leading NOTE / LIFECYCLE keywords (M2 enrichment). A line whose first token is one
    /// of these AND which has no arrow token is a note/lifecycle directive (never an actor name).
    private static final String KW_NOTE = "note";
    private static final String KW_CREATE = "create";
    private static final String KW_DESTROY = "destroy";
    /// Optional kind keywords after lifecycle verbs.
    private static final String KW_PARTICIPANT = "participant";
    private static final String KW_ACTOR = "actor";

    /// Registers a participant id in declaration order and optionally assigns an independent label.
    private static boolean declareSequenceParticipant(String line, LinkedHashSet<String> actors,
            Map<String, String> actorLabels, BodySink sink, int lineIndex) {
        String[] declaration = splitKeyword(line);
        if (!declaration[0].equals(KW_PARTICIPANT)) {
            return false;
        }
        String[] idAndAlias = splitKeyword(declaration[1]);
        String id = idAndAlias[0];
        String aliasClause = idAndAlias[1];
        boolean hasAliasKeyword = splitKeyword(aliasClause)[0].equals("as");
        if (!hasAliasKeyword && scanSeqArrow(peelLabel(line)[0]) != null) {
            // An actor called 'participant' can still send a message. In a real declaration,
            // a quoted or unquoted alias after 'as' may contain an arrow as literal text.
            return false;
        }
        if (registerSequenceParticipant(id, aliasClause, actors, actorLabels, sink, lineIndex, line) == null) {
            sequenceLoss(sink, lineIndex, line, "malformed participant declaration", false);
        }
        return true;
    }

    private static String registerSequenceParticipant(String id, String aliasClause,
            LinkedHashSet<String> actors, Map<String, String> actorLabels, BodySink sink,
            int lineIndex, String line) {
        String label = participantLabel(aliasClause);
        if (id.isEmpty() || id.indexOf(':') >= 0 || id.startsWith("+") || id.startsWith("-")
            || label == null) {
            return null;
        }
        String actor = cap(id);
        registerActor(actors, actor);
        if (!actors.contains(actor)) {
            sequenceLoss(sink, lineIndex, line, "sequence actor limit exceeded", false);
        } else if (!label.isEmpty()) {
            String display = cap(label);
            String previous = actorLabels.putIfAbsent(actor, display);
            if (previous != null && !previous.equals(display)) {
                sequenceLoss(sink, lineIndex, line, "conflicting label for a declared participant", false);
            } else if (id.length() > MAX_LABEL_LEN || label.length() > MAX_LABEL_LEN) {
                sequenceLoss(sink, lineIndex, line, "a participant id or label was shortened", false);
            }
        } else if (id.length() > MAX_LABEL_LEN) {
            sequenceLoss(sink, lineIndex, line, "a participant id was shortened", false);
        }
        return actor;
    }

    /// Empty means a bare declaration; null means its optional `as` clause was malformed.
    private static String participantLabel(String rest) {
        if (rest.isEmpty()) {
            return "";
        }
        String[] alias = splitKeyword(rest);
        if (!alias[0].equals("as")) {
            return null;
        }
        String text = alias[1];
        if (text.startsWith("\"") != text.endsWith("\"") || text.equals("\"")) {
            return null;
        }
        String label = unquote(text);
        return label.isBlank() ? null : label;
    }

    /// Handles a note / create / destroy directive line (arrowless, or a create alias). Returns
    /// CONSUMED when the first token was one of those keywords (added an event or swallowed an inert
    /// malformed directive), NOT_DIRECTIVE when the caller should fall through to message parsing,
    /// or NOTE_CAP_EXCEEDED for the first valid note past the explicit bound. `atMsg` is
    /// `messages.size()` — the index the NEXT message will take, so a note/create/destroy anchors
    /// between the surrounding messages (the same convention the block keywords use). Robustness
    /// (DESIGN §6): malformed notes and unknown-actor lifecycle events stay inert, never throw.
    private enum SeqDirectiveResult {
        NOT_DIRECTIVE,
        CONSUMED,
        NOTE_CAP_EXCEEDED
    }

    private record LifecycleKind(String actor, boolean create) {}

    private static boolean hasCreateAlias(String line) {
        String[] directive = splitKeyword(line);
        if (!directive[0].equals(KW_CREATE)) {
            return false;
        }
        String[] declaration = splitKeyword(stripLifecycleKind(directive[1], true));
        return splitKeyword(declaration[1])[0].equals("as");
    }

    private static SeqDirectiveResult handleNoteOrLifecycle(
        String line, LinkedHashSet<String> actors, Map<String, String> actorLabels,
        List<SeqNote> notes, List<SeqLifecycle> lifecycles, int atMsg,
        Set<LifecycleKind> observedLifecycles, BodySink sink, int lineIndex
    ) {
        String[] kwRest = splitKeyword(line);
        String keyword = kwRest[0].equalsIgnoreCase(KW_NOTE) ? KW_NOTE : kwRest[0];
        switch (keyword) {
            case KW_NOTE -> {
                SeqNote note = parseNote(kwRest[1], actors, atMsg, sink, lineIndex, line);
                if (note != null) {
                    notes.add(note);
                    if (notes.size() > MAX_SEQUENCE_NOTES) {
                        return SeqDirectiveResult.NOTE_CAP_EXCEEDED;
                    }
                }
                if (note == null) {
                    sequenceLoss(sink, lineIndex, line, "a sequence note has invalid text, position or actors", false);
                }
                return SeqDirectiveResult.CONSUMED;
            }
            case KW_CREATE -> {
                // A create declaration introduces the actor and can name a separate display alias.
                String rawActor = stripLifecycleKind(kwRest[1], true);
                String[] declaration = splitKeyword(rawActor);
                if (splitKeyword(declaration[1])[0].equals("as")) {
                    String actor = registerSequenceParticipant(declaration[0], declaration[1], actors,
                        actorLabels, sink, lineIndex, line);
                    if (actor == null) {
                        sequenceLoss(sink, lineIndex, line, "create directive has a malformed participant alias", false);
                    } else if (actors.contains(actor)) {
                        lifecycles.add(new SeqLifecycle(actor, true, atMsg));
                        reportLifecycleLoss(observedLifecycles, actor, true, actor, sink, lineIndex, line);
                    }
                    return SeqDirectiveResult.CONSUMED;
                }
                String actor = cap(rawActor);
                if (!actor.isEmpty()) {
                    registerActor(actors, actor);
                    if (actors.contains(actor)) {
                        lifecycles.add(new SeqLifecycle(actor, true, atMsg));
                        reportLifecycleLoss(observedLifecycles, actor, true, rawActor, sink, lineIndex, line);
                        return SeqDirectiveResult.CONSUMED;
                    }
                }
                sequenceLoss(sink, lineIndex, line, "create directive has no registered actor", false);
                return SeqDirectiveResult.CONSUMED;
            }
            case KW_DESTROY -> {
                // `destroy [participant] X` ends an ALREADY-REGISTERED actor's lifeline. An unknown /
                // empty actor is inert (destroying a non-existent participant is meaningless).
                String rawActor = stripLifecycleKind(kwRest[1], false);
                String actor = cap(rawActor);
                if (!actor.isEmpty() && actors.contains(actor)) {
                    lifecycles.add(new SeqLifecycle(actor, false, atMsg));
                    reportLifecycleLoss(observedLifecycles, actor, false, rawActor, sink, lineIndex, line);
                } else {
                    sequenceLoss(sink, lineIndex, line, "destroy directive names no existing actor", false);
                }
                return SeqDirectiveResult.CONSUMED;
            }
            default -> {
                // Not a note/lifecycle keyword → fall through to the message parse.
                return SeqDirectiveResult.NOT_DIRECTIVE;
            }
        }
    }

    private static void reportLifecycleLoss(Set<LifecycleKind> observed, String actor, boolean create,
            String rawActor, BodySink sink, int lineIndex, String line) {
        if (observed == null) {
            return;
        }
        if (!observed.add(new LifecycleKind(actor, create))) {
            String directive = create ? "create" : "destroy";
            sequenceLoss(sink, lineIndex, line, "a repeated " + directive + " directive was ignored", false);
        } else if (rawActor.length() > MAX_LABEL_LEN) {
            sequenceLoss(sink, lineIndex, line, "a lifecycle participant id was shortened", false);
        }
    }

    /// Strips the optional kind keyword before the id. Mermaid accepts `actor` as a creation kind.
    private static String stripLifecycleKind(String rest, boolean create) {
        String s = rest.strip();
        String[] kindAndId = splitKeyword(s);
        if (kindAndId[0].equals(KW_PARTICIPANT) || (create && kindAndId[0].equals(KW_ACTOR))) {
            return kindAndId[1];
        }
        return s;
    }

    /// Parses a `note` directive tail (everything after the `note` keyword) into a {@link SeqNote}, or
    /// null when malformed (→ the caller drops it, inert). Form:
    /// `(over|left of|right of) <actor>[,<actor2>] : text`. The label is peeled at the FIRST colon
    /// (the text); the pre-colon head names the position + actor(s). `over` takes 1 OR 2 actors (a
    /// two-actor note SPANS them); `left of`/`right of` take a SINGLE actor (a second is ignored). Every
    /// referenced actor must be KNOWN (first-seen already) — an unknown actor, a missing/empty text, an
    /// unrecognized position, or no resolvable actor all yield null (malformed→inert, DESIGN §6).
    private static SeqNote parseNote(String rest, LinkedHashSet<String> actors, int atMsg,
            BodySink sink, int lineIndex, String line) {
        String[] peeled = peelLabel(rest);
        String head = peeled[0].strip();
        String text = peeled[1] == null ? null : cap(peeled[1]);
        if (text == null) {
            return null;   // a textless note is dropped
        }
        String position;
        String actorsPart;
        if (head.regionMatches(true, 0, "over ", 0, "over ".length())) {
            position = "over";
            actorsPart = head.substring("over ".length()).strip();
        } else if (head.regionMatches(true, 0, "left of ", 0, "left of ".length())) {
            position = "left";
            actorsPart = head.substring("left of ".length()).strip();
        } else if (head.regionMatches(true, 0, "right of ", 0, "right of ".length())) {
            position = "right";
            actorsPart = head.substring("right of ".length()).strip();
        } else {
            return null;   // unrecognized position keyword → inert
        }
        // Resolve the referenced actors: every non-empty token must be a KNOWN actor (a note does not
        // register new actors — it annotates existing ones). Any unknown token drops the whole note.
        List<String> resolved = new ArrayList<>();
        boolean shortened = peeled[1].length() > MAX_LABEL_LEN;
        boolean emptyActor = false;
        for (String tok : actorsPart.split(",", -1)) {
            String rawActor = tok.strip();
            if (rawActor.isEmpty()) {
                emptyActor = true;
                continue;
            }
            String actor = cap(rawActor);
            if (!actors.contains(actor)) {
                return null;
            }
            shortened |= rawActor.length() > MAX_LABEL_LEN;
            resolved.add(actor);
        }
        if (resolved.isEmpty()) {
            return null;   // no resolvable actor → inert
        }
        int actorLimit = position.equals("over") ? 2 : 1;
        if (resolved.size() > actorLimit) {
            sequenceLoss(sink, lineIndex, line, "extra actors on a sequence note were omitted", false);
            resolved = resolved.subList(0, actorLimit);
        } else if (emptyActor) {
            sequenceLoss(sink, lineIndex, line, "a sequence note has an empty actor entry", false);
        } else if (shortened) {
            sequenceLoss(sink, lineIndex, line, "a sequence note or its actor ids were shortened", false);
        }
        return new SeqNote(position, resolved, text, atMsg);
    }

    /// The reserved leading block keywords (M2). A line whose first whitespace-delimited token is one
    /// of these AND which has no arrow token is a block directive (never an actor name).
    private static final String KW_ALT = "alt";
    private static final String KW_LOOP = "loop";
    private static final String KW_PAR = "par";
    private static final String KW_ELSE = "else";
    private static final String KW_AND = "and";
    private static final String KW_END = "end";

    /// Tracks discarded frame headers too, so their ends cannot close an enclosing drawn frame.
    private static final class SequenceFrames {
        private final Deque<OpenBlock> stack = new ArrayDeque<>();
        private int overflowDepth;

        boolean consume(String line, int nextMessage, List<SeqBlock> blocks,
                        BodySink sink, int lineIndex) {
            String[] parts = splitKeyword(line);
            String keyword = parts[0];
            String label = parts[1];
            switch (keyword) {
                case KW_ALT, KW_LOOP, KW_PAR -> open(keyword, label, true, nextMessage,
                    sink, lineIndex, line);
                case "opt", "break", "critical", "rect" -> open(keyword, label, false, nextMessage,
                    sink, lineIndex, line);
                case KW_ELSE, KW_AND -> {
                    String owner = keyword.equals(KW_ELSE) ? KW_ALT : KW_PAR;
                    OpenBlock top = stack.peek();
                    if (overflowDepth == 0 && top != null && top.kind.equals(owner)
                        && top.dividers.size() < MAX_DATA_ROWS) {
                        top.dividers.add(new Divider(nextMessage, cap(label)));
                        if (label.length() > MAX_LABEL_LEN) {
                            sequenceLoss(sink, lineIndex, line, "a sequence divider label was shortened", false);
                        }
                    } else {
                        sequenceLoss(sink, lineIndex, line,
                            "a sequence divider has no matching frame or exceeds the divider limit", false);
                    }
                }
                case KW_END -> {
                    if (overflowDepth > 0) {
                        overflowDepth--;
                    } else if (stack.isEmpty()) {
                        sequenceLoss(sink, lineIndex, line, "unmatched sequence end", false);
                    } else {
                        finishFrame(stack.pop(), nextMessage, blocks, sink);
                        if (!label.isEmpty()) {
                            sequenceLoss(sink, lineIndex, line, "text after a sequence end was ignored", false);
                        }
                    }
                }
                default -> {
                    return false;
                }
            }
            return true;
        }

        private void open(String kind, String label, boolean drawn, int nextMessage, BodySink sink,
                          int lineIndex, String line) {
            if (stack.size() >= MAX_BLOCK_DEPTH) {
                overflowDepth++;
                sequenceLoss(sink, lineIndex, line, "sequence frame nesting limit exceeded", false);
                return;
            }
            if (!drawn) {
                sequenceLoss(sink, lineIndex, line, "unsupported sequence frame " + kind, true);
            } else if (label.length() > MAX_LABEL_LEN) {
                sequenceLoss(sink, lineIndex, line, "a sequence frame label was shortened", false);
            }
            int depth = (int) stack.stream().filter(block -> block.drawn).count();
            stack.push(new OpenBlock(kind, cap(label), nextMessage, depth, drawn, lineIndex, line));
        }

        void finish(int nextMessage, List<SeqBlock> blocks, BodySink sink) {
            while (!stack.isEmpty()) {
                OpenBlock frame = stack.pop();
                if (frame.drawn) {
                    sequenceLoss(sink, frame.lineIndex, frame.source, "sequence frame has no end", false);
                }
                finishFrame(frame, nextMessage, blocks, sink);
            }
        }

        private static void finishFrame(OpenBlock frame, int nextMessage, List<SeqBlock> blocks,
                                        BodySink sink) {
            if (!frame.drawn) {
                return;
            }
            if (frame.fromMsg >= nextMessage) {
                sequenceLoss(sink, frame.lineIndex, frame.source, "sequence frame contains no messages", false);
            } else if (frame.dividers.stream().anyMatch(divider -> divider.atMsg() >= nextMessage)) {
                sequenceLoss(sink, frame.lineIndex, frame.source, "sequence frame has a trailing divider", false);
            }
            blocks.add(frame.close(nextMessage - 1));
        }
    }

    /// Splits a directive line into `[keyword, rest]` — the first whitespace-delimited token and the
    /// remaining free-text label (stripped; "" when the keyword stands alone, e.g. a bare `end`).
    /// The FORWARD-COMPAT SHAPE RULE (plan 66572bcd, ruling sirentide/923 as amended by my 944).
    /// True when an arrowless line looks like a directive this parser has never met: a bare first
    /// word carrying no label delimiter, followed by a `key:value` payload. Such a line is DROPPED
    /// and named rather than minted as a lone node wearing its own directive text — the playground
    /// silent-mint finding, where `classDef critical fill:#fee2e2` on a pre-classDef parser rendered
    /// a phantom node with CSS for a name.
    ///
    /// TWO CONDITIONS, NOT THREE — and the missing one is deliberate, so do not re-add it. The
    /// ruling's first conjunct was "not a valid node under parseEndpoint". Measured by reflection
    /// (my sirentide/944): parseEndpoint returns a VALID node for `quuxStyle zork fill:#f00`, for
    /// `classDef danger fill:#ff0000`, and for every refuting family. So that conjunct is FALSE for
    /// exactly the line this rule condemns, and an ALL-of gate containing it can never fire. The
    /// inversion is the mechanism rather than an oversight: parseEndpoint ACCEPTING the line is not
    /// incidental to the defect, it is WHY the line mints.
    ///
    /// NARROW ON PURPOSE, after a corpus refutation. An earlier design condemned any top-level
    /// whitespace, and the corpus refuted it — FlowchartTest:203 pins a divergence from mermaid at
    /// exactly that point, and a multi-word bare line like `Two Words Bare` is a legal node here.
    /// The `key:value` payload is what separates a CSS-carrying directive from a multi-word label.
    ///
    /// THE RESIDUAL, stated rather than hidden (ruling's close): a PAYLOAD-LESS directive keyword
    /// (`animate fast`) still mints. That is the deliberate cost of the narrowness, and it is what
    /// the version-skew plan (B) exists to cover. This rule catches the CSS-payload family only.
    private static boolean isUnknownDirectiveShape(String[] kwRest) {
        String keyword = kwRest[0];
        String rest = kwRest[1];
        if (keyword.isEmpty() || rest.isEmpty()) {
            return false;                       // a bare single token is a node (`style`, `A`)
        }
        for (int i = 0; i < keyword.length(); i++) {
            char c = keyword.charAt(i);
            if (c == '[' || c == '{' || c == '(' || c == '"' || c == '|') {
                return false;                   // `A[Start] #22c55e` — a delimited node, not a directive
            }
        }
        return hasKeyValuePayload(rest);
    }

    /// A `key:value` payload in the rest of a directive-shaped line: a colon with a non-blank token
    /// on BOTH sides, scanned OUTSIDE any label span so a colon inside `A[a:b]` is label content.
    /// The both-sides requirement is what keeps `accTitle:`-style trailing colons and a bare `:`
    /// from reading as a payload.
    private static boolean hasKeyValuePayload(String rest) {
        char bracketClose = 0;
        boolean inPipe = false;
        boolean inQuote = false;
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (bracketClose != 0) {
                if (c == bracketClose) {
                    bracketClose = 0;
                }
                continue;
            }
            // A QUOTED span is a span too. Found by mutation-probing my own scan: without this
            // arm `foo "a:b"` was CONDEMNED — a colon inside a quoted label read as a payload,
            // the exact false positive this rule's narrowness exists to prevent. The keyword
            // check above already treats `"` as a delimiter; this scan did not, and that
            // asymmetry is easy to write and invisible until a case actually reaches it.
            if (inQuote) {
                if (c == '"') {
                    inQuote = false;
                }
                continue;
            }
            if (inPipe) {
                if (c == '|') {
                    inPipe = false;
                }
                continue;
            }
            if (c == '[') {
                bracketClose = ']';
            } else if (c == '{') {
                bracketClose = '}';
            } else if (c == '(') {
                bracketClose = ')';
            } else if (c == '"') {
                inQuote = true;
            } else if (c == '|') {
                inPipe = true;
            } else if (c == ':' && i > 0 && i + 1 < rest.length()
                    && !Character.isWhitespace(rest.charAt(i - 1))
                    && !Character.isWhitespace(rest.charAt(i + 1))) {
                return true;
            }
        }
        return false;
    }

    /// The `REASON_*` phrase for an arrowless flowchart line that is one of the THREE NAMED
    /// non-Mermaid forms of plan 233e942e, or `null`. The caller asks only about a line that parsed as
    /// a BARE id; a line with a shape opener (`+ A[Start]`) never reaches here. Each form used to parse as a bare node whose
    /// id was the entire source line, at outcome=OK, with no caveat; the caller now drops the line
    /// and names it, the same drop-and-name convention as {@link #isUnknownDirectiveShape} and the
    /// operator-residue guard. One family per arm, each matched on whitespace-separated tokens
    /// (any {@link Character#isWhitespace} run, so a tab cannot restore the mint):
    ///   - STATUS-KEYWORD LINE: exactly three tokens, `status <id> <word>`, where `<word>` is one of
    ///     the built-in status words ({@link #STATUS_WORDS}: danger, warn, ok, neutral). The
    ///     supported spelling is `class <id> status-danger`.
    ///   - LEADING OPERATOR: the first of two or more tokens is a lone `+` (`+ B`).
    ///   - TRAILING OPERATOR: the last of two or more tokens is a lone `<` (`A <`).
    ///
    /// NAMED FORMS, NOT A GENERAL PREDICATE, and the narrowness is the point (ruled for plan
    /// 233e942e). A multi-word bare line is a LEGAL node here (`Two Words Bare`, pinned by
    /// UnknownDirectiveShapeTest control 1), so a wider rule such as "a bare line with spaces"
    /// would condemn legal input, and this repository has no parser-extracted corpus to check a
    /// wider rule against. A named form asserts only about the input it names. So `status report`,
    /// `x < y`, `A + B` and `C++` are untouched: none is one of the three forms. A bare name that IS
    /// exactly one of the forms (`status is ok`, `+ Add item`, `Is count <`) is dropped and named; the
    /// author keeps it as a bracketed label (`n1[status is ok]`).
    private static String unreadBareLineReason(String line) {
        List<String> tokens = whitespaceTokens(line);
        if (tokens.size() < 2) {
            return null;                        // a single token is a node (`status`, `+`, `<`)
        }
        if (tokens.size() == 3 && tokens.get(0).equals("status")
                && STATUS_WORDS.containsValue(tokens.get(2))) {
            return REASON_STATUS_LINE;
        }
        if (tokens.getFirst().equals("+")) {
            return REASON_LEADING_PLUS;
        }
        if (tokens.getLast().equals("<")) {
            return REASON_TRAILING_LT;
        }
        return null;
    }

    /// The tokens of `line` split on runs of {@link Character#isWhitespace} — the same notion of
    /// whitespace `String.strip()` and {@link #trailingHex} use, wider than {@link #splitKeyword}'s
    /// space-or-tab cut.
    private static List<String> whitespaceTokens(String line) {
        List<String> tokens = new ArrayList<>();
        int n = line.length();
        int i = 0;
        while (i < n) {
            while (i < n && Character.isWhitespace(line.charAt(i))) {
                i++;
            }
            int start = i;
            while (i < n && !Character.isWhitespace(line.charAt(i))) {
                i++;
            }
            if (i > start) {
                tokens.add(line.substring(start, i));
            }
        }
        return tokens;
    }

    private static String[] splitKeyword(String line) {
        int sp = line.indexOf(' ');
        int tab = line.indexOf('\t');
        int cut = sp < 0 ? tab : (tab < 0 ? sp : Math.min(sp, tab));
        if (cut < 0) {
            return new String[] {line, ""};
        }
        return new String[] {line.substring(0, cut), line.substring(cut + 1).strip()};
    }

    /// A mutable open-block accumulator on the parse stack: its kind/label/`fromMsg`/`depth` are fixed
    /// at open time; `dividers` grow as `else`/`and` lines arrive; `close` freezes it to an immutable
    /// {@link SeqBlock} spanning `[fromMsg, toMsg]`. Parse-internal, never surfaced in the IR.
    private static final class OpenBlock {
        final String kind;
        final String label;
        final int fromMsg;
        final int depth;
        final boolean drawn;
        final int lineIndex;
        final String source;
        final List<Divider> dividers = new ArrayList<>();

        OpenBlock(String kind, String label, int fromMsg, int depth, boolean drawn,
                  int lineIndex, String source) {
            this.kind = kind;
            this.label = label;
            this.fromMsg = fromMsg;
            this.depth = depth;
            this.drawn = drawn;
            this.lineIndex = lineIndex;
            this.source = source;
        }

        SeqBlock close(int toMsg) {
            return new SeqBlock(kind, label, fromMsg, toMsg, dividers, depth);
        }
    }

    /// A located sequence-message arrow: byte `pos` in the head, token `len`, and whether it is a
    /// REPLY (`-->>` / `-->`) rather than a CALL (`->>` / `->`).
    private record SeqArrow(int pos, int len, boolean reply) {}

    /// Scans a head segment for the arrow token — LEFTMOST match, LONGEST token at that position, so a
    /// longer form never mis-splits (`->>` is a substring of `-->>`; `->` a substring of all). The
    /// left-to-right walk guarantees we never start MID-token: a `-->>` at offset j is caught at j, so
    /// the loop never reaches j+1 to spuriously match the embedded `->>`. Returns null when the head
    /// carries no arrow token (→ the caller drops the line, loud-not-silent). `-->>`/`-->` are replies;
    /// `->>`/`->` are calls.
    private static SeqArrow scanSeqArrow(String head) {
        int n = head.length();
        for (int i = 0; i < n; i++) {
            if (head.startsWith("-->>", i)) {
                return new SeqArrow(i, 4, true);    // reply
            }
            if (head.startsWith("->>", i)) {
                return new SeqArrow(i, 3, false);   // call
            }
            if (head.startsWith("-->", i)) {
                return new SeqArrow(i, 3, true);    // reply alias
            }
            if (head.startsWith("->", i)) {
                return new SeqArrow(i, 2, false);   // call alias
            }
        }
        return null;
    }

    /// Registers an actor in first-seen order, up to {@link #MAX_ACTORS}; past the cap a brand-new
    /// actor is dropped (never throws / never allocates unboundedly). An already-seen actor is a no-op.
    private static void registerActor(LinkedHashSet<String> actors, String id) {
        if (!actors.contains(id) && actors.size() < MAX_ACTORS) {
            actors.add(id);
        }
    }

    /// The reserved pseudostate node ids — mermaid's `[*]` maps to `__start__` when it is a
    /// transition SOURCE and `__end__` when it is a TARGET, so a single `[*]` token can resolve to
    /// EITHER depending on its role in a given hop (they are registered as two DISTINCT nodes).
    private static final String START_ID = "__start__";
    private static final String END_ID = "__end__";
    private static final String STATE_TOKEN = "[*]";

    /// Parses a mermaid-style state diagram — a directed graph of states + transitions, layered by the
    /// SAME engine flowcharts use (it wraps a {@link Flowchart} in a {@link StateDiagram}).
    /// ```
    /// state
    /// [*] --> Idle
    /// Idle --> Running : start
    /// Running --> Idle : stop
    /// Running --> [*]
    /// ```
    /// Each body line is either a TRANSITION (`SRC --> DST [ : label]`, chainable `A --> B --> C`) or
    /// a bare STATE declaration (`S`, or `S : display name`). The transition label is mermaid-style —
    /// it follows a `:` AFTER the destination, NOT `|pipes|`. So the line is split at its FIRST
    /// top-level ` : ` into (edges-part, tail); the tail is a TRANSITION label when the edges-part has
    /// arrows, or a state DISPLAY NAME when it does not. On a chained transition the label applies to
    /// the LAST hop only (mermaid semantics). `[*]` is the START pseudostate (id `__start__`) when it
    /// is a hop SOURCE and the END pseudostate (id `__end__`) when it is a hop TARGET; both carry an
    /// The `state` keyword that opens a declaration or a composite block.
    private static final String KW_STATE = "state";
    private static final Pattern STATE_ALIAS = Pattern.compile(
        "state\\s+\"([^\"]+)\"\\s+as\\s+([^\\s#{}:\"]+)");
    private static final Set<String> STATE_DIRECTIVES = Set.of(
        "note", "hide", "show", "classDef", "class");

    /// Scan a STATE-DIAGRAM body for the first composite-state block opener (plan 8a991947 slice 2),
    /// returning its {@link UnsupportedConstruct} with a 0-BASED `line` index into `lines`, or `null`.
    /// Shared by {@link #detectUnsupportedConstruct} (which names it) and {@link #parseStateDiagram}
    /// (which degrades on it) — the same two-part shape {@link #firstUnsupportedFlowToken} has.
    ///
    /// A composite state is `state X { … }`: nested states inside a block. This parser has no notion
    /// of nesting, so before this guard the opener became a LITERAL box labelled `state Active {`,
    /// the closing `}` became a box labelled `}`, and — the part that makes this silent-WRONG
    /// rather than silent-MISSING — the nested `[*]` fused with the OUTER start pseudostate,
    /// emitting a start transition the author never wrote.
    ///
    /// WHY THAT FORCES DEGRADING THE WHOLE DIAGRAM RATHER THAN RENDERING THE SUPPORTED SUBSET, and
    /// this is Fixpoint's argument from the review (sirentide/874), sharper than the one I first
    /// wrote here: the fabricated edge sits BESIDE a structurally identical AUTHORED edge from the
    /// SAME source node. Measured on the pre-guard parser:
    ///
    ///     stateDiagram-v2          edges: __start__ -> Idle      (AUTHORED)
    ///       [*] --> Idle                  __start__ -> Running   (FABRICATED)
    ///       state Active {                Idle -> Active         (AUTHORED)
    ///         [*] --> Running
    ///       }
    ///       Idle --> Active
    ///
    /// Same shape, same style, same origin node — so a reader has no positional or syntactic cue to
    /// tell the invented edge from the real one. That is what makes "render what we understand and
    /// drop the rest" wrong HERE specifically, rather than merely inadvisable in general: the
    /// surviving output is not a subset of the author's diagram, it is a different diagram that
    /// looks equally authored.
    ///
    /// (Note the fabricated edge is whichever transition the NESTED `[*]` opens; in the fixture used
    /// by {@code CompositeStateGuardTest} the nesting targets `Idle`, so there it is
    /// `__start__ -> Idle` that is invented and `__start__ -> Active` that is authored. The identity
    /// of the invented edge moves with the fixture — the property does not.)
    ///
    /// POSITION CLASS, mirroring the flowchart scanner's rule that a sigil inside a span is content:
    /// detection keys on the STATEMENT, after {@link #peelLabel} removes any `: label` tail, so a
    /// brace the author typed inside a transition label (`Idle --> Running : retry {3}`) is text and
    /// never trips this. It also requires the `state` KEYWORD to open the statement AND a brace to be
    /// present. A quoted alias label is a display span, so braces inside a valid alias label
    /// are text, just as braces inside a transition label are text.
    private static UnsupportedConstruct firstUnsupportedStateToken(String[] lines) {
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            // Peel the `: label` tail FIRST, exactly as parseStateDiagram does, so the scanner and the
            // parser agree on what counts as the statement. Scanning the raw line instead would read a
            // brace inside a label as a block opener.
            String statement = peelLabel(line)[0].strip();
            if (splitKeyword(statement)[0].equals(KW_STATE) && statement.indexOf('{') >= 0
                && !STATE_ALIAS.matcher(line).matches()) {
                return new UnsupportedConstruct(statement, i,
                    "composite (nested) states are not supported: `" + cap(statement) + "` opens a "
                        + "state block. Sirentide's state diagrams are flat, and rendering the "
                        + "supported subset would emit boxes named after the block delimiters plus a "
                        + "start transition into the nested state that you did not write. Flatten the "
                        + "nested states, or split them into a second diagram.");
            }
        }
        return null;
    }

    /// EMPTY label so layout draws a disc/bullseye with no text. Arrow splitting reuses
    /// {@link #topLevelArrows}. Malformed rows (empty endpoint, bare `[*]`) drop, never throw
    /// (DESIGN §6). Caps {@link #MAX_NODES}/{@link #MAX_EDGES} bound the graph. Empty body → a state
    /// diagram with no states (round-trips, NOT degraded to Empty).
    private static Diagram parseStateDiagram(String[] lines, String[] header, String textColor,
                                            BodySink sink) {
        // Composite `state X { … }` blocks degrade the WHOLE diagram to the inert shell rather than
        // render a misleading partial — the same call parseFlowchart makes for its own unsupported
        // constructs, and for the same reason: the wrong part is indistinguishable from the right
        // part. The diagnostic channel NAMES the block via detectUnsupportedConstruct.
        if (firstUnsupportedStateToken(lines) != null) {
            return new Empty();
        }
        // Header `nodecolor=#hex` colours every state box (null → the built-in default); a per-state
        // trailing `#hex` (`Idle #22c55e`) overrides it, riding the same endpoint parse as flowcharts.
        String nodeColor = parseNodeColor(header);
        LinkedHashMap<String, String> nodeLabels = new LinkedHashMap<>();
        Map<String, String> nodeShapes = new java.util.HashMap<>();
        Map<String, String> nodeColors = new java.util.HashMap<>();
        Map<String, String> stateDescriptions = new java.util.HashMap<>();
        List<FlowEdge> edges = new ArrayList<>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            if (declareStateAlias(line, nodeLabels, nodeShapes, nodeColors, sink, i)) {
                continue;
            }
            int colon = line.indexOf(':');
            if (colon >= 0 && line.startsWith(":::", colon)) {
                stateLoss(sink, i, line, "an unsupported inline state class was ignored", true);
                continue;
            }
            // Split off the FIRST ` : ` tail. The colon FOLLOWS the destination, so scan arrows on the
            // pre-colon segment: the tail is a transition label (arrows present) or a display name (not).
            String[] peeled = peelLabel(line);
            String edgesPart = peeled[0].strip();
            String tail = peeled[1] == null ? null : cap(peeled[1]);
            List<Integer> arrows = topLevelArrows(edgesPart);
            String unreadArrow = unreadStateArrowReason(edgesPart, arrows);
            if (unreadArrow != null) {
                stateLoss(sink, i, line, unreadArrow, true);
                continue;
            }
            if (arrows.isEmpty()) {
                String[] statement = splitKeyword(edgesPart);
                if (isReservedDirectiveLine(splitKeyword(line))
                    || (STATE_DIRECTIVES.contains(statement[0]) && !statement[1].isEmpty())) {
                    stateLoss(sink, i, line, "an unsupported state directive was ignored", true);
                    continue;
                }
                // The explicit keyword introduces a description. The bare colon form
                // is a legacy display-name declaration and keeps its anchor behavior.
                String[] pc = peelStateEndpoint(edgesPart);
                String rawId = pc[0];
                String[] declaration = splitKeyword(rawId);
                boolean explicit = declaration[0].equals(KW_STATE);
                if (explicit) {
                    rawId = declaration[1];
                    if (!splitKeyword(rawId)[1].isEmpty() || rawId.equals(START_ID)
                        || rawId.equals(END_ID)) {
                        stateLoss(sink, i, line, "malformed state declaration", false);
                        continue;
                    }
                }
                if (!isStateEndpoint(rawId) || rawId.equals(STATE_TOKEN)) {
                    stateLoss(sink, i, line, "a state declaration has no usable id", false);
                    continue;
                }
                String id = cap(rawId);
                registerState(nodeLabels, nodeShapes, nodeColors, id, explicit ? null : tail, pc[1]);
                if (!nodeLabels.containsKey(id)) {
                    stateLoss(sink, i, line, "state node limit exceeded", false);
                    continue;
                }
                if (explicit && tail == null && colon >= 0) {
                    stateLoss(sink, i, line, "a state description has no text", false);
                } else if (tail != null && explicit) {
                    String previous = stateDescriptions.putIfAbsent(id, tail);
                    if (previous != null && !previous.equals(tail)) {
                        stateLoss(sink, i, line, "conflicting state descriptions", false);
                        continue;
                    }
                } else if (tail != null && !tail.equals(nodeLabels.get(id))) {
                    stateLoss(sink, i, line, "conflicting display names for a state", false);
                    continue;
                }
                if (pc[1] != null && !pc[1].equals(nodeColors.get(id))) {
                    stateLoss(sink, i, line, "a conflicting state colour was ignored", false);
                }
                if (rawId.length() > MAX_LABEL_LEN || (peeled[1] != null
                    && peeled[1].length() > MAX_LABEL_LEN)) {
                    stateLoss(sink, i, line, "a state id, name or description was shortened", false);
                }
                continue;
            }
            // Tokenize the chain into endpoints separated by top-level `-->`, peel each endpoint's
            // optional trailing `#hex`, and validate the id is non-empty (drop the WHOLE line
            // otherwise — never half-wire a chain, DESIGN §6).
            List<String> ids = new ArrayList<>();
            List<String> colors = new ArrayList<>();
            List<String> raw = new ArrayList<>();
            raw.add(edgesPart.substring(0, arrows.get(0)).strip());
            for (int k = 0; k < arrows.size(); k++) {
                int segStart = arrows.get(k) + 3;
                int segEnd = (k + 1 < arrows.size()) ? arrows.get(k + 1) : edgesPart.length();
                raw.add(edgesPart.substring(segStart, segEnd).strip());
            }
            boolean dropped = false;
            for (String ep : raw) {
                String[] pc = peelStateEndpoint(ep);
                if (!isStateEndpoint(pc[0])) {
                    dropped = true;
                    break;
                }
                ids.add(pc[0]);
                colors.add(pc[1]);
            }
            if (dropped) {
                stateLoss(sink, i, line, "a state transition has an invalid endpoint", false);
                continue;
            }
            // Wire one edge per hop. `[*]` resolves per ROLE: as a hop's SOURCE it is __start__, as its
            // TARGET it is __end__ (so the same token in `A --> [*] --> B` is END then START). A
            // pseudostate never takes a colour (its disc fill is fixed). The label rides the LAST hop.
            int lastHop = ids.size() - 2;
            boolean skippedHop = false;
            boolean ignoredColor = false;
            for (int k = 0; k < ids.size() - 1; k++) {
                boolean fromStar = ids.get(k).equals(STATE_TOKEN);
                boolean toStar = ids.get(k + 1).equals(STATE_TOKEN);
                String from = fromStar ? START_ID : cap(ids.get(k));
                String to = toStar ? END_ID : cap(ids.get(k + 1));
                registerState(nodeLabels, nodeShapes, nodeColors, from, null, fromStar ? null : colors.get(k));
                registerState(nodeLabels, nodeShapes, nodeColors, to, null, toStar ? null : colors.get(k + 1));
                if (colors.get(k) != null) {
                    ignoredColor |= fromStar || !colors.get(k).equals(nodeColors.get(from));
                }
                if (colors.get(k + 1) != null) {
                    ignoredColor |= toStar || !colors.get(k + 1).equals(nodeColors.get(to));
                }
                String hopLabel = (k == lastHop) ? tail : null;
                if (edges.size() < MAX_EDGES
                    && nodeLabels.containsKey(from) && nodeLabels.containsKey(to)) {
                    edges.add(new FlowEdge(from, to, hopLabel));
                } else {
                    skippedHop = true;
                }
            }
            if (skippedHop) {
                stateLoss(sink, i, line, "state node or transition limit exceeded", false);
            } else if ((peeled[1] != null && peeled[1].length() > MAX_LABEL_LEN)
                || ids.stream().anyMatch(id -> id.length() > MAX_LABEL_LEN)) {
                stateLoss(sink, i, line, "a state id or transition label was shortened", false);
            }
            if (ignoredColor) {
                stateLoss(sink, i, line, "a conflicting state or pseudostate colour was ignored", false);
            }
        }
        List<FlowNode> nodes = new ArrayList<>();
        for (Map.Entry<String, String> e : nodeLabels.entrySet()) {
            String id = e.getKey();
            nodes.add(new FlowNode(id, e.getValue(), nodeShapes.get(id), nodeColors.get(id),
                null, null, null, null, stateDescriptions.get(id)));
        }
        return new StateDiagram(new Flowchart(nodes, edges, "TD", textColor, nodeColor));
    }

    /// A quoted alias changes only the display label. Transitions still address the id.
    private static boolean declareStateAlias(String line, LinkedHashMap<String, String> labels,
            Map<String, String> shapes, Map<String, String> colors, BodySink sink, int lineIndex) {
        String[] declaration = splitKeyword(line);
        if (!declaration[0].equals(KW_STATE) || !declaration[1].startsWith("\"")) {
            return false;
        }
        Matcher alias = STATE_ALIAS.matcher(line);
        if (!alias.matches() || alias.group(1).isBlank() || !isStateEndpoint(alias.group(2))
            || alias.group(2).equals(STATE_TOKEN)
            || alias.group(2).equals(START_ID) || alias.group(2).equals(END_ID)) {
            stateLoss(sink, lineIndex, line, "malformed state alias", false);
            return true;
        }
        String rawId = alias.group(2);
        String rawLabel = alias.group(1);
        String id = cap(rawId);
        String label = cap(rawLabel);
        registerState(labels, shapes, colors, id, label, null);
        if (!labels.containsKey(id)) {
            stateLoss(sink, lineIndex, line, "state node limit exceeded", false);
        } else if (!label.equals(labels.get(id))) {
            stateLoss(sink, lineIndex, line, "conflicting display name for a state alias", false);
        } else if (rawId.length() > MAX_LABEL_LEN || rawLabel.length() > MAX_LABEL_LEN) {
            stateLoss(sink, lineIndex, line, "a state alias id or label was shortened", false);
        }
        return true;
    }

    private static void stateLoss(BodySink sink, int line, String text, String reason,
                                  boolean unsupported) {
        if (sink != null) {
            sink.drop(line, text, reason, unsupported);
        }
    }

    // Whitespace after `<` is allowed for, as in the flowchart guard.
    private static final Pattern TWO_HEADED_STATE_ARROW = Pattern.compile("<\\s*-->");

    /// The reason a state line holds an arrow other than `-->`, or null. Read past, `A ---> B` would
    /// become one state named after the whole line, and `A <--> B` and `A -->> B` would leave the rest
    /// of the arrow in a state name (`A <`, `> B`).
    ///
    /// QUOTED NAMES. `"a ---> b"` is a name the arrow scan leaves whole, so `--->` counts only outside
    /// quotes. The scan does not know quotes, though, and it cuts at a `-->` inside them, so an arrow
    /// it did find with one more `-` or `>` beside it, or a `<` before it, is refused there too.
    private static String unreadStateArrowReason(String text, List<Integer> arrows) {
        if (QUOTED_TEXT.matcher(text).replaceAll("\"\"").contains("--->")) {
            return REASON_OPERATOR_RESIDUE;
        }
        for (int at : arrows) {
            boolean dashBefore = at > 0 && text.charAt(at - 1) == '-';
            boolean headAfter = at + 3 < text.length() && text.charAt(at + 3) == '>';
            if (dashBefore || headAfter) {
                return REASON_OPERATOR_RESIDUE;
            }
        }
        return TWO_HEADED_STATE_ARROW.matcher(text).find() ? REASON_BIDIRECTIONAL : null;
    }

    private static boolean isStateEndpoint(String id) {
        return id.equals(STATE_TOKEN) || (!id.isEmpty() && !hasUnparsedGraphSyntax(id)
            && id.indexOf('[') < 0 && id.indexOf(']') < 0
            && id.indexOf('{') < 0 && id.indexOf('}') < 0);
    }

    /// Peels an OPTIONAL trailing `#hex` colour off a state endpoint token, returning
    /// `{idPart, colorOrNull}` (colour normalized to canonical `#rrggbb`). Mirrors the flowchart
    /// endpoint's trailing-colour rule for state lines (`Idle #22c55e`). A token with no
    /// whitespace-separated trailing hex is returned unchanged with a `null` colour.
    private static String[] peelStateEndpoint(String tok) {
        String hex = trailingHex(tok);
        if (hex != null) {
            int cut = tok.length() - hex.length();
            return new String[] {tok.substring(0, cut).strip(), SirentideContract.normalizeColor(hex)};
        }
        return new String[] {tok, null};
    }

    /// Registers a state (or pseudostate) in first-seen order, up to {@link #MAX_NODES}. The
    /// pseudostates `__start__`/`__end__` get shape `"start"`/`"end"` and an EMPTY label (a disc, no
    /// text); a normal state gets shape `"state"` and defaults its label to its id. A `displayName`
    /// (from a bare `S : name` decl) UPGRADES a state whose label is still the default id — the first
    /// display name wins, a later bare mention never overwrites it. A per-state `color` (from a
    /// trailing `#hex`) sets the box fill on first colour-bearing occurrence; pseudostates never carry
    /// a colour (the caller passes `null` for `[*]`).
    private static void registerState(LinkedHashMap<String, String> map, Map<String, String> shapes,
                                      Map<String, String> colors, String id, String displayName,
                                      String color) {
        String shape;
        String defaultLabel;
        if (id.equals(START_ID)) {
            shape = "start";
            defaultLabel = "";
        } else if (id.equals(END_ID)) {
            shape = "end";
            defaultLabel = "";
        } else {
            shape = "state";
            defaultLabel = id;
        }
        if (!map.containsKey(id)) {
            if (map.size() >= MAX_NODES) {
                return;   // drop past the node cap (never throw / allocate unboundedly)
            }
            map.put(id, displayName != null ? displayName : defaultLabel);
            shapes.put(id, shape);
        } else if (displayName != null && map.get(id).equals(defaultLabel)) {
            map.put(id, displayName);   // first display name upgrades the default id label
        }
        if (color != null && map.containsKey(id) && !colors.containsKey(id)) {
            colors.put(id, color);   // first colour-bearing occurrence wins the box fill
        }
    }

    /// Parses a quadrant chart — a 2×2 positioning matrix.
    /// ```
    /// quadrant
    ///   x-axis "Low Reach" --> "High Reach"
    ///   y-axis "Low Impact" --> "High Impact"
    ///   quadrant-1 "Major project"
    ///   quadrant-2 "Quick win"
    ///   quadrant-3 "Deprioritize"
    ///   quadrant-4 "Fill-in"
    ///   "Feature A" : [0.3, 0.6]
    ///   "Feature B" : [0.75, 0.8]
    /// ```
    /// DIRECTIVE rows: `x-axis`/`y-axis` carry the axis-END labels split on `-->` (the `Low` end
    /// LEFT of the arrow, the `High` end right; a lone value with no `-->` sets only the Low end).
    /// `quadrant-1`..`quadrant-4` carry a quadrant label — Mermaid numbering: Q1 top-right, Q2
    /// top-left, Q3 bottom-left, Q4 bottom-right. POINT rows are `"label" : [x, y]` with `x,y` in
    /// `[0,1]` (out-of-range CLAMPED into the unit square, never thrown). Every part is OPTIONAL —
    /// a bare `quadrant` still bakes a valid empty 2×2 grid. A malformed row is skipped (DESIGN §6:
    /// never fail the bake); the type ALWAYS round-trips to a QuadrantChart, never degrades to Empty.
    private static Diagram parseQuadrant(String[] lines, String textColor) {
        String[] xEnds = {null, null};    // {lo, hi}
        String[] yEnds = {null, null};    // {lo, hi}
        String[] quadrantLabels = new String[4];
        List<Point> points = new ArrayList<>();
        for (int i = 1; i < lines.length && points.size() < MAX_DATA_ROWS; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("x-axis")) {
                axisEnds(xEnds, line.substring("x-axis".length()));
            } else if (line.startsWith("y-axis")) {
                axisEnds(yEnds, line.substring("y-axis".length()));
            } else if (line.startsWith("quadrant-1")) {
                quadrantLabels[0] = quadrantLabel(line.substring("quadrant-1".length()));
            } else if (line.startsWith("quadrant-2")) {
                quadrantLabels[1] = quadrantLabel(line.substring("quadrant-2".length()));
            } else if (line.startsWith("quadrant-3")) {
                quadrantLabels[2] = quadrantLabel(line.substring("quadrant-3".length()));
            } else if (line.startsWith("quadrant-4")) {
                quadrantLabels[3] = quadrantLabel(line.substring("quadrant-4".length()));
            } else {
                // A point row `"label" : [x, y]`. No colon → not a point → skip (never fail the bake).
                int colon = line.indexOf(':');
                if (colon < 0) {
                    continue;
                }
                String label = cap(unquote(line.substring(0, colon).strip()));
                Point p = parsePoint(label, line.substring(colon + 1).strip());
                if (p != null) {
                    points.add(p);
                }
            }
        }
        return new QuadrantChart(xEnds[0], xEnds[1], yEnds[0], yEnds[1],
            quadrantLabels, points, textColor);
    }

    /// Parse a snake-graph continued fraction (plan sirentide-snake-graph-primitive). The body carries
    /// the partial quotients `[a0; a1, a2, …]` on a `cf:` line (a bare list line, with no `cf:` prefix,
    /// is also accepted); the value is split on commas, and the classic first-term semicolon (`1; 1, 2`)
    /// plus optional surrounding `[ ]` brackets are tolerated as separators/noise. Each token must parse
    /// to a POSITIVE integer — a non-positive or unparseable token is DROPPED (never fails the bake).
    /// The kept quotients are bounded: at most {@link #MAX_SNAKE_QUOTIENTS} of them, each CLAMPED to
    /// {@link #MAX_SNAKE_QUOTIENT}, and the running QUOTIENT SUM (which bounds the emitted tile count
    /// `sum − 1`) bounded by {@link #MAX_DATA_ROWS} — a quotient that would push the sum past that cap
    /// (and every one after it) is dropped. A bare `snake` (no quotients at all) round-trips to a
    /// {@link Snake} with an empty list, which bakes a valid empty canvas, never {@link Empty}.
    private static Diagram parseSnake(String[] lines, String textColor) {
        // Pass 1: collect the raw positive quotients, bounded by count + per-value clamp.
        List<Integer> raw = new ArrayList<>();
        for (int i = 1; i < lines.length && raw.size() < MAX_SNAKE_QUOTIENTS; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            String body = line.regionMatches(true, 0, "cf:", 0, 3) ? line.substring(3) : line;
            // Tolerate `[a0; a1, …]` — brackets are noise, the leading `;` is a separator like a comma.
            body = body.replace("[", " ").replace("]", " ").replace(";", ",");
            for (String tok : body.split(",")) {
                if (raw.size() >= MAX_SNAKE_QUOTIENTS) {
                    break;
                }
                Integer v = parsePositiveInt(tok.strip());
                if (v != null) {
                    raw.add(Math.min(v, MAX_SNAKE_QUOTIENT));
                }
            }
        }
        // Pass 2: keep quotients while the running quotient sum stays within MAX_DATA_ROWS (the sum
        // bounds the tile count sum − 1).
        List<Integer> quotients = new ArrayList<>();
        long quotientSum = 0;
        for (int a : raw) {
            if (quotientSum + a > MAX_DATA_ROWS) {
                break;   // this quotient (and every one after it) would overflow the sum cap → drop
            }
            quotients.add(a);
            quotientSum += a;
        }
        return new Snake(quotients, textColor);
    }

    /// Parse a strictly-POSITIVE integer token (a snake partial quotient), returning null on anything
    /// non-positive or unparseable (never throws). An out-of-int-range magnitude saturates to
    /// {@link Integer#MAX_VALUE} (the caller then clamps to {@link #MAX_SNAKE_QUOTIENT}).
    private static Integer parsePositiveInt(String t) {
        if (t.isEmpty()) {
            return null;
        }
        try {
            long v = Long.parseLong(t);
            if (v <= 0) {
                return null;
            }
            return v > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) v;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /// Parse a Dynkin diagram (plan 8e13b196). The body carries a single `type: <X><rank>` line — a
    /// case-insensitive family letter `A`–`G` glued to a rank (e.g. `type: B4`, `E8`, `G2`); the bare
    /// letter+digits form (no `type:` prefix, e.g. `B4`) is accepted too. The first well-formed type
    /// line wins; later lines and junk are ignored. A rank beyond {@link #MAX_DYNKIN_RANK}, an
    /// unparseable rank, or a non-letter family maps to an INVALID family sentinel (`?`) so the layout
    /// bakes the inert shell — the finite-TYPE rank-range check (A n≥1, B/C n≥2, D n≥4, E∈{6,7,8},
    /// F=4, G=2) then lives in {@link Dynkin#valid()}. Never throws (DESIGN §6).
    private static Diagram parseDynkin(String[] lines, String textColor) {
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            String body = line.regionMatches(true, 0, "type:", 0, 5)
                ? line.substring(5).strip() : line;
            if (body.isEmpty() || !Character.isLetter(body.charAt(0))) {
                continue;   // not a type line — skip, keep scanning
            }
            char family = Character.toUpperCase(body.charAt(0));
            String rankTok = body.substring(1).strip();
            Integer rank = parsePositiveInt(rankTok);
            if (rank == null) {
                // A letter with no valid rank (e.g. a stray word) → the UNIVERSAL inert shell (Empty),
                // not a titled empty-Dynkin canvas: a Dynkin type line is a single token, so a
                // malformed one degrades exactly like every other type's malformed input (review 368,
                // DESIGN §6). Returning an invalid Dynkin('?',0) instead baked a 48x48 titled shell.
                return new Empty();
            }
            if (rank > MAX_DYNKIN_RANK) {
                return new Empty();   // past the cap → universal inert shell (never OOM), review 368
            }
            // Unknown family (e.g. Z9) or an out-of-range finite-type rank (e.g. B1, D3, E9) is not a
            // real Dynkin diagram → degrade to the universal inert shell rather than a titled empty
            // canvas (review 368). This leaves NO parser path that emits an invalid Dynkin.
            Dynkin dynkin = new Dynkin(family, rank, textColor);
            return dynkin.valid() ? dynkin : new Empty();
        }
        // A bare `dynkin` with no type line → the universal inert shell (Empty), consistent with every
        // other empty/malformed degrade (review 368) — no invalid Dynkin sentinel is ever constructed.
        return new Empty();
    }

    /// Parse a finite root-system Coxeter-plane projection.
    /// ```
    /// rootsystem
    /// type: E8
    /// edges: minimal
    /// ```
    /// The type token is exactly one family letter glued to a positive rank; the finite-type validity
    /// comes from the shared {@link com.sirentide.ir.DynkinCartan} catalog, and the classical-family
    /// rendering cap from {@link RootSystem#MAX_RANK}. Parsing follows Sirentide's established
    /// permissive-block convention: the first syntactically and semantically valid {@code type:}
    /// value or bare type token wins; blank/malformed/unknown type candidates, unrecognized lines,
    /// and every later type candidate are ignored. This lets surrounding prose or a stale type line
    /// stay inert without changing a valid authored type. {@code edges} is different because it is a
    /// recognized closed directive: its {@code minimal|none} vocabulary defaults to {@code minimal},
    /// later valid directives override earlier ones, and ANY malformed {@code edges:} value rejects
    /// the whole block. If no valid type is found, the universal {@link Empty} shell is returned. No
    /// invalid RootSystem IR reaches layout.
    private static Diagram parseRootSystem(String[] lines, String textColor) {
        int[] type = null;
        RootSystem.Edges edges = RootSystem.Edges.MINIMAL;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            if (line.regionMatches(true, 0, "edges:", 0, 6)) {
                String value = line.substring(6).strip().toLowerCase(java.util.Locale.ROOT);
                edges = switch (value) {
                    case "none" -> RootSystem.Edges.NONE;
                    case "minimal" -> RootSystem.Edges.MINIMAL;
                    default -> null;
                };
                if (edges == null) {
                    return new Empty();
                }
                continue;
            }
            if (line.regionMatches(true, 0, "type:", 0, 5)) {
                if (type == null) {
                    type = parseRootSystemType(line.substring(5).strip());
                }
                continue;
            }
            // A colon names an unknown directive, not a bare type. Unknown directives and junk are
            // permissively inert; a later valid type may still establish the diagram.
            if (type == null && line.indexOf(':') < 0) {
                type = parseRootSystemType(line);
            }
        }
        if (type == null) {
            return new Empty();
        }
        return new RootSystem((char) type[0], type[1], edges, textColor);
    }

    /// Parse one root-system type candidate, returning {@code {family, rank}} only when it belongs to
    /// the bounded shared catalog. Invalid/huge candidates are inert so the caller can keep scanning.
    private static int[] parseRootSystemType(String typeToken) {
        if (typeToken == null || typeToken.length() < 2
                || !Character.isLetter(typeToken.charAt(0))) {
            return null;
        }
        for (int i = 1; i < typeToken.length(); i++) {
            if (!Character.isDigit(typeToken.charAt(i))) {
                return null;
            }
        }
        int rank;
        try {
            long parsed = Long.parseLong(typeToken.substring(1));
            if (parsed <= 0 || parsed > Integer.MAX_VALUE) {
                return null;
            }
            rank = (int) parsed;
        } catch (NumberFormatException e) {
            return null;
        }
        RootSystem probe = new RootSystem(typeToken.charAt(0), rank, RootSystem.Edges.NONE,
            "currentColor");
        return probe.valid() ? new int[] {probe.family(), probe.rank()} : null;
    }

    /// Parse a comparison / verdict matrix (plan sirentide-comparison-matrix-type). A `cols:` (alias
    /// `columns:`) line names the M column headers; every other `"label" : v1, v2, …` line is a row
    /// whose comma-separated tokens become verdict cells. Every row is padded/truncated to exactly M
    /// cells (M = the header count, or the widest row when there's no header) so the grid is always
    /// rectangular. A line with no colon (and not the `cols:` header) is skipped — never fails the bake.
    private static Diagram parseMatrix(String[] lines, String textColor) {
        List<String> columns = new ArrayList<>();
        List<Matrix.Row> rows = new ArrayList<>();
        for (int i = 1; i < lines.length && rows.size() < MAX_DATA_ROWS; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            if (line.regionMatches(true, 0, "cols:", 0, 5)
                || line.regionMatches(true, 0, "columns:", 0, 8)) {
                for (String tok : line.substring(line.indexOf(':') + 1).split(",")) {
                    if (columns.size() >= MAX_COLUMNS) {
                        break;   // robustness fe8c5bbc #4: drop columns past the cap, never OOM
                    }
                    String header = cap(unquote(tok.strip()));
                    if (!header.isEmpty()) {
                        columns.add(header);
                    }
                }
                continue;
            }
            // Split label : cells. A quoted label may itself contain a colon, so find the closing
            // quote first, then the separator colon after it.
            int sep;
            if (line.startsWith("\"")) {
                int close = line.indexOf('"', 1);
                sep = close < 0 ? -1 : line.indexOf(':', close + 1);
            } else {
                sep = line.indexOf(':');
            }
            if (sep < 0) {
                continue;   // not a row (no verdicts) → skip, never throw
            }
            String label = cap(unquote(line.substring(0, sep).strip()));
            List<Matrix.Cell> cells = new ArrayList<>();
            for (String tok : line.substring(sep + 1).split(",", -1)) {
                if (cells.size() >= MAX_COLUMNS) {
                    break;   // robustness fe8c5bbc #4: a 500k-cell row is bounded too, not just the header
                }
                cells.add(parseCell(tok));
            }
            rows.add(new Matrix.Row(label, cells));
        }
        int m = columns.isEmpty()
            ? rows.stream().mapToInt(r -> r.cells().size()).max().orElse(0)
            : columns.size();
        List<Matrix.Row> normalized = new ArrayList<>();
        for (Matrix.Row r : rows) {
            List<Matrix.Cell> cs = new ArrayList<>(r.cells());
            while (cs.size() < m) {
                cs.add(new Matrix.Cell("", Matrix.Verdict.NA));
            }
            normalized.add(new Matrix.Row(r.label(), cs.size() > m ? new ArrayList<>(cs.subList(0, m)) : cs));
        }
        return new Matrix(columns, normalized, textColor);
    }

    /// Parse one matrix cell. Two shapes: a bare verdict token (`pass`, `match`) where the token is
    /// BOTH the shown text and the colour; or `display text:verdict` where the part before the last
    /// colon is shown verbatim and the part after picks the fill (e.g. `HELD:pass` → the word "HELD"
    /// on a green cell). The `text:verdict` shape lets a descriptive matrix (11-operate-clone-replay's
    /// "HELD (principle)" / "hold + offer" cells) still carry the match/diverge colour. A blank cell is NA.
    private static Matrix.Cell parseCell(String token) {
        String tok = token.strip();
        int c = tok.lastIndexOf(':');
        if (c >= 0) {
            String text = tok.substring(0, c).strip();
            return new Matrix.Cell(cap(text), verdictOf(tok.substring(c + 1)));
        }
        return new Matrix.Cell(cap(tok), verdictOf(tok));
    }

    /// Map a cell token to the closed verdict vocabulary (the only values that reach the palette).
    /// Blank / `-` / `na` / anything unrecognized → NA (neutral), so an unknown token never introduces
    /// a colour and never throws.
    private static Matrix.Verdict verdictOf(String token) {
        String t = token.strip().toLowerCase(java.util.Locale.ROOT);
        return switch (t) {
            case "pass", "match", "yes", "ok", "y", "true", "✓", "✔" -> Matrix.Verdict.PASS;
            case "fail", "diverge", "no", "n", "false", "✗", "✘", "x" -> Matrix.Verdict.FAIL;
            case "partial", "part", "mixed", "~", "◑" -> Matrix.Verdict.PARTIAL;
            default -> Matrix.Verdict.NA;
        };
    }

    /// Parse a continuous-score heatmap (plan sirentide-heatmap-type) — matrix's grammar with two
    /// differences: a cell token is a 0..1 MAGNITUDE (decimal or `NN%`; `text:value` display
    /// override; blank/`-`/`na`/non-numeric → NA), and an optional `scale:` line names the ramp
    /// legend's low/high ends via the quadrant `-->` axis-end grammar. Rows are padded/truncated to
    /// exactly M cells so the grid is rectangular; a line with no colon is skipped — never fails
    /// the bake.
    ///
    /// Plan f4d69e44 adds the opt-in `palette:` / `ramp:` / `bins:` / `hide:` directives and the `!`
    /// outline suffix (grammar in {@link Heatmap}). Because `palette:` decides how EVERY cell token
    /// reads and may appear after the rows, cell tokens are kept raw until all lines are read and
    /// resolved once at the end; a source using none of the extensions resolves exactly as before.
    private static Diagram parseHeatmap(String[] lines, String textColor) {
        return parseHeatmap(lines, textColor, null);
    }

    /// The heatmap walk, optionally OBSERVED: a non-null `sink` collects every malformed extension
    /// input the walk falls back on (see {@link #heatmapIssues}). The sink only records; it never
    /// changes a decision, so the IR is identical with or without it, and a rendering parse passes
    /// null.
    private static Diagram parseHeatmap(String[] lines, String textColor, HeatSink sink) {
        List<String> columns = new ArrayList<>();
        List<String> rowLabels = new ArrayList<>();
        List<String> rowCells = new ArrayList<>();
        List<Integer> rowLines = new ArrayList<>();
        String[] scaleEnds = new String[2];
        List<Heatmap.Category> palette = new ArrayList<>();
        List<String> ramp = List.of();
        List<Double> thresholds = List.of();
        boolean hideRows = false;
        boolean hideCols = false;
        for (int i = 1; i < lines.length && rowLabels.size() < MAX_DATA_ROWS; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            if (line.regionMatches(true, 0, "cols:", 0, 5)
                || line.regionMatches(true, 0, "columns:", 0, 8)) {
                for (String tok : line.substring(line.indexOf(':') + 1).split(",")) {
                    if (columns.size() >= MAX_COLUMNS) {
                        break;   // same bound as matrix: drop columns past the cap, never OOM
                    }
                    String header = cap(unquote(tok.strip()));
                    if (!header.isEmpty()) {
                        columns.add(header);
                    }
                }
                continue;
            }
            if (line.regionMatches(true, 0, "scale:", 0, 6)) {
                axisEnds(scaleEnds, line.substring(line.indexOf(':') + 1));
                continue;
            }
            if (line.regionMatches(true, 0, "palette:", 0, 8)) {
                heatPalette(palette, line.substring(8), sink, i);
                continue;
            }
            if (line.regionMatches(true, 0, "ramp:", 0, 5)) {
                ramp = heatRamp(line.substring(5), sink, i);
                continue;
            }
            if (line.regionMatches(true, 0, "bins:", 0, 5)) {
                thresholds = heatBins(line.substring(5), sink, i);
                continue;
            }
            if (line.regionMatches(true, 0, "hide:", 0, 5)) {
                boolean anyTarget = false;
                for (String tok : line.substring(5).split(",")) {
                    String target = tok.strip();
                    if (target.isEmpty()) {
                        continue;   // a stray comma is not a target
                    }
                    anyTarget = true;
                    switch (target.toLowerCase(java.util.Locale.ROOT)) {
                        case "rows", "row", "labels" -> hideRows = true;
                        case "cols", "col", "columns", "header", "headers" -> hideCols = true;
                        case "both", "all" -> {
                            hideRows = true;
                            hideCols = true;
                        }
                        // An unknown hide target is ignored, never throws; the sink names it.
                        default -> issue(sink, i, "hide: " + quoted(target) + " is not rows, cols or both; ignored");
                    }
                }
                if (!anyTarget) {
                    issue(sink, i, "hide: no target given; ignored");
                }
                continue;
            }
            // Split label : cells. A quoted label may itself contain a colon, so find the closing
            // quote first, then the separator colon after it (matrix's exact rule).
            int sep;
            if (line.startsWith("\"")) {
                int close = line.indexOf('"', 1);
                sep = close < 0 ? -1 : line.indexOf(':', close + 1);
            } else {
                sep = line.indexOf(':');
            }
            if (sep < 0) {
                continue;   // not a row (no cells) → skip, never throw
            }
            rowLabels.add(cap(unquote(line.substring(0, sep).strip())));
            rowCells.add(line.substring(sep + 1));
            rowLines.add(i);
        }
        // The cell split waits for the palette too: a CATEGORICAL row honours quotes, so a quoted
        // `"A, B"` cell names the category `A, B` (the palette entry split honours them the same
        // way). A magnitude row keeps the plain comma split, byte-for-byte the pre-extension rule.
        List<Heatmap.Row> rows = new ArrayList<>();
        List<List<String>> rowTokens = new ArrayList<>();
        for (int r = 0; r < rowLabels.size(); r++) {
            List<String> toks = new ArrayList<>();
            List<String> split = palette.isEmpty()
                ? java.util.Arrays.asList(rowCells.get(r).split(",", -1))
                : splitOutsideQuotes(rowCells.get(r));
            for (String tok : split) {
                if (toks.size() >= MAX_COLUMNS) {
                    break;   // bound rows exactly like the header (matrix cap discipline)
                }
                toks.add(tok);
            }
            rowTokens.add(toks);
            List<Heatmap.Cell> cells = new ArrayList<>();
            for (String tok : toks) {
                cells.add(heatCell(tok, palette));
            }
            rows.add(new Heatmap.Row(rowLabels.get(r), cells));
        }
        int m = columns.isEmpty()
            ? rows.stream().mapToInt(r -> r.cells().size()).max().orElse(0)
            : columns.size();
        if (sink != null && !palette.isEmpty()) {
            // A categorical cell naming no category is drawn NA. Only cells that REACH the grid
            // (within the M columns) are named; a blank, `-` or `na` value is the legitimate NA
            // spelling and stays silent.
            for (int r = 0; r < rows.size(); r++) {
                List<Heatmap.Cell> cs = rows.get(r).cells();
                for (int j = 0; j < Math.min(m, cs.size()); j++) {
                    String value = heatValuePart(rowTokens.get(r).get(j)).strip();
                    if (cs.get(j).category() == null && !value.isEmpty() && !value.equals("-")
                            && !value.equalsIgnoreCase("na")) {
                        issue(sink, rowLines.get(r),
                            "cell " + quoted(value) + " is not a palette category; drawn neutral (NA)");
                    }
                }
            }
        }
        List<Heatmap.Row> normalized = new ArrayList<>();
        for (Heatmap.Row r : rows) {
            List<Heatmap.Cell> cs = new ArrayList<>(r.cells());
            while (cs.size() < m) {
                cs.add(new Heatmap.Cell("", 0, true));
            }
            normalized.add(new Heatmap.Row(r.label(), cs.size() > m ? new ArrayList<>(cs.subList(0, m)) : cs));
        }
        return new Heatmap(columns, normalized, textColor, scaleEnds[0], scaleEnds[1],
            palette, ramp, thresholds, hideRows, hideCols);
    }

    private static final int MAX_CATEGORIES = 64;
    private static final int MAX_RAMP_STOPS = 16;
    private static final int MAX_BINS = 64;

    /// How many over-cap tokens one capped-directive issue echoes before `...`.
    private static final int MAX_ISSUE_TOKENS = 4;

    /// How much of one rejected token an issue echoes (bounded like {@link #MAX_DROPPED_TEXT}, so a
    /// pathological token cannot become a huge diagnostic string).
    private static final int MAX_ISSUE_TOKEN_TEXT = 40;

    /// One malformed heatmap-extension input the parse FELL BACK on (plan f4d69e44 review): a bad
    /// `ramp:` stop, a rejected `bins:` token, an unknown `hide:` target, a bad `palette:` entry,
    /// or a categorical cell that names no category. `line` is the 1-based PHYSICAL source line
    /// (the same numbering as {@link DroppedStatement#line()}); `text` names the directive and the
    /// rejected token, e.g. `ramp: "red" is not a #hex colour; stop ignored`.
    public record HeatmapIssue(int line, String text) {}

    /// Every issue a heatmap source's parse fell back on: `total` counted, the first
    /// {@link #MAX_DROPS_REPORTED} listed in WALK order — directive and row lines top to bottom,
    /// then the categorical-cell issues (which can only be judged once the whole palette is read).
    public record HeatmapIssues(int total, List<HeatmapIssue> listed) {
        public HeatmapIssues {
            listed = List.copyOf(listed);
        }
    }

    /// The collector {@link #parseHeatmap} writes into on a diagnostics parse. Never allocated on a
    /// rendering parse (the sink is null there). CONTRACT FOR FUTURE EDITS: every fallback in the
    /// heatmap directive grammar that discards or substitutes author input must call {@link #issue}
    /// — a fallback the sink cannot see is a silent one, the defect this sink exists to close.
    private static final class HeatSink {
        private int total;
        private final List<HeatmapIssue> listed = new ArrayList<>();
    }

    /// Records one issue at 0-based body index `i` (converted to a physical line by
    /// {@link #heatmapIssues}). A null sink — the rendering parse — records nothing.
    private static void issue(HeatSink sink, int i, String text) {
        if (sink == null) {
            return;
        }
        sink.total++;
        if (sink.listed.size() < MAX_DROPS_REPORTED) {
            sink.listed.add(new HeatmapIssue(i, text));
        }
    }

    /// A rejected token, double-quoted and bounded, for an issue text.
    private static String quoted(String token) {
        String t = token.length() > MAX_ISSUE_TOKEN_TEXT
            ? token.substring(0, MAX_ISSUE_TOKEN_TEXT) + "..." : token;
        return "\"" + t + "\"";
    }

    /// The malformed extension inputs of a HEATMAP source (plan f4d69e44 review): every `ramp:`,
    /// `bins:`, `hide:` and `palette:` token the parse rejected or substituted, and every
    /// categorical cell that names no category. Returns null when `src` is not a heatmap, is blank,
    /// or is over the source cap. PURE and separate from {@link #parse}, like
    /// {@link #flowchartBodyCensus}: it re-runs the real heatmap walk with an observing sink, so it
    /// cannot disagree with the parse. A source using none of the extension directives yields an
    /// empty result (no fallback can fire), and so does every VALID use of them. Never throws.
    public static HeatmapIssues heatmapIssues(String src) {
        if (src == null || src.isBlank() || exceedsSourceCap(src)) {
            return null;
        }
        // The census envelope: no strip() before the split, so lines are PHYSICAL lines.
        String[] rawLines = src.split("\\R");
        int bodyStart = preambleEnd(rawLines);
        if (bodyStart >= rawLines.length) {
            return null;
        }
        String[] lines = bodyLines(rawLines, bodyStart);
        String[] header = lines[0].strip().split("\\s+");
        if (!"heatmap".equals(canonicalDiagramType(header[0]))) {
            return null;
        }
        HeatSink sink = new HeatSink();
        parseHeatmap(lines, null, sink);
        List<HeatmapIssue> listed = new ArrayList<>(sink.listed.size());
        for (HeatmapIssue h : sink.listed) {
            listed.add(new HeatmapIssue(bodyStart + h.line() + 1, h.text()));
        }
        return new HeatmapIssues(sink.total, listed);
    }

    /// Appends `palette:` entries (comma-separated, the split honouring double quotes so a quoted
    /// name may contain a comma). Each entry is `name [colour]`:
    /// - a QUOTED name (`"big win"`, `"A, B"`) is everything up to its closing quote; whatever
    ///   follows it is the colour slot;
    /// - an UNQUOTED entry with two or more whitespace tokens: the LAST token is ALWAYS the colour
    ///   slot and the rest is the name. So `C2 red` is category `C2` with the bad colour `red`
    ///   (never a category named "C2 red"), and an unquoted multi-word name WITHOUT a colour
    ///   (`big win`) reads as category `big` with the bad colour `win`. A multi-word name with no
    ///   colour must be quoted; one followed by a colour (`big win #ff0000`) needs no quotes;
    /// - a single unquoted token is a name with no colour, unless it starts with `#` (a colour
    ///   with no name: skipped).
    /// A colour is kept only if it passes the shared hex-only guard (canonicalized); a missing one
    /// is legitimate and silent, an invalid one is named by the sink. Either way null reaches the
    /// IR and the layout takes the default categorical colour at that index. Blank and duplicate
    /// names are skipped (the first entry for a name wins); capped at {@link #MAX_CATEGORIES}.
    private static void heatPalette(List<Heatmap.Category> out, String tail, HeatSink sink, int li) {
        boolean anyEntry = false;
        int overCap = 0;
        for (String raw : splitOutsideQuotes(tail)) {
            String entry = raw.strip();
            if (entry.isEmpty()) {
                continue;   // a stray comma is not an entry
            }
            anyEntry = true;
            String nameRaw;
            String colorTok;   // null: no colour given
            boolean quotedName = entry.startsWith("\"") && entry.indexOf('"', 1) > 0;
            if (quotedName) {
                int q = entry.indexOf('"', 1);
                nameRaw = entry.substring(0, q + 1);
                String rest = entry.substring(q + 1).strip();
                colorTok = rest.isEmpty() ? null : rest;
            } else {
                int ws = Math.max(entry.lastIndexOf(' '), entry.lastIndexOf('\t'));
                if (ws >= 0) {
                    nameRaw = entry.substring(0, ws).strip();
                    colorTok = entry.substring(ws + 1);
                } else if (entry.startsWith("#")) {
                    nameRaw = "";
                    colorTok = entry;
                } else {
                    nameRaw = entry;
                    colorTok = null;
                }
            }
            String name = cap(unquote(nameRaw));
            if (name.isEmpty()) {
                issue(sink, li, "palette: " + quoted(entry) + " has no category name; entry ignored");
                continue;
            }
            if (out.size() >= MAX_CATEGORIES) {
                overCap++;
                continue;
            }
            boolean dup = false;
            for (Heatmap.Category c : out) {
                dup |= c.name().equals(name);
            }
            if (dup) {
                issue(sink, li, "palette: duplicate category " + quoted(name) + "; the later entry is ignored");
                continue;
            }
            String color = null;
            if (colorTok != null) {
                if (SirentideContract.isHexColor(colorTok)) {
                    color = SirentideContract.normalizeColor(colorTok);
                } else {
                    issue(sink, li, "palette: " + quoted(colorTok) + " is not a #hex colour for category "
                        + quoted(name) + "; the default colour is used"
                        + (colorTok.startsWith("#") ? "" : " (quote a multi-word category name)"));
                }
            }
            out.add(new Heatmap.Category(name, color));
        }
        if (!anyEntry) {
            issue(sink, li, "palette: no category given; line ignored");
        }
        if (overCap > 0) {
            issue(sink, li, "palette: " + overCap + (overCap == 1 ? " category" : " categories")
                + " past the " + MAX_CATEGORIES + "-category cap dropped");
        }
    }

    /// The `ramp:` stops: hex-only, canonicalized, capped; fewer than two valid → empty (default
    /// ramp). Every invalid stop, every stop past the cap, and a too-short ramp is named by the sink.
    private static List<String> heatRamp(String tail, HeatSink sink, int li) {
        List<String> stops = new ArrayList<>();
        List<String> overCap = new ArrayList<>();
        for (String raw : tail.split(",")) {
            String t = raw.strip();
            if (t.isEmpty()) {
                continue;   // a stray comma is not a stop
            }
            if (!SirentideContract.isHexColor(t)) {
                issue(sink, li, "ramp: " + quoted(t) + " is not a #hex colour; stop ignored");
            } else if (stops.size() < MAX_RAMP_STOPS) {
                stops.add(SirentideContract.normalizeColor(t));
            } else {
                overCap.add(t);
            }
        }
        if (!overCap.isEmpty()) {
            StringBuilder named = new StringBuilder();
            for (int k = 0; k < Math.min(overCap.size(), MAX_ISSUE_TOKENS); k++) {
                named.append(k > 0 ? ", " : "").append(quoted(overCap.get(k)));
            }
            if (overCap.size() > MAX_ISSUE_TOKENS) {
                named.append(", ...");
            }
            issue(sink, li, "ramp: " + overCap.size() + (overCap.size() == 1 ? " stop" : " stops")
                + " past the " + MAX_RAMP_STOPS + "-stop cap dropped (" + named + ")");
        }
        if (stops.size() < 2) {
            issue(sink, li, "ramp: fewer than 2 valid stops; the default ramp is kept");
            return List.of();
        }
        return stops;
    }

    /// The `bins:` directive as sorted interior thresholds. One integer token N in 2..64 → N equal
    /// bins (thresholds k/N); otherwise each token is a magnitude (decimal / `NN%`, via
    /// {@link #heatValue}) kept only when strictly inside (0,1). Empty → no binning. Every rejected
    /// token is named by the sink; unsorted or repeated cut points are sorted and deduplicated
    /// SILENTLY, because that changes nothing the author wrote (the same bins either way).
    private static List<Double> heatBins(String tail, HeatSink sink, int li) {
        String[] toks = tail.split(",");
        String single = toks.length == 1 ? toks[0].strip() : null;
        if (single != null && single.isEmpty()) {
            issue(sink, li, "bins: no bin count or cut point given; no bins applied");
            return List.of();
        }
        String singleReject = single == null ? null : "bins: " + quoted(single)
            + " is neither a bin count in 2..64 nor a cut point strictly inside (0, 1); no bins applied";
        if (single != null && single.matches("[0-9]{1,3}")) {
            int n = Integer.parseInt(single);
            if (n < 2 || n > MAX_BINS) {
                issue(sink, li, singleReject);
                return List.of();
            }
            List<Double> eq = new ArrayList<>();
            for (int k = 1; k < n; k++) {
                eq.add((double) k / n);
            }
            return eq;
        }
        java.util.TreeSet<Double> cuts = new java.util.TreeSet<>();
        int overCap = 0;
        for (String t : toks) {
            String raw = t.strip();
            if (raw.isEmpty()) {
                continue;   // a stray comma is not a cut point
            }
            // heatValue clamps; a clamped end (0 or 1) is not an interior cut, so it drops out here.
            Double v = heatValue(raw);
            if (v != null && v > 0 && v < 1) {
                if (cuts.size() < MAX_BINS - 1) {
                    cuts.add(v);
                } else if (!cuts.contains(v)) {
                    overCap++;
                }
            } else {
                issue(sink, li, single != null ? singleReject
                    : "bins: " + quoted(raw) + " is not a cut point strictly inside (0, 1); cut point ignored");
            }
        }
        if (overCap > 0) {
            issue(sink, li, "bins: " + overCap + (overCap == 1 ? " cut point" : " cut points")
                + " past the " + (MAX_BINS - 1) + "-cut cap dropped");
        }
        return new ArrayList<>(cuts);
    }

    /// The value part of a heatmap cell token: the `!` outline suffix stripped, then whatever
    /// follows the LAST colon (or the whole token when there is none). Shared by {@link #heatCell}
    /// and the unmatched-category check so the two can never read a different value.
    private static String heatValuePart(String token) {
        String tok = token.strip();
        if (tok.endsWith("!")) {
            tok = tok.substring(0, tok.length() - 1).strip();
        }
        int c = tok.lastIndexOf(':');
        return c >= 0 ? tok.substring(c + 1) : tok;
    }

    /// Splits on commas OUTSIDE double quotes, keeping empty pieces (like `split(",", -1)`). An
    /// UNBALANCED quote falls back to the plain comma split, so a stray `"` can never swallow the
    /// rest of the line into one token.
    private static List<String> splitOutsideQuotes(String s) {
        List<String> out = new ArrayList<>();
        boolean inQuote = false;
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') {
                inQuote = !inQuote;
            } else if (c == ',' && !inQuote) {
                out.add(s.substring(start, i));
                start = i + 1;
            }
        }
        if (inQuote) {
            return java.util.Arrays.asList(s.split(",", -1));
        }
        out.add(s.substring(start));
        return out;
    }

    /// Parse one heatmap cell. Two shapes, mirroring matrix's: a bare magnitude token (`0.6`,
    /// `86%`) where the token is BOTH the shown text and the value source; or `display text:value`
    /// where the part before the LAST colon is shown verbatim on the value's fill (e.g.
    /// `warm:0.8`). A token whose value part doesn't parse is NA — neutral fill, never a colour,
    /// never throws. A trailing `!` (plan f4d69e44) is stripped first and marks the cell outlined.
    /// With a non-empty `palette` the value part is a CATEGORY name instead of a magnitude: a name
    /// in the palette is a coloured cell, anything else NA.
    private static Heatmap.Cell heatCell(String token, List<Heatmap.Category> palette) {
        String tok = token.strip();
        boolean outlined = tok.endsWith("!");
        if (outlined) {
            tok = tok.substring(0, tok.length() - 1).strip();
        }
        int c = tok.lastIndexOf(':');
        String text = cap(c >= 0 ? tok.substring(0, c).strip() : tok);
        String valuePart = heatValuePart(token);
        if (!palette.isEmpty()) {
            String name = cap(unquote(valuePart.strip()));
            for (Heatmap.Category cat : palette) {
                if (cat.name().equals(name)) {
                    return new Heatmap.Cell(text, 0, false, cat.name(), outlined);
                }
            }
            return new Heatmap.Cell(text, 0, true, null, outlined);
        }
        Double v = heatValue(valuePart);
        return v == null
            ? new Heatmap.Cell(text, 0, true, null, outlined)
            : new Heatmap.Cell(text, v, false, null, outlined);
    }

    /// A cell magnitude: a decimal (`0.6`, `.6`, `1`) or a percent (`86%` → 0.86), CLAMPED to
    /// [0,1]; null when blank / `-` / `na` / non-numeric / non-finite (→ NA, per §6 never-throw).
    /// Clamping (not refusing) keeps an out-of-range-but-honest `1.2` visible at the ramp's end
    /// rather than silently neutral.
    private static Double heatValue(String raw) {
        String t = raw.strip();
        if (t.isEmpty() || t.equals("-") || t.equalsIgnoreCase("na")) {
            return null;
        }
        boolean pct = t.endsWith("%");
        if (pct) {
            t = t.substring(0, t.length() - 1).strip();
        }
        double v;
        try {
            v = Double.parseDouble(t);
        } catch (NumberFormatException e) {
            return null;
        }
        if (!Double.isFinite(v)) {
            return null;
        }
        if (pct) {
            v /= 100.0;
        }
        return Math.max(0.0, Math.min(1.0, v));
    }

    /// Fills `{lo, hi}` from an axis-end directive's tail (`"Low" --> "High"`). The `-->` splits the
    /// two ends; with no arrow the whole tail is the LOW end and the high end stays null. Each end is
    /// unquoted, `cap()`'d, and a blank end becomes null (an absent end is simply not drawn).
    private static void axisEnds(String[] ends, String tail) {
        tail = tail.strip();
        int arrow = tail.indexOf("-->");
        if (arrow >= 0) {
            ends[0] = axisEnd(tail.substring(0, arrow));
            ends[1] = axisEnd(tail.substring(arrow + 3));
        } else {
            ends[0] = axisEnd(tail);
        }
    }

    /// One axis-end label: unquoted, `cap()`'d, blank → null.
    private static String axisEnd(String s) {
        String v = cap(unquote(s.strip()));
        return v.isEmpty() ? null : v;
    }

    /// A quadrant label from a `quadrant-N` directive tail: unquoted, `cap()`'d, blank → null.
    private static String quadrantLabel(String tail) {
        String v = cap(unquote(tail.strip()));
        return v.isEmpty() ? null : v;
    }

    /// Parses a point's `[x, y]` coordinate tail into a {@link Point}, or null when malformed (which
    /// the caller skips). Surrounding `[ ]` are optional; the two comma-split tokens parse as doubles
    /// and CLAMP into the unit square `[0,1]` (out-of-range never throws — the inert-shell invariant,
    /// DESIGN §6). A non-numeric or non-finite coordinate, or the wrong token count, drops the point.
    private static Point parsePoint(String label, String coords) {
        String c = coords.strip();
        if (c.startsWith("[")) {
            c = c.substring(1);
        }
        if (c.endsWith("]")) {
            c = c.substring(0, c.length() - 1);
        }
        String[] toks = c.split(",");
        if (toks.length != 2) {
            return null;   // a point needs exactly an x and a y
        }
        try {
            double x = Double.parseDouble(toks[0].strip());
            double y = Double.parseDouble(toks[1].strip());
            if (!Double.isFinite(x) || !Double.isFinite(y)) {
                return null;   // NaN/Infinity (incl. "1e400") never reaches layout
            }
            return new Point(label, clampUnit(x), clampUnit(y));
        } catch (NumberFormatException e) {
            return null;   // unparseable coordinate → drop the point (never fail the bake)
        }
    }

    /// Clamps a coordinate into the unit interval `[0,1]` (defensive against an out-of-range author
    /// value — it stays inside the plot square rather than escaping the canvas or throwing).
    private static double clampUnit(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }

    /// The leading keyword that opens a class BLOCK: `class <Name> { … members … }`.
    private static final String KW_CLASS = "class";

    /// Parses a mermaid-style UML class diagram — `class <Name> { members }` blocks plus typed
    /// relationships between classes.
    /// ```
    /// classDiagram
    ///   class Animal {
    ///     +String name
    ///     +eat() void
    ///   }
    ///   Animal <|-- Dog : inherits
    ///   Animal *-- Collar : composition
    /// ```
    /// A `class <Name> {` line OPENS a member block; every subsequent line until a lone `}` is a
    /// MEMBER (classified as a METHOD when it carries `(`, else an ATTRIBUTE — the `+`/`-`/`#`/`~`
    /// visibility marker stays part of the display text). A bare `class <Name>` (no brace) declares an
    /// empty class; `class <Name> {}` / `{ }` opens-and-closes an empty one. OUTSIDE a block a line is
    /// a RELATIONSHIP `LEFT OP RIGHT [: label]` where OP is one of the five UML operators
    /// ({@link #scanRelationOp}); each operand references a class, auto-vivified as an empty class when
    /// never declared (mermaid semantics — so `Animal *-- Collar` renders Collar without its own
    /// block). Classes register in FIRST-SEEN order (declared or referenced).
    ///
    /// Robustness (DESIGN §6, never throw): a line that is neither a class directive, a member (inside
    /// a block), nor a well-formed relationship is DROPPED. A relationship with an EMPTY endpoint drops.
    /// An UNCLOSED `{` at end-of-input CLOSES gracefully at EOF (the class keeps the members gathered so
    /// far) rather than throwing — degrade-not-throw. Caps: {@link #MAX_NODES} classes,
    /// {@link #MAX_EDGES} relationships; names/members `cap()`'d. Empty body → a ClassDiagram with no
    /// classes (round-trips, NOT degraded to Empty).
    private static Diagram parseClassDiagram(String[] lines, String textColor) {
        // DECLARED NAMES, collected in a PRE-PASS so the reference grammar can agree with the
        // declaration grammar (plan 24d6b22f; Fixpoint sirentide/851).
        //
        // The defect this closes is a DIVERGENCE, not a bad predicate. `class <Name>` accepts any
        // name, quotes included; a relation endpoint then peeled a trailing quoted token off it.
        // So `class Foo"Bar"` + `Foo"Bar" --> Baz` minted a phantom `Foo` and hung the members on
        // a different box. A shape gate NARROWS that (a name has to look like a cardinality to be
        // eaten) but cannot CLOSE it: `class Foo "123"` is still shape-valid and still diverged.
        // Only agreement between the two productions closes it — if a name was declared, an
        // endpoint spelling it exactly means THAT class, and nothing is peeled.
        //
        // A pre-pass, not incremental, because declaration order is the author's business: a
        // relation may legitimately precede the `class` block it references.
        java.util.Set<String> declaredNames = collectDeclaredClassNames(lines);
        // Insertion-ordered name → member accumulator: preserves first-seen class order (declared or
        // relationship-referenced). A relationship-referenced name auto-vivifies an empty accumulator.
        LinkedHashMap<String, ClassAcc> classes = new LinkedHashMap<>();
        List<ClassRelation> relations = new ArrayList<>();
        ClassAcc open = null;   // the currently-open `class { … }` block, or null when outside one
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            if (open != null) {
                // Inside a member block: a lone `}` closes it; anything else is a member line.
                if (line.equals("}")) {
                    open = null;
                    continue;
                }
                // A trailing `}` glued to the last member (`+bark() void }`) also closes the block.
                String member = line;
                if (member.endsWith("}")) {
                    member = member.substring(0, member.length() - 1).strip();
                    addMember(open, member);
                    open = null;
                    continue;
                }
                addMember(open, member);
                continue;
            }
            // Outside a block. A `class <Name> [{]` directive opens a block or declares a bare class.
            String[] kwRest = splitKeyword(line);
            if (kwRest[0].equals(KW_CLASS) && !kwRest[1].isEmpty()) {
                String rest = kwRest[1];
                int brace = rest.indexOf('{');
                if (brace < 0) {
                    // Bare `class Name` — an empty class declaration (no members).
                    registerClass(classes, cap(rest.strip()));
                    continue;
                }
                String name = cap(rest.substring(0, brace).strip());
                if (name.isEmpty()) {
                    continue;   // `class {` with no name → malformed, drop (never throw)
                }
                ClassAcc acc = registerClass(classes, name);
                // `class Name {}` / `{ }` on one line opens-and-closes an empty block; otherwise the
                // block stays open for the following member lines. Inline members after `{` on the
                // SAME line are not supported (mermaid puts members on their own lines) — ignored.
                String afterBrace = rest.substring(brace + 1).strip();
                open = afterBrace.startsWith("}") ? null : acc;
                continue;
            }
            // Otherwise a relationship line `LEFT OP RIGHT [: label]`. Peel the optional `: label` at
            // the first colon, then scan the pre-colon head for a UML relation operator.
            String[] peeled = peelLabel(line);
            String head = peeled[0];
            String label = peeled[1] == null ? null : cap(peeled[1]);
            RelationScan op = scanRelationOp(head);
            if (op == null) {
                continue;   // no operator (and not a class directive) → malformed, drop (never throw)
            }
            // Peel the optional UML multiplicity — a QUOTED token adjacent to the operator, as in
            // `User "1" --> "*" Order`. It must come off BEFORE the name is taken: absorbed into
            // the name it mints a phantom class (`User "1"`) that is a DIFFERENT box from the
            // declared `User`, so members land on one and edges on the other (plan 24d6b22f).
            Multiplicity leftEnd = peelTrailingMultiplicity(
                head.substring(0, op.pos()).strip(), declaredNames);
            Multiplicity rightEnd = peelLeadingMultiplicity(
                head.substring(op.pos() + op.len()).strip(), declaredNames);
            String left = cap(leftEnd.name());
            String right = cap(rightEnd.name());
            if (left.isEmpty() || right.isEmpty()) {
                continue;   // an empty endpoint → malformed relation, drop
            }
            // Auto-vivify both operands as classes (first-seen order) and record the relation.
            registerClass(classes, left);
            registerClass(classes, right);
            if (relations.size() < MAX_EDGES
                && classes.containsKey(left) && classes.containsKey(right)) {
                relations.add(new ClassRelation(left, right, op.kind(), label,
                    leftEnd.multiplicity(), rightEnd.multiplicity()));
            }
        }
        List<ClassBox> boxes = new ArrayList<>();
        for (Map.Entry<String, ClassAcc> e : classes.entrySet()) {
            boxes.add(new ClassBox(e.getKey(), e.getValue().attributes, e.getValue().methods));
        }
        return new ClassDiagram(boxes, relations, textColor);
    }

    /// Registers a class by name in first-seen order (up to {@link #MAX_NODES}), returning its member
    /// accumulator. An already-seen name returns the existing accumulator (a later `class {}` block
    /// adds to it); past the cap a brand-new class is dropped and a THROWAWAY accumulator is returned
    /// so the caller never NPEs (its members simply never reach the IR — never throw, never unbounded).
    private static ClassAcc registerClass(LinkedHashMap<String, ClassAcc> classes, String name) {
        ClassAcc acc = classes.get(name);
        if (acc != null) {
            return acc;
        }
        if (classes.size() >= MAX_NODES) {
            return new ClassAcc();   // over-cap: a detached accumulator (its members are dropped)
        }
        ClassAcc fresh = new ClassAcc();
        classes.put(name, fresh);
        return fresh;
    }

    /// Adds one member line to a class accumulator, classified as a METHOD (carries `(`) or an
    /// ATTRIBUTE (does not). The full display text — including any `+`/`-`/`#`/`~` visibility marker —
    /// is kept and `cap()`'d; a blank member is ignored. Member lists are bounded by
    /// {@link #MAX_DATA_ROWS} so a pathological block can't allocate unboundedly (never throw).
    private static void addMember(ClassAcc acc, String member) {
        String m = member.strip();
        if (m.isEmpty()) {
            return;
        }
        List<String> target = m.indexOf('(') >= 0 ? acc.methods : acc.attributes;
        if (target.size() < MAX_DATA_ROWS) {
            target.add(cap(m));
        }
    }

    /// A located class-relation operator: byte `pos` in the head, token `len`, and the resolved
    /// {@link RelationKind}.
    private record RelationScan(int pos, int len, RelationKind kind) {}

    /// Scans a relationship head for the FIRST (leftmost) UML relation operator, trying the LONGEST
    /// token at each offset so a longer form never mis-splits. The five operators:
    /// `<|--` (inheritance), `..>` (dependency), `-->` (association), `*--` (composition),
    /// `o--` (aggregation). The `o--` aggregation token only matches when its `o` is at the start or
    /// preceded by whitespace, so a class name ending in `o` glued to `--` (`Zoo--`) does NOT spoof an
    /// aggregation. Returns null when the head carries no operator (→ the caller drops the line).
    private static RelationScan scanRelationOp(String head) {
        int n = head.length();
        for (int i = 0; i < n; i++) {
            if (head.startsWith("<|--", i)) {
                return new RelationScan(i, 4, RelationKind.INHERITANCE);
            }
            if (head.startsWith("..>", i)) {
                return new RelationScan(i, 3, RelationKind.DEPENDENCY);
            }
            if (head.startsWith("-->", i)) {
                return new RelationScan(i, 3, RelationKind.ASSOCIATION);
            }
            if (head.startsWith("*--", i)) {
                return new RelationScan(i, 3, RelationKind.COMPOSITION);
            }
            if (head.startsWith("o--", i) && (i == 0 || Character.isWhitespace(head.charAt(i - 1)))) {
                return new RelationScan(i, 3, RelationKind.AGGREGATION);
            }
        }
        return null;
    }

    /// A mutable member accumulator on the parse map: attributes + methods grow as member lines
    /// arrive inside a `class { … }` block; frozen into a {@link ClassBox} at end-of-parse.
    /// Parse-internal, never surfaced in the IR.
    private static final class ClassAcc {
        final List<String> attributes = new ArrayList<>();
        final List<String> methods = new ArrayList<>();
    }

    /// The reserved key markers on an ER attribute row (`PK` primary / `FK` foreign / `UK` unique).
    /// Matched case-insensitively; any other trailing token is not a key (ignored).
    private static String erKeyMarker(String tok) {
        String u = tok.toUpperCase(java.util.Locale.ROOT);
        return (u.equals("PK") || u.equals("FK") || u.equals("UK")) ? u : null;
    }

    /// Parses a mermaid-style entity-relationship diagram — entity TABLES + crow-foot relationships.
    /// ```
    /// erDiagram
    ///   CUSTOMER ||--o{ ORDER : places
    ///   ORDER ||--|{ LINE-ITEM : contains
    ///   CUSTOMER {
    ///     string name PK
    ///     string email
    ///   }
    /// ```
    /// An `ENTITY {` line OPENS an attribute block (mirrors the class-diagram `class X { }` block);
    /// every line until a lone `}` is an attribute row `type name [PK|FK|UK]` (whitespace-split: the
    /// first token is the type, the second the name, and any later `PK`/`FK`/`UK` token the key — a
    /// single-token row has an EMPTY type and the token as its name). A bare `ENTITY` (no brace) — or
    /// an entity named only in a relationship — is an attribute-less name box.
    ///
    /// OUTSIDE a block a line is a RELATIONSHIP `LEFT <leftCard>OP<rightCard> RIGHT [: label]` where
    /// OP is `--` (identifying, solid) or `..` (non-identifying, dashed) and each two-char cardinality
    /// is one of the crow-foot tokens ({@link #scanErOperator}). Each operand references an entity,
    /// auto-vivified as an attribute-less entity when never given a block (mermaid semantics — so a
    /// relationship to an unblocked `ADDRESS` still renders it). Entities register in FIRST-SEEN order
    /// (declared or referenced).
    ///
    /// Robustness (DESIGN §6, never throw): a line that is neither an entity directive, an attribute
    /// (inside a block), nor a well-formed relationship is DROPPED. A relationship with an empty
    /// endpoint or an unrecognized cardinality drops. An UNCLOSED `{` at end-of-input CLOSES gracefully
    /// at EOF (the entity keeps the rows gathered so far) rather than throwing. Caps: {@link #MAX_NODES}
    /// entities, {@link #MAX_EDGES} relationships, {@link #MAX_DATA_ROWS} rows per entity; names/rows
    /// `cap()`'d. Empty body → an ErDiagram with no entities (round-trips, NOT degraded to Empty).
    private static Diagram parseErDiagram(String[] lines, String textColor) {
        // Insertion-ordered name → attribute accumulator: preserves first-seen entity order (declared
        // or relationship-referenced). A relationship-referenced name auto-vivifies an empty one.
        LinkedHashMap<String, List<ErAttribute>> entities = new LinkedHashMap<>();
        List<ErRelation> relations = new ArrayList<>();
        List<ErAttribute> open = null;   // the currently-open `ENTITY { … }` block, or null when outside
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            if (open != null) {
                // Inside an attribute block: a lone `}` closes it; anything else is an attribute row.
                if (line.equals("}")) {
                    open = null;
                    continue;
                }
                // A trailing `}` glued to the last row (`int age }`) also closes the block.
                String row = line;
                boolean closes = false;
                if (row.endsWith("}")) {
                    row = row.substring(0, row.length() - 1).strip();
                    closes = true;
                }
                addErAttribute(open, row);
                if (closes) {
                    open = null;
                }
                continue;
            }
            // Outside a block. Try a relationship first (its operator is unambiguous); otherwise the
            // line is an entity directive (`ENTITY` or `ENTITY {`).
            String[] peeled = peelLabel(line);
            String head = peeled[0];
            String label = peeled[1] == null ? null : cap(peeled[1]);
            ErOpScan op = scanErOperator(head);
            if (op != null) {
                String left = cap(head.substring(0, op.pos()).strip());
                String right = cap(head.substring(op.pos() + op.len()).strip());
                if (left.isEmpty() || right.isEmpty()) {
                    continue;   // an empty endpoint → malformed relation, drop (never throw)
                }
                registerEntity(entities, left);
                registerEntity(entities, right);
                if (relations.size() < MAX_EDGES
                    && entities.containsKey(left) && entities.containsKey(right)) {
                    relations.add(new ErRelation(left, right, op.leftCard(), op.rightCard(),
                        op.identifying(), label));
                }
                continue;
            }
            // Not a relationship → an entity directive: `ENTITY {` opens a block, a bare `ENTITY`
            // declares a name box. In BOTH forms the entity name must be a SINGLE whitespace-free token
            // (a valid identifier). This drops the malformed-relation residue whose stray `{` (a
            // cardinality char like `o{`, e.g. `X |bad--o{ Y`) would otherwise spoof a block-open — the
            // pre-brace `X |bad--o` has spaces, so it is not a name. A quoted multi-word entity name is
            // not supported in v1 (RESIDUAL). No colon-peel here: a bare entity carries no label.
            int brace = line.indexOf('{');
            if (brace < 0) {
                // Bare `ENTITY` — an attribute-less entity, only when the whole line is one clean token.
                String name = cap(line.strip());
                if (isSingleToken(name)) {
                    registerEntity(entities, name);
                }
                continue;   // multi-token / empty → garbage line, drop (never throw)
            }
            String name = cap(line.substring(0, brace).strip());
            if (!isSingleToken(name)) {
                continue;   // no clean name before `{` → malformed, drop (and do NOT open a block)
            }
            List<ErAttribute> acc = registerEntity(entities, name);
            // `ENTITY {}` / `{ }` on one line opens-and-closes empty; otherwise the block stays open
            // for the following rows. Inline rows after `{` on the SAME line are not supported (ignored).
            String afterBrace = line.substring(brace + 1).strip();
            open = afterBrace.startsWith("}") ? null : acc;
        }
        List<ErEntity> table = new ArrayList<>();
        for (Map.Entry<String, List<ErAttribute>> e : entities.entrySet()) {
            table.add(new ErEntity(e.getKey(), e.getValue()));
        }
        return new ErDiagram(table, relations, textColor);
    }

    /// Registers an ER entity by name in first-seen order (up to {@link #MAX_NODES}), returning its
    /// attribute accumulator. An already-seen name returns the existing list (a later `{}` block adds
    /// to it); past the cap a brand-new entity is dropped and a THROWAWAY list is returned so the
    /// caller never NPEs (its rows simply never reach the IR — never throw, never unbounded).
    private static List<ErAttribute> registerEntity(LinkedHashMap<String, List<ErAttribute>> entities,
                                                    String name) {
        List<ErAttribute> acc = entities.get(name);
        if (acc != null) {
            return acc;
        }
        if (entities.size() >= MAX_NODES) {
            return new ArrayList<>();   // over-cap: a detached list (its rows are dropped)
        }
        List<ErAttribute> fresh = new ArrayList<>();
        entities.put(name, fresh);
        return fresh;
    }

    /// Adds one attribute row `type name [PK|FK|UK]` to an entity accumulator. Whitespace-split: the
    /// first token is the type, the second the name; a single-token row has an EMPTY type and the token
    /// as its name (a bare `id` still renders). The FIRST later `PK`/`FK`/`UK` token (any case) becomes
    /// the key. A blank row is ignored. Rows are bounded by {@link #MAX_DATA_ROWS} so a pathological
    /// block can't allocate unboundedly (never throw). Type/name/key are `cap()`'d.
    private static void addErAttribute(List<ErAttribute> acc, String row) {
        String r = row.strip();
        if (r.isEmpty() || acc.size() >= MAX_DATA_ROWS) {
            return;
        }
        String[] toks = r.split("\\s+");
        String type;
        String name;
        int keyFrom;
        if (toks.length == 1) {
            type = "";
            name = toks[0];
            keyFrom = 1;
        } else {
            type = toks[0];
            name = toks[1];
            keyFrom = 2;
        }
        String key = null;
        for (int i = keyFrom; i < toks.length; i++) {
            String k = erKeyMarker(toks[i]);
            if (k != null) {
                key = k;
                break;   // first key marker wins
            }
        }
        acc.add(new ErAttribute(cap(type), cap(name), key));
    }

    /// True iff `s` is a single non-empty token with no interior whitespace — the shape a bare/blocked
    /// ER entity name must take (a `LINE-ITEM` passes; a `X |bad--o` with spaces does not). Guards the
    /// entity-directive path from adopting malformed-relation residue as a spurious entity.
    private static boolean isSingleToken(String s) {
        if (s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /// A located ER relationship operator: byte `pos` in the head (where the LEFT cardinality begins),
    /// token `len` (leftCard + `--`/`..` + rightCard, always 6), the two resolved cardinalities, and
    /// whether the operator is identifying (solid `--`) vs non-identifying (dashed `..`).
    private record ErOpScan(int pos, int len, ErCardinality leftCard, ErCardinality rightCard,
                            boolean identifying) {}

    /// Scans a relationship head for the FIRST (leftmost) crow-foot operator: a two-char LEFT
    /// cardinality, then `--` (identifying) or `..` (non-identifying), then a two-char RIGHT
    /// cardinality — e.g. `||--o{`, `}o..o|`. The two-char cardinalities are validated against the
    /// crow-foot token tables ({@link #leftCardinality}/{@link #rightCardinality}); a `--`/`..` whose
    /// flanking chars are not valid cardinalities is NOT an operator (so a hyphen inside an entity name
    /// like `LINE-ITEM` never spoofs one — its `-` is single, and `LINE--ITEM` would need cardinality
    /// chars around it). Returns null when the head carries no well-formed operator (→ the caller treats
    /// the line as an entity directive, then drops it if that fails too — never throws).
    private static ErOpScan scanErOperator(String head) {
        int n = head.length();
        for (int i = 2; i + 4 <= n; i++) {
            boolean solid = head.charAt(i) == '-' && head.charAt(i + 1) == '-';
            boolean dashed = head.charAt(i) == '.' && head.charAt(i + 1) == '.';
            if (!solid && !dashed) {
                continue;
            }
            ErCardinality left = leftCardinality(head.substring(i - 2, i));
            ErCardinality right = rightCardinality(head.substring(i + 2, i + 4));
            if (left != null && right != null) {
                return new ErOpScan(i - 2, 6, left, right, solid);
            }
        }
        return null;
    }

    /// The LEFT-end crow-foot cardinality token (the entity is to the LEFT, so the outer symbol is the
    /// SECOND char): `|o`→zero-or-one, `||`→exactly-one, `}o`→zero-or-many, `}|`→one-or-many. Any other
    /// two-char string is not a cardinality (returns null).
    private static ErCardinality leftCardinality(String tok) {
        return switch (tok) {
            case "|o" -> ErCardinality.ZERO_OR_ONE;
            case "||" -> ErCardinality.EXACTLY_ONE;
            case "}o" -> ErCardinality.ZERO_OR_MANY;
            case "}|" -> ErCardinality.ONE_OR_MANY;
            default -> null;
        };
    }

    /// The RIGHT-end crow-foot cardinality token (the entity is to the RIGHT, so the tokens mirror the
    /// left ones): `o|`→zero-or-one, `||`→exactly-one, `o{`→zero-or-many, `|{`→one-or-many. Any other
    /// two-char string is not a cardinality (returns null).
    private static ErCardinality rightCardinality(String tok) {
        return switch (tok) {
            case "o|" -> ErCardinality.ZERO_OR_ONE;
            case "||" -> ErCardinality.EXACTLY_ONE;
            case "o{" -> ErCardinality.ZERO_OR_MANY;
            case "|{" -> ErCardinality.ONE_OR_MANY;
            default -> null;
        };
    }

    /// Parses the shared `"label" : value` rows (used by both pie and xychart). A malformed row
    /// is skipped rather than failing the whole diagram (docs/DESIGN.md §6: never fail the bake).
    private static List<Slice> parseData(String[] lines, boolean dateAware) {
        List<Slice> data = new ArrayList<>();
        for (int i = 1; i < lines.length && data.size() < MAX_DATA_ROWS; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            int colon = line.lastIndexOf(':');
            if (colon < 0) {
                continue;
            }
            String label = cap(unquote(line.substring(0, colon).strip()));
            // A data value is a SINGLE token, optionally followed by a trailing colour token:
            // `"Reviews" : 40 #4e79a7` → value=`40`, colour=`#4e79a7`. Split off the first token as
            // the value; if a trailing token follows AND matches the COLOR grammar it becomes the
            // per-item fill (normalized to canonical `#rrggbb`). A trailing token that is NOT a colour
            // (a typo) is simply IGNORED — the value still parses → palette fallback, never fails bake.
            String[] tok = line.substring(colon + 1).strip().split("\\s+", 2);
            String valueTok = tok[0];
            String color = null;
            if (tok.length == 2) {
                String tail = tok[1].strip();
                if (SirentideContract.isHexColor(tail)) {   // per-item fill is hex-only (H1): currentColor/none fall through to palette
                    color = SirentideContract.normalizeColor(tail);
                }
            }
            try {
                // Date-aware rows (timeline) map ISO dates to epoch-day for proportional placement;
                // a bare year / plain number parses as its numeric value either way.
                double value = dateAware
                    ? AxisScale.parseDomainValue(valueTok)
                    : Double.parseDouble(valueTok);
                // Non-finite (NaN / Infinity, incl. "1e400" == Infinity which throws NO exception)
                // must not reach layout/emit — skip the row (never fail the bake).
                if (!Double.isFinite(value)) {
                    continue;
                }
                // An ISO-date token became an opaque epoch-day for placement; remember the original
                // so the timeline shows `2020-01-15`, not the epoch number `18276` (A2). A bare
                // year / plain number keeps a null valueLabel and formats numerically as before.
                String valueLabel = (dateAware && AxisScale.isDateToken(valueTok)) ? valueTok : null;
                data.add(new Slice(label, value, color, valueLabel));
            } catch (NumberFormatException e) {
                // Skip a malformed row.
            }
        }
        return data;
    }

    /// Peels an OPTIONAL trailing colour token off a stripped data value (the text after the `:`).
    /// Returns `{valuePart, colorOrNull}`: if the LAST whitespace-separated token matches the
    /// SirentideContract COLOR grammar it is removed and returned (normalized to canonical `#rrggbb`,
    /// so a 3-digit `#333` becomes `#333333` on the IR); the leading value part is returned stripped.
    /// If there is no trailing colour token (or the input is a single token), the value is returned
    /// unchanged with a `null` colour — an invalid/unparseable trailing token is NEVER treated as a
    /// colour (it stays on the value, whose numeric parse then rejects it → palette fallback, no throw).
    private static String[] peelColor(String tok) {
        int start = tok.length();
        while (start > 0 && !Character.isWhitespace(tok.charAt(start - 1))) {
            start--;
        }
        // start > 0 means there is at least one whitespace char before the final token.
        if (start > 0) {
            String tail = tok.substring(start);
            if (SirentideContract.isHexColor(tail)) {   // per-item fill is hex-only (H1): currentColor/none fall through to palette
                return new String[] {tok.substring(0, start).strip(), SirentideContract.normalizeColor(tail)};
            }
        }
        return new String[] {tok, null};
    }

    /// The reserved leading journey keywords: `title <text>` sets the (single) diagram title, `section
    /// <name>` opens a new task group. Any other leading token is a TASK row (`<name>: <score>: <actor>…`).
    private static final String KW_TITLE = "title";
    private static final String KW_SECTION = "section";

    /// Parses a mermaid-style `journey` — a user-journey satisfaction map.
    /// ```
    /// journey
    ///   title My working day
    ///   section Go to work
    ///     Make tea: 5: Me
    ///     Commute: 3: Me, Cat
    ///   section Do work
    ///     Code: 5: Me
    ///     Meetings: 2: Me, Boss
    /// ```
    /// An optional `title` line names the diagram; a `section <name>` line opens a group; every other
    /// non-blank line is a task `<name>: <score 1-5>: <actor>[, <actor2>…]`. Robustness (DESIGN §6,
    /// never fails the bake): a task with NO numeric score is DROPPED; a task appearing BEFORE any
    /// `section` is DROPPED (it has no group to join); an out-of-range score is CLAMPED into 1..5 (in
    /// {@link JourneyTask}); the actor list is optional (a scoreless-but-actorless task keeps an empty
    /// actor list). A bare `journey` body (no sections/tasks) round-trips as a Journey (never Empty).
    private static Diagram parseJourney(String[] lines, String textColor) {
        String title = null;
        List<JourneySection> sections = new ArrayList<>();
        String sectionName = null;
        List<JourneyTask> current = null;   // null until the first `section` opens one
        int taskCount = 0;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            String[] kw = splitKeyword(line);
            if (kw[0].equals(KW_TITLE)) {
                String t = cap(kw[1].strip());
                title = t.isEmpty() ? null : t;
                continue;
            }
            if (kw[0].equals(KW_SECTION)) {
                if (current != null) {
                    sections.add(new JourneySection(sectionName, current));
                }
                sectionName = cap(kw[1].strip());
                current = new ArrayList<>();
                continue;
            }
            // A task row (`<name>: <score>: <actor>…`). Dropped if malformed OR outside any section.
            JourneyTask task = parseJourneyTask(line);
            if (task == null || current == null || taskCount >= MAX_DATA_ROWS) {
                continue;
            }
            current.add(task);
            taskCount++;
        }
        if (current != null) {
            sections.add(new JourneySection(sectionName, current));
        }
        return new Journey(title, sections, textColor);
    }

    /// Parses a mindmap: an INDENTATION-defined hierarchy tree.
    /// ```
    /// mindmap
    ///   root Root idea
    ///     Origins
    ///       Long history
    ///     Tools
    ///       Mermaid
    /// ```
    /// The FIRST non-blank body line is the ROOT (its indent is the baseline); each later line's
    /// LEADING-SPACE depth ({@link #leadingIndent}, a tab = {@link #MINDMAP_TAB_WIDTH} columns) folds
    /// it under the nearest OPEN ancestor with a STRICTLY-SMALLER indent — a deeper line is that
    /// ancestor's child, a line at the same-or-shallower indent pops back to it. A node's text is the
    /// stripped line; the root strips an OPTIONAL leading `root ` keyword (mermaid convention) so
    /// `root Root idea` reads "Root idea" (a bare `root` yields an empty-text root, still a node).
    ///
    /// Malformed → inert, never throws (DESIGN §6): a line indented at-or-shallower than the root
    /// attaches to the ROOT (the stack never pops below it — mermaid allows one root, so extra
    /// top-level lines become root children); inconsistent indentation SNAPS to the nearest shallower
    /// open ancestor (no exact-multiple requirement); a bare `mindmap` body (no non-blank line) →
    /// a `null`-root Mindmap (an empty tree, round-trips as a mindmap). Caps (never OOM):
    /// {@link #MAX_DATA_ROWS} total nodes, {@link #MAX_MINDMAP_DEPTH} depth (a deeper node is dropped,
    /// its subtree re-parenting to the last valid ancestor); text `cap()`'d.
    private static Diagram parseMindmap(String[] lines, String textColor) {
        MindmapBuilder root = null;
        // The stack of OPEN ancestors (innermost on top). The root stays at the bottom and is never
        // popped, so a line at ≤ the root indent lands on it. `push`/`pop`/`peek` is a LIFO stack.
        Deque<MindmapBuilder> stack = new ArrayDeque<>();
        int nodeCount = 0;
        for (int i = 1; i < lines.length; i++) {
            String rawLine = lines[i];   // RAW — indentation is measured before stripping
            String text = rawLine.strip();
            if (text.isEmpty()) {
                continue;
            }
            if (nodeCount >= MAX_DATA_ROWS) {
                break;   // node cap — stop folding (never allocate unboundedly / never throw)
            }
            int indent = leadingIndent(rawLine);
            if (root == null) {
                // The first non-blank body line is the root; strip an optional leading `root` keyword.
                root = new MindmapBuilder(cap(stripRootKeyword(text)), indent, 0);
                stack.push(root);
                nodeCount++;
                continue;
            }
            // Pop every open ancestor whose indent is ≥ this line's — the survivor (never below the
            // root) is the nearest STRICTLY-shallower open node, i.e. this line's parent.
            while (stack.size() > 1 && stack.peek().indent >= indent) {
                stack.pop();
            }
            MindmapBuilder parent = stack.peek();
            if (parent.depth + 1 > MAX_MINDMAP_DEPTH) {
                continue;   // over-deep → drop (its subtree re-parents to the last valid ancestor)
            }
            MindmapBuilder node = new MindmapBuilder(cap(text), indent, parent.depth + 1);
            parent.children.add(node);
            stack.push(node);
            nodeCount++;
        }
        return new Mindmap(root == null ? null : root.freeze(), textColor);
    }

    /// Parses a mermaid-style `sankey-beta` — CSV-ish `source,target,value` rows into a
    /// {@link Sankey}. Each body line is split on COMMAS into exactly three fields; each is stripped.
    /// ```
    /// sankey
    ///   Coal,Electricity,25
    ///   Gas,Electricity,15
    ///   Electricity,Homes,20
    /// ```
    /// A row is DROPPED WHOLE (loud-not-silent, never throws — DESIGN §6) when it is malformed: not
    /// exactly three comma-fields, an empty source or target, a non-numeric / non-finite / non-positive
    /// value (zero or negative — a band needs a positive width), or a SELF-flow (`A,A` — a node flowing
    /// to itself has no column separation to draw a band across, so it is dropped, documented). Fields
    /// are `cap()`'d. Flows past {@link #MAX_DATA_ROWS} are dropped (bounds the band + node count). An
    /// empty body (no valid rows) → a Sankey with no flows — still a sankey (round-trips), laid out to a
    /// minimal inert canvas, NOT degraded to Empty.
    private static Diagram parseSankey(String[] lines, String textColor) {
        List<SankeyFlow> flows = new ArrayList<>();
        for (int i = 1; i < lines.length && flows.size() < MAX_DATA_ROWS; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            // Split into at most 4 so a 4th comma-field is detected as malformed (not silently joined).
            String[] parts = line.split(",", -1);
            if (parts.length != 3) {
                continue;   // not exactly source,target,value → malformed, drop
            }
            String source = cap(parts[0].strip());
            String target = cap(parts[1].strip());
            String valueTok = parts[2].strip();
            if (source.isEmpty() || target.isEmpty()) {
                continue;   // a missing endpoint → malformed, drop
            }
            if (source.equals(target)) {
                continue;   // a self-flow (A,A) → dropped (no column separation to draw a band); documented
            }
            double value;
            try {
                value = Double.parseDouble(valueTok);
            } catch (NumberFormatException e) {
                continue;   // non-numeric value → malformed, drop (never fail the bake)
            }
            // Non-finite (NaN / Infinity, incl. "1e400" == Infinity which throws NO exception) or a
            // non-positive value (zero/negative — a band must have a positive width) → drop the row.
            if (!Double.isFinite(value) || value <= 0) {
                continue;
            }
            flows.add(new SankeyFlow(source, target, value));
        }
        return new Sankey(flows, textColor);
    }

    /// The leading-INDENT column count of a raw line: a space is 1 column, a tab is
    /// {@link #MINDMAP_TAB_WIDTH} columns; the scan stops at the first non-whitespace char. Fixed,
    /// deterministic — mixing tabs + spaces yields a stable depth (never throws).
    private static int leadingIndent(String line) {
        int col = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == ' ') {
                col++;
            } else if (c == '\t') {
                col += MINDMAP_TAB_WIDTH;
            } else {
                break;
            }
        }
        return col;
    }

    /// Strips an OPTIONAL leading `root` keyword from the ROOT line's text (mermaid convention): a
    /// bare `root` → "" (an empty-text root), `root Root idea` → "Root idea"; any other first token
    /// leaves the whole text as the root label. Only ever applied to the first node.
    private static String stripRootKeyword(String text) {
        if (text.equals("root")) {
            return "";
        }
        if (text.startsWith("root ") || text.startsWith("root\t")) {
            return text.substring("root".length()).strip();
        }
        return text;
    }

    /// A mutable mindmap-tree accumulator on the parse stack: text/indent/depth fixed at creation,
    /// `children` grow as deeper lines fold under it; `freeze` snapshots it (recursively) to an
    /// immutable {@link MindmapNode}. Parse-internal, never surfaced in the IR. The recursion is
    /// bounded by {@link #MAX_MINDMAP_DEPTH} (the parser drops deeper nodes), so `freeze` is safe.
    private static final class MindmapBuilder {
        final String text;
        final int indent;
        final int depth;
        final List<MindmapBuilder> children = new ArrayList<>();

        MindmapBuilder(String text, int indent, int depth) {
            this.text = text;
            this.indent = indent;
            this.depth = depth;
        }

        MindmapNode freeze() {
            List<MindmapNode> kids = new ArrayList<>();
            for (MindmapBuilder c : children) {
                kids.add(c.freeze());
            }
            return new MindmapNode(text, kids);
        }
    }

    /// Parses one journey task row `<name>: <score>: <actor>[, <actor2>…]` into a {@link JourneyTask},
    /// or null when malformed (→ the caller drops it, inert). The FIRST colon peels the task name; the
    /// NEXT colon peels the score from the actor list (a row with only one colon has a score but no
    /// actors). The score must parse as a finite number (else the row is dropped) and is clamped into
    /// 1..5 by {@link JourneyTask}. Actors are comma-split, `cap()`'d, empties dropped. Never throws.
    private static JourneyTask parseJourneyTask(String line) {
        int c1 = line.indexOf(':');
        if (c1 < 0) {
            return null;   // no colon → not a task row, drop
        }
        String name = cap(line.substring(0, c1).strip());
        if (name.isEmpty()) {
            return null;   // an empty task name → malformed, drop
        }
        String rest = line.substring(c1 + 1).strip();
        int c2 = rest.indexOf(':');
        String scoreTok = (c2 < 0 ? rest : rest.substring(0, c2)).strip();
        String actorsPart = c2 < 0 ? "" : rest.substring(c2 + 1).strip();
        double raw;
        try {
            raw = Double.parseDouble(scoreTok);
        } catch (NumberFormatException e) {
            return null;   // no numeric score → malformed, drop (never fail the bake)
        }
        if (!Double.isFinite(raw)) {
            return null;   // NaN/Infinity score → drop
        }
        int score = (int) Math.max(1, Math.min(5, Math.round(raw)));   // clamp into 1..5 (documented)
        List<String> actors = new ArrayList<>();
        for (String a : actorsPart.split(",")) {
            String s = cap(a.strip());
            if (!s.isEmpty()) {
                actors.add(s);
            }
        }
        return new JourneyTask(name, score, actors);
    }

    private static String unquote(String s) {
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    /// Truncates an over-long label to the trust cap so a pathological label can't blow up the
    /// glyph run / output size (DESIGN §6/§7: bounded, inert degrade — never throw).
    private static String cap(String label) {
        return label.length() > MAX_LABEL_LEN ? label.substring(0, MAX_LABEL_LEN) : label;
    }

    /// Collect every name a `class` directive DECLARES, in one pre-pass, so the reference
    /// grammar can agree with the declaration grammar. Mirrors the declaration parsing in
    /// {@link #parseClassDiagram} exactly — bare `class Name` and `class Name {` — because a
    /// collector that recognised a DIFFERENT set than the parser would reintroduce the very
    /// divergence it exists to close.
    private static java.util.Set<String> collectDeclaredClassNames(String[] lines) {
        java.util.Set<String> declared = new java.util.LinkedHashSet<>();
        boolean insideBlock = false;
        for (String raw : lines) {
            String line = raw.strip();
            if (line.isEmpty()) {
                continue;
            }
            if (insideBlock) {
                if (line.equals("}") || line.endsWith("}")) {
                    insideBlock = false;
                }
                continue;
            }
            String[] kwRest = splitKeyword(line);
            if (!kwRest[0].equals(KW_CLASS) || kwRest[1].isEmpty()) {
                continue;
            }
            String rest = kwRest[1];
            int brace = rest.indexOf('{');
            if (brace < 0) {
                declared.add(cap(rest.strip()));
                continue;
            }
            String name = cap(rest.substring(0, brace).strip());
            if (!name.isEmpty()) {
                declared.add(name);
                insideBlock = !rest.substring(brace + 1).strip().startsWith("}");
            }
        }
        return declared;
    }

    /// A relation endpoint split into its class NAME and its optional UML multiplicity
    /// (`null` when absent — never `""`, so "no annotation" stays distinguishable from
    /// "empty annotation"). Plan 24d6b22f.
    private record Multiplicity(String name, String multiplicity) {}

    /// Hard ceiling on a peelable multiplicity, counted in CODE POINTS (not UTF-16 units, so an
    /// astral-character token is not penalised for its encoding). This is a resource bound only —
    /// SHAPE, below, is the semantic filter. Generous on purpose: the longest real UML idiom I
    /// know, `0..* {ordered, nonunique}`, is 25.
    private static final int MAX_MULTIPLICITY_LEN = 64;

    /// Does this quoted token LOOK like a UML cardinality?
    ///
    /// THIS REPLACED A LENGTH CAP, and the reason is the review finding at sirentide/845. Length
    /// alone cannot tell a 5-character NAME (`"Order"`) from a 5-character cardinality (`"0..*"`),
    /// so the old cap ate names that were short and rejected cardinalities that were long: the
    /// real UML property string `1..* {ordered, unique}` is 22 characters and was refused.
    ///
    /// AND THE OLD FAILURE WAS NOT NEUTRAL, which is the part I had mis-stated. Failing closed
    /// does not mean "the annotation is ignored" — it means the quoted token stays in the NAME,
    /// which mints the phantom class this whole plan exists to eliminate. So the true trade was
    /// never "missed annotation vs eaten identity"; it was MISSED ANNOTATION → PHANTOM CLASS,
    /// which is strictly worse and has to be named that way.
    ///
    /// The grammar accepted here is deliberately narrow: digits, `*`, `.` (for `0..*`), plus an
    /// optional trailing `{…}` property string with its commas and spaces. A token containing
    /// anything else — a letter outside a property string, punctuation UML does not use — is NOT
    /// a cardinality and is left in the name, where it belongs.
    private static boolean looksLikeMultiplicity(String token) {
        if (token.isEmpty() || token.codePointCount(0, token.length()) > MAX_MULTIPLICITY_LEN) {
            return false;
        }
        String cardinality = token;
        int brace = token.indexOf('{');
        if (brace >= 0) {
            if (!token.endsWith("}")) {
                return false;   // an unbalanced property string is not a cardinality
            }
            String properties = token.substring(brace + 1, token.length() - 1);
            for (int i = 0; i < properties.length(); i++) {
                char c = properties.charAt(i);
                if (!Character.isLetter(c) && c != ',' && c != ' ' && c != '-' && c != '_') {
                    return false;
                }
            }
            cardinality = token.substring(0, brace).strip();
        }
        cardinality = cardinality.strip();
        if (cardinality.isEmpty()) {
            // `"{ordered}"` alone, or a whitespace-only token. The latter would otherwise yield a
            // BLANK multiplicity, breaking ClassRelation's own never-empty contract (null or a
            // real value, never "") — Fixpoint's direction-B note at sirentide/851.
            return false;
        }
        // A cardinality is `term` or `term..term`, where a term is digits or the variable bound
        // `n`. Mermaid documents `n`, `0..n`, `1..n` alongside `1`, `0..1`, `1..*`, `*` — my first
        // gate admitted only digits, `*`, `.` and space, so `n` (a LETTER) failed on the first
        // character and FOUR documented cardinalities minted the phantom class this plan exists
        // to eliminate. Same failure as the length cap it replaced, one notch narrower: the cap
        // cut through `1..* {ordered, unique}`, the first gate cut through `1..n`.
        int sep = cardinality.indexOf("..");
        if (sep >= 0) {
            return isCardinalityTerm(cardinality.substring(0, sep).strip())
                && isCardinalityTerm(cardinality.substring(sep + 2).strip());
        }
        return isCardinalityTerm(cardinality);
    }

    /// One bound of a cardinality: all digits, a lone `*`, or the variable bound `n`. Anything
    /// else — a letter that is not `n`, punctuation UML does not use — is part of a NAME.
    private static boolean isCardinalityTerm(String term) {
        if (term.isEmpty()) {
            return false;
        }
        if (term.equals("*") || term.equals("n")) {
            return true;
        }
        for (int i = 0; i < term.length(); i++) {
            if (!Character.isDigit(term.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /// Peel a trailing quoted multiplicity off a LEFT endpoint: `User "1"` → (`User`, `1`).
    ///
    /// Fails closed to the whole string as the NAME whenever the shape is not an unambiguous
    /// quoted-token-at-the-end: no trailing quote, no opening quote, an over-long token, or a
    /// token that consumes the ENTIRE endpoint (`"1" --> X` — a quoted token that IS the whole
    /// endpoint is a degenerate NAME, not a cardinality qualifying something, and peeling it
    /// would empty the endpoint and drop the relation).
    private static Multiplicity peelTrailingMultiplicity(String endpoint,
            java.util.Set<String> declaredNames) {
        // cap() BOTH SIDES. collectDeclaredClassNames stores capped names, so comparing the raw
        // endpoint made this lookup unanswerable above MAX_LABEL_LEN — the set could not contain
        // what was being asked for, agreement never fired, and the three-box defect this whole
        // mechanism exists to prevent returned verbatim (Fixpoint E8, sirentide/859). Capping
        // here is not a widening: the declaration is capped when the box is named, so two
        // spellings agreeing on their first MAX_LABEL_LEN chars ARE the same box downstream.
        if (declaredNames.contains(cap(endpoint))) {
            return new Multiplicity(endpoint, null);   // declared verbatim → never peel
        }
        if (endpoint.length() < 2 || endpoint.charAt(endpoint.length() - 1) != '"') {
            return new Multiplicity(endpoint, null);
        }
        int open = endpoint.lastIndexOf('"', endpoint.length() - 2);
        if (open < 0) {
            return new Multiplicity(endpoint, null);   // unterminated → the name is intact
        }
        String inner = endpoint.substring(open + 1, endpoint.length() - 1);
        String name = endpoint.substring(0, open).strip();
        if (name.isEmpty() || !looksLikeMultiplicity(inner)) {
            return new Multiplicity(endpoint, null);
        }
        return new Multiplicity(name, inner);
    }

    /// Peel a leading quoted multiplicity off a RIGHT endpoint: `"*" Order` → (`Order`, `*`).
    /// Same fail-closed rules as {@link #peelTrailingMultiplicity}, mirrored.
    private static Multiplicity peelLeadingMultiplicity(String endpoint,
            java.util.Set<String> declaredNames) {
        // cap() BOTH SIDES. collectDeclaredClassNames stores capped names, so comparing the raw
        // endpoint made this lookup unanswerable above MAX_LABEL_LEN — the set could not contain
        // what was being asked for, agreement never fired, and the three-box defect this whole
        // mechanism exists to prevent returned verbatim (Fixpoint E8, sirentide/859). Capping
        // here is not a widening: the declaration is capped when the box is named, so two
        // spellings agreeing on their first MAX_LABEL_LEN chars ARE the same box downstream.
        if (declaredNames.contains(cap(endpoint))) {
            return new Multiplicity(endpoint, null);   // declared verbatim → never peel
        }
        if (endpoint.length() < 2 || endpoint.charAt(0) != '"') {
            return new Multiplicity(endpoint, null);
        }
        int close = endpoint.indexOf('"', 1);
        if (close < 0) {
            return new Multiplicity(endpoint, null);   // unterminated → the name is intact
        }
        String inner = endpoint.substring(1, close);
        String name = endpoint.substring(close + 1).strip();
        if (name.isEmpty() || !looksLikeMultiplicity(inner)) {
            return new Multiplicity(endpoint, null);
        }
        return new Multiplicity(name, inner);
    }

    /// The reserved tensor-network CHAIN keywords — the first token of a `tensornetwork` body line
    /// selects the chain flavour: `mps` (matrix-product STATE — one dangling physical leg per core)
    /// or `mpo` (matrix-product OPERATOR — a second, operator, leg per core). Anything else is a
    /// malformed chain line and is skipped (DESIGN §6: never fail the bake).
    private static final String KW_MPS = "mps";
    private static final String KW_MPO = "mpo";

    /// Parses a `tensornetwork` diagram (Penrose graphical notation). The header line is the bare
    /// `tensornetwork` type token; the BODY's first `mps`/`mpo` line names the chain:
    /// ```
    /// tensornetwork
    ///   mps A B C D
    /// ```
    /// The first whitespace token is the chain keyword (`mps`/`mpo`, case-insensitive); the remaining
    /// whitespace-split tokens are the ordered CORE LABELS. This first slice reads ONE chain line
    /// (the first well-formed `mps`/`mpo` line); later lines are reserved for future stacking slices.
    /// Cores are `cap()`'d to {@link #MAX_LABEL_LEN} and bounded by {@link #MAX_TENSOR_CORES} (past the
    /// cap they are dropped). An empty/absent chain degrades to {@link Empty} (inert, never throws).
    private static Diagram parseTensorNetwork(String[] lines, String textColor) {
        boolean operator = false;
        java.util.List<String> cores = new java.util.ArrayList<>();
        for (int i = 1; i < lines.length; i++) {
            String s = lines[i].strip();
            if (s.isEmpty()) {
                continue;
            }
            String[] toks = s.split("\\s+");
            String kw = toks[0].toLowerCase(java.util.Locale.ROOT);
            if (kw.equals(KW_MPO)) {
                operator = true;
            } else if (!kw.equals(KW_MPS)) {
                continue;   // not a chain keyword — skip this line (malformed → inert)
            }
            for (int t = 1; t < toks.length && cores.size() < MAX_TENSOR_CORES; t++) {
                cores.add(cap(toks[t]));
            }
            break;   // first well-formed chain line only (this slice)
        }
        if (cores.isEmpty()) {
            return new Empty();
        }
        return new TensorNetwork(cores, operator, textColor);
    }

    /// The reserved leading gitGraph keywords. A body line's FIRST whitespace-delimited token selects
    /// the op; anything else is dropped (malformed→inert, DESIGN §6).
    private static final String KW_COMMIT = "commit";
    private static final String KW_BRANCH = "branch";
    private static final String KW_CHECKOUT = "checkout";
    private static final String KW_MERGE = "merge";

    /// Parses a mermaid-style `gitGraph` — a commit history as an ORDERED op list. The IR carries the
    /// ops verbatim; the LANE/colour/connector geometry is derived at layout time by replaying them
    /// ({@link com.sirentide.ir.GitGraph}), so the parser is a thin tokenizer.
    /// ```
    /// gitGraph
    ///   commit
    ///   commit id: "fix"
    ///   branch develop
    ///   checkout develop
    ///   commit
    ///   checkout main
    ///   merge develop
    ///   commit
    /// ```
    /// Each body line's first token selects the op: `commit [id: "x"]` (an optional quoted/bare id
    /// label), `branch <name>`, `checkout <name>`, `merge <name>`. Names/ids are `cap()`'d.
    ///
    /// Robustness (DESIGN §6, never throw): a line whose first token is none of the four keywords is
    /// DROPPED (inert). A `branch`/`checkout`/`merge` with an EMPTY name is dropped (there is nothing to
    /// name). The SEMANTIC malformed cases — a commit before any branch (→ implicit `main`), a
    /// checkout/merge of an UNKNOWN branch, a DUPLICATE branch, a SELF-merge — are NOT dropped here: they
    /// stay as ops and are resolved INERTLY at replay (layout), so the parse stays a pure tokenize.
    /// Ops past {@link #MAX_DATA_ROWS} are dropped (bounded, never allocates unboundedly). Empty body →
    /// a GitGraph with no ops (round-trips, NOT degraded to Empty).
    private static Diagram parseGitGraph(String[] lines, String textColor) {
        List<GitOp> ops = new ArrayList<>();
        for (int i = 1; i < lines.length && ops.size() < MAX_DATA_ROWS; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            String[] kwRest = splitKeyword(line);
            String kw = kwRest[0];
            String rest = kwRest[1];   // "" when the keyword stands alone (a bare `commit`)
            switch (kw) {
                case KW_COMMIT -> ops.add(new GitOp.Commit(parseCommitId(rest)));
                case KW_BRANCH -> {
                    String name = cap(gitName(rest));
                    if (!name.isEmpty()) {
                        ops.add(new GitOp.Branch(name));
                    }
                    // an empty branch name (`branch` alone) has nothing to name → drop (inert)
                }
                case KW_CHECKOUT -> {
                    String name = cap(gitName(rest));
                    if (!name.isEmpty()) {
                        ops.add(new GitOp.Checkout(name));
                    }
                }
                case KW_MERGE -> {
                    String name = cap(gitName(rest));
                    if (!name.isEmpty()) {
                        ops.add(new GitOp.Merge(name));
                    }
                }
                default -> {
                    // not a gitGraph keyword → drop the line (malformed→inert, never throws)
                }
            }
        }
        return new GitGraph(ops, textColor);
    }

    /// The optional id label off a `commit` tail: `id: "fix"`, `id:fix`, or `id "fix"` all yield
    /// `fix`; a bare `commit` (empty tail) yields null (an unlabeled dot). A tail that does NOT start
    /// with the `id` marker is ALSO taken as the id (mermaid tolerates `commit "fix"`), unquoted +
    /// `cap()`'d. A blank result is null. Never throws.
    private static String parseCommitId(String rest) {
        String s = rest.strip();
        if (s.isEmpty()) {
            return null;
        }
        // Strip an optional leading `id` marker, then an optional `:` — so `id:`, `id :`, `id`, and a
        // bare quoted string all reduce to the id token.
        if (s.equals("id")) {
            return null;
        }
        if (s.startsWith("id:")) {
            s = s.substring(3).strip();
        } else if (s.startsWith("id ") || s.startsWith("id\t")) {
            s = s.substring(2).strip();
            if (s.startsWith(":")) {
                s = s.substring(1).strip();
            }
        }
        String id = cap(unquote(s));
        return id.isEmpty() ? null : id;
    }

    /// A gitGraph branch/merge/checkout name: the FIRST whitespace-delimited token of the tail,
    /// unquoted (a quoted `"feature x"` keeps its interior as one name). Trailing tokens (a mermaid
    /// `merge develop id: "m1"`) are IGNORED in v1 (RESIDUAL). Blank → "".
    private static String gitName(String rest) {
        String s = rest.strip();
        if (s.isEmpty()) {
            return "";
        }
        if (s.startsWith("\"")) {
            return unquote(s);   // a quoted name may contain spaces; take it whole
        }
        int sp = s.indexOf(' ');
        int tab = s.indexOf('\t');
        int cut = sp < 0 ? tab : (tab < 0 ? sp : Math.min(sp, tab));
        return cut < 0 ? s : s.substring(0, cut);
    }

    /// Parses a `mathblock`: the WHOLE body (every line after the header) is ONE raw LaTeX
    /// expression. It is NOT `$…$`-split — a mathblock body is all math, so there are no delimiters;
    /// the joined body IS the expression (plan sirentide-mathblock). Body lines are stripped and
    /// joined with a single space (LaTeX treats a newline as ordinary whitespace, so a multi-line
    /// expression joins cleanly), blank lines dropped. The result is `cap()`'d to {@link #MAX_LABEL_LEN}
    /// (the same length bound every author string obeys — a demo equation fits comfortably); an empty
    /// body yields a `MathBlock` with empty latex, which layout renders as the inert empty canvas.
    /// Never throws (DESIGN §6).
    private static Diagram parseMathBlock(String[] lines) {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(line);
        }
        return new MathBlock(cap(sb.toString()));
    }

    /// Parse a Young diagram (plan sirentide-young-diagram-primitive). A `rows:` (alias `parts:`) line —
    /// or a bare comma/space list line — names the partition parts `[λ0, λ1, …]`; every following body
    /// line contributes more parts, so `rows: 3, 2\n1` reads the same as `rows: 3, 2, 1`. `[ ] ;` are
    /// tolerated as noise/separators (so the math spelling `[3; 2, 1]` parses), reusing the snake-style
    /// list tokenizer.
    ///
    /// NORMALIZATION (the documented degrade — never a throw, DESIGN §6): non-positive and unparseable
    /// tokens are DROPPED; each surviving part is clamped to {@link #MAX_YOUNG_PART}; the part COUNT is
    /// bounded by {@link #MAX_YOUNG_ROWS} and the running box total by {@link #MAX_DATA_ROWS}. Finally, if
    /// the authored parts are NOT weakly-decreasing (e.g. `2, 3, 1`), they are SORTED DESCENDING to the
    /// canonical English-convention partition (`3, 2, 1`) rather than rejected — a Young diagram is a
    /// partition, and a partition is order-agnostic, so sorting yields the intended shape deterministically.
    private static Diagram parseYoung(String[] lines, String textColor) {
        // Pass 1: collect the raw positive parts, bounded by count + per-value clamp.
        List<Integer> raw = new ArrayList<>();
        for (int i = 1; i < lines.length && raw.size() < MAX_YOUNG_ROWS; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            String body = line;
            if (body.regionMatches(true, 0, "rows:", 0, 5)) {
                body = body.substring(5);
            } else if (body.regionMatches(true, 0, "parts:", 0, 6)) {
                body = body.substring(6);
            }
            // Tolerate `[λ0; λ1, …]` — brackets are noise, the leading `;` is a separator like a comma;
            // a space-separated list works too (split on comma OR whitespace).
            body = body.replace("[", " ").replace("]", " ").replace(";", ",");
            for (String tok : body.split("[,\\s]+")) {
                if (raw.size() >= MAX_YOUNG_ROWS) {
                    break;
                }
                Integer v = parsePositiveInt(tok.strip());
                if (v != null) {
                    raw.add(Math.min(v, MAX_YOUNG_PART));
                }
            }
        }
        // Pass 2: canonicalize to a partition — SORT DESCENDING (weakly-decreasing English convention),
        // then keep parts while the running box total (their sum) stays within MAX_DATA_ROWS.
        raw.sort(java.util.Comparator.reverseOrder());
        List<Integer> rows = new ArrayList<>();
        long totalBoxes = 0;
        for (int part : raw) {
            if (totalBoxes + part > MAX_DATA_ROWS) {
                break;   // this part (and every one after it) would overflow the box cap → drop
            }
            rows.add(part);
            totalBoxes += part;
        }
        return new YoungDiagram(rows, textColor);
    }

    /// Parses a knot diagram (plan sirentide-knot-diagram-primitive): a `type: <name>` line (or a bare
    /// name line) selecting a built-in classical knot — `unknot`, `trefoil`, or `figure8`
    /// (case-insensitive). The FIRST recognized type wins; an UNKNOWN or MISSING type degrades to
    /// {@link Empty} (the inert shell — never throws, DESIGN §6), exactly like an unknown diagram-type
    /// keyword.
    private static Diagram parseKnot(String[] lines, String textColor) {
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            String body = line.regionMatches(true, 0, "type:", 0, 5) ? line.substring(5) : line;
            String norm = normalizeKnotType(body.strip());
            if (norm != null) {
                return new Knot(norm, textColor);
            }
            // A non-blank, unrecognized line: stop scanning and degrade (an unknown type → inert shell).
            break;
        }
        return new Empty();
    }

    /// Maps a raw knot-type token to its canonical name, or `null` if unrecognized. Case-insensitive
    /// (underscores/spaces stripped, so `figure_8` / `4_1` also match).
    private static String normalizeKnotType(String raw) {
        String t = raw.toLowerCase(java.util.Locale.ROOT).replace("_", "").replace(" ", "");
        return switch (t) {
            case "unknot", "trivial", "01" -> Knot.UNKNOT;
            case "trefoil", "31" -> Knot.TREFOIL;
            case "figure8", "figureeight", "fig8", "41" -> Knot.FIGURE8;
            default -> null;
        };
    }
}
