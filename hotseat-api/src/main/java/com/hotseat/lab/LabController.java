package com.hotseat.lab;

import com.hotseat.admin.AdminScenarioController;
import com.hotseat.lab.LabModels.AuditReport;
import com.hotseat.lab.LabModels.BenchmarkRecord;
import com.hotseat.lab.LabModels.CustomRunRequest;
import com.hotseat.lab.LabModels.LabState;
import com.hotseat.lab.LabModels.RunSnapshot;
import com.hotseat.lab.LabModels.StartRunRequest;
import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Controller
@Tag(name = "5. Lab Console API", description = "k6 Docker runner, invariant audit, and chaos proxy")
public class LabController {

    private final LabService labService;
    private final AdminScenarioController adminScenarioController;

    public LabController(LabService labService, AdminScenarioController adminScenarioController) {
        this.labService = labService;
        this.adminScenarioController = adminScenarioController;
    }

    @Hidden
    @GetMapping("/")
    public String rootRedirect() {
        return "redirect:/lab.html";
    }

    @GetMapping("/api/v1/lab/state")
    @ResponseBody
    public LabState getState() {
        return labService.getState();
    }

    @PostMapping("/api/v1/lab/runs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @ResponseBody
    public RunSnapshot startRun(@RequestBody StartRunRequest request) {
        try {
            return labService.startRun(request);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    @PostMapping("/api/v1/lab/runs/custom")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @ResponseBody
    public RunSnapshot startCustomRun(@RequestBody CustomRunRequest request) {
        try {
            return labService.startCustomRun(request);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    @GetMapping("/api/v1/lab/runs/{runId}")
    @ResponseBody
    public RunSnapshot getRun(@PathVariable String runId) {
        try {
            return labService.getRun(runId);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
        }
    }

    @PostMapping("/api/v1/lab/runs/{runId}/stop")
    @ResponseBody
    public RunSnapshot stopRun(@PathVariable String runId) {
        try {
            return labService.stopRun(runId);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
        }
    }

    @GetMapping("/api/v1/lab/audit")
    @ResponseBody
    public AuditReport runAudit() {
        return labService.runInvariantAudit();
    }

    @PostMapping("/api/v1/lab/reset")
    @ResponseBody
    public Map<String, Object> resetAll(
            @RequestParam(name = "flashTierQty", defaultValue = "50") int flashTierQty,
            @RequestParam(name = "resetPgStats", defaultValue = "true") boolean resetPgStats
    ) {
        Map<String, Object> scenario = adminScenarioController.resetScenario(flashTierQty);
        Map<String, Object> payment = Map.of("status", "skipped");
        try {
            payment = labService.resetPaymentGateway();
        } catch (Exception ex) {
            payment = Map.of("error", ex.getMessage());
        }
        if (resetPgStats) {
            labService.resetPgStatStatements();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scenario", scenario);
        result.put("paymentChaos", payment);
        result.put("pgStatsReset", resetPgStats);
        return result;
    }

    @PostMapping("/api/v1/lab/chaos")
    @ResponseBody
    public Map<String, Object> updateChaos(@RequestBody Map<String, Object> body) {
        return labService.updatePaymentChaos(body);
    }

    @GetMapping("/api/v1/lab/benchmarks")
    @ResponseBody
    public List<BenchmarkRecord> listBenchmarks() {
        return labService.listBenchmarks();
    }

    @DeleteMapping("/api/v1/lab/benchmarks/{id}")
    @ResponseBody
    public Map<String, Object> deleteBenchmark(@PathVariable String id) {
        boolean removed = labService.deleteBenchmark(id);
        if (!removed) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Benchmark run not found: " + id);
        }
        return Map.of("deleted", true, "id", id);
    }
}
