package com.fortivance.dependency;

import java.util.*;

/**
 * Concentration risk across the whole register: for every vendor, how much of the bank its failure would reach.
 * Uses the same rules as {@link ImpactService} for one vendor (the vendors relying on it through
 * {@link DependencyWalk}, their systems, the business services using those systems; a service is disrupted when one
 * of those systems is essential to it), so a vendor's row here always matches its impact panel.
 *
 * The register is read once and every vendor is computed in memory with bit sets, instead of one impact query per
 * vendor. Deterministic code only; no database access here.
 */
public final class ConcentrationAnalysis {

    public record VendorInfo(long id, String name, String riskTier, boolean fourthParty) { }
    public record AppInfo(long id, boolean critical) { }
    public record ServiceInfo(long id, boolean critical, boolean customerFacing) { }
    /** vendor_dependencies row: vendorId relies on dependsOnVendorId. */
    public record Edge(long vendorId, long dependsOnVendorId) { }
    public record AppVendor(long applicationId, long vendorId, boolean singlePoint) { }
    public record ServiceApp(long serviceId, long applicationId, boolean essential) { }

    public record Register(List<VendorInfo> vendors, List<AppInfo> applications, List<ServiceInfo> services,
                           List<Edge> edges, List<AppVendor> appVendors, List<ServiceApp> serviceApps) { }

    /** The vendor relying directly on this one that carries the most of its reach, for "via ..." in the UI. */
    public record Route(long vendorId, String name, int services) { }

    /**
     * One vendor's concentration. ownServices counts services reached through the vendor's own systems only;
     * the rest comes through vendors relying on it, the largest of which is largestRoute (null if none).
     */
    public record Entry(long vendorId, String name, String riskTier, boolean fourthParty,
                        int relyingVendors, int directlyRelying,
                        int applications, int criticalApplications, int singlePointsOfFailure,
                        int services, int disruptedServices, int criticalServices, int customerFacingServices,
                        double serviceShare, int ownServices, Route largestRoute) { }

    /** Most services first, then most critical services, then most systems; ties by name and id. */
    public static final Comparator<Entry> RANKING = Comparator.comparingInt(Entry::services).reversed()
            .thenComparing(Comparator.comparingInt(Entry::criticalServices).reversed())
            .thenComparing(Comparator.comparingInt(Entry::applications).reversed())
            .thenComparing(Entry::name, String.CASE_INSENSITIVE_ORDER)
            .thenComparingLong(Entry::vendorId);

    private ConcentrationAnalysis() { }

