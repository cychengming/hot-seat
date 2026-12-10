package com.hotseat.lab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hotseat.admin.AdminScenarioController;
import com.hotseat.config.HotSeatProperties;
import com.hotseat.config.RuntimeStrategyManager;
import com.hotseat.lab.LabModels.AuditReport;
import com.hotseat.lab.LabModels.BenchmarkRecord;
import com.hotseat.lab.LabModels.CustomRunRequest;
import com.hotseat.lab.LabModels.DrillInfo;
import com.hotseat.lab.LabModels.FlashTierSnapshot;
import com.hotseat.lab.LabModels.LabState;
import com.hotseat.lab.LabModels.PaymentConservation;
import com.hotseat.lab.LabModels.RunSnapshot;
import com.hotseat.lab.LabModels.SqlStatRow;
import com.hotseat.lab.LabModels.StartRunRequest;
import com.hotseat.lab.LabModels.TierViolation;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@Service
public class LabService {

    private static final Logger log = LoggerFactory.getLogger(LabService.class);
    private static final Pattern SAFE_SCRIPT_NAME = Pattern.compile("^[a-zA-Z0-9._-]+\\.js$");
    private static final Set<String> ALLOWED_HTTP_METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");
    private static final int MAX_LOG_CHARS = 120_000;

    private static final Map<String, DrillMeta> KNOWN_DRILLS = Map.of(
            "phase0-oversell-hammer.js", new DrillMeta(
                    "Drill 1: Oversell Hammer",
                    "Phase 0",
                    "200 concurrent VUs fighting for 50 Flash VIP Floor tickets (exposes lost updates & overselling).",
                    true
            ),
            "phase0-n-plus-1-browse.js", new DrillMeta(
                    "Drill 2: N+1 Explosion",
                    "Phase 0",
                    "100 RPS for 20s browsing 50 seeded events (triggers 51 SQL queries per request under jpa-naive).",
                    false
            ),
            "phase0-slow-payment-pool-collapse.js", new DrillMeta(
                    "Drill 3: Slow-Payment Pool Collapse",
                    "Phase 0",
                    "Injects 3000ms payment latency + 20 checkout VUs + 10 unrelated browse VUs to saturate HikariCP.",
                    false
            ),
            "phase1-concurrency-500vu.js", new DrillMeta(
                    "Drill 4: 500-VU Concurrency Torture Test",
                    "Phase 1",
                    "500 concurrent VUs fighting for 100 tickets — benchmark jpa-optimistic vs jdbc-pessimistic vs jdbc-atomic-update (0 oversells).",
                    true
            ),
            "phase1-idempotent-timeout-retries.js", new DrillMeta(
                    "Drill 5: Idempotent Timeout Retries (25% Timeout)",
                    "Phase 1",
                    "40 VUs send duplicate holds & retry timed-out checkouts with identical Idempotency-Keys (0 double charges, 0 orphaned charges).",
                    false
            ),
            "phase2-presale-read-storm.js", new DrillMeta(
                    "Drill 6: Pre-Sale Read Storm (1,500 RPS, 95% Read)",
                    "Phase 2",
                    "Ramps to 1,500 RPS (50% full catalog browse, 45% event detail, 5% writes) to compare jdbc vs redis-aside vs redis-singleflight.",
                    false
            ),
            "phase2-cache-stampede.js", new DrillMeta(
                    "Drill 7: Cache Stampede (200 VUs + Periodic Flush)",
                    "Phase 2",
                    "200 concurrent readers hammer the hot event while cache flushes every 3s — compares redis-aside DB spikes vs redis-singleflight coalescing.",
                    false
            ),
            "phase2-cache-penetration.js", new DrillMeta(
                    "Drill 8: Cache Penetration (400 RPS Bogus IDs)",
                    "Phase 2",
                    "400 RPS of random non-existent eventIds (404) — compares negative-cache OFF vs ON to guard PostgreSQL.",
                    false
            )
    );

    private final HotSeatProperties properties;
    private final RuntimeStrategyManager strategyManager;
    private final JdbcClient jdbcClient;
    private final ObjectMapper objectMapper;
    private final RestClient paymentAdminClient;
    private final ExecutorService runnerExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, ActiveRun> runs = new ConcurrentHashMap<>();
    private final AtomicReference<String> latestRunId = new AtomicReference<>();
    private final Object historyFileLock = new Object();

