package com.sirentide.layout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sirentide.contract.SirentideRole;
import com.sirentide.font.FontMetrics;
import com.sirentide.ir.Diagram;
import com.sirentide.ir.SeqMessage;
import com.sirentide.ir.Sequence;
import com.sirentide.parse.DslParser;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/// Plan bdd2b2a8: where an activation bar that no reply closes ENDS.
///
/// The rule under test: an activation still open after the last message, opened by another actor's
/// call, ends at the row of the LAST drawn message, at or after its own opening call, in which its
/// actor appears as sender or receiver (self-messages included). When that message is the opening
/// call itself (the actor never appears again) the bar is a short STUB below the call row. One opened
/// by a self-call ends where that self-message's hook returns. No bar ends below its actor's lifeline
/// end. A bar closed by a reply above any destroy is unchanged, and frames are unchanged.
///
/// Every expected y here is read from the scene's own geometry (each message's line y, each
/// lifeline's x), never from the layout's constants, so the expectation is derived independently of
/// the code under test. The one number this file states is the stub height, as a literal.
class SequenceActivationEndTest {

    private static final String ACT_FILL = "#c7d2fe";      // only activation bars use this fill
    private static final String LIFELINE = "#cbd5e1";      // a lifeline vertical
    private static final String CALL_STROKE = "#64748b";   // a call `->>` message line
    private static final String REPLY_STROKE = "#94a3b8";  // a reply `-->>` message line
    private static final String FRAME_STROKE = "#b8c0cc";  // an alt/loop/par frame border
    private static final FontMetrics FONT = FontMetrics.bundled();
    private static final double ACT_W = 8;                 // the bar width
    private static final double ACT_OFFSET = 4;            // each nesting depth steps this far right
    /// The stub height of an open bar whose actor never appears again: the 12-unit frame bottom pad
    /// minus 2. A literal, deliberately not a read of the layout's constant.
    private static final double STUB = 10;
    private static final String PLATE_FILL = "#f5f7ff";    // a message label's backing plate
    /// The furthest a following row's arrowhead reaches ABOVE its own line: the open-V reply head
    /// (V_DY 5.74); the filled call triangle reaches 4.
    private static final double ARROW_REACH = 5.74;
    private static final double EPS = 1e-9;

    /// Diagram 1 of the Stafficy docs page architecture/lane-live-acceptance, the sirentide block's
    /// text (lines 72 to 101 of that file: the fence's body), copied verbatim.
    private static final String DIAGRAM_1 = """
        sequenceDiagram
          Caller ->> App : POST lane-runs with lane and sha
          alt seat credential
            App -->> Caller : 403, nothing cloned
          else sha not 40 hex, lane not declared, external lane, image not allowlisted
            App -->> Caller : 400 naming the rule, no runId
          else every worker busy
            App -->> Caller : 429 naming the limit
          else accepted
            App -->> Caller : 202 with runId, status running
            App ->> Git : clone the project's own source, checkout the exact sha
            App ->> Launcher : post lane job, network none, allowlisted digest, command verbatim
            Launcher ->> Job : start container with checkout at /w
            Job -->> Launcher : exit code
            App ->> Launcher : poll every 2 s until terminal
            alt start-unknown, or a cancel whose custody is kept
              App ->> App : skip DELETE on purpose, job not confirmed gone
            else completed, failed, timed out, or the poll failed
              App ->> Launcher : DELETE the job
              Launcher -->> App : confirmed gone (2xx or 404), or not confirmed
            end
            App ->> Store : write the receipt, with checkoutRetained when the job is not confirmed gone
            alt job confirmed gone
              App ->> App : remove the checkout
            else DELETE skipped, or attempted and not confirmed
              App ->> App : keep the checkout for a sweep not yet built
            end
          end
          Caller ->> App : GET lane-runs by runId or by sha
          App -->> Caller : the receipt, or none for a refused request
        """;

    // -- (a) ------------------------------------------------------------------

    @Test
    void aCallWithNoReplyAndNoLaterAppearanceIsAStubAtItsOwnRow() {
        Scene one = scene("sequence\nA ->> B : go\n");
        Bar only = single(barsOf(one, "B"));
        assertEquals(one.rows().get(0), only.y(), EPS, "the bar starts at its call");
        assertEquals(STUB, only.h(), EPS, "B never appears again: a stub, not a bar to the bottom");
        assertTrue(only.end() < one.bottom(), "the stub ends above the diagram bottom");

        Scene two = scene("sequence\nA ->> B : go\nA ->> C : more\n");
        Bar b = single(barsOf(two, "B"));
        assertEquals(two.rows().get(0), b.y(), EPS, "B's bar starts at its call");
        assertEquals(STUB, b.h(), EPS, "B is a stub at its own row, not a bar through row 1");
        assertStubClearsTheNextRow(two, b, 1);
        Bar c = single(barsOf(two, "C"));
        assertEquals(two.rows().get(1), c.y(), EPS, "C's bar starts at its call");
        assertEquals(STUB, c.h(), EPS, "the last row's callee is a stub too");
        assertTrue(c.end() < two.bottom(), "the stub ends above the diagram bottom");
    }

