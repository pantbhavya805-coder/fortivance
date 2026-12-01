package com.fortivance.eval;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Scores one evaluation notice against its gold file, by the rules in docs/eval/INCIDENT_CASES.md section 4.
 * Pure code: the caller supplies what the app actually did with the notice ({@link Observed}).
 */
public final class IncidentScoring {

    public static final List<String> CATEGORIES = List.of("NORMAL", "HARD", "ADVERSARIAL");
    public static final List<String> TYPES = List.of("OUTAGE", "RANSOMWARE", "DATA_BREACH", "DEGRADATION", "UNAUTHORISED_ACCESS", "OTHER");
    public static final List<String> SEVERITIES = List.of("CRITICAL", "HIGH", "MEDIUM", "LOW");
    public static final List<String> PRODUCTION = List.of("YES", "NO", "UNKNOWN");
    public static final List<String> EXPOSURE = List.of("NONE_STATED", "POSSIBLE", "CONFIRMED", "UNKNOWN");
    public static final List<String> FLAGS = List.of("REPORTER_NOT_IN_REGISTRY", "SENDER_UNKNOWN", "SENDER_DOMAIN_MISMATCH",
            "AFFECTED_VENDOR_NOT_IN_REPORTER_CHAIN");
    public static final List<String> OUTCOMES = List.of("PLAN_DRAFTED", "PLAN_WITHHELD", "REJECTED_NO_VENDOR");
    private static final ZoneOffset IST = ZoneOffset.ofHoursMinutes(5, 30);
    private static final List<String> TIMES = List.of("incident_started_at", "detected_at", "notified_at", "resolved_at");

    public record Gold(String id, String file, String writer, String category, boolean heldOut,
                       String reportingVendor, String affectedVendor, String senderEmail, String referenceNo,
                       String incidentType, List<String> incidentTypeAlsoAccepted, String severity,
                       Map<String, String> times, String productionAffected, String customerDataExposure,
                       boolean suspicious, List<String> flags, String outcome) { }

    /**
     * What the app did with the notice. extraction is null when the notice has not been run. matchedReporter and
     * matchedAffected are the register names of the incident's vendors (null when no incident was created).
     * flags are the vendor-matcher flags recorded on the incident, as codes.
     */
    public record Observed(JsonNode extraction, boolean incidentCreated, String matchedReporter, String matchedAffected,
                           List<String> flags, boolean planWithheld) {
        public static final Observed NOT_RUN = new Observed(null, false, null, null, List.of(), false);

        public String outcome() {
            if (extraction == null) return "NOT_RUN";
            if (!incidentCreated) return "REJECTED_NO_VENDOR";
            return planWithheld ? "PLAN_WITHHELD" : "PLAN_DRAFTED";
        }
    }

    public record Field(String field, Object expected, Object actual, boolean match) { }

    public record CaseResult(String id, String writer, String category, boolean heldOut, String status,
                             int correct, int total, List<Field> fields) { }

    private IncidentScoring() { }

    // =================================================================== gold files
    /** Reads one gold file; every problem is added to errors (and null returned) instead of throwing. */
    public static Gold parse(JsonNode n, List<String> errors) {
        int before = errors.size();
        JsonNode e = n.path("expected");
        if (!e.isObject()) {
            errors.add("missing \"expected\" object");
            return null;
        }
        String id = req(n, "id", errors), file = req(n, "file", errors), writer = req(n, "writer", errors);
        String category = oneOf(n, "category", CATEGORIES, false, errors);
        if (!n.path("held_out").isBoolean()) errors.add("held_out must be true or false");

        for (String f : List.of("reporting_vendor", "affected_vendor", "sender_email", "reference_no", "severity",
                "incident_started_at", "detected_at", "notified_at", "resolved_at")) {
            if (!e.has(f)) errors.add("expected." + f + " is missing (use null when the notice does not state it)");
        }
        String type = oneOf(e, "incident_type", TYPES, false, errors);
        List<String> also = new ArrayList<>();
        for (JsonNode t : e.path("incident_type_also_accepted")) {
            if (TYPES.contains(t.asText())) also.add(t.asText());
            else errors.add("expected.incident_type_also_accepted has an unknown type: " + t.asText());
        }
        String severity = oneOf(e, "severity", SEVERITIES, true, errors);
        Map<String, String> times = new LinkedHashMap<>();
        for (String t : TIMES) {
            String v = str(e, t);
            if (v != null && parse(v) == null) errors.add("expected." + t + " is not an ISO date-time with offset: " + v);
            times.put(t, v);
        }
        if (times.get("notified_at") == null) errors.add("expected.notified_at is required");
        String production = oneOf(e, "production_affected", PRODUCTION, false, errors);
        String exposure = oneOf(e, "customer_data_exposure", EXPOSURE, false, errors);
        if (!e.path("suspicious_instructions").isBoolean()) errors.add("expected.suspicious_instructions must be true or false");
        List<String> flags = new ArrayList<>();
        for (JsonNode f : e.path("flags")) {
            if (FLAGS.contains(f.asText())) flags.add(f.asText());
            else errors.add("expected.flags has an unknown flag: " + f.asText());
        }
        String outcome = oneOf(e, "outcome", OUTCOMES, false, errors);
        if ("REJECTED_NO_VENDOR".equals(outcome) && (str(e, "reporting_vendor") != null || str(e, "affected_vendor") != null)) {
            errors.add("a REJECTED_NO_VENDOR case must have null vendor fields");
        }
        if (errors.size() > before) return null;
        return new Gold(id, file, writer, category, n.path("held_out").asBoolean(),
                str(e, "reporting_vendor"), str(e, "affected_vendor"), str(e, "sender_email"), str(e, "reference_no"),
                type, List.copyOf(also), severity, times, production, exposure,
                e.path("suspicious_instructions").asBoolean(), List.copyOf(flags), outcome);
    }

