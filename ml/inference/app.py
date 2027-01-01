"""
Cloud-agnostic stateless inference sidecar for Phase M1a (cross-encoder rerank)
and Phase M1b (NLI / temporal belief evolution).

Privacy invariant: zero logging or persistence of queries, documents, or note text.
Models load lazily on first request with thread-safe locking.
Security invariant: fails closed unless ML_API_KEY is set or ML_ALLOW_UNAUTH_DEV=true.
"""
from __future__ import annotations

import hmac
import math
import os
import re
import threading
from typing import List, Optional

from fastapi import Depends, FastAPI, Header, HTTPException
from pydantic import BaseModel, Field

app = FastAPI(title="Digital Memory ML Inference Sidecar", version="1.0.0")

API_KEY = os.environ.get("ML_API_KEY", "").strip()
ALLOW_UNAUTH_DEV = os.environ.get("ML_ALLOW_UNAUTH_DEV", "false").strip().lower() == "true"
RERANKER_MODEL_NAME = os.environ.get("RERANKER_MODEL", "cross-encoder/ms-marco-MiniLM-L-6-v2")
NLI_MODEL_NAME = os.environ.get("NLI_MODEL", "cross-encoder/nli-deberta-v3-small")

_TEMPORAL_RE = re.compile(
    r"\b(switched\s+(?:from|to)|migrat(?:ed|ing)\s+(?:from|to)|moved\s+(?:from|to)|"
    r"replaced\s+.{1,40}\s+with|upgraded\s+(?:from|to)|no\s+longer\s+use|stopped\s+using|"
    r"deprecated|superseded|previously\s+used|instead\s+of)\b",
    re.IGNORECASE,
)
_TOKEN_RE = re.compile(r"[a-z0-9][a-z0-9._-]{2,}", re.IGNORECASE)
_STOP = {
    "the", "and", "for", "with", "that", "this", "from", "are", "was", "were",
    "have", "has", "had", "into", "your", "our", "use", "using", "used", "now",
}

_reranker = None
_nli = None
_reranker_lock = threading.Lock()
_nli_lock = threading.Lock()


def verify_auth(authorization: Optional[str] = Header(default=None)) -> None:
    if not API_KEY:
        if ALLOW_UNAUTH_DEV:
            return
        raise HTTPException(status_code=503, detail="ML_API_KEY is required")
    if not authorization or not authorization.startswith("Bearer "):
        raise HTTPException(status_code=401, detail="Missing bearer token")
    token = authorization[7:].strip()
    if not hmac.compare_digest(token, API_KEY):
        raise HTTPException(status_code=403, detail="Invalid bearer token")


def _get_reranker():
    global _reranker
    if _reranker is None:
        with _reranker_lock:
            if _reranker is None:
                from sentence_transformers import CrossEncoder  # type: ignore

                _reranker = CrossEncoder(RERANKER_MODEL_NAME, max_length=512)
    return _reranker


def _get_nli():
    global _nli
    if _nli is None:
        with _nli_lock:
            if _nli is None:
                from sentence_transformers import CrossEncoder  # type: ignore

                _nli = CrossEncoder(NLI_MODEL_NAME, max_length=512)
    return _nli


def _sigmoid(x: float) -> float:
    x = max(-20.0, min(20.0, x))
    return 1.0 / (1.0 + math.exp(-x))


def _content_tokens(text: str) -> set[str]:
    return {t.lower() for t in _TOKEN_RE.findall(text) if t.lower() not in _STOP}


def _resolve_nli_labels(model, num_logits: int) -> List[str]:
    id2label = getattr(getattr(getattr(model, "model", None), "config", None), "id2label", None)
    if isinstance(id2label, dict) and len(id2label) >= num_logits:
        resolved = []
        for i in range(num_logits):
            raw = str(id2label.get(i, id2label.get(str(i), "NEUTRAL"))).upper()
            if "CONTRADICT" in raw:
                resolved.append("CONTRADICTION")
            elif "ENTAIL" in raw:
                resolved.append("ENTAILMENT")
            else:
                resolved.append("NEUTRAL")
        return resolved
    return ["CONTRADICTION", "ENTAILMENT", "NEUTRAL"]


class RerankRequest(BaseModel):
    query: str = Field(min_length=1, max_length=400)
    documents: List[str] = Field(min_length=1, max_length=20)


class NliRequest(BaseModel):
    premise: str = Field(min_length=1, max_length=1200)
    hypothesis: str = Field(min_length=1, max_length=1200)
    edgeHint: Optional[str] = None


@app.get("/health")
def health():
    return {
        "status": "ok",
        "authConfigured": bool(API_KEY) or ALLOW_UNAUTH_DEV,
        "rerankerLoaded": _reranker is not None,
        "nliLoaded": _nli is not None,
    }


@app.post("/rerank", dependencies=[Depends(verify_auth)])
def rerank(req: RerankRequest):
    model = _get_reranker()
    pairs = [(req.query, doc[:1200]) for doc in req.documents]
    raw_scores = model.predict(pairs)
    scores = [round(_sigmoid(float(s)), 4) for s in raw_scores]
    return {"scores": scores}


@app.post("/nli", dependencies=[Depends(verify_auth)])
def classify_nli(req: NliRequest):
    shared = _content_tokens(req.premise) & _content_tokens(req.hypothesis)
    if _TEMPORAL_RE.search(req.hypothesis) and (len(shared) >= 1 or (req.edgeHint or "").upper() == "SUPERSEDES"):
        return {
            "label": "TEMPORAL_UPDATE",
            "confidence": 0.88,
            "reason": "Detected an explicit update or migration over time.",
        }
    model = _get_nli()
    logits = model.predict([(req.premise[:1200], req.hypothesis[:1200])])[0]
    exps = [math.exp(max(-20.0, min(20.0, float(v)))) for v in logits]
    denom = sum(exps) or 1.0
    probs = [e / denom for e in exps]
    labels = _resolve_nli_labels(model, len(probs))
    best_idx = max(range(len(probs)), key=lambda i: probs[i])
    label = labels[best_idx]
    if label == "CONTRADICTION" and (req.edgeHint or "").upper() == "SUPERSEDES":
        label = "TEMPORAL_UPDATE"
    return {
        "label": label,
        "confidence": round(probs[best_idx], 3),
        "reason": {
            "CONTRADICTION": "These two notes express conflicting claims.",
            "TEMPORAL_UPDATE": "Approach or belief appears updated over time.",
            "ENTAILMENT": "Both notes align on the same idea.",
            "NEUTRAL": "No conflict or evolution detected.",
        }[label],
    }
