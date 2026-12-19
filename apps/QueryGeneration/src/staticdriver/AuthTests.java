package staticdriver;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Authentication scenarios for the "Authentication" sheet. Credentials are never written to the report:
 * the Queries column shows property names with placeholders only.
 *
 *   1. documented authentication properties (help.htm, category Authentication / OAuth)
 *   2. valid connection string  -> connects AND a real data call works
 *   3. each secret (token / password / secret / key) replaced by an invalid value -> must fail with a meaningful error
 *   4. each secret omitted                                                         -> must fail with a meaningful error
 *   5. invalid AuthScheme value                                                    -> must fail and name the valid values
 *   6. identity properties (User / CompanyDomain / Subdomain / Account ...) omitted or invalid -> must fail
 */
public class AuthTests {

    static final Pattern SECRET = Pattern.compile("(?i).*(token|password|pwd|secret|apikey|api_key|key)$");
    static final Pattern IDENTITY = Pattern.compile("(?i)^(user|username|userid|companydomain|subdomain|account|accountid|domain|organization|tenant|url|server)$");

    static final Pattern PREFIX = Pattern.compile("^(?i)(jdbc:[A-Za-z0-9_]+:)");
    static String prefixOf(String conn) { Matcher m = PREFIX.matcher(conn); return m.find() ? m.group(1) : ""; }
    static String PFX = "";

    static Map<String, String> parse(String conn) {
        Map<String, String> m = new LinkedHashMap<>();
        PFX = prefixOf(conn);
        conn = conn.substring(PFX.length());
        for (String part : conn.split(";")) {
            int eq = part.indexOf('=');
            if (eq > 0) m.put(part.substring(0, eq).trim(), part.substring(eq + 1).trim());
        }
        return m;
    }

    static String build(Map<String, String> m) {
        StringBuilder sb = new StringBuilder(PFX);
        for (Map.Entry<String, String> e : m.entrySet()) sb.append(e.getKey()).append('=').append(e.getValue()).append(';');
        return sb.toString();
    }

    /** Names of the documented properties in a help.htm category ("Authentication", "OAuth"). */
    static List<String> categoryProperties(String doc, String category) {
        List<String> names = new ArrayList<>();
        Matcher c = Pattern.compile("href=\"#[A-Za-z0-9]+_c_" + category + "\"").matcher(doc);
        if (!c.find()) return names;
        Matcher e = Pattern.compile("(?i)</UL>|href=\"#[A-Za-z0-9]+_c_[A-Za-z0-9_]+\"").matcher(doc);
        int end = e.find(c.end()) ? e.start() : doc.length();
        Matcher m = Pattern.compile("href=\"#[A-Za-z0-9]+_p_([A-Za-z0-9_]+)\"").matcher(doc.substring(c.end(), end));
        while (m.find()) names.add(m.group(1));
        return names;
    }

    static TestRecord attempt(String object, String category, String name, String shown, String url, String probe,
                              boolean expectError, String mention) {
        TestRecord r = TestRecord.of(object, category, name, shown);
        r.operation = "CONNECT";
        try (Connection x = DriverManager.getConnection(url)) {
            String how = "connected";
            if (probe != null && !probe.isEmpty()) {
                try (Statement s = x.createStatement(); ResultSet rs = s.executeQuery(probe)) { rs.next(); how = "connected and `" + probe + "` ran"; }
            }
            r.result = how;
            if (expectError) { r.status = "FAIL"; r.comments = "Authentication analysis: the driver accepted a connection / call that must have been refused (" + name + ")."; }
            else { r.status = "PASS"; r.comments = "Authentication analysis: valid credentials accepted and a real API call succeeded."; }
        } catch (Exception e) {
            r.error = StaticDriverTester.msg(e);
            r.result = "ERROR: " + r.error;
            if (!expectError) { r.status = "FAIL"; r.comments = "Authentication analysis: valid credentials were refused. " + StaticDriverTester.errorQuality(r.error); }
            else if (StaticDriverTester.isCodeOnly(r.error)) {
                r.status = "FAIL";
                r.comments = "Authentication analysis: refused, but the message is only a status code / generic text - the user is not told what is wrong (" + name + ").";
            } else if (mention != null && !r.error.toLowerCase().contains(mention.toLowerCase())) {
                r.status = "WARN";
                r.comments = "Authentication analysis: refused with a message that does not mention '" + mention + "'. " + StaticDriverTester.errorQuality(r.error);
            } else {
                r.status = "PASS";
                r.comments = "Authentication analysis: refused with a meaningful error. " + StaticDriverTester.errorQuality(r.error);
            }
        }
        return r;
    }

