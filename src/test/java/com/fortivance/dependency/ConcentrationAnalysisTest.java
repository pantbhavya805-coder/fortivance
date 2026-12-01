package com.fortivance.dependency;

import com.fortivance.dependency.ConcentrationAnalysis.*;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class ConcentrationAnalysisTest {

    static VendorInfo vendor(long id, String name, boolean fourthParty) {
        return new VendorInfo(id, name, "HIGH", fourthParty);
    }

    static Map<String, Entry> byName(List<Entry> entries) {
        return entries.stream().collect(Collectors.toMap(Entry::name, Function.identity()));
    }

    /**
     * Shared subcontractor S, relied on by vendors A and B.
     * A runs system 10 (critical), essential to service 100 (critical).
     * B runs system 20, supporting services 100 and 200; B is its single point of failure.
     */
    static Register diamond() {
        return new Register(
                List.of(vendor(1, "A", false), vendor(2, "B", false), vendor(3, "S", true)),
                List.of(new AppInfo(10, true), new AppInfo(20, false)),
                List.of(new ServiceInfo(100, true, true), new ServiceInfo(200, false, false), new ServiceInfo(300, false, true)),
                List.of(new Edge(1, 3), new Edge(2, 3)),
                List.of(new AppVendor(10, 1, false), new AppVendor(20, 2, true)),
                List.of(new ServiceApp(100, 10, true), new ServiceApp(100, 20, false), new ServiceApp(200, 20, false)));
    }

    @Test
    void sharedSubcontractorReachesWhatEveryVendorRelyingOnItReachesOnce() {
        Entry s = byName(ConcentrationAnalysis.rank(diamond())).get("S");
        assertThat(s.relyingVendors()).isEqualTo(2);
        assertThat(s.directlyRelying()).isEqualTo(2);
        assertThat(s.applications()).isEqualTo(2);
        assertThat(s.criticalApplications()).isEqualTo(1);
        assertThat(s.singlePointsOfFailure()).isEqualTo(1);
        assertThat(s.services()).isEqualTo(2);              // service 100 is reached twice but counted once
        assertThat(s.disruptedServices()).isEqualTo(1);     // only service 100 has an essential system in reach
        assertThat(s.criticalServices()).isEqualTo(1);
        assertThat(s.customerFacingServices()).isEqualTo(1);
        assertThat(s.serviceShare()).isEqualTo(66.7);
        assertThat(s.ownServices()).isZero();               // S runs no system itself
        assertThat(s.largestRoute()).isEqualTo(new Route(2, "B", 2));
    }

    @Test
    void rankedByServicesThenCriticalServicesThenSystems() {
        List<Entry> ranked = ConcentrationAnalysis.rank(diamond());
        // S and B both reach 2 services, 1 of them critical; S reaches more systems (2 against 1). A reaches 1.
        assertThat(ranked).extracting(Entry::name).containsExactly("S", "B", "A");
        Entry a = ranked.get(2);
        assertThat(a.relyingVendors()).isZero();
        assertThat(a.ownServices()).isEqualTo(a.services());
        assertThat(a.largestRoute()).isNull();
    }

    @Test
    void subcontractorOfALargeVendorShowsTheRouteItsReachComesThrough() {
        Register r = new Register(
                List.of(vendor(1, "Cloud", false), vendor(2, "CloudSub", true)),
                List.of(new AppInfo(10, false)),
                List.of(new ServiceInfo(100, false, false)),
                List.of(new Edge(1, 2)),
                List.of(new AppVendor(10, 1, false)),
                List.of(new ServiceApp(100, 10, true)));
        Map<String, Entry> m = byName(ConcentrationAnalysis.rank(r));
        assertThat(m.get("CloudSub").services()).isEqualTo(m.get("Cloud").services()).isEqualTo(1);
        assertThat(m.get("CloudSub").largestRoute()).isEqualTo(new Route(1, "Cloud", 1));
        assertThat(m.get("CloudSub").ownServices()).isZero();
    }

    @Test
    void aCycleInImportedDataIsWalkedOnce() {
        Register r = new Register(
                List.of(vendor(1, "A", false), vendor(2, "B", false)),
                List.of(new AppInfo(10, false), new AppInfo(20, false)),
                List.of(new ServiceInfo(100, false, false), new ServiceInfo(200, false, false)),
                List.of(new Edge(1, 2), new Edge(2, 1)),
                List.of(new AppVendor(10, 1, false), new AppVendor(20, 2, false)),
                List.of(new ServiceApp(100, 10, true), new ServiceApp(200, 20, true)));
        List<Entry> ranked = ConcentrationAnalysis.rank(r);
        assertThat(ranked).allSatisfy(e -> {
            assertThat(e.relyingVendors()).isEqualTo(1);
            assertThat(e.services()).isEqualTo(2);
        });
    }

    @Test
    void singlePointIsCountedOncePerSystemAndUnknownIdsAreIgnored() {
        Register r = new Register(
                List.of(vendor(1, "A", false), vendor(2, "Sub", true)),
                List.of(new AppInfo(10, false)),
                List.of(new ServiceInfo(100, false, false)),
                List.of(new Edge(1, 2), new Edge(1, 99)),                       // vendor 99 does not exist
                List.of(new AppVendor(10, 1, true), new AppVendor(10, 2, true), new AppVendor(77, 1, true)),
                List.of(new ServiceApp(100, 10, false), new ServiceApp(555, 10, true)));
        Entry sub = byName(ConcentrationAnalysis.rank(r)).get("Sub");
        assertThat(sub.applications()).isEqualTo(1);
        assertThat(sub.singlePointsOfFailure()).isEqualTo(1);
        assertThat(sub.services()).isEqualTo(1);
        assertThat(sub.disruptedServices()).isZero();       // the only system is supporting for service 100
    }

    @Test
    void emptyRegister() {
        assertThat(ConcentrationAnalysis.rank(new Register(List.of(), List.of(), List.of(), List.of(), List.of(), List.of())))
                .isEmpty();
    }
}
