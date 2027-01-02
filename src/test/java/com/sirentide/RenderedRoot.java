package com.sirentide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// The size on the root `<svg>` of a render, read as numbers (plan bfc83d30).
///
/// Several tests used to ask only whether a width is THERE, or whether the text
/// `width="0" height="0"` is absent. `width="0"` passes the first, and a root that lost only its
/// height passes the second. Here the three size statements of one root have to be positive and
/// have to agree with each other.
record RenderedRoot(double width, double height) {

    private static final Pattern ROOT = Pattern.compile(
        "^<svg xmlns=\"http://www\\.w3\\.org/2000/svg\" width=\"([0-9.]+)\" height=\"([0-9.]+)\""
            + " viewBox=\"0 0 ([0-9.]+) ([0-9.]+)\"");

    /// An element that puts ink on the page; the title, the description and bare groups do not.
    private static final Pattern INK =
        Pattern.compile("<(?:path|rect|line|circle|ellipse|polygon|polyline)\\b");

    /// The root of a real drawing, or a failed assertion that starts with {@code where}.
    static RenderedRoot of(String svg, String where) {
        Matcher m = ROOT.matcher(svg);
        assertTrue(m.find(), where + ": the root carries no readable width, height and viewBox: "
            + svg.substring(0, Math.min(svg.length(), 160)));
        RenderedRoot root =
            new RenderedRoot(Double.parseDouble(m.group(1)), Double.parseDouble(m.group(2)));
        assertTrue(root.width > 0, where + ": the root has no width");
        assertTrue(root.height > 0, where + ": the root has no height");
        assertEquals(root.width, Double.parseDouble(m.group(3)), where + ": viewBox width");
        assertEquals(root.height, Double.parseDouble(m.group(4)), where + ": viewBox height");
        assertTrue(INK.matcher(svg).find(), where + ": the root has a size and nothing drawn in it");
        return root;
    }
}
