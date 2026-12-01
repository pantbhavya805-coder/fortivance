package com.fortivance.dependency;

import com.fortivance.common.PageResult;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api")
public class DependencyController {

    /** Above this many vendors + systems + services the full graph is not sent; see {@link #focus}. */
    static final int FULL_GRAPH_LIMIT = 500;

    private final ImpactService impactService;
    private final ConcentrationService concentrationService;
    private final JdbcTemplate jdbc;

    public DependencyController(ImpactService impactService, ConcentrationService concentrationService, JdbcTemplate jdbc) {
        this.impactService = impactService;
        this.concentrationService = concentrationService;
        this.jdbc = jdbc;
    }

    /**
     * Concentration risk: every vendor ranked by how much of the bank its failure reaches (services, then critical
     * services, then systems). kind: ALL, DIRECT, FOURTH_PARTY; q: part of the name; size up to 100 (default 10).
     */
    @GetMapping("/concentration")
    public ConcentrationService.Ranking concentration(@RequestParam(required = false) String kind,
                                                      @RequestParam(required = false) String q,
                                                      @RequestParam(required = false) Integer page,
                                                      @RequestParam(required = false) Integer size) {
        return concentrationService.ranking(kind, q, page, size);
    }

    /** What breaks if this vendor has an incident? */
    @GetMapping("/impact/vendors/{vendorId}")
    public ImpactReport impact(@PathVariable long vendorId) {
        return impactService.analyse(vendorId);
    }

    /**
     * One vendor's neighbourhood, small enough to draw at any register size: vendors relying on it, the systems and
     * services its failure reaches, and the vendors it relies on. Layers above {@link FocusGraph#DETAIL_LIMIT} nodes
     * are collapsed into group nodes with counts.
     */
    @GetMapping("/dependencies/focus/{vendorId}")
    public Map<String, Object> focus(@PathVariable long vendorId) {
        ImpactReport r = impactService.analyse(vendorId);       // 404 for an unknown vendor
        List<Long> chainIds = r.vendorChain().stream().map(ImpactReport.VendorLink::id).toList();
        NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(jdbc);
        List<long[]> chainEdges = named.query(
                "SELECT vendor_id, depends_on_vendor_id FROM vendor_dependencies "
                        + "WHERE vendor_id IN (:ids) AND depends_on_vendor_id IN (:ids) ORDER BY vendor_id, depends_on_vendor_id",
                Map.of("ids", chainIds), (rs, i) -> new long[]{rs.getLong(1), rs.getLong(2)});
        List<FocusGraph.Dependency> dependencies = jdbc.query(
                "SELECT v.id, v.name, v.risk_tier, (v.parent_vendor_id IS NOT NULL) AS fourth_party "
                        + "FROM vendor_dependencies d JOIN vendors v ON v.id = d.depends_on_vendor_id "
                        + "WHERE d.vendor_id = ? ORDER BY v.name, v.id",
                (rs, i) -> new FocusGraph.Dependency(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getBoolean(4)),
                vendorId);
        return FocusGraph.build(r, chainEdges, dependencies);
    }

    /** Origin, vendor chain and exact totals, without the lists (fetch those a page at a time). */
    @GetMapping("/impact/vendors/{vendorId}/summary")
    public ImpactReport.Overview impactSummary(@PathVariable long vendorId) {
        return impactService.analyse(vendorId).overview();
    }

    /**
     * Affected business services, most urgent first. filter: ALL, DISRUPTED, CRITICAL, CUSTOMER_FACING.
     * Optional criticality (CRITICAL..LOW), impactLevel (DISRUPTED, DEGRADED) and code narrow it further, so a
     * focus-graph group or node lists exactly what it stands for.
     */
    @GetMapping("/impact/vendors/{vendorId}/services")
    public PageResult<ImpactReport.AffectedService> impactServices(@PathVariable long vendorId,
                                                                   @RequestParam(required = false) String filter,
                                                                   @RequestParam(required = false) String criticality,
                                                                   @RequestParam(required = false) String impactLevel,
                                                                   @RequestParam(required = false) String code,
                                                                   @RequestParam(required = false) Integer page,
                                                                   @RequestParam(required = false) Integer size) {
        return ImpactLists.servicePage(impactService.analyse(vendorId), filter, criticality, impactLevel, code, page, size);
    }

    /**
     * Affected applications, one entry each, single points of failure first. filter: ALL, CRITICAL, SINGLE_POINT.
     * Optional criticality (CRITICAL..LOW) and code narrow it further.
     */
    @GetMapping("/impact/vendors/{vendorId}/applications")
    public PageResult<ImpactReport.AffectedApplication> impactApplications(@PathVariable long vendorId,
                                                                           @RequestParam(required = false) String filter,
                                                                           @RequestParam(required = false) String criticality,
                                                                           @RequestParam(required = false) String code,
                                                                           @RequestParam(required = false) Integer page,
                                                                           @RequestParam(required = false) Integer size) {
        return ImpactLists.applicationPage(impactService.analyse(vendorId), filter, criticality, code, page, size);
    }