    // -- (b) ------------------------------------------------------------------

    @Test
    void aCallWithNoReplyButLaterAppearancesEndsAtTheLastOne() {
        // B is called at row 0 and never replies. It appears again as a SENDER (row 1) and as the
        // RECEIVER of a reply (row 2); row 3 does not involve B. So B's bar ends at row 2.
        Scene asReceiver = scene("sequence\nA ->> B : open\nB ->> C : B speaks\n"
            + "C -->> B : reply to B\nA ->> C : not B\n");
        Bar b = single(barsOf(asReceiver, "B"));
        assertEquals(asReceiver.rows().get(0), b.y(), EPS, "B's bar starts at its call");
        assertEquals(asReceiver.rows().get(2), b.end(), EPS,
            "B's open bar ends at its last appearance, the reply it RECEIVES at row 2");

        // The last appearance as the SENDER of a call; the later self-call is A's, not B's.
        Scene asSender = scene("sequence\nA ->> B : open\nA ->> C : x\nB ->> C : last B\n"
            + "A ->> A : not B\n");
        Bar b2 = single(barsOf(asSender, "B"));
        assertEquals(asSender.rows().get(0), b2.y(), EPS, "B's bar starts at its call");
        assertEquals(asSender.rows().get(2), b2.end(), EPS,
            "B's open bar ends at its last appearance, the call it SENDS at row 2");
    }

    // -- (c) ------------------------------------------------------------------

    @Test
    void aSelfCallLeftOpenIsAStubAtItsOwnHook() {
        // B's self-call at row 1 is B's last appearance: its own bar (depth 1) ends where its hook
        // returns, and B's outer bar (opened at row 0) ends at row 1.
        Scene s = scene("sequence\nA ->> B : go\nB ->> B : think\n");
        List<Bar> bars = barsOf(s, "B");
        assertEquals(2, bars.size(), "the call and the self-call each open a bar on B");
        Bar outer = bars.get(0);
        Bar self = bars.get(1);
        assertEquals(0, depth(s, outer), "the outer bar is centred");
        assertEquals(s.rows().get(0), outer.y(), EPS);
        assertEquals(s.rows().get(1), outer.end(), EPS,
            "the outer bar ends at B's last appearance, its own self-call row");
        assertEquals(1, depth(s, self), "the self-call's bar nests one step right");
        assertEquals(s.rows().get(1), self.y(), EPS);
        assertEquals(selfHookBottom(s, 1), self.end(), EPS,
            "the bar spans exactly the self-call's own hook, ending where its arrow returns");
        assertTrue(self.end() < s.bottom(), "the bar ends above the diagram bottom");
    }

    // -- slice 2, refinement 1: a self-call ends at its own hook ----------------------

    @Test
    void anOpenSelfCallEndsAtItsOwnHookRegardlessOfLaterAppearances() {
        // A appears again at rows 1 and 2, but the bar its self-call opened ends where that
        // self-call's hook returns.
        Scene later = scene("sequence\nA ->> A : plan\nA ->> B : act\nB -->> A : done\n");
        Bar a = single(barsOf(later, "A"));
        assertEquals(later.rows().get(0), a.y(), EPS);
        assertEquals(selfHookBottom(later, 0), a.end(), EPS,
            "A's open self-call bar ends at its own hook, not at A's last row");
        assertTrue(a.end() < later.rows().get(1), "and above the next row");

        // A wrapped self label extends the self-message below its hook (the first baseline sits 0.35
        // of the label size below the row, each further line one line height lower, and the extent
        // is the last baseline plus the descent). The bar still ends at the hook, not at the label.
        Scene wrapped = scene("sequence\nA ->> A : a self-call label long enough to wrap onto more"
            + " than one line here\nA ->> B : act\nB -->> A : done\n");
        Bar w = single(barsOf(wrapped, "A"));
        int lines = labelLines(wrapped, 0);
        assertTrue(lines > 1, "the fixture label really wraps: " + lines);
        assertEquals(selfHookBottom(wrapped, 0), w.end(), EPS,
            "a wrapped open self-call bar ends where its hook returns");
        assertTrue(w.end() < wrapped.rows().get(0) + selfExtent(lines),
            "which for a wrapped label is above the self-message's bottom extent");
    }

