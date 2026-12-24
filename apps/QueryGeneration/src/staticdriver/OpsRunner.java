package staticdriver;

import db.DriverShimLoader;
import model.ColumnMetadata;
import model.TableMetadata;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import parser.RsdParser;
import org.w3c.dom.*;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.*;
import java.util.*;
import java.util.regex.*;

/**
 * Headless runner for stored-procedure, driver-property and CUD tests.
 * Usage: --mode proc|props|cud --conn .. --jar .. --rsd .. [--out dir] [--tables A,B]
 *   proc : [--procs A,B] [--include-auth true] [--help path\help.htm]
 *   props: --list true  (print doc properties)  |  --props A,B (check selected)  [--help path\help.htm]
 *   cud  : --confirm-account "<account>" (required)  [--cud-tag R1] [--cud-seed T.Col=v,..] [--cud-cleanup false]
 */
public class OpsRunner {

    static class Param { String name, type = "string", desc = ""; boolean required, descRequired; }
    static class Proc { String name; List<Param> inputs = new ArrayList<>(), outputs = new ArrayList<>(); }

    public static void main(String[] args) throws Exception {
        Map<String, String> a = new HashMap<>();
        for (int i = 0; i + 1 < args.length; i += 2) a.put(args[i].replaceFirst("^--", ""), args[i + 1]);
        String mode = a.getOrDefault("mode", "proc");
        String conn = a.get("conn"), jar = a.get("jar"), rsd = a.get("rsd");
        if (conn == null || jar == null || rsd == null) { System.err.println("--conn, --jar, --rsd are required"); System.exit(2); }
        File out = new File(a.getOrDefault("out", System.getProperty("user.home") + File.separator + "Downloads"));
        out.mkdirs();
        String help = a.getOrDefault("help", findHelp(rsd));

        if (mode.equals("props") && "true".equals(a.get("list"))) {
            for (String p : docProperties(help).keySet()) System.out.println(p);
            return;
        }
        if (mode.equals("cud") && (a.get("confirm-account") == null || a.get("confirm-account").isBlank())) {
            System.err.println("CUD writes to the connected account. Pass --confirm-account \"<TEST account name>\" to confirm.");
            System.exit(3);
        }

        File log = File.createTempFile("ops_", ".log");
        log.deleteOnExit();
        DriverShimLoader loader = new DriverShimLoader();
        loader.loadDriver(jar, StaticDriverTester.detectDriverClass(jar));
        Connection c = loader.connect(StaticDriverTester.withLogging(conn, log.getAbsolutePath()));
        long wait = Long.parseLong(a.getOrDefault("log-wait-ms", "100"));

        List<TestRecord> recs = new ArrayList<>();
        switch (mode) {
            case "proc": procTests(c, rsd, help, a, log, wait, recs); break;
            case "props": propTests(c, conn, jar, help, a, recs); break;
            case "cud": cudTests(c, rsd, a, log, wait, recs); break;
            default: System.err.println("Unknown mode " + mode); System.exit(2);
        }
        c.close();
        File f = new File(out, "StaticDriver_" + mode.toUpperCase() + "_Report_" + System.currentTimeMillis() + ".xlsx");
        write(f, mode, recs);
        long pass = recs.stream().filter(r -> "PASS".equals(r.status)).count();
        long warn = recs.stream().filter(r -> "WARN".equals(r.status)).count();
        long fail = recs.stream().filter(r -> "FAIL".equals(r.status)).count();
        System.out.println("PASS " + pass + "  WARN " + warn + "  FAIL " + fail + "\nReport: " + f);
    }

    // ───────────────────────── stored procedures ─────────────────────────

