package com.fortivance.dependency;

import com.fortivance.dependency.DependencyWalk.Step;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

class DependencyWalkTest {

    /** Edges as "vendor relies on dependency" pairs; the walk asks, per level, who relies on the given vendors. */
    private static Function<Collection<Long>, Map<Long, List<Long>>> graph(long[][] reliesOn, List<Integer> calls) {
        return ids -> {
            calls.add(ids.size());
            Map<Long, List<Long>> out = new HashMap<>();
            for (long[] e : reliesOn) {
                if (ids.contains(e[1])) out.computeIfAbsent(e[1], k -> new ArrayList<>()).add(e[0]);
            }
            return out;
        };
    }

    private static List<Step> walk(long origin, long[][] reliesOn) {
        return DependencyWalk.walk(origin, graph(reliesOn, new ArrayList<>()));
    }

    @Test
    void simpleChainMatchesTheOldSingleParentTrace() {
        // NimbusCloud (1) relies on SecureVault (5): an incident at SecureVault reaches NimbusCloud at depth 1.
        List<Step> steps = walk(5, new long[][]{{1, 5}});
        assertThat(steps).containsExactly(new Step(5, 0, null), new Step(1, 1, 5L));
    }

    @Test
    void vendorWithNobodyRelyingOnItReachesOnlyItself() {
        assertThat(walk(2, new long[][]{{1, 5}})).containsExactly(new Step(2, 0, null));
    }

    @Test
    void sharedSubcontractorReachesEveryVendorThatUsesIt() {
        // Data centre 9 is used by vendors 1, 2 and 3.
        List<Step> steps = walk(9, new long[][]{{1, 9}, {2, 9}, {3, 9}});
        assertThat(steps).extracting(Step::vendorId).containsExactly(9L, 1L, 2L, 3L);
        assertThat(steps).filteredOn(s -> s.depth() == 1).hasSize(3);
    }

    @Test
    void diamondCountsEachVendorOnceByItsShortestRoute() {
        // 9 <- 1 <- 4, 9 <- 2 <- 4, and 4 also relies on 9 directly: 4 must appear once, at depth 1.
        List<Step> steps = walk(9, new long[][]{{1, 9}, {2, 9}, {4, 1}, {4, 2}, {4, 9}});
        assertThat(steps).extracting(Step::vendorId).containsExactly(9L, 1L, 2L, 4L);
        assertThat(steps).filteredOn(s -> s.vendorId() == 4).singleElement()
                .isEqualTo(new Step(4, 1, 9L));
    }

    @Test
    void diamondAtTheSecondLevelKeepsTheFirstRouteDeterministically() {
        // 9 <- 1 <- 4 and 9 <- 2 <- 4: 4 is reached at depth 2 via the lower vendor id (1).
        List<Step> steps = walk(9, new long[][]{{2, 9}, {1, 9}, {4, 2}, {4, 1}});
        assertThat(steps).contains(new Step(4, 2, 1L));
        assertThat(steps).hasSize(4);
    }

    @Test
    void cyclesInImportedDataDoNotLoop() {
        // 1 relies on 2, 2 relies on 3, 3 relies on 1.
        List<Integer> calls = new ArrayList<>();
        List<Step> steps = DependencyWalk.walk(1, graph(new long[][]{{1, 2}, {2, 3}, {3, 1}}, calls));
        assertThat(steps).extracting(Step::vendorId).containsExactly(1L, 3L, 2L);
        assertThat(calls).hasSizeLessThanOrEqualTo(3);
    }

    @Test
    void stopsAtTheDepthLimit() {
        // A chain of 15 vendors: 0 <- 1 <- 2 <- ... <- 14.
        long[][] edges = new long[14][];
        for (int i = 1; i < 15; i++) edges[i - 1] = new long[]{i, i - 1};
        List<Integer> calls = new ArrayList<>();
        List<Step> steps = DependencyWalk.walk(0, graph(edges, calls));
        assertThat(steps).hasSize(DependencyWalk.MAX_DEPTH + 1);
        assertThat(steps.get(steps.size() - 1).depth()).isEqualTo(DependencyWalk.MAX_DEPTH);
        assertThat(calls).hasSize(DependencyWalk.MAX_DEPTH);
    }
}
