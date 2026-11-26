# Starts the evaluation copy of Fortivance and loads the evaluation register (eval/register/*.csv).
# Run from the repo root:  powershell -ExecutionPolicy Bypass -File eval\setup.ps1
# Stop any other stack first (they share ports 8080 and 3307):
#   docker compose stop                      (normal stack)
#   docker compose -p fortivance-bench stop  (benchmark)
# Safe to run again: records that already exist are reported as unchanged.
param([string]$Base = "http://localhost:8080", [string]$User = "approver:Fortivance@2026")

$ErrorActionPreference = "Stop"
$root = Split-Path $PSScriptRoot -Parent
Set-Location $root

Write-Host "== starting fortivance-eval"
docker compose -p fortivance-eval -f docker-compose.yml -f eval/docker-compose.eval.yml up -d --build
if ($LASTEXITCODE -ne 0) { Write-Host "docker compose failed"; exit 1 }

Write-Host "== waiting for the app"
$up = $false
for ($i = 0; $i -lt 60; $i++) {
    $code = curl.exe -s -o NUL -w "%{http_code}" "$Base/login"
    if ($code -eq "200" -or $code -eq "302") { $up = $true; break }
    Start-Sleep 3
}
if (-not $up) { Write-Host "the app did not start; see: docker compose -p fortivance-eval logs app"; exit 1 }

# The AI key comes from .env. Report only whether it is set, never its value.
$key = docker exec fortivance-eval-app sh -c 'if [ -n "$ANTHROPIC_API_KEY" ]; then echo set; else echo missing; fi'
Write-Host "== AI key: $key"
if ($key -ne "set") { Write-Host "ANTHROPIC_API_KEY is not set in .env; the evaluation needs it"; exit 1 }

# The seeded approver account is switched off by migration V4 and marked deleted at every startup.
# Re-enable it in THIS evaluation database only.
Write-Host "== enabling the approver account (evaluation database only)"
"UPDATE users SET active = TRUE, deleted_at = NULL WHERE username = 'approver';" |
    docker exec -i fortivance-eval-mysql sh -c 'mysql -u$MYSQL_USER -p$MYSQL_PASSWORD $MYSQL_DATABASE 2>/dev/null'
if ($LASTEXITCODE -ne 0) { Write-Host "could not reach fortivance-eval-mysql"; exit 1 }

$steps = @(
    @{ field = "vendors";  file = "eval/register/vendors.csv" },
    @{ field = "systems";  file = "eval/register/systems.csv" },
    @{ field = "services"; file = "eval/register/services.csv" }
)
foreach ($s in $steps) {
    Write-Host "== $($s.file)"
    $check = curl.exe -s -u $User -F "$($s.field)=@$($s.file)" "$Base/api/register-import?apply=false" | ConvertFrom-Json
    if (-not $check -or -not $check.ok) {
        Write-Host "   check failed:"
        $check.errors | Format-Table -AutoSize | Out-String -Width 200 | Write-Host
        exit 1
    }
    $res = curl.exe -s -u $User -F "$($s.field)=@$($s.file)" "$Base/api/register-import?apply=true" | ConvertFrom-Json
    if (-not $res.applied) { Write-Host "   import NOT applied"; exit 1 }
    Write-Host "   imported: $($res.summary | ConvertTo-Json -Compress)"
}

$counts = "SELECT (SELECT COUNT(*) FROM vendors) AS vendors, (SELECT COUNT(*) FROM applications) AS systems, (SELECT COUNT(*) FROM business_services) AS services, (SELECT COUNT(*) FROM vendor_dependencies) AS vendor_links;" |
    docker exec -i fortivance-eval-mysql sh -c 'mysql -t -u$MYSQL_USER -p$MYSQL_PASSWORD $MYSQL_DATABASE 2>/dev/null'
$counts | Write-Host
Write-Host "Evaluation stack ready at $Base (sign in as approver)."
