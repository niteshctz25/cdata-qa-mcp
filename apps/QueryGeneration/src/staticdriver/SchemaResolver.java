package staticdriver;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Finds the folder that really holds the RSD/RSB files for a static driver.
 *
 * A CData installation looks like  <install>/lib/<product>.jar, <install>/db/..., <install>/help/help.htm.
 * Drivers with several schemas keep one sub-folder per schema under db/ (e.g. db/Pipedrive and db/PipedriveV2).
 * The connection string's Schema=... value (e.g. Schema=V2) says which folder applies.
 */
public class SchemaResolver {

    /** Result of the resolution; {@code note} explains how the folder was chosen. */
    public static class Result {
        public File folder; public String note = ""; public List<String> candidates = new ArrayList<>();
    }

    /** Value of a connection-string property (case-insensitive), or "" when absent. */
    public static String prop(String conn, String name) {
        for (String part : conn.replaceFirst("^(?i)jdbc:[A-Za-z0-9_]+:", "").split(";")) {
            int eq = part.indexOf('=');
            if (eq > 0 && part.substring(0, eq).trim().equalsIgnoreCase(name)) return part.substring(eq + 1).trim();
        }
        return "";
    }

    static boolean hasRsd(File d) {
        File[] f = d.listFiles((x, n) -> { String l = n.toLowerCase(); return l.endsWith(".rsd") || l.endsWith(".rsb"); });
        return f != null && f.length > 0;
    }

    /** @param given  the DB folder the user gave (db/ itself or a schema folder), may be null when only the jar is known
     *  @param jar    driver jar (…/lib/x.jar); used to locate ../db when {@code given} is blank */
    public static Result resolve(String given, String jar, String conn) {
        Result r = new Result();
        File root = (given != null && !given.isBlank()) ? new File(given) : new File(new File(jar).getAbsoluteFile().getParentFile().getParentFile(), "db");
        if (!root.isDirectory()) { r.note = "DB folder not found: " + root; return r; }
        if (hasRsd(root)) { r.folder = root; r.note = "RSD files found directly in " + root; return r; }
        File[] subs = root.listFiles(File::isDirectory);
        List<File> cands = new ArrayList<>();
        if (subs != null) for (File s : subs) if (hasRsd(s)) { cands.add(s); r.candidates.add(s.getName()); }
        if (cands.isEmpty()) { r.folder = root; r.note = "No .rsd/.rsb files under " + root + ": fully dynamic driver, object metadata comes from sys_tables / sys_tablecolumns"; return r; }
        if (cands.size() == 1) { r.folder = cands.get(0); r.note = "Only one schema folder: " + r.folder.getName(); return r; }

        String schema = prop(conn, "Schema");
        if (!schema.isEmpty()) {
            String sl = schema.toLowerCase();
            for (File c : cands) if (c.getName().equalsIgnoreCase(schema)) { r.folder = c; break; }
            if (r.folder == null) for (File c : cands) if (c.getName().toLowerCase().endsWith(sl)) { r.folder = c; break; }
            if (r.folder == null) for (File c : cands) if (c.getName().toLowerCase().contains(sl)) { r.folder = c; break; }
            if (r.folder != null) { r.note = "Schema=" + schema + " -> " + r.folder.getName(); return r; }
            r.note = "Schema=" + schema + " matches none of " + r.candidates;
            return r;
        }
        // no Schema in the connection string: the folder with the shortest name is normally the default schema
        File best = cands.get(0);
        for (File c : cands) if (c.getName().length() < best.getName().length()) best = c;
        r.folder = best; r.note = "No Schema in the connection string; defaulting to " + best.getName() + " (candidates " + r.candidates + ")";
        return r;
    }

    /** help.htm next to the db folder (…/help/help.htm), searching up to four levels. */
    public static String findHelp(File dbFolder) {
        File d = dbFolder;
        for (int k = 0; k < 4 && d != null; k++) {
            File c = new File(d, "help" + File.separator + "help.htm");
            if (c.isFile()) return c.getPath();
            d = d.getParentFile();
        }
        return "";
    }

    public static void main(String[] a) {
        Result r = resolve(a.length > 0 ? a[0] : "", a.length > 1 ? a[1] : "", a.length > 2 ? a[2] : "");
        System.out.println(r.folder == null ? "ERROR " + r.note : "FOLDER " + r.folder + "   (" + r.note + ")");
    }
}
