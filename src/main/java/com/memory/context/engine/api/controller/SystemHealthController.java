package com.memory.context.engine.api.controller;

import com.memory.context.engine.infrastructure.resilience.ResilientAiExecutor;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Authenticated runtime observability endpoint showing circuit breaker health,
 * transactional outbox backlog, and JVM heap metrics.
 */
@RestController
@RequestMapping("/api/v1/system")
@RequiredArgsConstructor
public class SystemHealthController {

    private final ResilientAiExecutor resilientAiExecutor;
    private final JdbcTemplate jdbcTemplate;

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> getSystemHealth() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "UP");
        out.put("circuitBreakers", resilientAiExecutor.snapshot());

        try {
            Map<String, Long> outboxCounts = new LinkedHashMap<>();
            jdbcTemplate.query(
                    "SELECT status, COUNT(*) AS cnt FROM outbox_events GROUP BY status",
                    rs -> {
                        outboxCounts.put(rs.getString("status"), rs.getLong("cnt"));
                    });
            out.put("outbox", outboxCounts);
        } catch (Exception e) {
            out.put("outbox", Map.of("error", "unavailable"));
        }

        Runtime rt = Runtime.getRuntime();
        out.put("jvm", Map.of(
                "usedMemoryMb", (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024),
                "maxMemoryMb", rt.maxMemory() / (1024 * 1024)));

        return ResponseEntity.ok(out);
    }
}
