package staticdriver;

import model.ColumnMetadata;
import model.TableMetadata;
import query.ResultValidator;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Where is each predicate of a query evaluated - on the API server, on the client (driver), or by
 * query slicing (one API request per value of an IN / OR list)?
 *
 * The verdict compares what the RSD DECLARES (other:supportedoperators / filterable / mirror) with what the
 * driver log shows it SENT. A query that returns the right rows but whose supported operator was
 * evaluated client-side is a FAIL ("filtering is handled on the client side").
 */
public class FilterAnalysis {

    public static class Pred {
        public String col, op;              // op normalised: = != < <= > >= IN NOT IN LIKE NOT LIKE CONTAINS NOT CONTAINS BETWEEN IS NULL IS NOT NULL
        public List<String> values = new ArrayList<>();
        public boolean viaOr;               // same-column OR of "=" predicates (treated like IN)
        public Boolean server;              // null = cannot be told (IS NULL ...)
        public String expect = "none";      // none | server | slicing
        public boolean hard;                // expectation comes from an explicit supportedoperators list
        public String note = "";
    }

    public static class Result {
        public String pushdown = "";        // label for the report column
        public String status = "PASS";      // PASS | WARN | FAIL, only about WHERE the filter ran
        public String analysis = "";        // text for the Comments column
        public int requests, valueRequests;
        public boolean slicing;
    }

    private static final String LIT = "'(?:[^']|'')*'|[^\\s,()]+";
    private static final Pattern PRED = Pattern.compile(
        "(?i)(NOT\\s+)?CONTAINS\\s*\\(\\s*\\[?(\\w+)\\]?\\s*,\\s*(" + LIT + ")\\s*\\)"
        + "|\\[?(\\w+)\\]?\\s+(?:(NOT\\s+)?IN\\s*\\(([^)]*)\\)"
        +   "|(NOT\\s+)?LIKE\\s+(" + LIT + ")"
        +   "|BETWEEN\\s+(" + LIT + ")\\s+AND\\s+(" + LIT + ")"
        +   "|IS\\s+(NOT\\s+)?NULL"
        +   "|(<=|>=|<>|!=|=|<|>)\\s*(" + LIT + "))");

    static String unq(String v) {
        v = v.trim();
        if (v.length() >= 2 && v.startsWith("'") && v.endsWith("'")) return v.substring(1, v.length() - 1).replace("''", "'");
        return v;
    }

    /** Splits the WHERE clause into its simple predicates. */
    public static List<Pred> predicates(String where) {
        List<Pred> out = new ArrayList<>();
        if (where == null) return out;
        Matcher m = PRED.matcher(where);
        while (m.find()) {
            Pred p = new Pred();
            if (m.group(2) != null) {
                p.col = m.group(2); p.op = (m.group(1) != null ? "NOT " : "") + "CONTAINS"; p.values.add(unq(m.group(3)));
            } else {
                p.col = m.group(4);
                if (m.group(6) != null) {
                    p.op = m.group(5) != null ? "NOT IN" : "IN";
                    for (String v : m.group(6).split(",(?=(?:[^']*'[^']*')*[^']*$)")) if (!v.isBlank()) p.values.add(unq(v));
                } else if (m.group(8) != null) {
                    p.op = m.group(7) != null ? "NOT LIKE" : "LIKE"; p.values.add(unq(m.group(8)).replace("%", ""));
                } else if (m.group(9) != null) {
                    p.op = "BETWEEN"; p.values.add(unq(m.group(9))); p.values.add(unq(m.group(10)));
                } else if (m.group(12) != null) {
                    p.op = m.group(12).equals("<>") ? "!=" : m.group(12); p.values.add(unq(m.group(13)));
                } else {
                    p.op = m.group(11) != null ? "IS NOT NULL" : "IS NULL";
                }
            }
            out.add(p);
        }
        // (c = a OR c = b) on one column behaves like c IN (a, b)
        String up = where.toUpperCase();
        if (up.contains(" OR ") && !out.isEmpty()) {
            Set<String> cols = new HashSet<>();
            boolean allEq = true;
            for (Pred p : out) { cols.add(p.col.toLowerCase()); if (!p.op.equals("=")) allEq = false; }
            if (cols.size() == 1 && allEq && !up.contains(" AND ")) {
                Pred merged = new Pred();
                merged.col = out.get(0).col; merged.op = "IN"; merged.viaOr = true;
                for (Pred p : out) merged.values.addAll(p.values);
                return new ArrayList<>(List.of(merged));
            }
        }
        return out;
    }

