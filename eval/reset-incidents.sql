-- Evaluation stack only (fortivance-eval-mysql): clears incidents so the notices can be uploaded again.
-- Same approach as scripts/reset-demo.sql: AI results are detached, not deleted, so uploading an unchanged notice
-- under an unchanged prompt is served from the result cache at no cost. llm_usage is kept, so cost stays on record.

UPDATE ai_outputs SET incident_id = NULL, document_id = NULL,
       review_status = 'PENDING', reviewed_by = NULL, reviewed_at = NULL, review_comment = NULL
 WHERE output_type IN ('INCIDENT_EXTRACTION', 'RESPONSE_PLAN', 'ESCALATION_NOTE');
DELETE FROM actions;
DELETE FROM incident_events;
DELETE FROM incident_impacts;
DELETE FROM incident_notices;
DELETE FROM documents WHERE doc_type = 'INCIDENT_NOTICE';
