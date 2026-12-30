package com.sirentide.cli;

import com.sirentide.parse.DslParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static com.sirentide.cli.CliRun.run;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CliAllFencesTest {

    private static final String PIE = "pie\n  \"A\" : 1";
    private static final String FLOW = "flowchart TD\n    A[Start] --> B[End]";
    private static final String BAD = "not-a-real-diagram-type";
    private static final String CAVEAT = FLOW + "\n    mystyle A fill:#f00";

    @TempDir Path tmp;

    private static String fence(String body) {
        return "```sirentide\n" + body + "\n```\n";
    }

    private String page(String markdown) throws Exception {
        return Files.writeString(tmp.resolve("guide.md"), markdown).toString();
    }

    @Test
    void aBrokenSecondDiagramFailsEvenWhenTheFirstPassesStrict() throws Exception {
        String page = page("# Guide\n" + fence(PIE) + "\n" + fence("A[ -->"));
        var first = run("render", page, "--strict");
        assertEquals(0, first.exitCode(), first.err());
        assertTrue(first.out().contains("<svg"));
        var all = run("render", page, "--strict", "--all");
        assertEquals(1, all.exitCode(), all.err());
        assertEquals("", all.out());
        assertTrue(all.err().contains("fence 1 (line 2)"), all.err());
        assertTrue(all.err().contains("fence 2 (line 7)"), all.err());
    }

    @Test
    void threeOutputsMatchIndependentRendersAndCheckOnlyNeverWritesStdout() throws Exception {
        var bodies = List.of(PIE, FLOW, "pie\n  \"B\" : 2");
        String page = page(fence(bodies.get(0)) + fence(bodies.get(1)) + fence(bodies.get(2)));
        var check = run("render", page, "--all");
        assertEquals(0, check.exitCode(), check.err());
        assertEquals("", check.out());
        assertEquals(3, check.err().lines().filter(line -> line.contains("fence ")).count());
        Path output = tmp.resolve("images");
        var result = run("render", page, "-o", output.toString(), "--all");
        assertEquals(0, result.exitCode(), result.err());
        assertEquals("", result.out());
        try (var files = Files.list(output)) {
            assertEquals(3, files.count());
        }
        for (int i = 0; i < bodies.size(); i++) {
            var one = run("render", page(fence(bodies.get(i))));
            assertEquals(0, one.exitCode(), one.err());
            assertEquals(one.out(), Files.readString(output.resolve("diagram-00" + (i + 1) + ".svg")));
        }
    }

    @Test
    void failedFenceKeepsItsIndexAndLeavesExistingDestinationAlone() throws Exception {
        String page = page(fence(FLOW) + fence(BAD) + fence(PIE));
        Path failed = Files.writeString(tmp.resolve("diagram-002.svg"), "old");
        var result = run("render", page, "--all", "-o", tmp.toString());
        assertEquals(1, result.exitCode(), result.err());
        assertTrue(result.err().contains("fence 2 (line 5): diagram did not render"), result.err());
        assertTrue(result.err().contains("fence 3 (line 8)"), result.err());
        assertEquals("old", Files.readString(failed));
        assertTrue(Files.isRegularFile(tmp.resolve("diagram-001.svg")));
        assertTrue(Files.isRegularFile(tmp.resolve("diagram-003.svg")));
    }

    @Test
    void strictCaveatStillWritesItsArtifact() throws Exception {
        String page = page(fence(PIE) + fence(CAVEAT));
        var loose = run("render", page, "--all");
        assertEquals(0, loose.exitCode(), loose.err());
        var strict = run("render", page, "--all", "--strict", "-o", tmp.toString());
        assertEquals(1, strict.exitCode(), strict.err());
        assertTrue(strict.err().contains("fence 2 (line 5): rendered, with caveats"), strict.err());
        assertTrue(strict.err().contains("--strict"));
        assertTrue(Files.readString(tmp.resolve("diagram-002.svg")).contains("<svg"));
    }

    @Test
    void onlyClosedTopLevelStaticFencesCount() throws Exception {
        String nested = "~~~\n" + fence(BAD) + "~~~\n";
        String tail = "```sirentide\n" + BAD;
        String decoys = nested + "```sirentide-frames\nframes\n```\n";
        Path dir = tmp.resolve("no-diagrams");
        var none = run("render", page(decoys + tail), "--all", "--source-hash", "-o", dir.toString());
        assertEquals(2, none.exitCode());
        assertTrue(none.err().contains("no ```sirentide fence"), none.err());
        assertFalse(none.err().contains("sha256:"));
        assertFalse(Files.exists(dir));
        var two = run("render", page(decoys + "````sirentide\n" + PIE + "\n```java\n" + fence(FLOW) + tail), "--all");
        assertEquals(0, two.exitCode(), two.err());
        assertTrue(two.err().contains("fence 1 (line 9)"), two.err());
        assertTrue(two.err().contains("fence 2 (line 13)"), two.err());
        assertFalse(two.err().contains("fence 3"));
    }

    @Test
    void eachHashUsesItsOwnRawBodyIncludingCRAndMalformedUtf8() throws Exception {
        // ISO-8859-1 deliberately emits invalid UTF-8 bytes before and inside the second body.
        String body = "flowchart TD\r\n    A[caf\u00e9] --> B\r";
        byte[] page = (fence(PIE) + "\u00e9\r\n```sirentide\r\n" + body + "\n```\r\n```sirentide\n```\n"
            + fence(PIE + "\n"))
            .getBytes(StandardCharsets.ISO_8859_1);
        Path file = Files.write(tmp.resolve("bytes.md"), page);
        var result = run("render", file.toString(), "--all", "--source-hash");
        var expected = List.of(PIE, body, "", PIE + "\n");
        var openers = List.of(1, 6, 10, 12);
        int last = -1;
        for (int i = 0; i < expected.size(); i++) {
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(expected.get(i).getBytes(StandardCharsets.ISO_8859_1)));
            String prefix = "sirentide: fence " + (i + 1) + " (line " + openers.get(i) + "): ";
            int pos = result.err().indexOf(prefix + "source sha256:" + hash);
            assertTrue(pos > last, result.err());
            last = pos;
        }
        assertEquals(expected.size(), result.err().lines().filter(line -> line.contains("source sha256:")).count());
    }

    @Test
    void strictLintOnALaterFenceDoesNotChangeSvgOrStopHashReporting() throws Exception {
        String collision = "quadrantChart\n    title Q\n    Alpha point: [0.30, 0.60]\n    Beta point: [0.33, 0.61]";
        var one = run("render", page(fence(collision)), "--strict");
        assertEquals(0, one.exitCode(), one.err());
        String page = page(fence(PIE) + fence(collision) + fence(FLOW));
        var result = run("render", page, "--all", "--lint-overlap", "--strict", "--source-hash",
            "-o", tmp.toString());
        assertEquals(1, result.exitCode(), result.err());
        assertTrue(result.err().contains("fence 2 (line 5): rendered, with caveats — text overlap:"), result.err());
        assertEquals(3, result.err().lines().filter(line -> line.contains("source sha256:")).count());
        assertTrue(result.err().contains("fence 3 (line 11): rendered"), result.err());
        assertEquals(one.out(), Files.readString(tmp.resolve("diagram-002.svg")));
    }

    @Test
    void anOversizeDiagramFailsAloneButAnOversizeFileStopsBeforeWriting() throws Exception {
        String body = "pie\n" + "x".repeat(DslParser.MAX_SOURCE_BYTES + 1);
        var one = run("render", page(fence(body) + fence(PIE)), "--all", "-o", tmp.toString());
        assertEquals(1, one.exitCode(), one.err());
        assertTrue(one.err().contains("fence 1 (line 1): diagram did not render"), one.err());
        assertFalse(Files.exists(tmp.resolve("diagram-001.svg")));
        assertTrue(Files.isRegularFile(tmp.resolve("diagram-002.svg")));

        Path dir = tmp.resolve("over-cap");
        String file = page(fence(PIE) + "x".repeat(Main.MAX_MARKDOWN_BYTES));
        var whole = run("render", file, "--all", "--source-hash", "-o", dir.toString());
        assertEquals(2, whole.exitCode(), whole.err());
        assertTrue(whole.err().contains("markdown cap"));
        assertFalse(whole.err().contains("sha256:"));
        assertFalse(Files.exists(dir));
    }

    @Test
    void aMathFailureDoesNotLeakIntoTheNextFence() throws Exception {
        String math = "flowchart TD\n    A[\"bad $\\frac{a$\"] --> B[ok]";
        var result = run("render", page(fence(math) + fence(PIE)), "--all", "--math",
            "--lattex", CliRun.LATTEX_JAR.toString(), "--strict");
        assertEquals(1, result.exitCode(), result.err());
        assertTrue(result.err().contains("fence 1 (line 1): rendered, with caveats"), result.err());
        assertTrue(result.err().contains("fence 2 (line 5): rendered"), result.err());
        assertEquals(1, result.err().lines().filter(line -> line.contains("with caveats")).count());
    }

    @Test
    void aLostReportIsAnIoErrorEvenIfRenderingSucceedsOrStrictFails() throws Exception {
        for (String body : List.of(PIE, CAVEAT)) {
            String file = page(fence(body));
            try (var out = new PrintStream(OutputStream.nullOutputStream());
                 var err = new PrintStream(new OutputStream() {
                     @Override public void write(int b) throws IOException {
                         throw new IOException("closed diagnostic pipe");
                     }
                 }, true, StandardCharsets.UTF_8)) {
                int code = Main.run(new String[]{"render", file, "--all", "--strict"},
                    InputStream.nullInputStream(), out, err);
                assertTrue(err.checkError());
                assertEquals(2, code);
            }
        }
    }

    @Test
    void interruptedReportOutranksSuccess() throws Exception {
        checkInterruptedReport(PIE, 0, false);
    }

    @Test
    void interruptedReportOutranksStrictFailure() throws Exception {
        checkInterruptedReport(CAVEAT, 1, false);
    }

    @Test
    void interruptionDuringTheFinalFlushAlsoFailsTheCheck() throws Exception {
        checkInterruptedReport(PIE, 0, true);
    }

    private void checkInterruptedReport(String body, int normalExit, boolean interruptOnFlush) throws Exception {
        String[] args = {"render", page(fence(body)), "--all", "--strict"};
        var healthy = run(args);
        assertEquals(normalExit, healthy.exitCode(), healthy.err());
        assertFalse(healthy.err().isEmpty());

        // A real PrintStream sets the writer's interrupt flag on InterruptedIOException.
        // Keep that flag off the JUnit thread and propagate any assertion via get().
        var task = new FutureTask<Void>(() -> {
            var sink = new OutputStream() {
                int attempts;
                int accepted;

                @Override public void write(int b) throws IOException {
                    attempts++;
                    if (!interruptOnFlush) throw new InterruptedIOException("lost diagnostic");
                    accepted++;
                }

                @Override public void flush() {
                    if (interruptOnFlush) Thread.currentThread().interrupt();
                }
            };
            try (var out = new PrintStream(OutputStream.nullOutputStream());
                 var err = new PrintStream(sink, false, StandardCharsets.UTF_8)) {
                int code = Main.run(args, InputStream.nullInputStream(), out, err);
                assertTrue(sink.attempts > 0);
                assertEquals(interruptOnFlush ? sink.attempts : 0, sink.accepted);
                assertTrue(Thread.currentThread().isInterrupted());
                assertFalse(err.checkError());
                assertEquals(2, code);
            }
            return null;
        });
        Thread.ofPlatform().daemon().start(task);
        try {
            task.get(10, TimeUnit.SECONDS);
        } finally {
            task.cancel(true);
        }
    }

    @Test
    void outputErrorsOutrankRenderFailuresAndDoNotSuppressLaterChecks() throws Exception {
        String page = page(fence(BAD) + fence(FLOW) + fence(PIE));
        Files.createDirectory(tmp.resolve("diagram-002.svg"));
        var result = run("render", page, "--all", "-o", tmp.toString());
        assertEquals(2, result.exitCode());
        assertTrue(result.err().contains("fence 1 (line 1): diagram did not render"), result.err());
        assertEquals(List.of("sirentide: fence 2 (line 4): cannot write '"
            + tmp.resolve("diagram-002.svg") + "': is a directory"),
            result.err().lines().filter(line -> line.contains("diagram-002.svg")).toList());
        assertEquals(1, result.err().lines().filter(line -> line.contains("fence 2 (")).count());
        assertTrue(Files.isRegularFile(tmp.resolve("diagram-003.svg")));
    }

    @Test
    void numberedOutputsNeverReplaceTheMarkdownInput() throws Exception {
        Path input = Files.writeString(tmp.resolve("diagram-001.svg"), fence(PIE));
        var result = run("render", input.toString(), "--all", "-o", tmp.toString());
        assertEquals(2, result.exitCode());
        assertEquals(fence(PIE), Files.readString(input));
    }

    @Test
    void incompatibleRoutesFailBeforeLoadingBackendsOrWritingFiles() throws Exception {
        String page = page(fence(PIE));
        for (String source : List.of("-", "--batch")) {
            var bad = run("render", source, "--all");
            assertEquals(2, bad.exitCode());
            assertTrue(bad.err().contains("--all"), bad.err());
        }
        for (String name : List.of("foo.png", "wrong.pdf")) {
            Path output = tmp.resolve(name);
            String missing = tmp.resolve("absent.jar").toString();
            var png = name.endsWith(".png")
                ? run("render", page, "--all", "--png", output.toString(), "--brewshot", missing)
                : run("render", page, "--all", "--png", output.toString(), "--math",
                    "--brewshot", missing, "--lattex", "");
            assertEquals(2, png.exitCode());
            assertEquals("", png.out());
            assertEquals(List.of("sirentide: use render <file.md> --all without --batch, stdin or --png"),
                png.err().lines().toList());
            assertFalse(Files.exists(output));
        }
        assertEquals(2, run("render", page, "--all", "-o").exitCode());
        assertEquals(2, run("render", page, "-o", "--all").exitCode());
        assertEquals(2, run("render", page, "-o", "--strict", "--all").exitCode());
        assertEquals(2, run("render", page, "--all", "-o", "-o").exitCode());
        assertEquals(2, run("render", page, "--all", "-o", page).exitCode());
        assertEquals(fence(PIE), Files.readString(Path.of(page)));
    }
}
