package staticdriver;

import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.File;
import java.io.FileOutputStream;
import java.util.*;

/**
 * ONE workbook, four sheets, in the team's reference layout
 * (S No. | Driver Version | Table/View | Test Case | Queries | Status | Result | Comments):
 *   1. CRUD Operations           SELECT / INSERT / UPDATE / DELETE grouped per object
 *   2. Stored Procedures
 *   3. Authentication
 *   4. Driver-Specific Properties
 * Comments hold the API analysis (endpoint, where the filter ran, query slicing, request count, expected vs actual).
 * CRUD / procedures add API Request and Server/Client-side columns after Comments.
 */
public class ConsolidatedReportWriter {

    public static class Data {
        public String driverVersion = "";
        public List<TableReport> selects = new ArrayList<>();
        public List<TestRecord> cud = new ArrayList<>();
        public List<TestRecord> procs = new ArrayList<>();
        public List<TestRecord> auth = new ArrayList<>();
        public List<TestRecord> props = new ArrayList<>();
        public List<TestRecord> functions = new ArrayList<>();
        public List<TestRecord> dataModel = new ArrayList<>();
    }

    private static final String[] OPS = {"SELECT", "INSERT", "UPDATE", "DELETE"};

    public static void write(File file, Data d) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            StaticReportWriter.Styles st = new StaticReportWriter.Styles(wb);
            crud(wb, st, d);
            simple(wb, st, "Stored Procedures", "Stored Procedure", d.procs, d.driverVersion, true);
            simple(wb, st, "Authentication", "Property / Scenario", d.auth, d.driverVersion, false);
            simple(wb, st, "Driver-Specific Properties", "Property", d.props, d.driverVersion, false);
            if (!d.dataModel.isEmpty()) simple(wb, st, "Data Model", "Table/View/Procedure", d.dataModel, d.driverVersion, false);
            if (!d.functions.isEmpty()) functions(wb, st, d.functions, d.driverVersion);
            try (FileOutputStream fos = new FileOutputStream(file)) { wb.write(fos); }
        }
    }

    // ── comments = API analysis ──────────────────────────────────────────────

    static String comments(TestRecord r) {
        String c = r.comments == null ? "" : r.comments.trim();
        if (c.startsWith("API analysis")) return c;
        String req = r.request == null ? "" : r.request.trim();
        if (req.isEmpty()) return c;
        String[] parts = req.split("\\n\\n");
        String api = "API analysis: " + FilterAnalysis.firstLine(parts[0]) + (parts.length > 1 ? "  (+" + (parts.length - 1) + " more request(s))" : "") + ".";
        return c.isEmpty() ? api : api + " | " + c;
    }

    static CellStyle statusStyle(StaticReportWriter.Styles st, String s) {
        return s.equals("PASS") ? st.pass : s.equals("WARN") ? st.warn : st.fail;
    }

    // ── 1. CRUD Operations ───────────────────────────────────────────────────

    static class Row2 { String op; TestRecord r; }

    private static void crud(XSSFWorkbook wb, StaticReportWriter.Styles st, Data d) {
        Sheet sh = wb.createSheet("CRUD Operations");
        String[] h = {"S No.", "Driver Version", "Table/View", "Test Case", "Queries", "Status", "Result", "Comments",
                      "API Request", "Server-side / Client-side Filtering", "Column", "Operator", "Category", "Expected Rows", "Actual Rows", "AI Comments"};
        StaticReportWriter.header(sh, st, h);
        int[] w = {8, 16, 28, 14, 90, 10, 50, 80, 70, 26, 22, 18, 26, 14, 12, 80};
        for (int i = 0; i < w.length; i++) sh.setColumnWidth(i, 256 * w[i]);

        LinkedHashMap<String, String> type = new LinkedHashMap<>();
        LinkedHashMap<String, List<Row2>> byObj = new LinkedHashMap<>();
        for (TableReport tr : d.selects) {
            type.put(tr.name(), tr.objectType);
            List<Row2> l = byObj.computeIfAbsent(tr.name(), k -> new ArrayList<>());
            for (TestRecord r : tr.records) { Row2 x = new Row2(); x.op = "SELECT"; x.r = r; l.add(x); }
        }
        String lastOp = "SELECT";
        for (TestRecord r : d.cud) {
            List<Row2> l = byObj.computeIfAbsent(r.object, k -> new ArrayList<>());
            String op = r.operation == null || r.operation.isEmpty() ? "SELECT" : r.operation.toUpperCase();
            if (r.category.equals("Read-back") || r.category.equals("Runner")) op = lastOp;
            else lastOp = op;
            if (!Arrays.asList(OPS).contains(op)) op = "SELECT";
            Row2 x = new Row2(); x.op = op; x.r = r; l.add(x);
        }

        int rn = 1, sno = 1;
        for (Map.Entry<String, List<Row2>> e : byObj.entrySet()) {
            int first = rn;
            for (String op : OPS) {
                int opFirst = rn;
                for (Row2 x : e.getValue()) {
                    if (!x.op.equals(op)) continue;
                    TestRecord r = x.r;
                    Row row = sh.createRow(rn++);
                    StaticReportWriter.cell(row, 0, sno++, st.center);
                    StaticReportWriter.cell(row, 1, "", st.center);
                    StaticReportWriter.cell(row, 2, "", st.table);
                    StaticReportWriter.cell(row, 3, "", st.testCase);
                    StaticReportWriter.cell(row, 4, r.query, st.wrap);
                    Cell sc = row.createCell(5);
                    sc.setCellValue(StaticReportWriter.label(r.status)); sc.setCellStyle(statusStyle(st, r.status));
                    StaticReportWriter.cell(row, 6, r.result, st.wrap);
                    StaticReportWriter.cell(row, 7, comments(r), st.wrap);
                    StaticReportWriter.cell(row, 8, r.request, st.wrap);
                    StaticReportWriter.cell(row, 9, r.pushdown, st.wrap);
                    StaticReportWriter.cell(row, 10, r.column.isEmpty() ? r.testCase : r.column, st.wrap);
                    StaticReportWriter.cell(row, 11, r.operator, st.wrap);
                    StaticReportWriter.cell(row, 12, r.category, st.wrap);
                    if (r.expectedRows != null) StaticReportWriter.cell(row, 13, r.expectedRows, st.center); else StaticReportWriter.cell(row, 13, "n/a", st.center);
                    if (r.actualRows != null) StaticReportWriter.cell(row, 14, r.actualRows, st.center); else StaticReportWriter.cell(row, 14, r.error == null || r.error.isEmpty() ? "" : "error", st.center);
                    StaticReportWriter.cell(row, 15, r.aiComment, st.wrap);
                }
                if (rn > opFirst) {
                    sh.getRow(opFirst).getCell(3).setCellValue(op);
                    if (rn - 1 > opFirst) sh.addMergedRegion(new CellRangeAddress(opFirst, rn - 1, 3, 3));
                }
            }
            if (rn > first) {
                String t = type.getOrDefault(e.getKey(), "TABLE");
                sh.getRow(first).getCell(1).setCellValue(d.driverVersion);
                sh.getRow(first).getCell(2).setCellValue(e.getKey() + ("VIEW".equalsIgnoreCase(t) ? " (View)" : ""));
                if (rn - 1 > first) {
                    sh.addMergedRegion(new CellRangeAddress(first, rn - 1, 1, 1));
                    sh.addMergedRegion(new CellRangeAddress(first, rn - 1, 2, 2));
                }
            }
        }
        sh.createFreezePane(0, 1);
        sh.setAutoFilter(new CellRangeAddress(0, Math.max(1, rn - 1), 0, h.length - 1));
    }

    // ── 2-4. Procedures / Authentication / Properties ────────────────────────

    private static void simple(XSSFWorkbook wb, StaticReportWriter.Styles st, String name, String objHeader,
                               List<TestRecord> recs, String version, boolean apiCol) {
        Sheet sh = wb.createSheet(name);
        String[] h = {"S No.", "Driver Version", objHeader, "Test Case", "Queries", "Status", "Result", "Comments", "API Request"};
        StaticReportWriter.header(sh, st, h);
        int[] w = {8, 16, 28, 40, 80, 10, 50, 80, 70};
        for (int i = 0; i < w.length; i++) sh.setColumnWidth(i, 256 * w[i]);
        LinkedHashMap<String, List<TestRecord>> by = new LinkedHashMap<>();
        for (TestRecord r : recs) by.computeIfAbsent(r.object, k -> new ArrayList<>()).add(r);
        int rn = 1, sno = 1;
        for (Map.Entry<String, List<TestRecord>> e : by.entrySet()) {
            int first = rn;
            for (TestRecord r : e.getValue()) {
                Row row = sh.createRow(rn++);
                StaticReportWriter.cell(row, 0, sno++, st.center);
                StaticReportWriter.cell(row, 1, "", st.center);
                StaticReportWriter.cell(row, 2, "", st.table);
                String tc = (r.category == null || r.category.isEmpty() ? "" : r.category + ": ") + r.testCase;
                StaticReportWriter.cell(row, 3, tc, st.testCase);
                StaticReportWriter.cell(row, 4, r.query, st.wrap);
                Cell sc = row.createCell(5);
                sc.setCellValue(StaticReportWriter.label(r.status)); sc.setCellStyle(statusStyle(st, r.status));
                StaticReportWriter.cell(row, 6, r.result, st.wrap);
                StaticReportWriter.cell(row, 7, comments(r), st.wrap);
                StaticReportWriter.cell(row, 8, r.request, st.wrap);
            }
            sh.getRow(first).getCell(1).setCellValue(version);
            sh.getRow(first).getCell(2).setCellValue(e.getKey());
            if (rn - 1 > first) {
                sh.addMergedRegion(new CellRangeAddress(first, rn - 1, 1, 1));
                sh.addMergedRegion(new CellRangeAddress(first, rn - 1, 2, 2));
            }
        }
        sh.createFreezePane(0, 1);
        sh.setAutoFilter(new CellRangeAddress(0, Math.max(1, rn - 1), 0, h.length - 1));
    }

    // ── 5. Functions (SQL engine; run once, not per object) ──────────────────

    private static void functions(XSSFWorkbook wb, StaticReportWriter.Styles st, List<TestRecord> recs, String version) {
        Sheet sh = wb.createSheet("Functions");
        String[] h = {"S No.", "Driver Version", "Group", "Test Case", "Queries", "Status", "Result", "Comments", "API Request", "Jira / Reference", "AI Comments"};
        StaticReportWriter.header(sh, st, h);
        int[] w = {8, 16, 22, 46, 90, 10, 40, 80, 50, 24, 80};
        for (int i = 0; i < w.length; i++) sh.setColumnWidth(i, 256 * w[i]);
        int rn = 1, sno = 1;
        String lastGroup = null; int first = 1;
        for (TestRecord r : recs) {
            Row row = sh.createRow(rn++);
            StaticReportWriter.cell(row, 0, sno++, st.center);
            StaticReportWriter.cell(row, 1, version, st.center);
            StaticReportWriter.cell(row, 2, r.category, st.table);
            StaticReportWriter.cell(row, 3, r.testCase, st.testCase);
            StaticReportWriter.cell(row, 4, r.query, st.wrap);
            Cell sc = row.createCell(5);
            sc.setCellValue(StaticReportWriter.label(r.status)); sc.setCellStyle(statusStyle(st, r.status));
            StaticReportWriter.cell(row, 6, r.result, st.wrap);
            StaticReportWriter.cell(row, 7, r.comments, st.wrap);
            StaticReportWriter.cell(row, 8, r.request, st.wrap);
            StaticReportWriter.cell(row, 9, r.operator, st.wrap);
            StaticReportWriter.cell(row, 10, r.aiComment, st.wrap);
        }
        sh.createFreezePane(0, 1);
        sh.setAutoFilter(new CellRangeAddress(0, Math.max(1, rn - 1), 0, h.length - 1));
    }
}