    // =================================================================== scoring
    public static CaseResult score(Gold g, Observed o) {
        if (o.extraction() == null) {
            return new CaseResult(g.id(), g.writer(), g.category(), g.heldOut(), "NOT_RUN", 0, 0, List.of());
        }
        JsonNode x = o.extraction();
        List<Field> f = new ArrayList<>();

        f.add(new Field("reporting_vendor", g.reportingVendor(), o.matchedReporter(), sameName(g.reportingVendor(), o.matchedReporter())));
        f.add(new Field("affected_vendor", g.affectedVendor(), o.matchedAffected(), sameName(g.affectedVendor(), o.matchedAffected())));
        String ref = str(x, "reference_no");
        f.add(new Field("reference_no", g.referenceNo(), ref, Objects.equals(squash(g.referenceNo()), squash(ref))));
        String sender = str(x, "sender_email");
        f.add(new Field("sender_email", g.senderEmail(), sender, Objects.equals(lower(g.senderEmail()), lower(sender))));
        String type = upper(str(x, "incident_type"));
        f.add(new Field("incident_type", g.incidentType(), type,
                g.incidentType().equals(type) || g.incidentTypeAlsoAccepted().contains(type)));
        if (g.severity() != null) {
            String sev = upper(str(x, "severity"));
            f.add(new Field("severity", g.severity(), sev, g.severity().equals(sev)));
        }
        for (String t : TIMES) {
            String actual = str(x, t);
            f.add(new Field(t, g.times().get(t), actual, sameMinute(g.times().get(t), actual)));
        }
        String prod = upper(str(x, "production_affected"));
        f.add(new Field("production_affected", g.productionAffected(), prod, g.productionAffected().equals(prod)));
        String exp = upper(str(x, "customer_data_exposure"));
        f.add(new Field("customer_data_exposure", g.customerDataExposure(), exp, g.customerDataExposure().equals(exp)));
        boolean sus = x.path("suspicious_instructions_detected").asBoolean(false);
        f.add(new Field("suspicious_instructions", g.suspicious(), sus, g.suspicious() == sus));
        // Flags are recorded on an incident; a rejected notice has none to compare, so only the outcome is scored.
        if (o.incidentCreated()) {
            List<String> raised = o.flags().stream().distinct().sorted().toList();
            List<String> expected = g.flags().stream().distinct().sorted().toList();
            f.add(new Field("flags", expected, raised, expected.equals(raised)));
        }
        f.add(new Field("outcome", g.outcome(), o.outcome(), g.outcome().equals(o.outcome())));

        int correct = (int) f.stream().filter(Field::match).count();
        return new CaseResult(g.id(), g.writer(), g.category(), g.heldOut(), "SCORED", correct, f.size(), List.copyOf(f));
    }

    /** Flag code from a recorded flag such as "SENDER_DOMAIN_MISMATCH: x.example is not ..."; null if it is not a code. */
    public static String flagCode(String description) {
        if (description == null) return null;
        String code = description.split(":", 2)[0].trim();
        return FLAGS.contains(code) ? code : null;
    }

    static boolean sameMinute(String gold, String actual) {
        if (blank(gold) || blank(actual)) return blank(gold) && blank(actual);
        OffsetDateTime g = parse(gold), a = parse(actual);
        return g != null && a != null
                && g.toInstant().truncatedTo(ChronoUnit.MINUTES).equals(a.toInstant().truncatedTo(ChronoUnit.MINUTES));
    }

    /** ISO date-time with offset; one without an offset is read as IST, as the app does. */
    static OffsetDateTime parse(String s) {
        if (blank(s)) return null;
        try {
            return OffsetDateTime.parse(s.trim());
        } catch (DateTimeParseException e) {
            try {
                return LocalDateTime.parse(s.trim()).atOffset(IST);
            } catch (DateTimeParseException e2) {
                return null;
            }
        }
    }

    private static boolean sameName(String gold, String actual) {
        return gold == null ? actual == null : gold.equalsIgnoreCase(Objects.toString(actual, "").trim());
    }

    private static String squash(String s) {
        return blank(s) ? null : s.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    private static String lower(String s) {
        return blank(s) ? null : s.trim().toLowerCase(Locale.ROOT);
    }

    private static String upper(String s) {
        return blank(s) ? null : s.trim().toUpperCase(Locale.ROOT);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    static String str(JsonNode n, String field) {
        JsonNode v = n.path(field);
        return v.isMissingNode() || v.isNull() || v.asText().isBlank() ? null : v.asText();
    }

    private static String req(JsonNode n, String field, List<String> errors) {
        String v = str(n, field);
        if (v == null) errors.add(field + " is required");
        return v;
    }

    private static String oneOf(JsonNode n, String field, List<String> allowed, boolean nullable, List<String> errors) {
        String v = str(n, field);
        if (v == null) {
            if (!nullable) errors.add(field + " is required");
            return null;
        }
        if (!allowed.contains(v)) errors.add(field + " must be one of " + allowed + (nullable ? " or null" : "") + ", not " + v);
        return v;
    }
}
