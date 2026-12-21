"""Applies migrations/004_skill.sql once (skips if already applied). Uses DATABASE_URL (OWNER string)."""
import os
import sys
from pathlib import Path

import psycopg

url = os.environ.get("DATABASE_URL") or sys.exit("Set DATABASE_URL to the owner string.")
sql = (Path(__file__).resolve().parent.parent / "migrations" / "004_skill.sql").read_text(encoding="utf-8")
with psycopg.connect(url, autocommit=True) as conn, conn.cursor() as cur:
    cur.execute("SELECT 1 FROM information_schema.columns WHERE table_name='change_requests' AND column_name='requested_by'")
    if not cur.fetchone():
        sys.exit("Migration 003 has not been applied yet - run .\\setup-shared.ps1 first.")
    cur.execute("SELECT 1 FROM information_schema.columns WHERE table_name='change_requests' AND column_name='skill'")
    if cur.fetchone():
        print("Migration 004 already applied - skipped.")
    else:
        cur.execute(sql)
        print("Migration 004 applied.")