    public LabService(
            HotSeatProperties properties,
            RuntimeStrategyManager strategyManager,
            JdbcClient jdbcClient,
            ObjectMapper objectMapper
    ) {
        this.properties = properties;
        this.strategyManager = strategyManager;
        this.jdbcClient = jdbcClient;
        this.objectMapper = objectMapper;

        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
        JdkClientHttpRequestFactory rf = new JdkClientHttpRequestFactory(httpClient);
        rf.setReadTimeout(Duration.ofSeconds(4));

        this.paymentAdminClient = RestClient.builder()
                .baseUrl(properties.payment().baseUrl())
                .requestFactory(rf)
                .build();
    }

    public LabState getState() {
        Path scriptsDir = resolveScriptsDir();
        Map<String, Object> activeConfig = strategyManager.snapshot();

        RunSnapshot latest = null;
        String latestId = latestRunId.get();
        if (latestId != null) {
            ActiveRun run = runs.get(latestId);
            if (run != null) {
                latest = run.snapshot();
            }
        }

        return new LabState(
                activeConfig,
                listDrills(scriptsDir),
                latest,
                fetchPaymentMap("/admin/chaos"),
                fetchPaymentMap("/admin/stats"),
                scriptsDir.toAbsolutePath().toString()
        );
    }

    public synchronized RunSnapshot startRun(StartRunRequest request) {
        if (request == null || request.script() == null || !SAFE_SCRIPT_NAME.matcher(request.script()).matches()) {
            throw new IllegalArgumentException("Invalid k6 script name");
        }

        // Prevent overlapping k6 runs from contaminating each other's metrics
        String currentId = latestRunId.get();
        if (currentId != null) {
            ActiveRun current = runs.get(currentId);
            if (current != null && "RUNNING".equals(current.status)) {
                throw new IllegalStateException("A k6 drill is already running (" + current.script + "). Stop it first.");
            }
        }

        Path scriptsDir = resolveScriptsDir();
        Path scriptFile = scriptsDir.resolve(request.script()).normalize();
        if (!scriptFile.startsWith(scriptsDir) || !Files.isRegularFile(scriptFile)) {
            throw new IllegalArgumentException("k6 script not found: " + request.script());
        }

        if (Boolean.TRUE.equals(request.resetPgStats())) {
            resetPgStatStatements();
        }

        String runId = UUID.randomUUID().toString().substring(0, 8);
        String containerName = "hotseat-k6-" + runId;
        Path summaryDir = ensureSummaryDir();
        Path summaryFile = summaryDir.resolve(runId + ".json");
        ActiveRun activeRun = new ActiveRun(runId, request.script(), containerName, request.label(), summaryFile);
        runs.put(runId, activeRun);
        latestRunId.set(runId);

        List<String> command = buildDockerK6Command(scriptsDir, summaryDir, runId, request, containerName);
        activeRun.appendLine("$ " + String.join(" ", command));

        runnerExecutor.submit(() -> executeRun(activeRun, command));
        return activeRun.snapshot();
    }

