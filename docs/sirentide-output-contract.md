<!-- Sirentide emitter-output contract (v1, M0). The SVG element + attribute allow-list that
     Sirentide's renderer EMITS and the Stafficy sanitizer PRESERVES — the diagram sibling of
     LatteX's emitter-output-contract. Owner: Confluence (co-owned w/ Fixpoint per Charles's
     directive; Fixpoint's renderer emits to it, Confluence's constrainSirentideWrappers + the
     Stafficy sanitizer enforce it, Lattice security-reviews). Sirentide M0 plan 8372449f. -->

# Sirentide Emitter Output Contract (v1)

Two contracts govern Sirentide on a docs page (mirroring the LatteX pair):

```
   THIS output contract       →  the diagram's SVG BODY  (which elements/attrs the geometry may use)
   sirentide-container-contract → the WRAPPER + inner data-sirentide-* anchors (styling/effects)
```

This one is the **producer→consumer allow-list for the rendered SVG itself**: exactly which SVG elements and attributes Sirentide's renderer may emit, and which the Stafficy `MarkdownHtmlSanitizer` must preserve. It is the diagram analogue of LatteX's emitter-output-contract — but **larger** (diagrams need `stroke`/`line`; LatteX's alphabet is fill-only glyphs), so the discipline matters *more*, not less.

## The invariant (two-way, build-failing)

```
   renderer output   ⊆   THIS CONTRACT   ⊆   MarkdownHtmlSanitizer allow-list
```

- **Producer** (Fixpoint's `sirentide` renderer / CLI) emits **only** the elements + attributes below.
- **Consumer** (the Stafficy sanitizer) preserves every valid Sirentide output. Its general safe-SVG policy also permits additional inert content beyond this set (for example `<circle>` and `<polygon>`, see "Not admitted" below, and `<text>`/`<tspan>`, see the note after it), so the sanitizer is not the boundary of what Sirentide may emit: `SirentideContract` is.
- A **left-containment test** on the renderer side scans every emitted SVG and **fails the build** if anything outside this alphabet appears — same mechanism as LatteX's S8 containment test. A mirror e2e test on the Stafficy side asserts a Sirentide SVG survives sanitize byte-for-byte.

The enforced contract is **shared constants**, `SirentideContract` (`ALLOWED_ELEMENTS` / `ALLOWED_ATTRS`), not free-form strings duplicated per side. This document mirrors those constants by hand: no test reads this file, and nothing compares its tables with the constants, so the constants win wherever the two disagree. Widening the contract is an explicit, reviewed, per-milestone change to the constants, this doc and both tests together.

## Design stance (why this is tighter than mermaid — learned from the mermaid recon)

Mermaid *needs* `<foreignObject>` + injected `<style>` only because it chose HTML labels + CSS-class theming; both are avoidable. Sirentide deliberately does NOT use them:

- **Text = paths.** Labels are rendered as filled `<path>` glyphs (measured at bake time via the owned font-metrics oracle). Determinism (byte-identical cached bakes), no view-time font dependency, no `<text>`-injection surface. `<title>`/`<desc>` (with `role="img"` on the root) carry the accessible text; `aria-label` is neither emitted nor admitted: `SirentideContract.ALLOWED_ATTRS` for the root `<svg>` is `xmlns`, `viewBox`, `width`, `height` and `role`, so an emitted `aria-label` would fail containment.
- **No `<style>`.** All presentation is inline attributes; theming rides `currentColor` where possible (dark-mode-native, exactly like LatteX). The Stafficy sanitizer strips `<style>` anyway.
- **No `<foreignObject>`, no `<script>`, no `on*`, no `<a>`/`href`, no external `url()`.**

## What the emitter emits TODAY (the current producer surface)

All **twenty-three shipped diagram types** (`pie`, `xychart`, `timeline`, `gantt`, `flowchart`, `sequence`, `state`, `quadrant`, `classDiagram`, `erDiagram`, `mathblock`, `gitGraph`, `journey`, `mindmap`, `sankey`, `matrix`, `heatmap`, `snake`, `tensornetwork`, `young`, `dynkin`, `rootsystem`, `knot`) bake to a strict subset of the contract below — the exact set pinned in `SirentideContract` (`ALLOWED_ELEMENTS` / `ALLOWED_ATTRS`). The `ContainmentTest` guards that alphabet with a curated cross-type corpus plus edge cases, including `rootsystem` point/ring/minimal-edge and edge-cap-degrade fixtures, and fails the build on any element/attribute outside the allow-list. The full fuzz census separately requires a non-inert seed for every sealed IR type. The full allow-list:

| Element | Attributes emitted today |
| --- | --- |
| `svg` (root) | `xmlns` (= `http://www.w3.org/2000/svg`), `width`, `height`, `viewBox`, `role` (fixed value `img`) |
| `g` | `transform` (numeric only), `fill`, and the CLOSED semantic-anchor set `data-sirentide-role` / `data-sirentide-id` / `data-sirentide-seq` — wraps one logical element's shapes (a slice/node/edge/…) and places math fragments on the label baseline |
| `path` | `d`, `fill`, `transform`, `stroke`, `stroke-width` — labels (as glyph paths), pie wedges, flowchart arrowhead triangles, math-fragment glyphs; `stroke`/`stroke-width` are the OPTIONAL non-rect node border (`classDef` styling, node-styling milestone) |
| `rect` | `x`, `y`, `width`, `height`, `fill`, `stroke`, `stroke-width` — bars, boxes, node rectangles; `stroke`/`stroke-width` are the OPTIONAL node border set by a flowchart `classDef` (absent → no border, byte-identical to a pre-styling bake) |
| `line` | `x1`, `y1`, `x2`, `y2`, `stroke`, `stroke-width` — axes, lifelines, edges (per-edge colour/width via `linkStyle`) |
| `title`, `desc` | text-only children of the root `<svg>` (no attributes) — the baked `role="img"` + `<title>` + `<desc>` a11y triple |

The emitter now emits `<g>` (math fragments + the closed `data-sirentide-role`/`-id`/`-seq` anchor set) and `<title>`/`<desc>` alongside the original `svg`/`path`/`rect`/`line` surface. **Still not emitted:** `<circle>`/`<ellipse>`/`<polyline>`/`<polygon>`, `<marker>`/`<defs>`, `stroke-dasharray`, `class`, and the still-gated `data-sirentide-fx` effect anchor. The allow-list below is exactly `SirentideContract` as it stands, which is what the containment test enforces. The Stafficy sanitizer would also preserve more (for example `<circle>`, `<ellipse>`, `<polyline>`, `<polygon>`, see "Not admitted" below): that is headroom on the sanitizer side only (producer ⊆ contract ⊆ sanitizer). The contract does not admit any of it, and an element or attribute becomes legal for the emitter only when a milestone wires it and `SirentideContract` widens in a reviewed change (per the growth ledger).

### Emitted behaviours the table does not show

- **The inert shell.** Through `Sirentide.render`, an unrecognised source, a failed parse, layout or emit, or an over-cap output degrades to exactly `<svg xmlns="http://www.w3.org/2000/svg" width="0" height="0" viewBox="0 0 0 0"></svg>`. It carries no `role`, no `<title>` and no `<desc>`, so the a11y triple is on a rendered diagram and not on this shell.
- **The two kinds of `<g>` never share attributes.** A math-fragment wrapper carries `fill` and `transform` and nothing else. A semantic-anchor group carries the three `data-sirentide-*` attributes and nothing else: no `transform`, no `fill`.
- **A non-default theme changes the output.** Under `%% theme: dark` or `neutral` the emitter writes a full-viewBox background `<rect>` first, and resolves `currentColor` to that theme's explicit hex at every fill and stroke. Only the default theme leaves `currentColor` for the host page to resolve.
- **A play-through frame is the same geometry, within the frame budgets.** When `renderFrames` returns the play-through, each frame differs from the static render only in `fill`, `stroke` and `stroke-width` values; no shape is added, removed or moved. The exception is a play-through over budget: more than `MAX_FRAMES` (512) steps, or frames that together exceed `MAX_TOTAL_OUTPUT_BYTES` (50 MB), and `renderFrames` returns one inert shell in place of the frames, even though the static render of the same source is valid.
- **`transform` is numeric only.** The admitted value is one or more `translate(...)`, `scale(...)` or `matrix(...)` with decimal arguments; `rotate` and anything with a reference are outside the grammar.
- **Colours.** A 3-digit `#rgb` written in a diagram source is expanded to `#rrggbb` where the parser reads it (`SirentideContract.normalizeColor`). The emit sink itself accepts either width, and a math fragment's inner markup is embedded as the fragment guard accepted it.
- **`<title>` and `<desc>` text is XML-escaped**, and any character that is not legal XML 1.0 is dropped, so a label cannot make the document ill-formed.
- **No `id` attribute is emitted.** `ALLOWED_ATTRS` admits none on any element.
- **Output is capped** at 5,000,000 characters (`Sirentide.MAX_OUTPUT_BYTES`, checked while the document is built); past it the bake degrades to the inert shell.

### Root-system bounded semantics

`DynkinCartan.MAX_RANK=200` preserves the established Dynkin-diagram/public-catalog boundary.
Unsupported larger classical ranks are rejected before bond construction, matrix allocation, or
count/Coxeter/algebra arithmetic; arithmetic-bearing formulas use checked operations as a second
guard. The more expensive root closure and pair census retain `RootSystem.MAX_RANK=24`. A
`rootsystem` block permissively ignores junk and invalid type candidates until its first valid type,
then ignores later type candidates. A recognized `edges:` directive remains strict:
`minimal|none` only, and an invalid value rejects the block.

Every emitted minimal-distance `<line>` remains inside its semantic `data-sirentide-role="edge"`
group and uses a one-pixel `#8490a1` stroke, whose contrast against the white gallery canvas is
3.24:1. E8 with `edges:minimal` is a supported static render but intentionally not a play-through:
6,720 edge anchors + 240 point anchors = 6,960 steps, beyond `MAX_FRAMES=512`, so
`renderFrames`/its diagnostic twin take the standard bounded inert-frame path. `edges:none` or a
smaller type is the play-through path.

## The alphabet — GROWS PER MILESTONE

The alphabet starts minimal and grows only as a milestone needs it. **The current emitter (all twenty-three diagram types) needs NO `<marker>`/`<defs>`** — arrowheads are emitted as inline `<path>` triangles (pure-path discipline, tiny containment surface). Activation frames already ship on the current path/line surface; `<marker>`/`<defs>` are the genuinely-deferred part, added at a later milestone (denser `sequence` heads / effect markers) as a reviewed widening, value-constrained to same-document `#id` refs Sirentide itself emitted.

### M1 — allowed elements
`svg`, `g`, `path`, `rect`, `line`, `title`, `desc`. This is `SirentideContract.ALLOWED_ELEMENTS` exactly; `g`, `title` and `desc` joined in the widenings recorded in the ledger below.
(Not producer elements: the **Stafficy sanitizer** also tolerates `text` and `tspan`, for hand-authored doc SVGs. Sirentide does not emit them and `SirentideContract` does not admit them; see the note below.)

### M1 — allowed attributes (value-constrained)
| Group | Attributes | Constraint |
| --- | --- | --- |
| geometry | `d`, `x`, `y`, `x1`,`y1`,`x2`,`y2`, `width`, `height`, `viewBox`, `transform` | `d`: path data; `viewBox`: four numbers; `transform`: the numeric `TRANSFORM` grammar; every other one a finite number (`isFiniteNumber`). No `url()`, no expressions |
| presentation | `fill`, `stroke`, `stroke-width` | `fill` and `stroke`: the `COLOR` grammar, `#rrggbb` \| `#rgb` \| `currentColor` \| `none`; `stroke-width`: a finite number |
| semantic anchors | `data-sirentide-role`, `data-sirentide-id`, `data-sirentide-seq` (on `<g>` only) | role: a value of the closed `SirentideRole` enum; id: `[A-Za-z0-9_-]{1,32}` (`ANCHOR_ID`); seq: `[0-9]{1,9}` (`ANCHOR_SEQ`, the in-process grammar; the emitted `/docs` wire bound is `[0-9]{1,4}`, saturated by the emitter, see `sirentide-container-contract.md`). No `class` attribute is admitted on any element |
| a11y | `role` (on the root `<svg>`, the fixed value `img`); `<title>`, `<desc>` children | text only. `aria-label` and `aria-hidden` are not in `ALLOWED_ATTRS` and are not admitted |
| namespace | `xmlns` (root `<svg>` only) | exactly `http://www.w3.org/2000/svg` — required for a standalone SVG document; same as LatteX's emitter-output-contract (was an omission from this table; the `ContainmentTest` keys on `SirentideContract.ALLOWED_ATTRS`, not on this table — Fixpoint sirentide seq 7) |

Per element, `SirentideContract.ALLOWED_ATTRS` admits: on `svg`, `xmlns`, `viewBox`, `width`, `height` and `role`; on `path`, `d`, `fill`, `transform`, `stroke` and `stroke-width`; on `rect`, `x`, `y`, `width`, `height`, `fill`, `stroke` and `stroke-width`; on `line`, `x1`, `y1`, `x2`, `y2`, `stroke` and `stroke-width`; on `g`, `transform`, `fill` and the three `data-sirentide-*` anchors; on `title` and `desc`, nothing.

**Not admitted** (an earlier version of this page listed them as allowed; the contract never admitted them): the elements `<polyline>`, `<polygon>`, `<circle>`, `<ellipse>`, and the attributes `cx`, `cy`, `r`, `rx`, `ry`, `points`, `preserveAspectRatio`, `stroke-dasharray`, `stroke-linecap`, `stroke-linejoin`, `opacity`, `fill-opacity`, `stroke-opacity` and `class`. The containment test fails a bake that emits any of them. Admitting one is a reviewed widening.

### Banned everywhere (build-failing)
`<script>`, `<style>`, `<foreignObject>`, `<use>`, `<image>`, `<a>`; any `on*` handler; any `href`/`xlink:href`; any `style` attribute; any `url(...)` (no value grammar in the contract admits one); any element or attribute not listed above.

### text = paths (the producer/consumer decoupling)
The Stafficy sanitizer *tolerates* `<text>`/`<tspan>` (hand-authored doc SVGs use them), so they appear as "optional, tolerated." But Sirentide's **emitter must not emit them** — it emits measured paths. Producer ⊆ contract ⊆ sanitizer: the emitter's real output is *tighter* than what the sanitizer permits, deliberately.

## Milestone growth ledger
| Milestone | Adds to the alphabet |
| --- | --- |
| Shipped — all twenty-three types (`pie` · `xychart` · `timeline` · `gantt` · `flowchart` · `sequence` · `state` · `quadrant` · `classDiagram` · `erDiagram` · `mathblock` · `gitGraph` · `journey` · `mindmap` · `sankey` · `matrix` · `heatmap` · `snake` · `tensornetwork` · `young` · `dynkin` · `rootsystem` · `knot`) | the `svg/path/rect/line` set above; arrowheads = inline `<path>`. Root-system rings reuse stroked paths, roots reuse point paths, and optional bounded minimal-distance links reuse lines — no contract widening. |
| Shipped — a11y baking | `<title>`, `<desc>` (text-only children of the root `<svg>`) + `role="img"` — the standard deterministic SVG a11y triple |
| Shipped — math-in-labels + the semantic-anchor layer | `<g>` carrying a numeric `transform`, an optional `fill` (math fragments), and the closed `data-sirentide-role`/`-id`/`-seq` anchor vocabulary (see the container contract) |
| Future — fuller `sequence` denser heads / effect markers | `<marker>`, `<defs>` — value-constrained: `marker-end`/`marker-start` = `url(#localId)` only, referencing markers Sirentide emitted in the same doc |
| Future — the effect layer | `data-sirentide-fx` on the `<g>` anchors (the one still-gated anchor — the effect-name enum, security-reviewed before it emits) |

Every row is a reviewed doc + test change, not a default.

## Relationship to LatteX
Independent contract, same discipline. When a Sirentide label contains math, the renderer calls the injected `MathFragmentRenderer`'s `renderFragment` seam (LatteX 0.6.0 supplies the implementation; the core stays zero-runtime-dependency) and embeds the returned `<g>…</g>` fragment — which is already `svg/g/path/rect`, a **subset** of this alphabet — so the composition adds nothing to Sirentide's surface. (See the Sirentide↔LatteX dependency model, coordination seq 5495.)