    // -- slice 2, refinement 2: no bar below its actor's lifeline end --------------------

    @Test
    void noBarEndsBelowItsActorsLifelineEnd() {
        // `destroy B` ends B's lifeline at the kill row. The kill call's own bar would start and end
        // there: zero height, so it is not drawn. B's first bar ends at the lifeline end.
        Scene kill = scene("sequence\nA ->> B : start\ndestroy B\nA ->> B : kill\n");
        Bar b = single(barsOf(kill, "B"));
        assertEquals(kill.rows().get(0), b.y(), EPS);
        assertEquals(lifeEnd(kill, "B"), b.end(), EPS, "B's bar ends at its lifeline end, the X");
        assertEquals(kill.rows().get(1), lifeEnd(kill, "B"), EPS, "the destroy y is the kill row");

        // B's last appearance comes after its lifeline ended: its open bar is clamped to the
        // lifeline end, and the late call's bar (below the end) is not drawn.
        Scene late = scene("sequence\nA ->> B : start\ndestroy B\nA ->> C : x\nC ->> B : late\n");
        Bar b2 = single(barsOf(late, "B"));
        assertEquals(lifeEnd(late, "B"), b2.end(), EPS, "the open bar is clamped to the lifeline end");

        // The clamp covers a reply-closed bar too: a reply after the destroy y.
        Scene reply = scene("sequence\nA ->> B : start\ndestroy B\nA ->> C : x\nB -->> A : late reply\n");
        Bar b3 = single(barsOf(reply, "B"));
        assertEquals(lifeEnd(reply, "B"), b3.end(), EPS, "a reply below the lifeline end is clamped");

        for (Scene s : List.of(kill, late, reply)) {
            for (Bar bar : s.bars()) {
                assertTrue(bar.h() > 0, "no zero or negative bar is drawn: " + bar);
                assertTrue(bar.end() <= s.lifeEnd().get(nearestLifeline(s, bar)) + EPS,
                    "no bar ends below its actor's lifeline end: " + bar);
            }
        }
    }

    // -- slice 2, refinement 3: a stub stays inside its frame ---------------------------

    @Test
    void aStubAtAFramesLastMessageStaysInsideTheFrame() {
        // C is called once, as the last message of an alt frame, and never appears again.
        Scene s = scene("sequence\nA ->> B : x\nalt c\nA ->> C : open\nend\nA ->> B : y\n");
        Bar c = single(barsOf(s, "C"));
        assertEquals(s.rows().get(1), c.y(), EPS);
        assertEquals(STUB, c.h(), EPS, "C is still a stub");
        assertTrue(c.end() < frameBottom(s), "the stub ends inside the frame: " + c.end()
            + " vs frame bottom " + frameBottom(s));

        // The same as the last message of a par branch, with a self-message earlier in the diagram.
        Scene par = scene("sequence\nA ->> A : think\npar to B\nA ->> B : a\nand to C\nA ->> C : b\nend\n");
        Bar cc = single(barsOf(par, "C"));
        assertEquals(STUB, cc.h(), EPS);
        assertTrue(cc.end() < frameBottom(par), "the par branch stub ends inside the frame");
    }

    // -- slice 4: depth counts only the bars visibly open at a bar's start ------------------

    @Test
    void depthCountsOnlyTheActorsBarsVisiblyOpenAtItsStart() {
        // A's first self-call is never replied, so main kept it on A's stack and offset the second
        // self-call one step. That first bar now ends at its hook, long before row 3: the second
        // bar has nothing beside it and is centred.
        Scene s = scene("sequence\nA ->> A : one\nA ->> B : x\nB -->> A : y\nA ->> A : two\n");
        List<Bar> a = barsOf(s, "A");
        assertEquals(2, a.size());
        assertTrue(a.get(0).end() < a.get(1).y(), "the first bar ends before the second starts");
        assertEquals(0, depth(s, a.get(0)));
        assertEquals(0, depth(s, a.get(1)), "the second bar is centred, not offset");

        // A bar that starts exactly where another of its actor's bars ends stays beside it: in the
        // frame probe, B's first bar ends at row 2, where its stub starts.
        Scene probe = scene("sequence\nA ->> B : x\nalt c\nA ->> C : open\nend\nA ->> B : y\n");
        List<Bar> b = barsOf(probe, "B");
        assertEquals(2, b.size());
        assertEquals(b.get(0).end(), b.get(1).y(), EPS, "the stub starts where B's first bar ends");
        assertEquals(1, depth(probe, b.get(1)), "B's second bar keeps depth 1");

        // A balanced nested case keeps main's depths (the control arm proves the rects exactly).
        Scene nested = scene("sequence\nA ->> B : c1\nA ->> B : c2\nB -->> A : r2\nB -->> A : r1\n");
        List<Bar> n = barsOf(nested, "B");
        assertEquals(0, depth(nested, n.get(0)));
        assertEquals(1, depth(nested, n.get(1)));
        assertEquals(mainActivationRects(nested).rects(), barRects(nested), "main's rects, x included");
    }