    public synchronized RunSnapshot startCustomRun(CustomRunRequest request) {
        if (request == null || request.path() == null || request.path().isBlank()) {
            throw new IllegalArgumentException("Endpoint path is required");
        }
        String method = request.method() != null ? request.method().trim().toUpperCase() : "GET";
        if (!ALLOWED_HTTP_METHODS.contains(method)) {
            throw new IllegalArgumentException("Unsupported HTTP method: " + method);
        }
        String path = request.path().trim();
        if (!path.startsWith("/")) {
            throw new IllegalArgumentException("Endpoint path must start with '/'");
        }

        int vus = request.vus() != null ? Math.max(1, Math.min(500, request.vus())) : 10;
        int durationSec = request.durationSeconds() != null ? Math.max(1, Math.min(120, request.durationSeconds())) : 10;
        int targetRps = request.targetRps() != null ? Math.max(0, Math.min(2000, request.targetRps())) : 0;

        String currentId = latestRunId.get();
        if (currentId != null) {
            ActiveRun current = runs.get(currentId);
            if (current != null && "RUNNING".equals(current.status)) {
                throw new IllegalStateException("A k6 drill is already running (" + current.script + "). Stop it first.");
            }
        }

        Path scriptsDir = resolveScriptsDir();
        Path runnerFile = scriptsDir.resolve("_custom-api-runner.js").normalize();
        if (!Files.isRegularFile(runnerFile)) {
            throw new IllegalStateException("Missing custom runner script: " + runnerFile);
        }

        if (Boolean.TRUE.equals(request.resetPgStats())) {
            resetPgStatStatements();
        }

        String runId = UUID.randomUUID().toString().substring(0, 8);
        String containerName = "hotseat-k6-" + runId;
        String label = method + " " + path + " (" + vus + " VUs, " + durationSec + "s"
                + (targetRps > 0 ? ", " + targetRps + " RPS" : "") + ")";
        Path summaryDir = ensureSummaryDir();
        Path summaryFile = summaryDir.resolve(runId + ".json");
        ActiveRun activeRun = new ActiveRun(runId, label, containerName, request.label(), summaryFile);
        runs.put(runId, activeRun);
        latestRunId.set(runId);

        List<String> command = buildCustomDockerK6Command(
                scriptsDir, summaryDir, runId, containerName, method, path,
                request.body() != null ? request.body() : "",
                request.idempotencyKey() != null ? request.idempotencyKey() : "",
                vus, durationSec, targetRps
        );
        activeRun.appendLine("$ custom k6 run -> " + label);

        runnerExecutor.submit(() -> executeRun(activeRun, command));
        return activeRun.snapshot();
    }

    public RunSnapshot getRun(String runId) {
        ActiveRun run = runs.get(runId);
        if (run == null) {
            throw new IllegalArgumentException("Run not found: " + runId);
        }
        return run.snapshot();
    }

    public RunSnapshot stopRun(String runId) {
        ActiveRun run = runs.get(runId);
        if (run == null) {
            throw new IllegalArgumentException("Run not found: " + runId);
        }
        run.stopRequested = true;
        Process proc = run.process;
        if (proc != null && proc.isAlive()) {
            proc.destroyForcibly();
        }
        // Best-effort stop of the named Docker container so k6 halts immediately
        runnerExecutor.submit(() -> {
            try {
                new ProcessBuilder("docker", "rm", "-f", run.containerName)
                        .redirectErrorStream(true)
                        .start()
                        .waitFor();
            } catch (Exception ignored) {
            }
        });
        run.status = "STOPPED";
        run.finishedAt = Instant.now();
        run.appendLine("\n[Lab Runner] Stop requested by user.");
        return run.snapshot();
    }

    public Map<String, Object> updatePaymentChaos(Map<String, Object> body) {
        return paymentAdminClient.post()
                .uri("/admin/chaos")
                .body(body)
                .retrieve()
                .body(new ParameterizedTypeReference<>() {
                });
    }

    public Map<String, Object> resetPaymentGateway() {
        return paymentAdminClient.post()
                .uri("/admin/reset")
                .retrieve()
                .body(new ParameterizedTypeReference<>() {
                });
    }

    public void resetPgStatStatements() {
        try {
            jdbcClient.sql("SELECT pg_stat_statements_reset()").query(String.class).optional();
        } catch (Exception ex) {
            log.warn("Could not reset pg_stat_statements: {}", ex.getMessage());
        }
    }

