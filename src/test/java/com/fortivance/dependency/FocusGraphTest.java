package com.fortivance.dependency;

import com.fortivance.dependency.ImpactReport.*;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

class FocusGraphTest {

    private static final String[] CRIT = {"CRITICAL", "HIGH", "MEDIUM", "LOW"};

    /** Origin vendor 1, `relying` vendors 101.. at depth 1, `apps` systems all via the origin, `services` services. */
    private static ImpactReport report(int relying, int apps, int services) {
        VendorLink origin = new VendorLink(1, "Origin", "HIGH", true, 0, "Origin");
        List<VendorLink> chain = new ArrayList<>(List.of(origin));
        for (int i = 0; i < relying; i++) {
            chain.add(new VendorLink(101 + i, "Relying " + i, "MEDIUM", false, 1, "Origin -> Relying " + i));
        }
        List<AffectedApplication> a = new ArrayList<>();
        for (int i = 0; i < apps; i++) {
            a.add(new AffectedApplication(1000 + i, "APP-" + i, "App " + i, CRIT[i % 4], 4, 1, "Origin", "HOSTING", i % 10 == 0, null));
        }
        List<AffectedService> s = new ArrayList<>();
        for (int i = 0; i < services; i++) {
            s.add(new AffectedService(5000 + i, "SVC-" + i, "Service " + i, CRIT[i % 4], true, 1 + i % 5, null, null,
                    i % 3 == 0 ? "DISRUPTED" : "DEGRADED", List.of("APP-" + (i % Math.max(1, apps)))));
        }
        return new ImpactReport(origin, chain, a, s, new Summary(chain.size(), apps, services, 0, 0, 0, 1, 0));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> data(Map<String, Object> graph, String key) {
        return ((List<Map<String, Object>>) graph.get(key)).stream().map(n -> (Map<String, Object>) n.get("data")).toList();
    }

    private static List<Map<String, Object>> ofType(Map<String, Object> g, String type) {
        return data(g, "nodes").stream().filter(n -> type.equals(n.get("type"))).toList();
    }

    @Test
    void smallNeighbourhoodIsShownNodeByNode() {
        Map<String, Object> g = FocusGraph.build(report(2, 5, 4), List.of(new long[]{101, 1}, new long[]{102, 1}),
                List.of(new FocusGraph.Dependency(7, "Data centre", "LOW", true)));
        assertThat(ofType(g, "GROUP")).isEmpty();
        assertThat(ofType(g, "APPLICATION")).hasSize(5);
        assertThat(ofType(g, "SERVICE")).hasSize(4);
        assertThat(data(g, "nodes")).filteredOn(n -> "v1".equals(n.get("id"))).singleElement()
                .satisfies(n -> assertThat(n.get("focus")).isEqualTo(true));
        // the vendor it relies on is drawn but not affected by its incident
        assertThat(data(g, "nodes")).filteredOn(n -> "v7".equals(n.get("id"))).singleElement()
                .satisfies(n -> assertThat(n.get("affected")).isEqualTo(false));
        assertThat(data(g, "edges")).extracting(e -> e.get("id"))
                .contains("v101-v1-SUBCONTRACTS_TO", "v1-v7-SUBCONTRACTS_TO", "a1000-v1-HOSTING");
        assertThat((Map<String, Object>) g.get("grouped")).containsEntry("applications", false).containsEntry("services", false);
    }

    @Test
    void largeLayersCollapseIntoGroupsThatKeepExactCounts() {
        Map<String, Object> g = FocusGraph.build(report(0, 480, 395), List.of(), List.of());
        List<Map<String, Object>> groups = ofType(g, "GROUP");
        assertThat(ofType(g, "APPLICATION")).isEmpty();
        assertThat(ofType(g, "SERVICE")).isEmpty();

        List<Map<String, Object>> appGroups = groups.stream().filter(n -> "APPLICATION".equals(n.get("groupOf"))).toList();
        assertThat(appGroups).extracting(n -> n.get("criticality")).containsExactly("CRITICAL", "HIGH", "MEDIUM", "LOW");
        assertThat(appGroups.stream().mapToInt(n -> (Integer) n.get("count")).sum()).isEqualTo(480);
        assertThat(appGroups.stream().mapToInt(n -> (Integer) n.get("singlePoints")).sum()).isEqualTo(48);
        assertThat(appGroups.get(0).get("label")).isEqualTo("120 critical systems (24 single points of failure)");

        List<Map<String, Object>> svcGroups = groups.stream().filter(n -> "SERVICE".equals(n.get("groupOf"))).toList();
        assertThat(svcGroups).hasSizeLessThanOrEqualTo(8);
        assertThat(svcGroups.stream().mapToInt(n -> (Integer) n.get("count")).sum()).isEqualTo(395);
        assertThat(svcGroups.get(0).get("id")).asString().startsWith("sg-DISRUPTED-");

        // edges between groups are merged, with a count of the links they stand for
        assertThat(data(g, "edges")).filteredOn(e -> "ag-CRITICAL-v1-HOSTING".equals(e.get("id"))).singleElement()
                .satisfies(e -> assertThat(e.get("count")).isEqualTo(120));
        assertThat(data(g, "nodes").size()).isLessThan(20);
    }

    @Test
    void manyRelyingVendorsCollapseByDepth() {
        List<long[]> edges = new ArrayList<>();
        for (int i = 0; i < 30; i++) edges.add(new long[]{101 + i, 1});
        Map<String, Object> g = FocusGraph.build(report(30, 3, 2), edges, List.of());
        assertThat(data(g, "nodes")).filteredOn(n -> "vg-1".equals(n.get("id"))).singleElement()
                .satisfies(n -> {
                    assertThat(n.get("count")).isEqualTo(30);
                    assertThat(n.get("label")).isEqualTo("30 vendors relying on it directly");
                });
        assertThat(data(g, "edges")).filteredOn(e -> "vg-1-v1-SUBCONTRACTS_TO".equals(e.get("id"))).singleElement()
                .satisfies(e -> assertThat(e.get("count")).isEqualTo(30));
    }

    @Test
    void manyDependenciesCollapseIntoOneGroup() {
        List<FocusGraph.Dependency> deps = new ArrayList<>();
        for (int i = 0; i < 25; i++) deps.add(new FocusGraph.Dependency(200 + i, "Sub " + i, "LOW", true));
        Map<String, Object> g = FocusGraph.build(report(0, 1, 1), List.of(), deps);
        assertThat(data(g, "nodes")).filteredOn(n -> "dg".equals(n.get("id"))).singleElement()
                .satisfies(n -> {
                    assertThat(n.get("count")).isEqualTo(25);
                    assertThat(n.get("affected")).isEqualTo(false);
                });
    }
}
