#!/usr/bin/env python3
"""
Phase M2 Offline Learning-to-Rank Trainer (Feature-Only, Zero PII).

Reads ONLY anonymized numerical features + HMAC hashes + ordinal label_score
from public.ml_rank_impressions. Never reads note text, query text, or usernames.

Enforces:
- M2 entry gate (>= 1,000 labeled events by default; exits 2 when unmet)
- Queries include both labeled and unlabeled impressions (avoids click-only selection bias)
- Scoped to a single key_version and baseline ranker_version
- 3-way query split: train / select / holdout (zero holdout peeking)
- Strict promotion gate: candidate must strictly improve BOTH NDCG@5 and MRR@5 over baseline
- Valid JSON export (allow_nan=False) + SHA-256 digest
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import re
import sys
from collections import defaultdict
from pathlib import Path
from typing import Dict, List, Sequence, Tuple

FEATURES = [
    "rrf_norm",
    "raw_sim",
    "importance_norm",
    "outcome_norm",
    "salience_norm",
    "centrality_norm",
    "recency_norm",
    "adaptive_weight",
    "heuristic_score",
]
SAFE_VERSION_RE = re.compile(r"^[A-Za-z0-9._-]{1,32}$")


def load_rows_from_postgres(db_url: str, key_version: int, baseline_version: str) -> List[Dict]:
    try:
        import psycopg  # type: ignore
    except ImportError as exc:
        raise RuntimeError("Install psycopg[binary] to query Postgres.") from exc

    # Include unlabeled impressions for any query bucket that received >= 1 label,
    # scoped by key_version, ranker_version, and minute bucket to avoid cross-run duplication.
    sql = f"""
        WITH qualified AS (
            SELECT DISTINCT user_hash, query_hash, date_trunc('minute', created_at) AS event_bucket
            FROM public.ml_rank_impressions
            WHERE key_version = %s
              AND ranker_version = %s
              AND label_score <> 0
        )
        SELECT m.user_hash || ':' || m.query_hash || ':' || extract(epoch from q.event_bucket)::bigint AS group_id,
               m.position_shown,
               m.label_score,
               {", ".join("m." + f for f in FEATURES)}
        FROM public.ml_rank_impressions m
        JOIN qualified q
          ON m.user_hash = q.user_hash
         AND m.query_hash = q.query_hash
         AND date_trunc('minute', m.created_at) = q.event_bucket
        WHERE m.key_version = %s
          AND m.ranker_version = %s
        ORDER BY group_id, m.position_shown
    """
    rows: List[Dict] = []
    with psycopg.connect(db_url) as conn:
        with conn.cursor() as cur:
            cur.execute(sql, (key_version, baseline_version, key_version, baseline_version))
            cols = [d.name for d in cur.description]
            for raw in cur.fetchall():
                rows.append(dict(zip(cols, raw)))
    return rows


def dcg_at_k(rels: Sequence[int], k: int = 5) -> float:
    score = 0.0
    for idx, rel in enumerate(rels[:k]):
        gain = max(0, rel)
        score += (2**gain - 1) / math.log2(idx + 2)
    return score


def eval_ranking(rows: Sequence[Dict], score_fn) -> Tuple[float, float]:
    by_group: Dict[str, List[Dict]] = defaultdict(list)
    for r in rows:
        by_group[r["group_id"]].append(r)

    ndcg_sum = 0.0
    mrr_sum = 0.0
    evaluated = 0
    for group in by_group.values():
        if len(group) < 2:
            continue
        ranked = sorted(group, key=score_fn, reverse=True)
        rels = [int(r["label_score"]) for r in ranked]
        ideal = sorted(rels, reverse=True)
        idcg = dcg_at_k(ideal, 5)
        if idcg <= 0.0:
            continue
        ndcg_sum += dcg_at_k(rels, 5) / idcg
        rr = 0.0
        for idx, rel in enumerate(rels[:5]):
            if rel >= 2:
                rr = 1.0 / (idx + 1)
                break
        mrr_sum += rr
        evaluated += 1

    if evaluated == 0:
        return 0.0, 0.0
    return ndcg_sum / evaluated, mrr_sum / evaluated


def split_three_way(rows: Sequence[Dict]) -> Tuple[List[Dict], List[Dict], List[Dict]]:
    """Deterministic 60/20/20 split by group_id (train / select / holdout)."""
    train, select, holdout = [], [], []
    for r in rows:
        bucket = int(hashlib.sha256(r["group_id"].encode("utf-8")).hexdigest()[:8], 16) % 5
        if bucket == 0:
            holdout.append(r)
        elif bucket == 1:
            select.append(r)
        else:
            train.append(r)
    return train, select, holdout


def fit_pairwise_logistic(train_rows: Sequence[Dict], epochs: int = 120, lr: float = 0.08, l2: float = 0.01):
    """IPS-weighted logistic pairwise trainer accounting for both item positions (i, j)."""
    by_group: Dict[str, List[Dict]] = defaultdict(list)
    for r in train_rows:
        by_group[r["group_id"]].append(r)

    weights = [0.0] * len(FEATURES)

    for _ in range(epochs):
        grad_w = [0.0] * len(FEATURES)
        pairs = 0
        for group in by_group.values():
            # Keep group bounded to avoid quadratic blowup on anomalous duplicate buckets.
            capped = group[:20]
            for i in range(len(capped)):
                for j in range(len(capped)):
                    yi = int(capped[i]["label_score"])
                    yj = int(capped[j]["label_score"])
                    if yi <= yj:
                        continue
                    pos_i = max(1, int(capped[i]["position_shown"]))
                    pos_j = max(1, int(capped[j]["position_shown"]))
                    # Standard DCG propensity ratio capped safely in [0.5, 4.0]
                    prop_i = 1.0 / math.log2(pos_i + 1)
                    prop_j = 1.0 / math.log2(pos_j + 1)
                    ips = max(0.5, min(4.0, prop_j / max(0.1, prop_i)))
                    diff = [float(capped[i][f]) - float(capped[j][f]) for f in FEATURES]
                    z = sum(w * d for w, d in zip(weights, diff))
                    p = 1.0 / (1.0 + math.exp(-max(-20.0, min(20.0, z))))
                    err = (1.0 - p) * ips
                    for k, d in enumerate(diff):
                        grad_w[k] += err * d
                    pairs += 1
        if pairs == 0:
            break
        scale = lr / pairs
        for k in range(len(FEATURES)):
            weights[k] = max(-20.0, min(20.0, weights[k] + scale * (grad_w[k] - l2 * weights[k])))

    return 0.0, {f: round(w, 6) for f, w in zip(FEATURES, weights)}


def try_fit_lightgbm_stumps(train_rows: Sequence[Dict]):
    """Optional LightGBM LambdaRank stump export (max_depth=1 trees -> Java stump_ensemble)."""
    try:
        import lightgbm as lgb  # type: ignore
        import numpy as np  # type: ignore
    except ImportError:
        return None

    by_g: Dict[str, List[Dict]] = defaultdict(list)
    for r in train_rows:
        by_g[r["group_id"]].append(r)
    X, y, groups = [], [], []
    for g in by_g.values():
        capped = g[:20]
        if len(capped) < 2:
            continue
        groups.append(len(capped))
        for r in capped:
            X.append([float(r[f]) for f in FEATURES])
            y.append(max(0, int(r["label_score"])))
    if not groups:
        return None
    ranker = lgb.LGBMRanker(
        objective="lambdarank",
        n_estimators=40,
        max_depth=1,
        num_leaves=2,
        learning_rate=0.08,
        min_child_samples=5,
        random_state=42,
        verbose=-1,
    )
    ranker.fit(np.array(X), np.array(y), group=groups)
    dump = ranker.booster_.dump_model()
    stumps = []
    for tree in dump.get("tree_info", []):
        node = tree["tree_structure"]
        if "split_feature" not in node:
            continue
        thr = float(node["threshold"])
        lv = float(node["left_child"]["leaf_value"])
        rv = float(node["right_child"]["leaf_value"])
        if not (math.isfinite(thr) and math.isfinite(lv) and math.isfinite(rv)):
            return None
        fname = FEATURES[int(node["split_feature"])]
        stumps.append({
            "feature": fname,
            "threshold": round(thr, 6),
            "left_value": round(max(-20.0, min(20.0, lv)), 6),
            "right_value": round(max(-20.0, min(20.0, rv)), 6),
        })
    return stumps or None


def score_linear(row: Dict, bias: float, weights: Dict[str, float]) -> float:
    return bias + sum(weights[f] * float(row[f]) for f in FEATURES)


def score_stumps(row: Dict, stumps: Sequence[Dict]) -> float:
    return sum(s["left_value"] if float(row[s["feature"]]) <= s["threshold"] else s["right_value"] for s in stumps)


def main() -> int:
    parser = argparse.ArgumentParser(description="Train M2 feature-only LTR weights artifact.")
    parser.add_argument("--db-url", default=os.environ.get("DB_URL", ""))
    parser.add_argument("--version", default="m2-ltr-v1")
    parser.add_argument("--key-version", type=int, default=1)
    parser.add_argument("--baseline-version", default="v0-heuristic")
    parser.add_argument("--out", default="weights.json")
    parser.add_argument("--min-events", type=int, default=1000)
    parser.add_argument("--allow-small-sample", action="store_true")
    parser.add_argument("--prefer-lightgbm", action="store_true")
    args = parser.parse_args()

    if not SAFE_VERSION_RE.match(args.version) or args.version.lower() == "v0-heuristic":
        print("ERROR: --version must match ^[A-Za-z0-9._-]{1,32}$ and not be 'v0-heuristic'.", file=sys.stderr)
        return 2
    if not args.db_url:
        print("ERROR: DB_URL env var or --db-url is required.", file=sys.stderr)
        return 2

    rows = load_rows_from_postgres(args.db_url, args.key_version, args.baseline_version)
    labeled_count = sum(1 for r in rows if int(r["label_score"]) != 0)
    if labeled_count < args.min_events and not args.allow_small_sample:
        print(f"GATE BLOCKED: {labeled_count}/{args.min_events} labeled events. Keep collecting M0 telemetry.")
        return 2

    train_rows, select_rows, holdout_rows = split_three_way(rows)
    if not train_rows or not select_rows or not holdout_rows:
        print("GATE BLOCKED: Need distinct query groups across train, select, and holdout splits.", file=sys.stderr)
        return 2

    bias, linear_w = fit_pairwise_logistic(train_rows)
    sel_lin_ndcg, sel_lin_mrr = eval_ranking(select_rows, lambda r: score_linear(r, bias, linear_w))
    artifact: Dict = {
        "version": args.version,
        "model_type": "linear",
        "bias": round(bias, 6),
        "weights": linear_w,
    }
    chosen_scorer = lambda r: score_linear(r, bias, linear_w)

    if args.prefer_lightgbm:
        stumps = try_fit_lightgbm_stumps(train_rows)
        if stumps:
            sel_lgb_ndcg, sel_lgb_mrr = eval_ranking(select_rows, lambda r: score_stumps(r, stumps))
            if sel_lgb_ndcg > sel_lin_ndcg and sel_lgb_mrr >= sel_lin_mrr:
                artifact = {
                    "version": args.version,
                    "model_type": "stump_ensemble",
                    "bias": 0.0,
                    "stumps": stumps,
                }
                chosen_scorer = lambda r: score_stumps(r, stumps)

    base_ndcg, base_mrr = eval_ranking(holdout_rows, lambda r: float(r["heuristic_score"]))
    cand_ndcg, cand_mrr = eval_ranking(holdout_rows, chosen_scorer)
    print(
        f"Holdout eval (n={len(holdout_rows)}): "
        f"heuristic NDCG@5={base_ndcg:.4f} MRR@5={base_mrr:.4f} | "
        f"candidate NDCG@5={cand_ndcg:.4f} MRR@5={cand_mrr:.4f}"
    )
    if cand_ndcg <= base_ndcg or cand_mrr <= base_mrr:
        print("PROMOTION GATE FAILED: candidate must improve BOTH NDCG@5 and MRR@5 over heuristic baseline.")
        return 1

    payload = json.dumps(artifact, indent=2, sort_keys=True, allow_nan=False).encode("utf-8")
    out_path = Path(args.out)
    out_path.write_bytes(payload)
    digest = hashlib.sha256(payload).hexdigest()
    Path(str(out_path) + ".sha256").write_text(digest + "\n", encoding="utf-8")
    print(f"Exported {out_path} (model_type={artifact['model_type']}, sha256={digest})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
