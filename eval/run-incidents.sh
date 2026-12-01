#!/usr/bin/env bash
# Uploads evaluation notices (docs/eval/incidents) to a running Fortivance and reports what each upload cost.
# The Linux counterpart of eval/run-incidents.ps1, for the server. It never resets anything: a notice that was
# already uploaded returns its existing incident and is not extracted again. Score with GET /api/eval/incidents.
#
# Usage (repo root):
#   eval/run-incidents.sh all            # all 50 cases
#   eval/run-incidents.sh open           # the 35 open cases
#   eval/run-incidents.sh heldout        # the 15 held-out cases
#   eval/run-incidents.sh all N01 A05    # only these cases
#
# Settings (environment):
#   FORTIVANCE_BASE      default https://fortivance.in
#   FORTIVANCE_USER      default judge
#   FORTIVANCE_PASSWORD  asked for (not shown) when unset; passed to curl through a temporary netrc, never argv
#   MYSQL_CONTAINER      default fortivance-mysql (read-only use: the per-notice cost from llm_usage)
#   DRAFT_PLAN           default false; true also drafts the Sonnet response plan for notices that are not withheld
#   REPLACE              default false; true first removes the incidents created from the selected evaluation
#                        notices (matched by the file's SHA-256), so they are extracted again under the current
#                        prompt. Other incidents are not touched. AI outputs are detached, not deleted.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
DIR="$ROOT/docs/eval/incidents"
SET=${1:-}
case "$SET" in open|heldout|all) shift ;; *) sed -n '2,18p' "$0"; exit 1 ;; esac
BASE=${FORTIVANCE_BASE:-https://fortivance.in}
USER_NAME=${FORTIVANCE_USER:-judge}
MYSQL_CONTAINER=${MYSQL_CONTAINER:-fortivance-mysql}
DRAFT_PLAN=${DRAFT_PLAN:-false}
REPLACE=${REPLACE:-false}

# Case list from the gold files: id, notice file, held out.
mapfile -t CASES < <(python3 - "$DIR" "$SET" "$@" <<'PY'
import json, sys, pathlib
d, s = pathlib.Path(sys.argv[1]), sys.argv[2]
wanted = {c.strip().upper() for a in sys.argv[3:] for c in a.split(',') if c.strip()}
golds = [json.loads(p.read_text(encoding='utf-8')) for p in sorted(d.glob('*.gold.json'))]
unknown = wanted - {g['id'] for g in golds}
if unknown:
    sys.exit('Unknown case(s): ' + ', '.join(sorted(unknown)))
for g in golds:
    held = bool(g.get('held_out'))
    if wanted and g['id'] not in wanted: continue
    if not wanted and ((s == 'open' and held) or (s == 'heldout' and not held)): continue
    print(f"{g['id']}\t{g['file']}\t{'held out' if held else 'open'}")
PY
)
[ ${#CASES[@]} -gt 0 ] || { echo "No cases selected."; exit 1; }

sql() { docker exec -i "$MYSQL_CONTAINER" sh -c 'mysql -N -u$MYSQL_USER -p$MYSQL_PASSWORD $MYSQL_DATABASE 2>/dev/null'; }
usage() { echo "SELECT COALESCE(SUM(estimated_cost_usd),0), COALESCE(SUM(CASE WHEN served_from_cache THEN 0 ELSE 1 END),0) FROM llm_usage;" | sql; }
usage >/dev/null || { echo "Cannot read llm_usage from $MYSQL_CONTAINER."; exit 1; }

echo "Uploading ${#CASES[@]} notice(s) to $BASE as $USER_NAME (draft plans: $DRAFT_PLAN, replace: $REPLACE)."
echo "Each new notice makes real Claude calls (about \$0.006 each without plans)."
read -rp "Continue? [y/N] " ok
[ "$ok" = "y" ] || [ "$ok" = "Y" ] || { echo "Stopped."; exit 1; }

if [ "$REPLACE" = "true" ]; then
    hashes=""
    for row in "${CASES[@]}"; do
        IFS=$'\t' read -r _ file _ <<<"$row"
        h=$(sha256sum "$DIR/$file" | cut -d' ' -f1)
        hashes="$hashes${hashes:+,}'$h'"
    done
    removed=$(sql <<SQL
CREATE TEMPORARY TABLE eval_docs AS
  SELECT id FROM documents WHERE doc_type = 'INCIDENT_NOTICE' AND content_hash IN ($hashes);
CREATE TEMPORARY TABLE eval_inc AS
  SELECT id FROM incident_notices WHERE document_id IN (SELECT id FROM eval_docs);
UPDATE ai_outputs SET incident_id = NULL, document_id = NULL,
       review_status = 'PENDING', reviewed_by = NULL, reviewed_at = NULL, review_comment = NULL
 WHERE incident_id IN (SELECT id FROM eval_inc) OR document_id IN (SELECT id FROM eval_docs);
DELETE FROM incident_notices WHERE id IN (SELECT id FROM eval_inc);
DELETE FROM documents WHERE id IN (SELECT id FROM eval_docs);
SELECT COUNT(*) FROM eval_inc;
SQL
)
    echo "== removed $removed earlier incident(s) from these notices (actions, events and impacts go with them)"
fi
if [ -z "${FORTIVANCE_PASSWORD:-}" ]; then read -rsp "Password for $USER_NAME: " FORTIVANCE_PASSWORD; echo; fi
HOST=${BASE#*://}; HOST=${HOST%%/*}; HOST=${HOST%%:*}
api() { curl -s --netrc-file <(printf 'machine %s login %s password %s\n' "$HOST" "$USER_NAME" "$FORTIVANCE_PASSWORD") "$@"; }

read -r cost0 calls0 <<<"$(usage)"
for row in "${CASES[@]}"; do
    IFS=$'\t' read -r id file held <<<"$row"
    read -r cb nb <<<"$(usage)"
    t0=$(date +%s.%N)
    resp=$(api -w $'\n%{http_code}' -F "file=@$DIR/$file" "$BASE/api/incidents?draftPlan=$DRAFT_PLAN")
    t1=$(date +%s.%N)
    code=${resp##*$'\n'}
    case "$code" in
        200) result="incident created" ;;
        422) result="rejected: no vendor match" ;;
        401) echo "$id: HTTP 401, wrong user name or password."; exit 1 ;;
        *)   result="HTTP $code" ;;
    esac
    read -r ca na <<<"$(usage)"
    awk -v id="$id" -v h="$held" -v r="$result" -v n=$((na - nb)) -v c="$ca" -v b="$cb" -v t0="$t0" -v t1="$t1" \
        'BEGIN { printf "%-4s %-9s %-26s AI calls %d  $%.4f  %.1fs\n", id, h, r, n, c - b, t1 - t0 }'
    if [ "$code" != "200" ] && [ "$code" != "422" ]; then echo "     response: ${resp%$'\n'*}" | head -c 400; echo; fi
done
read -r cost1 calls1 <<<"$(usage)"
awk -v n=${#CASES[@]} -v k=$((calls1 - calls0)) -v c1="$cost1" -v c0="$cost0" \
    'BEGIN { printf "\nTotal: %d notices, %d AI calls, $%.4f\n", n, k, c1 - c0 }'
echo "Score: $BASE/api/eval/incidents?heldOut=include"
