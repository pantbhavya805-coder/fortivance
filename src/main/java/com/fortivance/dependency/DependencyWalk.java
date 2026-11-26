package com.fortivance.dependency;

import java.util.*;
import java.util.function.Function;

/**
 * Breadth-first walk from the vendor where an incident happened to every vendor that relies on it, directly or
 * through other vendors. Each vendor is visited once, by its shortest route, so shared subcontractors (diamonds)
 * are counted once and cycles in imported data cannot loop. The walk stops after {@link #MAX_DEPTH} levels.
 */
public final class DependencyWalk {

    public static final int MAX_DEPTH = 10;

    /** A vendor reached by the walk: how many steps from the origin, and the vendor it was reached from. */
    public record Step(long vendorId, int depth, Long reachedFrom) { }

    private DependencyWalk() { }

    /**
     * @param origin     the vendor with the incident
     * @param relyingOn  for a set of vendor ids, the vendors that rely on each of them (one lookup per level)
     * @return the origin first, then each level in order; within a level, by vendor id
     */
    public static List<Step> walk(long origin, Function<Collection<Long>, Map<Long, List<Long>>> relyingOn) {
        List<Step> out = new ArrayList<>();
        Set<Long> visited = new HashSet<>();
        visited.add(origin);
        out.add(new Step(origin, 0, null));

        List<Long> frontier = List.of(origin);
        for (int depth = 1; depth <= MAX_DEPTH && !frontier.isEmpty(); depth++) {
            Map<Long, List<Long>> next = relyingOn.apply(frontier);
            TreeMap<Long, Long> level = new TreeMap<>();          // reached vendor -> vendor it was reached from
            for (Long from : frontier) {                          // frontier order keeps "reached from" deterministic
                for (Long v : next.getOrDefault(from, List.of())) {
                    if (!visited.contains(v)) level.putIfAbsent(v, from);
                }
            }
            for (Map.Entry<Long, Long> e : level.entrySet()) {
                visited.add(e.getKey());
                out.add(new Step(e.getKey(), depth, e.getValue()));
            }
            frontier = new ArrayList<>(level.keySet());
        }
        return out;
    }
}