    /** @param probe a read-only data query that really calls the API (token errors often appear only then) */
    static void run(String conn, String helpPath, String probe, List<TestRecord> recs) {
        Map<String, String> props = parse(conn);
        int start = recs.size();
        String doc = OpsRunner.readFile(helpPath);
        Map<String, String[]> docProps = OpsRunner.docProperties(helpPath);

        // 1. documentation
        LinkedHashSet<String> authProps = new LinkedHashSet<>();
        authProps.addAll(categoryProperties(doc, "Authentication"));
        authProps.addAll(categoryProperties(doc, "OAuth"));
        for (String p : authProps) {
            String[] d = docProps.get(p);
            TestRecord r = TestRecord.of(p, "Documentation", "Authentication property documented", "");
            r.operation = "DOC";
            r.status = d == null ? "WARN" : "PASS";
            r.result = d == null ? "Not found in help.htm" : "Type=" + d[0] + " Default=" + d[1] + (props.containsKey(p) ? "  (used in this connection)" : "");
            r.comments = d == null ? "" : "Authentication analysis: " + d[2];
            recs.add(r);
        }

        // 2. valid
        String shownValid = maskedList(props, props.keySet(), null);
        recs.add(attempt("Valid credentials", "Positive", "Connect with the supplied credentials and run a data query", shownValid, build(props), probe, false, null));

        // 3 + 4. secrets
        for (String k : props.keySet()) {
            if (!SECRET.matcher(k).matches() || k.equalsIgnoreCase("AuthScheme")) continue;
            Map<String, String> bad = new LinkedHashMap<>(props);
            bad.put(k, "INVALID_" + k + "_zz9");
            recs.add(attempt(k, "Negative", "Invalid " + k, maskedList(props, props.keySet(), k + "=INVALID_" + k + "_zz9"), build(bad), probe, true, null));
            Map<String, String> none = new LinkedHashMap<>(props);
            none.remove(k);
            recs.add(attempt(k, "Negative", "Missing " + k, maskedList(props, none.keySet(), null), build(none), probe, true, k));
        }
        // 5. AuthScheme
        for (String k : props.keySet()) if (k.equalsIgnoreCase("AuthScheme")) {
            Map<String, String> bad = new LinkedHashMap<>(props);
            bad.put(k, "NotAScheme");
            recs.add(attempt(k, "Negative", "Invalid AuthScheme value", maskedList(props, props.keySet(), k + "=NotAScheme"), build(bad), probe, true, "AuthScheme"));
        }
        // 6. identity
        for (String k : props.keySet()) {
            if (!IDENTITY.matcher(k).matches()) continue;
            Map<String, String> none = new LinkedHashMap<>(props);
            none.remove(k);
            recs.add(attempt(k, "Negative", "Missing " + k, maskedList(props, none.keySet(), null), build(none), probe, true, k));
            Map<String, String> bad = new LinkedHashMap<>(props);
            bad.put(k, "invalid_" + k.toLowerCase() + "_zz9");
            recs.add(attempt(k, "Negative", "Invalid " + k, maskedList(props, props.keySet(), k + "=invalid_" + k.toLowerCase() + "_zz9"), build(bad), probe, true, null));
        }
        // negative results mean nothing when the valid connection itself failed
        boolean validOk = false;
        for (int i = start; i < recs.size(); i++) if (recs.get(i).testCase.startsWith("Connect with the supplied")) validOk = "PASS".equals(recs.get(i).status);
        if (!validOk) for (int i = start; i < recs.size(); i++) {
            TestRecord r = recs.get(i);
            if ("Negative".equals(r.category)) {
                r.status = "WARN";
                r.comments = "INCONCLUSIVE: the connection with the supplied valid credentials failed, so this refusal cannot be attributed to the changed property. " + r.comments;
            }
        }
        // never let a secret reach the report, even when a driver message echoes it
        for (int i = start; i < recs.size(); i++) {
            TestRecord r = recs.get(i);
            for (Map.Entry<String, String> e : props.entrySet()) {
                if (!SECRET.matcher(e.getKey()).matches() || e.getValue().length() < 4) continue;
                r.result = r.result.replace(e.getValue(), "***"); r.error = r.error.replace(e.getValue(), "***");
                r.comments = r.comments.replace(e.getValue(), "***"); r.query = r.query.replace(e.getValue(), "***");
            }
        }
    }

    /** Connection string with secrets and identity values replaced by <...> placeholders, optionally with one property overridden. */
    static String maskedList(Map<String, String> props, Collection<String> keys, String override) {
        StringBuilder sb = new StringBuilder();
        String ok = override == null ? "" : override.substring(0, override.indexOf('='));
        for (String k : keys) {
            if (k.equalsIgnoreCase("Logfile") || k.equalsIgnoreCase("Verbosity")) continue;
            if (k.equalsIgnoreCase(ok)) { sb.append(override).append(';'); continue; }
            String v = props.get(k);
            boolean hide = SECRET.matcher(k).matches() && !k.equalsIgnoreCase("AuthScheme");
            sb.append(k).append('=').append(hide ? "<" + k + ">" : v).append(';');
        }
        return sb.toString();
    }
}
