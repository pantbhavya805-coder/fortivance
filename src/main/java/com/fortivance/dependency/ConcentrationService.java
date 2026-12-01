package com.fortivance.dependency;

import com.fortivance.common.PageResult;
import com.fortivance.dependency.ConcentrationAnalysis.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

/** Reads the register in six queries and ranks every vendor by {@link ConcentrationAnalysis}. */
@Service
public class ConcentrationService {

    public static final int DEFAULT_PAGE_SIZE = 10;
    public static final int MAX_PAGE_SIZE = 100;
    private static final Set<String> KINDS = Set.of("ALL", "DIRECT", "FOURTH_PARTY");

    /** A page of the ranking, with the register totals the shares are taken from. */
    public record Ranking(int totalVendors, int totalApplications, int totalServices, PageResult<Entry> vendors) { }

    private final JdbcTemplate jdbc;

    public ConcentrationService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * @param kind ALL (default), DIRECT or FOURTH_PARTY (vendors the bank does not contract directly)
     * @param q    optional part of the vendor name
     */
    public Ranking ranking(String kind, String q, Integer page, Integer size) {
        String k = kind == null || kind.isBlank() ? "ALL" : kind.trim().toUpperCase(Locale.ROOT);
        if (!KINDS.contains(k)) throw new ResponseStatusException(BAD_REQUEST, "kind must be one of [ALL, DIRECT, FOURTH_PARTY].");
        int p = page == null ? 0 : page;
        int s = size == null ? DEFAULT_PAGE_SIZE : size;
        if (p < 0) throw new ResponseStatusException(BAD_REQUEST, "page must be 0 or more.");
        if (s < 1 || s > MAX_PAGE_SIZE) {
            throw new ResponseStatusException(BAD_REQUEST, "size must be between 1 and " + MAX_PAGE_SIZE + ".");
        }

        Register register = load();
        Predicate<Entry> filter = switch (k) {
            case "DIRECT" -> e -> !e.fourthParty();
            case "FOURTH_PARTY" -> Entry::fourthParty;
            default -> e -> true;
        };
        String needle = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        if (!needle.isEmpty()) filter = filter.and(e -> e.name().toLowerCase(Locale.ROOT).contains(needle));

        List<Entry> ranked = ConcentrationAnalysis.rank(register).stream().filter(filter).toList();
        return new Ranking(register.vendors().size(), register.applications().size(), register.services().size(),
                PageResult.of(ranked, p, s));
    }

    Register load() {
        return new Register(
                jdbc.query("SELECT id, name, risk_tier, (parent_vendor_id IS NOT NULL) FROM vendors",
                        (rs, i) -> new VendorInfo(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getBoolean(4))),
                jdbc.query("SELECT id, criticality = 'CRITICAL' FROM applications",
                        (rs, i) -> new AppInfo(rs.getLong(1), rs.getBoolean(2))),
                jdbc.query("SELECT id, criticality = 'CRITICAL', is_customer_facing FROM business_services",
                        (rs, i) -> new ServiceInfo(rs.getLong(1), rs.getBoolean(2), rs.getBoolean(3))),
                jdbc.query("SELECT vendor_id, depends_on_vendor_id FROM vendor_dependencies",
                        (rs, i) -> new Edge(rs.getLong(1), rs.getLong(2))),
                jdbc.query("SELECT application_id, vendor_id, is_single_point FROM application_vendor_dependencies",
                        (rs, i) -> new AppVendor(rs.getLong(1), rs.getLong(2), rs.getBoolean(3))),
                jdbc.query("SELECT business_service_id, application_id, is_essential FROM service_application_dependencies",
                        (rs, i) -> new ServiceApp(rs.getLong(1), rs.getLong(2), rs.getBoolean(3))));
    }
}