    @Test
    void aFrameEndingAtAStubKeepsItsBottomClearOfTheNextRowsLabel() {
        // Slice 2 grew this frame to enclose the stub, which put its bottom border through the next
        // message's label. The frame's bottom border must stay above that label's backing plate.
        Scene s = scene("sequence\nA ->> B : x\nalt c\nA ->> C : open\nend\nA ->> B : y\n");
        double plateTop = Double.POSITIVE_INFINITY;
        for (Shape sh : Group.flatten(messageGroup(s, 2).members())) {
            if (sh instanceof Rect r && PLATE_FILL.equals(r.fill())) {
                plateTop = Math.min(plateTop, r.y());
            } else if (sh instanceof Path p && PLATE_FILL.equals(p.fill())) {
                throw new AssertionError("this fixture's plate is expected to be a plain rect");
            }
        }
        assertTrue(Double.isFinite(plateTop), "the next row's label has a plate");
        assertTrue(frameBottom(s) < plateTop, "the frame bottom " + frameBottom(s)
            + " crosses the next row's label plate, top " + plateTop);
    }

    // -- (d) ------------------------------------------------------------------

    @Test
    void nestedOpenBarsOfOneActorEndAtItsLastAppearanceWithDepthUnchanged() {
        // Two unreplied calls to B, then B calls C and C replies to B (B's last appearance, row 3).
        Scene s = scene("sequence\nA ->> B : c1\nA ->> B : c2\nB ->> C : work\nC -->> B : ok\n");
        List<Bar> b = barsOf(s, "B");
        assertEquals(2, b.size(), "two open activations on B");
        assertEquals(0, depth(s, b.get(0)), "the first stays centred");
        assertEquals(1, depth(s, b.get(1)), "the second still steps one ACT_OFFSET right");
        assertEquals(s.rows().get(0), b.get(0).y(), EPS);
        assertEquals(s.rows().get(1), b.get(1).y(), EPS);
        assertEquals(s.rows().get(3), b.get(0).end(), EPS, "the outer open bar ends at row 3");
        assertEquals(s.rows().get(3), b.get(1).end(), EPS, "the inner open bar ends at row 3");
        Bar c = single(barsOf(s, "C"));
        assertEquals(s.rows().get(2), c.y(), EPS);
        assertEquals(s.rows().get(3), c.end(), EPS, "C's replied bar spans call to reply");

        // B's last appearance IS the inner opening call: the outer bar ends at that row and the
        // inner one, opened there, is a stub (the rule applied to each bar on its own).
        Scene stub = scene("sequence\nA ->> B : c1\nA ->> B : c2\n");
        List<Bar> b2 = barsOf(stub, "B");
        assertEquals(2, b2.size());
        assertEquals(stub.rows().get(0), b2.get(0).y(), EPS);
        assertEquals(stub.rows().get(1), b2.get(0).end(), EPS,
            "the outer bar ends at B's last appearance, the inner call's row");
        assertEquals(1, depth(stub, b2.get(1)));
        assertEquals(stub.rows().get(1), b2.get(1).y(), EPS);
        assertEquals(STUB, b2.get(1).h(), EPS, "the inner call is B's last appearance: a stub");
    }

    // -- (e) THE CONTROL ARM ----------------------------------------------------

    /// Diagrams whose every call is replied: plain, nested, a self-call with a self-reply, frames,
    /// notes with create/destroy, a stray unbalanced reply, and wrapped labels.
    private static final List<String> BALANCED = List.of(
        "sequence\nA ->> B : go\nB -->> A : ok\n",
        "sequence\nA ->> B : c1\nA ->> B : c2\nB -->> A : r2\nB -->> A : r1\n",
        "sequence\nA ->> A : think\nA -->> A : done\nA ->> B : go\nB -->> A : ok\n",
        "sequence\n  Alice ->> Bob : hello\n  alt is available\n    Bob -->> Alice : yes\n"
            + "    Alice ->> Bob : again\n    loop every retry\n      Bob ->> Carol : ping\n"
            + "      Carol -->> Bob : pong\n    end\n    Bob -->> Alice : done\n"
            + "  else is busy\n    Alice ->> Carol : ask\n    Carol -->> Alice : later\n  end\n",
        "sequence\n  Alice ->> Bob : hello\n  note right of Bob : Bob thinks\n"
            + "  note over Alice,Bob : a shared note\n  create participant Carol\n"
            + "  Bob ->> Carol : spawn\n  destroy Carol\n  Carol -->> Bob : done\n"
            + "  Bob -->> Alice : ok\n",
        "sequence\nA -->> B : stray reply\nA ->> B : go\nB -->> A : ok\n",
        "sequence\nA ->> B : a label long enough that it has to wrap onto a second and maybe a third line"
            + "\nB ->> C : another fairly long label to make the second row taller than usual\n"
            + "C -->> B : ok\nB -->> A : done\n");

