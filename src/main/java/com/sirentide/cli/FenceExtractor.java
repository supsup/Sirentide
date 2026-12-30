package com.sirentide.cli;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/// Pulls top-level ```` ```sirentide ```` fenced code blocks out of a markdown
/// document, for the `sirentide render <file.md>` verb.
///
/// **BAKE-PARITY CONTRACT (review sirentide/471 B2).** This class is a line-for-line behavioral
/// mirror of the fence-scanning state machine in Stafficy's `SirentideDiagramConverter` — the
/// pre-flexmark pass that captures ```` ```sirentide ```` fences at docs-sync time (Stafficy main
/// `37f1e8a47c011b7ad9c5a9405d27311155521cc8`, converter lines 81–149). The converter is itself a
/// plain line scanner (NOT a flexmark document walk), so exact parity is achievable and REQUIRED:
/// the whole point of the render-check verb is predicting what `/docs` will do with a fence.
/// `fenceTokenIfFenceLine` and `backtickFenceInfo` below are verbatim ports of the converter's
/// same-named helpers; the scan loop preserves its state transitions exactly. If the converter's
/// scanner changes, this class (and `FenceExtractorTest`, the cross-repository contract fixture
/// pinned to the commit above) must be re-synced — treat any mismatch as a drift BUG here, never
/// as acceptable local flavor.
///
/// Mirrored semantics (each pinned by `FenceExtractorTest`):
/// - Lines are split on `\n` only (`split("\n", -1)`, exactly like the converter) — a `\r` from a
///   CRLF file stays on the line, and therefore inside a captured body, byte-for-byte as the bake
///   would see it.
/// - An opener is any line whose stripped-leading text starts with ` ``` ` (three OR MORE
///   backticks — a four-backtick ```` ````sirentide ```` opener is captured, matching the
///   converter) and whose info-string (text after the backtick run, trimmed) is EXACTLY
///   `sirentide`. `~~~sirentide` is NOT a diagram — the converter passes tilde fences through
///   verbatim.
/// - Any other fence line (```` ```java ````, bare ```` ``` ````, `~~~`) opens a pass-over region
///   closed by the next line bearing the SAME fence token; a ```` ```sirentide ```` inside such a
///   region is ordinary fenced content and is NOT captured. Inside a bare-backtick outer fence, a
///   ```` ```sirentide ```` line bears the closing token and CLOSES the outer fence (consumed as
///   the closer, not an opener) — converter parity, deliberately not CommonMark.
/// - While capturing, ANY backtick fence line closes the capture (the converter checks the fence
///   token only, so ```` ```java ```` closes a sirentide fence); a `~~~` line is body.
/// - Body lines are joined with `\n`, verbatim (never stripped).
/// - The default render stops at the first complete fence. With `--all` the scanner continues
///   on the line after each closer. An unclosed tail contributes only its opener line.
final class FenceExtractor {

    private FenceExtractor() {}

    /// The info-string that marks a fence as a Sirentide diagram (exact match, post-trim) —
    /// mirrors `SirentideDiagramConverter.SIRENTIDE_INFO`.
    private static final String SIRENTIDE_INFO = "sirentide";

    /// The folder worker calls this method directly for the first complete body.
    /// Returns the body of the first ```` ```sirentide ```` fence the Stafficy bake would capture
    /// in `markdown`, or `null` if the bake would capture none (no fence, nested-only fences, or
    /// an unclosed fence — see class doc).
    static String extractFirstSirentideFence(String markdown) {
        if (markdown == null) return null;
        String[] lines = markdown.split("\n", -1);
        List<Fence> fences = scan(lines, false).fences();
        return fences.isEmpty() ? null : fences.getFirst().body(lines);
    }

    /// The zero-based index of the first body line is also the one-based opening line number.
    /// Rendering and raw-byte hashing share this half-open range, even for an empty body.
    record Fence(int first, int endExclusive) {
        String body(String[] lines) {
            return String.join("\n", Arrays.asList(lines).subList(first, endExclusive));
        }
    }

    /// Only a full scan reports an unclosed static fence. Zero means no warning.
    record Scan(List<Fence> fences, int unclosedLine) {}

    static Scan scan(String[] lines, boolean all) {
        List<Fence> fences = new ArrayList<>();

        // A NON-sirentide fence we are passing over (```java, bare ```, ~~~) — converter parity.
        boolean inFence = false;
        String fenceMarker = null;

        // The top-level ```sirentide fence being captured: its first body line's index, or -1.
        boolean capturing = false;
        int bodyStart = -1;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String fence = fenceTokenIfFenceLine(line);

            if (capturing) {
                // The sirentide fence opened with backticks, so any backtick fence line closes it.
                if ("```".equals(fence)) {
                    fences.add(new Fence(bodyStart, i));
                    capturing = false;
                    if (!all) break;
                }
                continue;
            }

            if (inFence) {
                if (fence != null && fence.equals(fenceMarker)) {
                    inFence = false;
                    fenceMarker = null;
                }
                continue;
            }

            if (fence != null) {
                // A top-level backtick fence whose info-string is exactly `sirentide` is CAPTURED;
                // every other fence opens a verbatim pass-over region.
                if ("```".equals(fence) && SIRENTIDE_INFO.equals(backtickFenceInfo(line))) {
                    capturing = true;
                    bodyStart = i + 1;
                } else {
                    inFence = true;
                    fenceMarker = fence;
                }
            }
            // Ordinary non-fence line at top level: nothing to do.
        }
        return new Scan(fences, all && capturing ? bodyStart : 0);
    }

    /// The info-string of a backtick fence opener — the text after the run of backticks, trimmed
    /// (e.g. `sirentide` for a ```` ```sirentide ```` line, `""` for a bare ```` ``` ````). Only
    /// called on a line already known to be a ``` fence. Verbatim port of
    /// `SirentideDiagramConverter#backtickFenceInfo`.
    private static String backtickFenceInfo(String line) {
        String t = line.stripLeading();
        int i = 0;
        while (i < t.length() && t.charAt(i) == '`') {
            i++;
        }
        return t.substring(i).trim();
    }

    /// Returns the fence token (`"```"` or `"~~~"`) if `line` opens/closes a fenced code block,
    /// else null. Verbatim port of `SirentideDiagramConverter#fenceTokenIfFenceLine`.
    private static String fenceTokenIfFenceLine(String line) {
        String t = line.stripLeading();
        if (t.startsWith("```")) {
            return "```";
        }
        if (t.startsWith("~~~")) {
            return "~~~";
        }
        return null;
    }
}
