package export;

import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFFont;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import paging.PaginationJob;
import paging.PaginationJob.Result;

import java.io.File;
import java.io.FileOutputStream;
import java.util.*;

/** Excel report for a pagination run: results, summary (incl. what was NOT covered), failures, not-tested list. */
public class PaginationExporter {

    private static final int MAX_CELL = 32767;

    public static void export(File file, PaginationJob job) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            XSSFCellStyle head = style(wb, rgb(0xC6, 0xE0, 0xB4), true, HorizontalAlignment.CENTER);
            XSSFCellStyle wrap = style(wb, null, false, HorizontalAlignment.LEFT);
            XSSFCellStyle ctr = style(wb, null, false, HorizontalAlignment.CENTER);
            XSSFCellStyle bold = style(wb, null, true, HorizontalAlignment.LEFT);
            Map<String, XSSFCellStyle> st = new HashMap<>();
            st.put("Pass", style(wb, rgb(0x00, 0xB0, 0x50), true, HorizontalAlignment.CENTER));
            st.put("Pass (derived view)", style(wb, rgb(0x92, 0xD0, 0x50), true, HorizontalAlignment.CENTER));
            st.put("Pass (paging not exercised)", style(wb, rgb(0xB4, 0xE5, 0xA2), true, HorizontalAlignment.CENTER));
            st.put("Fail", style(wb, rgb(0xFF, 0x50, 0x50), true, HorizontalAlignment.CENTER));
            st.put("Not tested", style(wb, rgb(0xBF, 0xBF, 0xBF), true, HorizontalAlignment.CENTER));

            // ── Results ──────────────────────────────────────────────────────
            Sheet sh = wb.createSheet("Pagination Results");
            String[] h = {"S No.", "Table/View", "Query", "PageSize", "Status", "Expected Rows", "Returned Rows",
                          "Expected per_page", "Observed per_page", "Expected Requests", "Observed Requests", "Cursor Requests", "Notes"};
            header(sh, head, h);
            int rn = 1;
            for (Result r : job.results) {
                Row row = sh.createRow(rn);
                num(row, 0, rn, ctr);
                txt(row, 1, r.object + ("VIEW".equalsIgnoreCase(r.objectType) ? " (View)" : ""), wrap);
                txt(row, 2, r.query, wrap);
                txt(row, 3, r.pageSize > 0 ? String.valueOf(r.pageSize) : "", ctr);
                Cell sc = row.createCell(4); sc.setCellValue(r.status); sc.setCellStyle(st.getOrDefault(r.status, ctr));
                txt(row, 5, r.expectedRows, ctr); txt(row, 6, r.returnedRows, ctr);
                txt(row, 7, r.expectedPerPage, ctr); txt(row, 8, r.observedPerPage, ctr);
                txt(row, 9, r.expectedRequests, ctr); txt(row, 10, r.observedRequests, ctr); txt(row, 11, r.cursorRequests, ctr);
                txt(row, 12, r.notes, wrap);
                rn++;
            }
            int[] w = {7, 28, 70, 10, 24, 12, 12, 12, 16, 12, 12, 12, 80};
            for (int i = 0; i < w.length; i++) sh.setColumnWidth(i, 256 * w[i]);
            sh.createFreezePane(0, 1);
            sh.setAutoFilter(new CellRangeAddress(0, Math.max(1, rn - 1), 0, h.length - 1));

            // ── Summary ──────────────────────────────────────────────────────
            Sheet sm = wb.createSheet("Summary");
            int r0 = 0;
            r0 = kv(sm, r0, "Driver version", job.driverVersion, bold, wrap);
            r0 = kv(sm, r0, "PageSizes tested", job.config.pageSizes.toString(), bold, wrap);
            r0 = kv(sm, r0, "Small PageSize (objects that fit in one page)", String.valueOf(job.config.smallPageSize), bold, wrap);
            r0 = kv(sm, r0, "Big PageSize (objects larger than a page)", job.config.bigPageSize > 0 ? String.valueOf(job.config.bigPageSize) : "off", bold, wrap);
            r0 = kv(sm, r0, "Derived/flattened views (request counts not enforced)", job.config.derivedViews.isEmpty() ? "none" : String.join(", ", job.config.derivedViews), bold, wrap);
            r0 = kv(sm, r0, "Objects selected", String.valueOf(job.total()), bold, wrap);
            r0 = kv(sm, r0, "Method", "Read-only SELECTs. Every query ran on a NEW connection with its OWN log file (closed before the log was read) so request counts are exact. Reference = two full SELECT * fetches; columns that differ between them are excluded as volatile.", bold, wrap);
            r0++;
            for (String s : new String[]{"Pass", "Pass (derived view)", "Pass (paging not exercised)", "Fail", "Not tested"}) {
                Row row = sm.createRow(r0++);
                Cell a = row.createCell(0); a.setCellValue(s); a.setCellStyle(st.get(s));
                row.createCell(1).setCellValue(job.count(s));
            }
            r0++;
            Row ph = sm.createRow(r0++);
            String[] ph1 = {"Object", "Rows (N)", "Queries", "Pass*", "Fail", "Not tested"};
            for (int i = 0; i < ph1.length; i++) { Cell c = ph.createCell(i); c.setCellValue(ph1[i]); c.setCellStyle(head); }
            Map<String, long[]> per = new LinkedHashMap<>();
            Map<String, String> rowsN = new HashMap<>();
            for (Result r : job.results) {
                long[] a = per.computeIfAbsent(r.object, k -> new long[4]);
                a[0]++;
                if (r.status.startsWith("Pass")) a[1]++; else if (r.status.equals("Fail")) a[2]++; else a[3]++;
                if (r.query.startsWith("SELECT * FROM") && !r.expectedRows.isEmpty()) rowsN.putIfAbsent(r.object, r.expectedRows);
            }
            for (Map.Entry<String, long[]> e : per.entrySet()) {
                Row row = sm.createRow(r0++);
                row.createCell(0).setCellValue(e.getKey());
                row.createCell(1).setCellValue(rowsN.getOrDefault(e.getKey(), ""));
                row.createCell(2).setCellValue(e.getValue()[0]);
                row.createCell(3).setCellValue(e.getValue()[1]);
                row.createCell(4).setCellValue(e.getValue()[2]);
                row.createCell(5).setCellValue(e.getValue()[3]);
            }
            r0++;
            r0 = kv(sm, r0, "NOT covered", "Objects listed on the 'Not tested' sheet; objects with 0 rows (paging not exercised); "
                    + "request/per_page checks are skipped for a query when the driver log held no HTTP request; "
                    + "ORDER BY is only verified on fully-populated numeric/datetime columns; "
                    + "WHERE+LIMIT uses one equality filter. Never read this report as 'everything works' without that list.", bold, wrap);
            sm.setColumnWidth(0, 256 * 52); sm.setColumnWidth(1, 256 * 100);
            for (int i = 2; i < 6; i++) sm.setColumnWidth(i, 256 * 14);