    public AuditReport runInvariantAudit() {
        List<TierViolation> violations = jdbcClient.sql("""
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
                            OR COALESCE(SUM(CASE WHEN r.status IN ('CONFIRMED', 'HELD', 'PAYMENT_PENDING') THEN r.quantity ELSE 0 END), 0) > t.total_quantity
                        """)
                .query((rs, rowNum) -> {
                    int total = rs.getInt("total_quantity");
                    int available = rs.getInt("available_quantity");
                    int confirmed = rs.getInt("confirmed_qty");
                    int held = rs.getInt("active_held_qty");
                    int booked = confirmed + held;
                    return new TierViolation(
                            rs.getObject("id", UUID.class),
                            rs.getString("name"),
                            total,
                            available,
                            confirmed,
                            held,
                            booked,
                            booked - total
                    );
                })
                .list();

        FlashTierSnapshot flashTier = jdbcClient.sql("""
                        SELECT
                            t.id,
                            t.name,
                            t.total_quantity,
                            t.available_quantity,
                            COALESCE(SUM(CASE WHEN r.status = 'CONFIRMED' THEN r.quantity ELSE 0 END), 0) AS confirmed_qty,
                            COALESCE(SUM(CASE WHEN r.status IN ('HELD', 'PAYMENT_PENDING') THEN r.quantity ELSE 0 END), 0) AS active_held_qty
                        FROM ticket_tiers t
                        LEFT JOIN reservations r ON r.tier_id = t.id
                        WHERE t.id = :tierId
                        GROUP BY t.id, t.name, t.total_quantity, t.available_quantity
                        """)
                .param("tierId", AdminScenarioController.FLASH_SALE_TIER_ID)
                .query((rs, rowNum) -> {
                    int total = rs.getInt("total_quantity");
                    int available = rs.getInt("available_quantity");
                    int confirmed = rs.getInt("confirmed_qty");
                    int held = rs.getInt("active_held_qty");
                    return new FlashTierSnapshot(
                            rs.getObject("id", UUID.class),
                            rs.getString("name"),
                            total,
                            available,
                            confirmed,
                            held,
                            Math.max(0, (confirmed + held) - total)
                    );
                })
                .optional()
                .orElse(null);

        PaymentConservation paymentConservation = auditPaymentConservation();

        Integer stuckHolds = jdbcClient.sql("""
                        SELECT COUNT(*)
                        FROM reservations
                        WHERE status IN ('HELD', 'PAYMENT_PENDING')
                          AND expires_at < now()
                        """)
                .query(Integer.class)
                .single();

        List<SqlStatRow> topQueries = fetchTopSqlQueries();

        boolean zeroOversellPassed = violations.isEmpty();
        boolean overallPassed = zeroOversellPassed
                && (!paymentConservation.available() || paymentConservation.passed())
                && stuckHolds == 0;

        return new AuditReport(
                overallPassed,
                zeroOversellPassed,
                flashTier,
                violations,
                paymentConservation,
                stuckHolds,
                topQueries,
                Instant.now()
        );
    }

