# Runs the flash-sale benchmark once per strategy and prints a comparison table.
# Usage (from the project folder, with the app running on 19080):
#   powershell -ExecutionPolicy Bypass -File loadtest\run-all.ps1
#   powershell -ExecutionPolicy Bypass -File loadtest\run-all.ps1 -Buyers 50000 -Vus 400 -Stock 1000
param(
    [int]$Stock = 1000,
    [int]$Buyers = 20000,
    [int]$Vus = 200,
    [double]$ConfirmRate = 0,
    [string]$BaseUrl = "http://host.docker.internal:19080"
)

$ErrorActionPreference = "Stop"
$loadtest = (Resolve-Path "$PSScriptRoot").Path
New-Item -ItemType Directory -Force -Path "$loadtest\results" | Out-Null

$rows = @()
foreach ($strategy in "ATOMIC", "PESSIMISTIC", "OPTIMISTIC") {
    Write-Host "`n=== $strategy ===" -ForegroundColor Cyan
    docker run --rm -v "${loadtest}:/scripts" `
        -e BASE_URL=$BaseUrl -e STRATEGY=$strategy -e STOCK=$Stock -e BUYERS=$Buyers -e VUS=$Vus `
        -e CONFIRM_RATE=$ConfirmRate -e OUT=/scripts/results/$strategy.json `
        grafana/k6 run --quiet /scripts/flash-sale.js
    $r = Get-Content "$loadtest\results\$strategy.json" -Raw | ConvertFrom-Json
    $rows += [pscustomobject]@{
        Strategy    = $r.strategy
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
