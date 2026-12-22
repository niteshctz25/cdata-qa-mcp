"""Applies migrations/006_locations.sql once (skips if already applied). Uses DATABASE_URL (OWNER string)."""
import os
import sys
from pathlib import Path

import psycopg

url = os.environ.get("DATABASE_URL") or sys.exit("Set DATABASE_URL to the owner string.")
sql = (Path(__file__).resolve().parent.parent / "migrations" / "006_locations.sql").read_text(encoding="utf-8")
with psycopg.connect(url, autocommit=True) as conn, conn.cursor() as cur:
    cur.execute("SELECT 1 FROM information_schema.columns WHERE table_name='change_requests' AND column_name='skill'")
    if not cur.fetchone():
        sys.exit("Migration 004 has not been applied yet - run .\\apply-004.ps1 first.")
    cur.execute("SELECT 1 FROM information_schema.columns WHERE table_name='change_requests' AND column_name='locations'")
    if cur.fetchone():
        print("Migration 006 already applied - skipped.")
    else:
        cur.execute(sql)
        print("Migration 006 applied.")
