package staticdriver;

import model.ColumnMetadata;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFFont;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.File;
import java.io.FileOutputStream;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * Excel report in the team's existing layout:
 *   S No. | Driver Version | Table/View | Test Case | Queries | Status | Result | Comments
 * followed by extra columns (Column, Operator, Category, Expected/Actual rows, Server-side filtering, API request).
 * Extra sheets: Summary, Objects & Columns, Failures.
 */
public class StaticReportWriter {

    public static class Meta {
        public String productName = "", driverVersion = "", driverClass = "", jar = "", rsdFolder = "";
        public List<String> excluded = List.of(), unparsable = List.of();
        public int sysOnlyCount, maxAndPairs;
    }

    private static final int MAX_CELL = 32767;
    private static final int TEST_SHEET_MAX_ROWS = 1_000_000;

    public static void write(File file, List<TableReport> reports, Meta meta) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Styles st = new Styles(wb);
            writeTestSheet(wb, st, reports, meta);
            writeSummary(wb, st, reports, meta);
            writeObjects(wb, st, reports);
            writeFailures(wb, st, reports);
            try (FileOutputStream fos = new FileOutputStream(file)) { wb.write(fos); }
        }
    }

    // ── Test Report (matches the reference sheet) ────────────────────────────

    private static void writeTestSheet(XSSFWorkbook wb, Styles st, List<TableReport> reports, Meta meta) {
        Sheet sh = wb.createSheet("Test Report");
        String[] h = {"S No.", "Driver Version", "Table/View", "Test Case", "Queries", "Status", "Result", "Comments",
                      "Column", "Operator", "Category", "Expected Rows", "Actual Rows", "Server-side Filtering", "API Request"};
        header(sh, st, h);
        int[] widths = {8, 16, 28, 14, 90, 10, 55, 60, 22, 18, 24, 14, 12, 24, 70};
        for (int i = 0; i < widths.length; i++) sh.setColumnWidth(i, 256 * widths[i]);

        int rn = 1, sno = 1;
        for (TableReport tr : reports) {
            int first = rn;
            for (TestRecord r : tr.records) {
                if (rn >= TEST_SHEET_MAX_ROWS) break;
                Row row = sh.createRow(rn++);
                cell(row, 0, sno++, st.center);
                cell(row, 1, "", st.center);
                cell(row, 2, "", st.table);
                cell(row, 3, "", st.testCase);
                cell(row, 4, r.query, st.wrap);
                Cell sc = row.createCell(5);
                sc.setCellValue(label(r.status));
                sc.setCellStyle(r.status.equals("PASS") ? st.pass : r.status.equals("WARN") ? st.warn : st.fail);
                cell(row, 6, r.result, st.wrap);
                cell(row, 7, r.comments, st.wrap);
                cell(row, 8, r.column, st.wrap);
                cell(row, 9, r.operator, st.wrap);
                cell(row, 10, r.category, st.wrap);
                if (r.expectedRows != null) cell(row, 11, r.expectedRows, st.center); else cell(row, 11, "n/a", st.center);
                if (r.actualRows != null) cell(row, 12, r.actualRows, st.center); else cell(row, 12, "error", st.center);
                cell(row, 13, r.pushdown, st.wrap);
                cell(row, 14, r.request, st.wrap);
            }
            int last = rn - 1;
            if (last >= first) {
                sh.getRow(first).getCell(1).setCellValue(meta.driverVersion);
                sh.getRow(first).getCell(2).setCellValue(tr.name() + (tr.objectType.equalsIgnoreCase("VIEW") ? " (View)" : ""));
                sh.getRow(first).getCell(3).setCellValue("SELECT");
                if (last > first) {
                    sh.addMergedRegion(new CellRangeAddress(first, last, 1, 1));
                    sh.addMergedRegion(new CellRangeAddress(first, last, 2, 2));
                    sh.addMergedRegion(new CellRangeAddress(first, last, 3, 3));
                }
            }
        }
        sh.createFreezePane(0, 1);
        sh.setAutoFilter(new CellRangeAddress(0, Math.max(1, rn - 1), 0, h.length - 1));
    }

    // ── Summary ──────────────────────────────────────────────────────────────

    private static void writeSummary(XSSFWorkbook wb, Styles st, List<TableReport> reports, Meta meta) {
        Sheet sh = wb.createSheet("Summary");
        int rn = 0;
        String[][] info = {
            {"Report generated", LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))},
            {"Driver", meta.productName},
            {"Driver version", meta.driverVersion},
            {"Driver class", meta.driverClass},
            {"Driver JAR", meta.jar},
            {"DB (RSD) folder", meta.rsdFolder},
            {"RSD-backed objects tested", String.valueOf(reports.size())},
            {"Excluded RSDs (already covered elsewhere)", meta.excluded.isEmpty() ? "none" : String.join(", ", meta.excluded)},
            {"RSDs that could not be parsed", meta.unparsable.isEmpty() ? "none" : String.join(", ", meta.unparsable)},
            {"sys_tables objects without an RSD (not tested, by design)", String.valueOf(meta.sysOnlyCount)},
            {"Scope", "Filterable + key columns (all supported operators); ONE non-filterable column per data type (= / !=)"},
            {"AND rules", "1 key: key never ANDed with another column. 2+ keys: key AND key only (no third non-key column). Non-key columns pair among themselves (max " + meta.maxAndPairs + " pairs/object)."},
            {"Negative enum tests", "Invalid picklist value must be rejected with the server's descriptive message, not just a status code"},
        };
        for (String[] kv : info) {
            Row r = sh.createRow(rn++);
            Cell k = r.createCell(0); k.setCellValue(kv[0]); k.setCellStyle(st.bold);
            Cell v = r.createCell(1); v.setCellValue(safe(kv[1])); v.setCellStyle(st.wrap);
        }
        rn++;
        String[] h = {"Object", "Type", "Baseline Rows", "Total Queries", "Pass", "Warn", "Fail", "Pass %",
                      "Server-side", "Client-side", "Partial", "Not determinable", "Baseline Error"};
        Row hr = sh.createRow(rn++);
        for (int i = 0; i < h.length; i++) { Cell c = hr.createCell(i); c.setCellValue(h[i]); c.setCellStyle(st.header); }
        long tP = 0, tW = 0, tF = 0, tT = 0;
        for (TableReport tr : reports) {
            long p = tr.count("PASS"), w = tr.count("WARN"), f = tr.count("FAIL"), t = tr.records.size();
            long sv = 0, cl = 0, pa = 0, nd = 0;
            for (TestRecord r : tr.records) {
                if (r.pushdown == null || r.pushdown.isEmpty()) continue;
                if (r.pushdown.startsWith("Server")) sv++;
                else if (r.pushdown.startsWith("Client")) cl++;
                else if (r.pushdown.startsWith("Partial")) pa++;
                else nd++;
            }
            Row r = sh.createRow(rn++);
            r.createCell(0).setCellValue(tr.name());
            r.createCell(1).setCellValue(tr.objectType);
            r.createCell(2).setCellValue(tr.baselineRows);
            r.createCell(3).setCellValue(t);
            r.createCell(4).setCellValue(p);
            r.createCell(5).setCellValue(w);
            r.createCell(6).setCellValue(f);
            r.createCell(7).setCellValue(t == 0 ? "0.0%" : String.format("%.1f%%", p * 100.0 / t));
            r.createCell(8).setCellValue(sv);
            r.createCell(9).setCellValue(cl);
            r.createCell(10).setCellValue(pa);
            r.createCell(11).setCellValue(nd);
            Cell be = r.createCell(12); be.setCellValue(safe(tr.baselineError)); be.setCellStyle(st.wrap);
            tP += p; tW += w; tF += f; tT += t;
        }
        Row tot = sh.createRow(rn++);
        Cell c0 = tot.createCell(0); c0.setCellValue("TOTAL"); c0.setCellStyle(st.bold);
        tot.createCell(3).setCellValue(tT); tot.createCell(4).setCellValue(tP);
        tot.createCell(5).setCellValue(tW); tot.createCell(6).setCellValue(tF);
        tot.createCell(7).setCellValue(tT == 0 ? "0.0%" : String.format("%.1f%%", tP * 100.0 / tT));
        sh.setColumnWidth(0, 256 * 48); sh.setColumnWidth(1, 256 * 70);
        for (int i = 2; i < 12; i++) sh.setColumnWidth(i, 256 * 14);
        sh.setColumnWidth(12, 256 * 60);
    }

    // ── Objects & Columns ────────────────────────────────────────────────────

    private static void writeObjects(XSSFWorkbook wb, Styles st, List<TableReport> reports) {
        Sheet sh = wb.createSheet("Objects & Columns");
        String[] h = {"Object", "Type", "Column", "Data Type", "Key", "Filterable", "Supported Operators", "Required", "Tested", "Role / Reason"};
        header(sh, st, h);
        int rn = 1;
        for (TableReport tr : reports) {
            for (ColumnMetadata c : tr.meta.getColumns()) {
                boolean filterable = c.isFilterable() || c.isKey();
                boolean tested = tr.testedColumns.contains(c.getName().toLowerCase());
                String role;
                if (tested && filterable) role = c.isKey() ? "Key column — full operator sweep" : "Filterable column — full operator sweep";
                else if (tested) role = "Representative non-filterable column for type '" + c.getDisplayType() + "' (= / != only)";
                else if (c.isRequired() && !c.isKey()) role = "Required column — applied as mandatory WHERE prefix on every query";
                else role = "Not tested — non-filterable; another column of type '" + c.getDisplayType() + "' represents it";
                Row r = sh.createRow(rn++);
                r.createCell(0).setCellValue(tr.name());
                r.createCell(1).setCellValue(tr.objectType);
                r.createCell(2).setCellValue(c.getName());
                r.createCell(3).setCellValue(c.getDisplayType());
                r.createCell(4).setCellValue(c.isKey() ? "Yes" : "");
                r.createCell(5).setCellValue(filterable ? "Yes" : "No");
                r.createCell(6).setCellValue(safe(c.getSupportedOperators()));
                r.createCell(7).setCellValue(c.isRequired() ? "Yes" : "");
                r.createCell(8).setCellValue(tested ? "Yes" : (c.isRequired() && !c.isKey() ? "As prefix" : "No"));
                r.createCell(9).setCellValue(role);
            }
        }
        int[] w = {30, 8, 30, 12, 6, 10, 36, 9, 10, 70};
        for (int i = 0; i < w.length; i++) sh.setColumnWidth(i, 256 * w[i]);
        sh.createFreezePane(0, 1);
        sh.setAutoFilter(new CellRangeAddress(0, Math.max(1, rn - 1), 0, h.length - 1));
    }

    // ── Failures ─────────────────────────────────────────────────────────────

    private static void writeFailures(XSSFWorkbook wb, Styles st, List<TableReport> reports) {
        Sheet sh = wb.createSheet("Failures & Warnings");
        String[] h = {"Object", "Column", "Operator", "Category", "Query", "Status", "Expected Rows", "Actual Rows",
                      "Result / Error", "Comments", "Server-side Filtering", "API Request"};
        header(sh, st, h);
        int rn = 1;
        for (TableReport tr : reports) {
            for (TestRecord r : tr.records) {
                if (r.status.equals("PASS")) continue;
                Row row = sh.createRow(rn++);
                cell(row, 0, tr.name(), st.wrap);
                cell(row, 1, r.column, st.wrap);
                cell(row, 2, r.operator, st.wrap);
                cell(row, 3, r.category, st.wrap);
                cell(row, 4, r.query, st.wrap);
                Cell sc = row.createCell(5); sc.setCellValue(label(r.status));
                sc.setCellStyle(r.status.equals("WARN") ? st.warn : st.fail);
                cell(row, 6, r.expectedRows == null ? "n/a" : String.valueOf(r.expectedRows), st.center);
                cell(row, 7, r.actualRows == null ? "error" : String.valueOf(r.actualRows), st.center);
                cell(row, 8, r.result, st.wrap);
                cell(row, 9, r.comments, st.wrap);
                cell(row, 10, r.pushdown, st.wrap);
                cell(row, 11, r.request, st.wrap);
            }
        }
        int[] w = {28, 22, 16, 24, 80, 10, 12, 12, 60, 60, 22, 60};
        for (int i = 0; i < w.length; i++) sh.setColumnWidth(i, 256 * w[i]);
        sh.createFreezePane(0, 1);
        sh.setAutoFilter(new CellRangeAddress(0, Math.max(1, rn - 1), 0, h.length - 1));
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    static String label(String status) {
        return switch (status) { case "PASS" -> "Pass"; case "WARN" -> "Warn"; default -> "Fail"; };
    }

    static void header(Sheet sh, Styles st, String[] h) {
        Row r = sh.createRow(0);
        for (int i = 0; i < h.length; i++) { Cell c = r.createCell(i); c.setCellValue(h[i]); c.setCellStyle(st.header); }
    }

    static void cell(Row row, int col, String v, CellStyle style) {
        Cell c = row.createCell(col); c.setCellValue(safe(v)); c.setCellStyle(style);
    }

    static void cell(Row row, int col, int v, CellStyle style) {
        Cell c = row.createCell(col); c.setCellValue(v); c.setCellStyle(style);
    }

    static String safe(String s) {
        if (s == null) return "";
        return s.length() <= MAX_CELL ? s : s.substring(0, MAX_CELL - 15) + "...[truncated]";
    }

    /** Styles matching the reference sheet: light-green header, peach table cell, green "Pass". */
    static class Styles {
        final XSSFCellStyle header, table, testCase, pass, warn, fail, wrap, center, bold;

        Styles(XSSFWorkbook wb) {
            header   = base(wb, rgb(0xC6, 0xE0, 0xB4), true, HorizontalAlignment.CENTER, false);
            table    = base(wb, rgb(0xFC, 0xE4, 0xD6), true, HorizontalAlignment.CENTER, true);
            testCase = base(wb, null, true, HorizontalAlignment.CENTER, true);
            pass     = base(wb, rgb(0x00, 0xB0, 0x50), true, HorizontalAlignment.CENTER, true);
            warn     = base(wb, rgb(0xFF, 0xC0, 0x00), true, HorizontalAlignment.CENTER, true);
            fail     = base(wb, rgb(0xFF, 0x50, 0x50), true, HorizontalAlignment.CENTER, true);
            wrap     = base(wb, null, false, HorizontalAlignment.LEFT, false);
            center   = base(wb, null, false, HorizontalAlignment.CENTER, true);
            bold     = base(wb, null, true, HorizontalAlignment.LEFT, false);
            wrap.setVerticalAlignment(VerticalAlignment.CENTER);
            header.setVerticalAlignment(VerticalAlignment.CENTER);
        }

        private static XSSFColor rgb(int r, int g, int b) {
            return new XSSFColor(new byte[]{(byte) r, (byte) g, (byte) b}, null);
        }

        private static XSSFCellStyle base(XSSFWorkbook wb, XSSFColor fill, boolean bold,
                                          HorizontalAlignment h, boolean vcenter) {
            XSSFCellStyle s = wb.createCellStyle();
            XSSFFont f = wb.createFont();
            f.setBold(bold);
            f.setFontHeightInPoints((short) 11);
            s.setFont(f);
            if (fill != null) { s.setFillForegroundColor(fill); s.setFillPattern(FillPatternType.SOLID_FOREGROUND); }
            s.setAlignment(h);
            s.setWrapText(true);
            s.setVerticalAlignment(vcenter ? VerticalAlignment.CENTER : VerticalAlignment.TOP);
            s.setBorderBottom(BorderStyle.THIN); s.setBorderTop(BorderStyle.THIN);
            s.setBorderLeft(BorderStyle.THIN);   s.setBorderRight(BorderStyle.THIN);
            s.setBottomBorderColor(IndexedColors.GREY_25_PERCENT.getIndex());
            s.setTopBorderColor(IndexedColors.GREY_25_PERCENT.getIndex());
            s.setLeftBorderColor(IndexedColors.GREY_25_PERCENT.getIndex());
            s.setRightBorderColor(IndexedColors.GREY_25_PERCENT.getIndex());
            return s;
        }
    }
}
