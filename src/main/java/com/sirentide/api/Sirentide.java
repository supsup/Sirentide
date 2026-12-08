package com.sirentide.api;

import com.sirentide.emit.Emphasis;
import com.sirentide.emit.SvgEmitter;
import com.sirentide.ir.Diagram;
import com.sirentide.ir.Empty;
import com.sirentide.ir.Flowchart;
import com.sirentide.ir.Gantt;
import com.sirentide.ir.Pie;
import com.sirentide.ir.QuadrantChart;
import com.sirentide.ir.Sequence;
import com.sirentide.ir.StateDiagram;
import com.sirentide.ir.Timeline;
import com.sirentide.ir.XyChart;
import com.sirentide.layout.FlowchartLayout;
import com.sirentide.layout.GanttLayout;
import com.sirentide.layout.LaidOut;
import com.sirentide.layout.PieLayout;
import com.sirentide.layout.QuadrantChartLayout;
import com.sirentide.layout.SequenceLayout;
import com.sirentide.layout.StateDiagramLayout;
import com.sirentide.layout.TimelineLayout;
import com.sirentide.layout.XyChartLayout;

/// Public entry point. The bake pipeline: DSL → parse → IR → layout (→ coordinates) → emit
/// (→ SVG string). Zero runtime dependency, deterministic, sanitizer-clean output
/// (docs/DESIGN.md §2/§4).
///
/// Live: twenty-three diagram types render end to end, all projecting into the shared IR, plus
/// LaTeX-math-in-labels (the {@link MathFragmentRenderer} seam), semantic anchors, and the
/// baked-frame play-through ({@link #renderFrames}). The remaining thesis slice is the
/// security-gated effect layer (`data-sirentide-fx`, contract Part 2).
public final class Sirentide {

    private Sirentide() {}

    /// The inert, contract-clean empty SVG shell — the universal degrade target. Byte-identical to
    /// what the emitter produces for {@link Empty}. Kept as a literal so it can be returned even
    /// when the emitter itself is the thing that threw.
    static final String INERT_SHELL =
        "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"0\" height=\"0\" viewBox=\"0 0 0 0\"></svg>";

    /// Cap on total baked output. Past this the bake degrades to the inert shell rather than
    /// returning a runaway document (DESIGN §6/§7: malformed/oversized → inert, never throw). The
    /// emitter ({@link SvgEmitter}) enforces the same cap INCREMENTALLY during construction so a
    /// runaway layout can't build a multi-GB buffer before this post-emit check ever runs (H2).
    public static final int MAX_OUTPUT_BYTES = 5_000_000;   // 5 MB of SVG

    /// Cap on the NUMBER of play-through frames {@link #renderFrames} will bake (SIR-01). Every frame
    /// re-emits the WHOLE scene, so an unbounded frame count makes total output O(N × sceneSize): at
    /// the parser's {@code MAX_DATA_ROWS} (10k) a fully seq-anchored diagram yields ~10k frames of up
    /// to {@link #MAX_OUTPUT_BYTES} each (~50 GB) retained in a single call → OOM on LEGAL input. Past
    /// this the play-through bake degrades to the inert shell — the SAME loud/inert shape the per-frame
    /// {@link #MAX_OUTPUT_BYTES} cap already uses. This is an EARLY guard (checked before any frame is
    /// emitted); the real O(N²) blow-up is bounded by {@link #MAX_TOTAL_OUTPUT_BYTES}, since a
    /// play-through with FEWER than this many frames can still retain gigabytes (a ~400-frame scene of
    /// near-cap frames ≈ 1 GB). 512 is ~70× the largest real play-through yet well under the 10k cap.
    public static final int MAX_FRAMES = 512;

    /// Aggregate cap on the TOTAL bytes retained across ALL play-through frames (SIR-01). The per-frame
    /// {@link #MAX_OUTPUT_BYTES} cap bounds ONE frame; this bounds their SUM, so the O(N²) retention of
    /// N frames each re-emitting a near-cap scene cannot hold tens of GB. Past this the play-through
    /// bake degrades to the inert shell (same shape as the per-frame cap). 10× {@link #MAX_OUTPUT_BYTES}
    /// — far above any human-navigable slideshow (a play-through is many recolourings of ONE scene; if
    /// that scene is large the human step-count is small), far below the pathological aggregate. This is
    /// the load-bearing guard: {@link #MAX_FRAMES} alone leaves a ~1 GB window under it.
    public static final int MAX_TOTAL_OUTPUT_BYTES = 50_000_000;   // 50 MB across ALL frames

    /// Bake a Sirentide DSL source into a self-contained SVG string. Honors the "malformed →
    /// inert, never throw" invariant (DESIGN §6/§7): ANY unexpected failure in parse/layout/emit,
    /// or an over-cap output, degrades to the inert empty shell instead of propagating.
    public static String render(String dsl) {
        return render(dsl, null);
    }

    /// Bake with inline-math support: `$…$` runs in a flowchart node label are rendered through
    /// `math` (RFC sirentide/39). A `null` renderer is exactly {@link #render(String)} — the
    /// feature is off and `$` renders as a literal glyph, byte-identical to the pre-feature output.
    /// Same malformed→inert invariant; a throwing renderer is caught per-fragment (degrades that
    /// run to raw text) and never propagates a bake.
    public static String render(String dsl, com.sirentide.api.MathFragmentRenderer math) {
        // PLAIN RENDER BOUNDARY (Marlow sirentide/733 HIGH): a MathFragmentRenderer callback
        // may legally re-enter plain render on the diagnostics thread; beneath an armed frame
        // this suspends capture so THIS render's glyphs reach no corpus — only the render
        // actually executing contributes to a corpus, and a plain render contributes to none.
        // A top-level plain render takes the no-allocation fast path (suspended == false).
        boolean suspended = com.sirentide.font.EmittedText.enterPlainRender();
        boolean refusalsSuspended = com.sirentide.contract.FragmentGuard.Refusals.enterPlainRender();
        try {
            // The leading config block (%% title/theme/direction) — read independently of the body
            // parse; DiagramConfig.DEFAULT (no config) threads a byte-identical bake (no title
            // override, Theme.DEFAULT = no bg rect + no colour remap → option A).
            com.sirentide.ir.DiagramConfig config = com.sirentide.parse.DslParser.parseConfig(dsl);
            Diagram ir = com.sirentide.parse.DslParser.parse(dsl);
            // Fail closed on tag-shaped markup in DISPLAY labels. The defect this closes is
            // that `A[TRUE NEGATIVE<br/>safe to act on]` rendered `<br/>` as VISIBLE TEXT with
            // exit 0 and a well-formed SVG — every automated check passed and only a human
            // looking at the picture could tell. Throwing reuses the catch below, so the
            // never-throw contract (DESIGN §6/§7) holds and the degrade is the same
            // byte-stable inert shell every other failure takes.
            com.sirentide.parse.LabelMarkup.validate(ir, config);
            LaidOut laid = layout(ir, math);
            // A `%% caption:`/`note:` directive adds a centered, wrapped annotation band below the
            // diagram (plan sirentide-caption-note-directive). No-caption returns `laid` unchanged.
            laid = com.sirentide.layout.CaptionLayout.withCaption(laid, config.caption());
            // Deterministic accessibility, baked in: a root role="img" + a <title>/<desc> built
            // purely from the IR (roles + label text, fixed order — no timestamps/random). A blank
            // payload (the Empty degrade target) emits nothing, so the inert shell is unchanged. The
            // config `title` (when present) overrides the derived accessible name.
            com.sirentide.a11y.A11y a11y =
                com.sirentide.a11y.A11yDescriber.describe(ir, config.title());
            String svg = SvgEmitter.emit(laid, a11y, config.theme());
            if (svg.length() > MAX_OUTPUT_BYTES) {
                return INERT_SHELL;
            }
            return svg;
        } catch (RuntimeException | StackOverflowError e) {
            // Last-resort bake guard: never let a renderer bug surface as a thrown bake. OutOfMemoryError
            // is DELIBERATELY NOT caught — swallowing it into the inert shell leaves the JVM in an
            // undefined state and can corrupt concurrent bakes on the same worker, so we fail fast on
            // genuine heap exhaustion. The emitter's incremental MAX_OUTPUT_BYTES cap plus the label
            // ellipsization in every layout keep normal operation from ever reaching that point (H2).
            return INERT_SHELL;
        } finally {
            com.sirentide.contract.FragmentGuard.Refusals.exitPlainRender(refusalsSuspended);
            com.sirentide.font.EmittedText.exitPlainRender(suspended);
        }
    }

    /// Bake a diagram into a PLAY-THROUGH: N static SVG frames, one per distinct `data-sirentide-seq`
    /// step, in seq order (plan sirentide-play-through-frames). This is the first CONSUMER of the
    /// semantic anchors — the seq step-ordering already stamped on every element's `<g>` is inert data
    /// until something reads it; this reads it into a slideshow. Frame `k` EMPHASIZES the step whose
    /// seq == k and de-emphasizes the rest (cumulative "playing forward": steps before k are shown
    /// done/normal, step k is accented, steps after k are dimmed), all IN-ALPHABET (fill/stroke tint,
    /// no alpha) — so each frame is a standalone CSP-clean bake (no script/style/animation/:target),
    /// a static SVG a doc can flip through. See {@link #renderFrames(String, MathFragmentRenderer)}.
    public static java.util.List<String> renderFrames(String dsl) {
        return renderFrames(dsl, null);
    }

