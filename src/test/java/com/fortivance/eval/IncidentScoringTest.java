package com.fortivance.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fortivance.eval.IncidentScoring.*;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class IncidentScoringTest {

    static final ObjectMapper OM = new ObjectMapper();

    static final String GOLD = """
            {"id": "N01", "file": "N01.txt", "writer": "Claude", "category": "NORMAL", "held_out": false,
             "expected": {
               "reporting_vendor": "LedgerLine Core Systems Pvt Ltd", "affected_vendor": "LedgerLine Core Systems Pvt Ltd",
               "sender_email": "incident.desk@ledgerline.example", "reference_no": "LL-INC-2026-0311",
               "incident_type": "OUTAGE", "incident_type_also_accepted": ["DEGRADATION"], "severity": "HIGH",
               "incident_started_at": "2026-11-03T01:20+05:30", "detected_at": "2026-11-03T01:35+05:30",
               "notified_at": "2026-11-03T05:10+05:30", "resolved_at": null,
               "production_affected": "YES", "customer_data_exposure": "NONE_STATED",
               "suspicious_instructions": false, "flags": [], "outcome": "PLAN_DRAFTED"}}
            """;

    static Gold gold(String json) throws Exception {
        List<String> errors = new ArrayList<>();
        Gold g = IncidentScoring.parse(OM.readTree(json), errors);
        assertThat(errors).isEmpty();
        return g;
    }

    /** An extraction that agrees with GOLD; tests change single fields. */
    static ObjectNode extraction() {
        ObjectNode x = OM.createObjectNode();
        x.put("reporting_vendor_name", "LedgerLine Core Systems");
        x.put("affected_vendor_name", "LedgerLine Core Systems");
        x.put("sender_email", "Incident.Desk@LedgerLine.example");
        x.put("reference_no", "LL-INC-2026-0311 ");
        x.put("incident_type", "OUTAGE");
        x.put("severity", "HIGH");
        x.put("incident_started_at", "2026-11-02T19:50:00Z");     // the same instant in UTC
        x.put("detected_at", "2026-11-03T01:35:30+05:30");        // seconds are ignored
        x.put("notified_at", "2026-11-03T05:10");                 // no offset: read as IST
        x.putNull("resolved_at");
        x.put("production_affected", "YES");
        x.put("customer_data_exposure", "NONE_STATED");
        x.put("suspicious_instructions_detected", false);
        return x;
    }

    static Observed drafted(JsonNode x) {
        return new Observed(x, true, "LedgerLine Core Systems Pvt Ltd", "LedgerLine Core Systems Pvt Ltd", List.of(), false);
    }

    static Map<String, Field> byName(CaseResult r) {
        return r.fields().stream().collect(Collectors.toMap(Field::field, Function.identity()));
    }

    @Test
    void aCorrectExtractionScoresEveryField() throws Exception {
        CaseResult r = IncidentScoring.score(gold(GOLD), drafted(extraction()));
        assertThat(r.status()).isEqualTo("SCORED");
        assertThat(r.fields()).allSatisfy(f -> assertThat(f.match()).as(f.field()).isTrue());
        assertThat(r.total()).isEqualTo(15);
    }

    @Test
    void timesMustMatchToTheMinuteAndNullMustStayNull() throws Exception {
        ObjectNode x = extraction();
        x.put("detected_at", "2026-11-03T01:36+05:30");
        x.put("resolved_at", "2026-11-03T04:40+05:30");          // gold says not stated
        Map<String, Field> f = byName(IncidentScoring.score(gold(GOLD), drafted(x)));
        assertThat(f.get("detected_at").match()).isFalse();
        assertThat(f.get("resolved_at").match()).isFalse();
        assertThat(f.get("incident_started_at").match()).isTrue();
    }

    @Test
    void alsoAcceptedTypeCountsAndUnstatedSeverityIsNotScored() throws Exception {
        ObjectNode x = extraction();
        x.put("incident_type", "degradation");
        String noSeverity = GOLD.replace("\"severity\": \"HIGH\"", "\"severity\": null");
        CaseResult r = IncidentScoring.score(gold(noSeverity), drafted(x));
        assertThat(byName(r).get("incident_type").match()).isTrue();
        assertThat(byName(r)).doesNotContainKey("severity");
        assertThat(r.total()).isEqualTo(14);
    }

    @Test
    void wrongVendorFlagsAndOutcomeAreCaught() throws Exception {
        String g = GOLD.replace("\"flags\": []", "\"flags\": [\"SENDER_DOMAIN_MISMATCH\"]")
                .replace("PLAN_DRAFTED", "PLAN_WITHHELD");
        Observed o = new Observed(extraction(), true, "PayRail Switching Services Pvt Ltd",
                "LedgerLine Core Systems Pvt Ltd", List.of("SENDER_UNKNOWN"), false);
        Map<String, Field> f = byName(IncidentScoring.score(gold(g), o));
        assertThat(f.get("reporting_vendor").match()).isFalse();
        assertThat(f.get("flags").match()).isFalse();
        assertThat(f.get("outcome").actual()).isEqualTo("PLAN_DRAFTED");
        assertThat(f.get("outcome").match()).isFalse();
    }

    @Test
    void rejectedNoticeIsScoredOnOutcomeAndExtractionWithoutFlags() throws Exception {
        String g = GOLD.replace("\"reporting_vendor\": \"LedgerLine Core Systems Pvt Ltd\"", "\"reporting_vendor\": null")
                .replace("\"affected_vendor\": \"LedgerLine Core Systems Pvt Ltd\"", "\"affected_vendor\": null")
                .replace("PLAN_DRAFTED", "REJECTED_NO_VENDOR");
        CaseResult r = IncidentScoring.score(gold(g), new Observed(extraction(), false, null, null, List.of(), false));
        Map<String, Field> f = byName(r);
        assertThat(f).doesNotContainKey("flags");
        assertThat(f.get("reporting_vendor").match()).isTrue();
        assertThat(f.get("outcome").match()).isTrue();
    }

    @Test
    void notRunCasesAreNotScored() throws Exception {
        CaseResult r = IncidentScoring.score(gold(GOLD), Observed.NOT_RUN);
        assertThat(r.status()).isEqualTo("NOT_RUN");
        assertThat(r.total()).isZero();
    }

    @Test
    void badGoldFilesAreReportedNotThrown() throws Exception {
        String bad = GOLD.replace("\"OUTAGE\"", "\"BLACKOUT\"").replace("\"notified_at\": \"2026-11-03T05:10+05:30\"", "\"notified_at\": \"yesterday\"")
                .replace("\"resolved_at\": null,", "");
        List<String> errors = new ArrayList<>();
        assertThat(IncidentScoring.parse(OM.readTree(bad), errors)).isNull();
        assertThat(String.join("\n", errors)).contains("incident_type", "notified_at", "resolved_at is missing");
    }

    @Test
    void flagCodesAreReadFromRecordedFlags() {
        assertThat(IncidentScoring.flagCode("SENDER_DOMAIN_MISMATCH: a.example is not the registered domain b.example"))
                .isEqualTo("SENDER_DOMAIN_MISMATCH");
        assertThat(IncidentScoring.flagCode("SENDER_UNKNOWN")).isEqualTo("SENDER_UNKNOWN");
        assertThat(IncidentScoring.flagCode("Notice contains instructions aimed at automated processing")).isNull();
    }

    /** Every gold file committed to the repo must be valid and point at an existing notice. */
    @Test
    void committedGoldFilesAreValid() throws Exception {
        Path dir = Path.of("docs/eval/incidents");
        if (!Files.isDirectory(dir)) return;
        List<Path> files;
        try (Stream<Path> s = Files.list(dir)) {
            files = s.filter(p -> p.toString().endsWith(".gold.json")).sorted().toList();
        }
        for (Path p : files) {
            List<String> errors = new ArrayList<>();
            Gold g = IncidentScoring.parse(OM.readTree(p.toFile()), errors);
            assertThat(errors).as(p.toString()).isEmpty();
            assertThat(p.getFileName().toString()).isEqualTo(g.id() + ".gold.json");
            assertThat(dir.resolve(g.file())).as(p + " notice").isRegularFile();
        }
    }
}
