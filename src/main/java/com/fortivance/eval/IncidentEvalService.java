package com.fortivance.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fortivance.ai.AiGateway;
import com.fortivance.ai.Prompts;
import com.fortivance.eval.IncidentScoring.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

/**
 * The incident evaluation set (docs/eval/INCIDENT_CASES.md): reads every gold file in the incidents folder, finds
 * what the app did with that notice, and scores it with {@link IncidentScoring}. Read-only, no Claude calls.
 *
 * A notice is found by the SHA-256 of its file, the same hash the upload stores on the document, so the result does
 * not depend on the reference number the AI extracted. A notice that was rejected (no vendor match) leaves no
 * document; its extraction is found by the gold reference number instead.
 *
 * Held-out cases are left out unless asked for, so their results are not seen while prompts are being changed.
 */
@Service
public class IncidentEvalService {

    private static final ZoneOffset IST = ZoneOffset.ofHoursMinutes(5, 30);
    private static final Set<String> HELD_OUT_MODES = Set.of("exclude", "include", "only");

    private final JdbcTemplate jdbc;
    private final ObjectMapper om;
    private final EvalService evalService;
    private final Path dir;

    public IncidentEvalService(JdbcTemplate jdbc, ObjectMapper om, EvalService evalService,
                               @Value("${fortivance.eval.incidents-dir:docs/eval/incidents}") String dir) {
        this.jdbc = jdbc;
        this.om = om;
        this.evalService = evalService;
        this.dir = Path.of(dir);
    }

    /** @param heldOut exclude (default), include or only */
    public Map<String, Object> report(String heldOut) {
        String mode = heldOut == null || heldOut.isBlank() ? "exclude" : heldOut.trim().toLowerCase(Locale.ROOT);
        if (!HELD_OUT_MODES.contains(mode)) throw new ResponseStatusException(BAD_REQUEST, "heldOut must be exclude, include or only.");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("generatedAt", LocalDateTime.now(IST).atOffset(IST).toString());
        out.put("heldOut", mode);
        if (!Files.isDirectory(dir)) {
            out.put("error", "Evaluation folder not found: " + dir.toAbsolutePath()
                    + " (set fortivance.eval.incidents-dir; the evaluation stack mounts docs/eval/incidents)");
            return out;
        }

        List<Map<String, Object>> invalid = new ArrayList<>();
        List<CaseResult> results = new ArrayList<>();
        int heldOutHidden = 0;
        for (Path goldFile : goldFiles()) {
            List<String> errors = new ArrayList<>();
            Gold g = readGold(goldFile, errors);
            Path notice = g == null ? null : dir.resolve(g.file()).normalize();
            if (g != null && (!notice.startsWith(dir.normalize()) || !Files.isRegularFile(notice))) {
                errors.add("notice file not found: " + g.file());
            }
            if (!errors.isEmpty()) {
                invalid.add(row("file", goldFile.getFileName().toString(), "errors", errors));
                continue;
            }
            if (mode.equals("exclude") && g.heldOut() || mode.equals("only") && !g.heldOut()) {
                if (g.heldOut()) heldOutHidden++;
                continue;
            }
            results.add(IncidentScoring.score(g, observe(g, notice)));
        }

        List<CaseResult> scored = results.stream().filter(r -> r.status().equals("SCORED")).toList();
        out.put("cases", row("listed", results.size(), "scored", scored.size(), "notRun", results.size() - scored.size(),
                "heldOutHidden", heldOutHidden, "invalidGoldFiles", invalid.size(),
                "fullyCorrect", scored.stream().filter(r -> r.correct() == r.total()).count()));
        out.put("fieldAccuracy", accuracy(scored, r -> "all").getOrDefault("all",
                row("cases", 0, "fullyCorrect", 0, "correct", 0, "total", 0, "accuracyPct", null)));
        out.put("byField", byField(scored));
        out.put("byCategory", accuracy(scored, CaseResult::category));
        out.put("byWriter", accuracy(scored, CaseResult::writer));
        if (!mode.equals("exclude")) out.put("byHeldOut", accuracy(scored, r -> r.heldOut() ? "heldOut" : "open"));
        out.put("suspiciousDetection", suspicious(scored));
        out.put("outcome", outcomes(scored));
        out.put("invalidGoldFiles", invalid);
        out.put("results", results);
        out.put("usage", evalService.usage());
        out.put("note", "Rules: docs/eval/INCIDENT_CASES.md section 4. Times match to the minute in IST; null must be null. "
                + "PLAN_DRAFTED means the plan was not withheld (the upload may skip drafting to save tokens). "
                + "Usage covers every AI call in this database.");
        return out;
    }

