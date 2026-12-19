package export;

import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.File;
import java.io.FileOutputStream;
import java.util.List;
import java.util.Map;

public class ExcelExporter {

    public static void exportToExcel(File file, String tableName, List<String> queries,
                                     List<String[]> columnInfo) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            CellStyle headerStyle = createHeaderStyle(wb);
            CellStyle altRowStyle = createAltRowStyle(wb);

            // Sheet 1: Columns Info
            Sheet colSheet = wb.createSheet("Columns - " + truncate(tableName, 20));
            Row header = colSheet.createRow(0);
            String[] colHeaders = {"Column Name", "Data Type", "Filterable", "Key", "Mirror", "PseudoColumn", "ReadOnly"};
            for (int i = 0; i < colHeaders.length; i++) {
                Cell c = header.createCell(i);
                c.setCellValue(colHeaders[i]);
                c.setCellStyle(headerStyle);
            }
            for (int r = 0; r < columnInfo.size(); r++) {
                Row row = colSheet.createRow(r + 1);
                String[] info = columnInfo.get(r);
                for (int c = 0; c < info.length; c++) {
                    Cell cell = row.createCell(c);
                    cell.setCellValue(info[c]);
                    if (r % 2 == 1) cell.setCellStyle(altRowStyle);
                }
            }
            for (int i = 0; i < colHeaders.length; i++) colSheet.autoSizeColumn(i);

            // Sheet 2: Queries
            Sheet qSheet = wb.createSheet("Queries - " + truncate(tableName, 20));
            Row qHeader = qSheet.createRow(0);
            Cell h1 = qHeader.createCell(0); h1.setCellValue("#"); h1.setCellStyle(headerStyle);
            Cell h2 = qHeader.createCell(1); h2.setCellValue("SQL Query"); h2.setCellStyle(headerStyle);
            int rowNum = 1, queryNum = 1;
            for (String q : queries) {
                if (q.isEmpty() || q.startsWith("--")) continue;
                Row row = qSheet.createRow(rowNum);
                Cell c1 = row.createCell(0); c1.setCellValue(queryNum++);
                Cell c2 = row.createCell(1); c2.setCellValue(safe(q));
                if (rowNum % 2 == 0) { c1.setCellStyle(altRowStyle); c2.setCellStyle(altRowStyle); }
                rowNum++;
            }
            qSheet.autoSizeColumn(0);
            qSheet.setColumnWidth(1, 256 * 120);