    /** Every vendor in the register, ranked by {@link #RANKING}. */
    public static List<Entry> rank(Register r) {
        Map<Long, Integer> appIndex = index(r.applications().stream().map(AppInfo::id).toList());
        Map<Long, Integer> serviceIndex = index(r.services().stream().map(ServiceInfo::id).toList());
        Map<Long, Integer> vendorIndex = index(r.vendors().stream().map(VendorInfo::id).toList());

        BitSet criticalApps = new BitSet(), criticalServices = new BitSet(), customerFacing = new BitSet();
        r.applications().forEach(a -> { if (a.critical()) criticalApps.set(appIndex.get(a.id())); });
        r.services().forEach(s -> {
            int i = serviceIndex.get(s.id());
            if (s.critical()) criticalServices.set(i);
            if (s.customerFacing()) customerFacing.set(i);
        });

        // vendor -> its own systems (and those where it is a single point of failure)
        Map<Long, BitSet> ownApps = new HashMap<>(), ownSinglePoints = new HashMap<>();
        for (AppVendor av : r.appVendors()) {
            Integer a = appIndex.get(av.applicationId());
            if (a == null || !vendorIndex.containsKey(av.vendorId())) continue;
            ownApps.computeIfAbsent(av.vendorId(), k -> new BitSet()).set(a);
            if (av.singlePoint()) ownSinglePoints.computeIfAbsent(av.vendorId(), k -> new BitSet()).set(a);
        }
        // system -> services using it (all, and those for which it is essential)
        BitSet[] servicesOf = new BitSet[r.applications().size()], essentialFor = new BitSet[r.applications().size()];
        for (ServiceApp sa : r.serviceApps()) {
            Integer a = appIndex.get(sa.applicationId()), s = serviceIndex.get(sa.serviceId());
            if (a == null || s == null) continue;
            (servicesOf[a] == null ? servicesOf[a] = new BitSet() : servicesOf[a]).set(s);
            if (sa.essential()) (essentialFor[a] == null ? essentialFor[a] = new BitSet() : essentialFor[a]).set(s);
        }
        // vendor -> vendors relying on it, sorted, as ImpactService reads them
        Map<Long, List<Long>> relying = new HashMap<>();
        for (Edge e : r.edges()) {
            if (vendorIndex.containsKey(e.vendorId()) && vendorIndex.containsKey(e.dependsOnVendorId())) {
                relying.computeIfAbsent(e.dependsOnVendorId(), k -> new ArrayList<>()).add(e.vendorId());
            }
        }
        relying.values().forEach(Collections::sort);

        int totalServices = r.services().size();
        Map<Long, int[]> counts = new HashMap<>();   // vendor -> {relying, apps, critApps, spof, svc, disrupted, critSvc, facing, own}
        for (VendorInfo v : r.vendors()) {
            List<DependencyWalk.Step> chain = DependencyWalk.walk(v.id(), ids -> {
                Map<Long, List<Long>> out = new HashMap<>();
                for (Long id : ids) out.put(id, relying.getOrDefault(id, List.of()));
                return out;
            });
            BitSet apps = new BitSet(), spof = new BitSet();
            for (DependencyWalk.Step s : chain) {
                apps.or(ownApps.getOrDefault(s.vendorId(), EMPTY));
                spof.or(ownSinglePoints.getOrDefault(s.vendorId(), EMPTY));
            }
            BitSet services = reach(apps, servicesOf), disrupted = reach(apps, essentialFor);
            int own = reach(ownApps.getOrDefault(v.id(), EMPTY), servicesOf).cardinality();
            counts.put(v.id(), new int[]{chain.size() - 1, apps.cardinality(), and(apps, criticalApps),
                    spof.cardinality(), services.cardinality(), disrupted.cardinality(),
                    and(services, criticalServices), and(services, customerFacing), own});
        }

        Map<Long, String> names = new HashMap<>();
        r.vendors().forEach(v -> names.put(v.id(), v.name()));
        List<Entry> out = new ArrayList<>(r.vendors().size());
        for (VendorInfo v : r.vendors()) {
            int[] c = counts.get(v.id());
            List<Long> direct = relying.getOrDefault(v.id(), List.of()).stream().filter(id -> id != v.id()).toList();
            Route route = null;
            for (Long u : direct) {
                int s = counts.get(u)[4];
                if (s > 0 && (route == null || s > route.services())) route = new Route(u, names.get(u), s);
            }
            double share = totalServices == 0 ? 0 : Math.round(c[4] * 1000.0 / totalServices) / 10.0;
            out.add(new Entry(v.id(), v.name(), v.riskTier(), v.fourthParty(), c[0], direct.size(),
                    c[1], c[2], c[3], c[4], c[5], c[6], c[7], share, c[8], route));
        }
        out.sort(RANKING);
        return out;
    }

    private static final BitSet EMPTY = new BitSet();

    private static BitSet reach(BitSet apps, BitSet[] byApp) {
        BitSet out = new BitSet();
        for (int a = apps.nextSetBit(0); a >= 0; a = apps.nextSetBit(a + 1)) {
            if (byApp[a] != null) out.or(byApp[a]);
        }
        return out;
    }

    private static int and(BitSet a, BitSet b) {
        BitSet x = (BitSet) a.clone();
        x.and(b);
        return x.cardinality();
    }

    private static Map<Long, Integer> index(List<Long> ids) {
        Map<Long, Integer> m = new HashMap<>();
        for (Long id : ids) m.putIfAbsent(id, m.size());
        return m;
    }
}
