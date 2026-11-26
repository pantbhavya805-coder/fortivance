# Incident evaluation stack

A separate copy of Fortivance for the 50-notice incident evaluation (case list: `docs/eval/INCIDENT_CASES.md`).
It has its own database, so evaluation incidents and AI results never appear in the demo.

| File | Purpose |
|---|---|
| `docker-compose.eval.yml` | Second stack (`fortivance-eval-app`, `fortivance-eval-mysql`); AI key kept from `.env`, mail blanked |
| `register/vendors.csv` | 19 fictional vendors added to the 6 demo vendors: 14 direct, 5 fourth parties, 3 with names close to demo vendors |
| `register/systems.csv` | 15 systems linking the new vendors |
| `register/services.csv` | 9 business services using those systems |
| `setup.ps1` | Starts the stack, checks the AI key is set (without printing it), enables `approver` in this database, imports the three files |

## Use (PowerShell, from the repo root)

```powershell
docker compose stop                       # normal stack, if running
docker compose -p fortivance-bench stop   # benchmark, if running
powershell -ExecutionPolicy Bypass -File eval\setup.ps1
```

Sign in at http://localhost:8080 as `approver` / `Fortivance@2026`. After the stack restarts, run `setup.ps1` again
(it re-enables `approver`; the register import reports everything as unchanged).

**AI spend.** Every notice uploaded here makes real Claude calls on the shared API key. The daily cap
(`fortivance.daily-cap-usd`, default $3) is counted from this copy's own `llm_usage` table, separately from the demo.
Results are cached by input, so uploading the same notice again is free.

Stop: `docker compose -p fortivance-eval stop`. Delete everything: `docker compose -p fortivance-eval down -v`.