    /**
     * Whole dependency graph in Cytoscape.js format.
     * Edges point from the dependent to what it depends on:
     * service -> application -> vendor -> subcontractor.
     * With ?incidentVendorId=5, affected nodes carry affected=true.
     * A register larger than FULL_GRAPH_LIMIT nodes is not sent (a browser cannot draw it); the response then has
     * tooLarge=true, the counts and no nodes, and the page uses /dependencies/focus/{vendorId} instead.
     */
    @GetMapping("/dependencies/graph")
    public Map<String, Object> graph(@RequestParam(required = false) Long incidentVendorId) {
        Map<String, Object> counts = jdbc.queryForMap("SELECT (SELECT COUNT(*) FROM vendors) AS vendors, "
                + "(SELECT COUNT(*) FROM applications) AS applications, (SELECT COUNT(*) FROM business_services) AS services");
        long total = counts.values().stream().mapToLong(v -> ((Number) v).longValue()).sum();
        if (total > FULL_GRAPH_LIMIT) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("tooLarge", true);
            out.put("limit", FULL_GRAPH_LIMIT);
            out.put("counts", counts);
            out.put("nodes", List.of());
            out.put("edges", List.of());
            return out;
        }

        Set<String> affected = new HashSet<>();
        if (incidentVendorId != null) {
            ImpactReport r = impactService.analyse(incidentVendorId);
            r.vendorChain().forEach(v -> affected.add("v" + v.id()));
            r.applications().forEach(a -> affected.add("a" + a.id()));
            r.services().forEach(s -> affected.add("s" + s.id()));
        }

        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> edges = new ArrayList<>();

        jdbc.query("SELECT id, name, risk_tier, parent_vendor_id, outsourcing_scope FROM vendors", rs -> {
            String id = "v" + rs.getLong("id");
            boolean fourth = rs.getObject("parent_vendor_id") != null;
            nodes.add(node(id, rs.getString("name"), fourth ? "FOURTH_PARTY" : "VENDOR",
                    rs.getString("risk_tier"), affected.contains(id),
                    Map.of("outsourcingScope", rs.getString("outsourcing_scope"))));
        });

        // Vendor -> vendor it relies on: contracted subcontractors and declared shared dependencies.
        jdbc.query("SELECT vendor_id, depends_on_vendor_id, source FROM vendor_dependencies", rs -> {
            String from = "v" + rs.getLong("vendor_id"), to = "v" + rs.getLong("depends_on_vendor_id");
            Map<String, Object> e = edge(from, to, "SUBCONTRACTS_TO", affected.contains(from) && affected.contains(to));
            ((Map<String, Object>) e.get("data")).put("source", rs.getString("source"));
            edges.add(e);
        });

        jdbc.query("SELECT id, code, name, criticality FROM applications", rs -> {
            String id = "a" + rs.getLong("id");
            nodes.add(node(id, rs.getString("code") + " · " + rs.getString("name"), "APPLICATION",
                    rs.getString("criticality"), affected.contains(id), Map.of("code", rs.getString("code"))));
        });

        jdbc.query("SELECT id, code, name, criticality FROM business_services", rs -> {
            String id = "s" + rs.getLong("id");
            nodes.add(node(id, rs.getString("name"), "SERVICE",
                    rs.getString("criticality"), affected.contains(id), Map.of("code", rs.getString("code"))));
        });

        jdbc.query("SELECT application_id, vendor_id, dependency_type, is_single_point FROM application_vendor_dependencies", rs -> {
            String a = "a" + rs.getLong("application_id"), v = "v" + rs.getLong("vendor_id");
            Map<String, Object> e = edge(a, v, rs.getString("dependency_type"), affected.contains(a) && affected.contains(v));
            ((Map<String, Object>) e.get("data")).put("singlePoint", rs.getBoolean("is_single_point"));
            edges.add(e);
        });

        jdbc.query("SELECT business_service_id, application_id, is_essential FROM service_application_dependencies", rs -> {
            String s = "s" + rs.getLong("business_service_id"), a = "a" + rs.getLong("application_id");
            Map<String, Object> e = edge(s, a, "USES", affected.contains(s) && affected.contains(a));
            ((Map<String, Object>) e.get("data")).put("essential", rs.getBoolean("is_essential"));
            edges.add(e);
        });

        return Map.of("nodes", nodes, "edges", edges);
    }

    private static Map<String, Object> node(String id, String label, String type, String tier,
                                            boolean affected, Map<String, Object> extra) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        data.put("label", label);
        data.put("type", type);
        data.put("tier", tier);
        data.put("affected", affected);
        data.putAll(extra);
        return Map.of("data", data);
    }

    private static Map<String, Object> edge(String source, String target, String kind, boolean affected) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", source + "-" + target + "-" + kind);
        data.put("source", source);
        data.put("target", target);
        data.put("kind", kind);
        data.put("affected", affected);
        return Map.of("data", data);
    }
}
