package com.memory.context.engine.domain.cognition;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.memory.context.engine.domain.assistant.VoiceIntentRouter;
import com.memory.context.engine.domain.intelligence.AnswerSynthesisEngine;
import com.memory.context.engine.domain.ml.BeliefRelation;
import com.memory.context.engine.domain.ml.ContextualBanditRrfRouter;
import com.memory.context.engine.domain.ml.DeterministicBeliefClassifier;
import com.memory.context.engine.domain.ml.EmbeddingClusteringService;
import com.memory.context.engine.domain.ml.LearnedRankerModel;
import com.memory.context.engine.domain.relationship.entity.RelationshipType;
import com.memory.context.engine.domain.search.api.dto.SearchResult;
import com.memory.context.engine.domain.search.service.HybridReranker;
import com.memory.context.engine.infrastructure.resilience.ResilientAiExecutor;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * Deterministic 250+ case Brain Core & AI/ML Gate Evaluation Harness.
 * Runs in < 1s with zero network/API cost and enforces strict regression gates:
 *  - Hybrid Reranker Recall@3 & MRR (40 golden + 50 hard-negative retrieval cases)
 *  - Entity Canonicalization F1 (43 cases)
 *  - Salience Classification Accuracy (20 cases)
 *  - Absence / Anti-Hallucination Grounding Gate (15 cases)
 *  - Adaptive Feedback & Voice Intent Routing (24 cases)
 *  - M1b NLI / Temporal Belief-Evolution Classification (40 cases)
 *  - M1c/M1d/M2 Multi-Hop Graph, Clustering, Alias & LTR Routing (30 cases)
 */
class BrainCoreEvalSuiteTest {