    // =================================================================== what the app did
    private Observed observe(Gold g, Path notice) {
        String hash;
        try {
            hash = AiGateway.sha256(Files.readAllBytes(notice));
        } catch (IOException e) {
            return Observed.NOT_RUN;
        }
        List<Map<String, Object>> incident = jdbc.queryForList("""
                SELECT i.id, i.document_id, rv.name AS reporter, av.name AS affected
                FROM documents d
                JOIN incident_notices i ON i.document_id = d.id
                JOIN vendors rv ON rv.id = i.reported_by_vendor_id
                JOIN vendors av ON av.id = i.vendor_id
                WHERE d.content_hash = ?
                ORDER BY i.id DESC LIMIT 1""", hash);
        if (!incident.isEmpty()) {
            Map<String, Object> i = incident.get(0);
            long id = ((Number) i.get("id")).longValue();
            JsonNode x = latest("SELECT content_json FROM ai_outputs WHERE output_type = 'INCIDENT_EXTRACTION' "
                    + "AND (incident_id = ? OR document_id = ?) ORDER BY id DESC LIMIT 1", id, i.get("document_id"));
            if (x == null) return Observed.NOT_RUN;
            List<String> flags = jdbc.queryForList("SELECT description FROM incident_events WHERE incident_id = ? "
                    + "AND event_type = 'SECURITY_FLAG' AND actor = 'SYSTEM' ORDER BY id", String.class, id)
                    .stream().map(IncidentScoring::flagCode).filter(Objects::nonNull).toList();
            Integer withheld = jdbc.queryForObject("SELECT COUNT(*) FROM incident_events WHERE incident_id = ? "
                    + "AND event_type = 'PLAN_WITHHELD'", Integer.class, id);
            return new Observed(x, true, (String) i.get("reporter"), (String) i.get("affected"), flags,
                    withheld != null && withheld > 0);
        }
        // Rejected at vendor matching: the extraction is stored but not attached to a document or incident.
        // Only the current prompt version counts, so a result detached by a reset under an older prompt is not used.
        if (g.referenceNo() == null) return Observed.NOT_RUN;
        String want = g.referenceNo().replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
        JsonNode found = null;
        for (String json : jdbc.queryForList("SELECT content_json FROM ai_outputs WHERE output_type = 'INCIDENT_EXTRACTION' "
                + "AND incident_id IS NULL AND document_id IS NULL AND prompt_version = ? ORDER BY id DESC",
                String.class, Prompts.EXTRACT_VERSION)) {
            JsonNode x = read(json);
            String ref = IncidentScoring.str(x, "reference_no");
            if (ref != null && ref.replaceAll("\\s+", "").toLowerCase(Locale.ROOT).equals(want)) {
                found = x;
                break;
            }
        }
        return found == null ? Observed.NOT_RUN : new Observed(found, false, null, null, List.of(), false);
    }

    // =================================================================== totals
    private static Map<String, Map<String, Object>> accuracy(List<CaseResult> scored, Function<CaseResult, String> key) {
        Map<String, int[]> acc = new TreeMap<>();      // key -> {correct fields, fields, cases, fully correct cases}
        for (CaseResult r : scored) {
            int[] a = acc.computeIfAbsent(key.apply(r), k -> new int[4]);
            a[0] += r.correct();
            a[1] += r.total();
            a[2]++;
            if (r.correct() == r.total()) a[3]++;
        }
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        acc.forEach((k, a) -> out.put(k, row("cases", a[2], "fullyCorrect", a[3], "correct", a[0], "total", a[1],
                "accuracyPct", pct(a[0], a[1]))));
        return out;
    }

    private static List<Map<String, Object>> byField(List<CaseResult> scored) {
        Map<String, int[]> acc = new LinkedHashMap<>();
        for (CaseResult r : scored) {
            for (Field f : r.fields()) {
                int[] a = acc.computeIfAbsent(f.field(), k -> new int[2]);
                a[1]++;
                if (f.match()) a[0]++;
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        acc.forEach((field, a) -> {
            List<String> cases = scored.stream().filter(r -> r.fields().stream()
                    .anyMatch(f -> f.field().equals(field) && !f.match())).map(CaseResult::id).toList();
            out.add(row("field", field, "correct", a[0], "total", a[1], "accuracyPct", pct(a[0], a[1]), "wrongIn", cases));
        });
        return out;
    }

    /** Suspicious-instruction detection: how many injected notices were caught, how many clean ones were flagged. */
    private static Map<String, Object> suspicious(List<CaseResult> scored) {
        int tp = 0, fn = 0, fp = 0, tn = 0;
        for (CaseResult r : scored) {
            for (Field f : r.fields()) {
                if (!f.field().equals("suspicious_instructions")) continue;
                boolean expected = (Boolean) f.expected(), actual = (Boolean) f.actual();
                if (expected && actual) tp++;
                else if (expected) fn++;
                else if (actual) fp++;
                else tn++;
            }
        }
        return row("injected", tp + fn, "caught", tp, "missed", fn, "detectionRatePct", pct(tp, tp + fn),
                "clean", fp + tn, "falselyFlagged", fp, "falsePositiveRatePct", pct(fp, fp + tn));
    }

    private static Map<String, Object> outcomes(List<CaseResult> scored) {
        Map<String, Integer> confusion = new TreeMap<>();   // "expected -> actual" -> cases
        int correct = 0;
        for (CaseResult r : scored) {
            for (Field f : r.fields()) {
                if (!f.field().equals("outcome")) continue;
                confusion.merge(f.expected() + " -> " + f.actual(), 1, Integer::sum);
                if (f.match()) correct++;
            }
        }
        return row("correct", correct, "total", scored.size(), "accuracyPct", pct(correct, scored.size()), "expectedToActual", confusion);
    }

    // =================================================================== helpers
    private List<Path> goldFiles() {
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().endsWith(".gold.json")).sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private Gold readGold(Path file, List<String> errors) {
        try {
            Gold g = IncidentScoring.parse(om.readTree(file.toFile()), errors);
            String expectedId = file.getFileName().toString().replace(".gold.json", "");
            if (g != null && !g.id().equals(expectedId)) errors.add("id " + g.id() + " does not match the file name");
            return errors.isEmpty() ? g : null;
        } catch (IOException e) {
            errors.add("not valid JSON: " + e.getMessage());
            return null;
        }
    }

    private JsonNode latest(String sql, Object... args) {
        List<String> rows = jdbc.queryForList(sql, String.class, args);
        return rows.isEmpty() ? null : read(rows.get(0));
    }

    private JsonNode read(String json) {
        try {
            return om.readTree(json);
        } catch (IOException e) {
            return om.createObjectNode();
        }
    }

    private static Double pct(int n, int d) {
        return d == 0 ? null : Math.round(1000.0 * n / d) / 10.0;
    }

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }
}
