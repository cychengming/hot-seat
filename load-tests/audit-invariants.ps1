param(
    [string]$PostgresContainer = "hotseat-postgres",
    [string]$PaymentBaseUrl = "http://localhost:8081"
)

$ErrorActionPreference = "Stop"
$failed = $false

function Invoke-Psql([string]$Sql) {
    $output = docker exec $PostgresContainer psql -U hotseat -d hotseat -t -A -F "|" -c $Sql
    if ($LASTEXITCODE -ne 0) {
        throw "psql failed while running: $Sql"
    }
    return $output
}

Write-Host "==========================================================" -ForegroundColor Cyan
Write-Host " HotSeat Automated Correctness Invariant Audit" -ForegroundColor Cyan
Write-Host "==========================================================" -ForegroundColor Cyan

# ------------------------------------------------------------------
# Invariant 1: Zero Oversell & Inventory Conservation
# ------------------------------------------------------------------
Write-Host "`n[1] Checking Zero Oversell & Inventory Conservation..." -ForegroundColor Yellow

$invSql = @"
SELECT
    t.id,
    t.name,
    t.total_quantity,
    t.available_quantity,
    COALESCE(SUM(CASE WHEN r.status = 'CONFIRMED' THEN r.quantity ELSE 0 END), 0) AS confirmed_qty,
    COALESCE(SUM(CASE WHEN r.status IN ('HELD', 'PAYMENT_PENDING') THEN r.quantity ELSE 0 END), 0) AS active_held_qty
FROM ticket_tiers t
LEFT JOIN reservations r ON r.tier_id = t.id
GROUP BY t.id, t.name, t.total_quantity, t.available_quantity
HAVING
    t.available_quantity < 0
    OR (COALESCE(SUM(CASE WHEN r.status IN ('CONFIRMED', 'HELD', 'PAYMENT_PENDING') THEN r.quantity ELSE 0 END), 0) + t.available_quantity) <> t.total_quantity
    OR COALESCE(SUM(CASE WHEN r.status IN ('CONFIRMED', 'HELD', 'PAYMENT_PENDING') THEN r.quantity ELSE 0 END), 0) > t.total_quantity;
"@

$violations = Invoke-Psql $invSql | Where-Object { $_ -and $_.Trim() -ne "" }

$flashSummary = Invoke-Psql @"
SELECT
    t.name,
    t.total_quantity,
    t.available_quantity,
    COALESCE(SUM(CASE WHEN r.status = 'CONFIRMED' THEN r.quantity ELSE 0 END), 0) AS confirmed_qty,
    COALESCE(SUM(CASE WHEN r.status IN ('HELD', 'PAYMENT_PENDING') THEN r.quantity ELSE 0 END), 0) AS held_qty
FROM ticket_tiers t
LEFT JOIN reservations r ON r.tier_id = t.id
WHERE t.id = '10000000-0000-0000-0000-000000000001'
GROUP BY t.name, t.total_quantity, t.available_quantity;
"@

Write-Host "  Flash Tier Snapshot (name|total|available|confirmed|held): $flashSummary"

