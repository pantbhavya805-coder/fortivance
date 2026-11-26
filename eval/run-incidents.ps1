# Uploads evaluation notices (docs/eval/incidents) to the EVALUATION stack and reports what each upload cost.
# Score afterwards with GET /api/eval/incidents (held-out cases hidden unless ?heldOut=include).
#
# Examples (PowerShell, repo root):
#   powershell -ExecutionPolicy Bypass -File eval\run-incidents.ps1 -Cases N01,N02 -Reset   # a cost estimate
#   powershell -ExecutionPolicy Bypass -File eval\run-incidents.ps1 -Reset                  # the 35 open cases
#   powershell -ExecutionPolicy Bypass -File eval\run-incidents.ps1 -Set heldout            # the final held-out run
#
# -Reset clears incidents in the evaluation database first (eval/reset-incidents.sql). Without it, a notice that
#   was already uploaded returns its existing incident and is not extracted again.
# -DraftPlan also drafts the Sonnet response plan for notices that are not withheld. Off by default: the score only
#   needs to know whether the plan was withheld, and the plan is the most expensive call.
# Every upload makes real Claude calls on the shared API key (unless served from the result cache).
param(
    [string[]]$Cases,
    [ValidateSet("open", "heldout", "all")][string]$Set = "open",
    [switch]$Reset,
    [switch]$DraftPlan,
    [string]$Base = "http://localhost:8080",
    [string]$User = "approver:Fortivance@2026"
)

$root = Split-Path $PSScriptRoot -Parent
$dir = Join-Path $root "docs\eval\incidents"

# Never run against the demo or the benchmark: the evaluation app must be the one serving the port.
$running = docker inspect -f "{{.State.Running}}" fortivance-eval-app 2>$null
if ($LASTEXITCODE -ne 0 -or $running -ne "true") {
    Write-Host "fortivance-eval-app is not running. Start it with: powershell -ExecutionPolicy Bypass -File eval\setup.ps1"
    exit 1
}
foreach ($other in "fortivance-app", "fortivance-bench-app") {
    if ((docker inspect -f "{{.State.Running}}" $other 2>$null) -eq "true") { Write-Host "$other is running; stop it first."; exit 1 }
}

function Invoke-EvalSql([string]$sql) {
    $out = $sql | docker exec -i fortivance-eval-mysql sh -c 'mysql -N -u$MYSQL_USER -p$MYSQL_PASSWORD $MYSQL_DATABASE 2>/dev/null'
    if ($LASTEXITCODE -ne 0) { throw "SQL failed on fortivance-eval-mysql" }
    return $out
}
function Get-Usage {
    $row = Invoke-EvalSql "SELECT COUNT(*), COALESCE(SUM(estimated_cost_usd),0), COALESCE(SUM(CASE WHEN served_from_cache THEN 0 ELSE 1 END),0) FROM llm_usage;"
    $p = ($row -split "\s+")
    return @{ calls = [int]$p[0]; cost = [double]$p[1]; apiCalls = [int]$p[2] }
}

# Which cases: from the gold files, so file names and held-out flags come from one place.
$golds = Get-ChildItem $dir -Filter *.gold.json | Sort-Object Name | ForEach-Object { Get-Content $_.FullName -Raw | ConvertFrom-Json }
if ($Cases) {
    # With -File, "-Cases N01,N02" arrives as one string; split it.
    $wanted = $Cases | ForEach-Object { $_ -split "," } | Where-Object { $_.Trim() } | ForEach-Object { $_.Trim().ToUpper() }
    $selected = $golds | Where-Object { $wanted -contains $_.id }
    $missing = $wanted | Where-Object { ($golds.id) -notcontains $_ }
    if ($missing) { Write-Host "Unknown case(s): $($missing -join ', ')"; exit 1 }
} else {
    $selected = switch ($Set) {
        "open"    { $golds | Where-Object { -not $_.held_out } }
        "heldout" { $golds | Where-Object { $_.held_out } }
        "all"     { $golds }
    }
}
$heldOutPicked = @($selected | Where-Object { $_.held_out }).Count
Write-Host "Cases: $(@($selected).Count) ($heldOutPicked held out). Draft plans: $([bool]$DraftPlan)."

if ($Reset) {
    Write-Host "== resetting incidents in the evaluation database (AI result cache kept)"
    Invoke-EvalSql (Get-Content (Join-Path $PSScriptRoot "reset-incidents.sql") -Raw) | Out-Null
}

$start = Get-Usage
$rows = @()
foreach ($g in $selected) {
    $path = Join-Path $dir $g.file
    $before = Get-Usage
    $sw = [Diagnostics.Stopwatch]::StartNew()
    $body = curl.exe -s -u $User -w "`n%{http_code}" -F "file=@$path" "$Base/api/incidents?draftPlan=$(([bool]$DraftPlan).ToString().ToLower())"
    $sw.Stop()
    $lines = $body -split "`n"
    $code = $lines[-1]
    $after = Get-Usage
    $result = switch ($code) {
        "200" { "incident created" }
        "422" { "rejected: no vendor match" }
        default { "HTTP $code" }
    }
    $rows += [pscustomobject]@{
        case = $g.id; writer = $g.writer; result = $result
        aiCalls = $after.apiCalls - $before.apiCalls
        costUsd = [math]::Round($after.cost - $before.cost, 4)
        seconds = [math]::Round($sw.Elapsed.TotalSeconds, 1)
    }
    Write-Host ("{0,-4} {1,-26} AI calls {2}  `${3:N4}  {4:N1}s" -f $g.id, $result, ($after.apiCalls - $before.apiCalls), ($after.cost - $before.cost), $sw.Elapsed.TotalSeconds)
    if ($code -ne "200" -and $code -ne "422") { Write-Host "    response: $(($lines | Select-Object -SkipLast 1) -join ' ')" }
}
$end = Get-Usage

$spent = $end.cost - $start.cost
$paid = @($rows | Where-Object { $_.aiCalls -gt 0 })
Write-Host ""
Write-Host ("Total: {0} notices, {1} AI calls, `${2:N4}" -f @($rows).Count, ($end.apiCalls - $start.apiCalls), $spent)
if ($paid.Count -gt 0) {
    $avg = ($paid | Measure-Object costUsd -Average).Average
    Write-Host ("Average per notice that called the AI: `${0:N4}. Projected: 35 notices `${1:N2}, 50 notices `${2:N2}." -f $avg, ($avg * 35), ($avg * 50))
}
Write-Host "Breakdown by call type (all calls in this database):"
Invoke-EvalSql "SELECT call_type, model, COUNT(*), ROUND(SUM(estimated_cost_usd),4), ROUND(AVG(input_tokens)), ROUND(AVG(output_tokens)), ROUND(AVG(latency_ms)) FROM llm_usage WHERE NOT served_from_cache GROUP BY call_type, model;" |
    ForEach-Object { $c = $_ -split "`t"; Write-Host ("  {0,-20} {1,-22} calls {2,3}  `${3}  avg in {4} / out {5} tokens  {6} ms" -f $c[0], $c[1], $c[2], $c[3], $c[4], $c[5], $c[6]) }
Write-Host "Score: $Base/api/eval/incidents"
