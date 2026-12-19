package analysis;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.regex.*;

/**
 * Fetches and parses CData API documentation pages to extract per-column
 * filterability information.  Handles the standard docs.cdata.com HTML layout
 * (table with Name / Type / Filterable / Supported Operators columns).
 */
public class ApiDocFetcher {

    private static final int TIMEOUT_MS = 12_000;

    public static List<DocColumnInfo> fetch(String url) throws Exception {
        String html = fetchHtml(url);
        return parseHtml(html);
    }

    // ─── HTTP fetch ───────────────────────────────────────────────────────────

    static String fetchHtml(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(TIMEOUT_MS);
        c.setReadTimeout(TIMEOUT_MS);
        c.setRequestProperty("User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) CDataQueryTool/1.0");
        try (InputStream in   = c.getInputStream();
             Reader      rdr  = new InputStreamReader(in, "UTF-8");
             BufferedReader br = new BufferedReader(rdr)) {
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[8192];
            int n;
            while ((n = br.read(buf)) != -1) sb.append(buf, 0, n);
            return sb.toString();
        }
    }

    // ─── HTML parser ──────────────────────────────────────────────────────────

    /**
     * Parse CData documentation HTML.
     * Looks for an HTML {@code <table>} whose header row contains a column named
     * "Filterable" (or similar).  Returns an entry per body row with the column
     * name, filterable flag, and supported operators.
     */
    static List<DocColumnInfo> parseHtml(String html) {
        List<DocColumnInfo> out = new ArrayList<>();

        Matcher tm = Pattern.compile(
            "<table[^>]*>(.*?)</table>",
            Pattern.DOTALL | Pattern.CASE_INSENSITIVE
        ).matcher(html);

        while (tm.find()) {
            String table = tm.group(1);

            // ── find header row ──────────────────────────────────────────────
            int nameIdx = -1, filterIdx = -1, opsIdx = -1;

            Matcher hm = Pattern.compile(
                "<thead[^>]*>(.*?)</thead>",
                Pattern.DOTALL | Pattern.CASE_INSENSITIVE
            ).matcher(table);

            List<String> hdrs;
            if (hm.find()) {
                hdrs = cells(hm.group(1));
            } else {
                // fallback: treat first <tr> as header
                Matcher frm = Pattern.compile(
                    "<tr[^>]*>(.*?)</tr>",
                    Pattern.DOTALL | Pattern.CASE_INSENSITIVE
                ).matcher(table);
                if (!frm.find()) continue;
                hdrs = cells(frm.group(1));
            }

            for (int i = 0; i < hdrs.size(); i++) {
                String h = hdrs.get(i).toLowerCase().trim();
                if (nameIdx < 0   && (h.contains("name") || h.contains("column") || h.contains("field"))) nameIdx   = i;
                else if (filterIdx < 0 && h.contains("filter"))                                             filterIdx = i;
                else if (opsIdx < 0   && (h.contains("operator") || h.contains("support")))                opsIdx    = i;
            }

            if (nameIdx < 0 || filterIdx < 0) continue;   // not the right table

            // ── parse body rows ──────────────────────────────────────────────
            Matcher rm = Pattern.compile(
                "<tr[^>]*>(.*?)</tr>",
                Pattern.DOTALL | Pattern.CASE_INSENSITIVE
            ).matcher(table);

            while (rm.find()) {
                List<String> cs = cells(rm.group(1));
                if (cs.size() <= Math.max(nameIdx, filterIdx)) continue;

                String name = cs.get(nameIdx).trim();
                // skip blank rows and repeat of header
                if (name.isBlank() || name.equalsIgnoreCase(hdrs.get(nameIdx))) continue;

                String fv = cs.get(filterIdx).trim().toLowerCase();
                boolean filterable = fv.contains("true") || fv.equals("yes")
                                  || fv.equals("1")      || fv.contains("✓"); // ✓

                String ops = (opsIdx >= 0 && opsIdx < cs.size()) ? cs.get(opsIdx).trim() : "";
                out.add(new DocColumnInfo(name, filterable, ops));
            }

            if (!out.isEmpty()) break;   // found the right table — stop
        }

        return out;
    }

    // ─── Helpers ──────────────────────────────────────────────────────────────

    /** Extract text content of every <td> or <th> inside a table row. */
    private static List<String> cells(String rowHtml) {
        List<String> list = new ArrayList<>();
        Matcher m = Pattern.compile(
            "<t[dh][^>]*>(.*?)</t[dh]>",
            Pattern.DOTALL | Pattern.CASE_INSENSITIVE
        ).matcher(rowHtml);
        while (m.find()) {
            String t = m.group(1)
                .replaceAll("<[^>]+>", "")  // strip inner tags
                .replace("&amp;",  "&")
                .replace("&lt;",   "<")
                .replace("&gt;",   ">")
                .replace("&nbsp;", " ")
                .replace("&#39;",  "'")
                .replace("&quot;", "\"")
                .trim();
            list.add(t);
        }
        return list;
    }
}