    /// The play-through bake with inline-math support (mirrors {@link #render(String,
    /// MathFragmentRenderer)}). LAYOUT RUNS ONCE — the geometry is identical across every frame; only
    /// the per-group emphasis (fill/stroke) is re-emitted, so the frames are deterministic and
    /// byte-stable (same dsl → same List). Returns one frame per distinct seq present, in ascending
    /// seq order; a diagram with NO seq anchors (or exactly one) yields a SINGLE frame that is
    /// BYTE-IDENTICAL to {@link #render(String, MathFragmentRenderer)} (there is nothing to play
    /// through). Honors the same never-throw invariant as `render`: ANY failure degrades to a single
    /// frame == the guarded `render` output, never a propagated bake.
    public static java.util.List<String> renderFrames(String dsl, com.sirentide.api.MathFragmentRenderer math) {
        // PLAIN RENDER BOUNDARY — same scoping as render(dsl, math) (Marlow sirentide/733
        // HIGH): a plain frames render beneath an armed diagnostic frame contributes to no
        // corpus; top-level takes the no-allocation fast path. The degrade path's nested
        // render(dsl, math) call manages its own boundary (nested suspensions stack safely).
        boolean suspended = com.sirentide.font.EmittedText.enterPlainRender();
        boolean refusalsSuspended = com.sirentide.contract.FragmentGuard.Refusals.enterPlainRender();
        try {
            com.sirentide.ir.DiagramConfig config = com.sirentide.parse.DslParser.parseConfig(dsl);
            Diagram ir = com.sirentide.parse.DslParser.parse(dsl);
            // The FRAMES path needs the same gate: wiring only render() would let a
            // play-through emit the markup as visible text, which is the defect verbatim.
            com.sirentide.parse.LabelMarkup.validate(ir, config);
            // Layout ONCE — every frame re-emits THIS scene with a different emphasis map, so the
            // geometry can never drift between frames (only fills/strokes differ). Deterministic.
            LaidOut laid = layout(ir, math);
            laid = com.sirentide.layout.CaptionLayout.withCaption(laid, config.caption());
            com.sirentide.a11y.A11y a11y =
                com.sirentide.a11y.A11yDescriber.describe(ir, config.title());

            // The no-emphasis bake — BYTE-IDENTICAL to render(dsl, math) (same emit, null emphasis).
            String base = SvgEmitter.emit(laid, a11y, config.theme());
            if (base.length() > MAX_OUTPUT_BYTES) {
                return java.util.List.of(INERT_SHELL);
            }

            // The distinct seq values present on the anchored groups, ascending = the play order.
            java.util.TreeSet<Integer> seqs = new java.util.TreeSet<>();
            collectSeqs(laid.shapes(), seqs);
            // No seq (or a single step) → nothing to play through: one frame == the static render.
            if (seqs.size() <= 1) {
                return java.util.List.of(base);
            }
            // SIR-01: frame-count cap — checked BEFORE baking any frame so a ~10k-seq input never
            // starts building ~10k full-scene documents. Degrade to the inert shell, the SAME shape
            // the per-frame MAX_OUTPUT_BYTES cap above uses.
            if (seqs.size() > MAX_FRAMES) {
                return java.util.List.of(INERT_SHELL);
            }

            java.util.List<String> frames = new java.util.ArrayList<>(seqs.size());
            long totalBytes = 0;                          // long: N × up-to-5 MB overflows an int
            for (int k : seqs) {
                String svg = SvgEmitter.emit(laid, a11y, config.theme(), Emphasis.cumulative(k));
                // Emphasis is a pure recolour of the ONE scene, so an emphasized frame can only shrink
                // or hold the byte length vs the (already-capped) base — the guard is defensive.
                if (svg.length() > MAX_OUTPUT_BYTES) {
                    return java.util.List.of(INERT_SHELL);
                }
                totalBytes += svg.length();
                // SIR-01: aggregate byte budget across ALL frames — the load-bearing guard against the
                // O(N²) retention. Bounds peak held output to MAX_TOTAL_OUTPUT_BYTES (+ one in-flight
                // frame). Same inert-shell degrade as the per-frame cap.
                if (totalBytes > MAX_TOTAL_OUTPUT_BYTES) {
                    return java.util.List.of(INERT_SHELL);
                }
                frames.add(svg);
            }
            return java.util.List.copyOf(frames);
        } catch (RuntimeException | StackOverflowError e) {
            // A LATE TAG REJECTION IS TERMINAL — never retried (Marlow, sirentide/713 HIGH).
            //
            // The degrade below re-invokes render(dsl, math), which calls the injected
            // MathFragmentRenderer AGAIN. MathFragmentRenderer carries no purity or
            // stable-result contract, so a renderer that fails once and succeeds on the retry
            // turns a fail-closed rejection back into live output. Measured at ee041959 with a
            // renderer returning empty then a valid fragment: render() gave an 85-byte inert
            // shell while renderFrames() gave 2620 bytes of LIVE SVG for the same source —
            // breaking both the fail-closed invariant and the static/frames byte parity the
            // plan requires.
            //
            // The retry remains the intended degrade for UNRELATED failures; it is only a
            // rejection it must not be allowed to reverse.
            if (e instanceof com.sirentide.parse.LabelMarkupException) {
                return java.util.List.of(INERT_SHELL);
            }
            // Never throw (DESIGN §6/§7): degrade to a single frame == the guarded static render. A
            // malformed/no-seq source thus always yields exactly [render(dsl, math)].
            return java.util.List.of(render(dsl, math));
        } finally {
            com.sirentide.contract.FragmentGuard.Refusals.exitPlainRender(refusalsSuspended);
            com.sirentide.font.EmittedText.exitPlainRender(suspended);
        }
    }

    /// Diagnostic twin of {@link #renderFrames(String)} — see
    /// {@link #renderFramesWithDiagnostics(String, MathFragmentRenderer)}.
    public static FramesResult renderFramesWithDiagnostics(String dsl) {
        return renderFramesWithDiagnostics(dsl, null);
    }

    /// Diagnostic twin of {@link #renderFrames(String, MathFragmentRenderer)} (plan
    /// sirentide-fence-diagnostics): the IDENTICAL guarded pipeline, a `frames` list byte-identical
    /// to what `renderFrames` produces for the same input (including every degrade), PLUS a
    /// {@link Diagnostics} that classifies the outcome exactly the way
    /// {@link #renderWithDiagnostics(String, MathFragmentRenderer)} does. It exists for the same
    /// reason: the fence path collapses every typo, cap hit, and genuine bug into an
    /// indistinguishable degrade; this channel adds the WHY without touching the sacred
    /// never-throw bake. NEVER throws.
    public static FramesResult renderFramesWithDiagnostics(String dsl,
                                                           com.sirentide.api.MathFragmentRenderer math) {
        // Arm the glyph-emission tap (sirentide/712 HIGH 1) for the diagnostics run and ALWAYS
        // disarm — a leaked sink must never survive into an unrelated render on this thread.
        com.sirentide.font.EmittedText.arm();
        com.sirentide.contract.FragmentGuard.Refusals.arm();
        try {
            return renderFramesWithDiagnosticsArmed(dsl, math);
        } finally {
            com.sirentide.contract.FragmentGuard.Refusals.disarm();
            com.sirentide.font.EmittedText.disarm();
        }
    }

    /// Trusted-consumer variant of {@link #renderFramesWithDiagnostics(String,
    /// MathFragmentRenderer)}. The validated {@code consumerBudget} only narrows Sirentide's
    /// independent frame and aggregate-output defenses. Consumer frame-count excess is rejected
    /// before any emphasized frame is emitted; exact UTF-8 bytes are checked before each completed
    /// frame is retained. A final invariant fence applies the same limits to EVERY frame-bearing
    /// return, including parse/unsupported diagnostics, producer-cap degrades, and caught fallback
    /// frames. Either consumer-cap failure returns an empty, all-or-nothing deck with {@link
    /// Outcome#OUTPUT_CAP_EXCEEDED}. Existing overloads do not use this path and retain their
    /// byte-identical behavior and degrade shapes.
    public static FramesResult renderFramesWithDiagnostics(
            String dsl,
            com.sirentide.api.MathFragmentRenderer math,
            FrameBudget consumerBudget) {
        java.util.Objects.requireNonNull(consumerBudget, "consumerBudget");
        com.sirentide.font.EmittedText.arm();
        com.sirentide.contract.FragmentGuard.Refusals.arm();
        try {
            // The armed pipeline checks the normal single/multi-frame paths at their earliest safe
            // retention points. This outer fence is deliberately ALSO present: the method has
            // frame-bearing early diagnostic returns and a catch/fallback return, and a trusted
            // cap is a property of the WHOLE bounded API, not only its successful control flow.
            return enforceConsumerFrameBudget(
                renderFramesWithDiagnosticsArmed(dsl, math, consumerBudget), consumerBudget);
        } finally {
            com.sirentide.contract.FragmentGuard.Refusals.disarm();
            com.sirentide.font.EmittedText.disarm();
        }
    }

    private static FramesResult renderFramesWithDiagnosticsArmed(String dsl,
                                                                 com.sirentide.api.MathFragmentRenderer math) {
        return renderFramesWithDiagnosticsArmed(dsl, math, null);
    }

