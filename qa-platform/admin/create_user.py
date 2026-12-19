"""Owner-only: create or rotate a team member's personal token. Run with the OWNER DATABASE_URL.
  python admin/create_user.py someone@company.com member|qa_admin "Display Name"
The token is printed ONCE and only its sha256 is stored. Give it to that person privately (it is their QA_TOKEN)."""
import hashlib
import os
import secrets
import sys


def main():
    if len(sys.argv) < 3 or sys.argv[2] not in ("member", "qa_admin"):
        sys.exit("usage: create_user.py <email> member|qa_admin [display name]")
    import psycopg
    email, role = sys.argv[1], sys.argv[2]
    name = sys.argv[3] if len(sys.argv) > 3 else email
    url = os.environ.get("DATABASE_URL") or sys.exit("Set DATABASE_URL to the OWNER connection string.")
    token = secrets.token_urlsafe(32)
    h = hashlib.sha256(token.encode("utf-8")).hexdigest()
    with psycopg.connect(url) as conn, conn.cursor() as cur:
        cur.execute("""INSERT INTO users(email,display_name,role,token_hash,active) VALUES (%s,%s,%s,%s,TRUE)
                       ON CONFLICT (email) DO UPDATE SET role=EXCLUDED.role, token_hash=EXCLUDED.token_hash, active=TRUE""",
                    (email, name, role, h))
        conn.commit()
    print(f"{email} ({role}) token - shown once:\n{token}")


if __name__ == "__main__":
    main()
