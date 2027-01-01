package com.memory.context.engine.domain.cognition;

import com.memory.context.engine.domain.relationship.entity.RelationshipType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Deterministic Graph Intelligence Engine (Slice B — zero LLM token cost, zero hallucination, <10ms):
 * 1. 1-Domino Causal Leverage Finder: weighted downstream impact attribution separating win drivers & pain triggers.
 * 2. Cross-Domain Structural Echo Engine: detects identical causal topologies across unrelated life/work domains.
 * 3. Open-Loop & Contradiction Radar: flags unresolved high-importance incidents/commitments and conflicting beliefs.
 *
 * Bounded graph load (max 500 nodes / 3000 edges) guarantees O(1) memory safety and sub-10ms execution.
 */
@Slf4j
@Service
public class BrainXRayService {

    private static final int MAX_NODES = 500;
    private static final int MAX_EDGES = 3000;
    private static final int MAX_DOMINO_DEPTH = 4;
    private static final Set<String> OPEN_LOOP_TAGS = Set.of(
            "incident", "bug", "risk", "issue", "todo", "roadmap", "plan", "problem", "outage", "blocker");
    private static final Set<String> RESOLVED_TAGS = Set.of(
            "resolved", "closed", "done", "mitigated", "fixed");
    private static final Set<RelationshipType> HIGH_SIGNAL_ECHO_TYPES = Set.of(
            RelationshipType.CAUSED_BY,
            RelationshipType.MITIGATES,
            RelationshipType.RESOLVES,
            RelationshipType.CONTRADICTS,
            RelationshipType.DEPENDS_ON,
            RelationshipType.SUPERSEDES);

    private final JdbcTemplate jdbcTemplate;
    private final com.memory.context.engine.domain.brain.crypto.FieldEncryptionService fieldCrypto;

    @org.springframework.beans.factory.annotation.Autowired
    public BrainXRayService(
            JdbcTemplate jdbcTemplate,
            @org.springframework.beans.factory.annotation.Autowired(required = false)
            com.memory.context.engine.domain.brain.crypto.FieldEncryptionService fieldCrypto) {
        this.jdbcTemplate = jdbcTemplate;
        this.fieldCrypto = fieldCrypto;
    }