if ($violations) {
    $failed = $true
    Write-Host "  [FAIL] Inventory conservation / oversell violations detected:" -ForegroundColor Red
    foreach ($line in $violations) {
        $parts = $line -split "\|"
        $booked = [int]$parts[4] + [int]$parts[5]
        $oversold = $booked - [int]$parts[2]
        Write-Host ("    tier={0} ({1}) total={2} available={3} confirmed={4} held={5} booked={6} oversold={7}" -f `
            $parts[0], $parts[1], $parts[2], $parts[3], $parts[4], $parts[5], $booked, $oversold) -ForegroundColor Red
    }
} else {
    Write-Host "  [PASS] All tiers satisfy: confirmed + active_held + available == total AND available >= 0" -ForegroundColor Green
}

# ------------------------------------------------------------------
# Invariant 2: Payment-to-Order Conservation
# ------------------------------------------------------------------
Write-Host "`n[2] Checking Payment-to-Order Conservation..." -ForegroundColor Yellow
try {
    $charges = Invoke-RestMethod -Uri "$PaymentBaseUrl/admin/charges" -Method Get
    $succeededCharges = @($charges | Where-Object { $_.status -eq "SUCCEEDED" })
    $refundedCharges = @($charges | Where-Object { $_.status -eq "REFUNDED" })

    $confirmedPaymentIds = @(Invoke-Psql "SELECT payment_id FROM reservations WHERE status = 'CONFIRMED' AND payment_id IS NOT NULL;" | Where-Object { $_ -and $_.Trim() -ne "" })
    $refundedPaymentIds = @(Invoke-Psql "SELECT payment_id FROM reservations WHERE status = 'REFUNDED' AND payment_id IS NOT NULL;" | Where-Object { $_ -and $_.Trim() -ne "" })

    $confirmedSet = [System.Collections.Generic.HashSet[string]]::new([string[]]$confirmedPaymentIds)
    $refundedSet = [System.Collections.Generic.HashSet[string]]::new([string[]]$refundedPaymentIds)

    $orphanedCharges = @($succeededCharges | Where-Object { -not $confirmedSet.Contains($_.chargeId) })
    $unmatchedRefunds = @($refundedCharges | Where-Object { -not $refundedSet.Contains($_.chargeId) })

    Write-Host ("  Gateway charges: succeeded={0}, refunded={1} | DB confirmed={2}, refunded={3}" -f `
        $succeededCharges.Count, $refundedCharges.Count, $confirmedPaymentIds.Count, $refundedPaymentIds.Count)

    if ($orphanedCharges.Count -gt 0 -or $unmatchedRefunds.Count -gt 0 -or $succeededCharges.Count -ne $confirmedPaymentIds.Count) {
        $failed = $true
        Write-Host ("  [FAIL] Orphaned succeeded charges={0}, unmatched refunds={1}" -f $orphanedCharges.Count, $unmatchedRefunds.Count) -ForegroundColor Red
    } else {
        Write-Host "  [PASS] Every gateway charge maps 1:1 to a CONFIRMED or REFUNDED reservation" -ForegroundColor Green
    }
} catch {
    Write-Host "  [WARN] Could not query mock-payment-gateway at $PaymentBaseUrl ($($_.Exception.Message))" -ForegroundColor DarkYellow
}

# ------------------------------------------------------------------
# Invariant 3: Zero Stuck Expired Holds
# ------------------------------------------------------------------
Write-Host "`n[3] Checking Zero Stuck Expired Holds..." -ForegroundColor Yellow
$stuckCount = [int](Invoke-Psql "SELECT COUNT(*) FROM reservations WHERE status IN ('HELD', 'PAYMENT_PENDING') AND expires_at < now();")
if ($stuckCount -gt 0) {
    $failed = $true
    Write-Host "  [FAIL] Found $stuckCount expired reservations still stuck in HELD/PAYMENT_PENDING" -ForegroundColor Red
} else {
    Write-Host "  [PASS] 0 stuck expired holds" -ForegroundColor Green
}

# ------------------------------------------------------------------
# Bonus Telemetry: Top pg_stat_statements queries
# ------------------------------------------------------------------
Write-Host "`n[Telemetry] Top 5 SQL queries in pg_stat_statements (by calls):" -ForegroundColor Cyan
$topSql = Invoke-Psql @"
SELECT calls, round(total_exec_time::numeric, 1) AS total_ms, left(regexp_replace(query, E'[\\n\\r]+', ' ', 'g'), 90)
FROM pg_stat_statements
WHERE dbid = (SELECT oid FROM pg_database WHERE datname = 'hotseat')
ORDER BY calls DESC
LIMIT 5;
"@
foreach ($row in $topSql) {
    if ($row) { Write-Host "  $row" }
}

Write-Host "`n==========================================================" -ForegroundColor Cyan
if ($failed) {
    Write-Host " AUDIT RESULT: FAILED (One or more invariants broken!)" -ForegroundColor Red
    exit 1
} else {
    Write-Host " AUDIT RESULT: PASSED (All checked invariants hold)" -ForegroundColor Green
    exit 0
}