    private static FramesResult renderFramesWithDiagnosticsArmed(
            String dsl,
            com.sirentide.api.MathFragmentRenderer math,
            FrameBudget consumerBudget) {
        String stage = STAGE_PARSE;
        try {
            com.sirentide.ir.DiagramConfig config = com.sirentide.parse.DslParser.parseConfig(dsl);
            Diagram ir = com.sirentide.parse.DslParser.parse(dsl);
            // BEFORE the stage advances, same as renderWithDiagnostics.
            com.sirentide.parse.LabelMarkup.validate(ir, config);
            stage = STAGE_LAYOUT;
            // The pie's math-label fallbacks are recorded by THIS layout, the one the frames are
            // baked from, and reported as they are (Sirentide 1509 and 1519).
            java.util.List<String> pieMathFallbacks = new java.util.ArrayList<>();
            LaidOut laid = layout(ir, math, pieMathFallbacks);
            laid = com.sirentide.layout.CaptionLayout.withCaption(laid, config.caption());
            stage = STAGE_EMIT;
            com.sirentide.a11y.A11y a11y =
                com.sirentide.a11y.A11yDescriber.describe(ir, config.title());
            String base = SvgEmitter.emit(laid, a11y, config.theme());
            if (base.length() > MAX_OUTPUT_BYTES) {
                return new FramesResult(java.util.List.of(INERT_SHELL), new Diagnostics(
                    Outcome.OUTPUT_CAP_EXCEEDED, STAGE_EMIT,
                    "The baked SVG exceeded the " + MAX_OUTPUT_BYTES + "-byte output cap, so it "
                        + "degraded to the empty shell. Reduce the number of rows/nodes or the label sizes.",
                    -1, "post-emit length " + base.length() + " > MAX_OUTPUT_BYTES"));
            }
            // Same nuance as renderWithDiagnostics: a NON-BLANK source resolving to the Empty
            // degrade target means the type keyword was never understood — a parse-level signal,
            // with the frames unchanged (== renderFrames' output for Empty: the single base frame).
            if (ir instanceof Empty && dsl != null && !dsl.isBlank()) {
                // Mirror renderWithDiagnostics: an unsupported flowchart construct degrades to the
                // same Empty target — name the token on the UNSUPPORTED_CONSTRUCT channel (plan
                // 933eed50 F2) rather than folding it into the generic PARSE_ERROR.
                com.sirentide.parse.DslParser.UnsupportedConstruct unsupported =
                    com.sirentide.parse.DslParser.detectUnsupportedConstruct(dsl);
                if (unsupported != null) {
                    return new FramesResult(java.util.List.of(base), new Diagnostics(
                        Outcome.UNSUPPORTED_CONSTRUCT, STAGE_PARSE, unsupported.message(),
                        unsupported.line(), "unsupported flowchart token: " + unsupported.token()));
                }
                return new FramesResult(java.util.List.of(base), new Diagnostics(
                    Outcome.PARSE_ERROR, STAGE_PARSE,
                    "The diagram source was not recognized: line 1's diagram-type keyword is unknown "
                        + "(or the source exceeded the input cap), so it degraded to the empty shell. "
                        + "Check the diagram type on the first line.",
                    -1, "parse resolved to the Empty degrade target for non-blank input"));
            }
            // Same honesty gate as renderWithDiagnostics (plan 650d6425): a written body that
            // produced no nodes and no edges is a degrade, not a success. The frames stay
            // byte-identical to renderFrames (the single base frame — an empty scene carries no
            // seq anchors, so this is exactly the deck renderFrames returns).
            Diagnostics emptied = emptiedGraphDiagnostics(ir, dsl);
            if (emptied != null) {
                return new FramesResult(java.util.List.of(base), emptied);
            }

            java.util.TreeSet<Integer> seqs = new java.util.TreeSet<>();
            collectSeqs(laid.shapes(), seqs);
            if (seqs.size() <= 1) {
                if (consumerBudget != null) {
                    long baseUtf8Bytes = base.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                    if (wouldExceedFrameBudget(0, baseUtf8Bytes,
                            consumerBudget.maxUtf8Bytes())) {
                        return consumerUtf8CapExceeded(0, baseUtf8Bytes,
                            consumerBudget.maxUtf8Bytes());
                    }
                }
                return new FramesResult(java.util.List.of(base), successfulDiagnostics(ir, dsl, math, pieMathFallbacks,
                        "Rendered successfully (single frame — the diagram has no play-through steps)."));
            }
            if (consumerBudget != null && seqs.size() > consumerBudget.maxFrames()) {
                return new FramesResult(java.util.List.of(), new Diagnostics(
                    Outcome.OUTPUT_CAP_EXCEEDED, STAGE_EMIT,
                    "The play-through has " + seqs.size() + " frames, past the trusted consumer "
                        + "budget of " + consumerBudget.maxFrames() + ", so no deck was retained.",
                    -1, "consumer-frame-count: " + seqs.size() + " > "
                        + consumerBudget.maxFrames()));
            }
            // SIR-01: frame-count cap — mirror renderFrames EXACTLY (inert-shell frame), classified as
            // the KNOWN bounded OUTPUT_CAP_EXCEEDED degrade (not a renderer bug), so the diagnostics
            // frames stay byte-identical to renderFrames on this path too.
            if (seqs.size() > MAX_FRAMES) {
                return new FramesResult(java.util.List.of(INERT_SHELL), new Diagnostics(
                    Outcome.OUTPUT_CAP_EXCEEDED, STAGE_EMIT,
                    "The play-through has " + seqs.size() + " steps, past the " + MAX_FRAMES
                        + "-frame cap, so it degraded to the empty shell. Reduce the number of "
                        + "seq-anchored steps.",
                    -1, "frame count " + seqs.size() + " > MAX_FRAMES"));
            }

            java.util.List<String> frames = new java.util.ArrayList<>(seqs.size());
            long totalBytes = 0;
            long consumerUtf8Bytes = 0;
            for (int k : seqs) {
                String svg = SvgEmitter.emit(laid, a11y, config.theme(), Emphasis.cumulative(k));
                if (svg.length() > MAX_OUTPUT_BYTES) {
                    return new FramesResult(java.util.List.of(INERT_SHELL), new Diagnostics(
                        Outcome.OUTPUT_CAP_EXCEEDED, STAGE_EMIT,
                        "An emphasized play-through frame exceeded the " + MAX_OUTPUT_BYTES
                            + "-byte output cap, so the bake degraded to the empty shell.",
                        -1, "frame seq=" + k + " length " + svg.length() + " > MAX_OUTPUT_BYTES"));
                }
                long frameUtf8Bytes = 0;
                if (consumerBudget != null) {
                    // This prospective check must precede the legacy character-count aggregate
                    // below. UTF-8 bytes are never fewer than Java characters and the trusted
                    // ceiling cannot exceed MAX_TOTAL_OUTPUT_BYTES, so a deck crossing both limits
                    // is first and truthfully classified as the consumer cap it hit.
                    frameUtf8Bytes = svg.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                    if (wouldExceedFrameBudget(consumerUtf8Bytes, frameUtf8Bytes,
                            consumerBudget.maxUtf8Bytes())) {
                        return consumerUtf8CapExceeded(
                            consumerUtf8Bytes, frameUtf8Bytes,
                            consumerBudget.maxUtf8Bytes());
                    }
                }
                totalBytes += svg.length();
                // SIR-01: aggregate byte budget — mirror renderFrames' inert-shell degrade, classified
                // as OUTPUT_CAP_EXCEEDED so the frames stay byte-identical to renderFrames.
                if (totalBytes > MAX_TOTAL_OUTPUT_BYTES) {
                    return new FramesResult(java.util.List.of(INERT_SHELL), new Diagnostics(
                        Outcome.OUTPUT_CAP_EXCEEDED, STAGE_EMIT,
                        "The play-through's frames summed past the " + MAX_TOTAL_OUTPUT_BYTES
                            + "-byte aggregate output cap, so it degraded to the empty shell. Reduce "
                            + "the number of steps or the scene size.",
                        -1, "aggregate frame bytes " + totalBytes + " > MAX_TOTAL_OUTPUT_BYTES"));
                }
                if (consumerBudget != null) {
                    consumerUtf8Bytes += frameUtf8Bytes;
                }
                frames.add(svg);
            }
            return new FramesResult(java.util.List.copyOf(frames),
                successfulDiagnostics(ir, dsl, math, pieMathFallbacks, "Rendered successfully."));
        } catch (RuntimeException | StackOverflowError e) {
            // Mirror renderFrames' last-resort guard EXACTLY (a single frame == the guarded static
            // render — which may be a healthy SVG when only the emphasis pass failed), and classify
            // from the caught throwable + the stage it escaped, same as renderWithDiagnostics.
            // Same terminal rule as renderFrames (Marlow sirentide/713): a late tag rejection
            // must NOT be re-run through the injected renderer, or a non-pure renderer that
            // succeeds on the second call converts PARSE_ERROR + inert shell into PARSE_ERROR
            // + live SVG -- the diagnostic says rejected while the bytes say rendered.
            if (e instanceof com.sirentide.parse.LabelMarkupException) {
                return new FramesResult(java.util.List.of(INERT_SHELL), classifyFailure(stage, e));
            }
            return new FramesResult(java.util.List.of(render(dsl, math)), classifyFailure(stage, e));
        }
    }

    private static FramesResult consumerUtf8CapExceeded(
            long retainedBytes, long nextFrameBytes, long limit) {
        return new FramesResult(java.util.List.of(), new Diagnostics(
            Outcome.OUTPUT_CAP_EXCEEDED, STAGE_EMIT,
            "The next play-through frame would cross the trusted consumer UTF-8 budget of "
                + limit + " bytes, so no deck was retained.",
            -1, "consumer-utf8-bytes: retained=" + retainedBytes + ", next="
                + nextFrameBytes + ", limit=" + limit));
    }

    /// Final trusted-consumer invariant fence. The normal emission path checks prospectively so an
    /// over-budget multi-frame prefix is never retained; this check covers every OTHER return shape
    /// too (early non-OK diagnostics, producer degrades, and caught fallback frames). It returns the
    /// original result object unchanged when sufficient, preserving both frame bytes and diagnostics.
    private static FramesResult enforceConsumerFrameBudget(
            FramesResult result, FrameBudget consumerBudget) {
        if (result.frames().size() > consumerBudget.maxFrames()) {
            return new FramesResult(java.util.List.of(), new Diagnostics(
                Outcome.OUTPUT_CAP_EXCEEDED, STAGE_EMIT,
                "The returned play-through has " + result.frames().size()
                    + " frames, past the trusted consumer budget of "
                    + consumerBudget.maxFrames() + ", so no deck was retained.",
                -1, "consumer-frame-count: " + result.frames().size() + " > "
                    + consumerBudget.maxFrames()));
        }
        long retainedBytes = 0;
        for (String frame : result.frames()) {
            long frameBytes = frame.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (wouldExceedFrameBudget(
                    retainedBytes, frameBytes, consumerBudget.maxUtf8Bytes())) {
                return consumerUtf8CapExceeded(
                    retainedBytes, frameBytes, consumerBudget.maxUtf8Bytes());
            }
            retainedBytes += frameBytes;
        }
        return result;
    }

    /// Overflow-safe prospective aggregate comparison. Package-private for the boundary receipt.
    static boolean wouldExceedFrameBudget(long retained, long next, long limit) {
        if (retained < 0 || next < 0 || limit < 0) {
            throw new IllegalArgumentException("frame byte totals and limit must be non-negative");
        }
        return retained > limit || next > limit - retained;
    }

