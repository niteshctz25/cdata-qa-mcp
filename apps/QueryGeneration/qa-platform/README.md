# QA Knowledge Platform (Phase 1-3: schema, MCP, change management)

Central rules in Neon, served to Claude Code through an MCP server. Skills stay separate; they only call this server.

## 1. Neon (you do this; I have no access to your account)
1. Neon console -> your project -> **Connect** -> copy the connection string (`postgresql://...neon.tech/neondb?sslmode=require`).
2. Run the schema once with the owner string (psql, or Neon SQL Editor: paste `migrations/001_schema.sql`):
   ```powershell
   psql "<owner connection string>" -f migrations\001_schema.sql
   ```
   Then run `migrations\002_change_management.sql` the same way (Phase 3: all authorization lives in these SQL functions).
3. (Phase 1 only, skip if you use the Phase 3 role below) Create the read-only role (SQL Editor), with a password you generate, then build its connection string the same way as step 1:
   ```sql
   CREATE ROLE qa_mcp_reader LOGIN PASSWORD '<generate>';
   GRANT SELECT ON rule_versions, active_version, skills, test_case_templates, data_type_rules, data_types,
         operators, column_capabilities, drivers TO qa_mcp_reader;
   ```
   Team members never get the owner string.

### Phase 3 role and users (owner, once)
Use the `CREATE ROLE qa_mcp_app ...` / `GRANT ...` block at the bottom of `migrations/002_change_management.sql` (it has no table write grants and no access to `users`). Its connection string is the team `DATABASE_URL`. Then create each person (first yourself as admin); the token is shown once, hand it over privately:
```powershell
python admin\create_user.py you@company.com qa_admin "Your Name"
python admin\create_user.py colleague@company.com member "Colleague"
```

## 2. Install the MCP server (each team member)
```powershell
cd qa-platform\mcp_server
python -m venv .venv
.venv\Scripts\pip install -r requirements.txt
claude mcp add qa-knowledge --scope user --env DATABASE_URL="<qa_mcp_app connection string>" --env QA_TOKEN="<your personal token>" -- "$PWD\.venv\Scripts\python.exe" "$PWD\server.py"
```
Check: `claude mcp list` shows `qa-knowledge`; in Claude Code ask "get the active QA rules version".

## 3. GitHub (you do this)
```powershell
cd qa-platform
git init; git add .; git commit -m "QA platform phase 1"
git remote add origin <your repo URL>; git push -u origin main
```
Never commit `.env` or any connection string. Teammates clone, run step 2, then `git pull` for updates.

## 4. Import the rules (you run it, once, after step 1)
Check first: `python -I import_rules.py --dry-run` (prints counts, no database). Then with the OWNER string:
```powershell
pip install "psycopg[binary]"
$env:DATABASE_URL = "<owner connection string>"
python -I import_rules.py
```
It loads `seed/rules.json`, copies the skill files into the `skills` table and publishes V1.0 as the active version. Re-running never publishes twice.

## 5. Using the workflow (in Claude Code)
- Member: "add NOT LIKE support for VARCHAR, source <doc/ticket>" -> `submit_rule_change` (validated, PENDING_REVIEW). `get_my_changes` shows status.
- Admin: `get_pending_changes` -> `get_change_details <id>` (existing vs proposed, validation, impact) -> `approve_rule_change` or `reject_rule_change` (reason required) -> `publish_rule_change` (re-validates, creates V1.1 ...).
- Admin: `rollback_rule_version V1.0` publishes a NEW version equal to V1.0. Nothing is ever deleted or overwritten.
- Members calling admin tools get `forbidden` from the database itself.

## 6. Next
Review `seed/rules.json` (see its `_note`). Phase 4: the thin shared SKILL.md that calls `get_latest_rules`; Phase 5: CData JAR execution logging.
No driver support is invented: every rule needs a `source`.
