package com.sirentide.layout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/// Plan ac536457 (Pip audit ST-03): axis ticks stay finite, distinct and in domain for ANY finite
/// domain, not only the ones the 1-2-5 rule was first tuned on. A saturating `Math.round` and a loop
/// that only broke on the upper bound used to emit 1001 ticks with 2 distinct values for `[0,1e20]`.
class AxisScalePropertyTest {

    /// Upper bound on ticks: the step is ~span/5, so a handful; far below the old 1001 runaway.
    private static final int MAX_TICKS = 20;

    private static void assertSound(double min, double max) {
        String dom = "[" + min + ", " + max + "]";
        List<Double> t = new AxisScale(min, max).ticks();
        assertTrue(!t.isEmpty() && t.size() <= MAX_TICKS, dom + " tick count " + t.size());
        for (int i = 0; i < t.size(); i++) {
            double v = t.get(i);
            assertTrue(Double.isFinite(v), dom + " non-finite tick " + v);
            assertTrue(v >= min && v <= max, dom + " tick out of domain: " + v + " in " + t);
            if (i > 0) {
                assertTrue(v > t.get(i - 1), dom + " not strictly increasing: " + t);
            }
        }
        assertTrue(t.size() >= 2, dom + " fewer than 2 ticks for a domain with width: " + t);
    }

    @Test
    void logSpacedDomainsOfEverySignGiveFiniteDistinctInDomainTicks() {
        double[] mantissas = {1.0, 1.7, 3.3, 7.0};
        int checked = 0;
        for (int e = -15; e <= 300; e++) {
            for (double m : mantissas) {
                double w = m * Math.pow(10, e);
                if (!Double.isFinite(w * 4)) {
                    continue;
                }
                double[][] domains = {
                    {0, w}, {-w, 0}, {-w / 2, w / 2}, {-w / 3, 2 * w / 3},
                    {w, 2 * w}, {-2 * w, -w}, {3 * w, 3 * w + w}, {-4 * w, -4 * w + w},
                };
                for (double[] d : domains) {
                    assertSound(d[0], d[1]);
                    checked++;
                }
            }
        }
        assertTrue(checked > 8000, "property sweep ran " + checked + " domains");
    }

    @Test
    void theFourAuditSampleDomains() {
        // [0,1e20]: was 1001 ticks, 2 distinct.
        assertSound(0, 1e20);
        // [1e20,2e20]: was 1001 identical ticks, all below min.
        assertSound(1e20, 2e20);
        // [0,1e-14]: was 250 zero ticks.
        assertSound(0, 1e-14);
        // control: unchanged 8 distinct ticks.
        List<Double> control = new AxisScale(0, 0.7).ticks();
        assertEquals(List.of(0.0, 0.1, 0.2, 0.3, 0.4, 0.5, 0.6, 0.7), control);
        // and the huge domains really do span the domain, not one repeated value
        List<Double> big = new AxisScale(0, 1e20).ticks();
        assertEquals(0.0, big.get(0));
        assertTrue(big.get(big.size() - 1) >= 1e20 * 0.9, "last tick near max: " + big);
    }

    @Test
    void domainsNarrowerThanTheirOffsetStillNeverRepeatATick() {
        List<double[]> ds = new ArrayList<>();
        ds.add(new double[] {1e16, 1e16 + 4});
        ds.add(new double[] {1e20, 1e20 + 1e5});
        ds.add(new double[] {-1e18 - 1e3, -1e18});
        for (double[] d : ds) {
            List<Double> t = new AxisScale(d[0], d[1]).ticks();
            assertTrue(t.size() <= MAX_TICKS, "bounded " + t);
            for (int i = 0; i < t.size(); i++) {
                assertTrue(Double.isFinite(t.get(i)));
                assertTrue(t.get(i) >= d[0] && t.get(i) <= d[1], "in domain " + t);
                if (i > 0) {
                    assertTrue(t.get(i) > t.get(i - 1), "strictly increasing " + t);
                }
            }
        }
    }

    /// Sirentide 1508 (Lattice's exact review of df561abb): a snapped last tick overshot the max by
    /// less than the old tolerance, and the near-zero snap emitted 0.0 for a domain that excludes it.
    /// Both must now stay inside the exact closed interval, with the canonical control unchanged.
    @Test
    void ticksStayInsideTheExactDomainAtBothEndpoints() {
        List<Double> overshoot = new AxisScale(0.0, 0.69999999995).ticks();
        assertTrue(overshoot.stream().allMatch(v -> v >= 0.0 && v <= 0.69999999995), "overshoot " + overshoot);
        assertTrue(!overshoot.contains(0.7), "0.7 must not be emitted: " + overshoot);
        List<Double> negative = new AxisScale(-1e20, -1.0).ticks();
        assertTrue(negative.stream().allMatch(v -> v >= -1e20 && v <= -1.0), "negative " + negative);
        assertTrue(!negative.contains(0.0), "0.0 must not be emitted: " + negative);
        assertEquals(List.of(0.0, 0.1, 0.2, 0.3, 0.4, 0.5, 0.6, 0.7), new AxisScale(0.0, 0.7).ticks());
        assertSound(0.0, 0.69999999995);
        assertSound(-1e20, -1.0);
    }

    /// Sirentide 1517 (Confluence): the LOWER bound had the same gap. The first tick is a multiple at
    /// or above min, but snapping it to the step's decimals can pull it just below a min that sits on
    /// float dust: [0.7000000000000001, 1] emitted 0.7. Measured by the lead over 2,343,900 near-multiple
    /// domains on the reviewed code: 19,818 had a tick below min, 601,445 one above max; 0 and 0 after.
    @Test
    void ticksStayAboveAnExactMinThatSitsOnFloatDust() {
        double min = 0.7000000000000001;
        List<Double> t = new AxisScale(min, 1.0).ticks();
        assertTrue(t.stream().allMatch(v -> v >= min && v <= 1.0), "below min " + t);
        assertTrue(!t.contains(0.7), "0.7 is below min and must not be emitted: " + t);
        assertSound(min, 1.0);
    }
}
