package com.sirentide.ir;

import java.util.List;
import java.util.Map;

/// A sequence diagram: actors across the top, each with a vertical lifeline, and time-ordered
/// {@link SeqMessage}s flowing between them (docs/DESIGN.md §M1 — the founding go/no-go
/// demonstrator). The SIXTH diagram type and mermaid's #2 most-used. M1 is the minimal linear form:
/// actor heads, lifelines, and arrowed labeled messages laid out by pure grid arithmetic (no graph
/// solve). FOLLOW-UP (M2): activation bars, alt/loop/par frames, bottom actor boxes.
///
/// `actors` are in first-seen declaration order (both endpoints of every message register). `messages`
/// are in declaration order (top→down). `actorLabels` holds display names from participant
/// declarations. Messages, notes, and lifecycles keep referring to the stable actor ids. `textColor` fills typeset math MESSAGE labels (they sit on
/// the page background) and a plain message label with no readable outline — defaults to
/// `currentColor` so they inherit the host page's text colour (legible on light AND dark). A
/// plain-text message label does NOT use it: it sits on its own backing plate in fixed dark ink
/// whatever `textColor` is (`#hex`, `currentColor` or `none`), so it reads on any page (Sirentide
/// plan 3e1104cf). Actor-HEAD labels no longer use `textColor`: they contrast against the head box
/// fill so they stay legible on any theme.
///
/// `nodeColor` is the header `nodecolor=#hex` actor-head fill — a canonical `#rrggbb`, or `null` for
/// the built-in `#dbe4ff` (per-actor colours are a follow-up; no actor-decl syntax exists yet).
///
/// `bodyHadContent` distinguishes a genuinely EMPTY diagram (a bare `sequence` header, no body — an
/// intentional blank canvas) from an ERROR (a non-empty body where every line was malformed → zero
/// actors). The former stays a minimal blank canvas; the latter degrades VISIBLY (layout draws a
/// `sequence: no messages parsed` glyph-run) so a mistyped diagram never renders as silent nothing.
///
/// `blocks` are the labeled `alt`/`loop`/`par` FRAME blocks (M2) wrapping runs of messages by index
/// range (see {@link SeqBlock}). EMPTY for the legacy actor+message path, so a block-free sequence
/// lays out and bakes BYTE-IDENTICALLY to before (the block emission is skipped when the list is
/// empty). Parse order; nesting is expressed via each block's `depth`, not the list order.
///
/// `notes` are the {@link SeqNote} annotation boxes and `lifecycles` are the {@link SeqLifecycle}
/// create/destroy events (M2 enrichment), both anchored into the flat message stream by `atMsg`.
/// EMPTY for the legacy path, so a sequence with no notes / create / destroy lays out and bakes
/// BYTE-IDENTICALLY to before (the note-box + lifeline-start/end + destroy-X emission is skipped when
/// both lists are empty). Parse (declaration) order. A normal, layout-accepted Sequence has at most
/// {@link #MAX_NOTES} notes. The parser may deliberately return exactly {@code MAX_NOTES + 1}: its
/// last note is the first valid excess note and the bounded count is the typed cap marker that layout
/// rejects before producing geometry. The parser never retains later notes past that marker.
public record Sequence(List<String> actors, List<SeqMessage> messages, String textColor,
                       String nodeColor, boolean bodyHadContent, List<SeqBlock> blocks,
                       List<SeqNote> notes, List<SeqLifecycle> lifecycles,
                       Map<String, String> actorLabels)
    implements Diagram {

    /// Shared parser/direct-layout bound for author-visible note bands. Counts through this value are
    /// accepted. The parser may construct exactly {@code MAX_NOTES + 1} only as the deliberate
    /// overflow marker described on {@link #notes()}; layout rejects any count above this bound before
    /// producing geometry. Kept on the IR type so the pure layout layer does not depend back on parser
    /// internals.
    public static final int MAX_NOTES = 10_000;

    public Sequence {
        actors = List.copyOf(actors);
        messages = List.copyOf(messages);
        blocks = List.copyOf(blocks);
        notes = List.copyOf(notes);
        lifecycles = List.copyOf(lifecycles);
        actorLabels = Map.copyOf(actorLabels);
        if (textColor == null) {
            textColor = "currentColor";
        }
    }

    /// Name shown for an actor. Routing continues to use its id.
    public String labelFor(String actor) {
        return actorLabels.getOrDefault(actor, actor);
    }

    public Sequence(List<String> actors, List<SeqMessage> messages, String textColor,
                    String nodeColor, boolean bodyHadContent, List<SeqBlock> blocks,
                    List<SeqNote> notes, List<SeqLifecycle> lifecycles) {
        this(actors, messages, textColor, nodeColor, bodyHadContent, blocks, notes, lifecycles,
            Map.of());
    }

    /// No notes / lifecycle events (empty lists) — keeps a caller supplying just up to `blocks`
    /// unchanged, and byte-identical to the pre-note path.
    public Sequence(List<String> actors, List<SeqMessage> messages, String textColor,
                    String nodeColor, boolean bodyHadContent, List<SeqBlock> blocks) {
        this(actors, messages, textColor, nodeColor, bodyHadContent, blocks, List.of(), List.of());
    }

    /// No blocks (empty frame list) — keeps a caller supplying just actors+messages+textColor+
    /// nodeColor+bodyHadContent unchanged, and byte-identical to the pre-block path.
    public Sequence(List<String> actors, List<SeqMessage> messages, String textColor,
                    String nodeColor, boolean bodyHadContent) {
        this(actors, messages, textColor, nodeColor, bodyHadContent, List.of());
    }

    /// No body-content signal (bodyHadContent=false) — keeps a caller supplying just
    /// actors+messages+textColor+nodeColor unchanged.
    public Sequence(List<String> actors, List<SeqMessage> messages, String textColor, String nodeColor) {
        this(actors, messages, textColor, nodeColor, false, List.of());
    }

    /// No header node colour — keeps a caller that supplies just actors+messages+textColor unchanged.
    public Sequence(List<String> actors, List<SeqMessage> messages, String textColor) {
        this(actors, messages, textColor, null, false, List.of());
    }

    /// Default construction (`currentColor` message labels, default head fill) — keeps a caller that
    /// builds a Sequence from just its actors+messages unchanged.
    public Sequence(List<String> actors, List<SeqMessage> messages) {
        this(actors, messages, "currentColor", null, false, List.of());
    }
}