    private static Set<String> declaredOps(ColumnMetadata c) {
        Set<String> s = new LinkedHashSet<>();
        String d = c.getSupportedOperators();
        if (d != null) for (String x : d.split(",")) if (!x.isBlank()) s.add(x.trim().toUpperCase().replace("&LT;", "<").replace("&GT;", ">"));
        return s;
    }

    private static ColumnMetadata column(TableMetadata t, String name) {
        for (ColumnMetadata c : t.getColumns()) if (c.getName().equalsIgnoreCase(name)) return c;
        return null;
    }

    /** True if any form of the value occurs in the request text. */
    static boolean contains(String reqLower, String value) {
        if (value == null || value.isBlank()) return false;
        List<String> forms = new ArrayList<>();
        forms.add(value);
        forms.add(URLEncoder.encode(value, StandardCharsets.UTF_8));
        forms.add(value.replace(" ", "%20"));
        if (value.matches("\\d{4}-\\d{2}-\\d{2}[T ].*")) forms.add(value.substring(0, 10));
        if (value.matches("-?\\d+\\.0+")) forms.add(value.substring(0, value.indexOf('.')));
        // whole-token match: the value must not be glued to letters or digits ("1" must not match in "api/v1" or "limit=500")
        for (String f : forms) {
            String fl = f.toLowerCase();
            int i = reqLower.indexOf(fl);
            while (i >= 0) {
                boolean left = i == 0 || !Character.isLetterOrDigit(reqLower.charAt(i - 1));
                int e = i + fl.length();
                boolean right = e >= reqLower.length() || !Character.isLetterOrDigit(reqLower.charAt(e));
                if (left && right) return true;
                i = reqLower.indexOf(fl, i + 1);
            }
        }
        return false;
    }

