package com.memory.context.engine.domain.cognition;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;

/**
 * Proactive Weekly "Brain Reflection" Digest.
 * Transforms the second brain from pull-only into a living mind that surfaces:
 * - Newly captured high-surprise breakthroughs
 * - Repeating blind spots / causal echoes
 * - Unresolved open loops & contradictions
 * - One grounded reflection question to ponder
 *
 * Cached in L1 Caffeine for 30 minutes (evicted naturally, zero LLM cost, sub-5ms warm reads).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BrainDigestService {

    private final JdbcTemplate jdbcTemplate;
    private final BrainXRayService brainXRayService;
    private final com.memory.context.engine.domain.brain.crypto.FieldEncryptionService fieldCrypto;

    private final Cache<String, BrainDigest> digestCache = Caffeine.newBuilder()
            .maximumSize(1000)
            .expireAfterWrite(Duration.ofMinutes(30))
            .build();

    public record HighlightNote(long id, String title, double surpriseScore, int importanceScore) {}

    public record BrainDigest(
            int notesLast7Days,
            int totalActiveNotes,
            int totalGraphEdges,
            String headline,
            String watchOut,
            String reflectionQuestion,
            List<HighlightNote> breakthroughs,
            int openLoopCount,
            int contradictionCount,
            int echoCount) {}

    public BrainDigest getDigest(String userId) {
        BrainDigest cached = digestCache.getIfPresent(userId);
        if (cached != null) return cached;

        Integer totalActive = jdbcTemplate.queryForObject(
                "SELECT COUNT(*)::int FROM memories WHERE user_id = ? AND archived = false",
                Integer.class, userId);
        Integer recent7d = jdbcTemplate.queryForObject(
                """
                        SELECT COUNT(*)::int FROM memories
                        WHERE user_id = ? AND archived = false
                          AND created_at >= NOW() - INTERVAL '7 days'
                        """,
                Integer.class, userId);
        List<HighlightNote> breakthroughs = jdbcTemplate.query(
                """
                        SELECT id, title, COALESCE(surprise_score, 0.5)::float8 AS surprise, importance_score
                        FROM memories
                        WHERE user_id = ? AND archived = false
                        ORDER BY created_at DESC, COALESCE(surprise_score, 0.5) DESC, importance_score DESC
                        LIMIT 3
                        """,
                (rs, rowNum) -> new HighlightNote(
                        rs.getLong("id"),
                        fieldCrypto.decrypt(userId, com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_TITLE, rs.getString("title")),
                        Math.round(rs.getDouble("surprise") * 100.0) / 100.0,
                        rs.getInt("importance_score")),
                userId);

        BrainXRayService.XRaySnapshot xray = brainXRayService.analyzeForUser(userId);
        int activeCount = totalActive == null ? 0 : totalActive;
        int weekCount = recent7d == null ? 0 : recent7d;
        int edgeCount = xray.summary().totalEdges();
        int openLoops = xray.openLoops().size();
        int contradictions = xray.contradictions().size();
        int echoes = xray.echoes().size();

        String headline = buildHeadline(activeCount, weekCount, edgeCount, xray);
        String watchOut = buildWatchOut(xray);
        String reflectionQ = buildReflectionQuestion(activeCount, xray);

        BrainDigest digest = new BrainDigest(
                weekCount,
                activeCount,
                edgeCount,
                headline,
                watchOut,
                reflectionQ,
                breakthroughs,
                openLoops,
                contradictions,
                echoes);
        digestCache.put(userId, digest);
        return digest;
    }

    public void evict(String userId) {
        if (userId != null) digestCache.invalidate(userId);
    }

    private String buildHeadline(int total, int weekCount, int edges, BrainXRayService.XRaySnapshot xray) {
        if (total == 0) {
            return "Save your first few notes to activate weekly brain reflections.";
        }
        if (!xray.dominoes().isEmpty()) {
            var top = xray.dominoes().get(0);
            return weekCount + " notes added this week · \"" + top.rootTitle() + "\" drives "
                    + top.impactSharePct() + "% of your key momentum across " + edges + " graph links.";
        }
        return weekCount + " notes captured this week across " + total + " total memories and " + edges + " links.";
    }

    private String buildWatchOut(BrainXRayService.XRaySnapshot xray) {
        if (!xray.contradictions().isEmpty()) {
            var c = xray.contradictions().get(0);
            return "Tension to resolve: \"" + c.sourceTitle() + "\" conflicts with \"" + c.targetTitle() + "\".";
        }
        if (!xray.echoes().isEmpty()) {
            var e = xray.echoes().get(0);
            return "Repeating pattern detected (" + e.patternLabel() + ") across " + e.domainA() + " and " + e.domainB() + ".";
        }
        if (!xray.openLoops().isEmpty()) {
            var o = xray.openLoops().get(0);
            return "Unresolved loop: \"" + o.title() + "\" — " + o.reason();
        }
        return "No active blind spots or contradictions flagged right now.";
    }

    private String buildReflectionQuestion(int total, BrainXRayService.XRaySnapshot xray) {
        if (total == 0) {
            return "What is one decision you made recently that you want your future self to learn from?";
        }
        if (!xray.contradictions().isEmpty()) {
            var c = xray.contradictions().get(0);
            return "Between \"" + c.sourceTitle() + "\" and \"" + c.targetTitle() + "\", which belief actually held up under pressure?";
        }
        if (!xray.echoes().isEmpty()) {
            return "Am I making the same mistake in two different areas?";
        }
        if (!xray.openLoops().isEmpty()) {
            return "What is the smallest test that would close \"" + xray.openLoops().get(0).title() + "\" this week?";
        }
        return "How has my thinking changed from my earliest notes to my latest ones?";
    }
}
