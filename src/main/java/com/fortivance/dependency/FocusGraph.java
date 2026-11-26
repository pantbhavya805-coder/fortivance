package com.fortivance.dependency;

import com.fortivance.dependency.ImpactReport.AffectedApplication;
import com.fortivance.dependency.ImpactReport.AffectedService;
import com.fortivance.dependency.ImpactReport.VendorLink;

import java.util.*;

/**
 * The neighbourhood of one vendor, small enough to draw: the vendors relying on it, the systems and business
 * services its failure reaches, and the vendors it relies on itself. Each layer is shown node by node up to
 * {@link #DETAIL_LIMIT}; above that the layer is collapsed into group nodes (systems by criticality, services by
 * impact level and criticality, relying vendors by depth) that carry their counts. Output is in Cytoscape.js
 * format, like the full graph, so the page can draw either.
 *
 * Built from an {@link ImpactReport}, so its numbers always agree with the impact panel. No database access here.
 */
public final class FocusGraph {

    public static final int DETAIL_LIMIT = 20;

    private static final List<String> CRITICALITY = List.of("CRITICAL", "HIGH", "MEDIUM", "LOW");

    /** A vendor the focus vendor relies on (its subcontractor), drawn to the right of it. */
    public record Dependency(long id, String name, String riskTier, boolean fourthParty) { }

    private FocusGraph() { }

    /**
     * @param r            impact report for the focus vendor
     * @param chainEdges   vendor_dependencies rows (vendor_id, depends_on_vendor_id) where both ends are in the chain
     * @param dependencies vendors the focus vendor relies on
     */
    public static Map<String, Object> build(ImpactReport r, List<long[]> chainEdges, List<Dependency> dependencies) {
        Map<String, Map<String, Object>> nodes = new LinkedHashMap<>();
        Map<String, Map<String, Object>> edges = new LinkedHashMap<>();

        // ---- vendors: the focus vendor and every vendor relying on it
        VendorLink origin = r.origin();
        List<VendorLink> relying = r.vendorChain().stream().filter(v -> v.id() != origin.id()).toList();
        boolean groupVendors = relying.size() > DETAIL_LIMIT;
        Map<Long, String> vendorNode = new HashMap<>();
        vendorNode.put(origin.id(), "v" + origin.id());
        nodes.put("v" + origin.id(), vendorNode(origin.id(), origin.name(), origin.riskTier(), origin.fourthParty(), true, true));
        if (groupVendors) {
            Map<Integer, List<VendorLink>> byDepth = new TreeMap<>();
            relying.forEach(v -> byDepth.computeIfAbsent(v.depth(), k -> new ArrayList<>()).add(v));
            byDepth.forEach((depth, list) -> {
                String id = "vg-" + depth;
                list.forEach(v -> vendorNode.put(v.id(), id));
                nodes.put(id, group(id, list.size() + (list.size() == 1 ? " vendor" : " vendors")
                        + (depth == 1 ? " relying on it directly" : " relying on it at depth " + depth),
                        "VENDOR", null, list.size(), Map.of("depth", depth)));
            });
        } else {
            relying.forEach(v -> {
                vendorNode.put(v.id(), "v" + v.id());
                nodes.put("v" + v.id(), vendorNode(v.id(), v.name(), v.riskTier(), v.fourthParty(), true, false));
            });
        }
        for (long[] e : chainEdges) {
            String from = vendorNode.get(e[0]), to = vendorNode.get(e[1]);
            if (from != null && to != null && !from.equals(to)) addEdge(edges, from, to, "SUBCONTRACTS_TO", true);
        }

        // ---- vendors the focus vendor relies on (not affected by its incident, shown for context)
        boolean groupDependencies = dependencies.size() > DETAIL_LIMIT;
        if (groupDependencies) {
            nodes.put("dg", group("dg", dependencies.size() + " vendors it relies on", "VENDOR", null,
                    dependencies.size(), Map.of("relation", "DEPENDS_ON")));
            addEdge(edges, "v" + origin.id(), "dg", "SUBCONTRACTS_TO", false);
        } else {
            for (Dependency d : dependencies) {
                String id = "v" + d.id();
                nodes.putIfAbsent(id, vendorNode(d.id(), d.name(), d.riskTier(), d.fourthParty(), false, false));
                addEdge(edges, "v" + origin.id(), id, "SUBCONTRACTS_TO", false);
            }
        }

        // ---- systems
        List<AffectedApplication> apps = ImpactLists.distinctApplications(r.applications());
        boolean groupApps = apps.size() > DETAIL_LIMIT;
        Map<Long, String> appNode = new HashMap<>();
        Map<String, Long> appIdByCode = new HashMap<>();
        if (groupApps) {
            Map<String, int[]> counts = new LinkedHashMap<>();       // criticality -> {systems, single points}
            for (AffectedApplication a : apps) {
                String crit = criticality(a.criticality());
                int[] c = counts.computeIfAbsent(crit, k -> new int[2]);
                c[0]++;
                if (a.singlePointOfFailure()) c[1]++;
                appNode.put(a.id(), "ag-" + crit);
            }
            for (String crit : CRITICALITY) {
                int[] c = counts.get(crit);
                if (c == null) continue;
                String label = c[0] + " " + crit.toLowerCase(Locale.ROOT) + (c[0] == 1 ? " system" : " systems")
                        + (c[1] > 0 ? " (" + c[1] + " single " + (c[1] == 1 ? "point" : "points") + " of failure)" : "");
                nodes.put("ag-" + crit, group("ag-" + crit, label, "APPLICATION", crit, c[0],
                        Map.of("criticality", crit, "singlePoints", c[1])));
            }
        } else {
            for (AffectedApplication a : apps) {
                String id = "a" + a.id();
                appNode.put(a.id(), id);
                Map<String, Object> extra = new LinkedHashMap<>();
                extra.put("code", a.code());
                extra.put("singlePoint", a.singlePointOfFailure());
                nodes.put(id, node(id, a.code() + " · " + a.name(), "APPLICATION", a.criticality(), true, extra));
            }
        }
        for (AffectedApplication a : r.applications()) {
            appIdByCode.put(a.code(), a.id());
            String from = appNode.get(a.id()), to = vendorNode.get(a.viaVendorId());
            if (from != null && to != null) addEdge(edges, from, to, a.dependencyType(), true);
        }

        // ---- business services
        List<AffectedService> services = ImpactLists.servicesByUrgency(r.services());
        boolean groupServices = services.size() > DETAIL_LIMIT;
        for (AffectedService s : services) {
            String id;
            if (groupServices) {
                String crit = criticality(s.criticality());
                id = "sg-" + s.impactLevel() + "-" + crit;
                Map<String, Object> g = nodes.get(id);
                if (g == null) {
                    g = group(id, "", "SERVICE", crit, 0, Map.of("impactLevel", s.impactLevel(), "criticality", crit));
                    nodes.put(id, g);
                }
                Map<String, Object> data = data(g);
                int count = (Integer) data.get("count") + 1;
                data.put("count", count);
                data.put("label", count + " " + s.impactLevel().toLowerCase(Locale.ROOT) + " "
                        + crit.toLowerCase(Locale.ROOT) + (count == 1 ? " service" : " services"));
            } else {
                id = "s" + s.id();
                Map<String, Object> extra = new LinkedHashMap<>();
                extra.put("code", s.code());
                extra.put("impactLevel", s.impactLevel());
                extra.put("impactToleranceHours", s.impactToleranceHours());
                nodes.put(id, node(id, s.name(), "SERVICE", s.criticality(), true, extra));
            }
            for (String code : s.viaApplications()) {
                Long appId = appIdByCode.get(code);
                String to = appId == null ? null : appNode.get(appId);
                if (to != null) addEdge(edges, id, to, "USES", true);
            }
        }

        Map<String, Object> grouped = new LinkedHashMap<>();
        grouped.put("vendors", groupVendors);
        grouped.put("dependencies", groupDependencies);
        grouped.put("applications", groupApps);
        grouped.put("services", groupServices);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("focus", Map.of("id", origin.id(), "name", origin.name()));
        out.put("summary", r.summary());
        out.put("grouped", grouped);
        out.put("detailLimit", DETAIL_LIMIT);
        out.put("nodes", new ArrayList<>(nodes.values()));
        out.put("edges", new ArrayList<>(edges.values()));
        return out;
    }