    /**
     * @param requests every outgoing request the query caused (driver log, in order)
     * @param baselineRequest the request of the unfiltered SELECT *
     */
    public static Result analyse(String query, TableMetadata t, String baselineRequest, List<String> requests) {
        Result res = new Result();
        res.requests = requests.size();
        String where = ResultValidator.extractWhere(query);
        List<Pred> preds = predicates(where);
        if (preds.isEmpty()) { res.pushdown = ""; return res; }
        if (requests.isEmpty()) {
            res.pushdown = "Not determinable (no request captured)";
            res.analysis = "No outgoing API request was found in the driver log (cached or served locally?).";
            return res;
        }
        String all = String.join("\n", requests).toLowerCase();
        String base = baselineRequest == null ? "" : baselineRequest.toLowerCase();

        List<String> srv = new ArrayList<>(), cli = new ArrayList<>(), design = new ArrayList<>(), undet = new ArrayList<>();
        String failMsg = "", warnMsg = "";
        for (Pred p : preds) {
            ColumnMetadata c = column(t, p.col);
            String label = p.col + " " + p.op + (p.viaOr ? " (OR)" : "");
            // where was it evaluated?
            if (p.values.isEmpty()) { p.server = null; }
            else {
                boolean any = false;
                for (String v : p.values) {
                    boolean inReq = contains(all, v), inBase = contains(base, v);
                    if (inReq && !inBase) any = true;
                    if (p.op.equals("BETWEEN") && !(inReq && !inBase)) { any = false; break; }
                }
                p.server = any;
            }
            // what did the RSD promise?
            Set<String> decl = c == null ? Set.of() : declaredOps(c);
            boolean mirrorOrInput = c != null && (c.isMirror() || c.isInputOnly());
            boolean explicit = !decl.isEmpty();
            if (c != null && !explicit && (c.isFilterable() || mirrorOrInput)) decl = Set.of("=");
            if (decl.contains(p.op)) p.expect = "server";
            else if (p.op.equals("IN") && decl.contains("=")) p.expect = "slicing";
            p.hard = explicit || mirrorOrInput;
            if (c != null && (c.isMirror() || c.isInputOnly()) && p.op.equals("IN") && decl.contains("=") && !decl.contains("IN")) p.expect = "slicing";

            int hit = 0;
            if (p.op.equals("IN") && p.values.size() > 1) {
                for (String r : requests) { String rl = r.toLowerCase(); for (String v : p.values) if (contains(rl, v) && !contains(base, v)) { hit++; break; } }
                res.valueRequests = hit;
                if (hit >= 2) res.slicing = true;
            }

            if (p.server == null) { undet.add(label); continue; }
            if (p.server) {
                String how = p.op.equals("IN") && hit >= 2 ? " via query slicing (" + hit + " requests)" : "";
                srv.add(label + how);
                if (p.expect.equals("none")) design.add(label + " was pushed to the API although the RSD does not list " + p.op + " as supported");
            } else {
                cli.add(label);
                if (!p.expect.equals("none")) {
                    String m = p.col + " " + p.op + " is declared server-side in the RSD"
                        + (p.expect.equals("slicing") ? " (= is supported, so IN / OR should be sliced into one request per value)" : "")
                        + " but it was evaluated on the client side";
                    if (p.hard) failMsg += (failMsg.isEmpty() ? "" : "; ") + m; else warnMsg += (warnMsg.isEmpty() ? "" : "; ") + m;
                } else {
                    design.add(p.col + " " + p.op + " is not in the RSD's supported operators, so client-side evaluation is by design");
                }
            }
        }

        boolean s = !srv.isEmpty(), c = !cli.isEmpty();
        res.pushdown = res.slicing && !c ? "Query slicing (" + res.valueRequests + " requests)"
                : s && c ? "Partial (mixed)" : s ? "Server-side" : c ? "Client-side" : "Not determinable";
        if (!failMsg.isEmpty()) res.status = "FAIL"; else if (!warnMsg.isEmpty()) res.status = "WARN";

        StringBuilder a = new StringBuilder();
        a.append("API: ").append(firstLine(requests.get(0)));
        a.append(requests.size() > 1 ? "  (+" + (requests.size() - 1) + " more request(s))" : "").append(". ");
        if (!srv.isEmpty()) a.append("Server-side: ").append(String.join(", ", srv)).append(". ");
        if (!cli.isEmpty()) a.append("Client-side: ").append(String.join(", ", cli)).append(". ");
        if (!undet.isEmpty()) a.append("Not determinable from the request: ").append(String.join(", ", undet)).append(". ");
        if (res.slicing) a.append("Query slicing: ").append(res.valueRequests).append(" request(s) for ").append(preds.get(0).values.size()).append(" values. ");
        if (!failMsg.isEmpty()) a.append("PROBLEM: ").append(failMsg).append(". ");
        if (!warnMsg.isEmpty()) a.append("CHECK: ").append(warnMsg).append(" (filterable in the RSD without an explicit operator list). ");
        if (!design.isEmpty()) a.append("Note: ").append(String.join("; ", design)).append(". ");
        res.analysis = a.toString().trim();
        return res;
    }

    static String firstLine(String r) {
        String l = r.split("\\r?\\n")[0].trim();
        return l.length() > 220 ? l.substring(0, 220) + "..." : l;
    }
}
