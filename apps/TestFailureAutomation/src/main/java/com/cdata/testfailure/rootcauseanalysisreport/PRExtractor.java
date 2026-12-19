package com.cdata.testfailure.rootcauseanalysisreport;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses raw git-log lines/blocks produced by {@link GitLogService} into structured
 * {@link PRCommit} records, including changed file classification by impact area.
 * <p>
 * Impact areas (by file path pattern, highest-impact wins):
 * <ul>
 *   <li><b>Core</b> — {@code code/provider/core/} (RSB framework, affects all providers)</li>
 *   <li><b>ExecModel</b> — {@code code/provider/exec/} (execution model, affects all providers)</li>
 *   <li><b>ProviderBase</b> — {@code ProviderBase/} (shared test base, affects all providers)</li>
 *   <li><b>Provider</b> — provider-specific code (e.g. {@code code/provider/bigcommerce/})</li>
 *   <li><b>Other</b> — tools, scripts, docs, etc.</li>
 * </ul>
 *
 * <b>Phase-3 only — no dependency on Phase-1 or Phase-2 classes.</b>
 */
public final class PRExtractor {

    private static final Pattern PR_NUMBER_PATTERN =
            Pattern.compile("Merged PR (\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern JIRA_KEY_PATTERN  =
            Pattern.compile("DRIVERS-\\d+", Pattern.CASE_INSENSITIVE);

    private static final String IGNORE_AUTHORS_FILE = "config/pr-ignore-authors.txt";


    private PRExtractor() {}

    /**
     * Parses commit blocks (header + changed files) into {@link PRCommit} records
     * with impact area classification.
     */
    public static List<PRCommit> extractFromBlocks(List<GitLogService.RawCommitBlock> blocks) {
        Set<String> ignoreAuthors = loadIgnoreAuthors();
        List<PRCommit> commits = new ArrayList<>();
        for (GitLogService.RawCommitBlock block : blocks) {
            PRCommit commit = parseBlock(block, ignoreAuthors);
            if (commit != null) {
                commits.add(commit);
            }
        }
        System.out.println("[Phase-3] Parsed " + commits.size() + " PRs"
                + (ignoreAuthors.isEmpty() ? "" : " (filtered " + ignoreAuthors.size() + " ignored author(s))"));

        // Print impact area summary
        long core = commits.stream().filter(c -> "Core".equals(c.impactArea())).count();
        long exec = commits.stream().filter(c -> "ExecModel".equals(c.impactArea())).count();
        long pb   = commits.stream().filter(c -> "ProviderBase".equals(c.impactArea())).count();
        long prov = commits.stream().filter(c -> "Provider".equals(c.impactArea())).count();
        long other= commits.stream().filter(c -> "Other".equals(c.impactArea())).count();
        System.out.println("[Phase-3] Impact areas — Core:" + core + " ExecModel:" + exec
                + " ProviderBase:" + pb + " Provider:" + prov + " Other:" + other);

        return commits;
    }

    /**
     * Legacy: Parses header-only lines (no file info → impactArea = "Unknown").
     */
    public static List<PRCommit> extract(List<String> rawLines) {
        Set<String> ignoreAuthors = loadIgnoreAuthors();
        List<PRCommit> commits = new ArrayList<>();
        for (String line : rawLines) {
            PRCommit commit = parseLine(line, ignoreAuthors);
            if (commit != null) {
                commits.add(commit);
            }
        }
        System.out.println("[Phase-3] Parsed " + commits.size() + " PRs"
                + (ignoreAuthors.isEmpty() ? "" : " (filtered " + ignoreAuthors.size() + " ignored author(s))"));
        return commits;
    }

    // ── Block parsing ─────────────────────────────────────────────────────────

    // Pattern to match top-level Provider<Name>/ folders (e.g. ProviderOffice365/, ProviderSalesforce/)
    private static final Pattern PROVIDER_FOLDER_PATTERN =
            Pattern.compile("^(Provider([A-Z0-9][^/\\\\]*))[/\\\\]", Pattern.CASE_INSENSITIVE);

    private static PRCommit parseBlock(GitLogService.RawCommitBlock block, Set<String> ignoreAuthors) {
        PRCommit base = parseLine(block.headerLine(), ignoreAuthors);
        if (base == null) return null;

        List<String> files = block.changedFiles();
        String impactArea = classifyImpactArea(files);
        List<String> affectedProviders = extractAffectedProviders(files);

        return new PRCommit(
                base.prNumber(), base.jiraKeys(), base.description(),
                base.commitHash(), base.commitDate(), base.mergedDate(), base.author(),
                files, impactArea, "", affectedProviders
        );
    }

    /**
     * Extracts specific provider names from changed file paths.
     * Matches top-level folder names like {@code ProviderOffice365/} → {@code "Office365"}.
     * Excludes {@code ProviderBase} (shared infrastructure).
     */
    static List<String> extractAffectedProviders(List<String> files) {
        Set<String> providers = new LinkedHashSet<>();
        if (files == null) return List.of();
        for (String file : files) {
            String normalized = file.replace('\\', '/');
            Matcher m = PROVIDER_FOLDER_PATTERN.matcher(normalized);
            if (m.find()) {
                String folder = m.group(1); // e.g. "ProviderOffice365"
                // Exclude ProviderBase — that's shared test infrastructure, not a specific provider
                if (!folder.equalsIgnoreCase("ProviderBase")) {
                    String provName = m.group(2); // e.g. "Office365"
                    providers.add(provName);
                }
            }
        }
        return new ArrayList<>(providers);
    }

    /**
     * Classifies the impact area of a commit based on its changed file paths.
     * Priority: Core > ExecModel > ProviderBase > Provider > Driver > CIS > Other.
     * If files touch multiple areas, the broadest-impact area wins.
     *
     * <p>Real repo paths (verified from git log):
     * <ul>
     *   <li>Core:        code/provider/core/, code/provider/sql/, code/shared/, code/rssbus/,
     *                    code/daemon/, code/tds/, code/remote/</li>
     *   <li>ExecModel:   code/execmodel/  (NOT code/provider/exec/ — that path does not exist)</li>
     *   <li>ProviderBase: ProviderBase/</li>
     *   <li>Provider:    Provider&lt;Name&gt;/, code/provider/&lt;name&gt;/</li>
     *   <li>Driver:      cnx/jdbc, cnx/odbc, cnx/ado, code/provider/ado/</li>
     *   <li>CIS:         cnx/cis, cispackagedeploy</li>
     * </ul>
     */
    static String classifyImpactArea(List<String> files) {
        if (files == null || files.isEmpty()) return "Other";

        boolean hasCore = false, hasExec = false, hasPB = false, hasProvider = false;
        boolean hasDriver = false, hasCis = false;

        for (String file : files) {
            String lower = file.toLowerCase(Locale.ROOT).replace('\\', '/');

            // Core RSB framework — affects ALL providers
            if (containsAny(lower,
                    "code/provider/core/",  // RSB provider framework
                    "code/provider/sql/",   // SQL parsing layer — shared by all providers
                    "code/shared/",         // Shared utilities (SAP ops, etc.)
                    "code/rssbus/",         // RSSBus engine
                    "code/daemon/",         // Connection daemon layer
                    "code/tds/",            // TDS protocol layer
                    "code/remote/",         // Remote connector layer
                    "core/rsb/", "/rsb/", "code/core/")) {
                hasCore = true;
            }
            // Execution model — affects ALL providers (real path: code/execmodel/)
            else if (containsAny(lower, "code/execmodel/", "code/provider/exec/")) {
                hasExec = true;
            }
            // ProviderBase — shared test infrastructure
            else if (lower.startsWith("providerbase/") || lower.contains("/providerbase/")) {
                hasPB = true;
            }
            // JDBC/ODBC/ADO connector wrappers (real paths: cnx/jdbc, cnx/odbc, cnx/ado)
            else if (containsAny(lower,
                    "cnx/jdbc", "cnx/odbc", "cnx/ado",
                    "code/provider/ado/",
                    "code/driver/", "code/jdbc", "code/odbc",
                    "/driver/jdbc", "/driver/odbc",
                    "jdbcwrapper", "odbcwrapper")) {
                hasDriver = true;
            }
            // CIS deployment / packaging (real path: cnx/cis)
            else if (containsAny(lower, "cnx/cis", "code/cis/", "/cis/", "cispackagedeploy", "cispackage")) {
                hasCis = true;
            }
            // Top-level Provider<Name>/ folder (e.g. ProviderSalesforce/src/...)
            else if (lower.matches("provider[a-z0-9].+")) {
                hasProvider = true;
            }
            // Provider-specific code under code/provider/ (e.g. code/provider/salesforce/)
            else if (lower.startsWith("code/provider/")) {
                hasProvider = true;
            }
            // Generic /provider in path
            else if (lower.contains("/provider")) {
                hasProvider = true;
            }
        }

        // Highest-impact wins
        if (hasCore)      return "Core";
        if (hasExec)      return "ExecModel";
        if (hasPB)        return "ProviderBase";
        if (hasProvider)  return "Provider";
        if (hasDriver)    return "Driver";
        if (hasCis)       return "CIS";
        return "Other";
    }

    private static boolean containsAny(String s, String... patterns) {
        for (String p : patterns) {
            if (s.contains(p)) return true;
        }
        return false;
    }

    // ── Line parsing (unchanged logic) ────────────────────────────────────────

    static PRCommit parseLine(String line, Set<String> ignoreAuthors) {
        if (line == null || line.isBlank()) return null;

        String[] parts = line.split("\\|\\|\\|", 5);
        if (parts.length < 5) return null;

        String hash       = parts[0].trim();
        String date       = parts[1].trim();
        String mergedDate = parts[2].trim();
        String author     = parts[3].trim();
        String subject    = parts[4].trim();

        String authorLower = author.toLowerCase(Locale.ROOT);
        for (String ignored : ignoreAuthors) {
            if (authorLower.contains(ignored)) return null;
        }

        Matcher prMatcher = PR_NUMBER_PATTERN.matcher(subject);
        if (!prMatcher.find()) return null;

        int prNumber = Integer.parseInt(prMatcher.group(1));

        List<String> jiraKeys = new ArrayList<>();
        Matcher jiraMatcher = JIRA_KEY_PATTERN.matcher(subject);
        while (jiraMatcher.find()) {
            String key = jiraMatcher.group().toUpperCase();
            if (!jiraKeys.contains(key)) jiraKeys.add(key);
        }

        String description = subject
                .replaceFirst("Merged PR \\d+\\s*:\\s*", "")
                .replaceAll("\\[?DOC\\]?[,;:\\s]*", "")
                .replaceAll("\\[?DRIVERS-\\d+\\]?[,;:\\s]*", "")
                .replaceAll("(?i)drivers-\\d+[,;:\\s]*", "")
                .replaceAll("^[:\\-\\[\\]–\\s]+", "")
                .trim();

        if (description.isEmpty()) description = subject;

        return new PRCommit(prNumber, List.copyOf(jiraKeys), description, hash, date, mergedDate, author);
    }

    private static Set<String> loadIgnoreAuthors() {
        Set<String> result = new LinkedHashSet<>();
        try {
            List<String> lines = Files.readAllLines(Paths.get(IGNORE_AUTHORS_FILE));
            for (String line : lines) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                    result.add(trimmed.toLowerCase(Locale.ROOT));
                }
            }
        } catch (IOException ignored) {}
        return result;
    }
}