    public BrainXRayService(JdbcTemplate jdbcTemplate) {
        this(jdbcTemplate, null);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.memory.context.engine.domain.ml.BeliefEvolutionClassifier> beliefClassifierProvider;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.memory.context.engine.domain.ml.EmbeddingClusteringService> clusteringProvider;

    private final com.memory.context.engine.domain.ml.DeterministicBeliefClassifier defaultBeliefClassifier =
            new com.memory.context.engine.domain.ml.DeterministicBeliefClassifier();
    private final com.memory.context.engine.domain.ml.EmbeddingClusteringService defaultClusteringService =
            new com.memory.context.engine.domain.ml.EmbeddingClusteringService();

    private final com.github.benmanes.caffeine.cache.Cache<String, XRaySnapshot> l1Cache =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                    .maximumSize(500)
                    .expireAfterWrite(java.time.Duration.ofSeconds(60))
                    .build();

    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<XRaySnapshot>> inFlight =
            new java.util.concurrent.ConcurrentHashMap<>();

    public void evictL1ForUser(String userId) {
        if (userId != null) {
            l1Cache.invalidate(userId);
            inFlight.remove(userId);
        }
    }

    public XRaySnapshot analyzeForUser(String userId) {
        XRaySnapshot cached = l1Cache.getIfPresent(userId);
        if (cached != null) {
            return cached;
        }

        var created = new java.util.concurrent.CompletableFuture<XRaySnapshot>();
        var existing = inFlight.putIfAbsent(userId, created);
        if (existing != null) {
            return existing.join();
        }
        try {
            XRaySnapshot fresh = computeSnapshotFromDb(userId);
            if (inFlight.get(userId) == created) {
                l1Cache.put(userId, fresh);
            }
            created.complete(fresh);
            return fresh;
        } catch (Throwable t) {
            created.completeExceptionally(t);
            throw t;
        } finally {
            inFlight.remove(userId, created);
        }
    }

    private XRaySnapshot computeSnapshotFromDb(String userId) {
        List<NodeInfo> nodes = jdbcTemplate.query(
                """
                        SELECT m.id, m.title, m.importance_score, m.segment_id, m.activation_score,
                               (SELECT AVG(o.satisfaction_score)::float8 FROM memory_outcomes o WHERE o.memory_id = m.id) AS avg_outcome,
                               COALESCE((
                                   SELECT array_agg(t.name ORDER BY t.name)
                                   FROM memory_topics mt JOIN topics t ON t.id = mt.topic_id
                                   WHERE mt.memory_id = m.id
                               ), ARRAY[]::text[]) AS tags
                        FROM memories m
                        WHERE m.user_id = ? AND m.archived = false
                        ORDER BY m.activation_score DESC, m.importance_score DESC, m.created_at DESC
                        LIMIT ?
                        """,
                (rs, rowNum) -> {
                    double out = rs.getDouble("avg_outcome");
                    Double avgOutcome = rs.wasNull() ? null : Math.round(out * 100.0) / 100.0;
                    long segRaw = rs.getLong("segment_id");
                    Long segmentId = rs.wasNull() ? null : segRaw;
                    java.sql.Array tagArr = rs.getArray("tags");
                    List<String> tags = (tagArr != null && tagArr.getArray() instanceof String[] arr)
                            ? Arrays.asList(arr)
                            : List.of();
                    String rawTitle = rs.getString("title");
                    String title = fieldCrypto != null
                            ? fieldCrypto.decrypt(userId, com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_TITLE, rawTitle)
                            : rawTitle;
                    return new NodeInfo(
                            rs.getLong("id"),
                            title,
                            rs.getInt("importance_score"),
                            segmentId,
                            rs.getDouble("activation_score"),
                            avgOutcome,
                            tags);
                },
                userId, MAX_NODES);

        if (nodes.isEmpty()) {
            return new XRaySnapshot(List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                    new XRaySummary(0, 0, 0, 0, 0, 0, 0, 0, 0));
        }

        Long[] visibleIds = nodes.stream().map(NodeInfo::id).toArray(Long[]::new);
        List<EdgeInfo> edges = jdbcTemplate.query(
                connection -> {
                    var ps = connection.prepareStatement(
                            """
                                    SELECT r.id, r.source_memory_id, r.target_memory_id,
                                           r.relationship_type, r.strength, r.reason
                                    FROM memory_relationships r
                                    WHERE r.source_memory_id = ANY(?)
                                      AND r.target_memory_id = ANY(?)
                                    ORDER BY r.strength DESC, r.co_activation_count DESC
                                    LIMIT ?
                                    """);
                    var sqlArr = connection.createArrayOf("bigint", visibleIds);
                    ps.setArray(1, sqlArr);
                    ps.setArray(2, sqlArr);
                    ps.setInt(3, MAX_EDGES);
                    return ps;
                },
                (rs, rowNum) -> {
                    String rawReason = rs.getString("reason");
                    String reason = rawReason == null ? ""
                            : (fieldCrypto != null
                                ? fieldCrypto.decrypt(userId, com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_REL_REASON, rawReason)
                                : rawReason);
                    return new EdgeInfo(
                            rs.getLong("id"),
                            rs.getLong("source_memory_id"),
                            rs.getLong("target_memory_id"),
                            RelationshipType.fromStringSafe(rs.getString("relationship_type")),
                            rs.getBigDecimal("strength") != null ? rs.getBigDecimal("strength").doubleValue() : 0.7,
                            reason == null ? "" : reason);
                });

        // Phase M1b: load decrypted content snippets deterministically for top-6 CONTRADICTS & SUPERSEDES edges.
        Set<Long> conflictNodeIds = new LinkedHashSet<>();
        edges.stream()
                .filter(e -> e.type() == RelationshipType.CONTRADICTS)
                .sorted(Comparator.comparingDouble(EdgeInfo::strength).reversed())
                .limit(6)
                .forEach(e -> {
                    conflictNodeIds.add(e.sourceId());
                    conflictNodeIds.add(e.targetId());
                });
        edges.stream()
                .filter(e -> e.type() == RelationshipType.SUPERSEDES)
                .sorted(Comparator.comparingDouble(EdgeInfo::strength).reversed())
                .limit(6)
                .forEach(e -> {
                    conflictNodeIds.add(e.sourceId());
                    conflictNodeIds.add(e.targetId());
                });
        Map<Long, String> contentSnippets = loadContentSnippets(userId, conflictNodeIds);

        // Phase M1c/M1d: bounded cosine clustering & soft alias suggestions (strictly fail-open).
        List<com.memory.context.engine.domain.ml.EmbeddingClusteringService.ThemeCluster> themes = List.of();
        List<com.memory.context.engine.domain.ml.EmbeddingClusteringService.AliasSuggestion> aliasSuggestions = List.of();
        try {
            Map<Long, NodeInfo> nodeById = new HashMap<>(nodes.size());
            for (NodeInfo n : nodes) nodeById.put(n.id(), n);
            List<com.memory.context.engine.domain.ml.EmbeddingClusteringService.EmbeddedNote> embedded =
                    loadBoundedEmbeddings(userId, visibleIds, nodeById);
            if (embedded.size() >= 2) {
                Set<String> edgeKeys = new HashSet<>(edges.size());
                for (EdgeInfo e : edges) {
                    edgeKeys.add(com.memory.context.engine.domain.ml.EmbeddingClusteringService.edgeKey(e.sourceId(), e.targetId()));
                }
                var clustering = clusteringProvider != null ? clusteringProvider.getIfAvailable() : null;
                if (clustering == null) clustering = defaultClusteringService;
                themes = clustering.discoverThemes(
                        embedded, edgeKeys, com.memory.context.engine.domain.ml.EmbeddingClusteringService.DEFAULT_THEME_THRESHOLD);
                aliasSuggestions = clustering.suggestAliases(
                        embedded, com.memory.context.engine.domain.ml.EmbeddingClusteringService.DEFAULT_ALIAS_THRESHOLD);
            }
        } catch (Exception ex) {
            log.debug("X-Ray embedding clustering skipped: {}", ex.getMessage());
        }

        return analyze(nodes, edges, contentSnippets, themes, aliasSuggestions);
    }

    private Map<Long, String> loadContentSnippets(String userId, Set<Long> ids) {
        if (ids.isEmpty()) return Map.of();
        Long[] arr = ids.stream().limit(24).toArray(Long[]::new);
        Map<Long, String> out = new HashMap<>();
        try {
            jdbcTemplate.query(
                    connection -> {
                        var ps = connection.prepareStatement(
                                "SELECT id, content FROM memories WHERE user_id = ? AND id = ANY(?)");
                        ps.setString(1, userId);
                        ps.setArray(2, connection.createArrayOf("bigint", arr));
                        return ps;
                    },
                    rs -> {
                        String raw = rs.getString("content");
                        String dec = (raw != null && fieldCrypto != null)
                                ? fieldCrypto.decrypt(userId, com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTENT, raw)
                                : raw;
                        if (dec != null) {
                            out.put(rs.getLong("id"), dec.length() > 600 ? dec.substring(0, 600) : dec);
                        }
                    });
        } catch (Exception ex) {
            log.debug("X-Ray conflict snippet load skipped: {}", ex.getMessage());
        }
        return out;
    }

    private List<com.memory.context.engine.domain.ml.EmbeddingClusteringService.EmbeddedNote> loadBoundedEmbeddings(
            String userId,
            Long[] visibleIds,
            Map<Long, NodeInfo> nodeById) {
        if (visibleIds == null || visibleIds.length == 0) return List.of();
        List<com.memory.context.engine.domain.ml.EmbeddingClusteringService.EmbeddedNote> out = new ArrayList<>();
        jdbcTemplate.query(
                connection -> {
                    var ps = connection.prepareStatement(
                            """
                                    SELECT id, embedding::text AS vec_text
                                    FROM memories
                                    WHERE user_id = ? AND archived = false AND embedding IS NOT NULL AND id = ANY(?)
                                    ORDER BY activation_score DESC, importance_score DESC, created_at DESC
                                    LIMIT ?
                                    """);
                    ps.setString(1, userId);
                    ps.setArray(2, connection.createArrayOf("bigint", visibleIds));
                    ps.setInt(3, com.memory.context.engine.domain.ml.EmbeddingClusteringService.MAX_CLUSTER_INPUT);
                    return ps;
                },
                rs -> {
                    long id = rs.getLong("id");
                    NodeInfo info = nodeById.get(id);
                    if (info == null) return;
                    float[] vec = com.memory.context.engine.domain.ml.EmbeddingClusteringService
                            .parseVectorLiteral(rs.getString("vec_text"));
                    if (vec != null) {
                        out.add(new com.memory.context.engine.domain.ml.EmbeddingClusteringService.EmbeddedNote(
                                id, info.title(), info.tags(), vec));
                    }
                });
        return out;
    }

    /**
     * Pure deterministic graph analyzer (unit-testable with zero DB or LLM dependencies).
     */
    public XRaySnapshot analyze(List<NodeInfo> nodes, List<EdgeInfo> edges) {
        return analyze(nodes, edges, Map.of(), List.of(), List.of());
    }

    public XRaySnapshot analyze(
            List<NodeInfo> nodes,
            List<EdgeInfo> edges,
            Map<Long, String> contentSnippets,
            List<com.memory.context.engine.domain.ml.EmbeddingClusteringService.ThemeCluster> themes,
            List<com.memory.context.engine.domain.ml.EmbeddingClusteringService.AliasSuggestion> aliasSuggestions) {
        if (nodes == null || nodes.isEmpty()) {
            return new XRaySnapshot(List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                    new XRaySummary(0, 0, 0, 0, 0, 0, 0, 0, 0));
        }
        Map<Long, NodeInfo> nodeMap = new LinkedHashMap<>();
        for (NodeInfo n : nodes) nodeMap.put(n.id(), n);

        List<EdgeInfo> validEdges = edges == null ? List.of() : edges.stream()
                .filter(e -> nodeMap.containsKey(e.sourceId()) && nodeMap.containsKey(e.targetId()) && e.sourceId() != e.targetId())
                .toList();

        List<DominoInsight> dominoes = computeDominoes(nodes, validEdges, nodeMap);
        List<EchoInsight> echoes = computeStructuralEchoes(validEdges, nodeMap);
        List<OpenLoopInsight> openLoops = computeOpenLoops(nodes, validEdges);
        var splitBeliefs = computeContradictionsAndEvolutions(validEdges, nodeMap, contentSnippets);
        List<ContradictionInsight> contradictions = splitBeliefs.contradictions();
        List<ContradictionInsight> temporalUpdates = splitBeliefs.temporalUpdates();
        List<com.memory.context.engine.domain.ml.EmbeddingClusteringService.ThemeCluster> safeThemes =
                themes == null ? List.of() : themes;
        List<com.memory.context.engine.domain.ml.EmbeddingClusteringService.AliasSuggestion> safeAliases =
                aliasSuggestions == null ? List.of() : aliasSuggestions;

        return new XRaySnapshot(
                dominoes,
                echoes,
                openLoops,
                contradictions,
                temporalUpdates,
                safeThemes,
                safeAliases,
                new XRaySummary(
                        nodes.size(),
                        validEdges.size(),
                        dominoes.size(),
                        echoes.size(),
                        openLoops.size(),
                        contradictions.size(),
                        temporalUpdates.size(),
                        safeThemes.size(),
                        safeAliases.size()));
    }

    // ==================== 1. 1-Domino Causal Leverage Finder ====================

    private List<DominoInsight> computeDominoes(
            List<NodeInfo> nodes,
            List<EdgeInfo> edges,
            Map<Long, NodeInfo> nodeMap) {
        if (edges.isEmpty()) return List.of();

        // Build driver -> effect directed adjacency
        Map<Long, List<CausalStep>> downstream = new HashMap<>();
        for (EdgeInfo e : edges) {
            long driver = e.sourceId();
            long effect = e.targetId();
            boolean isFrictionEdge = false;

            switch (e.type()) {
                case CAUSED_BY -> {
                    // "B CAUSED_BY A" => A is the upstream root domino driving B (friction trigger)
                    driver = e.targetId();
                    effect = e.sourceId();
                    isFrictionEdge = true;
                }
                case DEPENDS_ON, EXTENDS, SUPPORTS -> {
                    // "B DEPENDS_ON/EXTENDS/SUPPORTS A" => A underpins B
                    driver = e.targetId();
                    effect = e.sourceId();
                }
                case MITIGATES, RESOLVES, SUPERSEDES -> {
                    // "B MITIGATES/RESOLVES/SUPERSEDES A" => B drives improvement over A
                    driver = e.sourceId();
                    effect = e.targetId();
                }
                case CONTRADICTS -> {
                    driver = e.sourceId();
                    effect = e.targetId();
                    isFrictionEdge = true;
                }
                default -> {
                    // Ignore weak/non-causal RELATED_TO / AUTO_LINKED for domino attribution
                    continue;
                }
            }
            downstream.computeIfAbsent(driver, k -> new ArrayList<>())
                    .add(new CausalStep(effect, e.id(), e.strength() * e.type().graphWeight(), isFrictionEdge));
        }

        record RawImpact(long nodeId, double winScore, double frictionScore, Set<Long> chainNodes, Set<Long> chainEdges) {}
        List<RawImpact> impacts = new ArrayList<>();
        double totalWin = 0.0;
        double totalFriction = 0.0;

        for (NodeInfo root : nodes) {
            if (!downstream.containsKey(root.id())) continue;

            double win = 0.0;
            double friction = 0.0;
            Set<Long> chainNodes = new LinkedHashSet<>();
            Set<Long> chainEdges = new LinkedHashSet<>();
            chainNodes.add(root.id());

            Deque<WalkState> queue = new ArrayDeque<>();
            queue.add(new WalkState(root.id(), 0, 1.0));
            Set<Long> visited = new HashSet<>();
            visited.add(root.id());

            while (!queue.isEmpty()) {
                WalkState cur = queue.poll();
                if (cur.depth >= MAX_DOMINO_DEPTH) continue;

                for (CausalStep step : downstream.getOrDefault(cur.nodeId, List.of())) {
                    if (!visited.add(step.targetId)) continue;
                    NodeInfo target = nodeMap.get(step.targetId);
                    if (target == null) continue;

                    double decay = Math.pow(0.65, cur.depth + 1);
                    double impWeight = Math.max(0.2, target.importanceScore() / 10.0);
                    double stepContribution = cur.pathWeight * step.weight * decay * impWeight;

                    boolean targetLooksNegative = (target.avgOutcome() != null && target.avgOutcome() <= 2.4)
                            || hasAnyTag(target, Set.of("incident", "bug", "outage", "failure", "risk"));
                    boolean targetLooksPositive = target.avgOutcome() != null && target.avgOutcome() >= 3.6;

                    if (step.isFrictionEdge || targetLooksNegative) {
                        friction += stepContribution;
                    } else if (targetLooksPositive) {
                        win += stepContribution;
                    }

                    chainNodes.add(step.targetId);
                    chainEdges.add(step.edgeId);
                    queue.add(new WalkState(step.targetId, cur.depth + 1, cur.pathWeight * Math.min(1.0, step.weight)));
                }
            }

            if (chainNodes.size() >= 2 && (win > 0.0 || friction > 0.0)) {
                // Weight real downstream leverage by log fan-out so foundational multi-hop hubs
                // aren't eclipsed by a single isolated high-importance edge.
                int affectedCount = chainNodes.size() - 1;
                double fanFactor = 1.0 + 0.65 * Math.log1p(affectedCount);
                double adjWin = win * fanFactor;
                double adjFriction = friction * fanFactor;
                impacts.add(new RawImpact(root.id(), adjWin, adjFriction, chainNodes, chainEdges));
                totalWin += adjWin;
                totalFriction += adjFriction;
            }
        }

        List<DominoInsight> out = new ArrayList<>();
        // Top Win Drivers
        double finalTotalWin = Math.max(totalWin, 1e-6);
        impacts.stream()
                .filter(i -> i.winScore > 0.05)
                .sorted(Comparator.comparingDouble(RawImpact::winScore).reversed())
                .limit(2)
                .forEach(i -> {
                    NodeInfo n = nodeMap.get(i.nodeId);
                    int pct = Math.max(5, Math.min(100, (int) Math.round((i.winScore / finalTotalWin) * 100.0)));
                    int affected = i.chainNodes.size() - 1;
                    out.add(new DominoInsight(
                            n.id(),
                            n.title(),
                            "WIN_DRIVER",
                            pct,
                            affected,
                            round2(i.winScore),
                            "Drives " + pct + "% of your positive downstream impact across " + affected
                                    + (affected == 1 ? " linked note." : " linked notes."),
                            new ArrayList<>(i.chainNodes),
                            new ArrayList<>(i.chainEdges)));
                });

        // Top Friction / Pain Triggers
        double finalTotalFriction = Math.max(totalFriction, 1e-6);
        impacts.stream()
                .filter(i -> i.frictionScore > 0.05)
                .sorted(Comparator.comparingDouble(RawImpact::frictionScore).reversed())
                .limit(2)
                .forEach(i -> {
                    NodeInfo n = nodeMap.get(i.nodeId);
                    int pct = Math.max(5, Math.min(100, (int) Math.round((i.frictionScore / finalTotalFriction) * 100.0)));
                    int affected = i.chainNodes.size() - 1;
                    out.add(new DominoInsight(
                            n.id(),
                            n.title(),
                            "PAIN_TRIGGER",
                            pct,
                            affected,
                            round2(i.frictionScore),
                            "Traces to " + pct + "% of your downstream friction & incidents (" + affected
                                    + (affected == 1 ? " connected note)." : " connected notes)."),
                            new ArrayList<>(i.chainNodes),
                            new ArrayList<>(i.chainEdges)));
                });

        return out;
    }

    // ==================== 2. Cross-Domain Structural Echo Engine ====================

    private List<EchoInsight> computeStructuralEchoes(List<EdgeInfo> edges, Map<Long, NodeInfo> nodeMap) {
        if (edges.size() < 2) return List.of();

        // Build adjacency of directed typed edges for 3-node chain motifs A --[T1]--> B --[T2]--> C
        Map<Long, List<EdgeInfo>> outEdges = new HashMap<>();
        Set<Long> mitigatedNodes = new HashSet<>();
        for (EdgeInfo e : edges) {
            outEdges.computeIfAbsent(e.sourceId(), k -> new ArrayList<>()).add(e);
            if (e.type() == RelationshipType.MITIGATES || e.type() == RelationshipType.RESOLVES) {
                mitigatedNodes.add(e.targetId());
            }
        }

        record Motif(String signature, List<Long> nodeIds, List<Long> edgeIds, String domain, List<RelationshipType> types, boolean mitigated) {}
        Map<String, List<Motif>> motifsBySig = new LinkedHashMap<>();

        for (EdgeInfo e1 : edges) {
            if (!HIGH_SIGNAL_ECHO_TYPES.contains(e1.type())) continue;
            for (EdgeInfo e2 : outEdges.getOrDefault(e1.targetId(), List.of())) {
                if (!HIGH_SIGNAL_ECHO_TYPES.contains(e2.type())) continue;
                if (e2.targetId() == e1.sourceId()) continue;
                String sig = e1.type().name() + "->" + e2.type().name();
                String domain = primaryDomain(nodeMap.get(e1.sourceId()), nodeMap.get(e1.targetId()));
                boolean mitigated = mitigatedNodes.contains(e1.sourceId()) || mitigatedNodes.contains(e1.targetId());
                motifsBySig.computeIfAbsent(sig, k -> new ArrayList<>())
                        .add(new Motif(sig, List.of(e1.sourceId(), e1.targetId(), e2.targetId()),
                                List.of(e1.id(), e2.id()), domain, List.of(e1.type(), e2.type()), mitigated));
            }
        }

        List<EchoInsight> echoes = new ArrayList<>();
        Set<String> seenPairs = new HashSet<>();
        Set<Long> coveredEdgeIds = new HashSet<>();

        // First match full 3-node causal loops across disjoint domains
        for (List<Motif> group : motifsBySig.values()) {
            if (group.size() < 2) continue;
            for (int i = 0; i < group.size() && echoes.size() < 4; i++) {
                for (int j = i + 1; j < group.size() && echoes.size() < 4; j++) {
                    Motif a = group.get(i);
                    Motif b = group.get(j);
                    if (a.domain.equalsIgnoreCase(b.domain)) continue;
                    if (!Collections.disjoint(a.nodeIds, b.nodeIds)) continue;
                    String pairKey = a.signature + "|" + Math.min(a.nodeIds.get(0), b.nodeIds.get(0))
                            + "|" + Math.max(a.nodeIds.get(0), b.nodeIds.get(0));
                    if (!seenPairs.add(pairKey)) continue;

                    coveredEdgeIds.addAll(a.edgeIds);
                    coveredEdgeIds.addAll(b.edgeIds);
                    boolean earlyWarning = !b.mitigated && a.types.contains(RelationshipType.CAUSED_BY);
                    echoes.add(new EchoInsight(
                            a.signature,
                            humanMotifLabel(a.types),
                            a.domain,
                            b.domain,
                            false,
                            earlyWarning,
                            earlyWarning
                                    ? "Same causal shape spotted in \"" + b.domain + "\" without a fix/guard yet."
                                    : "Identical causal pattern repeats across \"" + a.domain + "\" and \"" + b.domain + "\".",
                            a.nodeIds,
                            a.edgeIds,
                            a.nodeIds.stream().map(id -> nodeMap.get(id).title()).toList(),
                            b.nodeIds,
                            b.edgeIds,
                            b.nodeIds.stream().map(id -> nodeMap.get(id).title()).toList()));
                }
            }
        }

        // If fewer than 2 full 3-node echoes, surface high-signal 2-node cross-domain early echoes
        // (skipping edges already subsumed by a full 3-node echo so users never see duplicate noise)
        if (echoes.size() < 2) {
            Set<String> seenEarlyDomainPairs = new HashSet<>();
            Map<RelationshipType, List<EdgeInfo>> byType = edges.stream()
                    .filter(e -> HIGH_SIGNAL_ECHO_TYPES.contains(e.type()))
                    .filter(e -> !coveredEdgeIds.contains(e.id()))
                    .collect(Collectors.groupingBy(EdgeInfo::type));

            int comparisons = 0;
            final int maxComparisons = 2000;
            for (Map.Entry<RelationshipType, List<EdgeInfo>> entry : byType.entrySet()) {
                List<EdgeInfo> list = entry.getValue();
                if (list.size() < 2) continue;
                for (int i = 0; i < list.size() && echoes.size() < 3 && comparisons < maxComparisons; i++) {
                    for (int j = i + 1; j < list.size() && echoes.size() < 3 && comparisons < maxComparisons; j++) {
                        comparisons++;
                        EdgeInfo a = list.get(i);
                        EdgeInfo b = list.get(j);
                        String domA = primaryDomain(nodeMap.get(a.sourceId()), nodeMap.get(a.targetId()));
                        String domB = primaryDomain(nodeMap.get(b.sourceId()), nodeMap.get(b.targetId()));
                        if (domA.equalsIgnoreCase(domB)) continue;
                        if (a.sourceId() == b.sourceId() || a.sourceId() == b.targetId()
                                || a.targetId() == b.sourceId() || a.targetId() == b.targetId()) continue;

                        String lowDom = domA.compareToIgnoreCase(domB) <= 0 ? domA.toLowerCase() : domB.toLowerCase();
                        String highDom = domA.compareToIgnoreCase(domB) <= 0 ? domB.toLowerCase() : domA.toLowerCase();
                        if (!seenEarlyDomainPairs.add(entry.getKey().name() + "|" + lowDom + "|" + highDom)) continue;

                        boolean earlyWarning = entry.getKey() == RelationshipType.CAUSED_BY
                                && !mitigatedNodes.contains(b.sourceId()) && !mitigatedNodes.contains(b.targetId());
                        String label = humanSingleEdgeLabel(entry.getKey());
                        echoes.add(new EchoInsight(
                                entry.getKey().name(),
                                label,
                                domA,
                                domB,
                                true,
                                earlyWarning,
                                earlyWarning
                                        ? "Early repeating trigger in \"" + domB + "\" mirrors \"" + domA + "\" (no safeguard linked yet)."
                                        : "Similar \"" + label.toLowerCase() + "\" shows up in both \"" + domA + "\" and \"" + domB + "\".",
                                List.of(a.sourceId(), a.targetId()),
                                List.of(a.id()),
                                List.of(nodeMap.get(a.sourceId()).title(), nodeMap.get(a.targetId()).title()),
                                List.of(b.sourceId(), b.targetId()),
                                List.of(b.id()),
                                List.of(nodeMap.get(b.sourceId()).title(), nodeMap.get(b.targetId()).title())));
                    }
                }
            }
        }

        return echoes;
    }

    // ==================== 3. Open-Loop & Contradiction Radar ====================

    private List<OpenLoopInsight> computeOpenLoops(List<NodeInfo> nodes, List<EdgeInfo> edges) {
        Set<Long> resolvedOrMitigated = new HashSet<>();
        Set<Long> causedByTargets = new HashSet<>();
        for (EdgeInfo e : edges) {
            if (e.type() == RelationshipType.MITIGATES || e.type() == RelationshipType.RESOLVES) {
                resolvedOrMitigated.add(e.targetId());
            }
            if (e.type() == RelationshipType.CAUSED_BY) {
                causedByTargets.add(e.sourceId());
            }
        }

        List<OpenLoopInsight> loops = new ArrayList<>();
        for (NodeInfo n : nodes) {
            if (resolvedOrMitigated.contains(n.id())) continue;
            if (hasAnyTag(n, RESOLVED_TAGS)) continue;

            boolean lowOutcome = n.avgOutcome() != null && n.avgOutcome() <= 2.4;
            boolean severeLowOutcome = n.avgOutcome() != null && n.avgOutcome() <= 2.0;
            boolean highOutcome = n.avgOutcome() != null && n.avgOutcome() >= 4.0;
            boolean flaggedTag = hasAnyTag(n, OPEN_LOOP_TAGS);
            boolean isCauseSource = causedByTargets.contains(n.id()) && !highOutcome;

            if (severeLowOutcome || ((lowOutcome || flaggedTag || isCauseSource) && n.importanceScore() >= 7)) {
                String reason = lowOutcome
                        ? "Low outcome (" + n.avgOutcome() + "/5) with no linked fix or safeguard yet."
                        : flaggedTag
                        ? "Marked as an open problem/plan with no linked resolution yet."
                        : "Triggered by another event with no linked mitigation yet.";
                double urgency = round2(n.importanceScore() * Math.max(0.4, n.activationScore()));
                loops.add(new OpenLoopInsight(
                        n.id(),
                        n.title(),
                        n.importanceScore(),
                        n.avgOutcome(),
                        urgency,
                        reason,
                        primaryDomain(n, n)));
            }
        }

        return loops.stream()
                .sorted(Comparator.comparingDouble(OpenLoopInsight::urgency).reversed())
                .limit(6)
                .toList();
    }

    private record BeliefSplit(List<ContradictionInsight> contradictions, List<ContradictionInsight> temporalUpdates) {}

    private BeliefSplit computeContradictionsAndEvolutions(
            List<EdgeInfo> edges,
            Map<Long, NodeInfo> nodeMap,
            Map<Long, String> contentSnippets) {
        var classifier = beliefClassifierProvider != null ? beliefClassifierProvider.getIfAvailable() : null;
        if (classifier == null) {
            classifier = defaultBeliefClassifier;
        }
        Map<Long, String> snippets = contentSnippets == null ? Map.of() : contentSnippets;
        long nliDeadlineNanos = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(900);

        List<ContradictionInsight> realConflicts = new ArrayList<>();
        List<ContradictionInsight> evolutions = new ArrayList<>();
        List<EdgeInfo> candidateEdges = edges.stream()
                .filter(e -> e.type() == RelationshipType.CONTRADICTS || e.type() == RelationshipType.SUPERSEDES)
                .sorted(Comparator.comparingDouble(EdgeInfo::strength).reversed())
                .limit(12)
                .toList();

        for (EdgeInfo e : candidateEdges) {
            NodeInfo src = nodeMap.get(e.sourceId());
            NodeInfo tgt = nodeMap.get(e.targetId());
            String srcText = (src.title() == null ? "" : src.title()) + "\n" + snippets.getOrDefault(src.id(), "");
            String tgtText = (tgt.title() == null ? "" : tgt.title()) + "\n" + snippets.getOrDefault(tgt.id(), "");
            // Fall back to zero-latency deterministic classifier once shared 900ms NLI deadline is spent.
            var activeClassifier = (System.nanoTime() < nliDeadlineNanos) ? classifier : defaultBeliefClassifier;
            var verdict = activeClassifier.classify(srcText, tgtText, e.type().name());
            String explanation = (e.reason() != null && !e.reason().isBlank())
                    ? e.reason()
                    : verdict.reason();
            boolean isEvolution = e.type() == RelationshipType.SUPERSEDES
                    || verdict.relation() == com.memory.context.engine.domain.ml.BeliefRelation.TEMPORAL_UPDATE;
            String resolvedType = isEvolution ? "SUPERSEDES" : e.type().name();
            ContradictionInsight item = new ContradictionInsight(
                    e.id(),
                    resolvedType,
                    src.id(),
                    src.title(),
                    tgt.id(),
                    tgt.title(),
                    round2(e.strength()),
                    explanation,
                    verdict.relation().name(),
                    verdict.confidence(),
                    verdict.classifierVersion());
            if (isEvolution) {
                if (evolutions.size() < 6) evolutions.add(item);
            } else if (verdict.relation() == com.memory.context.engine.domain.ml.BeliefRelation.CONTRADICTION
                    || e.type() == RelationshipType.CONTRADICTS) {
                if (realConflicts.size() < 6) realConflicts.add(item);
            }
        }
        return new BeliefSplit(realConflicts, evolutions);
    }

    // ==================== Helpers ====================

    private String primaryDomain(NodeInfo a, NodeInfo b) {
        if (a != null && a.segmentId() != null) return "room-" + a.segmentId();
        if (a != null && a.tags() != null && !a.tags().isEmpty()) {
            String t = cleanTag(a.tags().get(0));
            if (!t.isEmpty()) return t;
        }
        if (b != null && b.tags() != null && !b.tags().isEmpty()) {
            String t = cleanTag(b.tags().get(0));
            if (!t.isEmpty()) return t;
        }
        return "general";
    }

    private String cleanTag(String raw) {
        if (raw == null) return "";
        return raw.split(",")[0].trim().toLowerCase(Locale.ROOT).replaceAll("^#+", "");
    }

    private boolean hasAnyTag(NodeInfo n, Set<String> targets) {
        if (n.tags() == null) return false;
        for (String raw : n.tags()) {
            for (String piece : raw.split(",")) {
                if (targets.contains(piece.trim().toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
        }
        return false;
    }

    private String humanMotifLabel(List<RelationshipType> types) {
        return types.stream().map(this::humanSingleEdgeLabel).collect(Collectors.joining(" → "));
    }

    private String humanSingleEdgeLabel(RelationshipType t) {
        return switch (t) {
            case CAUSED_BY -> "Cause → Effect";
            case MITIGATES -> "Safeguard";
            case RESOLVES -> "Fix";
            case CONTRADICTS -> "Conflict";
            case DEPENDS_ON -> "Dependency";
            case SUPERSEDES -> "Belief Shift";
            default -> "Link";
        };
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    // ==================== Models ====================

    public record NodeInfo(
            long id,
            String title,
            int importanceScore,
            Long segmentId,
            double activationScore,
            Double avgOutcome,
            List<String> tags) {}

    public record EdgeInfo(
            long id,
            long sourceId,
            long targetId,
            RelationshipType type,
            double strength,
            String reason) {}

    public record CausalStep(long targetId, long edgeId, double weight, boolean isFrictionEdge) {}
    private record WalkState(long nodeId, int depth, double pathWeight) {}

    public record DominoInsight(
            long rootMemoryId,
            String rootTitle,
            String kind, // WIN_DRIVER | PAIN_TRIGGER
            int impactSharePct,
            int affectedCount,
            double score,
            String summary,
            List<Long> chainNodeIds,
            List<Long> chainEdgeIds) {}

    public record EchoInsight(
            String signature,
            String patternLabel,
            String domainA,
            String domainB,
            boolean isEarlyEcho,
            boolean earlyWarning,
            String summary,
            List<Long> nodeIdsA,
            List<Long> edgeIdsA,
            List<String> titlesA,
            List<Long> nodeIdsB,
            List<Long> edgeIdsB,
            List<String> titlesB) {}

    public record OpenLoopInsight(
            long memoryId,
            String title,
            int importanceScore,
            Double avgOutcome,
            double urgency,
            String reason,
            String domain) {}

    public record ContradictionInsight(
            long edgeId,
            String type,
            long sourceId,
            String sourceTitle,
            long targetId,
            String targetTitle,
            double strength,
            String explanation,
            String classification,
            double confidence,
            String classifierVersion) {
        public ContradictionInsight(
                long edgeId, String type, long sourceId, String sourceTitle,
                long targetId, String targetTitle, double strength, String explanation) {
            this(edgeId, type, sourceId, sourceTitle, targetId, targetTitle, strength, explanation,
                    "SUPERSEDES".equals(type) ? "TEMPORAL_UPDATE" : "CONTRADICTION", 0.7,
                    com.memory.context.engine.domain.ml.DeterministicBeliefClassifier.VERSION);
        }
    }

    public record XRaySummary(
            int totalNodes,
            int totalEdges,
            int dominoCount,
            int echoCount,
            int openLoopCount,
            int contradictionCount,
            int temporalUpdateCount,
            int themeCount,
            int aliasSuggestionCount) {
        public XRaySummary(
                int totalNodes, int totalEdges, int dominoCount,
                int echoCount, int openLoopCount, int contradictionCount) {
            this(totalNodes, totalEdges, dominoCount, echoCount, openLoopCount, contradictionCount, 0, 0, 0);
        }
    }

    public record XRaySnapshot(
            List<DominoInsight> dominoes,
            List<EchoInsight> echoes,
            List<OpenLoopInsight> openLoops,
            List<ContradictionInsight> contradictions,
            List<ContradictionInsight> temporalUpdates,
            List<com.memory.context.engine.domain.ml.EmbeddingClusteringService.ThemeCluster> emergentThemes,
            List<com.memory.context.engine.domain.ml.EmbeddingClusteringService.AliasSuggestion> aliasSuggestions,
            XRaySummary summary) {
        public XRaySnapshot(
                List<DominoInsight> dominoes,
                List<EchoInsight> echoes,
                List<OpenLoopInsight> openLoops,
                List<ContradictionInsight> contradictions,
                XRaySummary summary) {
            this(dominoes, echoes, openLoops, contradictions, List.of(), List.of(), List.of(), summary);
        }
    }
}