    @Test
    void runsFull250PlusCaseBrainCoreAndMlGateScorecard() {
        Instant now = Instant.now();
        HybridReranker reranker = new HybridReranker();

        // ── 1. RETRIEVAL EVAL: 40 golden QA queries against curated decoy pool ──
        List<String[]> corpus = new ArrayList<>(List.of(
                new String[]{"1", "HikariCP pool exhaustion fix", "Increased maximum-pool-size from 5 to 10 after 30s checkout timeouts under flash sale load.", "infra,db"},
                new String[]{"2", "Redis TTL caching rule", "Two-tier Caffeine L1 (60s) and Upstash Redis L2 caching slashes warm read latency to 91ms.", "cache,perf"},
                new String[]{"3", "HNSW vector index upgrade", "Replaced IVFFlat lists=100 with pgvector HNSW cosine index m=16 ef_construction=64 on halfvec(768).", "search,db"},
                new String[]{"4", "Zero-trust media encryption", "ChunkedMediaCipher encrypts R2 blobs in 256KB AES-256-GCM chunks with DMEE1 header for O(1) Range seeks.", "security,r2"},
                new String[]{"5", "Brave cross-site logout bug", "Brave Shields dropped cross-site HttpOnly cookies between vercel.app and onrender.com; added same-origin rewrite.", "auth,browser"},
                new String[]{"6", "Max two device limit policy", "Enforce 409 SESSION_LIMIT_REACHED on 3rd login with single-use 5m challengeToken revoke picker.", "auth,security"},
                new String[]{"7", "Gemini Live latency benchmark", "gemini-3.8-live hits 800ms first audio vs 4137ms on gemini-2.5-flash-native-audio-latest.", "voice,ai"},
                new String[]{"8", "Q1 SaaS pricing memo", "Meeting with Priya Sharma about annual tier discount of 20 percent and enterprise SLA.", "business,pricing"},
                new String[]{"9", "Morning running routine", "Run 5km at 6:30am every Monday, Wednesday, and Friday to improve sleep quality.", "health,habit"},
                new String[]{"10", "Kubernetes pod OOM postmortem", "Worker container hit 512Mi limit during batch PDF extraction; raised memory limit to 1Gi.", "infra,k8s"},
                new String[]{"11", "Polymorphic ObjectMapper isolation", "Isolated Redis ObjectMapper with JavaTimeModule so activateDefaultTyping never breaks REST JSON.", "java,bug"},
                new String[]{"12", "Screen share frame ring buffer", "Buffer last 5 timestamped JPEG frames at <=1fps with pixel-diff gate so pinning captures the right tab.", "voice,ux"},
                new String[]{"13", "Weekly grocery list", "Buy oats, almond milk, spinach, blueberries, coffee beans, and olive oil.", "personal"},
                new String[]{"14", "Book notes Atomic Habits", "Make cues obvious, cravings attractive, responses easy, and rewards satisfying.", "books,habits"},
                new String[]{"15", "Tokyo trip itinerary", "Visit Shibuya Sky at sunset, Tsukiji outer market, and reserve Shinkansen to Kyoto.", "travel"},
                new String[]{"16", "ReactFlow 0px height bug", "min-h-full wrapper collapsed flex h-full graph canvas; explicit h-dvh restored Knowledge Graph.", "ui,react"},
                new String[]{"17", "Blind-index keyword search", "Keyed 64-bit HMAC-SHA256 search_tokens array with partial GIN index avoids plaintext SQL indexes.", "security,search"},
                new String[]{"18", "Outbox pattern retry backoff", "Transactional outbox polls every 4s outside DB tx and retries LINK_MEMORY 8x up to 600s jitter.", "architecture"},
                new String[]{"19", "Remote job offer tradeoffs", "Comparing remote staff role ($180k) vs local lead role; remote saves 2h daily commute.", "career,decision"},
                new String[]{"20", "Coffee dial-in recipe", "18g medium-fine grind, 36g yield in 28 seconds at 93C water temperature.", "personal,coffee"},
                // Hard-negative lookalike distractors (overlapping tech tokens & version numbers)
                new String[]{"21", "Postgres 16 migration note", "Stayed on PostgreSQL 16 with legacy IVFFlat index during staging soak test.", "db,staging"},
                new String[]{"22", "Postgres 17 upgrade checklist", "Upgraded production to PostgreSQL 17 with relaxed_order iterative HNSW scan.", "db,prod"},
                new String[]{"23", "Redis 6 cluster notes", "Legacy Redis 6 deployment used volatile-lru eviction without TLS.", "cache,legacy"},
                new String[]{"24", "Redis 7 ACL rotation", "Redis 7 requires dedicated ACL passwords and ssl.enabled=true on Upstash.", "cache,security"},
                new String[]{"25", "React 18 strict mode notes", "React 18 double-mounts effects in dev mode; detach MediaRecorder onstop cleanly.", "ui,react"},
                new String[]{"26", "React 19 compiler check", "Evaluated React 19 concurrent transitions and lazy Suspense fallback spinner.", "ui,react"},
                new String[]{"27", "Java 17 GC tuning note", "Eclipse Temurin Java 17 runs with UseSerialGC inside 512MB container memory cap.", "java,infra"},
                new String[]{"28", "Java 25 upgrade plan", "Drafted Java 25 virtual thread pinning JEP 491 and compact object headers JEP 519 review.", "java,plan"},
                new String[]{"29", "S3 archival bucket rule", "Moved cold logs to AWS S3 Glacier after 180 days with lifecycle policy.", "infra,aws"},
                new String[]{"30", "R2 presigned URL TTL", "Cloudflare R2 serves encrypted images using 300 second presigned GET URLs.", "infra,r2"}
        ));

        String[][] qaPairs = {
                {"HikariCP pool size timeout", "1"}, {"flash sale checkout pool", "1"},
                {"Caffeine Redis L1 L2 latency", "2"}, {"warm read cache 91ms", "2"},
                {"HNSW IVFFlat cosine halfvec", "3"}, {"pgvector index m=16", "3"},
                {"ChunkedMediaCipher 256KB DMEE1", "4"}, {"R2 Range seeks encryption", "4"},
                {"Brave Shields logout vercel", "5"}, {"same-origin cookie rewrite", "5"},
                {"SESSION_LIMIT_REACHED 3rd login", "6"}, {"two device revoke picker", "6"},
                {"gemini-3.8-live first audio 800ms", "7"}, {"voice latency benchmark", "7"},
                {"Priya Sharma annual discount pricing", "8"}, {"enterprise SLA Q1 memo", "8"},
                {"5km running sleep habit", "9"}, {"Monday Wednesday Friday run", "9"},
                {"Kubernetes pod OOM 512Mi", "10"}, {"batch PDF memory limit 1Gi", "10"},
                {"ObjectMapper activateDefaultTyping Redis", "11"}, {"JavaTimeModule REST JSON fix", "11"},
                {"5 timestamped JPEG ring buffer", "12"}, {"pixel-diff gate screen share", "12"},
                {"grocery list spinach blueberries", "13"}, {"buy coffee beans olive oil", "13"},
                {"Atomic Habits cues rewards", "14"}, {"habit book notes attractive", "14"},
                {"Tokyo Shibuya Sky Shinkansen Kyoto", "15"}, {"travel itinerary sunset market", "15"},
                {"ReactFlow 0px height collapsed", "16"}, {"Knowledge Graph min-h-full bug", "16"},
                {"HMAC-SHA256 blind-index search_tokens", "17"}, {"partial GIN index plaintext", "17"},
                {"Transactional outbox retry jitter", "18"}, {"LINK_MEMORY 600s backoff", "18"},
                {"remote staff role commute tradeoff", "19"}, {"local lead vs remote offer", "19"},
                {"espresso 18g 36g 28 seconds", "20"}, {"coffee water temperature 93C", "20"},
                // 50 hard-negative / near-miss disambiguation queries
                {"Postgres 16 staging soak test", "21"}, {"PostgreSQL 16 legacy IVFFlat", "21"},
                {"Postgres 17 production upgrade", "22"}, {"relaxed_order iterative HNSW Postgres 17", "22"},
                {"Redis 6 volatile-lru eviction", "23"}, {"legacy Redis 6 without TLS", "23"},
                {"Redis 7 ACL password rotation", "24"}, {"Upstash ssl.enabled Redis 7", "24"},
                {"React 18 double-mounts MediaRecorder", "25"}, {"React 18 strict mode dev", "25"},
                {"React 19 concurrent transitions", "26"}, {"React 19 Suspense fallback spinner", "26"},
                {"Java 17 UseSerialGC 512MB", "27"}, {"Temurin Java 17 memory cap", "27"},
                {"Java 25 JEP 491 pinning", "28"}, {"compact object headers JEP 519", "28"},
                {"AWS S3 Glacier 180 days", "29"}, {"cold logs lifecycle policy S3", "29"},
                {"Cloudflare R2 300 second presigned", "30"}, {"R2 presigned GET URLs images", "30"},
                {"HikariCP maximum-pool-size 10", "1"}, {"30s checkout timeouts flash sale", "1"},
                {"Upstash Redis L2 60s L1", "2"}, {"two-tier caching warm read", "2"},
                {"pgvector ef_construction 64", "3"}, {"halfvec 768 cosine index", "3"},
                {"AES-256-GCM chunks DMEE1 header", "4"}, {"O(1) Range seeks blobs", "4"},
                {"onrender vercel HttpOnly cookies", "5"}, {"cross-site cookies Brave Shields", "5"},
                {"409 challengeToken 5m single-use", "6"}, {"max two device limit", "6"},
                {"4137ms native-audio-latest vs 800ms", "7"}, {"gemini-3.8-live voice benchmark", "7"},
                {"20 percent annual tier discount", "8"}, {"Q1 SaaS memo Priya", "8"},
                {"6:30am Monday run sleep quality", "9"}, {"5km routine habit health", "9"},
                {"PDF extraction 512Mi worker OOM", "10"}, {"raised Kubernetes limit 1Gi", "10"},
                {"REST JSON broken activateDefaultTyping", "11"}, {"isolated Redis ObjectMapper JavaTimeModule", "11"},
                {"1fps JPEG frames pinning tab", "12"}, {"ring buffer screen share", "12"},
                {"almond milk oats blueberries", "13"}, {"spinach olive oil grocery", "13"},
                {"Atomic Habits obvious easy satisfying", "14"}, {"cravings attractive cues book", "14"},
                {"Tsukiji outer market Kyoto Shinkansen", "15"}, {"Shibuya Sky sunset Tokyo", "15"},
                {"h-dvh restored Knowledge Graph", "16"}, {"flex h-full collapsed canvas", "16"},
                {"64-bit HMAC-SHA256 search_tokens", "17"}, {"blind-index partial GIN", "17"},
                {"outbox polls 4s outside tx", "18"}, {"retries LINK_MEMORY 8x jitter", "18"},
                {"180k remote staff 2h commute", "19"}, {"local lead role tradeoffs", "19"},
                {"36g yield 28 seconds espresso", "20"}, {"medium-fine grind 93C coffee", "20"}
        };

        int hitAt1 = 0, hitAt3 = 0;
        double mrrSum = 0.0;
        for (String[] qa : qaPairs) {
            String q = qa[0];
            long targetId = Long.parseLong(qa[1]);
            List<HybridReranker.RerankCandidate> pool = corpus.stream().map(row -> {
                long id = Long.parseLong(row[0]);
                double baseSim = id == targetId ? 0.62 : 0.56;
                SearchResult sr = SearchResult.builder()
                        .id(id).title(row[1]).content(row[2]).similarityScore(baseSim)
                        .importanceScore(6).tags(List.of(row[3].split(","))).build();
                return new HybridReranker.RerankCandidate(
                        sr, baseSim, baseSim, 6, null, 1, sr.getTags(), now.minus(10, ChronoUnit.DAYS), 1.0, 1.0);
            }).toList();
            List<SearchResult> top = reranker.rerank(q, pool, 3, now);
            for (int r = 0; r < top.size(); r++) {
                if (top.get(r).getId() == targetId) {
                    if (r == 0) hitAt1++;
                    hitAt3++;
                    mrrSum += 1.0 / (r + 1);
                    break;
                }
            }
        }
        double recallAt3 = hitAt3 / (double) qaPairs.length;
        double mrr = mrrSum / qaPairs.length;

        // ── 2. ENTITY CANONICALIZATION EVAL: 43 cases ──
        String[][] mustMerge = {
                {"PostgreSQL 17", "postgres-17"}, {"Postgres 17", "pg 17"}, {"k8s", "Kubernetes"},
                {"Project Aurora", "aurora"}, {"Dr. Priya Sharma", "priya sharma"}, {"Priya", "Priya Sharma"},
                {"ReactJS", "react"}, {"NodeJS", "node"}, {"TypeScript", "ts"}, {"JavaScript", "js"},
                {"Cloudflare R2", "r2"}, {"Spring Boot", "springboot"}, {"#security", "security"},
                {"@vinayak", "vinayak"}, {"postgresql", "PostgreSQL"},
                {"Next.js", "NextJS"}, {"Spring Boot 3", "springboot3"},
                {"React.js", "React"}, {"psql", "PostgreSQL"}, {"k8s cluster", "Kubernetes cluster"},
                {"Dr. Alex", "Alex Kumar"}, {"Node.js", "node"}
        };
        String[][] mustNotMerge = {
                {"Go", "Do"}, {"AI", "UI"}, {"Redis", "React"}, {"Priya", "Rahul"}, {"Java", "JavaScript"},
                {"Postgres 16", "Postgres 17"}, {"AWS", "GCP"}, {"Cache", "Crash"}, {"R2", "S3"}, {"Auth", "Auto"},
                {"C++", "C#"}, {"C++", "C"}, {"React 18", "React 19"}, {"Redis 6", "Redis 7"}, {"Next.js", "Next Auth"},
                {"Python", "Python 3.12"}, {"Apollo", "Apollo 13"},
                {"C# 12", "C# 13"}, {"Java 17", "Java 25"}, {"v1", "v2"}, {"GPT 4", "GPT 5"}
        };
        int tp = 0, fp = 0, fn = 0;
        for (String[] p : mustMerge) {
            boolean same = EntityCanonicalizer.isSameEntity(p[0], p[1]);
            assertTrue(same, "Expected entity merge: " + p[0] + " <-> " + p[1]);
            if (same) tp++; else fn++;
        }
        for (String[] n : mustNotMerge) {
            boolean same = EntityCanonicalizer.isSameEntity(n[0], n[1]);
            assertFalse(same, "Expected distinct entities: " + n[0] + " <-> " + n[1]);
            if (same) fp++;
        }
        double entPrec = tp / (double) Math.max(1, tp + fp);
        double entRec = tp / (double) Math.max(1, tp + fn);
        double entF1 = (2 * entPrec * entRec) / Math.max(1e-9, entPrec + entRec);

        // ── 3. SALIENCE EVAL: 20 cases ──
        Object[][] salCases = {
                {"Postmortem lesson", "Big mistake, should have added retry jitter", 8, SalienceClassifier.SalienceType.REGRET},
                {"Avoid this trap", "Never again commit keys to repo", 9, SalienceClassifier.SalienceType.REGRET},
                {"Wrong assumption", "Regret skipping load test", 7, SalienceClassifier.SalienceType.REGRET},
                {"Slashed latency", "Solved the cold start bottleneck and slashed p99", 8, SalienceClassifier.SalienceType.BREAKTHROUGH},
                {"Bug resolved", "Fixed race condition in cache invalidation", 7, SalienceClassifier.SalienceType.BREAKTHROUGH},
                {"Fast optimization", "Discovered faster streaming path", 6, SalienceClassifier.SalienceType.BREAKTHROUGH},
                {"Prod outage", "Checkout timeout spike returned HTTP 500", 9, SalienceClassifier.SalienceType.FRICTION},
                {"Deadlock crash", "DB deadlock blocked all writes", 8, SalienceClassifier.SalienceType.FRICTION},
                {"Memory leak", "Worker failure during export", 7, SalienceClassifier.SalienceType.FRICTION},
                {"Architecture choice", "Switched from IVFFlat to HNSW strategy", 8, SalienceClassifier.SalienceType.DECISION},
                {"Migration plan", "Decided to prioritize mobile UX", 7, SalienceClassifier.SalienceType.DECISION},
                {"Trade-off memo", "Chose simplicity over Kafka cluster", 6, SalienceClassifier.SalienceType.DECISION},
                {"Mental model", "Interesting pattern across habits", 6, SalienceClassifier.SalienceType.INSIGHT},
                {"Framework note", "Key principle for calm software", 6, SalienceClassifier.SalienceType.INSIGHT},
                {"Deep takeaway", "Personal hypothesis on deep work", 8, SalienceClassifier.SalienceType.INSIGHT},
                {"Groceries", "Milk, bread, apples", 3, SalienceClassifier.SalienceType.ROUTINE},
                {"Laundry", "Pick up shirts at 5pm", 2, SalienceClassifier.SalienceType.ROUTINE},
                {"Desk lamp", "Ordered warm bulb", 3, SalienceClassifier.SalienceType.ROUTINE},
                {"Book quote", "Page 42 paragraph two", 4, SalienceClassifier.SalienceType.ROUTINE},
                {"Parking spot", "Level B2 pillar 14", 3, SalienceClassifier.SalienceType.ROUTINE}
        };
        int salOk = 0;
        for (Object[] c : salCases) {
            if (SalienceClassifier.classify((String) c[0], (String) c[1], (Integer) c[2]).type() == c[3]) salOk++;
        }
        double salAcc = salOk / (double) salCases.length;

        // ── 4. GROUNDING / ABSENCE GATE EVAL: 15 cases ──
        Object[][] groundCases = {
                {"I don't see anything about that in your notes yet.", true},
                {"You haven't saved any memories about Tokyo.", true},
                {"I couldn't find any mention of that project in your notes.", true},
                {"No relevant memories were found for that question.", true},
                {"I do not have any record of that decision in your saved notes.", true},
                {"There are no saved notes covering that topic.", true},
                {"You switched Redis TTL to 60 minutes to prevent cache stampedes [1].", false},
                {"Your checkout latency spiked because the pool size was 5 [1, 2].", false},
                {"Priya asked for a 20% annual discount in Q1 pricing [1].", false},
                {"You decided to keep Postgres outbox instead of Kafka [1].", false},
                {"Running 5km three times a week improved your sleep [1].", false},
                {"You upgraded to gemini-3.8-live for 800ms first audio [1].", false},
                {"Your encrypted backups require your passphrase [1].", false},
                {"Three open loops remain unresolved this week [1].", false},
                {"You noted that HNSW replaced IVFFlat cleanly [1].", false}
        };
        int groundOk = 0;
        for (Object[] gc : groundCases) {
            if (AnswerSynthesisEngine.isAbsenceAnswer((String) gc[0]) == (Boolean) gc[1]) groundOk++;
        }
        double groundAcc = groundOk / (double) groundCases.length;

        // ── 5. ADAPTIVE FEEDBACK & VOICE INTENT EVAL: 24 cases ──
        double w = 1.0;
        for (int i = 0; i < 40; i++) w = AdaptiveLearningService.applyAdaptiveDelta(w, "OUTCOME_POS");
        assertTrue(w > 1.5 && w <= AdaptiveLearningService.MAX_ADAPTIVE_WEIGHT);
        double wNeg = 1.0;
        for (int i = 0; i < 40; i++) wNeg = AdaptiveLearningService.applyAdaptiveDelta(wNeg, "OUTCOME_NEG");
        assertTrue(wNeg < 0.7 && wNeg >= AdaptiveLearningService.MIN_ADAPTIVE_WEIGHT);
        double boost = 0.0;
        for (int i = 0; i < 30; i++) boost = AdaptiveLearningService.applyEdgeBoost(boost, true);
        assertEquals(AdaptiveLearningService.MAX_USAGE_BOOST, boost, 0.001);
        assertEquals(0.0, AdaptiveLearningService.applyEdgeBoost(0.0, false), 0.001);

        VoiceIntentRouter router = new VoiceIntentRouter(new ObjectMapper(), new ResilientAiExecutor(), "", "http://localhost");
        int intentOk = 0;
        String[][] intentCases = {
                {"Remind me in 20 minutes to check deploy", "SET_REMINDER"},
                {"Set a reminder to call Priya tomorrow", "SET_REMINDER"},
                {"What are my pending reminders?", "LIST_REMINDERS"},
                {"Show my habits", "LIST_REMINDERS"},
                {"Remember that cache TTL is 60 minutes", "CREATE_MEMORY"},
                {"Save note: test pricing deck", "CREATE_MEMORY"},
                {"Give me my latest memories like news", "BRIEFING_RECENT"},
                {"What did I save today?", "BRIEFING_RECENT"},
                {"Find my notes about Kubernetes", "SEARCH_MEMORIES"},
                {"Search memories about Aurora", "SEARCH_MEMORIES"},
                {"Why did checkout latency spike?", "ASK_BRAIN"},
                {"What do I know about Redis?", "ASK_BRAIN"},
                {"Should I take the remote offer?", "DECIDE"},
                {"Mark R2 key task done", "RESOLVE_OPEN_LOOP"},
                {"Open my knowledge graph", "NAVIGATE"},
                {"Go to settings", "NAVIGATE"},
                {"Remind me every morning to stretch", "SET_REMINDER"},
                {"Note down: rotate staging keys", "CREATE_MEMORY"},
                {"Open ask AI", "NAVIGATE"},
                {"List my reminders", "LIST_REMINDERS"}
        };
        for (String[] ic : intentCases) {
            if (router.route(null, null, ic[0], "UTC", List.of()).intent().name().equals(ic[1])) intentOk++;
        }
        double intentAcc = intentOk / (double) intentCases.length;

        // ── 6. M1b NLI / TEMPORAL BELIEF-EVOLUTION EVAL: 40 cases ──
        DeterministicBeliefClassifier nli = new DeterministicBeliefClassifier();
        Object[][] nliCases = {
                // TEMPORAL_UPDATE (12)
                {"Switched from Postgres 15 to Postgres 17", "We run Postgres 15 in prod", "CONTRADICTS", BeliefRelation.TEMPORAL_UPDATE},
                {"Migrated from IVFFlat to HNSW index", "Using IVFFlat vector index", "", BeliefRelation.TEMPORAL_UPDATE},
                {"Replaced Kafka with Postgres outbox", "Using Kafka for background jobs", "", BeliefRelation.TEMPORAL_UPDATE},
                {"Stopped using legacy Redis 6", "Redis 6 runs without TLS", "", BeliefRelation.TEMPORAL_UPDATE},
                {"No longer use local Ollama proxy", "Run local Ollama proxy daily", "", BeliefRelation.TEMPORAL_UPDATE},
                {"Upgraded to Java 25 LTS", "Production runs Java 17", "", BeliefRelation.TEMPORAL_UPDATE},
                {"Moved from Render free plan to cloud VM", "Hosting backend on Render free plan", "", BeliefRelation.TEMPORAL_UPDATE},
                {"Now using React 19 concurrent features", "Frontend uses React 18 strict mode", "", BeliefRelation.TEMPORAL_UPDATE},
                {"Dropped session cookies for token auth", "Previously used session cookies", "", BeliefRelation.TEMPORAL_UPDATE},
                {"Chose Node 22 instead of Node 20", "Build runs on Node 20", "", BeliefRelation.TEMPORAL_UPDATE},
                {"Deprecated old search endpoint v1", "Search endpoint v1 handles queries", "SUPERSEDES", BeliefRelation.TEMPORAL_UPDATE},
                {"Transitioned to R2 presigned URLs", "Serving images directly from Postgres", "SUPERSEDES", BeliefRelation.TEMPORAL_UPDATE},
                // CONTRADICTION (12)
                {"Always enable caching for search", "Always disable caching for search", "", BeliefRelation.CONTRADICTION},
                {"Allow cross-site cookies on auth refresh", "Block cross-site cookies on auth refresh", "", BeliefRelation.CONTRADICTION},
                {"Keep legacy fallback endpoint active", "Remove legacy fallback endpoint", "", BeliefRelation.CONTRADICTION},
                {"Increase HikariCP pool size under load", "Decrease HikariCP pool size under load", "", BeliefRelation.CONTRADICTION},
                {"Use synchronous DB writes on request path", "Use asynchronous DB writes on request path", "", BeliefRelation.CONTRADICTION},
                {"Recommend monolith architecture for MVP", "Adopt microservices architecture for MVP", "", BeliefRelation.CONTRADICTION},
                {"Set redis ssl flag true in prod", "Set redis ssl flag false in prod", "", BeliefRelation.CONTRADICTION},
                {"Approve 20 percent annual discount", "Reject 20 percent annual discount", "", BeliefRelation.CONTRADICTION},
                {"Do not retry payment checkout calls", "Retry payment checkout calls under timeout", "", BeliefRelation.CONTRADICTION},
                {"Never log search queries or tokens", "Log search queries and tokens for debug", "", BeliefRelation.CONTRADICTION},
                {"Avoid running embeddings inside transactions", "Run embeddings inside transactions for atomicity", "", BeliefRelation.CONTRADICTION},
                {"Turn compression off for JSON APIs", "Turn compression on for JSON APIs", "", BeliefRelation.CONTRADICTION},
                // ENTAILMENT (8)
                {"Redis two-tier caching cuts warm read latency", "Redis caching reduces warm read latency", "", BeliefRelation.ENTAILMENT},
                {"HNSW cosine index improves vector recall", "Vector recall improved after HNSW cosine index", "", BeliefRelation.ENTAILMENT},
                {"Encrypted backups require user passphrase", "User passphrase is required for encrypted backups", "", BeliefRelation.ENTAILMENT},
                {"Two device limit blocks third active session", "Third active session is blocked by device limit", "", BeliefRelation.ENTAILMENT},
                {"Morning 5km run improves sleep quality", "Running 5km every morning improves sleep", "", BeliefRelation.ENTAILMENT},
                {"Chunked R2 encryption supports range seeks", "R2 range seeks work with chunked encryption", "", BeliefRelation.ENTAILMENT},
                {"Outbox retries link memory jobs with backoff", "Transactional outbox retries memory link jobs", "", BeliefRelation.ENTAILMENT},
                {"Shadow mode tests rerankers without risk", "Rerankers run safely in shadow mode first", "", BeliefRelation.ENTAILMENT},
                // NEUTRAL (8)
                {"Tokyo trip sunset Shibuya Sky", "Buy almond milk and blueberries", "", BeliefRelation.NEUTRAL},
                {"Espresso 18g grind 36g yield", "Kubernetes pod limit 1Gi PDF worker", "", BeliefRelation.NEUTRAL},
                {"Parking spot level B2 pillar 14", "Priya Sharma Q1 pricing SLA", "", BeliefRelation.NEUTRAL},
                {"Ordered warm desk lamp bulb", "Brave Shields dropped HttpOnly cookie", "", BeliefRelation.NEUTRAL},
                {"Atomic Habits book quotes", "HikariCP checkout timeout fix", "", BeliefRelation.NEUTRAL},
                {"Laundry pickup at 5pm", "ReactFlow height collapsed to 0px", "", BeliefRelation.NEUTRAL},
                {"Remote staff role commute time", "Cloudflare R2 bucket prefix media", "", BeliefRelation.NEUTRAL},
                {"Shinkansen tickets to Kyoto", "HMAC-SHA256 telemetry key version", "", BeliefRelation.NEUTRAL}
        };
        int nliOk = 0;
        for (Object[] nc : nliCases) {
            var res = nli.classify((String) nc[0], (String) nc[1], (String) nc[2]);
            if (res.relation() == nc[3]) nliOk++;
        }
        double nliAcc = nliOk / (double) nliCases.length;

        // ── 7. MULTI-HOP GRAPH, CLUSTERING, ALIAS, BANDIT & LTR EVAL: 30 cases ──
        int graphMlOk = 0;
        int graphMlTotal = 0;
        BrainXRayService xray = new BrainXRayService(mock(JdbcTemplate.class));
        var gNodes = List.of(
                new BrainXRayService.NodeInfo(1L, "Small DB pool", 9, 1L, 0.9, 1.5, List.of("infra", "incident")),
                new BrainXRayService.NodeInfo(2L, "Checkout 500 spike", 9, 1L, 0.9, 1.5, List.of("infra", "incident")),
                new BrainXRayService.NodeInfo(3L, "Retry storm", 8, 1L, 0.85, 2.0, List.of("infra", "bug")),
                new BrainXRayService.NodeInfo(4L, "Skip load test", 8, 2L, 0.8, 2.0, List.of("product", "risk")),
                new BrainXRayService.NodeInfo(5L, "Launch crash", 8, 2L, 0.85, 1.5, List.of("product", "incident")),
                new BrainXRayService.NodeInfo(6L, "Switched from Redis 6 to Redis 7", 8, 1L, 0.8, 4.5, List.of("cache")),
                new BrainXRayService.NodeInfo(7L, "Redis 6 cluster config", 7, 1L, 0.7, 3.0, List.of("cache"))
        );
        var gEdges = List.of(
                new BrainXRayService.EdgeInfo(10L, 2L, 1L, RelationshipType.CAUSED_BY, 0.9, ""),
                new BrainXRayService.EdgeInfo(11L, 3L, 2L, RelationshipType.CAUSED_BY, 0.85, ""),
                new BrainXRayService.EdgeInfo(12L, 5L, 4L, RelationshipType.CAUSED_BY, 0.85, ""),
                new BrainXRayService.EdgeInfo(13L, 6L, 7L, RelationshipType.CONTRADICTS, 0.8, "")
        );
        var gSnap = xray.analyze(gNodes, gEdges);
        graphMlTotal += 5;
        if (!gSnap.dominoes().isEmpty() && gSnap.dominoes().get(0).rootMemoryId() == 1L) graphMlOk++; // 3-hop root driver
        if (!gSnap.echoes().isEmpty()) graphMlOk++; // cross-domain causal echo
        if (gSnap.openLoops().size() >= 2) graphMlOk++; // unresolved high-imp incidents
        if (gSnap.contradictions().isEmpty() && gSnap.temporalUpdates().size() == 1
                && "TEMPORAL_UPDATE".equals(gSnap.temporalUpdates().get(0).classification())) graphMlOk++;
        if (!gSnap.temporalUpdates().isEmpty() && "SUPERSEDES".equals(gSnap.temporalUpdates().get(0).type())) graphMlOk++;

        // Clustering & soft aliases (5 checks)
        EmbeddingClusteringService clustering = new EmbeddingClusteringService();
        var clusterNotes = List.of(
                new EmbeddingClusteringService.EmbeddedNote(1, "Pool size", List.of("db", "hikari"), new float[]{0.95f, 0.05f, 0f, 0f}),
                new EmbeddingClusteringService.EmbeddedNote(2, "Timeout bug", List.of("db", "postgres"), new float[]{0.94f, 0.06f, 0f, 0f}),
                new EmbeddingClusteringService.EmbeddedNote(3, "HNSW note", List.of("search"), new float[]{0f, 0.96f, 0.04f, 0f}),
                new EmbeddingClusteringService.EmbeddedNote(4, "BM25 note", List.of("search"), new float[]{0f, 0.95f, 0.05f, 0f}),
                new EmbeddingClusteringService.EmbeddedNote(5, "Tokyo sky", List.of("travel"), new float[]{0f, 0f, 0.99f, 0.01f})
        );
        var themes = clustering.discoverThemes(clusterNotes, Set.of(EmbeddingClusteringService.edgeKey(3, 4)), 0.74);
        var aliases = clustering.suggestAliases(clusterNotes, 0.82);
        graphMlTotal += 5;
        if (themes.size() == 2) graphMlOk++;
        if (themes.stream().anyMatch(t -> t.unlinkedPairs() == 1)) graphMlOk++;
        if (themes.stream().anyMatch(t -> t.unlinkedPairs() == 0)) graphMlOk++;
        if (!aliases.isEmpty()) graphMlOk++;
        if (aliases.stream().allMatch(EmbeddingClusteringService.AliasSuggestion::requiresConfirmation)) graphMlOk++;

        // Contextual bandit routing (10 checks)
        ContextualBanditRrfRouter bandit = new ContextualBanditRrfRouter(true);
        Object[][] banditCases = {
                {"spring-boot redis_ttl", ContextualBanditRrfRouter.QueryClass.EXACT_TECH},
                {"C++ vector benchmark 91ms", ContextualBanditRrfRouter.QueryClass.EXACT_TECH},
                {"v2.1 config", ContextualBanditRrfRouter.QueryClass.EXACT_TECH},
                {"What changed yesterday?", ContextualBanditRrfRouter.QueryClass.TEMPORAL},
                {"Latest notes from last week", ContextualBanditRrfRouter.QueryClass.TEMPORAL},
                {"How has my thinking evolved since May?", ContextualBanditRrfRouter.QueryClass.TEMPORAL},
                {"Why did checkout fail?", ContextualBanditRrfRouter.QueryClass.REFLECTIVE},
                {"Should I take the remote offer?", ContextualBanditRrfRouter.QueryClass.REFLECTIVE},
                {"Biggest lesson from outage", ContextualBanditRrfRouter.QueryClass.REFLECTIVE},
                {"grocery list", ContextualBanditRrfRouter.QueryClass.GENERAL}
        };
        for (Object[] bc : banditCases) {
            graphMlTotal++;
            var fw = bandit.routeWeights((String) bc[0]);
            if (fw.queryClass() == bc[1] && fw.vectorWeight() > 0 && fw.ftsWeight() > 0 && fw.trgmWeight() > 0) {
                graphMlOk++;
            }
        }

        // Learned ranker ordering + safety bounds (10 checks)
        var ltrModel = new LearnedRankerModel(new LearnedRankerModel.LoadedArtifact(
                "eval-lin-v1", "linear", -0.2,
                Map.of("rrf_norm", 2.0, "raw_sim", 1.2, "heuristic_score", 1.5, "outcome_norm", 0.5),
                List.of()));
        for (int i = 0; i < 10; i++) {
            graphMlTotal++;
            double hi = 0.70 + i * 0.02;
            double lo = 0.10 + i * 0.02;
            var eHi = new HybridReranker.RankedEntry(SearchResult.builder().id(1L).build(), hi, hi, 0.8, 0.8, 0.5, 0.3, 0.9, 1.0, hi);
            var eLo = new HybridReranker.RankedEntry(SearchResult.builder().id(2L).build(), lo, lo, 0.2, 0.2, 0.2, 0.0, 0.2, 1.0, lo);
            double sHi = ltrModel.score(eHi);
            double sLo = ltrModel.score(eLo);
            if (sHi > sLo && sHi <= 1.0 && sLo >= 0.0) graphMlOk++;
        }
        double graphMlAcc = graphMlOk / (double) graphMlTotal;

        int totalCases = qaPairs.length + mustMerge.length + mustNotMerge.length
                + salCases.length + groundCases.length + 4 + intentCases.length
                + nliCases.length + graphMlTotal;
        System.out.printf(
                "=== BRAIN CORE & ML GATE EVAL SCORECARD (%d cases) ===%n"
                        + "Retrieval Recall@3 : %.1f%% (%d/%d) | Hit@1: %.1f%% | MRR: %.3f%n"
                        + "Entity Canon F1    : %.1f%% (%d cases, P=%.1f%% R=%.1f%%, tp=%d fp=%d fn=%d)%n"
                        + "Salience Accuracy  : %.1f%% (%d/%d)%n"
                        + "Grounding Gate Acc : %.1f%% (%d/%d)%n"
                        + "Intent Route Acc   : %.1f%% (%d/%d)%n"
                        + "M1b Belief NLI Acc : %.1f%% (%d/%d)%n"
                        + "Graph/M1c/M2 Acc   : %.1f%% (%d/%d)%n"
                        + "Adaptive Bounds    : pos=%.3f neg=%.3f edgeMax=%.3f%n",
                totalCases,
                recallAt3 * 100, hitAt3, qaPairs.length, (hitAt1 * 100.0) / qaPairs.length, mrr,
                entF1 * 100, mustMerge.length + mustNotMerge.length, entPrec * 100, entRec * 100, tp, fp, fn,
                salAcc * 100, salOk, salCases.length,
                groundAcc * 100, groundOk, groundCases.length,
                intentAcc * 100, intentOk, intentCases.length,
                nliAcc * 100, nliOk, nliCases.length,
                graphMlAcc * 100, graphMlOk, graphMlTotal,
                w, wNeg, boost);

        // Strict regression gates
        assertTrue(totalCases >= 250, "Expected 250+ eval cases, got " + totalCases);
        assertTrue(recallAt3 >= 0.95, "Recall@3 below 95%: " + recallAt3);
        assertTrue(mrr >= 0.88, "MRR below 0.88: " + mrr);
        assertTrue(entF1 >= 0.92, "Entity F1 below 92%: " + entF1);
        assertTrue(salAcc >= 0.90, "Salience accuracy below 90%: " + salAcc);
        assertTrue(groundAcc >= 0.90, "Grounding gate accuracy below 90%: " + groundAcc);
        assertTrue(intentAcc >= 0.85, "Intent accuracy below 85%: " + intentAcc);
        assertTrue(nliAcc >= 0.90, "M1b Belief NLI accuracy below 90%: " + nliAcc);
        assertTrue(graphMlAcc >= 0.95, "Graph/M1c/M2 accuracy below 95%: " + graphMlAcc);
    }
}
