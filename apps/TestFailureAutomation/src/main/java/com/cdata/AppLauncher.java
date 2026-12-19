package com.cdata;

import com.cdata.testfailure.providersetup.RunAndFixMain;
import com.cdata.testfailure.providersetup.SetupMain;
import com.cdata.testfailure.providersetup.UIHandler;
import com.cdata.testfailure.testfailurereport.CheckFailures;
import com.cdata.testfailure.rootcauseanalysisreport.RootCauseMain;

/**
 * Unified application entry point.
 * <p>
 * Routes to the appropriate phase based on CLI arguments:
 * <ul>
 *   <li><b>"Phase 1" | "Phase 2" | "Phase 3"</b> → explicit phase (1 = HTML report, 2 = Provider Setup, 3 = PR report)</li>
 *   <li><b>"Provider Setup"</b>       → Phase-2 (provider debug setup automation)</li>
 *   <li><b>"Run and fix"</b>           → Phase-2 (interactive test/fix loop)</li>
 *   <li><b>"Root Cause Analysis"</b>   → Phase-3 (git-based PR correlation report)</li>
 *   <li>Anything else (date, "Generate the latest report", empty) → Phase-1 (failure report)</li>
 * </ul>
 */
public final class AppLauncher {

    private static final java.util.regex.Pattern PHASE_ARG =
            java.util.regex.Pattern.compile("(?i)^phase[\\s_-]?([123])$");

    public static void main(String[] args) {
        // "Phase 1|2|3" (also "phase-2", "phase2", or "Phase", "2" as two args) selects a phase explicitly.
        // Remaining args are passed to Phase-1 (e.g. "Phase 1 v26 yesterday").
        if (args != null && args.length > 0) {
            String first = args[0].trim();
            int consumed = 0;
            String phase = null;
            java.util.regex.Matcher m = PHASE_ARG.matcher(first);
            if (m.matches()) {
                phase = m.group(1);
                consumed = 1;
            } else if (first.equalsIgnoreCase("phase") && args.length > 1 && args[1].trim().matches("[123]")) {
                phase = args[1].trim();
                consumed = 2;
            }
            if (phase != null) {
                String[] rest = java.util.Arrays.copyOfRange(args, consumed, args.length);
                switch (phase) {
                    case "1" -> CheckFailures.main(rest);
                    case "2" -> SetupMain.run();
                    default -> RootCauseMain.run();
                }
                return;
            }
        }
        if (UIHandler.isProviderSetupMode(args)) {
            // ── Phase-2: Provider Setup ──────────────────────────
            SetupMain.run();
        } else if (RunAndFixMain.isRunAndFixMode(args)) {
            // ── Phase-2: Triggered Run & Fix loop ────────────────
            RunAndFixMain.run();
        } else if (RootCauseMain.isRootCauseMode(args)) {
            // ── Phase-3: Root Cause Analysis ─────────────────────
            RootCauseMain.run();
        } else {
            // ── Phase-1: Build & Test Failure Report ─────────────
            CheckFailures.main(args);
        }
    }
}
