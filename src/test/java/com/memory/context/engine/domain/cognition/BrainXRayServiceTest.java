package com.memory.context.engine.domain.cognition;

import com.memory.context.engine.domain.relationship.entity.RelationshipType;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class BrainXRayServiceTest {

    private final BrainXRayService service = new BrainXRayService(mock(JdbcTemplate.class));

    @Test
    void handlesEmptyGraphSafely() {
        var snap = service.analyze(List.of(), List.of());
        assertThat(snap.dominoes()).isEmpty();
        assertThat(snap.echoes()).isEmpty();
        assertThat(snap.openLoops()).isEmpty();
        assertThat(snap.contradictions()).isEmpty();
    }

    @Test
    void findsTopWinDriverAndPainTriggerDominoes() {
        var nodes = List.of(
                new BrainXRayService.NodeInfo(1, "Skip specs", 9, null, 0.8, 1.0, List.of("backend")),
                new BrainXRayService.NodeInfo(2, "Pool outage", 9, null, 0.8, 1.0, List.of("incident")),
                new BrainXRayService.NodeInfo(3, "Morning deep work", 8, null, 0.9, 5.0, List.of("focus")),
                new BrainXRayService.NodeInfo(4, "Shipped v2 clean", 9, null, 0.9, 5.0, List.of("delivery")),
                new BrainXRayService.NodeInfo(5, "Zero prod bugs", 9, null, 0.85, 5.0, List.of("delivery")));
        var edges = List.of(
                new BrainXRayService.EdgeInfo(10, 2, 1, RelationshipType.CAUSED_BY, 0.95, "No spec led to outage"),
                new BrainXRayService.EdgeInfo(11, 4, 3, RelationshipType.SUPPORTS, 0.90, "Deep work enabled clean ship"),
                new BrainXRayService.EdgeInfo(12, 5, 4, RelationshipType.EXTENDS, 0.88, "Clean ship reduced bugs"));

        var snap = service.analyze(nodes, edges);
        assertThat(snap.dominoes()).anyMatch(d -> d.kind().equals("PAIN_TRIGGER") && d.rootMemoryId() == 1L);
        assertThat(snap.dominoes()).anyMatch(d -> d.kind().equals("WIN_DRIVER") && d.rootMemoryId() == 3L && d.affectedCount() == 2);
    }

    @Test
    void detectsCrossDomainStructuralEchoWithEarlyWarning() {
        // Identical 2-edge causal shape across completely unrelated domains ("backend" vs "fitness")
        var nodes = List.of(
                new BrainXRayService.NodeInfo(1, "Deploy rushed", 8, null, 0.7, 2.0, List.of("backend")),
                new BrainXRayService.NodeInfo(2, "Skipped load test", 8, null, 0.7, 2.0, List.of("backend")),
                new BrainXRayService.NodeInfo(3, "Overtime sprint", 7, null, 0.6, 2.0, List.of("backend")),
                new BrainXRayService.NodeInfo(4, "Knee injury", 8, null, 0.8, 1.0, List.of("fitness")),
                new BrainXRayService.NodeInfo(5, "Skipped rest days", 8, null, 0.8, 2.0, List.of("fitness")),
                new BrainXRayService.NodeInfo(6, "Chased PR time", 7, null, 0.7, 2.0, List.of("fitness")));
        var edges = List.of(
                new BrainXRayService.EdgeInfo(10, 1, 2, RelationshipType.CAUSED_BY, 0.9, ""),
                new BrainXRayService.EdgeInfo(11, 2, 3, RelationshipType.CAUSED_BY, 0.85, ""),
                new BrainXRayService.EdgeInfo(12, 4, 5, RelationshipType.CAUSED_BY, 0.92, ""),
                new BrainXRayService.EdgeInfo(13, 5, 6, RelationshipType.CAUSED_BY, 0.87, ""));

        var snap = service.analyze(nodes, edges);
        assertThat(snap.echoes()).hasSize(1);
        var echo = snap.echoes().get(0);
        assertThat(echo.isEarlyEcho()).isFalse();
        assertThat(echo.earlyWarning()).isTrue();
        assertThat(List.of(echo.domainA(), echo.domainB())).containsExactlyInAnyOrder("backend", "fitness");
    }

    @Test
    void detectsOpenLoopsOnlyWhenUnmitigatedAndExtractsContradictions() {
        var nodes = List.of(
                new BrainXRayService.NodeInfo(1, "Unresolved incident", 9, null, 0.9, 1.0, List.of("incident")),
                new BrainXRayService.NodeInfo(2, "Fixed outage", 9, null, 0.8, 1.0, List.of("incident")),
                new BrainXRayService.NodeInfo(3, "Added circuit breaker", 8, null, 0.8, 5.0, List.of("backend")),
                new BrainXRayService.NodeInfo(4, "Skip specs belief", 7, null, 0.7, null, List.of("process")));
        var edges = List.of(
                new BrainXRayService.EdgeInfo(20, 3, 2, RelationshipType.RESOLVES, 0.95, "Fixed outage"),
                new BrainXRayService.EdgeInfo(21, 4, 1, RelationshipType.CONTRADICTS, 0.88, "Conflicts with incident lesson"));

        var snap = service.analyze(nodes, edges);
        assertThat(snap.openLoops()).extracting(BrainXRayService.OpenLoopInsight::memoryId)
                .containsExactly(1L); // #2 was resolved by #3!
        assertThat(snap.contradictions()).hasSize(1);
        assertThat(snap.contradictions().get(0).type()).isEqualTo("CONTRADICTS");
    }
}
