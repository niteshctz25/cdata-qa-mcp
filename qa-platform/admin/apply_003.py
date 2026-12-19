"""Applies migrations/003_requested_by.sql once (skips if already applied). Uses DATABASE_URL (OWNER string)."""
import os
import sys
from pathlib import Path

import psycopg

url = os.environ.get("DATABASE_URL") or sys.exit("Set DATABASE_URL to the owner string.")
sql = (Path(__file__).resolve().parent.parent / "migrations" / "003_requested_by.sql").read_text(encoding="utf-8")
with psycopg.connect(url, autocommit=True) as conn, conn.cursor() as cur:
    cur.execute("SELECT 1 FROM information_schema.columns WHERE table_name='change_requests' AND column_name='requested_by'")
    if cur.fetchone():
        print("Migration 003 already applied - skipped.")
    else:
        cur.execute(sql)
        print("Migration 003 applied.")
