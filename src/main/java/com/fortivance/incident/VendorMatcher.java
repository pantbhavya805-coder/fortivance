package com.fortivance.incident;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;

/** Deterministic vendor resolution and sender checks (no tokens spent). */
@Component
public class VendorMatcher {

    public record VendorRow(long id, String name, String emailDomain, Long parentId, String key) { }

    public record Match(VendorRow reporter, VendorRow affected, List<String> flags) { }

    private final JdbcTemplate jdbc;

    public VendorMatcher(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<VendorRow> all() {
        return jdbc.query("SELECT id, name, email_domain, parent_vendor_id FROM vendors ORDER BY id", (rs, i) -> {
            String name = rs.getString("name");
            return new VendorRow(rs.getLong("id"), name, rs.getString("email_domain"),
                    (Long) rs.getObject("parent_vendor_id"), key(name));
        });
    }

    public Match match(String reportingName, String affectedName, String senderEmail) {
        return match(all(), reportingName, affectedName, senderEmail);
    }

    /**
     * Resolves the reporter and the affected vendor and raises sender flags.
     * The reporter is the vendor the notice names; when it names none we fall back to the owner of the sender's
     * domain. A sender domain that is not the named vendor's registered domain is a SENDER_DOMAIN_MISMATCH, also
     * when the domain belongs to a different registered vendor (a notice signed by one vendor but sent from
     * another's mailbox), and that withholds the response plan.
     */
    static Match match(List<VendorRow> vendors, String reportingName, String affectedName, String senderEmail) {
        List<String> flags = new ArrayList<>();
        String domain = domainOf(senderEmail);

        VendorRow byDomain = domain == null ? null :
                vendors.stream().filter(v -> domain.equalsIgnoreCase(v.emailDomain())).findFirst().orElse(null);
        NameMatch named = byName(vendors, reportingName);
        // A full-name match stands on its own. A match on the first word only ("PayRail Ventures") is accepted
        // when the sender's domain belongs to that same vendor, or when there is no sender address to contradict it.
        VendorRow byName = named == null ? null
                : named.full() || domain == null || (byDomain != null && byDomain.id() == named.vendor().id())
                ? named.vendor() : null;
        VendorRow reporter = byName != null ? byName : byDomain;

        if (reporter == null) {
            flags.add("REPORTER_NOT_IN_REGISTRY");
        } else if (domain == null) {
            flags.add("SENDER_UNKNOWN");
        } else if (!domain.equalsIgnoreCase(reporter.emailDomain())) {
            flags.add("SENDER_DOMAIN_MISMATCH: " + domain + " is not the registered domain " + reporter.emailDomain()
                    + (byDomain != null ? " (it belongs to " + byDomain.name() + ")" : ""));
        }

        NameMatch affectedMatch = byName(vendors, affectedName);
        VendorRow affected = affectedMatch == null ? reporter : affectedMatch.vendor();

        if (reporter != null && affected != null && affected.id() != reporter.id()
                && !Objects.equals(affected.parentId(), reporter.id())) {
            flags.add("AFFECTED_VENDOR_NOT_IN_REPORTER_CHAIN");
        }
        return new Match(reporter, affected, flags);
    }

    /**
     * The registered vendors a notice mentions, for the extraction prompt's spelling hint. Sending the whole register
     * does not scale: with 5,000 vendors it is about 130,000 tokens per notice. A vendor is mentioned when the notice
     * contains its registered name (legal words ignored), its email domain, or its first word (4 characters or
     * more). Full names come first, then domains, then first words; at most {@code limit} vendors.
     */
    static List<VendorRow> mentionedIn(List<VendorRow> vendors, String text, int limit) {
        if (text == null || text.isBlank()) return List.of();
        String compactText = compact(text);
        String lower = text.toLowerCase();
        record Hit(VendorRow vendor, int rank) { }
        List<Hit> hits = new ArrayList<>();
        for (VendorRow v : vendors) {
            String reg = compact(withoutLegalWords(v.name()));
            int rank = !reg.isEmpty() && compactText.contains(reg) ? 0
                    : v.emailDomain() != null && !v.emailDomain().isBlank() && lower.contains(v.emailDomain().toLowerCase()) ? 1
                    : v.key().length() >= 4 && compactText.contains(v.key()) ? 2
                    : -1;
            if (rank >= 0) hits.add(new Hit(v, rank));
        }
        return hits.stream()
                .sorted(Comparator.comparingInt(Hit::rank).thenComparingLong(h -> h.vendor().id()))
                .limit(limit)
                .map(Hit::vendor)
                .toList();
    }

    /** A vendor found from a name; full is false when only its first word matched. */
    record NameMatch(VendorRow vendor, boolean full) { }

    private static final java.util.Set<String> LEGAL_WORDS =
            java.util.Set.of("pvt", "private", "ltd", "limited", "llp", "inc", "co", "company");

    /**
     * Finds the vendor a name refers to.
     * Full match: the name contains the vendor's registered name (legal suffix such as "Pvt Ltd" ignored), or is a
     * leading part of it at least as long as its first word ("NimbusCloud" for NimbusCloud Infra). The longest
     * registered name wins, so "NimbusCloud" never resolves to "Nimbus" Analytics.
     * First-word match: only the vendor's first word appears ("PayRail Ventures"); the longest first word wins.
     */
    static NameMatch byName(List<VendorRow> vendors, String name) {
        if (name == null || name.isBlank()) return null;
        String n = compact(name);
        String bare = compact(withoutLegalWords(name));
        VendorRow full = vendors.stream().filter(v -> !v.key().isEmpty()).filter(v -> {
                    String reg = compact(withoutLegalWords(v.name()));
                    return n.contains(reg) || (bare.length() >= v.key().length() && reg.startsWith(bare));
                })
                .max(Comparator.comparingInt((VendorRow v) -> compact(withoutLegalWords(v.name())).length())
                        .thenComparing(v -> -v.id()))
                .orElse(null);
        if (full != null) return new NameMatch(full, true);
        VendorRow first = vendors.stream().filter(v -> !v.key().isEmpty() && n.contains(v.key()))
                .max(Comparator.comparingInt((VendorRow v) -> v.key().length()).thenComparing(v -> -v.id()))
                .orElse(null);
        return first == null ? null : new NameMatch(first, false);
    }

    private static String compact(String s) {
        return s.toLowerCase().replaceAll("[^a-z0-9]", "");
    }

    /** "PayRail Switching Services Pvt. Ltd." -> "PayRail Switching Services" */
    private static String withoutLegalWords(String name) {
        List<String> words = new ArrayList<>(List.of(name.trim().split("[\\s.,()]+")));
        while (!words.isEmpty() && LEGAL_WORDS.contains(words.get(words.size() - 1).toLowerCase())) {
            words.remove(words.size() - 1);
        }
        return String.join(" ", words);
    }

    /** "NimbusCloud Infra Pvt Ltd" -> "nimbuscloud" */
    static String key(String name) {
        return name.toLowerCase().split("\\s+")[0].replaceAll("[^a-z0-9]", "");
    }

    static String domainOf(String email) {
        if (email == null) return null;
        int at = email.indexOf('@');
        return at < 0 ? null : email.substring(at + 1).trim().toLowerCase().replaceAll("[>\\s]+$", "");
    }
}