    @Test
    void balancedDiagramsProduceExactlyMainsActivationRects() {
        for (String dsl : BALANCED) {
            Scene s = scene(dsl);
            MainRects main = mainActivationRects(s);
            assertEquals(0, main.stillOpen(), "control input must be balanced: " + dsl);
            assertEquals(main.rects(), barRects(s), "activation rects drifted from main's for: " + dsl);
        }
    }

    @Test
    void everyReplyClosedBarIsMainsRectEvenBesideOpenOnes() {
        // The same control over the diagrams with open bars: each activation a reply closes keeps
        // main's y, width and height exactly. Its x may move only LEFT, by whole nesting steps: its
        // depth now counts only the bars still visibly open at its start (slice 4), never more than
        // the push-time count main used.
        List<String> mixed = List.of(DIAGRAM_1,
            "sequence\nA ->> B : go\nB ->> C : x\nC -->> B : y\n",
            "sequence\nA ->> B : c1\nA ->> B : c2\nB ->> C : work\nC -->> B : ok\n",
            "sequence\nA ->> B : go\nB ->> B : think\nB -->> B : thought\n");
        for (String dsl : mixed) {
            Scene s = scene(dsl);
            MainRects main = mainActivationRects(s);
            List<Rect> actual = barRects(s);
            assertEquals(main.rects().size(), actual.size(), "one bar per call: " + dsl);
            int closed = 0;
            for (int i = 0; i < actual.size(); i++) {
                if (main.closed().get(i)) {
                    closed++;
                    Rect m = main.rects().get(i);
                    Rect a = actual.get(i);
                    String what = " (bar " + i + ") for: " + dsl;
                    assertEquals(m.y(), a.y(), 0, "a reply-closed bar's y drifted from main's" + what);
                    assertEquals(m.width(), a.width(), 0, "its width drifted" + what);
                    assertEquals(m.height(), a.height(), 0, "its height drifted" + what);
                    double steps = (m.x() - a.x()) / ACT_OFFSET;
                    assertTrue(steps >= -EPS && Math.abs(steps - Math.rint(steps)) < 1e-9,
                        "its x moved other than left by whole nesting steps" + what);
                }
            }
            assertTrue(closed > 0, "the input exercises at least one replied bar: " + dsl);
        }
    }

    // -- (f) diagram 1 ----------------------------------------------------------