    static Proc parseRsb(File f) throws Exception {
        String s = RsdParser.sanitizeRsdContent(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
        Document d = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(new org.xml.sax.InputSource(new StringReader(s)));
        Proc p = new Proc();
        p.name = f.getName().replaceAll("(?i)\\.rsb$", "");
        NodeList in = d.getElementsByTagName("input");
        for (int i = 0; i < in.getLength(); i++) {
            NamedNodeMap at = in.item(i).getAttributes();
            if (at == null || at.getNamedItem("name") == null) continue;
            Param q = new Param();
            q.name = at.getNamedItem("name").getNodeValue();
            if (at.getNamedItem("xs:type") != null) q.type = at.getNamedItem("xs:type").getNodeValue();
            if (at.getNamedItem("desc") != null) q.desc = at.getNamedItem("desc").getNodeValue();
            q.required = at.getNamedItem("required") != null && "true".equalsIgnoreCase(at.getNamedItem("required").getNodeValue());
            q.descRequired = !q.required && Pattern.compile("(?i)\\brequired\\b|\\bmust be (specified|provided)\\b").matcher(q.desc).find()
                    && !Pattern.compile("(?i)not required|isn't required|is optional").matcher(q.desc).find();
            p.inputs.add(q);
        }
        NodeList outs = d.getElementsByTagName("output");
        for (int i = 0; i < outs.getLength(); i++) {
            NamedNodeMap at = outs.item(i).getAttributes();
            if (at == null || at.getNamedItem("name") == null) continue;
            Param q = new Param();
            q.name = at.getNamedItem("name").getNodeValue();
            if (at.getNamedItem("xs:type") != null) q.type = at.getNamedItem("xs:type").getNodeValue();
            p.outputs.add(q);
        }
        return p;
    }

    static String sample(Param p) {
        String t = p.type.toLowerCase();
        if (t.contains("int") || t.contains("long") || t.contains("decimal") || t.contains("double")) return "1";
        if (t.contains("bool")) return "false";
        if (t.contains("datetime")) return "'2024-01-01T00:00:00Z'";
        if (t.contains("date")) return "'2024-01-01'";
        return "'cdata_test_placeholder'";
    }

    static String call(Proc p, Collection<Param> ps, Map<Param, String> over) {
        StringBuilder sb = new StringBuilder("EXEC ").append(p.name);
        boolean first = true;
        for (Param q : ps) {
            sb.append(first ? " " : ", ").append('@').append(q.name).append('=').append(over.getOrDefault(q, sample(q)));
            first = false;
        }
        return sb.toString();
    }

    /** Doc side of one procedure: name -> type for the Input table and the Result Set Columns table. */
    static Map<String, String>[] docProc(String doc, String proc) {
        @SuppressWarnings("unchecked") Map<String, String>[] r = new Map[]{new LinkedHashMap<String, String>(), new LinkedHashMap<String, String>()};
        int s = doc.indexOf("id=\"pg_sp-" + proc.toLowerCase() + "\"");
        if (s < 0) return null;
        int e = doc.indexOf("id=\"pg_sp-", s + 10);
        String sec = doc.substring(s, e < 0 ? doc.length() : e);
        int in = sec.indexOf("<h3>Input</h3>"), out = sec.indexOf("<h3>Result Set Columns</h3>");
        Pattern row = Pattern.compile("<td style=\"white-space:nowrap\">\\s*([A-Za-z0-9_]+)\\s*</td><td>\\s*<i>([^<]+)</i>");
        if (in >= 0) {
            Matcher m = row.matcher(sec.substring(in, out > in ? out : sec.length()));
            while (m.find()) r[0].put(m.group(1), m.group(2).trim());
        }
        if (out >= 0) {
            Matcher m = row.matcher(sec.substring(out));
            while (m.find()) r[1].put(m.group(1), m.group(2).trim());
        }
        return r;
    }

    static String family(String t) {
        t = t == null ? "" : t.toLowerCase();
        if (t.contains("bool")) return "boolean";
        if (t.contains("date") || t.contains("time")) return "datetime";
        if (t.contains("int") || t.contains("long") || t.contains("decimal") || t.contains("double") || t.contains("float") || t.contains("number")) return "number";
        return "string";
    }

    /** Compare RSB names/types with the doc table; returns the differences (empty = match). */
    static String diff(String label, List<Param> rsb, Map<String, String> doc) {
        StringBuilder sb = new StringBuilder();
        Set<String> seen = new HashSet<>();
        for (Param q : rsb) {
            String key = null;
            for (String d : doc.keySet()) if (d.equalsIgnoreCase(q.name)) key = d;
            seen.add(q.name.toLowerCase());
            if (key == null) sb.append(label).append(" '").append(q.name).append("' is in the RSB but not in the doc. ");
            else if (!family(q.type).equals(family(doc.get(key))))
                sb.append(label).append(" '").append(q.name).append("' type RSB=").append(q.type).append(" doc=").append(doc.get(key)).append(". ");
        }
        for (String d : doc.keySet()) if (!seen.contains(d.toLowerCase()))
            sb.append(label).append(" '").append(d).append("' is in the doc but not in the RSB. ");
        return sb.toString().trim();
    }

    static Map<String, String> kv(String s) {
        Map<String, String> m = new HashMap<>();
        if (s != null) for (String x : s.split(",")) { int i = x.indexOf('='); if (i > 0) m.put(x.substring(0, i).trim().toLowerCase(), x.substring(i + 1).trim()); }
        return m;
    }

    static String valueFor(Proc p, Param q, Map<String, String> user) {
        String v = user.get((p.name + "." + q.name).toLowerCase());
        if (v == null) v = user.get(q.name.toLowerCase());
        if (v == null) return sample(q);
        return family(q.type).equals("string") || family(q.type).equals("datetime") ? "'" + v.replace("'", "''") + "'" : v;
    }

    static void procTests(Connection c, String rsd, String help, Map<String, String> a, File log, long wait, List<TestRecord> recs) throws Exception {
        Set<String> only = csv(a.get("procs"));
        boolean auth = "true".equals(a.get("include-auth"));
        Map<String, String> user = kv(a.get("proc-values"));
        File[] files = new File(rsd).listFiles((d, n) -> n.toLowerCase().endsWith(".rsb"));
        if (files == null) return;
        Arrays.sort(files);
        String doc = readFile(help);
        for (File f : files) {
            Proc p;
            try { p = parseRsb(f); } catch (Exception e) { continue; }
            if (!only.isEmpty() && !only.contains(p.name.toLowerCase())) continue;
            if (!auth && p.name.toLowerCase().matches(".*(oauth|token|authorize).*")) {
                TestRecord r = TestRecord.of(p.name, "Procedure", "Skipped (auth)", "");
                r.operation = "EXEC"; r.status = "WARN"; r.result = "Skipped; enable 'Include auth procedures'"; recs.add(r);
                continue;
            }
            List<Param> req = new ArrayList<>(), opt = new ArrayList<>();
            for (Param q : p.inputs) (q.required ? req : opt).add(q);

            // RSB vs driver doc: inputs and result columns
            if (!doc.isEmpty()) {
                Map<String, String>[] d = docProc(doc, p.name);
                TestRecord r = TestRecord.of(p.name, "RSB vs doc", "Inputs match doc", "");
                r.operation = "DOC";
                TestRecord o = TestRecord.of(p.name, "RSB vs doc", "Result columns match doc", "");
                o.operation = "DOC";
                if (d == null) { r.status = "WARN"; r.result = "Procedure not found in help.htm"; o.status = "WARN"; o.result = r.result; }
                else {
                    String di = diff("Input", p.inputs, d[0]), dop = diff("Output", p.outputs, d[1]);
                    r.status = di.isEmpty() ? "PASS" : "FAIL"; r.result = di.isEmpty() ? "RSB inputs = doc inputs (" + p.inputs.size() + ")" : di;
                    r.comments = "The doc has no required marker; required flags come from the RSB";
                    o.status = dop.isEmpty() ? "PASS" : "FAIL"; o.result = dop.isEmpty() ? "RSB outputs = doc result columns (" + p.outputs.size() + ")" : dop;
                }
                recs.add(r); recs.add(o);
            }

            // positive scenarios
            List<String> cols = null, cc;
            cc = run(c, recs, log, wait, p, "Positive", "Required only" + (req.isEmpty() ? " (no inputs)" : ""), call(p, req, valueMap(p, req, user)), false);
            if (cc != null) cols = cc;
            String reqOnlyStatus = recs.get(recs.size() - 1).status;
            // required-ness that only the description states (conditional: "required if X is not specified")
            for (Param q : opt) {
                if (!q.descRequired) continue;
                TestRecord r = TestRecord.of(p.name, "Conditional required", "Description says required: " + q.name, call(p, req, valueMap(p, req, user)));
                r.operation = "DOC";
                r.result = q.desc;
                r.status = "PASS".equals(reqOnlyStatus) ? "WARN" : "PASS";
                r.comments = "PASS".equals(reqOnlyStatus)
                        ? "RSB does not mark it required, the description says it is (conditionally) required, yet the call without it succeeded - confirm against the API endpoint"
                        : "Call without it was refused, consistent with the description";
                recs.add(r);
            }
            for (Param q : opt) {
                List<Param> ps = new ArrayList<>(req); ps.add(q);
                cc = run(c, recs, log, wait, p, "Positive", "Required + optional: " + q.name, call(p, ps, valueMap(p, ps, user)), false);
                if (cols == null) cols = cc;
            }
            for (int i = 0; i < opt.size() && i < 6; i++) for (int j = i + 1; j < opt.size() && j < 6; j++) {
                List<Param> ps = new ArrayList<>(req); ps.add(opt.get(i)); ps.add(opt.get(j));
                run(c, recs, log, wait, p, "Positive", "Required + " + opt.get(i).name + " + " + opt.get(j).name, call(p, ps, valueMap(p, ps, user)), false);
            }
            if (!opt.isEmpty()) {
                cc = run(c, recs, log, wait, p, "Positive", "All inputs", call(p, p.inputs, valueMap(p, p.inputs, user)), false);
                if (cols == null) cols = cc;
            }

            // negative scenarios
            for (Param q : req) {
                List<Param> without = new ArrayList<>(req); without.remove(q);
                run(c, recs, log, wait, p, "Negative", "Missing required: " + q.name, call(p, without, valueMap(p, without, user)), true);
            }
            if (!req.isEmpty()) run(c, recs, log, wait, p, "Negative", "No inputs at all", call(p, List.of(), Map.of()), true);
            // a required parameter that is empty / NULL / whitespace must be refused by the driver, no HTTP request fired
            for (Param q : req) {
                if (!family(q.type).equals("string")) continue;
                String[][] bad = {{"empty string", "''"}, {"NULL", "NULL"}, {"whitespace only", "'   '"}};
                for (String[] b : bad) {
                    Map<Param, String> m = valueMap(p, req, user); m.put(q, b[1]);
                    run(c, recs, log, wait, p, "Negative", "Required " + q.name + " = " + b[0], call(p, req, m), true);
                }
            }
            for (Param q : p.inputs) {
                String bad = wrongFor(q);
                if (bad == null) continue;
                List<Param> ps = new ArrayList<>(req); if (!ps.contains(q)) ps.add(q);
                Map<Param, String> m = valueMap(p, ps, user); m.put(q, bad);
                run(c, recs, log, wait, p, "Negative", "Wrong type: " + q.name, call(p, ps, m), true);
            }
            run(c, recs, log, wait, p, "Negative", "Unknown parameter", call(p, req, valueMap(p, req, user)) + (req.isEmpty() ? " " : ", ") + "@NoSuchParam_zz='x'", true);

            // result set columns vs RSB outputs and doc
            if (cols != null && !p.outputs.isEmpty()) {
                TestRecord r = TestRecord.of(p.name, "RSB vs result", "Result set columns match RSB outputs", "");
                r.operation = "DOC";
                StringBuilder sb = new StringBuilder();
                for (Param q : p.outputs) if (cols.stream().noneMatch(x -> x.equalsIgnoreCase(q.name))) sb.append("Missing column '").append(q.name).append("'. ");
                for (String x : cols) if (p.outputs.stream().noneMatch(q -> q.name.equalsIgnoreCase(x))) sb.append("Extra column '").append(x).append("'. ");
                r.status = sb.length() == 0 ? "PASS" : "FAIL";
                r.result = sb.length() == 0 ? "Returned columns = RSB outputs: " + String.join(", ", cols) : sb.toString().trim();
                recs.add(r);
            }
        }
    }

    static Map<Param, String> valueMap(Proc p, Collection<Param> ps, Map<String, String> user) {
        Map<Param, String> m = new HashMap<>();
        for (Param q : ps) m.put(q, valueFor(p, q, user));
        return m;
    }

    static String wrongFor(Param q) {
        switch (family(q.type)) {
            case "number": return "'abc'";
            case "boolean": return "'maybe'";
            case "datetime": return "'not-a-date'";
            default: return null;
        }
    }

    /** expectError: the call should be refused. Returns the result-set column names (null if none/failed). */
    static List<String> run(Connection c, List<TestRecord> recs, File log, long wait, Proc p, String cat, String name, String sql, boolean expectError) {
        TestRecord r = TestRecord.of(p.name, cat, name, sql);
        r.operation = "EXEC";
        long from = StaticDriverTester.size(log);
        List<String> cols = null;
        try (Statement s = c.createStatement()) {
            boolean rs = s.execute(sql);
            int rows = 0;
            if (rs) try (ResultSet x = s.getResultSet()) {
                ResultSetMetaData md = x.getMetaData();
                cols = new ArrayList<>();
                for (int i = 1; i <= md.getColumnCount(); i++) cols.add(md.getColumnLabel(i));
                while (x.next() && rows < 10000) rows++;
            }
            r.result = rs ? rows + " row(s) returned; columns: " + cols : "OK";
            r.actualRows = rows;
            r.status = expectError ? "FAIL" : "PASS";
            r.comments = expectError ? "Expected the driver to refuse this call but it succeeded" : "";
        } catch (Exception e) {
            r.error = StaticDriverTester.msg(e);
            r.result = "ERROR: " + r.error;
            r.comments = StaticDriverTester.errorQuality(r.error);
            // placeholder values are fake, so an API-side rejection of a positive call is only a WARN
            r.status = expectError ? "PASS" : "WARN";
            if (!expectError) r.comments += " (placeholder values; supply real ones in Parameter values)";
        }
        r.request = StaticDriverTester.captureRequest(log, from, wait);
        // required-parameter rule: the driver refuses the call itself, so NO request may reach the API
        if (expectError && !r.error.isEmpty() && (name.startsWith("Missing required") || name.startsWith("No inputs") || name.startsWith("Required "))
                && r.request != null && !r.request.isBlank()) {
            r.status = "FAIL";
            r.comments = "BUG: the call was rejected, but only after an HTTP request was sent. Required parameters must be enforced by the driver before any request. " + r.comments;
        }
        recs.add(r);
        return cols;
    }

    // ───────────────────────── driver properties ─────────────────────────

    static String findHelp(String rsd) {
        File d = new File(rsd);
        for (int i = 0; i < 4 && d != null; i++, d = d.getParentFile()) {
            File h = new File(d, "help" + File.separator + "help.htm");
            if (h.isFile()) return h.getPath();
        }
        return "";
    }

    static String readFile(String p) {
        try { return p == null || p.isEmpty() ? "" : new String(Files.readAllBytes(new File(p).toPath()), StandardCharsets.UTF_8); }
        catch (Exception e) { return ""; }
    }

    /** property name -> [dataType, default, remarks] from help.htm anchors id="...\_p_Name". */
    static Map<String, String[]> docProperties(String help) {
        Map<String, String[]> m = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        String doc = readFile(help);
        Matcher h = Pattern.compile("id=\"[A-Za-z0-9]+_p_([A-Za-z0-9_]+)\"").matcher(doc);
        List<int[]> pos = new ArrayList<>(); List<String> names = new ArrayList<>();
        while (h.find()) { pos.add(new int[]{h.start()}); names.add(h.group(1)); }
        for (int i = 0; i < names.size(); i++) {
            int end = i + 1 < pos.size() ? pos.get(i + 1)[0] : Math.min(doc.length(), pos.get(i)[0] + 4000);
            String body = doc.substring(pos.get(i)[0], end).replaceAll("<[^>]+>", " ").replaceAll("&nbsp;", " ").replaceAll("\\s+", " ");
            String type = grab(body, "Data Type\\s*(\\S+)");
            String def = grab(body, "Default Value\\s*(\\S*)");
            m.put(names.get(i), new String[]{type, def, body.length() > 400 ? body.substring(0, 400) : body});
        }
        return m;
    }

    /** Property names listed under the Miscellaneous category of the doc's table of contents, in doc order. */
    static List<String> miscProperties(String help) {
        List<String> names = new ArrayList<>();
        String doc = readFile(help);
        Matcher c = Pattern.compile("href=\"#[A-Za-z0-9]+_c_Miscellaneous\"").matcher(doc);
        if (!c.find()) return names;
        Matcher e = Pattern.compile("(?i)</UL>|href=\"#[A-Za-z0-9]+_c_[A-Za-z0-9_]+\"").matcher(doc);
        int end = e.find(c.end()) ? e.start() : doc.length();
        Matcher m = Pattern.compile("href=\"#[A-Za-z0-9]+_p_([A-Za-z0-9_]+)\"").matcher(doc.substring(c.end(), end));
        while (m.find()) names.add(m.group(1));
        return names;
    }

    static String grab(String s, String re) { Matcher m = Pattern.compile(re).matcher(s); return m.find() ? m.group(1) : ""; }

    static void propTests(Connection c, String conn, String jar, String help, Map<String, String> a, List<TestRecord> recs) throws Exception {
        Map<String, String[]> props = docProperties(help);
        Set<String> sel = csv(a.get("props"));
        if (sel.isEmpty()) { System.err.println("Pass --props A,B (use --list true to see them)"); return; }
        for (Map.Entry<String, String[]> e : props.entrySet()) {
            if (!sel.contains(e.getKey().toLowerCase())) continue;
            String name = e.getKey(), type = e.getValue()[0].toLowerCase(), def = e.getValue()[1];
            TestRecord doc = TestRecord.of(name, "Driver property", "Documented", "");
            doc.operation = "DOC"; doc.status = "PASS";
            doc.result = "Type=" + e.getValue()[0] + " Default=" + def; doc.comments = e.getValue()[2];
            recs.add(doc);
            // behaviour: reconnect with the doc default, then with a wrong-typed value
            if (!def.isEmpty() && !def.equalsIgnoreCase("none")) connectCase(recs, conn, name, "Connect with documented default", def, false);
            if (type.startsWith("bool")) connectCase(recs, conn, name, "Invalid boolean", "notabool", true);
            else if (type.startsWith("int")) connectCase(recs, conn, name, "Invalid integer", "abc", true);
        }
        for (String s : sel) if (props.keySet().stream().noneMatch(k -> k.equalsIgnoreCase(s))) {
            TestRecord r = TestRecord.of(s, "Driver property", "Documented", ""); r.operation = "DOC";
            r.status = "WARN"; r.result = "Not found in help.htm"; recs.add(r);
        }
    }

    static void connectCase(List<TestRecord> recs, String conn, String prop, String test, String value, boolean expectError) {
        TestRecord r = TestRecord.of(prop, "Driver property", test, prop + "=" + value);
        r.operation = "CONNECT";
        String url = conn.replaceAll("(?i)(^|;)" + Pattern.quote(prop) + "=[^;]*", "");
        if (!url.endsWith(";")) url += ";";
        url += prop + "=" + value + ";";
        try (Connection x = DriverManager.getConnection(url)) {
            try (Statement s = x.createStatement()) { s.execute("SELECT 1"); } catch (Exception ignore) {}
            r.result = "Connected"; r.status = expectError ? "WARN" : "PASS";
            if (expectError) r.comments = "Invalid value was accepted silently";
        } catch (Exception e) {
            r.error = StaticDriverTester.msg(e); r.result = "ERROR: " + r.error;
            r.status = expectError ? "PASS" : "FAIL";
            r.comments = StaticDriverTester.errorQuality(r.error);
        }
        recs.add(r);
    }

    // ───────────────────────── CUD ─────────────────────────

    static void cudTests(Connection c, String rsd, Map<String, String> a, File log, long wait, List<TestRecord> recs) throws Exception {
        String tag = a.getOrDefault("cud-tag", "R1");
        boolean cleanup = !"false".equals(a.get("cud-cleanup"));
        Set<String> only = csv(a.get("tables"));
        Map<String, String> seed = new HashMap<>();
        for (String kv : a.getOrDefault("cud-seed", "").split(",")) {
            int i = kv.indexOf('=');
            if (i > 0) seed.put(kv.substring(0, i).trim().toLowerCase(), kv.substring(i + 1).trim());
        }
        for (TableMetadata t : RsdParser.parseAllRsdFiles(rsd)) {
            if (!only.isEmpty() && !only.contains(t.getTableName().toLowerCase())) continue;
            String tn = "[" + t.getTableName() + "]";
            if (!t.isInsertSupported()) {
                add(c, recs, log, wait, t, "Refusal", "INSERT on read-only object",
                        "INSERT INTO " + tn + " (" + col(t.getColumns().get(0)) + ") VALUES ('x')", "INSERT", true);
                continue;
            }
            List<ColumnMetadata> ins = new ArrayList<>(), req = new ArrayList<>();
            ColumnMetadata key = null;
            for (ColumnMetadata k : t.getColumns()) {
                if (k.isPseudoColumn()) continue;
                if (k.isKey() && key == null) key = k;
                if (!k.isReadonly() && !k.isKey()) { ins.add(k); if (k.isRequired()) req.add(k); }
            }
            String keyVal = null;
            if (!req.isEmpty() || !ins.isEmpty()) {
                List<ColumnMetadata> use = req.isEmpty() ? ins.subList(0, 1) : req;
                StringBuilder cols = new StringBuilder(), vals = new StringBuilder();
                for (ColumnMetadata k : use) {
                    if (cols.length() > 0) { cols.append(", "); vals.append(", "); }
                    cols.append(col(k)); vals.append(value(t, k, seed, tag));
                }
                String sql = "INSERT INTO " + tn + " (" + cols + ") VALUES (" + vals + ")";
                TestRecord r = add(c, recs, log, wait, t, "Baseline", "INSERT required columns", sql, "INSERT", false);
                keyVal = r.generatedKeys.isEmpty() ? null : r.generatedKeys.split(",")[0];
            }
            if (!req.isEmpty()) {
                ColumnMetadata k = req.get(0);
                add(c, recs, log, wait, t, "Required", "NULL on required " + k.getName(),
                        "INSERT INTO " + tn + " (" + col(k) + ") VALUES (NULL)", "INSERT", true);
            }
            for (ColumnMetadata k : ins) {
                add(c, recs, log, wait, t, "Wrong type", "Wrong type on " + k.getName(),
                        "INSERT INTO " + tn + " (" + col(k) + ") VALUES (" + wrongValue(k) + ")", "INSERT", true);
            }
            add(c, recs, log, wait, t, "Unknown column", "INSERT unknown column",
                    "INSERT INTO " + tn + " ([NoSuchColumn_zz]) VALUES ('x')", "INSERT", true);
            if (key != null) {
                if (t.isUpdateSupported() && keyVal != null && !ins.isEmpty()) {
                    ColumnMetadata k = ins.get(0);
                    add(c, recs, log, wait, t, "Update", "UPDATE " + k.getName() + " of created row",
                            "UPDATE " + tn + " SET " + col(k) + " = " + value(t, k, seed, tag + "u") + " WHERE " + col(key) + " = '" + keyVal + "'", "UPDATE", false);
                }
                if (t.isUpdateSupported() && !ins.isEmpty()) {
                    add(c, recs, log, wait, t, "Update", "UPDATE nonexistent key",
                            "UPDATE " + tn + " SET " + col(ins.get(0)) + " = " + value(t, ins.get(0), seed, tag) + " WHERE " + col(key) + " = '999999999999'", "UPDATE", true);
                }
                if (keyVal != null) cudExtras(c, recs, log, wait, t, key, keyVal, ins, seed, tag, a);
                if (t.isDeleteSupported()) {
                    add(c, recs, log, wait, t, "Delete", "DELETE nonexistent key",
                            "DELETE FROM " + tn + " WHERE " + col(key) + " = '999999999999'", "DELETE", true);
                    if (cleanup && keyVal != null) {
                        add(c, recs, log, wait, t, "Cleanup", "DELETE created row",
                                "DELETE FROM " + tn + " WHERE " + col(key) + " = '" + keyVal + "'", "DELETE", false);
                        add(c, recs, log, wait, t, "Delete", "DELETE same key twice",
                                "DELETE FROM " + tn + " WHERE " + col(key) + " = '" + keyVal + "'", "DELETE", true);
                    }
                }
            }
        }
    }

    /** Extra CUD scenarios from the cud-driver-testing reference. Every UPDATE/DELETE keeps the created row's key in WHERE. */
    static void cudExtras(Connection c, List<TestRecord> recs, File log, long wait, TableMetadata t,
                          ColumnMetadata key, String keyVal, List<ColumnMetadata> ins,
                          Map<String, String> seed, String tag, Map<String, String> a) {
        String tn = "[" + t.getTableName() + "]", kc = col(key), kv = "'" + keyVal + "'";
        int maxNull = Integer.parseInt(a.getOrDefault("cud-max-null-checks", "10"));
        int maxIn = Integer.parseInt(a.getOrDefault("cud-max-in-columns", "0"));

        add(c, recs, log, wait, t, "Key", "INSERT with key column", "INSERT INTO " + tn + " (" + kc + ") VALUES ('999999999999')", "INSERT", true);
        add(c, recs, log, wait, t, "Unknown column", "INSERT ... SELECT unknown column",
                "INSERT INTO " + tn + " (" + col(ins.isEmpty() ? key : ins.get(0)) + ") SELECT [NoSuchColumn_zz] FROM " + tn + " WHERE " + kc + " = '999999999999'", "INSERT", true);

        // INSERT ... SELECT that inserts nothing must not return the previous statement's generated key
        if (!ins.isEmpty()) {
            ColumnMetadata k = ins.get(0);
            TestRecord r = add(c, recs, log, wait, t, "Generated keys", "getGeneratedKeys after empty INSERT ... SELECT",
                    "INSERT INTO " + tn + " (" + col(k) + ") SELECT " + col(k) + " FROM " + tn + " WHERE " + kc + " = '999999999999'", "INSERT", false);
            if (!r.generatedKeys.isEmpty()) { r.status = "FAIL"; r.comments = "Stale generated key returned: " + r.generatedKeys; }
        }

        // each insertable column: INSERT with read-back
        for (ColumnMetadata k : ins) {
            String v = value(t, k, seed, tag + "i");
            TestRecord r = add(c, recs, log, wait, t, "Insert column", "INSERT " + k.getName() + " + read-back",
                    "INSERT INTO " + tn + " (" + col(k) + ") VALUES (" + v + ")", "INSERT", false);
            if (r.generatedKeys.isEmpty() || !"PASS".equals(r.status)) continue;
            String id = r.generatedKeys.split(",")[0];
            readBack(c, recs, log, wait, t, key, id, k, v, "INSERT");
            if (t.isDeleteSupported())
                add(c, recs, log, wait, t, "Cleanup", "DELETE row for " + k.getName(), "DELETE FROM " + tn + " WHERE " + kc + " = '" + id + "'", "DELETE", false);
        }

        if (t.isUpdateSupported()) {
            add(c, recs, log, wait, t, "Key", "UPDATE SET key = NULL", "UPDATE " + tn + " SET " + kc + " = NULL WHERE " + kc + " = " + kv, "UPDATE", true);
            if (!ins.isEmpty()) {
                ColumnMetadata k = ins.get(0);
                add(c, recs, log, wait, t, "Unknown column", "UPDATE SET unknown column", "UPDATE " + tn + " SET [NoSuchColumn_zz] = 'x' WHERE " + kc + " = " + kv, "UPDATE", true);
                add(c, recs, log, wait, t, "Unknown column", "UPDATE WHERE unknown column", "UPDATE " + tn + " SET " + col(k) + " = " + value(t, k, seed, tag) + " WHERE [NoSuchColumn_zz] = 'x' AND " + kc + " = " + kv, "UPDATE", true);
                add(c, recs, log, wait, t, "Key IN", "UPDATE key IN (x, x)",
                        "UPDATE " + tn + " SET " + col(k) + " = " + value(t, k, seed, tag + "d") + " WHERE " + kc + " IN (" + kv + ", " + kv + ")", "UPDATE", false);
                add(c, recs, log, wait, t, "Key IN", "UPDATE key IN ('abc','def')",
                        "UPDATE " + tn + " SET " + col(k) + " = " + value(t, k, seed, tag) + " WHERE " + kc + " IN ('abc', 'def')", "UPDATE", true);
            }
            // each updatable column with read-back
            for (ColumnMetadata k : ins) {
                String v = value(t, k, seed, tag + "r");
                TestRecord r = add(c, recs, log, wait, t, "Update column", "UPDATE " + k.getName() + " + read-back",
                        "UPDATE " + tn + " SET " + col(k) + " = " + v + " WHERE " + kc + " = " + kv, "UPDATE", false);
                if ("PASS".equals(r.status) && !"0".equals(r.rowsAffected)) readBack(c, recs, log, wait, t, key, keyVal, k, v, "UPDATE");
                add(c, recs, log, wait, t, "Wrong type", "UPDATE wrong type on " + k.getName(),
                        "UPDATE " + tn + " SET " + col(k) + " = " + wrongValue(k) + " WHERE " + kc + " = " + kv, "UPDATE", true);
            }
            // IN with a no-match list on every column: must write nothing
            int n = 0;
            for (ColumnMetadata k : t.getColumns()) {
                if (k.isPseudoColumn() || k.isInputOnly()) continue;
                if (maxIn > 0 && n++ >= maxIn) break;
                if (ins.isEmpty()) break;
                add(c, recs, log, wait, t, "IN no-match", "UPDATE ... AND " + k.getName() + " IN (no match)",
                        "UPDATE " + tn + " SET " + col(ins.get(0)) + " = " + value(t, ins.get(0), seed, tag) + " WHERE " + kc + " = " + kv + " AND " + col(k) + " IN ('zz_nomatch_1', 'zz_nomatch_2')", "UPDATE", true);
            }
        }

        if (t.isDeleteSupported()) {
            add(c, recs, log, wait, t, "Key IN", "DELETE key IN ('abc','def')", "DELETE FROM " + tn + " WHERE " + kc + " IN ('abc', 'def')", "DELETE", true);
            int n = 0;
            for (ColumnMetadata k : t.getColumns()) {
                if (k.isPseudoColumn() || k.isInputOnly() || k == key) continue;
                if (n++ >= maxNull) break;
                add(c, recs, log, wait, t, "= NULL", "DELETE ... AND " + k.getName() + " = NULL",
                        "DELETE FROM " + tn + " WHERE " + kc + " = " + kv + " AND " + col(k) + " = NULL", "DELETE", true);
            }
            n = 0;
            for (ColumnMetadata k : t.getColumns()) {
                if (k.isPseudoColumn() || k.isInputOnly() || k == key) continue;
                if (maxIn > 0 && n++ >= maxIn) break;
                add(c, recs, log, wait, t, "IN no-match", "DELETE ... AND " + k.getName() + " IN (no match)",
                        "DELETE FROM " + tn + " WHERE " + kc + " = " + kv + " AND " + col(k) + " IN ('zz_nomatch_1', 'zz_nomatch_2')", "DELETE", true);
            }
        }

        batchCheck(c, recs, t, tn, ins, seed, tag);
    }

    static void readBack(Connection c, List<TestRecord> recs, File log, long wait, TableMetadata t,
                         ColumnMetadata key, String id, ColumnMetadata k, String sqlValue, String op) {
        String sql = "SELECT " + col(k) + " FROM [" + t.getTableName() + "] WHERE " + col(key) + " = '" + id + "'";
        TestRecord r = TestRecord.of(t.getTableName(), "Read-back", op + " " + k.getName() + " persisted", sql);
        r.operation = "SELECT";
        long from = StaticDriverTester.size(log);
        String want = sqlValue.startsWith("'") ? sqlValue.substring(1, sqlValue.length() - 1).replace("''", "'") : sqlValue;
        try (Statement s = c.createStatement(); ResultSet x = s.executeQuery(sql)) {
            if (!x.next()) { r.status = "WARN"; r.result = "Row not found (may be asynchronous)"; }
            else {
                String got = x.getString(1);
                r.result = "Read back: " + got;
                if (got == null || got.isEmpty()) { r.status = "FAIL"; r.comments = "Value was accepted but not stored"; }
                else if (got.equalsIgnoreCase(want) || got.startsWith(want) || want.startsWith(got)) r.status = "PASS";
                else { r.status = "WARN"; r.comments = "Stored value differs from " + want + " (API may normalise)"; }
            }
        } catch (Exception e) {
            r.error = StaticDriverTester.msg(e); r.result = "ERROR: " + r.error; r.status = "WARN";
        }
        r.request = StaticDriverTester.captureRequest(log, from, wait);
        recs.add(r);
    }

    static void batchCheck(Connection c, List<TestRecord> recs, TableMetadata t, String tn,
                           List<ColumnMetadata> ins, Map<String, String> seed, String tag) {
        if (ins.isEmpty() || !t.isInsertSupported()) return;
        ColumnMetadata k = ins.get(0);
        String sql = "INSERT INTO " + tn + " (" + col(k) + ") VALUES (" + value(t, k, seed, tag + "b") + ")";
        TestRecord r = TestRecord.of(t.getTableName(), "Batch", "supportsBatchUpdates vs executeBatch", sql);
        r.operation = "INSERT";
        try {
            boolean claims = c.getMetaData().supportsBatchUpdates();
            try (Statement s = c.createStatement()) {
                s.addBatch(sql);
                int[] res = s.executeBatch();
                r.result = "metadata=" + claims + ", executeBatch ok (" + res.length + " result(s))";
                r.status = claims ? "PASS" : "WARN";
                if (!claims) r.comments = "supportsBatchUpdates() is false but executeBatch works";
            } catch (Exception e) {
                r.result = "metadata=" + claims + ", executeBatch failed: " + StaticDriverTester.msg(e);
                r.status = claims ? "FAIL" : "PASS";
                if (claims) r.comments = "supportsBatchUpdates() is true but executeBatch failed";
            }
        } catch (Exception e) { r.status = "WARN"; r.result = "ERROR: " + StaticDriverTester.msg(e); }
        recs.add(r);
    }

    static String col(ColumnMetadata k) { return "[" + k.getName() + "]"; }

    static String value(TableMetadata t, ColumnMetadata k, Map<String, String> seed, String tag) {
        String s = seed.get((t.getTableName() + "." + k.getName()).toLowerCase());
        if (s == null) s = seed.get(k.getName().toLowerCase());
        if (s != null) return "'" + s.replace("'", "''") + "'";
        String ty = k.getXsType().toLowerCase();
        if (!k.getAllowedValues().isEmpty()) return "'" + k.getAllowedValues().get(0) + "'";
        if (ty.contains("int") || ty.contains("decimal") || ty.contains("double") || ty.contains("long")) return "1";
        if (ty.contains("bool")) return "false";
        if (ty.contains("datetime")) return "'2024-01-01T00:00:00Z'";
        if (ty.contains("date")) return "'2024-01-01'";
        if (k.getName().toLowerCase().contains("email")) return "'cdata." + tag.toLowerCase() + "@example.com'";
        return "'cdata_" + tag + "_" + k.getName() + "'";
    }

    static String wrongValue(ColumnMetadata k) {
        String ty = k.getXsType().toLowerCase();
        if (ty.contains("int") || ty.contains("decimal") || ty.contains("double") || ty.contains("long")) return "'abc'";
        if (ty.contains("bool")) return "'maybe'";
        if (ty.contains("date")) return "'not-a-date'";
        return "NULL";
    }

    /** expectError: the statement should be refused (error or 0 rows); success is a FAIL. */
    static TestRecord add(Connection c, List<TestRecord> recs, File log, long wait, TableMetadata t,
                          String cat, String name, String sql, String op, boolean expectError) {
        TestRecord r = TestRecord.of(t.getTableName(), cat, name, sql);
        r.operation = op;
        long from = StaticDriverTester.size(log);
        try (Statement s = c.createStatement()) {
            int n = s.executeUpdate(sql, Statement.RETURN_GENERATED_KEYS);
            r.rowsAffected = String.valueOf(n);
            StringBuilder keys = new StringBuilder();
            try (ResultSet g = s.getGeneratedKeys()) {
                while (g != null && g.next()) { if (keys.length() > 0) keys.append(","); keys.append(g.getString(1)); }
            } catch (Exception ignore) {}
            r.generatedKeys = keys.toString();
            r.result = n + " row(s) affected";
            boolean bad = expectError && n > 0;
            r.status = bad ? "FAIL" : "PASS";
            if (bad) r.comments = "Statement succeeded but should have been refused";
        } catch (Exception e) {
            r.error = StaticDriverTester.msg(e);
            r.result = "ERROR: " + r.error;
            r.comments = StaticDriverTester.errorQuality(r.error);
            // API-side business-rule refusals of generated values are WARN, not driver bugs
            r.status = expectError ? "PASS" : "WARN";
        }
        r.request = StaticDriverTester.captureRequest(log, from, wait);
        recs.add(r);
        return r;
    }

    // ───────────────────────── output ─────────────────────────

    static Set<String> csv(String s) {
        Set<String> r = new LinkedHashSet<>();
        if (s != null) for (String x : s.split(",")) if (!x.isBlank()) r.add(x.trim().toLowerCase());
        return r;
    }

    static void write(File f, String mode, List<TestRecord> recs) throws IOException {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Sheet sh = wb.createSheet(mode.equals("proc") ? "Procedure Report" : mode.equals("cud") ? "CUD Report" : "Property Report");
            CellStyle wrap = wb.createCellStyle(); wrap.setWrapText(true); wrap.setVerticalAlignment(VerticalAlignment.TOP);
            String[] h = {"Object", "Category", "Operation", "Test Case", "Query", "Status", "Result", "Rows Affected", "Generated Keys", "Comments", "API Request"};
            Row hr = sh.createRow(0);
            for (int i = 0; i < h.length; i++) hr.createCell(i).setCellValue(h[i]);
            int n = 1;
            for (TestRecord r : recs) {
                Row row = sh.createRow(n++);
                String[] v = {r.object, r.category, r.operation, r.testCase, r.query, r.status, r.result,
                        r.rowsAffected, r.generatedKeys, r.comments, r.request};
                for (int i = 0; i < v.length; i++) {
                    Cell cell = row.createCell(i);
                    cell.setCellValue(v[i] == null ? "" : (v[i].length() > 32000 ? v[i].substring(0, 32000) : v[i]));
                    cell.setCellStyle(wrap);
                }
            }
            int[] w = {22, 18, 12, 34, 60, 10, 40, 12, 18, 40, 60};
            for (int i = 0; i < w.length; i++) sh.setColumnWidth(i, w[i] * 256);
            sh.createFreezePane(0, 1);
            try (OutputStream o = new FileOutputStream(f)) { wb.write(o); }
        }
    }
}