    private static String criticality(String c) {
        return CRITICALITY.contains(c) ? c : "LOW";
    }

    private static Map<String, Object> vendorNode(long id, String name, String tier, boolean fourthParty,
                                                  boolean affected, boolean focus) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("vendorId", id);
        if (focus) extra.put("focus", true);
        return node("v" + id, name, fourthParty ? "FOURTH_PARTY" : "VENDOR", tier, affected, extra);
    }

    private static Map<String, Object> group(String id, String label, String groupOf, String tier, int count,
                                             Map<String, Object> filter) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("groupOf", groupOf);
        extra.put("count", count);
        extra.putAll(filter);
        return node(id, label, "GROUP", tier, !"dg".equals(id), extra);
    }

    private static Map<String, Object> node(String id, String label, String type, String tier, boolean affected,
                                            Map<String, Object> extra) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        data.put("label", label);
        data.put("type", type);
        data.put("tier", tier);
        data.put("affected", affected);
        data.putAll(extra);
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("data", data);
        return n;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(Map<String, Object> element) {
        return (Map<String, Object>) element.get("data");
    }

    /** One edge per (source, target, kind); a repeated link increases its count. */
    private static void addEdge(Map<String, Map<String, Object>> edges, String source, String target, String kind,
                                boolean affected) {
        String id = source + "-" + target + "-" + kind;
        Map<String, Object> e = edges.get(id);
        if (e != null) {
            Map<String, Object> d = data(e);
            d.put("count", (Integer) d.get("count") + 1);
            return;
        }
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("id", id);
        d.put("source", source);
        d.put("target", target);
        d.put("kind", kind);
        d.put("affected", affected);
        d.put("count", 1);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("data", d);
        edges.put(id, m);
    }
}