    @Test
    void diagramOneBarsEndAtTheirLastMessage() throws Exception {
        assertEquals(frozenCopy(), DIAGRAM_1, "the fixture is the docs block verbatim");
        Scene s = scene(DIAGRAM_1);
        assertEquals(18, s.rows().size(), "all eighteen messages are drawn");

        // Git: called once (docs line 82), never again.
        double gitRow = row(s, "clone the project's own source");
        Bar git = single(barsOf(s, "Git"));
        assertEquals(gitRow, git.y(), EPS, "Git's bar starts at its call");
        assertEquals(STUB, git.h(), EPS, "Git's bar is a stub at its own message");
        assertStubClearsTheNextRow(s, git, s.rows().indexOf(gitRow) + 1);

        // Store: called once (docs line 93), never again.
        double storeRow = row(s, "write the receipt");
        Bar store = single(barsOf(s, "Store"));
        assertEquals(storeRow, store.y(), EPS, "Store's bar starts at its call");
        assertEquals(STUB, store.h(), EPS, "Store's bar is a stub at its own message");
        assertStubClearsTheNextRow(s, store, s.rows().indexOf(storeRow) + 1);

        // Launcher: called three times (lines 83, 86, 90), replies once (line 91). The reply closes
        // the third bar; the two still open end at the reply's row, its last appearance.
        double replyRow = row(s, "confirmed gone");
        List<Bar> launcher = barsOf(s, "Launcher");
        assertEquals(3, launcher.size(), "three calls, three bars");
        assertEquals(row(s, "post lane job"), launcher.get(0).y(), EPS);
        assertEquals(row(s, "poll every 2 s"), launcher.get(1).y(), EPS);
        assertEquals(row(s, "DELETE the job"), launcher.get(2).y(), EPS);
        for (int d = 0; d < 3; d++) {
            assertEquals(d, depth(s, launcher.get(d)), "Launcher bar " + d + " keeps its depth");
            assertEquals(replyRow, launcher.get(d).end(), EPS,
                "Launcher bar " + d + " ends at the reply row (docs line 91)");
        }

        // Job: replied, so unchanged from main, call to reply.
        MainRects main = mainActivationRects(s);
        List<Rect> actual = barRects(s);
        Bar job = single(barsOf(s, "Job"));
        assertEquals(row(s, "start container"), job.y(), EPS);
        assertEquals(row(s, "exit code"), job.end(), EPS);
        int jobAt = actual.indexOf(job.rect());
        assertTrue(jobAt >= 0 && main.closed().get(jobAt), "Job's bar is reply-closed");
        assertEquals(main.rects().get(jobAt), job.rect(), "Job's bar is exactly main's");

        // App: its three self-calls are never replied. Each bar ends exactly where its own hook
        // returns, well above App's last row.
        double last = row(s, "the receipt, or none");
        List<Bar> app = barsOf(s, "App");
        for (String opener : List.of("skip DELETE on purpose", "remove the checkout", "keep the checkout")) {
            int at = message(s, opener);
            Bar bar = app.stream().filter(x -> x.y() == s.rows().get(at)).findFirst().orElseThrow();
            assertEquals(selfHookBottom(s, at), bar.end(), EPS,
                "App's open bar from '" + opener + "' ends at its own hook");
            assertTrue(bar.end() < s.rows().get(at + 1), "and above the next row");
            assertTrue(bar.end() < last, "not at App's last row");
        }

        // The GET call's bar (reply-closed) opens after App's three self-call bars have ended at
        // their hooks, so nothing of App's is open beside it: it is centred, not offset 3 steps.
        Bar get = app.stream().filter(x -> x.y() == row(s, "GET lane-runs")).findFirst().orElseThrow();
        assertEquals(0, depth(s, get), "the GET bar is centred on App's lifeline");
        assertEquals(last, get.end(), EPS, "and still ends at its reply");

        // Nothing reads as busy to the end any more.
        for (Bar bar : s.bars()) {
            assertTrue(bar.end() < s.bottom() - EPS, "a bar still runs to the diagram bottom: " + bar);
        }
    }

    // -- scene reading ------------------------------------------------------------

    private record Bar(double x, double y, double w, double h) {
        double end() {
            return y + h;
        }

        Rect rect() {
            return new Rect(x, y, w, h, ACT_FILL);
        }
    }

    /// The parsed sequence, its layout, each lifeline's x and end y in actor order, each drawn
    /// message's row y in message order, every activation bar in emit order, the diagram content
    /// bottom, and the lowest frame-border y (NaN when there is no frame).
    private record Scene(Sequence seq, LaidOut laid, List<Double> cx, List<Double> lifeEnd,
                         List<Double> rows, List<Bar> bars, double bottom, double frameBottom) {}

    private static Scene scene(String dsl) {
        Diagram d = DslParser.parse(dsl);
        assertTrue(d instanceof Sequence, "parses to a Sequence");
        Sequence seq = (Sequence) d;
        LaidOut laid = SequenceLayout.layout(seq);
        List<Shape> leaves = Group.flatten(laid.shapes());
        List<Double> cx = new ArrayList<>();
        List<Double> lifeEnd = new ArrayList<>();
        double bottom = Double.NEGATIVE_INFINITY;
        double frameBottom = Double.NaN;
        List<Bar> bars = new ArrayList<>();
        for (Shape sh : leaves) {
            if (sh instanceof Line l && LIFELINE.equals(l.stroke()) && l.x1() == l.x2()) {
                cx.add(l.x1());
                lifeEnd.add(l.y2());
                bottom = Math.max(bottom, l.y2());
            } else if (sh instanceof Line l && FRAME_STROKE.equals(l.stroke())) {
                double y = Math.max(l.y1(), l.y2());
                frameBottom = Double.isNaN(frameBottom) ? y : Math.max(frameBottom, y);
            } else if (sh instanceof Rect r && ACT_FILL.equals(r.fill())) {
                bars.add(new Bar(r.x(), r.y(), r.width(), r.height()));
            }
        }
        assertEquals(seq.actors().size(), cx.size(), "one lifeline per actor");
        List<Double> rows = new ArrayList<>();
        for (Shape sh : laid.shapes()) {
            if (sh instanceof Group g && g.anchor().role() == SirentideRole.MESSAGE) {
                rows.add(rowY(g));
            }
        }
        assertEquals(seq.messages().size(), rows.size(), "every message is drawn");
        return new Scene(seq, laid, cx, lifeEnd, rows, bars, bottom, frameBottom);
    }

