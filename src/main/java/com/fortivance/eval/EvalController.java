package com.fortivance.eval;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/eval")
public class EvalController {

    private final EvalService service;
    private final IncidentEvalService incidentEval;

    public EvalController(EvalService service, IncidentEvalService incidentEval) {
        this.service = service;
        this.incidentEval = incidentEval;
    }

    /**
     * The 50-notice incident evaluation (docs/eval/INCIDENT_CASES.md), scored from the gold files.
     * heldOut: exclude (default), include or only. No Claude calls.
     */
    @GetMapping("/incidents")
    public Map<String, Object> incidents(@org.springframework.web.bind.annotation.RequestParam(required = false) String heldOut) {
        return incidentEval.report(heldOut);
    }

    /** Gold-label comparison of stored AI outputs plus usage, cost and latency. No Claude calls. */
    @GetMapping("/report")
    public Map<String, Object> report() {
        return service.report();
    }
}
