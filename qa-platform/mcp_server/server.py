"""QA Knowledge MCP server (read + change management). Credentials come from env only (never in SKILL.md):
  DATABASE_URL = qa_mcp_app connection string (no table write access), QA_TOKEN = the person's personal token.
Authorization is enforced INSIDE the database functions (migrations/002), not here and not by Claude's instructions."""
import json
import os

import psycopg
from mcp.server.fastmcp import FastMCP

mcp = FastMCP("qa-knowledge")


def _query(sql: str, params: tuple = ()):
    url = os.environ.get("DATABASE_URL")
    if not url:
        raise RuntimeError("DATABASE_URL is not set; central rules are unavailable. Do not fall back to stale local rules.")
    with psycopg.connect(url, connect_timeout=10) as conn, conn.cursor() as cur:
        cur.execute(sql, params)
        return cur.fetchall()


def _call(fn: str, *args):
    """Runs one qa_* database function with the caller's token; the database decides if it is allowed."""
    token = os.environ.get("QA_TOKEN", "")
    params = (token,) + tuple(json.dumps(x) if isinstance(x, (dict, list)) else x for x in args)
    try:
        rows = _query(_cast_sql(fn, len(args)), params)
    except psycopg.errors.RaiseException as e:   # the database refused (forbidden, validation, status ...)
        return json.dumps({"error": str(e).splitlines()[0]})
    return json.dumps(rows[0][0], default=str)


_JSONB_ARGS = {"qa_submit_change": {2, 6}, "qa_update_draft": {2, 6}, "qa_validate_change": {1}}


def _cast_sql(fn: str, n: int) -> str:
    cast = _JSONB_ARGS.get(fn, set())
    parts = ["%s"] + [("%s::jsonb" if i in cast else "%s") for i in range(1, n + 1)]
    return f"SELECT {fn}({','.join(parts)})"


@mcp.tool()
def get_active_version() -> str:
    """Label and publish date of the active published rule version."""
    r = _query("SELECT v.label, v.published_at, v.summary FROM active_version a JOIN rule_versions v ON v.id=a.version_id")
    return json.dumps({"label": r[0][0], "published_at": str(r[0][1]), "summary": r[0][2]})


@mcp.tool()
def get_latest_rules(driver: str = "") -> str:
    """Full active rule set (snapshot). Report the returned version label in your output."""
    r = _query("SELECT v.label, v.snapshot FROM active_version a JOIN rule_versions v ON v.id=a.version_id")
    label, snap = r[0]
    if driver:
        snap = dict(snap)
        snap["rules"] = [x for x in snap.get("rules", []) if x.get("driver") in (None, "", driver)]
        snap["test_cases"] = [x for x in snap.get("test_cases", []) if x.get("driver") in (None, "", driver)]
    return json.dumps({"version": label, **snap})


@mcp.tool()
def get_rule_by_data_type(data_type: str, driver: str = "") -> str:
    """Active rules for one data type (operators and capabilities)."""
    r = json.loads(get_latest_rules(driver))
    rules = [x for x in r.get("rules", []) if str(x.get("data_type", "")).upper() == data_type.upper()]
    return json.dumps({"version": r["version"], "rules": rules})


@mcp.tool()
def get_test_cases(data_type: str = "", driver: str = "") -> str:
    """Active reusable test-case templates, optionally filtered."""
    r = json.loads(get_latest_rules(driver))
    tcs = [x for x in r.get("test_cases", []) if not data_type or str(x.get("data_type", "")).upper() == data_type.upper()]
    return json.dumps({"version": r["version"], "test_cases": tcs})


@mcp.tool()
def get_rule_history() -> str:
    """All published versions, newest first."""
    rows = _query("SELECT label, published_at, summary FROM rule_versions ORDER BY id DESC")
    return json.dumps([{"label": a, "published_at": str(b), "summary": c} for a, b, c in rows])


@mcp.tool()
def list_skills() -> str:
    """Names of centrally stored skills."""
    return json.dumps([r[0] for r in _query("SELECT name FROM skills ORDER BY name")])


