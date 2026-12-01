#!/usr/bin/env bash
# Imports register CSV files through the real import API (POST /api/register-import), in the order given.
# Each file is checked first (apply=false) and imported only if the check reports no errors.
#
# Usage (repo root):
#   scripts/import-register.sh vendors=eval/register/vendors.csv systems=eval/register/systems.csv services=eval/register/services.csv
#
# Settings (environment):
#   FORTIVANCE_BASE      default https://fortivance.in
#   FORTIVANCE_USER      default judge; the account must be able to switch to Approver (the script switches it)
#   FORTIVANCE_PASSWORD  asked for (not shown) when unset; passed to curl through a temporary netrc, never argv
set -euo pipefail

BASE=${FORTIVANCE_BASE:-https://fortivance.in}
USER_NAME=${FORTIVANCE_USER:-judge}
if [ $# -eq 0 ]; then sed -n '2,12p' "$0"; exit 1; fi
if [ -z "${FORTIVANCE_PASSWORD:-}" ]; then read -rsp "Password for $USER_NAME: " FORTIVANCE_PASSWORD; echo; fi
HOST=${BASE#*://}; HOST=${HOST%%/*}; HOST=${HOST%%:*}

api() { curl -s --netrc-file <(printf 'machine %s login %s password %s\n' "$HOST" "$USER_NAME" "$FORTIVANCE_PASSWORD") "$@"; }
json() { python3 -c "import json,sys; d=json.load(sys.stdin); $1"; }

code=$(api -o /dev/null -w '%{http_code}' -H 'Content-Type: application/json' -d '{"role":"APPROVER"}' "$BASE/api/me/role")
if [ "$code" != "200" ]; then echo "Could not switch $USER_NAME to Approver (HTTP $code). Check the user name and password."; exit 1; fi
echo "== $USER_NAME is acting as Approver"

for pair in "$@"; do
    field=${pair%%=*}; file=${pair#*=}
    case "$field" in vendors|systems|services) ;; *) echo "Unknown field '$field' (use vendors, systems or services)"; exit 1;; esac
    [ -f "$file" ] || { echo "File not found: $file"; exit 1; }
    echo "== $file"
    check=$(api -F "$field=@$file" "$BASE/api/register-import?apply=false")
    if ! echo "$check" | json 'sys.exit(0 if d.get("ok") else 1)' 2>/dev/null; then
        echo "   check failed:"
        echo "$check" | json 'print("\n".join("   " + json.dumps(e) for e in (d.get("errors") or [d])[:10]))' 2>/dev/null || echo "   $check"
        exit 1
    fi
    echo "   check: ok, $(echo "$check" | json 'print(len(d.get("warnings") or []))') warning(s)"
    start=$(date +%s)
    res=$(api -F "$field=@$file" "$BASE/api/register-import?apply=true")
    if ! echo "$res" | json 'sys.exit(0 if d.get("applied") else 1)' 2>/dev/null; then echo "   import NOT applied: $res"; exit 1; fi
    echo "   imported in $(( $(date +%s) - start )) s: $(echo "$res" | json 'print(json.dumps(d.get("summary")))')"
done