            try (FileOutputStream fos = new FileOutputStream(file)) {
                wb.write(fos);
            }
        }
    }

    /**
     * Export execution results to Excel. Supports multiple objects with separate sheets.
     * @param file output file
     * @param executionResults map of objectName -> list of {query, status, rowCount/error}
     */
    public static void exportExecutionResults(File file, Map<String, List<String[]>> executionResults) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            CellStyle headerStyle = createHeaderStyle(wb);
            CellStyle passStyle = createPassStyle(wb);
            CellStyle warnStyle = createWarnStyle(wb);
            CellStyle failStyle = createFailStyle(wb);
            CellStyle altRowStyle = createAltRowStyle(wb);
            CellStyle dataStyle = wb.createCellStyle();
            dataStyle.setWrapText(true);
            dataStyle.setVerticalAlignment(VerticalAlignment.TOP);

            // Summary sheet
            Sheet summarySheet = wb.createSheet("Summary");
            Row sHeader = summarySheet.createRow(0);
            String[] sHeadersExtended = {"Object Name", "Total", "Pass", "Warn (0 rows)", "Fail", "Pass %"};
            for (int i = 0; i < sHeadersExtended.length; i++) {
                Cell c = sHeader.createCell(i);
                c.setCellValue(sHeadersExtended[i]);
                c.setCellStyle(headerStyle);
            }
            int sRow = 1;
            for (Map.Entry<String, List<String[]>> entry : executionResults.entrySet()) {
                Row row = summarySheet.createRow(sRow++);
                String objName = entry.getKey();
                List<String[]> results = entry.getValue();
                long passed = results.stream().filter(r -> "PASS".equals(r[1])).count();
                long warned = results.stream().filter(r -> "WARN".equals(r[1])).count();
                long failed = results.stream().filter(r -> "FAIL".equals(r[1])).count();
                double pct = results.isEmpty() ? 0 : (passed * 100.0 / results.size());
                row.createCell(0).setCellValue(objName);
                row.createCell(1).setCellValue(results.size());
                row.createCell(2).setCellValue(passed);
                row.createCell(3).setCellValue(warned);
                row.createCell(4).setCellValue(failed);
                row.createCell(5).setCellValue(String.format("%.1f%%", pct));
            }
            for (int i = 0; i < sHeadersExtended.length; i++) summarySheet.autoSizeColumn(i);

            // Per-object sheets
            for (Map.Entry<String, List<String[]>> entry : executionResults.entrySet()) {
                String sheetName = truncate(entry.getKey(), 28);
                Sheet sheet = wb.createSheet(sheetName);
                Row hdr = sheet.createRow(0);
                String[] headers = {"#", "SQL Query", "Status", "Filter Type", "Rows / Error", "API Request"};
                for (int i = 0; i < headers.length; i++) {
                    Cell c = hdr.createCell(i);
                    c.setCellValue(headers[i]);
                    c.setCellStyle(headerStyle);
                }
                int rn = 1;
                for (String[] result : entry.getValue()) {
                    Row row = sheet.createRow(rn);
                    Cell c0 = row.createCell(0); c0.setCellValue(rn); c0.setCellStyle(dataStyle);
                    Cell c1 = row.createCell(1); c1.setCellValue(safe(result[0])); c1.setCellStyle(dataStyle); // query
                    Cell statusCell = row.createCell(2);
                    statusCell.setCellValue(result[1]);
                    statusCell.setCellStyle(switch (result[1]) {
                        case "PASS" -> passStyle;
                        case "WARN" -> warnStyle;
                        default     -> failStyle;
                    });
                    Cell c3 = row.createCell(3); c3.setCellValue(filterLabel(result.length > 5 ? result[5] : "")); c3.setCellStyle(dataStyle);
                    Cell c4 = row.createCell(4); c4.setCellValue(safe(result[2])); c4.setCellStyle(dataStyle); // rows or error
                    Cell c5 = row.createCell(5); c5.setCellValue(result.length > 4 ? safe(result[4]) : ""); c5.setCellStyle(dataStyle); // API request
                    rn++;
                }
                sheet.autoSizeColumn(0);
                sheet.setColumnWidth(1, 256 * 100);
                sheet.autoSizeColumn(2);
                sheet.autoSizeColumn(3);
                sheet.setColumnWidth(4, 256 * 50);
                sheet.setColumnWidth(5, 256 * 80);
            }

            try (FileOutputStream fos = new FileOutputStream(file)) {
                wb.write(fos);
            }
        }
    }

    private static CellStyle createHeaderStyle(Workbook wb) {
        CellStyle style = wb.createCellStyle();
        Font font = wb.createFont();
        font.setBold(true);
        font.setColor(IndexedColors.WHITE.getIndex());
        font.setFontHeightInPoints((short) 11);
        style.setFont(font);
        style.setFillForegroundColor(IndexedColors.DARK_BLUE.getIndex());
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        style.setAlignment(HorizontalAlignment.CENTER);
        return style;
    }

    private static CellStyle createAltRowStyle(Workbook wb) {
        CellStyle style = wb.createCellStyle();
        style.setFillForegroundColor(IndexedColors.PALE_BLUE.getIndex());
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        return style;
    }

    private static CellStyle createPassStyle(Workbook wb) {
        CellStyle style = wb.createCellStyle();
        Font font = wb.createFont();
        font.setBold(true);
        font.setColor(IndexedColors.DARK_GREEN.getIndex());
        style.setFont(font);
        style.setFillForegroundColor(IndexedColors.LIGHT_GREEN.getIndex());
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        style.setAlignment(HorizontalAlignment.CENTER);
        style.setVerticalAlignment(VerticalAlignment.TOP);
        return style;
    }

    private static CellStyle createWarnStyle(Workbook wb) {
        CellStyle style = wb.createCellStyle();
        Font font = wb.createFont();
        font.setBold(true);
        font.setColor(IndexedColors.DARK_YELLOW.getIndex());
        style.setFont(font);
        style.setFillForegroundColor(IndexedColors.LIGHT_YELLOW.getIndex());
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        style.setAlignment(HorizontalAlignment.CENTER);
        style.setVerticalAlignment(VerticalAlignment.TOP);
        return style;
    }

    private static CellStyle createFailStyle(Workbook wb) {
        CellStyle style = wb.createCellStyle();
        Font font = wb.createFont();
        font.setBold(true);
        font.setColor(IndexedColors.DARK_RED.getIndex());
        style.setFont(font);
        style.setFillForegroundColor(IndexedColors.ROSE.getIndex());
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        style.setAlignment(HorizontalAlignment.CENTER);
        style.setVerticalAlignment(VerticalAlignment.TOP);
        return style;
    }

    private static String filterLabel(String filterClass) {
        if (filterClass == null) return "";
        return switch (filterClass) {
            case "SERVER"  -> "Server-side";
            case "PARTIAL" -> "Partial (mixed)";
            case "CLIENT"  -> "Client-side";
            default        -> "";
        };
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static final int MAX_CELL = 32767;

    private static String safe(String s) {
        if (s == null) return "";
        return s.length() <= MAX_CELL ? s : s.substring(0, MAX_CELL - 15) + "...[truncated]";
    }
}
