# Runs the flash-sale benchmark once per strategy and prints a comparison table.
# Usage (from the project folder, with the app running on 19080):
#   powershell -ExecutionPolicy Bypass -File loadtest\run-all.ps1
#   powershell -ExecutionPolicy Bypass -File loadtest\run-all.ps1 -Buyers 50000 -Vus 400 -Stock 1000
#   powershell -ExecutionPolicy Bypass -File loadtest\run-all.ps1 -Gate false      # Postgres only (slice 1)
#   powershell -ExecutionPolicy Bypass -File loadtest\run-all.ps1 -Compare         # ATOMIC, gate off vs on
param(
    [int]$Stock = 1000,
    [int]$Buyers = 20000,
    [int]$Vus = 200,
    [double]$ConfirmRate = 0,
    [string]$BaseUrl = "http://host.docker.internal:19080",
    [string]$Gate = "true",
    [switch]$Compare
)

$ErrorActionPreference = "Stop"
$loadtest = (Resolve-Path "$PSScriptRoot").Path
New-Item -ItemType Directory -Force -Path "$loadtest\results" | Out-Null

$runs = if ($Compare) { @(@("ATOMIC","false"), @("ATOMIC","true"), @("ATOMIC","true"), @("ATOMIC","false"), @("ATOMIC","false"), @("ATOMIC","true")) }
        else { @(@("ATOMIC",$Gate), @("PESSIMISTIC",$Gate), @("OPTIMISTIC",$Gate)) }

$rows = @()
foreach ($run in $runs) {
    $strategy = $run[0]; $g = $run[1]
    $name = "$strategy-gate-$g"
    Write-Host "`n=== $strategy, Redis gate $g ===" -ForegroundColor Cyan
    docker run --rm -v "${loadtest}:/scripts" `
        -e BASE_URL=$BaseUrl -e STRATEGY=$strategy -e STOCK=$Stock -e BUYERS=$Buyers -e VUS=$Vus `
        -e CONFIRM_RATE=$ConfirmRate -e GATE=$g -e OUT=/scripts/results/$name.json `
        grafana/k6 run --quiet /scripts/flash-sale.js
    $r = Get-Content "$loadtest\results\$name.json" -Raw | ConvertFrom-Json
    $rows += [pscustomobject]@{
        Strategy    = $r.strategy
        Gate        = $r.gate
        Held        = $r.held
        SoldOut     = $r.soldOut
        Contention  = $r.contention
        Unexpected  = $r.unexpected
        'Req/s'     = $r.requestsPerSecond
        'p50 ms'    = $r.holdMs.p50
        'p95 ms'    = $r.holdMs.p95
        'p99 ms'    = $r.holdMs.p99
        'SoldOut@ms'= $r.soldOutAfterMs
        Passed      = $r.passed
    }
    Start-Sleep -Seconds 5   # let the pool and DB settle between runs
}

Write-Host "`n$Buyers buyers, $Vus concurrent, $Stock units" -ForegroundColor Green
$rows | Format-Table -AutoSize