    private static double lifeEnd(Scene s, String actor) {
        return s.lifeEnd().get(s.seq().actors().indexOf(actor));
    }

    private static double frameBottom(Scene s) {
        assertTrue(!Double.isNaN(s.frameBottom()), "the scene has a frame");
        return s.frameBottom();
    }

    /// The message group of message `index` (messages are the first groups, in message order).
    private static Group messageGroup(Scene s, int index) {
        int at = 0;
        for (Shape sh : s.laid().shapes()) {
            if (sh instanceof Group g && g.anchor().role() == SirentideRole.MESSAGE && at++ == index) {
                return g;
            }
        }
        throw new AssertionError("no message " + index);
    }

    /// The number of displayed lines of a plain message label: its glyph runs.
    private static int labelLines(Scene s, int message) {
        return (int) Group.flatten(messageGroup(s, message).members()).stream()
            .filter(sh -> sh instanceof GlyphRun).count();
    }

    /// A self-message's bottom extent below its row for a label of `lines` lines: the last baseline
    /// (0.35 of the 11 px label size below the row, plus one line height per further line) plus the
    /// descent, and at least the hook's half-row drop (17).
    private static double selfExtent(int lines) {
        return Math.max(17, 11 * 0.35 + (lines - 1) * FONT.lineHeight(11) + FONT.descent(11));
    }

    /// A message's row: the topmost horizontal message-stroke line in its group (the line itself
    /// for a message between two lifelines; the hook's outgoing segment for a self-message).
    private static double rowY(Group g) {
        double y = Double.POSITIVE_INFINITY;
        for (Shape sh : Group.flatten(g.members())) {
            if (sh instanceof Line l && l.y1() == l.y2()
                && (CALL_STROKE.equals(l.stroke()) || REPLY_STROKE.equals(l.stroke()))) {
                y = Math.min(y, l.y1());
            }
        }
        assertTrue(Double.isFinite(y), "a message has a horizontal line");
        return y;
    }

    /// The bottom of a self-message's hook: the lowest horizontal message-stroke line in its group.
    private static double selfHookBottom(Scene s, int message) {
        double y = Double.NEGATIVE_INFINITY;
        for (Shape m : Group.flatten(messageGroup(s, message).members())) {
            if (m instanceof Line l && l.y1() == l.y2() && CALL_STROKE.equals(l.stroke())) {
                y = Math.max(y, l.y1());
            }
        }
        assertTrue(Double.isFinite(y), "a self-message has a hook");
        return y;
    }

    private static int message(Scene s, String labelPrefix) {
        for (int i = 0; i < s.seq().messages().size(); i++) {
            if (s.seq().messages().get(i).label().startsWith(labelPrefix)) {
                return i;
            }
        }
        throw new AssertionError("no message labelled " + labelPrefix);
    }

    private static double row(Scene s, String labelPrefix) {
        for (int i = 0; i < s.seq().messages().size(); i++) {
            if (s.seq().messages().get(i).label().startsWith(labelPrefix)) {
                return s.rows().get(i);
            }
        }
        throw new AssertionError("no message labelled " + labelPrefix);
    }

    /// The bars on `actor`'s lifeline, in emit (call) order: each bar belongs to the lifeline
    /// nearest its unshifted centre (a nesting step of 4 is far below the column spacing).
    private static List<Bar> barsOf(Scene s, String actor) {
        int want = s.seq().actors().indexOf(actor);
        assertTrue(want >= 0, "unknown actor " + actor);
        List<Bar> out = new ArrayList<>();
        for (Bar b : s.bars()) {
            if (nearestLifeline(s, b) == want) {
                out.add(b);
            }
        }
        return out;
    }

    private static int nearestLifeline(Scene s, Bar b) {
        int best = -1;
        double dist = Double.POSITIVE_INFINITY;
        for (int i = 0; i < s.cx().size(); i++) {
            double d = Math.abs(b.x() + ACT_W / 2 - s.cx().get(i));
            if (d < dist) {
                dist = d;
                best = i;
            }
        }
        return best;
    }

    private static int depth(Scene s, Bar b) {
        double steps = (b.x() + ACT_W / 2 - s.cx().get(nearestLifeline(s, b))) / ACT_OFFSET;
        assertEquals(Math.rint(steps), steps, 1e-9, "a bar sits a whole number of nesting steps right");
        return (int) Math.rint(steps);
    }

