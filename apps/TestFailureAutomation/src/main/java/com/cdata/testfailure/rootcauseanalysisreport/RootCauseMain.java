package com.cdata.testfailure.rootcauseanalysisreport;

import java.awt.Desktop;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;

/**
 * Entry point for <b>Phase-3: Root Cause Analysis</b>.
 * <p>
 * Triggered by CLI phrase {@code "Root Cause Analysis"} (case-insensitive).
 * <p>
 * <b>Completely independent of Phase-1 and Phase-2 — no shared state or imports.</b>
 *
 * <h3>Flow</h3>
 * <ol>
 *   <li>Load {@code drivers.path} from {@code config.properties} (fallback: {@code C:/Dev/v25/drivers}).</li>
 *   <li>Show {@link RootCauseUIHandler} Swing popup to collect start/end dates,
 *       optional failing providers, and (editable) drivers path.</li>
 *   <li>Run {@link RootCauseAnalyzer} — git log → parse → map to providers.</li>
 *   <li>Generate {@code root-cause-analysis-report.html} via {@link ReportGeneratorPhase3}.</li>
 *   <li>Open the report in the default browser.</li>
 * </ol>
 */
public final class RootCauseMain {

    /** CLI trigger phrase (case-insensitive). */
    public static final String TRIGGER_PHRASE = "Root Cause Analysis";

    /** Output report file name (written to the reports/ subdirectory). */
    public static final String REPORT_FILE = "reports/root-cause-analysis-report.html";

    private RootCauseMain() {}

    // ── Trigger detection ─────────────────────────────────────────────────────

    /**
     * Returns {@code true} when the combined CLI argument string equals
     * {@link #TRIGGER_PHRASE} (case-insensitive).
     */
    public static boolean isRootCauseMode(String[] args) {
        if (args == null || args.length == 0) return false;
        return String.join(" ", args).trim().equalsIgnoreCase(TRIGGER_PHRASE);
    }

    // ── Entry ─────────────────────────────────────────────────────────────────

    /**
     * Runs Phase-3 end-to-end.  Called from {@code AppLauncher.main()}.
     */
    public static void run() {
        System.out.println();
        System.out.println("╔══════════════════════════════════════════════════════╗");
        System.out.println("║    Phase-3 — Root Cause Analysis                     ║");
        System.out.println("╚══════════════════════════════════════════════════════╝");
        System.out.println();

        // 1. Load drivers.path from config.properties
        String driversPath = loadDriversPath();
        System.out.println("Drivers repo: " + driversPath);

        // 2. Show Swing popup
        RootCauseInput input = RootCauseUIHandler.promptInput(driversPath);
        if (input == null) {
            System.out.println("Root Cause Analysis cancelled by user.");
            return;
        }

        System.out.println("Date range     : " + input.startDate() + " → " + input.endDate());
        System.out.println("Version        : " + input.version());
        System.out.println("Drivers path   : " + input.driversPath());
        System.out.println("Failing providers: " + input.failingProviders().size()
                + (input.failingProviders().isEmpty() ? " (show all PRs)" : ""));

        // 3. Run analysis
        RootCauseAnalyzer.AnalysisResult result = RootCauseAnalyzer.analyze(
                input.failingProviders(),
                input.driversPath(),
                input.startDate(),
                input.endDate()
        );

        if (result.allCommits().isEmpty()) {
            System.out.println();
            System.out.println("⚠  No 'Merged PR' commits found in the specified date range.");
            System.out.println("   Check that:");
            System.out.println("   • Drivers path is correct : " + input.driversPath());
            System.out.println("   • git is on PATH");
            System.out.println("   • Date range contains actual merges");
            System.out.println();
            System.out.println("   Generating empty report...");
        }

        // 4. Generate HTML report
        Path reportsDir = Paths.get("reports");
        try {
            java.nio.file.Files.createDirectories(reportsDir);
        } catch (IOException e) {
            System.err.println("✗ Failed to create reports/ directory: " + e.getMessage());
            return;
        }
        Path reportPath = Paths.get(REPORT_FILE);
        try {
            ReportGeneratorPhase3.generate(result, input.startDate(), input.endDate(),
                    input.version(), reportPath);
        } catch (IOException e) {
            System.err.println("✗ Failed to write report: " + e.getMessage());
            return;
        }

        System.out.println();
        System.out.println("✓ Report generated: " + reportPath.toAbsolutePath());

        // 5. Open in default browser
        try {
            Desktop.getDesktop().browse(reportPath.toAbsolutePath().toFile().toURI());
        } catch (Exception e) {
            System.out.println("  (Could not open browser automatically: " + e.getMessage() + ")");
            System.out.println("  Open manually: " + reportPath.toAbsolutePath());
        }
    }

    // ── Config loading (independent copy — no Phase-2 dependency) ────────────

    private static String loadDriversPath() {
        try {
            Path configPath = Paths.get("config/config.properties");
            if (Files.exists(configPath)) {
                Properties props = new Properties();
                props.load(Files.newBufferedReader(configPath));
                String p = props.getProperty("drivers.path", "").trim();
                if (!p.isEmpty()) {
                    return p.replace("/", "\\");
                }
            }
        } catch (Exception ignored) {}
        return "C:\\Dev\\v25\\drivers";
    }
}