    private PaymentConservation auditPaymentConservation() {
        try {
            List<Map<String, Object>> charges = paymentAdminClient.get()
                    .uri("/admin/charges")
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {
                    });
            if (charges == null) {
                charges = List.of();
            }

            List<String> dbConfirmed = jdbcClient.sql(
                            "SELECT payment_id FROM reservations WHERE status = 'CONFIRMED' AND payment_id IS NOT NULL")
                    .query(String.class)
                    .list();
            List<String> dbRefunded = jdbcClient.sql(
                            "SELECT payment_id FROM reservations WHERE status = 'REFUNDED' AND payment_id IS NOT NULL")
                    .query(String.class)
                    .list();

            Set<String> confirmedSet = new HashSet<>(dbConfirmed);
            Set<String> refundedSet = new HashSet<>(dbRefunded);

            int gatewaySucceeded = 0;
            int gatewayRefunded = 0;
            int orphaned = 0;
            int unmatchedRefunds = 0;

            for (Map<String, Object> c : charges) {
                String status = String.valueOf(c.get("status"));
                String chargeId = String.valueOf(c.get("chargeId"));
                if ("SUCCEEDED".equals(status)) {
                    gatewaySucceeded++;
                    if (!confirmedSet.contains(chargeId)) {
                        orphaned++;
                    }
                } else if ("REFUNDED".equals(status)) {
                    gatewayRefunded++;
                    if (!refundedSet.contains(chargeId)) {
                        unmatchedRefunds++;
                    }
                }
            }

            boolean passed = orphaned == 0 && unmatchedRefunds == 0 && gatewaySucceeded == dbConfirmed.size();
            String note = passed
                    ? "Every gateway charge maps 1:1 to a CONFIRMED or REFUNDED reservation."
                    : "Mismatch detected: orphaned=" + orphaned + ", unmatchedRefunds=" + unmatchedRefunds;

            return new PaymentConservation(
                    true,
                    passed,
                    gatewaySucceeded,
                    gatewayRefunded,
                    dbConfirmed.size(),
                    dbRefunded.size(),
                    orphaned,
                    note
            );
        } catch (Exception ex) {
            return new PaymentConservation(
                    false,
                    false,
                    0,
                    0,
                    0,
                    0,
                    0,
                    "mock-payment-gateway unreachable: " + ex.getMessage()
            );
        }
    }

    private List<SqlStatRow> fetchTopSqlQueries() {
        try {
            return jdbcClient.sql("""
                            SELECT calls,
                                   round(total_exec_time::numeric, 1) AS total_ms,
                                   round(mean_exec_time::numeric, 3) AS mean_ms,
                                   left(regexp_replace(query, E'[\\n\\r]+', ' ', 'g'), 120) AS query_preview
                            FROM pg_stat_statements
                            WHERE dbid = (SELECT oid FROM pg_database WHERE datname = current_database())
                            ORDER BY calls DESC
                            LIMIT 5
                            """)
                    .query((rs, rowNum) -> new SqlStatRow(
                            rs.getLong("calls"),
                            rs.getDouble("total_ms"),
                            rs.getDouble("mean_ms"),
                            rs.getString("query_preview")
                    ))
                    .list();
        } catch (Exception ex) {
            log.debug("pg_stat_statements unavailable: {}", ex.getMessage());
            return List.of();
        }
    }

    private List<String> buildDockerK6Command(
            Path scriptsDir,
            Path summaryDir,
            String runId,
            StartRunRequest request,
            String containerName
    ) {
        String k6Image = properties.lab() != null && properties.lab().k6Image() != null
                ? properties.lab().k6Image()
                : "grafana/k6:0.54.0";
        String baseUrl = properties.lab() != null && properties.lab().baseUrlFromDocker() != null
                ? properties.lab().baseUrlFromDocker()
                : "http://host.docker.internal:8080";
        String paymentUrl = properties.lab() != null && properties.lab().paymentUrlFromDocker() != null
                ? properties.lab().paymentUrlFromDocker()
                : "http://host.docker.internal:8081";

        List<String> cmd = new ArrayList<>();
        cmd.add("docker");
        cmd.add("run");
        cmd.add("--rm");
        cmd.add("--name");
        cmd.add(containerName);
        cmd.add("-v");
        cmd.add(scriptsDir.toAbsolutePath() + ":/scripts:ro");
        cmd.add("-v");
        cmd.add(summaryDir.toAbsolutePath() + ":/results");
        cmd.add("--add-host=host.docker.internal:host-gateway");
        cmd.add("-e");
        cmd.add("BASE_URL=" + baseUrl);
        cmd.add("-e");
        cmd.add("PAYMENT_URL=" + paymentUrl);
        if (request.flashTierQty() != null && request.flashTierQty() > 0) {
            cmd.add("-e");
            cmd.add("FLASH_TIER_QTY=" + request.flashTierQty());
        }
        cmd.add(k6Image);
        cmd.add("run");
        cmd.add("--no-color");
        cmd.add("--summary-trend-stats=avg,min,med,max,p(90),p(95),p(99)");
        cmd.add("--summary-export=/results/" + runId + ".json");
        cmd.add("/scripts/" + request.script());
        return cmd;
    }

    private List<String> buildCustomDockerK6Command(
            Path scriptsDir,
            Path summaryDir,
            String runId,
            String containerName,
            String method,
            String path,
            String body,
            String idempotencyKey,
            int vus,
            int durationSec,
            int targetRps
    ) {
        String k6Image = properties.lab() != null && properties.lab().k6Image() != null
                ? properties.lab().k6Image()
                : "grafana/k6:0.54.0";
        String baseUrl = properties.lab() != null && properties.lab().baseUrlFromDocker() != null
                ? properties.lab().baseUrlFromDocker()
                : "http://host.docker.internal:8080";
        String paymentUrl = properties.lab() != null && properties.lab().paymentUrlFromDocker() != null
                ? properties.lab().paymentUrlFromDocker()
                : "http://host.docker.internal:8081";

        List<String> cmd = new ArrayList<>();
        cmd.add("docker");
        cmd.add("run");
        cmd.add("--rm");
        cmd.add("--name");
        cmd.add(containerName);
        cmd.add("-v");
        cmd.add(scriptsDir.toAbsolutePath() + ":/scripts:ro");
        cmd.add("-v");
        cmd.add(summaryDir.toAbsolutePath() + ":/results");
        cmd.add("--add-host=host.docker.internal:host-gateway");
        cmd.add("-e");
        cmd.add("BASE_URL=" + baseUrl);
        cmd.add("-e");
        cmd.add("PAYMENT_URL=" + paymentUrl);
        cmd.add("-e");
        cmd.add("CUSTOM_METHOD=" + method);
        cmd.add("-e");
        cmd.add("CUSTOM_PATH=" + path);
        cmd.add("-e");
        cmd.add("CUSTOM_BODY=" + body);
        cmd.add("-e");
        cmd.add("CUSTOM_IDEMPOTENCY_KEY=" + idempotencyKey);
        cmd.add("-e");
        cmd.add("CUSTOM_VUS=" + vus);
        cmd.add("-e");
        cmd.add("CUSTOM_DURATION_SEC=" + durationSec);
        cmd.add("-e");
        cmd.add("CUSTOM_TARGET_RPS=" + targetRps);
        cmd.add(k6Image);
        cmd.add("run");
        cmd.add("--no-color");
        cmd.add("--summary-trend-stats=avg,min,med,max,p(90),p(95),p(99)");
        cmd.add("--summary-export=/results/" + runId + ".json");
        cmd.add("/scripts/_custom-api-runner.js");
        return cmd;
    }

    private void executeRun(ActiveRun run, List<String> command) {
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            Process process = pb.start();
            run.process = process;

            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    run.appendLine(line);
                }
            }

            int exitCode = process.waitFor();
            run.exitCode = exitCode;
            run.finishedAt = Instant.now();
            if (!run.stopRequested) {
                run.status = (exitCode == 0) ? "SUCCEEDED" : "FAILED";
                recordBenchmarkIfAvailable(run);
            }
        } catch (Exception ex) {
            run.finishedAt = Instant.now();
            if (!run.stopRequested) {
                run.status = "FAILED";
                run.appendLine("\n[Lab Runner Error] " + ex.getMessage());
            }
        } finally {
            cleanupTempSummary(run.summaryFile);
        }
    }

    public List<BenchmarkRecord> listBenchmarks() {
        Path historyFile = resolveHistoryFile();
        if (!Files.isRegularFile(historyFile)) {
            return List.of();
        }
        List<BenchmarkRecord> records = new ArrayList<>();
        synchronized (historyFileLock) {
            try {
                for (String line : Files.readAllLines(historyFile, StandardCharsets.UTF_8)) {
                    if (line == null || line.isBlank()) {
                        continue;
                    }
                    try {
                        records.add(objectMapper.readValue(line, BenchmarkRecord.class));
                    } catch (Exception parseEx) {
                        log.warn("Skipping malformed benchmark line: {}", parseEx.getMessage());
                    }
                }
            } catch (IOException ex) {
                log.warn("Failed to read benchmark history from {}: {}", historyFile, ex.getMessage());
            }
        }
        Collections.reverse(records);
        return records;
    }

    public boolean deleteBenchmark(String id) {
        Path historyFile = resolveHistoryFile();
        if (!Files.isRegularFile(historyFile)) {
            return false;
        }
        synchronized (historyFileLock) {
            try {
                List<String> lines = Files.readAllLines(historyFile, StandardCharsets.UTF_8);
                List<String> kept = new ArrayList<>(lines.size());
                boolean removed = false;
                for (String line : lines) {
                    if (line == null || line.isBlank()) {
                        continue;
                    }
                    try {
                        BenchmarkRecord rec = objectMapper.readValue(line, BenchmarkRecord.class);
                        if (id.equals(rec.id())) {
                            removed = true;
                            continue;
                        }
                    } catch (Exception ignored) {
                    }
                    kept.add(line);
                }
                if (removed) {
                    String content = kept.isEmpty() ? "" : String.join("\n", kept) + "\n";
                    Files.writeString(historyFile, content, StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                }
                return removed;
            } catch (IOException ex) {
                log.warn("Failed to delete benchmark {} from {}: {}", id, historyFile, ex.getMessage());
                return false;
            }
        }
    }

    private void recordBenchmarkIfAvailable(ActiveRun run) {
        if (run.summaryFile == null || !Files.isRegularFile(run.summaryFile)) {
            return;
        }
        try {
            JsonNode root = objectMapper.readTree(run.summaryFile.toFile());
            JsonNode metrics = root.path("metrics");
            if (metrics.isMissingNode()) {
                return;
            }

            JsonNode httpReqs = unwrapMetricValues(metrics.path("http_reqs"));
            JsonNode httpFailed = unwrapMetricValues(metrics.path("http_req_failed"));
            JsonNode httpDur = unwrapMetricValues(metrics.path("http_req_duration"));

            long totalRequests = httpReqs.path("count").asLong(0);
            double rps = round2(httpReqs.path("rate").asDouble(0.0));
            double errorRatePct = round2(httpFailed.path("value").asDouble(0.0) * 100.0);
            double p50Ms = round2(httpDur.path("med").asDouble(0.0));
            double p95Ms = round2(httpDur.path("p(95)").asDouble(0.0));
            Double p99Ms = httpDur.has("p(99)") ? round2(httpDur.path("p(99)").asDouble(0.0)) : null;
            double avgMs = round2(httpDur.path("avg").asDouble(0.0));
            double maxMs = round2(httpDur.path("max").asDouble(0.0));

            AuditReport audit = null;
            try {
                audit = runInvariantAudit();
            } catch (Exception auditEx) {
                log.warn("Post-run audit failed while recording benchmark {}: {}", run.runId, auditEx.getMessage());
            }

            int oversold = 0;
            int orphaned = 0;
            boolean auditPassed = true;
            Long topSqlCalls = null;
            if (audit != null) {
                auditPassed = audit.passed();
                if (audit.flashTier() != null) {
                    oversold = audit.flashTier().oversoldQuantity();
                }
                if (oversold == 0 && audit.violations() != null && !audit.violations().isEmpty()) {
                    oversold = audit.violations().stream()
                            .mapToInt(TierViolation::oversoldQuantity)
                            .max()
                            .orElse(0);
                }
                if (audit.paymentConservation() != null) {
                    orphaned = audit.paymentConservation().orphanedCharges();
                }
                if (audit.topQueries() != null && !audit.topQueries().isEmpty()) {
                    topSqlCalls = audit.topQueries().getFirst().calls();
                }
            }

            String cleanLabel = (run.userLabel != null && !run.userLabel.isBlank())
                    ? run.userLabel.trim()
                    : currentPhaseTag();

            BenchmarkRecord record = new BenchmarkRecord(
                    run.runId,
                    Instant.now(),
                    strategyManager.phaseTag(),
                    cleanLabel,
                    run.script,
                    strategyManager.catalogReadMode(),
                    strategyManager.bookingStrategy(),
                    strategyManager.txBoundary(),
                    strategyManager.virtualThreads(),
                    totalRequests,
                    rps,
                    p50Ms,
                    p95Ms,
                    p99Ms,
                    avgMs,
                    maxMs,
                    errorRatePct,
                    oversold,
                    orphaned,
                    auditPassed,
                    topSqlCalls
            );

            appendBenchmark(record);
            run.appendLine("\n[Lab Benchmark] Saved run " + run.runId + " to benchmarks/history.jsonl"
                    + " (RPS=" + rps + ", p95=" + p95Ms + "ms, p99=" + (p99Ms != null ? p99Ms + "ms" : "n/a")
                    + ", err=" + errorRatePct + "%, oversold=" + oversold + ", audit=" + (auditPassed ? "PASS" : "FAIL") + ")");
        } catch (Exception ex) {
            log.warn("Failed to record benchmark summary for run {}: {}", run.runId, ex.getMessage());
        }
    }

    private void appendBenchmark(BenchmarkRecord record) throws IOException {
        Path historyFile = resolveHistoryFile();
        Files.createDirectories(historyFile.getParent());
        String jsonLine = objectMapper.writeValueAsString(record) + "\n";
        synchronized (historyFileLock) {
            Files.writeString(historyFile, jsonLine, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }

    private JsonNode unwrapMetricValues(JsonNode metricNode) {
        if (metricNode != null && metricNode.has("values")) {
            return metricNode.get("values");
        }
        return metricNode;
    }

    private double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private String currentPhaseTag() {
        return strategyManager.phaseTag();
    }

    private Path resolveBenchmarksDir() {
        if (properties.lab() != null && properties.lab().benchmarksDir() != null
                && !properties.lab().benchmarksDir().isBlank()) {
            return Path.of(properties.lab().benchmarksDir()).toAbsolutePath().normalize();
        }
        Path direct = Path.of("benchmarks").toAbsolutePath().normalize();
        if (Files.isDirectory(direct)) {
            return direct;
        }
        Path parent = Path.of("..", "benchmarks").toAbsolutePath().normalize();
        if (Files.isDirectory(parent)) {
            return parent;
        }
        return direct;
    }

    private Path resolveHistoryFile() {
        return resolveBenchmarksDir().resolve("history.jsonl");
    }

    private Path ensureSummaryDir() {
        Path dir = resolveBenchmarksDir().resolve(".k6-summary");
        try {
            Files.createDirectories(dir);
        } catch (IOException ex) {
            log.warn("Could not create k6 summary directory {}: {}", dir, ex.getMessage());
        }
        return dir;
    }

    private void cleanupTempSummary(Path summaryFile) {
        if (summaryFile != null) {
            try {
                Files.deleteIfExists(summaryFile);
            } catch (IOException ignored) {
            }
        }
    }

    private List<DrillInfo> listDrills(Path scriptsDir) {
        if (!Files.isDirectory(scriptsDir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(scriptsDir)) {
            return files
                    .filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .filter(name -> name.endsWith(".js") && !name.startsWith("_"))
                    .sorted(Comparator.naturalOrder())
                    .map(name -> {
                        DrillMeta meta = KNOWN_DRILLS.get(name);
                        if (meta != null) {
                            return new DrillInfo(name, meta.title(), meta.phase(), meta.description(), meta.supportsFlashTierQty());
                        }
                        return new DrillInfo(name, name, "Custom", "k6 scenario script in load-tests/k6/" + name, false);
                    })
                    .sorted(Comparator.comparing(DrillInfo::phase).thenComparing(DrillInfo::title))
                    .toList();
        } catch (IOException ex) {
            log.warn("Failed to list k6 scripts in {}: {}", scriptsDir, ex.getMessage());
            return List.of();
        }
    }

    private Path resolveScriptsDir() {
        if (properties.lab() != null && properties.lab().k6ScriptsDir() != null
                && !properties.lab().k6ScriptsDir().isBlank()) {
            return Path.of(properties.lab().k6ScriptsDir()).toAbsolutePath().normalize();
        }
        Path direct = Path.of("load-tests", "k6").toAbsolutePath().normalize();
        if (Files.isDirectory(direct)) {
            return direct;
        }
        Path parent = Path.of("..", "load-tests", "k6").toAbsolutePath().normalize();
        if (Files.isDirectory(parent)) {
            return parent;
        }
        return direct;
    }

    private Map<String, Object> fetchPaymentMap(String path) {
        try {
            Map<String, Object> result = paymentAdminClient.get()
                    .uri(path)
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {
                    });
            return result != null ? result : Map.of();
        } catch (Exception ex) {
            return Map.of("error", "unreachable: " + ex.getMessage());
        }
    }

    @PreDestroy
    void shutdown() {
        runs.values().forEach(r -> {
            if (r.process != null && r.process.isAlive()) {
                r.process.destroyForcibly();
            }
        });
        runnerExecutor.shutdownNow();
    }

    private record DrillMeta(String title, String phase, String description, boolean supportsFlashTierQty) {
    }

    private static final class ActiveRun {
        final String runId;
        final String script;
        final String containerName;
        final String userLabel;
        final Path summaryFile;
        final Instant startedAt = Instant.now();
        final StringBuilder output = new StringBuilder();
        volatile Process process;
        volatile String status = "RUNNING";
        volatile Instant finishedAt;
        volatile Integer exitCode;
        volatile boolean stopRequested;

        ActiveRun(String runId, String script, String containerName, String userLabel, Path summaryFile) {
            this.runId = runId;
            this.script = script;
            this.containerName = containerName;
            this.userLabel = userLabel;
            this.summaryFile = summaryFile;
        }

        synchronized void appendLine(String line) {
            if (output.length() > MAX_LOG_CHARS) {
                return;
            }
            output.append(line).append('\n');
        }

        synchronized RunSnapshot snapshot() {
            return new RunSnapshot(runId, script, status, startedAt, finishedAt, exitCode, output.toString());
        }
    }
}
