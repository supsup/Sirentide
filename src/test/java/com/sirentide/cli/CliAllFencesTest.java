package com.sirentide.cli;

import com.sirentide.api.Sirentide;
import com.sirentide.math.LatteXMathFragmentRenderer;
import com.sirentide.parse.DslParser;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static com.sirentide.cli.CliRun.run;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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

    private static final String DECOYS =
        "~~~\n" + fence(BAD) + "~~~\n```sirentide-frames\nframes\n```\n";
    private static final String TAIL = "```sirentide\n" + BAD;

    private static String warning(int line) {
        return "sirentide: unclosed sirentide fence at line " + line
            + ". Stafficy keeps the source text and renders no diagram for this fence.";
    }

    private static String digest(String body) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.ISO_8859_1);
        return "source sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @Test
    void onlyClosedTopLevelStaticFencesCount() throws Exception {
        Path dir = tmp.resolve("no-diagrams");
        for (String suffix : List.of("", "~~~\n" + TAIL, "```sirentide-frames\nframes")) {
            var decoy = run("render", page(DECOYS + suffix), "--all", "--source-hash", "-o", dir.toString());
            assertEquals(2, decoy.exitCode());
            assertTrue(decoy.err().contains("no ```sirentide fence"), decoy.err());
            assertFalse(decoy.err().contains("unclosed"), decoy.err());
            assertFalse(decoy.err().contains("sha256:"));
            assertFalse(Files.exists(dir));
        }
        for (String suffix : List.of(TAIL, "```sirentide", "    ````sirentide\r\n")) {
            String file = page(DECOYS + suffix);
            var none = run("render", file, "--all", "--source-hash", "-o", dir.toString());
            assertEquals(2, none.exitCode());
            assertEquals("", none.out());
            assertEquals(List.of("sirentide: no ```sirentide fence closed in '" + file + "'"
                + " (unclosed sirentide fence at line 9)"), none.err().lines().toList());
            assertFalse(Files.exists(dir));
            var first = run("render", file, "--strict");
            assertEquals(2, first.exitCode());
            assertFalse(first.err().contains("unclosed"), first.err());
        }
    }

    @Test
    void incompleteTailHasOneWarningAndNoOrdinalOrArtifact() throws Exception {
        String complete = DECOYS + "````sirentide\n" + PIE + "\n```java\n" + fence(FLOW);
        for (String eol : List.of("\n", "\r\n")) {
            String file = page((complete + TAIL).replace("\n", eol));
            String firstBody = PIE.replace("\n", eol) + (eol.equals("\n") ? "" : "\r");
            String secondBody = FLOW.replace("\n", eol) + (eol.equals("\n") ? "" : "\r");
            var first = run("render", file, "--strict", "--source-hash");
            assertEquals(0, first.exitCode(), first.err());
            assertEquals(List.of("sirentide: " + digest(firstBody)), first.err().lines().toList());
            Path parent = tmp.resolve(eol.equals("\n") ? "lf" : "crlf");
            for (boolean strict : List.of(false, true)) {
                Path dir = parent.resolve(strict ? "strict" : "out.svg");
                Path stale = dir.resolve("diagram-003.svg");
                if (strict) {
                    Files.createDirectories(dir);
                    Files.writeString(stale, "old third diagram");
                }
                var result = strict
                    ? run("render", file, "--all", "--source-hash", "--strict", "-o", dir.toString())
                    : run("render", file, "--all", "--source-hash", "-o", dir.toString());
                assertEquals(strict ? 1 : 0, result.exitCode(), result.err());
                assertEquals("", result.out());
                assertEquals(List.of(
                    "sirentide: fence 1 (line 9): " + digest(firstBody),
                    "sirentide: fence 1 (line 9): rendered",
                    "sirentide: fence 2 (line 13): " + digest(secondBody),
                    "sirentide: fence 2 (line 13): rendered",
                    warning(17)), result.err().lines().toList());
                assertEquals(first.out(), Files.readString(dir.resolve("diagram-001.svg")));
                assertTrue(Files.readString(dir.resolve("diagram-002.svg")).contains("<svg"));
                if (strict) assertEquals("old third diagram", Files.readString(stale));
                else assertFalse(Files.exists(stale));
            }
        }
    }

    @Test
    void oneGoodFenceAndATailPreserveTheFirstOnlyRenderAndReportExitPriority() throws Exception {
        var baseline = run("render", page(fence(PIE)), "--strict");
        assertEquals(0, baseline.exitCode(), baseline.err());
        String file = page(fence(PIE) + TAIL);
        var one = run("render", file, "--strict");
        assertEquals(0, one.exitCode(), one.err());
        assertEquals("", one.err());
        assertEquals(baseline.out(), one.out());
        for (boolean strict : List.of(false, true)) {
            var result = strict ? run("render", file, "--all", "--strict") : run("render", file, "--all");
            assertEquals(strict ? 1 : 0, result.exitCode(), result.err());
            assertEquals("", result.out());
            assertEquals(List.of("sirentide: fence 1 (line 1): rendered", warning(5)),
                result.err().lines().toList());
        }
        Files.createDirectory(tmp.resolve("diagram-001.svg"));
        var blocked = run("render", file, "--all", "--strict", "-o", tmp.toString());
        assertEquals(2, blocked.exitCode());
        assertTrue(blocked.err().contains("cannot write"), blocked.err());
        assertEquals(warning(5), blocked.err().lines().toList().getLast());
        var broken = run("render", page(fence(BAD) + TAIL), "--all");
        assertEquals(1, broken.exitCode());
        assertEquals(warning(4), broken.err().lines().toList().getLast());
    }

    @Test
    void writeFailureOutranksLaterBrokenSourceOrStrictCaveat() throws Exception {
        for (String second : List.of(BAD, CAVEAT)) {
            String file = page(fence(FLOW) + fence(second));
            boolean rejected = second.equals(CAVEAT);
            Path writable = tmp.resolve(rejected ? "caveat" : "broken");
            Path blocked = tmp.resolve(rejected ? "io-before-caveat" : "io-before-broken");
            Path first = Files.createDirectories(blocked.resolve("diagram-001.svg"));
            var normal = run("render", file, "--all", "--strict", "-o", writable.toString());
            assertEquals(1, normal.exitCode(), normal.err());
            assertTrue(Files.isRegularFile(writable.resolve("diagram-001.svg")));
            var result = run("render", file, "--all", "--strict", "--source-hash", "-o", blocked.toString());
            assertEquals(2, result.exitCode(), result.err());
            List<String> lines = result.err().lines().toList();
            String prefix = "sirentide: fence 2 (line 5): ";
            assertEquals("sirentide: fence 1 (line 1): " + digest(FLOW), lines.get(0));
            assertEquals("sirentide: fence 1 (line 1): cannot write '" + first + "': is a directory", lines.get(1));
            assertEquals(prefix + digest(second), lines.get(2));
            assertTrue(lines.get(3).startsWith(prefix +
                (rejected ? "rendered, with caveats" : "diagram did not render")), result.err());
            assertFalse(lines.contains(prefix + "rendered"));
            assertTrue(Files.isDirectory(first));
            Path output = blocked.resolve("diagram-002.svg");
            if (rejected) {
                assertEquals(-1L, Files.mismatch(writable.resolve("diagram-002.svg"), output));
                assertTrue(lines.get(3).contains("line 3: mystyle A"));
            } else {
                assertFalse(Files.exists(output));
                assertFalse(Files.exists(writable.resolve("diagram-002.svg")));
            }
        }
    }

    @Test
    void noHashBeforeAUsableInputAndOutputDirectory() throws Exception {
        Path missing = tmp.resolve("missing.md");
        var unreadable = run("render", missing.toString(), "--all", "--source-hash");
        assertEquals(2, unreadable.exitCode());
        assertTrue(unreadable.err().startsWith("sirentide: cannot read '" + missing + "'"));
        assertFalse(unreadable.err().contains("sha256:"));

        String file = page(fence(PIE) + TAIL);
        for (String dir : List.of(" ", file)) {
            var result = run("render", file, "--all", "--strict", "-o", dir, "--source-hash");
            assertEquals(2, result.exitCode());
            assertEquals("", result.out());
            String reason = dir.isBlank() ? "--all needs a nonempty directory after -o"
                : "cannot create output directory '" + dir + "':";
            assertTrue(result.err().startsWith("sirentide: " + reason), result.err());
            assertFalse(result.err().contains("sha256:"));
            assertEquals(warning(5), result.err().lines().toList().getLast());
        }
        assertEquals(fence(PIE) + TAIL, Files.readString(Path.of(file)));
    }

    @Test
    void aLostTailWarningAloneFailsTheCheck() throws Exception {
        String file = page(fence(PIE) + TAIL);
        var sink = new OutputStream() {
            boolean firstLine;
            boolean lost;
            @Override public void write(int b) throws IOException {
                if (firstLine) {
                    lost = true;
                    throw new IOException("only the first diagnostic fits");
                }
                if (b == '\n') firstLine = true;
            }
        };
        try (var err = new PrintStream(sink, false, StandardCharsets.UTF_8);
             var out = new PrintStream(OutputStream.nullOutputStream())) {
            int code = Main.run(new String[]{"render", file, "--all"}, InputStream.nullInputStream(), out, err);
            assertTrue(sink.firstLine);
            assertTrue(sink.lost);
            assertEquals(2, code);
        }
    }

    @Test
    void allWithoutStrictTypesetsValidMath() throws Exception {
        String math = "flowchart TD\n    A[\"$\\sqrt{2}$\"] --> B[\"ratio $\\frac{a}{b}$\"]";
        String file = page(fence(math));
        var result = run("render", file, "--all", "--math", "--lattex", CliRun.LATTEX_JAR.toString(),
            "-o", tmp.toString());
        assertEquals(0, result.exitCode(), result.err());
        assertEquals(List.of("sirentide: fence 1 (line 1): rendered"), result.err().lines().toList());
        String actual = Files.readString(tmp.resolve("diagram-001.svg"));
        assertEquals(Sirentide.render(math, new LatteXMathFragmentRenderer()), actual);
        assertNotEquals(Sirentide.render(math), actual);
    }

    @Test
    void quickstartSequenceReportsBothCaveatsAndDescribesAllThreeMessages() throws Exception {
        String sequence = """
            sequence
            participant Client
            Client ->> Auth : login
            opt remember me
            Auth ->> Auth : mint refresh token
            end
            note over Cache : never mentioned in a message
            Auth -->> Client : ok
            """;
        assertTrue(Files.readString(Path.of("QUICKSTART.md")).replace("\r\n", "\n")
            .contains("```\n" + sequence + "```\n"));
        String file = page(fence(sequence.stripTrailing()));
        var normal = run("render", file);
        var strict = run("render", file, "--strict");
        assertEquals(0, normal.exitCode(), normal.err());
        assertEquals(1, strict.exitCode(), strict.err());
        assertEquals(normal.out(), strict.out());
        assertTrue(normal.out().contains("Client to Auth: login; Auth to Auth: mint refresh token;"
            + " Auth to Client: ok (reply)"));
        for (String err : List.of(normal.err(), strict.err())) {
            assertTrue(err.contains("sequence input issue(s): 2"), err);
            assertTrue(err.contains("line 4: opt remember me -- unsupported sequence frame opt"), err);
            assertTrue(err.contains("line 7: note over Cache : never mentioned in a message"
                + " -- a sequence note has invalid text, position or actors"), err);
        }
    }

    @Test
    void blankLinesRetainCrAndOnlyInteriorLfInTheDigest() throws Exception {
        String file = page(fence("") + fence("\n") + fence("\r") + fence("\r\n\r"));
        var result = run("render", file, "--all", "--source-hash");
        assertEquals(0, result.exitCode(), result.err());
        assertEquals(List.of("sirentide: fence 1 (line 1): " + digest(""),
            "sirentide: fence 2 (line 4): " + digest("\n"),
            "sirentide: fence 3 (line 8): " + digest("\r"),
            "sirentide: fence 4 (line 11): " + digest("\r\n\r")),
            result.err().lines().filter(line -> line.contains("sha256:")).toList());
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
        assertEquals(0, result.exitCode(), result.err());
        var expected = List.of(PIE, body, "", PIE + "\n");
        var openers = List.of(1, 6, 10, 12);
        int last = -1;
        for (int i = 0; i < expected.size(); i++) {
            String prefix = "sirentide: fence " + (i + 1) + " (line " + openers.get(i) + "): ";
            int pos = result.err().indexOf(prefix + digest(expected.get(i)));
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
        assertFalse(result.err().lines().anyMatch("sirentide: fence 1 (line 1): rendered"::equals));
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
        checkInterruptedReport(fence(PIE), 0, InterruptPoint.FIRST_WRITE);
    }

    @Test
    void interruptedReportOutranksStrictFailure() throws Exception {
        checkInterruptedReport(fence(CAVEAT), 1, InterruptPoint.FIRST_WRITE);
    }

    @Test
    void interruptionDuringTheFinalFlushAlsoFailsTheCheck() throws Exception {
        checkInterruptedReport(fence(PIE), 0, InterruptPoint.FINAL_FLUSH);
    }

    @Test
    void interruptionWhileWritingOnlyTheTailWarningFailsTheCheck() throws Exception {
        checkInterruptedReport(fence(PIE) + TAIL, 1, InterruptPoint.TAIL_WARNING);
    }

    @Test
    void printingTheTailWarningCannotHideAnEarlierInterruptedWrite() throws Exception {
        checkInterruptedReport(fence(PIE) + TAIL, 1, InterruptPoint.BETWEEN_LINES);
    }

    @Test
    void aSecondDiagramCannotHideAnInterruptedFirstReport() throws Exception {
        checkInterruptedReport(fence(PIE) + fence(FLOW), 0, InterruptPoint.BETWEEN_LINES);
    }

    @Test
    void aRenderReportCannotHideAnInterruptedHash() throws Exception {
        checkInterruptedReport(fence(PIE), 0, InterruptPoint.BETWEEN_LINES, "--source-hash");
    }

    @Test
    void aCaveatExplanationCannotHideItsInterruptedFirstLine() throws Exception {
        checkInterruptedReport(fence(CAVEAT), 1, InterruptPoint.BETWEEN_LINES);
    }

    @Test
    void aLaterSuccessCannotHideAnInterruptedFailureReport() throws Exception {
        checkInterruptedReport(fence(BAD) + fence(PIE), 1, InterruptPoint.BETWEEN_LINES);
    }

    private enum InterruptPoint { FIRST_WRITE, BETWEEN_LINES, TAIL_WARNING, FINAL_FLUSH }

    private void checkInterruptedReport(String markdown, int normalExit, InterruptPoint point,
                                        String... options) throws Exception {
        boolean interruptOnFlush = point == InterruptPoint.FINAL_FLUSH;
        var command = new ArrayList<>(List.of("render", page(markdown), "--all", "--strict"));
        command.addAll(List.of(options));
        String[] args = command.toArray(String[]::new);
        var healthy = run(args);
        assertEquals(normalExit, healthy.exitCode(), healthy.err());
        assertFalse(healthy.err().isEmpty());

        // A real PrintStream sets the writer's interrupt flag on InterruptedIOException.
        // Keep that flag off the JUnit thread and propagate any assertion via get().
        var task = new FutureTask<Void>(() -> {
            var sink = new OutputStream() {
                int attempts;
                final ByteArrayOutputStream accepted = new ByteArrayOutputStream();
                boolean firstLine;
                boolean consumed;

                @Override public void write(int b) throws IOException {
                    attempts++;
                    if (point == InterruptPoint.BETWEEN_LINES) {
                        if (!firstLine && b == '\n') {
                            firstLine = true;
                            throw new InterruptedIOException("lost first newline");
                        }
                        // A later successful write can consume the thread's interrupt flag.
                        if (firstLine && Thread.interrupted()) consumed = true;
                    }
                    if (point == InterruptPoint.FIRST_WRITE || (point == InterruptPoint.TAIL_WARNING && firstLine)) {
                        throw new InterruptedIOException("lost diagnostic");
                    }
                    accepted.write(b);
                    if (b == '\n') firstLine = true;
                }

                @Override public void flush() {
                    if (interruptOnFlush) Thread.currentThread().interrupt();
                }
            };
            try (var out = new PrintStream(OutputStream.nullOutputStream());
                 var err = new PrintStream(sink, false, StandardCharsets.UTF_8)) {
                int code = Main.run(args, InputStream.nullInputStream(), out, err);
                assertTrue(sink.attempts > 0);
                if (point == InterruptPoint.BETWEEN_LINES) {
                    assertTrue(sink.consumed);
                    assertEquals(sink.attempts - 1, sink.accepted.size());
                    // Only the first newline was lost. Every later report still reached the stream.
                    assertEquals(healthy.err().replaceFirst("\n", ""), sink.accepted.toString(StandardCharsets.UTF_8));
                } else if (point == InterruptPoint.TAIL_WARNING) {
                    assertTrue(sink.firstLine && sink.accepted.size() < sink.attempts);
                } else {
                    assertEquals(interruptOnFlush ? sink.attempts : 0, sink.accepted.size());
                }
                assertEquals(2, code);
                assertTrue(Thread.currentThread().isInterrupted());
                assertFalse(err.checkError());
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
            var bad = run("render", source, "--all", "--math", "--lattex", tmp.resolve("absent.jar").toString());
            assertEquals(2, bad.exitCode());
            assertEquals("", bad.out());
            assertEquals(List.of("sirentide: use render <file.md> --all without --batch, stdin or --png"),
                bad.err().lines().toList());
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