@mcp.tool()
def get_skill(name: str) -> str:
    """Instruction text of one centrally stored skill."""
    r = _query("SELECT content FROM skills WHERE name=%s", (name,))
    return r[0][0] if r else f"No skill named {name}"


@mcp.tool()
def get_supported_operators(data_type: str, capability: str = "Filterable", driver: str = "") -> str:
    """Operators supported for a data type and capability in the active version."""
    r = json.loads(get_rule_by_data_type(data_type, driver))
    ops = [x["operator"] for x in r["rules"] if x.get("supported", True) and str(x.get("capability", "")).lower() == capability.lower()]
    return json.dumps({"version": r["version"], "operators": ops})


@mcp.tool()
def get_column_capabilities() -> str:
    """Known column capabilities."""
    return json.dumps([r[0] for r in _query("SELECT name FROM column_capabilities ORDER BY id")])


# ---- change management (any member) ----
@mcp.tool()
def validate_rule_change(proposal: dict) -> str:
    """Dry-run validation of a proposal. add_rule: {action,driver?,data_type,operator,capability,supported?,source}; add_test_case: {action,driver?,data_type?,code,title,description,expected}."""
    return _call("qa_validate_change", proposal)


@mcp.tool()
def submit_rule_change(title: str, proposal: dict, requested_by: str, skill: str,
                       locations: list = None, code_ref: str = "", as_draft: bool = False) -> str:
    """Propose a change (PENDING_REVIEW, or DRAFT if as_draft). requested_by = the requester's name (required).
    skill = which feature it belongs to (required): static-driver-testing | fix-provider-build | phase-2-provider-setup | qa-verify-ticket | new-feature (needs a new skill/feature; name it in the title) | all.
    locations = where in the code the feature is implemented or tested (required unless skill is new-feature):
      [{"kind": "skill|script|app|sql|doc", "path": "skills/qa-verify-ticket/SKILL.md", "lines": "38-41", "note": "what is there / what is missing"}].
      Paths are relative to the repository root. code_ref = the git commit (short sha) those line numbers refer to.
    Never edits published rules."""
    return _call("qa_submit_change", title, proposal, not as_draft, requested_by, skill, locations or [], code_ref or None)


@mcp.tool()
def update_draft_change(change_id: int, proposal: dict, requested_by: str, submit: bool = False, skill: str = "",
                        locations: list = None, code_ref: str = "") -> str:
    """Edit a DRAFT / PENDING change you requested (the same name); submit=True sends it for review.
    skill, locations and code_ref are optional (left out keeps the current value)."""
    return _call("qa_update_draft", change_id, proposal, submit, requested_by, skill or None, locations, code_ref or None)


@mcp.tool()
def get_my_changes(requested_by: str = "") -> str:
    """Change requests and their status; give your name to see only yours."""
    return _call("qa_my_changes", requested_by)


@mcp.tool()
def get_change_details(change_id: int) -> str:
    """Existing vs proposed rule, fresh validation, impact and history (admins: any change; members: their own)."""
    return _call("qa_change_details", change_id)


# ---- admin only (enforced by the database) ----
@mcp.tool()
def get_pending_changes() -> str:
    """QA admin: changes waiting for review or publishing."""
    return _call("qa_pending")


@mcp.tool()
def approve_rule_change(change_id: int, note: str = "") -> str:
    """QA admin: approve a PENDING_REVIEW change (does NOT publish)."""
    return _call("qa_decide", change_id, True, note)


@mcp.tool()
def reject_rule_change(change_id: int, reason: str) -> str:
    """QA admin: reject a PENDING_REVIEW change; a reason is required."""
    return _call("qa_decide", change_id, False, reason)


@mcp.tool()
def publish_rule_change(change_id: int) -> str:
    """QA admin: re-validate an APPROVED change and publish it as a new immutable version."""
    return _call("qa_publish", change_id)


@mcp.tool()
def rollback_rule_version(version_label: str, note: str = "") -> str:
    """QA admin: publish a NEW version that restores an earlier version's rule set."""
    return _call("qa_rollback", version_label, note)


if __name__ == "__main__":
    mcp.run()