    /// Collect the distinct `seq` values stamped on the anchor {@link com.sirentide.layout.Group}s in a
    /// laid-out scene (groups never nest, but recurse defensively). These are the play-through steps.
    private static void collectSeqs(java.util.List<com.sirentide.layout.Shape> shapes,
                                    java.util.TreeSet<Integer> into) {
        for (com.sirentide.layout.Shape s : shapes) {
            if (s instanceof com.sirentide.layout.Group g) {
                into.add(g.anchor().seq());
                collectSeqs(g.members(), into);
            }
        }
    }

    /// The pipeline stages, used both as the {@link Diagnostics#stage()} value and to localize which
    /// choke point a caught throwable escaped from (parse vs layout vs emit).
    private static final String STAGE_PARSE = "parse";
    private static final String STAGE_LAYOUT = "layout";
    private static final String STAGE_EMIT = "emit";

    /// Diagnostic twin of {@link #render(String)} — same guarded pipeline, same byte-identical SVG,
    /// PLUS a structured {@link Diagnostics} that says WHY (plan sirentide-render-diagnostics). See
    /// {@link #renderWithDiagnostics(String, MathFragmentRenderer)}.
    public static RenderResult renderWithDiagnostics(String dsl) {
        return renderWithDiagnostics(dsl, null);
    }

    /// Diagnostic twin of {@link #render(String, MathFragmentRenderer)}: it runs the IDENTICAL
    /// parse→layout→emit pipeline and returns a {@link RenderResult} whose `svg` is byte-identical to
    /// what `render` produces (the inert shell on any failure), plus a {@link Diagnostics} that
    /// classifies the outcome. It exists because `render`'s single `catch (RuntimeException |
    /// StackOverflowError)` plus the output-cap degrade collapse EVERY parse-typo, unsupported
    /// construct, output-cap hit, and genuine renderer bug into one indistinguishable blank; an author
    /// whose diagram renders empty gets no signal. This channel adds the signal WITHOUT touching the
    /// sacred inert-shell bake.
    ///
    /// The safety invariant holds here too: this method NEVER throws. It classifies AT the existing
    /// choke points — the pipeline's `catch` (mapping the caught throwable + the stage it escaped to
    /// an {@link Outcome}) and the output-cap branch (a KNOWN degrade, distinct from a failure).
    ///
    /// v1 SCOPING (deliberate): classification keys on the exception TYPE/message and which STAGE
    /// threw, plus a non-blank source that degraded to the {@link Empty} target (an unrecognized
    /// diagram type). Precise line/token attribution — and splitting UNSUPPORTED_CONSTRUCT out of
    /// PARSE_ERROR — needs deep {@code DslParser} annotation that is EXPLICITLY DEFERRED (a concurrent
    /// worker owns that file), so {@link Diagnostics#line()} is `-1` when unknown and an unknown type
    /// folds into {@link Outcome#PARSE_ERROR}. See the record javadocs for the follow-up slots.
    public static RenderResult renderWithDiagnostics(String dsl, com.sirentide.api.MathFragmentRenderer math) {
        return renderWithDiagnostics(dsl, math, RenderOptions.DEFAULT);
    }

    /// {@link #renderWithDiagnostics(String, MathFragmentRenderer)} with opt-in {@link RenderOptions}.
    /// With {@link RenderOptions#DEFAULT} it IS that method (same SVG, same diagnostics). With
    /// `lintOverlap`, a successful bake additionally runs {@link com.sirentide.layout.OverlapLint} and
    /// appends any finding to the OK caveat; the SVG bytes are unchanged either way.
    public static RenderResult renderWithDiagnostics(String dsl, com.sirentide.api.MathFragmentRenderer math,
                                                     RenderOptions options) {
        // Arm the glyph-emission tap (sirentide/712 HIGH 1) for the diagnostics run and ALWAYS
        // disarm — a leaked sink must never survive into an unrelated render on this thread.
        com.sirentide.font.EmittedText.arm();
        com.sirentide.contract.FragmentGuard.Refusals.arm();
        try {
            return renderWithDiagnosticsArmed(dsl, math, options == null ? RenderOptions.DEFAULT : options);
        } finally {
            com.sirentide.contract.FragmentGuard.Refusals.disarm();
            com.sirentide.font.EmittedText.disarm();
        }
    }

    private static RenderResult renderWithDiagnosticsArmed(String dsl,
                                                           com.sirentide.api.MathFragmentRenderer math,
                                                           RenderOptions options) {
        String stage = STAGE_PARSE;
        try {
            com.sirentide.ir.DiagramConfig config = com.sirentide.parse.DslParser.parseConfig(dsl);
            Diagram ir = com.sirentide.parse.DslParser.parse(dsl);
            // BEFORE the stage advances: a throw must classify at STAGE_PARSE, not layout.
            com.sirentide.parse.LabelMarkup.validate(ir, config);
            stage = STAGE_LAYOUT;
            // The pie's math-label fallbacks are recorded by THIS layout, the one `svg` is emitted
            // from, and reported as they are (Sirentide 1509 and 1519): no second measurement.
            java.util.List<String> pieMathFallbacks = new java.util.ArrayList<>();
            LaidOut laid = layout(ir, math, pieMathFallbacks);
            laid = com.sirentide.layout.CaptionLayout.withCaption(laid, config.caption());
            stage = STAGE_EMIT;
            // Thread the a11y payload + config theme/title exactly as render() does, so
            // renderWithDiagnostics().svg() stays byte-identical to render().
            com.sirentide.a11y.A11y a11y =
                com.sirentide.a11y.A11yDescriber.describe(ir, config.title());
            String svg = SvgEmitter.emit(laid, a11y, config.theme());
            if (svg.length() > MAX_OUTPUT_BYTES) {
                // The post-emit cap branch — the exact degrade `render` takes. The emitter's
                // incremental guard normally throws FIRST (classified in the catch below); this
                // covers the defensive path where a single shape crossed the cap in one append.
                return new RenderResult(INERT_SHELL, new Diagnostics(
                    Outcome.OUTPUT_CAP_EXCEEDED, STAGE_EMIT,
                    "The baked SVG exceeded the " + MAX_OUTPUT_BYTES + "-byte output cap, so it "
                        + "degraded to the empty shell. Reduce the number of rows/nodes or the label sizes.",
                    -1, "post-emit length " + svg.length() + " > MAX_OUTPUT_BYTES"));
            }
            // The bake SUCCEEDED and `svg` is byte-identical to `render`. One nuance: a NON-BLANK
            // source that resolved to the Empty degrade target means the parser did not recognize the
            // input (an unknown type keyword on line 1, or an over-input-cap source) — the author sees
            // an intentional-looking empty shell but their DSL was never understood. Surface that as a
            // parse-level signal. `svg` is still returned unchanged (== render's output for Empty).
            if (ir instanceof Empty && dsl != null && !dsl.isBlank()) {
                // A KNOWN flowchart construct the DSL does not support (a top-level `&` fan-out, `~~~`
                // invisible link, `<br/>` in a label, or a `style`/`click` directive) degrades the
                // whole flowchart to the SAME Empty target as an unknown type. Split it out of the
                // generic PARSE_ERROR by NAMING the offending token (plan 933eed50 F2) — this
                // populates the reserved UNSUPPORTED_CONSTRUCT slot, with a real 1-based line.
                com.sirentide.parse.DslParser.UnsupportedConstruct unsupported =
                    com.sirentide.parse.DslParser.detectUnsupportedConstruct(dsl);
                if (unsupported != null) {
                    return new RenderResult(svg, new Diagnostics(
                        Outcome.UNSUPPORTED_CONSTRUCT, STAGE_PARSE, unsupported.message(),
                        unsupported.line(), "unsupported flowchart token: " + unsupported.token()));
                }
                return new RenderResult(svg, new Diagnostics(
                    Outcome.PARSE_ERROR, STAGE_PARSE,
                    "The diagram source was not recognized: line 1's diagram-type keyword is unknown "
                        + "(or the source exceeded the input cap), so it degraded to the empty shell. "
                        + "Check the diagram type on the first line.",
                    -1, "parse resolved to the Empty degrade target for non-blank input"));
            }
            // A body the author WROTE that produced no nodes and no edges is not a success (plan
            // 650d6425). The SVG is unchanged (it is the same empty canvas `render` bakes); only
            // the verdict on top of it changes, from "Rendered successfully." to a named degrade.
            Diagnostics emptied = emptiedGraphDiagnostics(ir, dsl);
            if (emptied != null) {
                return new RenderResult(svg, emptied);
            }
            Diagnostics ok = successfulDiagnostics(ir, dsl, math, pieMathFallbacks, "Rendered successfully.");
            if (options.lintOverlap()) {
                ok = withOverlapLint(ok, laid);
            }
            return new RenderResult(svg, ok);
        } catch (RuntimeException | StackOverflowError e) {
            // Mirror render's last-resort guard (returns INERT_SHELL) and additionally classify from
            // the caught throwable + the stage it escaped. OutOfMemoryError stays UN-caught here too.
            return new RenderResult(INERT_SHELL, classifyFailure(stage, e));
        }
    }

    /// One post-render caveat policy for static bakes and both successful frame-deck paths. The
    /// existing typed IR and parser censuses identify losses; diagnostic prose is never parsed to
    /// decide their kind. Preserve the composition order and source line, then append emission-time
    /// fragment/font caveats so no note shadows another. Consumers such as the CLI can keep gating
    /// ANY nonblank OK detail with their documented opt-in --strict policy.
    ///
    /// Call only after the output and consumer-budget gates succeed. Failure diagnostics retain
    /// their own outcome/detail instead of being softened into an OK caveat. The base message lets
    /// a clean single-frame deck retain its existing explanation without changing static messages.
    private static Diagnostics successfulDiagnostics(Diagram ir, String dsl,
            com.sirentide.api.MathFragmentRenderer math, java.util.List<String> pieMathFallbacks,
            String baseMessage) {
        Diagnostics ok = labelDropCaveat(ir, math, pieMathFallbacks);
        if (ok == null) {
            ok = new Diagnostics(Outcome.OK, STAGE_EMIT, baseMessage, -1, "");
        }
        Diagnostics rows = xyNumericRowCaveat(ir, dsl, ok);
        if (rows != null) {
            ok = rows;
        }
        Diagnostics dropped = droppedStatementCaveat(ir, dsl, ok);
        if (dropped != null) {
            ok = dropped;
        }
        Diagnostics graph = graphStatementCaveat(ir, dsl, ok);
        if (graph != null) {
            ok = graph;
        }
        Diagnostics heat = heatmapInputCaveat(ir, dsl, ok);
        if (heat != null) {
            ok = heat;
        }
        return withFontCoverageCaveat(withShortenedLabels(ok));
    }

