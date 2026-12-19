"""Build the bug document (.docx) from a bugs JSON written by Claude.

usage: python -I build_bug_doc.py bugs.json [out_dir]
Output: <out_dir or ~/Downloads>/<Provider>_Bugs_<yyyyMMdd_HHmmss>.docx

bugs.json schema:
{ "provider": "Marketo", "build": "26.0.9788.0",
  "bugs": [ { "id": "BUG-01", "group": "identical" | "individual",
      "title": "Marketo: ... .",
      "intro": "How it was found (1-3 sentences)",
      "environment": ["..."],
      "queries": [ {"sql": "...", "result": "...", "expected": "..."} ],
      "expected": "...", "actual": "...",
      "request": "...", "response": "...",              (optional)
      "not_affected": ["..."],                           (optional)
      "affected": ["Table.Column (operator)", "..."],    (every clubbed item)
      "root_cause": ["bullet", "..."],
      "patch": "Provider_BUG-01.patch",
      "verified": "yes" | "partial" | "no" | "not attempted",
      "fix": [ {"file": "ProviderX/src/.../File.java", "description": "...", "code": "..."} ] } ] }
"""
import datetime
import json
import os
import sys

from docx import Document
from docx.enum.text import WD_BREAK
from docx.oxml import OxmlElement
from docx.oxml.ns import qn
from docx.shared import Pt


def shade_paragraph(p, hexcolor):
    pr = p._p.get_or_add_pPr()
    shd = OxmlElement("w:shd")
    shd.set(qn("w:val"), "clear")
    shd.set(qn("w:color"), "auto")
    shd.set(qn("w:fill"), hexcolor)
    pr.append(shd)


def code(doc, text):
    for line in str(text).split("\n"):
        p = doc.add_paragraph()
        p.paragraph_format.space_after = Pt(0)
        r = p.add_run(line if line else " ")
        r.font.name = "Consolas"
        r.font.size = Pt(9)
        shade_paragraph(p, "F2F2F2")
    doc.add_paragraph()


def bullets(doc, items):
    for it in items:
        doc.add_paragraph(str(it), style="List Bullet")


def label(doc, text):
    doc.add_paragraph().add_run(text).bold = True


def main():
    src = sys.argv[1]
    outdir = sys.argv[2] if len(sys.argv) > 2 else os.path.join(os.path.expanduser("~"), "Downloads")
    data = json.load(open(src, encoding="utf-8"))
    prov = data.get("provider", "Driver")

    doc = Document()
    doc.styles["Normal"].font.name = "Calibri"
    doc.styles["Normal"].font.size = Pt(10.5)
    doc.add_heading("%s - Static Driver Test: Bug Report" % prov, 0)
    doc.add_paragraph("Checked with build: %s" % data.get("build", "n/a"))
    doc.add_paragraph("Generated: %s" % datetime.datetime.now().strftime("%Y-%m-%d %H:%M"))

    bugs = data.get("bugs", [])
    ident = [b for b in bugs if b.get("group") == "identical"]
    indiv = [b for b in bugs if b.get("group") != "identical"]

    doc.add_heading("Overview", 1)
    t = doc.add_table(rows=1, cols=5)
    t.style = "Light Grid Accent 1"
    for i, h in enumerate(["ID", "Type", "Title", "Affected items", "Fix verified"]):
        t.rows[0].cells[i].text = h
    for b in ident + indiv:
        c = t.add_row().cells
        c[0].text = b.get("id", "")
        c[1].text = "Identical issues (clubbed)" if b.get("group") == "identical" else "Individual"
        c[2].text = b.get("title", "")
        c[3].text = str(len(b.get("affected", [])) or 1)
        c[4].text = str(b.get("verified", "not attempted"))
    doc.add_paragraph()

    def section(title, lst):
        if not lst:
            return
        doc.add_heading(title, 1)
        for b in lst:
            doc.add_heading("%s: %s" % (b.get("id", ""), b.get("title", "")), 2)
            if b.get("intro"):
                doc.add_paragraph(b["intro"])
            if b.get("environment"):
                label(doc, "Environment")
                bullets(doc, b["environment"])
            for n, q in enumerate(b.get("queries", []), 1):
                label(doc, "Executed Query %d:" % n)
                code(doc, q.get("sql", ""))
                if q.get("result"):
                    p = doc.add_paragraph()
                    p.add_run("Result: ").bold = True
                    p.add_run(str(q["result"]))
                if q.get("expected"):
                    p = doc.add_paragraph()
                    p.add_run("Expected: ").bold = True
                    p.add_run(str(q["expected"]))
            if b.get("expected"):
                label(doc, "Expected result")
                doc.add_paragraph(b["expected"])
            if b.get("actual"):
                label(doc, "Actual result")
                doc.add_paragraph(b["actual"])
            if b.get("request") or b.get("response"):
                label(doc, "API request and response")
                if b.get("request"):
                    doc.add_paragraph("Request:")
                    code(doc, b["request"])
                if b.get("response"):
                    doc.add_paragraph("Response:")
                    code(doc, b["response"])
            if b.get("not_affected"):
                label(doc, "Not affected")
                bullets(doc, b["not_affected"])
            if b.get("affected"):
                label(doc, "All affected objects / queries (%d)" % len(b["affected"]))
                bullets(doc, b["affected"])
            if b.get("root_cause"):
                label(doc, "Root cause")
                bullets(doc, b["root_cause"])
            if b.get("fix"):
                label(doc, "Proposed fix")
                for f in b["fix"]:
                    p = doc.add_paragraph()
                    p.add_run("File: ").bold = True
                    p.add_run(str(f.get("file", "")))
                    if f.get("description"):
                        doc.add_paragraph(f["description"])
                    if f.get("code"):
                        code(doc, f["code"])
            if b.get("patch"):
                p = doc.add_paragraph()
                p.add_run("Patch file: ").bold = True
                p.add_run(str(b["patch"]))
            doc.add_paragraph().add_run().add_break(WD_BREAK.PAGE)

    section("A. Identical issues (clubbed together)", ident)
    section("B. Individual issues", indiv)

    os.makedirs(outdir, exist_ok=True)
    out = os.path.join(outdir, "%s_Bugs_%s.docx" % (prov.replace(" ", ""),
                                                      datetime.datetime.now().strftime("%Y%m%d_%H%M%S")))
    doc.save(out)
    print("DOC", out)


main()
