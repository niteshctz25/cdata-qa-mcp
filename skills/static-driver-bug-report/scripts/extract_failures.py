"""Read a StaticDriver_*_TestReport_*.xlsx and club identical issues.

usage: python -I extract_failures.py [report.xlsx] [out.json]
Defaults: newest StaticDriver_*.xlsx in ~/Downloads, out = %TEMP%/static_bug_groups.json
"""
import collections
import glob
import json
import os
import re
import sys

import openpyxl


def newest(dl):
    files = glob.glob(os.path.join(dl, "StaticDriver_*_TestReport_*.xlsx"))
    if not files:
        sys.exit("No StaticDriver_*_TestReport_*.xlsx found in " + dl)
    return max(files, key=os.path.getmtime)


def norm(text, names):
    """Replace literals, ids, numbers and object names so identical issues get identical text."""
    s = text or ""
    s = re.sub(r"'(?:[^']|'')*'", "'?'", s)
    s = re.sub(r"\b[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}\b", "<guid>", s)
    for n in sorted(names, key=len, reverse=True):
        if len(n) > 2:
            s = re.sub(r"\[?\b" + re.escape(n) + r"\b\]?", "<obj>", s, flags=re.I)
    s = re.sub(r"\d+(?:\.\d+)?", "N", s)
    return re.sub(r"\s+", " ", s).strip()


def main():
    dl = os.path.join(os.path.expanduser("~"), "Downloads")
    path = sys.argv[1] if len(sys.argv) > 1 else newest(dl)
    out = sys.argv[2] if len(sys.argv) > 2 else os.path.join(os.environ.get("TEMP", "."), "static_bug_groups.json")
    wb = openpyxl.load_workbook(path)
    rows = list(wb["Test Report"].iter_rows(values_only=True))
    ix = {str(h): i for i, h in enumerate(rows[0])}

    meta = {}
    if "Summary" in wb.sheetnames:
        for r in wb["Summary"].iter_rows(min_row=1, max_row=14, values_only=True):
            if r[0] and r[1]:
                meta[str(r[0])] = str(r[1])

    table = ""
    items, names = [], set()
    for r in rows[1:]:
        t = r[ix["Table/View"]]
        if t:
            table = re.sub(r"\s*\(View\)$", "", str(t))
        names.add(table)
        rec = {
            "table": table, "query": r[ix["Queries"]] or "", "status": str(r[ix["Status"]] or ""),
            "result": r[ix["Result"]] or "", "comments": r[ix["Comments"]] or "",
            "column": r[ix["Column"]] or "", "operator": r[ix["Operator"]] or "",
            "category": r[ix["Category"]] or "", "expected": r[ix["Expected Rows"]],
            "actual": r[ix["Actual Rows"]], "pushdown": r[ix["Server-side Filtering"]] or "",
            "request": r[ix["API Request"]] or "",
        }
        for c in str(rec["column"]).split(","):
            if c.strip():
                names.add(c.strip())
        items.append(rec)

    groups = collections.OrderedDict()

    def add(key, kind, rec, hint):
        g = groups.setdefault(key, {"kind": kind, "title_hint": hint, "members": []})
        g["members"].append(rec)

    for rec in items:
        cat = str(rec["category"])
        if rec["status"] != "Pass":
            if str(rec["result"]).startswith("ERROR"):
                add(("error", cat, norm(rec["result"], names)), "error", rec, "Query raised an error")
            elif cat.startswith("Integrity"):
                add(("integrity", cat, norm(rec["result"], names)), "integrity", rec, cat)
            else:
                add(("wrong-result", cat, str(rec["operator"]), norm(rec["comments"], names)),
                    "wrong-result", rec, "Incorrect result")
        elif str(rec["pushdown"]).startswith("Client-side") and rec["column"]:
            add(("pushdown", rec["table"]), "pushdown", rec,
                "Filter not pushed to the server (client-side filtering)")

    out_groups = []
    for i, (_, g) in enumerate(groups.items(), 1):
        m = g["members"]
        out_groups.append({
            "group_id": "G%02d" % i, "kind": g["kind"], "title_hint": g["title_hint"],
            "identical": len(m) > 1, "count": len(m),
            "tables": sorted({x["table"] for x in m}),
            "columns": sorted({str(x["column"]) for x in m if x["column"]}),
            "operators": sorted({str(x["operator"]) for x in m if x["operator"]}),
            "members": m[:25], "more_members": max(0, len(m) - 25),
        })
    res = {"report": path, "meta": meta, "groups": out_groups,
           "totals": {"rows": len(items), "non_pass": sum(1 for r in items if r["status"] != "Pass")}}
    with open(out, "w", encoding="utf-8") as f:
        json.dump(res, f, indent=1, default=str)

    print("Report :", path)
    print("Output :", out)
    print("Rows %d, non-pass %d, groups %d" % (len(items), res["totals"]["non_pass"], len(out_groups)))
    for g in out_groups:
        print("%s [%s] x%d tables=%s e.g. %s" % (g["group_id"], g["kind"], g["count"],
              ",".join(g["tables"][:3]), str(g["members"][0]["query"])[:90]))


main()