    private static Diagnostics withShortenedLabels(Diagnostics base) {
        var surfaces = com.sirentide.font.EmittedText.shortenedLabels();
        if (surfaces.isEmpty()) {
            return base;
        }
        String labels = surfaces.stream().map(com.sirentide.font.EmittedText.ShortenedLabel::description)
            .collect(java.util.stream.Collectors.joining(", "));
        String detail = "shortened layout labels: " + labels;
        return new Diagnostics(Outcome.OK, base.stage(),
            base.message() + " Note: the diagram shortened text to fit: " + labels + ".",
            base.line(), base.detail().isEmpty() ? detail : base.detail() + "; " + detail);
    }

    /// The cap on how many distinct out-of-coverage code points a coverage caveat names (plan
    /// 933eed50 F1) — bounds the diagnostic message on a label full of unsupported glyphs, mirroring
    /// the parser's cap discipline. Ten is plenty to make the boundary concrete without a runaway note.
    private static final int MAX_UNCOVERED_REPORTED = 10;

    /// Build the OK-outcome {@link Diagnostics} for a successful bake, RIDING a non-fatal COVERAGE
    /// caveat when the EMITTED TEXT contains code points the bundled label font cannot render (plan
    /// 933eed50 F1; Marlow sirentide/706 Finding 1; sirentide/712 HIGH 1). The bake itself is
    /// UNCHANGED — geometry, byte output, the OK classification all hold; an out-of-coverage code
    /// point still bakes exactly as today (a .notdef tofu box). This only turns that
    /// previously-SILENT fallback into a nameable signal: the caveat is appended to the
    /// author-facing `message` and the offending `U+XXXX` code points listed in `detail`.
    ///
    /// The scanned corpus is {@link com.sirentide.font.EmittedText#collected()} — the exact text
    /// runs {@link com.sirentide.font.FontMetrics#textPathD} baked during THIS armed diagnostics
    /// run, tapped at the single glyph-emission funnel. Ground truth by construction (712 HIGH 1):
    /// layout-time ellipsization truncates BEFORE the tap (a truncated-away code point produces no
    /// signal), a FragmentGuard-degraded math run passes THROUGH the tap (its tofu is named), live
    /// math fragments bypass it (their glyphs come from the fragment, not the bundled font), and
    /// comments/`accDescr`/syntax never reach it at all. This replaces the deleted RenderedLabels
    /// pre-layout IR walk, which could not see any of those emission-time facts and whose sealed
    /// type switch could not catch a new label FIELD or transform inside an existing layout.
    /// When every emitted code point is in coverage the result is byte-for-byte the old
    /// {@code Diagnostics(OK, stage, baseMessage, -1, "")} — a pure-Latin label produces NO
    /// signal. `line` stays -1 (a coverage caveat spans the whole label set, not one line).
    /// Never throws (the corpus is a String already in hand; nothing here can crash a healthy render).
    private static Diagnostics okDiagnostics(String stage, String baseMessage) {
        return withFontCoverageCaveat(new Diagnostics(Outcome.OK, stage, baseMessage, -1, ""));
    }

    /// The ONE carrier for the coverage caveat: appends it to ANY OK diagnostics, so a richer OK
    /// (the pie dropped-label caveat) keeps the font note instead of shadowing it. Message text and
    /// detail are appended; a second detail joins with "; ".
    private static Diagnostics withFontCoverageCaveat(Diagnostics ok) {
        // The fragment-guard caveat rides the same carrier, FIRST: a refused fragment bakes as raw
        // text, and any tofu in that text is what the coverage note then names.
        ok = withFragmentGuardCaveat(ok);
        String rendered = com.sirentide.font.EmittedText.collected();
        java.util.List<Integer> uncovered = rendered.isEmpty() ? java.util.List.of()
            : com.sirentide.font.FontMetrics.bundled()
                .uncoveredCodePoints(rendered, MAX_UNCOVERED_REPORTED);
        if (uncovered.isEmpty()) {
            return ok;
        }
        StringBuilder points = new StringBuilder();
        for (int cp : uncovered) {
            if (points.length() > 0) {
                points.append(", ");
            }
            points.append(String.format("U+%04X", cp));
        }
        String caveat = " Note: " + uncovered.size() + " code point"
            + (uncovered.size() == 1 ? "" : "s")
            + " in the rendered text fall outside the bundled STIX Two Math font (Latin + math) and "
            + "bake as boxes: " + points + ". Non-Latin scripts and emoji are not covered.";
        String coverageDetail = "out-of-coverage code points: " + points;
        return new Diagnostics(Outcome.OK, ok.stage(), ok.message() + caveat, ok.line(),
            ok.detail().isEmpty() ? coverageDetail : ok.detail() + "; " + coverageDetail);
    }

    /// How many refused fragments a fragment-guard caveat lists in `detail` before summarising.
    private static final int MAX_REFUSALS_REPORTED = 10;

    /// Append the fragment-guard caveat (plan 43fd0785 acceptance 1) to an OK diagnostics when a
    /// math fragment was refused at the seam during THIS armed render: the run baked as its raw
    /// `$...$` source, and this names how many (one per label, however many times the layout
    /// measured it), by reason class, with each refused fragment's length. NEVER the fragment
    /// text: a {@link MathFragmentRenderer} is foreign code, so its output is treated as
    /// attacker-controlled and is not echoed into a message. No refusal returns `ok` unchanged,
    /// byte for byte.
    private static Diagnostics withFragmentGuardCaveat(Diagnostics ok) {
        java.util.List<com.sirentide.contract.FragmentGuard.Refused> refused =
            com.sirentide.contract.FragmentGuard.Refusals.collected();
        if (refused.isEmpty()) {
            return ok;
        }
        StringBuilder byReason = new StringBuilder();
        for (com.sirentide.contract.FragmentGuard.Refusal r
                : com.sirentide.contract.FragmentGuard.Refusal.values()) {
            long n = refused.stream().filter(x -> x.reason() == r).count();
            if (n > 0) {
                byReason.append(byReason.length() > 0 ? ", " : "").append(r.wire()).append(" x").append(n);
            }
        }
        String note = " Note: " + refused.size() + " math fragment"
            + (refused.size() == 1 ? "" : "s")
            + " failed the fragment guard and bake as raw $...$ source text (" + byReason + ").";
        StringBuilder listed = new StringBuilder("fragment guard refused: ");
        int shown = Math.min(refused.size(), MAX_REFUSALS_REPORTED);
        for (int i = 0; i < shown; i++) {
            com.sirentide.contract.FragmentGuard.Refused x = refused.get(i);
            listed.append(i > 0 ? "; " : "").append(x.reason().wire())
                .append(" (").append(x.length()).append(" chars)");
        }
        int more = refused.size() - shown;
        if (more > 0) {
            listed.append("; and ").append(more).append(" more");
        }
        return new Diagnostics(ok.outcome(), ok.stage(), ok.message() + note, ok.line(),
            ok.detail().isEmpty() ? listed.toString() : ok.detail() + "; " + listed);
    }

    /// How many overlapping pairs an overlap-lint caveat names before summarising the rest.
    private static final int MAX_OVERLAPS_REPORTED = 10;

    /// The opt-in overlap lint's carrier (reached ONLY when {@link RenderOptions#lintOverlap()} is
    /// set): appends the findings to an OK diagnostics the same way the other OK caveats compose, so it
    /// never shadows one. No findings returns `ok` unchanged.
    private static Diagnostics withOverlapLint(Diagnostics ok, LaidOut laid) {
        java.util.List<com.sirentide.layout.OverlapLint.Finding> found =
            com.sirentide.layout.OverlapLint.findings(laid);
        if (found.isEmpty()) {
            return ok;
        }
        java.util.List<String> named = new java.util.ArrayList<>();
        for (int i = 0; i < Math.min(found.size(), MAX_OVERLAPS_REPORTED); i++) {
            named.add(found.get(i).describe());
        }
        int more = found.size() - named.size();
        String lintDetail = "text overlap: " + String.join("; ", named)
            + (more > 0 ? "; and " + more + " more" : "");
        String note = " Lint: " + found.size() + " pair" + (found.size() == 1 ? "" : "s")
            + " of text runs in different elements overlap.";
        return new Diagnostics(ok.outcome(), ok.stage(), ok.message() + note, ok.line(),
            ok.detail().isEmpty() ? lintDetail : ok.detail() + "; " + lintDetail);
    }