            // ── Failures (with log lines) ────────────────────────────────────
            Sheet fl = wb.createSheet("Failures");
            String[] fh = {"Table/View", "Query", "PageSize", "Expected Rows", "Returned Rows", "Expected per_page", "Observed per_page", "Notes", "Request log lines (redacted)"};
            header(fl, head, fh);
            int fr = 1;
            for (Result r : job.results) {
                if (!r.status.equals("Fail")) continue;
                Row row = fl.createRow(fr++);
                txt(row, 0, r.object, wrap); txt(row, 1, r.query, wrap);
                txt(row, 2, r.pageSize > 0 ? String.valueOf(r.pageSize) : "", ctr);
                txt(row, 3, r.expectedRows, ctr); txt(row, 4, r.returnedRows, ctr);
                txt(row, 5, r.expectedPerPage, ctr); txt(row, 6, r.observedPerPage, ctr);
                txt(row, 7, r.notes, wrap); txt(row, 8, r.requestLog, wrap);
            }
            int[] fw = {28, 70, 10, 12, 12, 12, 14, 70, 90};
            for (int i = 0; i < fw.length; i++) fl.setColumnWidth(i, 256 * fw[i]);

            // ── Not tested ───────────────────────────────────────────────────
            Sheet nt = wb.createSheet("Not tested");
            header(nt, head, new String[]{"Table/View", "Query", "PageSize", "Reason"});
            int nr = 1;
            Set<String> seen = new HashSet<>();
            for (Result r : job.results) {
                if (!r.status.equals("Not tested")) continue;
                if (!seen.add(r.object + "|" + r.query + "|" + r.notes)) continue;
                Row row = nt.createRow(nr++);
                txt(row, 0, r.object, wrap); txt(row, 1, r.query, wrap);
                txt(row, 2, r.pageSize > 0 ? String.valueOf(r.pageSize) : "", ctr); txt(row, 3, r.notes, wrap);
            }
            nt.setColumnWidth(0, 256 * 32); nt.setColumnWidth(1, 256 * 70); nt.setColumnWidth(2, 256 * 10); nt.setColumnWidth(3, 256 * 100);

            try (FileOutputStream fos = new FileOutputStream(file)) { wb.write(fos); }
        }
    }

    private static int kv(Sheet sh, int rn, String k, String v, CellStyle ks, CellStyle vs) {
        Row r = sh.createRow(rn);
        Cell a = r.createCell(0); a.setCellValue(k); a.setCellStyle(ks);
        Cell b = r.createCell(1); b.setCellValue(safe(v)); b.setCellStyle(vs);
        return rn + 1;
    }

    private static void header(Sheet sh, CellStyle s, String[] h) {
        Row r = sh.createRow(0);
        for (int i = 0; i < h.length; i++) { Cell c = r.createCell(i); c.setCellValue(h[i]); c.setCellStyle(s); }
    }

    private static void txt(Row r, int i, String v, CellStyle s) { Cell c = r.createCell(i); c.setCellValue(safe(v)); c.setCellStyle(s); }
    private static void num(Row r, int i, int v, CellStyle s) { Cell c = r.createCell(i); c.setCellValue(v); c.setCellStyle(s); }

    private static String safe(String s) {
        if (s == null) return "";
        return s.length() <= MAX_CELL ? s : s.substring(0, MAX_CELL - 15) + "...[truncated]";
    }

    private static XSSFColor rgb(int r, int g, int b) { return new XSSFColor(new byte[]{(byte) r, (byte) g, (byte) b}, null); }

    private static XSSFCellStyle style(XSSFWorkbook wb, XSSFColor fill, boolean bold, HorizontalAlignment h) {
        XSSFCellStyle s = wb.createCellStyle();
        XSSFFont f = wb.createFont(); f.setBold(bold); s.setFont(f);
        if (fill != null) { s.setFillForegroundColor(fill); s.setFillPattern(FillPatternType.SOLID_FOREGROUND); }
        s.setAlignment(h); s.setWrapText(true); s.setVerticalAlignment(VerticalAlignment.CENTER);
        s.setBorderBottom(BorderStyle.THIN); s.setBorderTop(BorderStyle.THIN);
        s.setBorderLeft(BorderStyle.THIN); s.setBorderRight(BorderStyle.THIN);
        return s;
    }
}
