#!/usr/bin/env python3
"""
Safely re-wrap pre-BRAIN_MASTER_KEY user_encryption_keys rows from the legacy
JWT_SECRET-derived KEK ("dme-dev-kek-derived-v1") onto the dedicated
BRAIN_MASTER_KEY ("dme-master-kek-v1").

Default mode is strictly read-only DRY-RUN.
Never prints secrets, keys, or raw user IDs.

Usage:
  # 1. Dry-run audit (safe anytime):
  python scripts/rewrap_legacy_keys.py

  # 2. Apply ONLY after confirming ALL environments (local + prod host)
  #    share the exact same BRAIN_MASTER_KEY:
  python scripts/rewrap_legacy_keys.py --apply --confirm-same-master-key-in-all-envs
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import hmac
import os
import sys
from pathlib import Path
from urllib.parse import parse_qs, urlparse

import psycopg2
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

STATIC_KEK_SALT = b"dme-static-kek-salt"
MASTER_KEK_INFO = "dme-master-kek-v1"
LEGACY_JWT_KEK_INFO = "dme-dev-kek-derived-v1"
IV_BYTES = 12


def load_env(env_path: Path) -> dict[str, str]:
    values: dict[str, str] = {}
    if env_path.exists():
        for line in env_path.read_text(encoding="utf-8").splitlines():
            stripped = line.strip()
            if not stripped or stripped.startswith("#") or "=" not in stripped:
                continue
            key, val = stripped.split("=", 1)
            values[key.strip()] = val.strip().strip('"').strip("'")
    for key in ("BRAIN_MASTER_KEY", "JWT_SECRET", "DB_URL", "DB_USERNAME", "DB_PASSWORD"):
        if os.environ.get(key):
            values[key] = os.environ[key]
    return values


def hkdf_sha256(ikm: bytes, salt: bytes, info: str) -> bytes:
    prk = hmac.new(salt, ikm, hashlib.sha256).digest()
    return hmac.new(prk, info.encode("utf-8") + b"\x01", hashlib.sha256).digest()[:32]


def derive_kek(raw: str, info: str) -> bytes:
    material: bytes | None = None
    try:
        decoded = base64.b64decode(raw.strip(), validate=True)
        if len(decoded) >= 32:
            material = decoded
    except Exception:
        pass
    if material is None:
        material = raw.encode("utf-8")
    return hkdf_sha256(material, STATIC_KEK_SALT, info)


def main() -> int:
    parser = argparse.ArgumentParser(description="Re-wrap legacy JWT_SECRET-wrapped user DEKs onto BRAIN_MASTER_KEY.")
    parser.add_argument("--env-file", default=".env", help="Path to .env file (default: .env)")
    parser.add_argument("--apply", action="store_true", help="Write re-wrapped keys to the database (default: dry-run).")
    parser.add_argument(
        "--confirm-same-master-key-in-all-envs",
        action="store_true",
        help="Required safety confirmation alongside --apply.",
    )
    args = parser.parse_args()

    if args.apply and not args.confirm_same_master_key_in_all_envs:
        print("Refusing --apply without --confirm-same-master-key-in-all-envs.", file=sys.stderr)
        return 2

    env = load_env(Path(args.env_file))
    bmk = env.get("BRAIN_MASTER_KEY", "")
    jwt_secret = env.get("JWT_SECRET", "")
    if len(bmk.strip()) < 32:
        print("BRAIN_MASTER_KEY must be set and at least 32 characters.", file=sys.stderr)
        return 2
    if not jwt_secret.strip():
        print("JWT_SECRET is required to unwrap legacy rows.", file=sys.stderr)
        return 2

    master_kek = derive_kek(bmk, MASTER_KEK_INFO)
    legacy_kek = derive_kek(jwt_secret, LEGACY_JWT_KEK_INFO)

    jdbc = env["DB_URL"].replace("jdbc:", "", 1)
    parsed = urlparse(jdbc)
    qs = parse_qs(parsed.query)
    sslmode = qs.get("sslmode", ["require"])[0]

    conn = psycopg2.connect(
        host=parsed.hostname,
        port=parsed.port or 5432,
        dbname=parsed.path.lstrip("/"),
        user=env["DB_USERNAME"],
        password=env["DB_PASSWORD"],
        sslmode=sslmode,
        connect_timeout=10,
    )
    conn.autocommit = False

    counts = {"MASTER": 0, "LEGACY_JWT": 0, "NEITHER": 0, "REWRAPPED": 0, "SKIPPED_RACE": 0}
    master_cipher = AESGCM(master_kek)
    legacy_cipher = AESGCM(legacy_kek)

    try:
        with conn.cursor() as cur:
            cur.execute(
                "SELECT user_id, wrapped_dek, wrap_iv, key_version FROM user_encryption_keys ORDER BY created_at"
            )
            rows = cur.fetchall()

            for user_id, wrapped_dek_raw, wrap_iv_raw, key_version in rows:
                wrapped_dek = bytes(wrapped_dek_raw)
                old_iv = bytes(wrap_iv_raw)
                aad = f"wrap|{user_id}|v{key_version}".encode("utf-8")

                try:
                    master_cipher.decrypt(old_iv, wrapped_dek, aad)
                    counts["MASTER"] += 1
                    continue
                except Exception:
                    pass

                try:
                    raw_umk = legacy_cipher.decrypt(old_iv, wrapped_dek, aad)
                except Exception:
                    counts["NEITHER"] += 1
                    continue

                counts["LEGACY_JWT"] += 1
                if not args.apply:
                    continue

                new_iv = os.urandom(IV_BYTES)
                new_wrapped = master_cipher.encrypt(new_iv, raw_umk, aad)
                # Round-trip verify before touching the database.
                if master_cipher.decrypt(new_iv, new_wrapped, aad) != raw_umk:
                    raise RuntimeError("Round-trip verification failed for re-wrapped DEK")

                cur.execute(
                    """
                    UPDATE user_encryption_keys
                    SET wrapped_dek = %s, wrap_iv = %s
                    WHERE user_id = %s AND wrap_iv = %s AND key_version = %s
                    """,
                    (new_wrapped, new_iv, user_id, old_iv, key_version),
                )
                if cur.rowcount == 1:
                    counts["REWRAPPED"] += 1
                else:
                    counts["SKIPPED_RACE"] += 1

        if args.apply:
            if counts["NEITHER"] > 0:
                conn.rollback()
                print(
                    f"ABORTED & ROLLED BACK: {counts['NEITHER']} rows matched neither key. counts={counts}",
                    file=sys.stderr,
                )
                return 3
            conn.commit()
            print(f"APPLIED: total={len(rows)} counts={counts}")
        else:
            conn.rollback()
            print(f"DRY-RUN (no writes): total={len(rows)} counts={counts}")
        return 0
    except Exception as exc:
        conn.rollback()
        print(f"FAILED & ROLLED BACK: {type(exc).__name__}: {exc}", file=sys.stderr)
        return 1
    finally:
        conn.close()


if __name__ == "__main__":
    raise SystemExit(main())