    /// Maps a throwable caught by the bake guard — plus the pipeline stage it escaped — to a
    /// {@link Diagnostics}. Named layout-work and emitter output caps are KNOWN bounded degrades
    /// ({@link Outcome#OUTPUT_CAP_EXCEEDED}), NOT renderer bugs. A throwable from parse is a
    /// PARSE_ERROR (the hand-written parser is designed not to throw, so this is defensive);
    /// anything unexpected from layout/emit is a {@link Outcome#RENDER_BUG}, localized by stage.
    private static Diagnostics classifyFailure(String stage, Throwable e) {
        String msg = e.getMessage();
        String detail = e.getClass().getSimpleName() + (msg != null ? ": " + msg : "");
        // Keyed on the exception TYPE, deliberately, while the branches below key on message
        // substrings. A substring match is a stringly-typed contract that breaks silently when
        // wording changes; LabelMarkupException carries labelId and tag as TYPED fields, so the
        // diagnostic is composed from structure rather than re-parsed out of prose.
        if (e instanceof com.sirentide.parse.LabelMarkupException lme) {
            return new Diagnostics(Outcome.PARSE_ERROR, STAGE_PARSE,
                "The label " + lme.labelId() + " contains unsupported markup " + lme.tag()
                    + ", so the diagram degraded to the empty shell. Sirentide renders label text "
                    + "literally and does not interpret HTML — remove the tag, or use a literal "
                    + "comparison like `a < b`, which stays legal.",
                -1, detail);
        }
        if (STAGE_LAYOUT.equals(stage) && msg != null && msg.contains("MAX_SEQUENCE_NOTES")) {
            return new Diagnostics(Outcome.OUTPUT_CAP_EXCEEDED, STAGE_LAYOUT,
                "The sequence exceeded the " + Sequence.MAX_NOTES
                    + "-note sequence-note cap, so it degraded to the empty shell. Reduce the "
                    + "number of sequence notes.",
                -1, detail);
        }
        if (STAGE_LAYOUT.equals(stage) && msg != null && msg.contains("MAX_LAYOUT_WORK")) {
            return new Diagnostics(Outcome.OUTPUT_CAP_EXCEEDED, STAGE_LAYOUT,
                "The diagram exceeded the deterministic layout-work budget, so it degraded to the "
                    + "empty shell. Reduce the number of rows or annotations.",
                -1, detail);
        }
        if (STAGE_LAYOUT.equals(stage) && msg != null && msg.contains("MAX_ROOT_SYSTEM_WORK")) {
            return new Diagnostics(Outcome.OUTPUT_CAP_EXCEEDED, STAGE_LAYOUT,
                "The root-system projection exceeded its deterministic rank/root/work budget, so it "
                    + "degraded to the empty shell. Use a smaller finite type.",
                -1, detail);
        }
        if (STAGE_EMIT.equals(stage) && msg != null && msg.contains("MAX_OUTPUT_BYTES")) {
            return new Diagnostics(Outcome.OUTPUT_CAP_EXCEEDED, STAGE_EMIT,
                "The baked SVG exceeded the " + MAX_OUTPUT_BYTES + "-byte output cap, so it degraded "
                    + "to the empty shell. Reduce the number of rows/nodes or the label sizes.",
                -1, detail);
        }
        if (STAGE_PARSE.equals(stage)) {
            return new Diagnostics(Outcome.PARSE_ERROR, STAGE_PARSE,
                "The diagram source could not be parsed, so it degraded to the empty shell. Check the "
                    + "syntax on the first line.",
                -1, detail);
        }
        return new Diagnostics(Outcome.RENDER_BUG, stage,
            "The renderer hit an unexpected failure during " + stage + ", so it degraded to the empty "
                + "shell. This is a renderer bug, not a problem with your diagram — please report it.",
            -1, detail);
    }

    /// The EMPTIED-DIAGRAM degrade (plan 650d6425): a flowchart whose author-written body produced
    /// ZERO nodes and ZERO edges. Returns `null` — i.e. leaves the verdict alone — for every other
    /// diagram and for a body that is genuinely empty.
    ///
    /// THE DEFECT. `flowchart TD` + `A <--> B` renders an empty picture and used to report
    /// `OK / "Rendered successfully."`. The DROP is correct (a bidirectional arrow is unsupported;
    /// dropping the line kills the `A <` phantom node the old parser minted). The VERDICT was not:
    /// the author wrote a two-node diagram, watched it vanish, and was told it succeeded.
    ///
    /// THE TRIGGER IS NON-EMPTY-BODY-YIELDS-EMPTY-GRAPH, NEVER MERELY EMPTY-GRAPH. A genuinely
    /// empty body — `flowchart TD` alone, a blank source, whitespace — is LEGITIMATELY empty and
    /// keeps its OK. That distinction cannot be made from the IR or the SVG: both inputs produce
    /// the same zero-node Flowchart and the same 174-byte canvas. It can only be made from the
    /// SOURCE, which is why {@link com.sirentide.parse.DslParser#flowchartBodyCensus} exists and
    /// why it counts statements from inside the real parse walk.
    ///
    /// Vocabulary is REUSED, not invented: a recognized-but-unsupported construct (the
    /// bidirectional arrow) reports on the existing {@link Outcome#UNSUPPORTED_CONSTRUCT} channel
    /// with the offending 1-based physical line; an unparseable statement, or a body that declared
    /// nothing renderable at all, reports {@link Outcome#PARSE_ERROR}. Both classify at
    /// `stage` `"parse"` — the point where the content was lost.
    ///
    /// SCOPE, stated plainly: FLOWCHART only, because "0 nodes and 0 edges" is that type's own
    /// vocabulary and the flowchart body census is the only drop census the parser exposes. Other
    /// types can also render an empty scene from a written body (a pie whose rows are all
    /// malformed, a class diagram with no parsed classes); those are the SAME defect class and are
    /// NOT closed here.
    /// The OK CAVEAT for a body that rendered but LOST a statement (plan 66572bcd; ruling
    /// sirentide/923 Correction 2 — "the line drops, the diagram renders, the drop is NAMED").
    ///
    /// {@link #emptiedGraphDiagnostics} is the all-or-nothing half of this: it speaks only when a
    /// body drops to zero nodes AND zero edges. A body that drops ONE statement and still renders
    /// six others was reported "Rendered successfully." with no mention of the loss — the author
    /// watched a line vanish and the verdict said nothing. That is the same silence the empty-graph
    /// work closed, one case narrower.
    ///
    /// Rides Outcome.OK deliberately, composing with the pie and font-coverage caveats: the SVG is
    /// real content and the render genuinely succeeded. Only the verdict on top of it gets richer.
    /// Line-SCOPED, never the inert shell — a diagram must not go blank because one line was
    /// unreadable, which is what routing this through UNSUPPORTED_CONSTRUCT would have bought.
    ///
    /// Returns null when nothing dropped, or when the emptied-graph gate above already owns the
    /// verdict (that path is strictly louder and must not be shadowed by a caveat).
    private static Diagnostics droppedStatementCaveat(Diagram ir, String dsl, Diagnostics base) {
        if (!(ir instanceof Flowchart fc) || (fc.nodes().isEmpty() && fc.edges().isEmpty())) {
            return null;   // not a flowchart, or the louder emptied-graph gate owns it
        }
        com.sirentide.parse.DslParser.FlowchartBodyCensus census =
            com.sirentide.parse.DslParser.flowchartBodyCensus(dsl);
        if (census == null) {
            return null;
        }
        if (census.dropped().isEmpty()) {
            return graphInputCaveat("flowchart", census.alterations(), base);
        }
        com.sirentide.parse.DslParser.DroppedStatement first = census.dropped().get(0);
        String count = census.droppedTotal() == 1 ? "1 statement was"
            : census.droppedTotal() + " statements were";
        StringBuilder detail = new StringBuilder("dropped statement(s): ")
            .append(census.droppedTotal());
        for (com.sirentide.parse.DslParser.DroppedStatement d : census.dropped()) {
            detail.append("; line ").append(d.line()).append(": ").append(d.text());
        }
        if (census.droppedTotal() > census.dropped().size()) {
            detail.append("; (")
                .append(census.droppedTotal() - census.dropped().size())
                .append(" more not listed)");
        }
        String caveat = " Note: " + count + " dropped from this body and did not render; line "
            + first.line() + " uses " + first.reason() + ".";
        Diagnostics dropped = new Diagnostics(Outcome.OK, base.stage(), base.message() + caveat, first.line(),
            base.detail().isEmpty() ? detail.toString() : base.detail() + "; " + detail);
        Diagnostics combined = graphInputCaveat("flowchart", census.alterations(), dropped);
        return combined == null ? dropped : combined;
    }

    /// The OK CAVEAT for a heatmap whose extension directives (plan f4d69e44) were MALFORMED: a
    /// bad `ramp:` stop, a rejected `bins:` token, an unknown `hide:` target, a bad `palette:`
    /// colour or nameless/duplicate entry, or a categorical cell naming no category. Each of those
    /// falls back to a default and never fails the bake, which is right, but until this caveat the
    /// fallback was SILENT: "Rendered successfully.", exit 0, and nothing `--strict` could gate.
    ///
    /// Same shape as {@link #droppedStatementCaveat}: Outcome.OK (the SVG is real and is what /docs
    /// serves), line-scoped to the first issue, every listed issue in {@code detail} as
    /// `line N: <directive>: <what was rejected>`, composing after the earlier OK caveats. Returns
    /// null for any non-heatmap, and for a heatmap whose inputs were all valid — so a source using
    /// none of the extensions, or using them correctly, keeps its exact pre-existing diagnostics.
    private static Diagnostics heatmapInputCaveat(Diagram ir, String dsl, Diagnostics base) {
        if (!(ir instanceof com.sirentide.ir.Heatmap)) {
            return null;
        }
        com.sirentide.parse.DslParser.HeatmapIssues issues =
            com.sirentide.parse.DslParser.heatmapIssues(dsl);
        if (issues == null || issues.total() == 0 || issues.listed().isEmpty()) {
            return null;
        }
        com.sirentide.parse.DslParser.HeatmapIssue first = issues.listed().get(0);
        StringBuilder detail = new StringBuilder("heatmap input issue(s): ").append(issues.total());
        for (com.sirentide.parse.DslParser.HeatmapIssue h : issues.listed()) {
            detail.append("; line ").append(h.line()).append(": ").append(h.text());
        }
        if (issues.total() > issues.listed().size()) {
            detail.append("; (").append(issues.total() - issues.listed().size()).append(" more not listed)");
        }
        String count = issues.total() == 1 ? "1 heatmap input was" : issues.total() + " heatmap inputs were";
        String caveat = " Note: " + count + " malformed and fell back to a default; the first is on line "
            + first.line() + ".";
        return new Diagnostics(Outcome.OK, base.stage(), base.message() + caveat,
            base.line() > 0 ? base.line() : first.line(),
            base.detail().isEmpty() ? detail.toString() : base.detail() + "; " + detail);
    }