    private static Bar single(List<Bar> bars) {
        assertEquals(1, bars.size(), "exactly one bar");
        return bars.get(0);
    }

    private static List<Rect> barRects(Scene s) {
        return s.bars().stream().map(Bar::rect).toList();
    }

    /// A stub is visibly a bar (at least as tall as it is wide) and ends above the next row's
    /// arrowhead.
    private static void assertStubClearsTheNextRow(Scene s, Bar stub, int nextRow) {
        assertTrue(stub.h() >= ACT_W, "the stub is visibly a bar: " + stub.h());
        assertTrue(nextRow < s.rows().size(), "there is a next row");
        assertTrue(stub.end() < s.rows().get(nextRow) - ARROW_REACH,
            "the stub ends above the next row's arrowhead: " + stub.end() + " vs row "
                + s.rows().get(nextRow));
    }

    private static String frozenCopy() throws Exception {
        try (InputStream in = SequenceActivationEndTest.class.getResourceAsStream(
                "/sequence/lane-live-acceptance-diagram1.sirentide")) {
            assertNotNull(in, "the frozen copy of diagram 1 is a test resource");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    // -- main's activation computation, the control oracle --------------------------

    private record MainRects(List<Rect> rects, List<Boolean> closed, int stillOpen) {}

    /// MAIN'S ACTIVATION COMPUTATION, VERBATIM: SequenceLayout.java lines 395 to 418 (the walk) and
    /// 491 to 498 (the emit) at 5c4e17972ab91d54de1e5ba8a41ffaa43502a19d, read with `git show`.
    /// Only its inputs are adapted: `drawn`, `msgY`, `index`, `cx` and `contentBottom` are read back
    /// from the rendered scene (every message is drawn, see {@link #scene}). `stillOpen` and
    /// `closed` are read from the stacks AFTER the verbatim walk, without touching it.
    private static MainRects mainActivationRects(Scene sc) {
        List<SeqMessage> drawn = sc.seq().messages();
        double[] msgY = sc.rows().stream().mapToDouble(Double::doubleValue).toArray();
        Map<String, Integer> index = new HashMap<>();
        for (int i = 0; i < sc.seq().actors().size(); i++) {
            index.put(sc.seq().actors().get(i), i);
        }
        int n = sc.seq().actors().size();
        double[] cx = sc.cx().stream().mapToDouble(Double::doubleValue).toArray();
        double contentBottom = sc.bottom();
        List<Rect> shapes = new ArrayList<>();
        // ---- verbatim from main: the walk ----
        List<Activation> activations = new ArrayList<>();
        List<Deque<Activation>> open = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            open.add(new ArrayDeque<>());
        }
        for (int i = 0; i < drawn.size(); i++) {
            SeqMessage m = drawn.get(i);
            double y = msgY[i];
            if (!m.reply()) {
                int actor = index.get(m.to());        // a call activates the callee
                Deque<Activation> st = open.get(actor);
                Activation act = new Activation(actor, y, contentBottom, st.size());
                activations.add(act);
                st.push(act);
            } else {
                int actor = index.get(m.from());       // a reply deactivates the sender
                Deque<Activation> st = open.get(actor);
                if (!st.isEmpty()) {
                    st.pop().endY = y;                 // close the most-recent open activation (LIFO)
                }
                // else: an unbalanced reply — no open activation to close, ignore (never throw)
            }
        }
        // Still-open activations (unbalanced calls) keep their default endY = contentBottom.
        // ---- verbatim from main: the emit ----
        for (Activation act : activations) {
            double h = act.endY - act.startY;
            if (!Double.isFinite(h) || h <= 0) {
                continue;
            }
            double bx = cx[act.actor] - ACT_W / 2 + act.depth * ACT_OFFSET;
            shapes.add(new Rect(bx, act.startY, ACT_W, h, ACT_FILL));
        }
        // ---- end verbatim ----
        Set<Activation> stillOpen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Deque<Activation> st : open) {
            stillOpen.addAll(st);
        }
        List<Boolean> closed = new ArrayList<>();
        for (Activation act : activations) {
            double h = act.endY - act.startY;
            if (Double.isFinite(h) && h > 0) {
                closed.add(!stillOpen.contains(act));
            }
        }
        return new MainRects(shapes, closed, stillOpen.size());
    }

    /// Main's Activation, verbatim (SequenceLayout.java at 5c4e1797).
    private static final class Activation {
        final int actor;
        final double startY;
        double endY;
        final int depth;

        Activation(int actor, double startY, double endY, int depth) {
            this.actor = actor;
            this.startY = startY;
            this.endY = endY;
            this.depth = depth;
        }
    }
}
