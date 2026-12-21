"""Applies migrations/005_new_feature.sql once (skips if already applied). Uses DATABASE_URL (OWNER string)."""
import os
import sys
from pathlib import Path

import psycopg

url = os.environ.get("DATABASE_URL") or sys.exit("Set DATABASE_URL to the owner string.")
sql = (Path(__file__).resolve().parent.parent / "migrations" / "005_new_feature.sql").read_text(encoding="utf-8")
with psycopg.connect(url, autocommit=True) as conn, conn.cursor() as cur:
    cur.execute("SELECT pg_get_functiondef(p.oid) FROM pg_proc p WHERE p.proname = 'qa_check_skill'")
    row = cur.fetchone()
    if not row:
        sys.exit("Migration 004 has not been applied yet - run .\\apply-004.ps1 first.")
    if "new-feature" in row[0]:
        print("Migration 005 already applied - skipped.")
    else:
        cur.execute(sql)
        print("Migration 005 applied.")
