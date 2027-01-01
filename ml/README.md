# Digital Memory Engine — Cloud-Agnostic ML Stack

All ML components are decoupled from the Spring Boot JVM and fail open cleanly to the deterministic core (`v0-heuristic` + `DeterministicBeliefClassifier` + `EntityCanonicalizer`).

## Phases & Entry Gates

- **M0 (Active)**: `RankTelemetryService` + `MlTelemetryMetricsService` log strictly anonymized numerical features + HKDF-separated HMAC-SHA256 tags into `ml_rank_impressions` (`V32` + `V33`). Zero query text, note text, or raw usernames stored. Inspect status via `GET /api/v1/brain/ml-status`.
- **M1a (Ready, flag-gated)**: `HttpRerankerClient` calls `POST /rerank` on any cloud/local host.
  - Enable: `APP_ML_RERANKER_ENABLED=true`, `APP_ML_RERANKER_URL=https://<host>/rerank`, optional `APP_ML_RERANKER_SHADOW=true` for 7-day shadow comparison.
- **M1b (Active deterministic + optional NLI sidecar)**: `DeterministicBeliefClassifier` runs offline in `BrainXRayService` distinguishing `TEMPORAL_UPDATE` vs `CONTRADICTION` vs `ENTAILMENT` vs `NEUTRAL`.
  - Enable pretrained NLI: `APP_ML_NLI_ENABLED=true`, `APP_ML_NLI_URL=https://<host>/nli`.
- **M1c & M1d (Active)**: `EmbeddingClusteringService` discovers emergent multi-note themes (and unlinked pairs) plus confirmation-required soft alias suggestions inside `BrainXRayService`.
- **M2 (Gated at `>= 1,000` labeled events)**:
  1. Run offline trainer:
     ```bash
     DB_URL="postgres://..." python ml/trainer/train_ltr.py --version m2-ltr-v1 --out weights.json
     ```
  2. Trainer enforces the entry gate and refuses export unless holdout NDCG@5 or MRR@5 beats `heuristic_score`.
  3. Activate in Java (`<0.2 ms` native scoring, zero Python on hot path):
     - `APP_ML_RANKER_VERSION=m2-ltr-v1`
     - `APP_ML_RANKER_MODEL_PATH=/path/to/weights.json`
     - `APP_ML_RANKER_MODEL_SHA256=<contents of weights.json.sha256>`
  4. Instant rollback: set `APP_ML_RANKER_VERSION=v0-heuristic`.
  5. Optional query-class RRF routing: `APP_ML_BANDIT_ENABLED=true`.
- **M3 (Gated at `>= 10,000` curated opt-in examples + proven API cost bottleneck)**:
  - Opt-in JSONL schema (never cross-tenant plaintext): `{"task":"delta_ops|edge_extract","input":{...},"target":{...},"consent_version":"v1"}`.
  - Promotion requires >= baseline `BrainCoreEvalSuiteTest` scores, 7-day shadow pass, and 10% -> 50% -> 100% canary.

## Running Optional Sidecar (Any Cloud or Local Docker)

```bash
docker build -t dme-ml-sidecar ml/inference
docker run -p 8090:8090 -e ML_API_KEY="replace-me" dme-ml-sidecar
```
