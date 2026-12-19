package staticdriver;

import model.ColumnMetadata;
import model.TableMetadata;

import java.io.File;
import java.sql.*;
import java.util.*;

/**
 * INSERT / UPDATE / DELETE tests with the LIMITED strategy (spec 14-19):
 *   INSERT : (1) without required columns, (2) required columns / all insertable columns, (3) invalid value per column,
 *            (4) NULL values, (5) read-only column, plus the BatchSize check.
 *   UPDATE : valid values per updatable column, multi-column, invalid values, nullable -> NULL, required -> NULL,
 *            read-only / updatable=false columns, several rows with IN.
 *   DELETE : equality, IN with existing ids, IN with non-existing ids.
 * Column eligibility comes from the RSD attributes insertable / updatable / readonly (other:isInsertable, other:isUpdateable).
 * Every statement also records the API requests it caused; UPDATE / DELETE only touch rows this run created.
 */
public class CudTests {

    final Connection c, batchConn;
    final File log, batchLog;
    final long wait;
    final List<TestRecord> recs;
    final Map<String, String> seed;
    final String tag;
    final boolean cleanup;
    final Map<String, List<String>> leftovers = new LinkedHashMap<>();

    CudTests(Connection c, File log, Connection batchConn, File batchLog, long wait, List<TestRecord> recs,
             Map<String, String> seed, String tag, boolean cleanup) {
        this.c = c; this.log = log; this.batchConn = batchConn; this.batchLog = batchLog; this.wait = wait;
        this.recs = recs; this.seed = seed; this.tag = tag; this.cleanup = cleanup;
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    static String q(String n) { return "[" + n + "]"; }

    static String lit(ColumnMetadata k, String v) {
        if (v == null) return "NULL";
        return k.getDisplayType().equals("numeric") || k.getDisplayType().equals("boolean") ? v : "'" + v.replace("'", "''") + "'";
    }

    static String badValue(ColumnMetadata k) {
        if (!k.getAllowedValues().isEmpty()) return "'INVALID_ENUM_VALUE_XYZ'";
        switch (k.getDisplayType()) {
            case "numeric": return "'abc'";
            case "boolean": return "'maybe'";
            case "datetime": return "'not-a-date'";
            default: return null;     // any text is a valid string
        }
    }

    TestRecord rec(TableMetadata t, String op, String category, String testCase, String sql) {
        TestRecord r = TestRecord.of(t.getTableName(), category, testCase, sql);
        r.operation = op;
        return r;
    }

    /** Runs one statement; returns the record (status decided by the caller via {@link #judge}). */
    TestRecord exec(Connection cn, File lg, TableMetadata t, String op, String category, String name, String sql) {
        TestRecord r = rec(t, op, category, name, sql);
        long from = StaticDriverTester.size(lg);
        try (Statement s = cn.createStatement()) {
            int n = s.executeUpdate(sql, Statement.RETURN_GENERATED_KEYS);
            r.rowsAffected = String.valueOf(n);
            r.actualRows = n;
            StringBuilder keys = new StringBuilder();
            try (ResultSet g = s.getGeneratedKeys()) {
                while (g != null && g.next()) { if (keys.length() > 0) keys.append(","); keys.append(g.getString(1)); }
            } catch (Exception ignore) {}
            r.generatedKeys = keys.toString();
            r.result = n + " row(s) affected" + (r.generatedKeys.isEmpty() ? "" : "; generated key(s): " + r.generatedKeys);
        } catch (Exception e) {
            r.error = StaticDriverTester.msg(e);
            r.result = "ERROR: " + r.error;
        }
        List<String> reqs = StaticDriverTester.captureRequests(lg, from, wait);
        r.request = String.join("\n\n", reqs);
        r.requestCount = reqs.size();
        r.faAnalysis = apiLine(reqs);
        return r;
    }

    static String apiLine(List<String> reqs) {
        if (reqs.isEmpty()) return "No outgoing API request found in the driver log (statement refused by the driver before calling the API, or not logged).";
        StringBuilder sb = new StringBuilder(reqs.size() + " API request(s): ");
        for (int i = 0; i < reqs.size() && i < 4; i++) {
            if (i > 0) sb.append(" ; ");
            sb.append(FilterAnalysis.firstLine(reqs.get(i)));
            String body = reqs.get(i).contains("\n") ? reqs.get(i).substring(reqs.get(i).indexOf('\n')).trim().replaceAll("\\s+", " ") : "";
            if (!body.isEmpty()) sb.append(" body ").append(body.length() > 160 ? body.substring(0, 160) + "..." : body);
        }
        if (reqs.size() > 4) sb.append(" ; ...");
        return sb.toString();
    }

    /** Expect-success: error = WARN (API business rule or seed) unless the driver itself rejected a valid statement. */
    TestRecord ok(TestRecord r, String note) {
        if (!r.error.isEmpty()) {
            r.status = "WARN";
            r.comments = "API analysis: " + r.faAnalysis + " | The statement was refused: " + StaticDriverTester.errorQuality(r.error)
                    + " Check whether this is an API business rule / seed value (WARN) or a driver problem (then FAIL).";
        } else {
            r.status = "PASS";
            r.comments = "API analysis: " + r.faAnalysis + (note.isEmpty() ? "" : " | " + note);
        }
        recs.add(r);
        return r;
    }

    /** Expect-refusal. mention = column / text the error should name; may be null. */
    TestRecord refused(TestRecord r, String mention, String what) {
        if (!r.error.isEmpty()) {
            boolean generic = StaticDriverTester.isCodeOnly(r.error);
            boolean names = mention == null || r.error.toLowerCase().contains(mention.toLowerCase());
            if (generic) {
                r.status = "FAIL";
                r.comments = "API analysis: " + r.faAnalysis + " | The statement was refused but the error carries only a status code / generic text - " + what + ".";
            } else if (!names) {
                r.status = "WARN";
                r.comments = "API analysis: " + r.faAnalysis + " | Refused with a message that does not name '" + mention + "': " + what + ".";
            } else {
                r.status = "PASS";
                r.comments = "API analysis: " + r.faAnalysis + " | Refused with a meaningful error naming '" + mention + "'.";
            }
        } else if (r.actualRows != null && r.actualRows > 0) {
            r.status = "FAIL";
            r.comments = "API analysis: " + r.faAnalysis + " | The statement succeeded (" + r.rowsAffected + " row(s) affected) but should have been refused: " + what + ".";
        } else {
            r.status = "WARN";
            r.comments = "API analysis: " + r.faAnalysis + " | No error and 0 rows affected - the invalid statement was silently ignored: " + what + ".";
        }
        recs.add(r);
        return r;
    }

    String firstKey(TestRecord r) { return r.generatedKeys.isEmpty() ? null : r.generatedKeys.split(",")[0].trim(); }

    /** Reads the row back and compares the given columns (column -> SQL literal). */
    TestRecord verify(TableMetadata t, ColumnMetadata key, String id, Map<ColumnMetadata, String> expected, String op, String name) {
        StringBuilder cols = new StringBuilder();
        for (ColumnMetadata k : expected.keySet()) { if (cols.length() > 0) cols.append(", "); cols.append(q(k.getName())); }
        String sql = "SELECT " + cols + " FROM " + q(t.getTableName()) + " WHERE " + q(key.getName()) + " = " + lit(key, id);
        TestRecord r = rec(t, "SELECT", "Read-back", name, sql);
        long from = StaticDriverTester.size(log);
        try (Statement s = c.createStatement(); ResultSet x = s.executeQuery(sql)) {
            if (!x.next()) { r.status = "FAIL"; r.result = "Row " + id + " not found after " + op; r.comments = "The row is missing in the source."; }
            else {
                List<String> diff = new ArrayList<>();
                int i = 1;
                StringBuilder got = new StringBuilder();
                for (Map.Entry<ColumnMetadata, String> e : expected.entrySet()) {
                    String g = x.getString(i++), want = e.getValue() == null || e.getValue().equalsIgnoreCase("NULL") ? null
                            : e.getValue().startsWith("'") ? e.getValue().substring(1, e.getValue().length() - 1).replace("''", "'") : e.getValue();
                    got.append(e.getKey().getName()).append("=").append(g).append("; ");
                    if (!same(g, want)) diff.add(e.getKey().getName() + ": expected " + want + ", stored " + g);
                }
                r.result = "Read back: " + got.toString().trim();
                r.status = diff.isEmpty() ? "PASS" : "FAIL";
                r.comments = diff.isEmpty() ? "The stored values match the " + op + " statement."
                        : "The source does not match the executed " + op + ": " + String.join("; ", diff) + ". Compare with the raw API response before reporting (API may normalise).";
            }
        } catch (Exception e) {
            r.error = StaticDriverTester.msg(e); r.result = "ERROR: " + r.error; r.status = "WARN"; r.comments = "Read-back failed.";
        }
        List<String> reqs = StaticDriverTester.captureRequests(log, from, wait);
        r.request = String.join("\n\n", reqs);
        r.comments = "API analysis: " + apiLine(reqs) + " | " + r.comments;
        recs.add(r);
        return r;
    }

    static boolean same(String got, String want) {
        if (want == null) return got == null || got.isEmpty();
        if (got == null) return false;
        if (got.equalsIgnoreCase(want)) return true;
        try { return new java.math.BigDecimal(got.trim()).compareTo(new java.math.BigDecimal(want.trim())) == 0; } catch (Exception ignore) {}
        return got.startsWith(want) || want.startsWith(got) || got.replace("T", " ").startsWith(want.replace("T", " ").replace("Z", ""));
    }

    // ── per table ────────────────────────────────────────────────────────────

    void runTable(TableMetadata t) {
        String tn = q(t.getTableName());
        System.out.println("CUD " + t.getTableName());
        List<ColumnMetadata> ins = new ArrayList<>(), req = new ArrayList<>(), upd = new ArrayList<>(), ro = new ArrayList<>(), nonUpd = new ArrayList<>();
        List<ColumnMetadata> keys = new ArrayList<>();
        for (ColumnMetadata k : t.getColumns()) {
            if (k.isPseudoColumn()) continue;
            if (k.isKey()) keys.add(k);
            if (k.canInsert() && !k.isKey()) { ins.add(k); if (k.isInsertRequired() || k.isRequired()) req.add(k); }
            if (k.canUpdate() && !k.isKey()) upd.add(k);
            if (!k.isKey() && (k.isReadonly() || Boolean.FALSE.equals(k.getInsertable()))) ro.add(k);
            if (!k.isKey() && (k.isReadonly() || Boolean.FALSE.equals(k.getUpdatable()))) nonUpd.add(k);
        }
        ColumnMetadata key = keys.isEmpty() ? null : keys.get(0);
        boolean singleKey = keys.size() == 1;

        if (!t.isInsertSupported() && !t.isUpdateSupported() && !t.isDeleteSupported()) {
            TestRecord r = exec(c, log, t, "INSERT", "Read-only object", "INSERT on a read-only object",
                    "INSERT INTO " + tn + " (" + q(t.getColumns().get(0).getName()) + ") VALUES ('x')");
            refused(r, null, "the object has no INSERT / UPDATE / DELETE script in the RSD");
            return;
        }
        List<String> created = new ArrayList<>();

        // ───── INSERT ─────
        List<ColumnMetadata> base = req.isEmpty() ? (ins.isEmpty() ? List.of() : List.of(ins.get(0))) : req;
        if (t.isInsertSupported() && !ins.isEmpty()) {
            // 1. without required columns
            if (!req.isEmpty()) {
                ColumnMetadata other = null;
                for (ColumnMetadata k : ins) if (!req.contains(k)) { other = k; break; }
                String sql = other == null ? "INSERT INTO " + tn + " (" + q(key == null ? ins.get(0).getName() : key.getName()) + ") VALUES (1)"
                        : "INSERT INTO " + tn + " (" + q(other.getName()) + ") VALUES (" + OpsRunner.value(t, other, seed, tag) + ")";
                TestRecord r = exec(c, log, t, "INSERT", "INSERT", "INSERT without required column(s) " + names(req), sql);
                String reqName = req.get(0).getName();
                if (r.error.isEmpty() && firstKey(r) != null) created.add(firstKey(r));
                refused(r, reqName, "the error should say which required column(s) are missing (" + names(req) + ")");
            }
            // 2a. required columns, valid values
            Map<ColumnMetadata, String> vals = new LinkedHashMap<>();
            for (ColumnMetadata k : base) vals.put(k, OpsRunner.value(t, k, seed, tag + "a"));
            TestRecord rA = exec(c, log, t, "INSERT", "INSERT", "INSERT with " + (req.isEmpty() ? "one insertable column" : "all required columns") + " (valid values)", insertSql(tn, vals));
            ok(rA, "");
            String idA = firstKey(rA);
            if (idA != null && rA.error.isEmpty()) { created.add(idA); if (key != null && singleKey) verify(t, key, idA, vals, "INSERT", "Inserted data matches (required columns)"); }
            // 2b. every insertable column
            if (ins.size() > base.size()) {
                Map<ColumnMetadata, String> all = new LinkedHashMap<>();
                for (ColumnMetadata k : ins) all.put(k, OpsRunner.value(t, k, seed, tag + "b"));
                TestRecord rB = exec(c, log, t, "INSERT", "INSERT", "INSERT with ALL insertable columns (" + ins.size() + ") and valid values", insertSql(tn, all));
                ok(rB, "WARN here usually means the placeholder value of one column breaks an API business rule: bisect with the single-column INSERTs.");
                String idB = firstKey(rB);
                if (idB != null && rB.error.isEmpty()) { created.add(idB); if (key != null && singleKey) verify(t, key, idB, all, "INSERT", "Inserted data matches (all insertable columns)"); }
            }
            // 3. invalid value in individual columns (one per data type, max 3)
            Set<String> seenTypes = new HashSet<>();
            int bad = 0;
            for (ColumnMetadata k : ins) {
                String b = badValue(k);
                if (b == null || bad >= 3 || !seenTypes.add(k.getAllowedValues().isEmpty() ? k.getDisplayType() : "enum")) continue;
                Map<ColumnMetadata, String> m = new LinkedHashMap<>();
                for (ColumnMetadata r0 : req) m.put(r0, OpsRunner.value(t, r0, seed, tag + "c"));
                m.put(k, b);
                TestRecord r = exec(c, log, t, "INSERT", "INSERT", "INSERT invalid value in " + k.getName() + " [" + k.getDisplayType() + "]", insertSql(tn, m));
                if (r.error.isEmpty() && firstKey(r) != null) created.add(firstKey(r));
                refused(r, k.getAllowedValues().isEmpty() ? k.getName() : null, "an invalid " + k.getDisplayType() + " value must be rejected with a clear message");
                bad++;
            }
            // 4. NULL values
            ColumnMetadata nullable = null;
            for (ColumnMetadata k : ins) if (!req.contains(k)) { nullable = k; break; }
            if (nullable != null) {
                Map<ColumnMetadata, String> m = new LinkedHashMap<>();
                for (ColumnMetadata r0 : req) m.put(r0, OpsRunner.value(t, r0, seed, tag + "d"));
                m.put(nullable, "NULL");
                TestRecord r = exec(c, log, t, "INSERT", "INSERT", "INSERT NULL into nullable column " + nullable.getName(), insertSql(tn, m));
                ok(r, "");
                String id = firstKey(r);
                if (id != null && r.error.isEmpty()) { created.add(id); if (key != null && singleKey) verify(t, key, id, Map.of(nullable, "NULL"), "INSERT", "NULL stored for " + nullable.getName()); }
            }
            if (!req.isEmpty()) {
                ColumnMetadata k = req.get(0);
                Map<ColumnMetadata, String> m = new LinkedHashMap<>();
                for (ColumnMetadata r0 : req) m.put(r0, OpsRunner.value(t, r0, seed, tag + "e"));
                m.put(k, "NULL");
                TestRecord r = exec(c, log, t, "INSERT", "INSERT", "INSERT NULL into required column " + k.getName(), insertSql(tn, m));
                if (r.error.isEmpty() && firstKey(r) != null) created.add(firstKey(r));
                refused(r, k.getName(), "NULL must not be accepted for a required column");
            }
            // 5. read-only column
            if (!ro.isEmpty()) {
                ColumnMetadata k = ro.get(0);
                Map<ColumnMetadata, String> m = new LinkedHashMap<>();
                for (ColumnMetadata r0 : base) m.put(r0, OpsRunner.value(t, r0, seed, tag + "f"));
                m.put(k, OpsRunner.value(t, k, seed, tag));
                TestRecord r = exec(c, log, t, "INSERT", "INSERT", "INSERT into read-only column " + k.getName(), insertSql(tn, m));
                if (r.error.isEmpty() && firstKey(r) != null) created.add(firstKey(r));
                refused(r, k.getName(), "the driver should say the column is read-only / cannot be inserted");
            }
            created.addAll(batchTest(t, tn, base));
        } else if (!t.isInsertSupported()) {
            ColumnMetadata k = t.getColumns().get(0);
            TestRecord r = exec(c, log, t, "INSERT", "Read-only object", "INSERT not supported by this object", "INSERT INTO " + tn + " (" + q(k.getName()) + ") VALUES (" + OpsRunner.value(t, k, seed, tag) + ")");
            refused(r, null, "the RSD has no POST script, INSERT must be refused");
        }

        // ───── UPDATE ─────
        if (t.isUpdateSupported() && key != null && singleKey && created.size() >= 1) {
            String id = created.get(0);
            String where = " WHERE " + q(key.getName()) + " = " + lit(key, id);
            int single = 0;
            for (ColumnMetadata k : upd) {
                if (single++ >= 5) break;
                String v = OpsRunner.value(t, k, seed, tag + "u");
                TestRecord r = exec(c, log, t, "UPDATE", "UPDATE", "UPDATE " + k.getName() + " (valid value)", "UPDATE " + tn + " SET " + q(k.getName()) + " = " + v + where);
                ok(r, "");
                if (r.error.isEmpty()) verify(t, key, id, Map.of(k, v), "UPDATE", "Updated value persisted: " + k.getName());
            }
            if (upd.size() >= 2) {
                ColumnMetadata a = upd.get(0), b = upd.get(1);
                String va = OpsRunner.value(t, a, seed, tag + "m"), vb = OpsRunner.value(t, b, seed, tag + "m");
                TestRecord r = exec(c, log, t, "UPDATE", "UPDATE", "UPDATE several columns in one statement (" + a.getName() + ", " + b.getName() + ")",
                        "UPDATE " + tn + " SET " + q(a.getName()) + " = " + va + ", " + q(b.getName()) + " = " + vb + where);
                ok(r, "");
                if (r.error.isEmpty()) { Map<ColumnMetadata, String> m = new LinkedHashMap<>(); m.put(a, va); m.put(b, vb); verify(t, key, id, m, "UPDATE", "Multi-column update persisted"); }
            }
            int badU = 0; Set<String> seen = new HashSet<>();
            for (ColumnMetadata k : upd) {
                String b = badValue(k);
                if (b == null || badU >= 3 || !seen.add(k.getAllowedValues().isEmpty() ? k.getDisplayType() : "enum")) continue;
                TestRecord r = exec(c, log, t, "UPDATE", "UPDATE", "UPDATE invalid value in " + k.getName() + " [" + k.getDisplayType() + "]", "UPDATE " + tn + " SET " + q(k.getName()) + " = " + b + where);
                refused(r, k.getAllowedValues().isEmpty() ? k.getName() : null, "an invalid value must be rejected with a clear message");
                badU++;
            }
            ColumnMetadata nul = null;
            for (ColumnMetadata k : upd) if (!req.contains(k)) { nul = k; break; }
            if (nul != null) {
                String v = OpsRunner.value(t, nul, seed, tag + "n");
                TestRecord pre = exec(c, log, t, "UPDATE", "UPDATE", "UPDATE " + nul.getName() + " to a value (before NULL)", "UPDATE " + tn + " SET " + q(nul.getName()) + " = " + v + where);
                ok(pre, "");
                TestRecord r = exec(c, log, t, "UPDATE", "UPDATE", "UPDATE nullable column " + nul.getName() + " to NULL", "UPDATE " + tn + " SET " + q(nul.getName()) + " = NULL" + where);
                ok(r, "");
                if (r.error.isEmpty()) {
                    TestRecord vr = verify(t, key, id, Map.of(nul, "NULL"), "UPDATE", "NULL stored by UPDATE: " + nul.getName());
                    if (vr.status.equals("FAIL")) {
                        vr.comments += " | The driver reported the UPDATE as successful (" + r.rowsAffected + " row(s)) but the value was not cleared: the NULL assignment is skipped. Compare with a raw API call using {\"field\": null}: if the API clears it this is a driver bug.";
                        r.status = "FAIL"; r.comments += " | Value not cleared (see read-back).";
                    }
                }
            }
            for (ColumnMetadata k : req) {
                if (!k.canUpdate()) continue;
                TestRecord r = exec(c, log, t, "UPDATE", "UPDATE", "UPDATE required column " + k.getName() + " to NULL", "UPDATE " + tn + " SET " + q(k.getName()) + " = NULL" + where);
                refused(r, k.getName(), "NULL must not be accepted for a required column");
                break;
            }
            int nu = 0;
            for (ColumnMetadata k : nonUpd) {
                if (nu++ >= 2) break;
                TestRecord r = exec(c, log, t, "UPDATE", "UPDATE", "UPDATE " + (k.isReadonly() ? "read-only" : "updatable=false") + " column " + k.getName(),
                        "UPDATE " + tn + " SET " + q(k.getName()) + " = " + OpsRunner.value(t, k, seed, tag + "r") + where);
                refused(r, k.getName(), "the driver should say the column cannot be updated");
            }
            if (created.size() >= 2 && !upd.isEmpty()) {
                String id2 = created.get(1);
                ColumnMetadata k = upd.get(0);
                String v = OpsRunner.value(t, k, seed, tag + "i");
                TestRecord r = exec(c, log, t, "UPDATE", "UPDATE", "UPDATE multiple rows with IN (" + id + ", " + id2 + ")",
                        "UPDATE " + tn + " SET " + q(k.getName()) + " = " + v + " WHERE " + q(key.getName()) + " IN (" + lit(key, id) + ", " + lit(key, id2) + ")");
                ok(r, "Expected 2 row(s) affected and (when the API has no bulk update) 2 separate write requests; seen " + r.requestCount + " request(s), " + r.rowsAffected + " affected.");
                if (r.error.isEmpty()) {
                    if (r.actualRows != null && r.actualRows != 2) { r.status = "FAIL"; r.comments += " | Only " + r.actualRows + " of 2 rows reported as updated."; }
                    verify(t, key, id, Map.of(k, v), "UPDATE ... IN", "Row 1 updated by IN");
                    verify(t, key, id2, Map.of(k, v), "UPDATE ... IN", "Row 2 updated by IN");
                }
            }
        }

        // ───── DELETE ─────
        if (t.isDeleteSupported() && key != null && singleKey) {
            List<String> pool = new ArrayList<>(created);
            if (pool.size() >= 1) {
                String id = pool.remove(pool.size() - 1);
                TestRecord r = exec(c, log, t, "DELETE", "DELETE", "DELETE with equality", "DELETE FROM " + tn + " WHERE " + q(key.getName()) + " = " + lit(key, id));
                ok(r, "");
                if (r.error.isEmpty()) {
                    if (r.actualRows != null && r.actualRows != 1) { r.status = "FAIL"; r.comments += " | Expected 1 row affected."; }
                    created.remove(id);
                    goneCheck(t, key, id);
                }
            }
            if (pool.size() >= 2) {
                String a = pool.get(0), b = pool.get(1);
                TestRecord r = exec(c, log, t, "DELETE", "DELETE", "DELETE with IN, multiple existing ids", "DELETE FROM " + tn + " WHERE " + q(key.getName()) + " IN (" + lit(key, a) + ", " + lit(key, b) + ")");
                ok(r, "Expected 2 row(s) affected; when the API deletes one id per call, 2 separate requests should be visible (seen " + r.requestCount + ").");
                if (r.error.isEmpty()) {
                    if (r.actualRows != null && r.actualRows != 2) { r.status = "FAIL"; r.comments += " | Expected 2 rows affected."; }
                    created.remove(a); created.remove(b);
                    goneCheck(t, key, a); goneCheck(t, key, b);
                }
            }
            String n1 = key.getDisplayType().equals("numeric") ? "999999999" : "'zz_nonexistent_1'", n2 = key.getDisplayType().equals("numeric") ? "999999998" : "'zz_nonexistent_2'";
            TestRecord r = exec(c, log, t, "DELETE", "DELETE", "DELETE with IN, non-existing ids", "DELETE FROM " + tn + " WHERE " + q(key.getName()) + " IN (" + n1 + ", " + n2 + ")");
            if (!r.error.isEmpty()) {
                r.status = "WARN";
                String low = r.error.toLowerCase();
                r.comments = "API analysis: " + r.faAnalysis + " | The driver raised an error for ids that do not exist" + (low.contains("404") || low.contains("not found") ? " (the API answered 404: the driver should ignore a 404 for a missing record - compare with spec 10.1)" : "") + ". " + StaticDriverTester.errorQuality(r.error);
                recs.add(r);
            } else {
                r.status = r.actualRows != null && r.actualRows == 0 ? "PASS" : "FAIL";
                r.comments = "API analysis: " + r.faAnalysis + " | " + (r.status.equals("PASS") ? "No error and 0 rows affected for ids that do not exist." : "Rows reported as deleted although the ids do not exist.");
                recs.add(r);
            }
        } else if (!t.isDeleteSupported()) {
            // nothing to do; rows are listed as leftovers below
        }

        // clean up whatever is still left (only rows this run created)
        if (!created.isEmpty()) {
            if (t.isDeleteSupported() && key != null && cleanup) {
                for (String id : new ArrayList<>(created)) {
                    TestRecord r = exec(c, log, t, "DELETE", "Cleanup", "Cleanup: delete created row " + id, "DELETE FROM " + tn + " WHERE " + q(key.getName()) + " = " + lit(key, id));
                    ok(r, "");
                    if (r.error.isEmpty()) created.remove(id);
                }
            }
            if (!created.isEmpty()) leftovers.put(t.getTableName(), created);
        }
    }

    void goneCheck(TableMetadata t, ColumnMetadata key, String id) {
        String sql = "SELECT " + q(key.getName()) + " FROM " + q(t.getTableName()) + " WHERE " + q(key.getName()) + " = " + lit(key, id);
        TestRecord r = rec(t, "SELECT", "Read-back", "Row " + id + " is gone after DELETE", sql);
        long from = StaticDriverTester.size(log);
        try (Statement s = c.createStatement(); ResultSet x = s.executeQuery(sql)) {
            boolean found = x.next();
            r.status = found ? "FAIL" : "PASS";
            r.result = found ? "Row still present" : "Row not found (deleted)";
            r.comments = found ? "DELETE reported success but the row still exists in the source." : "The source no longer returns the row.";
        } catch (Exception e) {
            String low = StaticDriverTester.msg(e).toLowerCase();
            r.error = StaticDriverTester.msg(e); r.result = "ERROR: " + r.error;
            r.status = low.contains("404") || low.contains("not found") ? "PASS" : "WARN";
            r.comments = low.contains("404") || low.contains("not found") ? "The API answers 404 for the deleted id." : "Read-back failed.";
        }
        List<String> reqs = StaticDriverTester.captureRequests(log, from, wait);
        r.request = String.join("\n\n", reqs);
        r.comments = "API analysis: " + apiLine(reqs) + " | " + r.comments;
        recs.add(r);
    }

    static String names(List<ColumnMetadata> l) {
        StringBuilder sb = new StringBuilder();
        for (ColumnMetadata k : l) { if (sb.length() > 0) sb.append(", "); sb.append(k.getName()); }
        return sb.toString();
    }

    String insertSql(String tn, Map<ColumnMetadata, String> vals) {
        StringBuilder cols = new StringBuilder(), v = new StringBuilder();
        for (Map.Entry<ColumnMetadata, String> e : vals.entrySet()) {
            if (cols.length() > 0) { cols.append(", "); v.append(", "); }
            cols.append(q(e.getKey().getName())); v.append(e.getValue());
        }
        return "INSERT INTO " + tn + " (" + cols + ") VALUES (" + v + ")";
    }

    // ── BatchSize ────────────────────────────────────────────────────────────

    /** 5 INSERT statements with BatchSize=2 should reach the API as 3 requests (2 + 2 + 1) when the API accepts bulk bodies. */
    List<String> batchTest(TableMetadata t, String tn, List<ColumnMetadata> base) {
        List<String> ids = new ArrayList<>();
        if (batchConn == null || base.isEmpty()) return ids;
        TestRecord r = rec(t, "INSERT", "Batch", "INSERT batch of 5 rows with BatchSize=2", "");
        List<String> sqls = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Map<ColumnMetadata, String> m = new LinkedHashMap<>();
            for (ColumnMetadata k : base) m.put(k, OpsRunner.value(t, k, seed, tag + "z" + i));
            sqls.add(insertSql(tn, m));
        }
        r.query = String.join(";\n", sqls) + ";";
        long from = StaticDriverTester.size(batchLog);
        int[] res = null;
        try (Statement s = batchConn.createStatement()) {
            for (String q : sqls) s.addBatch(q);
            res = s.executeBatch();
            try (ResultSet g = s.getGeneratedKeys()) { while (g != null && g.next()) ids.add(g.getString(1)); } catch (Exception ignore) {}
            r.result = "executeBatch returned " + res.length + " result(s): " + Arrays.toString(res);
        } catch (BatchUpdateException e) {
            r.error = StaticDriverTester.msg(e);
            r.result = "BatchUpdateException: " + r.error + "; update counts " + Arrays.toString(e.getUpdateCounts());
        } catch (Exception e) {
            r.error = StaticDriverTester.msg(e);
            r.result = "ERROR: " + r.error;
        }
        List<String> reqs = StaticDriverTester.captureRequests(batchLog, from, wait);
        long writes = reqs.stream().filter(x -> x.startsWith("POST") || x.startsWith("PUT") || x.startsWith("PATCH")).count();
        r.request = String.join("\n\n", reqs);
        r.requestCount = (int) writes;
        if (!r.error.isEmpty()) { r.status = "WARN"; r.comments = "API analysis: " + apiLine(reqs) + " | The batch was refused: " + r.error; }
        else if (writes == 3) { r.status = "PASS"; r.comments = "API analysis: " + apiLine(reqs) + " | 5 rows with BatchSize=2 were sent as 3 write requests (2 + 2 + 1), as expected."; }
        else if (writes == 5) { r.status = "WARN"; r.comments = "API analysis: " + apiLine(reqs) + " | 5 write requests, one per row: BatchSize is not applied. Confirm in the API documentation whether the endpoint has a bulk body; if it has not, one request per row is by design."; }
        else { r.status = "FAIL"; r.comments = "API analysis: " + apiLine(reqs) + " | Expected 3 write requests (2 + 2 + 1) for 5 rows with BatchSize=2 but saw " + writes + "."; }
        recs.add(r);
        if (ids.isEmpty() && r.error.isEmpty())
            leftovers.put(t.getTableName() + " (batch rows: the driver returned no generated keys; delete the rows whose values start with 'cdata_" + tag + "z')", new ArrayList<>());
        return ids;
    }

    // ── entry point used by the suite ────────────────────────────────────────

    static void run(Connection c, File log, Connection batchConn, File batchLog, long wait, List<TableMetadata> tables,
                    Set<String> only, Map<String, String> seed, String tag, boolean cleanup, List<TestRecord> recs) {
        CudTests t = new CudTests(c, log, batchConn, batchLog, wait, recs, seed, tag, cleanup);
        for (TableMetadata tm : tables) {
            if (!only.contains(tm.getTableName().toLowerCase()) && !only.contains(tm.getTableName().toLowerCase() + "internal")) continue;
            try { t.runTable(tm); }
            catch (Throwable e) {
                TestRecord r = TestRecord.of(tm.getTableName(), "Runner", "CUD runner error", "");
                r.status = "FAIL"; r.result = "ERROR: " + e; recs.add(r);
            }
        }
        if (!t.leftovers.isEmpty()) {
            System.out.println("LEFTOVER rows created by this run (delete by hand): ");
            t.leftovers.forEach((k, v) -> System.out.println("  " + k + (v.isEmpty() ? "" : " ids " + v)));
        }
    }
}
