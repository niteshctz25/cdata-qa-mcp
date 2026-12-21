"""One-off importer: seed/rules.json + skill SKILL.md files -> Neon, then publishes V1.0 (immutable snapshot).
Needs the OWNER connection string in DATABASE_URL (not the reader role). Run: python import_rules.py [--dry-run]
It refuses to publish twice: re-running after V1.0 exists only refreshes the skills table."""
import json
import os
import sys
from pathlib import Path


HERE = Path(__file__).parent
SKILL_DIRS = [Path.home() / ".claude" / "skills"]
SKILLS = ["static-driver-testing", "static-driver-bug-report", "qa-verify-ticket", "fix-provider-build",
          "phase-1-report", "phase-2-provider-setup", "qa-hub"]


def main():
    dry = "--dry-run" in sys.argv
    seed = json.loads((HERE / "seed" / "rules.json").read_text(encoding="utf-8"))
    skills = {}
    for n in SKILLS:
        for d in SKILL_DIRS:
            p = d / n / "SKILL.md"
            if p.is_file():
                skills[n] = p.read_text(encoding="utf-8")
    n_rules = sum(len(r["data_types"]) * len(r["operators"]) for r in seed["rules"])
    print(f"{n_rules} rule rows, {len(seed['test_cases'])} test cases, {len(skills)} skills")
    if dry:
        return
    url = os.environ.get("DATABASE_URL")
    if not url:
        sys.exit("Set DATABASE_URL to the owner connection string.")
    import psycopg
    with psycopg.connect(url) as conn, conn.cursor() as cur:
        for name, sym in seed["extra_operators"]:
            cur.execute("INSERT INTO operators(name,symbol) VALUES (%s,%s) ON CONFLICT (name) DO NOTHING", (name, sym))
        for n, c in skills.items():
            cur.execute("INSERT INTO skills(name,content) VALUES (%s,%s) ON CONFLICT (name) DO UPDATE "
                        "SET content=EXCLUDED.content, updated_at=now()", (n, c))
        cur.execute("SELECT 1 FROM rule_versions WHERE label='V1.0'")
        if cur.fetchone():
            print("V1.0 already published; skills refreshed only.")
            return
        snap_rules = []
        for r in seed["rules"]:
            for dt in r["data_types"]:
                for op in r["operators"]:
                    cur.execute("""INSERT INTO data_type_rules(driver_id,data_type_id,operator_id,capability_id,supported,source)
                        SELECT NULL,(SELECT id FROM data_types WHERE name=%s),(SELECT id FROM operators WHERE name=%s),
                               (SELECT id FROM column_capabilities WHERE name=%s),TRUE,%s
                        ON CONFLICT DO NOTHING""", (dt, op, r["capability"], r["source"]))
                    snap_rules.append({"driver": None, "data_type": dt, "operator": op, "capability": r["capability"],
                                       "supported": True, "source": r["source"]})
        snap_tcs = []
        for t in seed["test_cases"]:
            cur.execute("""INSERT INTO test_case_templates(code,title,description,expected) VALUES (%s,%s,%s,%s)
                           ON CONFLICT (code) DO NOTHING""", (t["code"], t["title"], t["description"], t["expected"]))
            snap_tcs.append({**t, "driver": None})
        cur.execute("INSERT INTO rule_versions(label,parent_id,snapshot,summary) VALUES ('V1.0',"
                    "(SELECT id FROM rule_versions WHERE label='V0.0'),%s,%s) RETURNING id",
                    (json.dumps({"rules": snap_rules, "test_cases": snap_tcs}), "Initial import from static-driver-testing SKILL.md"))
        vid = cur.fetchone()[0]
        cur.execute("UPDATE active_version SET version_id=%s, updated_at=now()", (vid,))
        cur.execute("UPDATE skills SET version_id=%s", (vid,))
        conn.commit()
    print("Published V1.0 and set it active.")


if __name__ == "__main__":
    main()