    /// The OK CAVEAT for a NUMERIC-x xychart row the parse could not draw as written (plan c880b12e,
    /// numeric-x slice): a non-numeric or non-finite value, a repeated or out-of-order x on a line, a
    /// row short of or past the series count, and the rest of the list in {@link
    /// com.sirentide.ir.XyChart}'s class note. Same shape as {@link #droppedStatementCaveat}: Outcome
    /// stays OK and the SVG is unchanged, the message names the count and the first row's line and
    /// problem, `line` is that row's 1-based physical line, and the detail lists each row (bounded,
    /// with the overflow counted), so `--strict` fails on it. Null for any other diagram, and for a
    /// numeric chart whose every row drew as written.
    private static Diagnostics xyNumericRowCaveat(Diagram ir, String dsl, Diagnostics base) {
        if (!(ir instanceof XyChart chart) || chart.xValues() == null) {
            return null;
        }
        com.sirentide.parse.DslParser.XyNumericCensus census =
            com.sirentide.parse.DslParser.xyNumericCensus(dsl);
        if (census == null || census.total() == 0) {
            return null;
        }
        com.sirentide.parse.DslParser.XyRowIssue first = census.issues().get(0);
        StringBuilder detail = new StringBuilder("xychart numeric row issue(s): ").append(census.total());
        for (com.sirentide.parse.DslParser.XyRowIssue r : census.issues()) {
            detail.append("; line ").append(r.line()).append(": ").append(r.text()).append(" -- ")
                .append(r.issue());
        }
        if (census.total() > census.issues().size()) {
            detail.append("; (").append(census.total() - census.issues().size()).append(" more not listed)");
        }
        String count = census.total() == 1 ? "1 numeric xychart row was"
            : census.total() + " numeric xychart rows were";
        String caveat = " Note: " + count + " not drawn as written; line " + first.line() + " "
            + first.issue() + ".";
        return new Diagnostics(Outcome.OK, base.stage(), base.message() + caveat, first.line(),
            base.detail().isEmpty() ? detail.toString() : base.detail() + "; " + detail);
    }

    private static Diagnostics graphStatementCaveat(Diagram ir, String dsl, Diagnostics base) {
        if (!(ir instanceof Sequence) && !(ir instanceof StateDiagram)) {
            return null;
        }
        String diagramType = ir instanceof Sequence ? "sequence" : "state";
        return graphInputCaveat(diagramType, com.sirentide.parse.DslParser.graphStatementLosses(dsl), base);
    }

    private static Diagnostics graphInputCaveat(String diagramType,
            com.sirentide.parse.DslParser.StatementLosses losses, Diagnostics base) {
        if (losses == null || losses.total() == 0) {
            return null;
        }
        var first = losses.sample().getFirst();
        String detail = describeGraphLosses(diagramType, losses);
        int line = base.line() < 0 ? first.line() : Math.min(base.line(), first.line());
        return new Diagnostics(Outcome.OK, base.stage(), base.message() + " Note: line "
            + first.line() + " has a " + diagramType + " input issue (" + first.reason() + ").", line,
            base.detail().isEmpty() ? detail : base.detail() + "; " + detail);
    }

    private static String describeGraphLosses(String diagramType,
            com.sirentide.parse.DslParser.StatementLosses losses) {
        StringBuilder detail = new StringBuilder(diagramType).append(" input issue(s): ").append(losses.total());
        for (var issue : losses.sample()) {
            detail.append("; line ").append(issue.line()).append(": ").append(issue.text())
                .append(" -- ").append(issue.reason());
        }
        int omitted = losses.total() - losses.sample().size();
        if (omitted > 0) {
            detail.append("; (").append(omitted).append(" more not listed)");
        }
        return detail.toString();
    }

    private static Diagnostics emptiedGraphDiagnostics(Diagram ir, String dsl) {
        if (!(ir instanceof Flowchart fc) || !fc.nodes().isEmpty() || !fc.edges().isEmpty()) {
            return null;
        }
        com.sirentide.parse.DslParser.FlowchartBodyCensus census =
            com.sirentide.parse.DslParser.flowchartBodyCensus(dsl);
        if (census == null || census.statements() == 0) {
            return null;   // THE CONTROL: a genuinely empty body is legitimately empty → OK stands
        }
        String wrote = census.statements() == 1
            ? "1 statement" : census.statements() + " statements";
        if (census.dropped().isEmpty()) {
            // Nothing was DROPPED, yet nothing was declared either — every statement was a
            // directive, an empty `subgraph`, or otherwise contributed no node and no edge.
            String detail = "emptied flowchart: " + census.statements() + " body statement(s), 0 dropped, "
                + "0 nodes, 0 edges";
            if (census.alterations().total() > 0) {
                detail += "; " + describeGraphLosses("flowchart", census.alterations());
            }
            return new Diagnostics(Outcome.PARSE_ERROR, STAGE_PARSE,
                "This flowchart's body has " + wrote + " but declared no nodes and no edges, so the "
                    + "diagram rendered empty. Add at least one node or edge statement (for example "
                    + "`A[Start] --> B[End]`).",
                census.firstStatementLine(), detail);
        }
        com.sirentide.parse.DslParser.DroppedStatement first = census.dropped().get(0);
        StringBuilder detail = new StringBuilder("emptied flowchart: ")
            .append(census.statements()).append(" body statement(s), ")
            .append(census.droppedTotal()).append(" dropped, 0 nodes, 0 edges");
        for (com.sirentide.parse.DslParser.DroppedStatement d : census.dropped()) {
            detail.append("; line ").append(d.line()).append(": ").append(d.text());
        }
        if (census.droppedTotal() > census.dropped().size()) {
            detail.append("; (")
                .append(census.droppedTotal() - census.dropped().size())
                .append(" more not listed)");
        }
        // Counted, not characterized: the other drops may have fired for other reasons, and this
        // sentence must not claim otherwise.
        String others = census.droppedTotal() == 1 ? ""
            : " " + census.droppedTotal() + " of this body's statements were dropped in all.";
        return new Diagnostics(
            first.unsupported() ? Outcome.UNSUPPORTED_CONSTRUCT : Outcome.PARSE_ERROR,
            STAGE_PARSE,
            "This flowchart's body has " + wrote + " but produced no nodes and no edges, so the "
                + "diagram rendered empty: line " + first.line() + " uses " + first.reason()
                + ", so that whole statement was dropped." + others,
            first.line(), detail.toString());
    }

    /// A SUCCESS-with-caveat diagnostic for a pie whose thin-slice OUTSIDE label(s) had no room and
    /// were silently dropped (a coloured wedge with no visible name). Returns {@code null} for any
    /// other diagram, or a pie that dropped nothing. The SVG itself is unchanged — this only turns a
    /// silent geometry outcome into a named signal that points the author at `pie legend`. Outcome
    /// stays {@link Outcome#OK} (the bake succeeded); only the message/detail carry the caveat.
    ///
    /// XYCHART (plan c880b12e): the same silent-geometry outcome exists for x-axis category labels. A
    /// label wider than its column slot is ellipsized, and when not even the ellipsis fits it draws
    /// NOTHING; Fixpoint's showcase audit (sirentide/1118) found the Barker chart losing 15 of 25 lag
    /// labels with `--strict` exiting 0. Named here the same way, from
    /// {@link com.sirentide.layout.XyChartLayout#categoryLabelLosses}: dropped labels and shortened
    /// labels, each listed. Same Outcome.OK and an unchanged SVG; the CLI's `--strict` already fails on
    /// any caveat detail, so this is what makes a lost label gate CI.
    ///
    /// `math` is the renderer the layout ran with (null in the default bake). The xychart loss pass
    /// needs it because whether a `$…$` label CAN be lost depends on it: typeset labels are never
    /// ellipsized, raw-text ones are (it routes on it without typesetting again; see
    /// categoryLabelLosses). The pie replay does not: its thin-slice outside labels are
    /// ellipsized as plain text with or without a renderer.
    ///
    /// `pieMathFallbacks` is the list the bake's own pie layout recorded (plan 262a35f4, Sirentide
    /// 1509 and 1519): the labels whose math it baked as plain text, in slice order. It is reported
    /// as it is, never re-derived: a second measurement could get a different fragment from the
    /// renderer, and a second copy of the geometry could round differently, and either would make the
    /// caveat describe a bake that did not happen.
    private static Diagnostics labelDropCaveat(Diagram ir, com.sirentide.api.MathFragmentRenderer math,
                                               java.util.List<String> pieMathFallbacks) {
        if (ir instanceof com.sirentide.ir.XyChart chart) {
            return xyLabelCaveat(chart, math);
        }
        if (!(ir instanceof Pie pie)) {
            return null;
        }
        java.util.List<String> dropped = com.sirentide.layout.PieLayout.droppedOutsideLabels(pie);
        java.util.List<String> unfit = pieMathFallbacks == null ? java.util.List.of() : pieMathFallbacks;
        if (dropped.isEmpty() && unfit.isEmpty()) {
            return null;
        }
        String msg = "";
        String detail = "";
        if (!dropped.isEmpty()) {
            boolean one = dropped.size() == 1;
            msg = "Rendered, but " + dropped.size() + " thin-slice label" + (one ? "" : "s")
                + " had no room outside the pie and " + (one ? "was" : "were") + " dropped ("
                + String.join(", ", dropped) + "). Use `pie legend` to show every label in a side key.";
            detail = "pie outside-label drop: " + String.join("; ", dropped);
        }
        if (!unfit.isEmpty()) {
            boolean one = unfit.size() == 1;
            String sentence = unfit.size() + " math label" + (one ? "" : "s")
                + " did not fit inside " + (one ? "its" : "their") + " slice and "
                + (one ? "was" : "were") + " baked as the plain label (" + String.join(", ", unfit)
                + "). Use a shorter formula or `pie legend`.";
            msg = msg.isEmpty() ? "Rendered, but " + sentence : msg + " Also, " + sentence;
            String d = "pie math-label fallback: " + String.join("; ", unfit);
            detail = detail.isEmpty() ? d : detail + "; " + d;
        }
        return new Diagnostics(Outcome.OK, STAGE_EMIT, msg, -1, detail);
    }

