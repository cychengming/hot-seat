param(
    [Parameter(Mandatory = $true)]
    [string]$Script,

    [string]$BaseUrl = "http://host.docker.internal:8080",
    [string]$PaymentUrl = "http://host.docker.internal:8081",
    [string[]]$ExtraArgs = @()
)

$ErrorActionPreference = "Stop"
$scriptDir = Join-Path $PSScriptRoot "k6"
$scriptPath = Join-Path $scriptDir $Script

if (-not (Test-Path $scriptPath)) {
    Write-Error "k6 script not found: $scriptPath"
    exit 1
}

Write-Host "Running k6 drill via Docker: $Script" -ForegroundColor Cyan
docker run --rm -i `
    -v "${scriptDir}:/scripts:ro" `
    --add-host=host.docker.internal:host-gateway `
    -e "BASE_URL=$BaseUrl" `
    -e "PAYMENT_URL=$PaymentUrl" `
    grafana/k6:0.54.0 run "/scripts/$Script" @ExtraArgs
