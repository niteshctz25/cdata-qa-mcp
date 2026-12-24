package staticdriver;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.regex.*;

/**
 * Offline "Data Model" check: help.htm (views / tables / stored procedures chapters) vs the RSD / RSB files of the
 * schema folder. No connection needed. One record per object on the "Data Model" sheet.
 * Compared: object exists in both, column names, column types (incl. &lt;input&gt; pseudo columns), procedure
 * inputs with type and Required. Objects whose columns are built at runtime are noted, not compared.
 */
public class DataModelCheck {

    static final Set<String> DYNAMIC = new HashSet<>(Arrays.asList("globalaccessobject", "metadata"));

    static String clean(String x) {
        String t = x.replaceAll("<[^>]+>", "").replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").trim();
        return t.replaceAll("\\s*\\[[A-Z, ]+\\]\\s*$", "").trim();
    }

    static String type(String t) {
        t = t == null ? "" : t.toLowerCase();
        switch (t) {
            case "integer": case "int": return "int";
            case "bool": case "boolean": return "boolean";
            case "float": case "double": return "double";
            case "timestamp": case "datetime": return "datetime";
            default: return t;
        }
    }

    static Map<String, String> attrs(String s) {
        Map<String, String> m = new HashMap<>();
        Matcher a = Pattern.compile("([\\w:]+)=\"([^\"]*)\"").matcher(s);
        while (a.find()) m.put(a.group(1), a.group(2));
        return m;
    }

    /** rows of every <table class='table'> in a chapter. */
    static List<List<List<String>>> tables(String seg) {
        List<List<List<String>>> res = new ArrayList<>();
        Matcher t = Pattern.compile("<table class='table'>(.*?)</table>", Pattern.DOTALL).matcher(seg);
        while (t.find()) {
            List<List<String>> rows = new ArrayList<>();
            Matcher r = Pattern.compile("<tr[^>]*>(.*?)</tr>", Pattern.DOTALL).matcher(t.group(1));
            while (r.find()) {
                List<String> cells = new ArrayList<>();
                Matcher c = Pattern.compile("<td[^>]*>(.*?)</td>", Pattern.DOTALL).matcher(r.group(1));
                while (c.find()) cells.add(clean(c.group(1)));
                if (cells.stream().anyMatch(x -> !x.isEmpty())) rows.add(cells);
            }
            res.add(rows);
        }
        return res;
    }