    private static Diagnostics xyLabelCaveat(com.sirentide.ir.XyChart chart,
                                             com.sirentide.api.MathFragmentRenderer math) {
        com.sirentide.layout.XyChartLayout.LabelLosses losses =
            com.sirentide.layout.XyChartLayout.categoryLabelLosses(chart, math);
        if (losses.isEmpty()) {
            return null;
        }
        StringBuilder msg = new StringBuilder("Rendered, but ");
        StringBuilder detail = new StringBuilder(chart.xValues() == null
            ? "xychart category-label drop:" : "xychart tick-label drop:");
        java.util.List<String> d = losses.dropped();
        java.util.List<String> s = losses.shortened();
        if (!d.isEmpty()) {
            msg.append(d.size()).append(" x-axis label").append(d.size() == 1 ? "" : "s")
                .append(" had no room in ").append(d.size() == 1 ? "its column" : "their columns")
                .append(" and ").append(d.size() == 1 ? "was" : "were").append(" dropped (")
                .append(String.join(", ", d)).append(")");
            detail.append(" dropped ").append(String.join("; ", d));
        }
        if (!s.isEmpty()) {
            msg.append(d.isEmpty() ? "" : ", and ").append(s.size()).append(" x-axis label")
                .append(s.size() == 1 ? " was" : "s were").append(" shortened to fit (")
                .append(String.join(", ", s)).append(")");
            detail.append(d.isEmpty() ? "" : ";").append(" shortened ").append(String.join("; ", s));
        }
        java.util.List<String> t = losses.droppedTicks();
        if (!t.isEmpty()) {
            msg.append(d.isEmpty() && s.isEmpty() ? "" : ", and ").append(t.size()).append(" axis tick label")
                .append(t.size() == 1 ? " had" : "s had").append(" no room and ")
                .append(t.size() == 1 ? "was" : "were").append(" dropped (").append(String.join(", ", t))
                .append(")");
            detail.append(d.isEmpty() && s.isEmpty() ? "" : ";").append(" dropped tick ")
                .append(String.join("; ", t));
        }
        msg.append(t.isEmpty() ? ". Use fewer categories or shorter labels." : ".");
        return new Diagnostics(Outcome.OK, STAGE_EMIT, msg.toString(), -1, detail.toString());
    }

    /// Dispatch to each diagram type's pure layout. Exhaustive over the sealed IR. Most layouts
    /// are handed `math`, but only those that call {@link com.sirentide.layout.MathLabel} route a
    /// `$…$` run in their labels through that seam (plan sirentide-math-in-all-label-types): pie,
    /// xychart, timeline, gantt, flowchart, sequence, state (via the flowchart layout), quadrant,
    /// classDiagram and erDiagram (mathblock hands its whole body to the renderer). The others
    /// accept and ignore it, or are not handed it, and bake a `$…$` run as plain glyphs. A `null`
    /// `math` is the plain-text degrade path for every type — byte-identical to the pre-feature bake.
    ///
    /// GLOBAL LAYOUT-WORK BUDGET (plan fe8c5bbc slice 2). This one seam — the switch every public
    /// entry point ({@link #render}, {@link #renderFrames}, and both `*WithDiagnostics` twins) routes
    /// through — is where {@link com.sirentide.layout.LayoutWorkBudget} is armed, so all 24 dispatch
    /// cases are covered without editing any layout class. It closes the gap {@link #MAX_OUTPUT_BYTES}
    /// structurally cannot: the emit cap can only fire once emit STARTS, i.e. after layout has already
    /// built and retained the whole shape list, so a blow-up DURING layout (a legal 14 KB flowchart
    /// retaining ~550k dash-piece {@link com.sirentide.layout.Line}s, every segment of it under the
    /// per-segment {@code MAX_DASH_PIECES} cap) reaches the emitter only as an OOM risk. Every budget
    /// weight is a lower bound on that shape's emitted bytes, so a breach PROVES the bake could not
    /// have fitted the 5 MB cap — the degrade target is the same inert shell either way, just reached
    /// before the retention. The breach throws the shared `MAX_LAYOUT_WORK` signal, so
    /// {@link #classifyFailure} already reports it as {@link Outcome#OUTPUT_CAP_EXCEEDED} at stage
    /// `layout`, never a RENDER_BUG. Save-and-restore scoping keeps a re-entrant
    /// {@link MathFragmentRenderer} callback's nested bake from clobbering this one's budget.
    private static LaidOut layout(Diagram ir, com.sirentide.api.MathFragmentRenderer math) {
        return layout(ir, math, null);
    }

    /// As {@link #layout(Diagram, MathFragmentRenderer)}, and collects the pie's math-label
    /// fallback decisions into `pieMathFallbacks` (when non-null) as the layout makes them (plan
    /// 262a35f4, Sirentide 1509 and 1519). The diagnostics paths pass a list and report it, so the
    /// caveat names exactly the labels the returned bake fell back on.
    private static LaidOut layout(Diagram ir, com.sirentide.api.MathFragmentRenderer math,
                                  java.util.List<String> pieMathFallbacks) {
        com.sirentide.layout.LayoutWorkBudget.Scope displaced =
            com.sirentide.layout.LayoutWorkBudget.enterLayout();
        try {
            return dispatchLayout(ir, math, pieMathFallbacks);
        } finally {
            com.sirentide.layout.LayoutWorkBudget.exitLayout(displaced);
        }
    }

    /// The dispatch itself, budget-free — see {@link #layout(Diagram, MathFragmentRenderer)} for the
    /// scoping. Split out so the arm/disarm bracket cannot be accidentally bypassed by a new case.
    private static LaidOut dispatchLayout(Diagram ir, com.sirentide.api.MathFragmentRenderer math,
                                          java.util.List<String> pieMathFallbacks) {
        return switch (ir) {
            case Pie pie -> PieLayout.layout(pie, math, pieMathFallbacks);
            case XyChart chart -> XyChartLayout.layout(chart, math);
            case Timeline tl -> TimelineLayout.layout(tl, math);
            case Gantt gantt -> GanttLayout.layout(gantt, math);
            case Flowchart fc -> FlowchartLayout.layout(fc, math);
            case Sequence s -> SequenceLayout.layout(s, math);
            case StateDiagram sd -> StateDiagramLayout.layout(sd, math);
            case QuadrantChart q -> QuadrantChartLayout.layout(q, math);
            case com.sirentide.ir.Matrix mx -> com.sirentide.layout.MatrixLayout.layout(mx, math);
            // A continuous-score grid: matrix's frame with ramp-interpolated 0..1 cells + a legend.
            case com.sirentide.ir.Heatmap hm -> com.sirentide.layout.HeatmapLayout.layout(hm, math);
            case com.sirentide.ir.ClassDiagram cd -> com.sirentide.layout.ClassDiagramLayout.layout(cd, math);
            case com.sirentide.ir.ErDiagram er -> com.sirentide.layout.ErDiagramLayout.layout(er, math);
            // A standalone display-math block bakes its whole body full-size through `math`; a null
            // renderer degrades to the raw LaTeX source as plain-text glyphs (never throws).
            case com.sirentide.ir.MathBlock mb -> com.sirentide.layout.MathBlockLayout.layout(mb, math);
            // A git commit graph: lanes per branch, dots per commit, elbow branch/merge connectors.
            case com.sirentide.ir.GitGraph gg -> com.sirentide.layout.GitGraphLayout.layout(gg, math);
            // A user-journey satisfaction map: tasks along x, score on a 1..5 y-axis, a connecting
            // line, section-header brackets, and per-task actor labels.
            case com.sirentide.ir.Journey j -> com.sirentide.layout.JourneyLayout.layout(j, math);
            // A mindmap: an indentation-defined hierarchy tree, laid out left→right by depth with
            // parent nodes centred on their children and elbow parent→child connectors.
            case com.sirentide.ir.Mindmap m -> com.sirentide.layout.MindmapLayout.layout(m, math);
            // A sankey: weighted flows between nodes placed in depth columns, each flow a filled band
            // whose width tracks its value.
            case com.sirentide.ir.Sankey s -> com.sirentide.layout.SankeyLayout.layout(s, math);
            // A continued-fraction snake graph: the canonical Çanakçı–Schiffler square snake — a strip
            // of sum(a_i) − 1 unit tiles whose sign-sequence turns encode the partial quotients.
            case com.sirentide.ir.Snake sn -> com.sirentide.layout.SnakeGraphLayout.layout(sn, math);
            // A tensor-network (Penrose) diagram: a horizontal MPS/MPO chain of tensor cores with bond
            // edges + dangling physical legs. No `$…$` labels in this slice, so `math` is unused here.
            case com.sirentide.ir.TensorNetwork tn ->
                com.sirentide.layout.TensorNetworkLayout.layout(tn);
            // A Young diagram: a partition drawn as left-justified rows of unit boxes (English convention).
            case com.sirentide.ir.YoungDiagram yd -> com.sirentide.layout.YoungDiagramLayout.layout(yd, math);
            // A classical knot diagram: one closed curve with transverse crossings (unknot / trefoil /
            // figure8), the under strand broken at each crossing. No `$…$` labels here.
            case com.sirentide.ir.Knot kn -> com.sirentide.layout.KnotDiagramLayout.layout(kn, math);
            // A Dynkin diagram: the finite-type Lie-algebra classification — node discs on a baseline
            // (fork/branch nodes offset), 1/2/3 parallel bonds, an arrow on a multi-bond. No `$…$`
            // labels in this slice, so `math` is unused here.
            case com.sirentide.ir.Dynkin dk -> com.sirentide.layout.DynkinDiagramLayout.layout(dk);
            // A finite root system: deterministic Weyl-reflection closure followed by its exponent-1
            // Coxeter-plane (Petrie) projection, with guide rings and optional bounded minimal edges.
            case com.sirentide.ir.RootSystem rs -> com.sirentide.layout.RootSystemLayout.layout(rs);
            case Empty ignored -> LaidOut.of(0, 0);
        };
    }
}
