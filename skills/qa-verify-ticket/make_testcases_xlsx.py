"""Build the QA test-case workbook: one sheet per driver, plain flat table, no section rows.
Usage: python make_testcases_xlsx.py <spec.json> <out.xlsx>
spec.json = {"old": "26.0.9770.0", "new": "26.0.9832.0",
             "sheets": {"CSV": [{"query": "...", "prop": "RowSetBuffer=Disk", "heap": "4 GB", "old": "...", "new": "PASS"}, ...], "Avro": [...]}}
prop and heap are optional: leave "" when the row was not tested with them. Only list what was really executed on that driver.
old_log / new_log are optional: the normalised query (or request) the driver logged for that row (Logfile=...;Verbosity=2).
Columns: # | Query | Property used | JVM heap | Old <build> | Old log | New <build> | New log.
Result cells are coloured: green = starts with PASS, red = starts with FAIL (or an unexpected ERROR), yellow = everything else (WARN, INFO, OBSERVATION, By design, NOT TESTED, '<error> (expected)').
Optional per-row 'api' key adds an 'API Request (URL + body)' column at the end (URL and request body only, no headers, no tokens).
Heap column is dropped if no row uses it; the two log columns are dropped if no row has one. Each log column sits right next to its result."""
import json, sys
from openpyxl import Workbook
from openpyxl.styles import Font, Alignment, PatternFill
from openpyxl.utils import get_column_letter
GREEN = PatternFill('solid', fgColor='C6EFCE'); RED = PatternFill('solid', fgColor='FFC7CE'); YELLOW = PatternFill('solid', fgColor='FFEB9C')
def colour(text):
    t = str(text or '').strip().upper()
    if not t: return PatternFill()
    if t.startswith('PASS'): return GREEN
    if t.startswith('FAIL') or (t.startswith('ERROR') and 'EXPECTED' not in t): return RED
    return YELLOW
spec = json.load(open(sys.argv[1], encoding='utf-8')); wb = Workbook(); wb.remove(wb.active)
for name, rows in spec['sheets'].items():
    ws = wb.create_sheet(name); api = any(r.get('api') for r in rows); heap = any(r.get('heap') for r in rows); logs = any(r.get('old_log') or r.get('new_log') for r in rows)
    head = ['#', 'Query', 'Property used'] + (['JVM heap'] if heap else []) + [f"Old {spec['old']}"] + (['Old log (normalised query)'] if logs else []) + [f"New {spec['new']}"] + (['New log (normalised query)'] if logs else []) + (['API Request (URL + body)'] if api else [])
    ws.append(head)
    for c in ws[1]: c.font = Font(bold=True)
    widths = [5, 70, 20] + ([10] if heap else []) + [34] + ([60] if logs else []) + [34] + ([60] if logs else []) + ([110] if api else [])
    resc = [head.index(f"Old {spec['old']}"), head.index(f"New {spec['new']}")]
    for i, r in enumerate(rows, 1):
        row = [i, r['query'], r.get('prop', '')] + ([r.get('heap', '')] if heap else []) + [r['old']] + ([r.get('old_log', '')] if logs else []) + [r['new']] + ([r.get('new_log', '')] if logs else []) + ([r.get('api', '')] if api else [])
        ws.append(row)
        for ci in resc: ws.cell(row=ws.max_row, column=ci + 1).fill = colour(row[ci])
    for idx, w in enumerate(widths, 1): ws.column_dimensions[get_column_letter(idx)].width = w
    for row in ws.iter_rows(min_row=2):
        for c in row: c.alignment = Alignment(wrap_text=True, vertical='top')
    ws.freeze_panes = 'A2'
wb.save(sys.argv[2]); print('saved', sys.argv[2])