    /** onlyObjects / onlyProcs: lower-case names of the objects being tested (empty = all). */
    public static void run(String helpPath, String rsdFolder, Set<String> onlyObjects, Set<String> onlyProcs, List<TestRecord> out) throws Exception {
        if (helpPath == null || helpPath.isEmpty() || !new File(helpPath).isFile()) {
            TestRecord r = TestRecord.of("Data Model", "Data Model", "help.htm not found", "");
            r.status = "WARN"; r.result = "not run"; r.comments = "Pass --help <install>\\help\\help.htm to compare the documented Data Model with the driver."; out.add(r); return;
        }
        String s = new String(Files.readAllBytes(new File(helpPath).toPath()), StandardCharsets.UTF_8);

        // chapters: <h1>Name</h1><div class="chapter_content" id="pg_...">
        Matcher h = Pattern.compile("<h1>([^<]+)</h1>\\s*<div class=\"chapter_content\" id=\"(pg_[^\"]+)\">").matcher(s);
        List<String[]> heads = new ArrayList<>(); List<Integer> starts = new ArrayList<>();
        while (h.find()) { heads.add(new String[]{h.group(1).trim(), h.group(2).toLowerCase()}); starts.add(h.end()); }
        Map<String, Map<String, String>> docViews = new LinkedHashMap<>();          // view -> column -> type
        Map<String, List<List<List<String>>>> docProcs = new LinkedHashMap<>();
        for (int i = 0; i < heads.size(); i++) {
            String seg = s.substring(starts.get(i), i + 1 < starts.size() ? starts.get(i + 1) : s.length());
            String name = heads.get(i)[0], id = heads.get(i)[1];
            if (name.toLowerCase().startsWith("sys_")) continue;
            if (id.contains("table-")) {
                Map<String, String> cols = new LinkedHashMap<>();
                for (List<List<String>> rows : tables(seg)) {
                    if (rows.isEmpty() || !rows.get(0).get(0).equalsIgnoreCase("name") || rows.get(0).size() < 2 || !rows.get(0).get(1).equalsIgnoreCase("type")) continue;
                    for (int k = 1; k < rows.size(); k++) if (rows.get(k).size() >= 2 && !rows.get(k).get(0).isEmpty()) cols.put(rows.get(k).get(0), rows.get(k).get(1));
                }
                if (!cols.isEmpty()) docViews.put(name, cols);
            } else if (id.contains("sp-")) docProcs.put(name, tables(seg));
        }

        // RSD / RSB side
        File[] files = new File(rsdFolder).listFiles();
        Map<String, Map<String, String>> rsd = new HashMap<>();   // title(lower) -> column -> type
        Map<String, File> rsb = new HashMap<>();
        if (files != null) for (File f : files) {
            String n = f.getName();
            String t = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            if (n.toLowerCase().endsWith(".rsd")) {
                Matcher ti = Pattern.compile("<rsb:info[^>]*title=\"([^\"]+)\"").matcher(t);
                String title = ti.find() ? ti.group(1) : n.substring(0, n.length() - 4);
                Map<String, String> cols = new LinkedHashMap<>();
                Matcher m = Pattern.compile("<(?:attr|input)\\s+([^>]*?)/?>", Pattern.DOTALL).matcher(t);
                while (m.find()) { Map<String, String> a = attrs(m.group(1)); if (a.containsKey("name")) cols.put(a.get("name"), a.getOrDefault("xs:type", a.getOrDefault("type", "string"))); }
                rsd.put(title.toLowerCase(), cols);
            } else if (n.toLowerCase().endsWith(".rsb")) rsb.put(n.substring(0, n.length() - 4).toLowerCase(), f);
        }

        // views / tables
        for (Map.Entry<String, Map<String, String>> e : docViews.entrySet()) {
            String name = e.getKey(), lo = name.toLowerCase();
            if (!onlyObjects.isEmpty() && !onlyObjects.contains(lo) && !onlyObjects.contains(lo + "internal")) continue;
            TestRecord r = TestRecord.of(name, "Data Model", "Columns and types: help.htm vs RSD", "(offline) help.htm Data Model vs " + name + ".rsd");
            r.operation = "DOC";
            Map<String, String> rc = rsd.containsKey(lo) ? rsd.get(lo) : rsd.get(lo + "internal");
            if (rc == null) { r.status = "FAIL"; r.result = "no RSD"; r.comments = "help.htm documents " + name + " but no RSD with that title exists in the schema folder."; out.add(r); continue; }
            if (DYNAMIC.contains(lo)) { r.status = "WARN"; r.result = "not compared"; r.comments = "Columns are built at runtime from the API metadata (dimensions / metrics)."; out.add(r); continue; }
            Map<String, String> rl = new LinkedHashMap<>(); for (Map.Entry<String, String> x : rc.entrySet()) rl.put(x.getKey().toLowerCase(), x.getValue());
            Map<String, String> dl = new LinkedHashMap<>(); for (Map.Entry<String, String> x : e.getValue().entrySet()) dl.put(x.getKey().toLowerCase(), x.getValue());
            List<String> diff = new ArrayList<>();
            for (Map.Entry<String, String> x : e.getValue().entrySet()) {
                String k = x.getKey().toLowerCase();
                if (!rl.containsKey(k)) diff.add("in doc, not in RSD: " + x.getKey() + " (" + x.getValue() + ")");
                else if (!type(rl.get(k)).equals(type(x.getValue()))) diff.add("type " + x.getKey() + ": doc " + x.getValue() + " vs RSD " + rl.get(k));
            }
            for (String k : rl.keySet()) if (!dl.containsKey(k)) diff.add("in RSD, not in doc: " + k);
            r.status = diff.isEmpty() ? "PASS" : "FAIL";
            r.result = e.getValue().size() + " documented column(s), " + diff.size() + " difference(s)";
            r.comments = diff.isEmpty() ? "Every documented column exists in the RSD with the same type, and no RSD column is undocumented." : String.join("; ", diff);
            out.add(r);
        }
        Set<String> docLo = new HashSet<>(); for (String n : docViews.keySet()) docLo.add(n.toLowerCase());
        for (String t : new TreeSet<>(rsd.keySet())) {
            if (!onlyObjects.isEmpty()) break;   // undocumented-object sweep only on a full run
            if (t.startsWith("sys_") || docLo.contains(t) || docLo.contains(t.replace("internal", ""))) continue;
            TestRecord r = TestRecord.of(t, "Data Model", "RSD without documentation", "(offline) RSD title " + t);
            r.operation = "DOC"; r.status = "WARN"; r.result = "not documented"; r.comments = "The schema folder has this object but help.htm has no Data Model section for it (sample or user-supplied schema?)."; out.add(r);
        }

        // stored procedures
        for (Map.Entry<String, List<List<List<String>>>> e : docProcs.entrySet()) {
            String name = e.getKey();
            if (!onlyProcs.isEmpty() && !onlyProcs.contains(name.toLowerCase())) continue;
            if (onlyProcs.isEmpty() && !onlyObjects.isEmpty()) continue;   // only objects are being tested
            TestRecord r = TestRecord.of(name, "Data Model", "Procedure inputs: help.htm vs RSB", "(offline) help.htm vs " + name + ".rsb");
            r.operation = "DOC";
            File f = rsb.get(name.toLowerCase());
            if (f == null) { r.status = rsb.isEmpty() ? "WARN" : "FAIL"; r.result = "no RSB"; r.comments = rsb.isEmpty() ? "No .rsb files in the schema folder: this procedure is built into the driver, so it was not compared." : "Documented procedure has no .rsb file."; out.add(r); continue; }
            String t = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            Map<String, Map<String, String>> ri = new LinkedHashMap<>();
            Matcher m = Pattern.compile("<input\\s+([^>]*?)/?>", Pattern.DOTALL).matcher(t);
            while (m.find()) { Map<String, String> a = attrs(m.group(1)); if (a.containsKey("name") && !a.get("name").equals("*")) ri.put(a.get("name").toLowerCase(), a); }
            Map<String, Map<String, String>> di = new LinkedHashMap<>();
            if (!e.getValue().isEmpty() && !e.getValue().get(0).isEmpty()) {
                List<String> hdr = new ArrayList<>(); for (String x : e.getValue().get(0).get(0)) hdr.add(x.toLowerCase());
                for (int k = 1; k < e.getValue().get(0).size(); k++) {
                    List<String> row = e.getValue().get(0).get(k); Map<String, String> a = new HashMap<>();
                    for (int c = 0; c < row.size() && c < hdr.size(); c++) a.put(hdr.get(c), row.get(c));
                    if (!row.isEmpty() && !row.get(0).isEmpty()) di.put(row.get(0).toLowerCase(), a);
                }
            }
            List<String> diff = new ArrayList<>();
            for (String p : di.keySet()) {
                if (!ri.containsKey(p)) { diff.add("input in doc, not in RSB: " + p); continue; }
                boolean dreq = "true".equalsIgnoreCase(di.get(p).getOrDefault("required", "")), rreq = "true".equalsIgnoreCase(ri.get(p).getOrDefault("required", "false"));
                if (dreq != rreq) diff.add("Required " + p + ": doc " + dreq + " vs RSB " + rreq);
                String dt = di.get(p).getOrDefault("type", ""), rt = ri.get(p).getOrDefault("xs:type", ri.get(p).getOrDefault("type", ""));
                if (!dt.isEmpty() && !rt.isEmpty() && !type(dt).equals(type(rt))) diff.add("type " + p + ": doc " + dt + " vs RSB " + rt);
            }
            for (String p : ri.keySet()) if (!di.containsKey(p)) diff.add("input in RSB, not in doc: " + p);
            r.status = diff.isEmpty() ? "PASS" : "FAIL";
            r.result = di.size() + " documented input(s), " + diff.size() + " difference(s)";
            r.comments = diff.isEmpty() ? "Documented inputs, types and Required flags match the RSB." : String.join("; ", diff);
            out.add(r);
        }
        Set<String> docP = new HashSet<>(); for (String n : docProcs.keySet()) docP.add(n.toLowerCase());
        for (String k : new TreeSet<>(rsb.keySet())) if (onlyProcs.isEmpty() && onlyObjects.isEmpty() && !docP.contains(k)) {
            TestRecord r = TestRecord.of(k, "Data Model", "RSB without documentation", "(offline) " + k + ".rsb");
            r.operation = "DOC"; r.status = "FAIL"; r.result = "not documented"; r.comments = "Procedure file has no Data Model section in help.htm."; out.add(r);
        }
    }
}
