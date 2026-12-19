package com.cdata.testfailure.rootcauseanalysisreport;

import java.time.LocalDate;
import java.util.List;

/**
 * Computes a root-cause confidence score (0–100) for a {@link ProviderAnalysis}.
 *
 * <h3>Scoring matrix</h3>
 * <pre>
 *  No PR found                         →  15  (unlikely to be code-related)
 *  PR found, no Jira keys              →  55  (weak mapping — name match only)
 *  PR found + Jira keys present        →  80  (strong: ticket + code change)
 *  + multiple PRs                      →  +5
 *  + very recent PR (≤ 2 days old)     →  +5
 *  Hard cap                            →  92
 * </pre>
 *
 * <b>Phase-3 only.</b>
 */
public final class ConfidenceCalculator {

    private ConfidenceCalculator() {}

    /** Immutable result of a confidence calculation. */
    public record ConfidenceResult(int score, String label, String cssClass) {}

    /**
     * Calculates the confidence score for a single provider analysis.
     *
     * @param pa      the provider analysis result from {@link FailureMapper}
     * @param endDate the user-selected end date ({@code yyyy-MM-dd}) — used for recency check
     * @return a {@link ConfidenceResult} with score, human-readable label, and CSS class name
     */
    public static ConfidenceResult calculate(ProviderAnalysis pa, String endDate) {
        if (!pa.prFound() || pa.matchedPRs().isEmpty()) {
            return new ConfidenceResult(15, "15% — Unlikely", "conf-low");
        }

        int score = 50; // base: PR found by name match

        // Jira keys linked → stronger signal
        boolean hasJira = pa.matchedPRs().stream()
                .anyMatch(c -> !c.jiraKeys().isEmpty());
        if (hasJira) score += 25; // 75 → strong

        // Multiple PRs → more code activity for this provider
        if (pa.matchedPRs().size() > 1) score += 5;

        // Very recent PR (merged within 2 days of endDate)
        if (hasVeryRecentPR(pa.matchedPRs(), endDate)) score += 5;

        // Impact area bonus: shared-code changes have broader blast radius
        boolean hasCore = pa.matchedPRs().stream().anyMatch(c -> "Core".equals(c.impactArea()));
        boolean hasExec = pa.matchedPRs().stream().anyMatch(c -> "ExecModel".equals(c.impactArea()));
        boolean hasPB   = pa.matchedPRs().stream().anyMatch(c -> "ProviderBase".equals(c.impactArea()));
        if (hasCore) score += 10;
        else if (hasExec || hasPB) score += 8;

        score = Math.min(score, 95); // hard cap

        String label;
        String cssClass;
        if (score >= 80) {
            label    = score + "% — High";
            cssClass = "conf-high";
        } else if (score >= 50) {
            label    = score + "% — Medium";
            cssClass = "conf-medium";
        } else {
            label    = score + "% — Low";
            cssClass = "conf-low";
        }

        return new ConfidenceResult(score, label, cssClass);
    }

    /**
     * Returns {@code true} if any matched PR was committed within 2 calendar days before
     * (or on) {@code endDate}.
     */
    private static boolean hasVeryRecentPR(List<PRCommit> commits, String endDate) {
        try {
            LocalDate end = LocalDate.parse(endDate);
            LocalDate threshold = end.minusDays(2);
            for (PRCommit c : commits) {
                // commitDate format: "2026-04-05 14:32:10 +0530" — take first 10 chars
                if (c.commitDate() != null && c.commitDate().length() >= 10) {
                    LocalDate commitDay = LocalDate.parse(c.commitDate().substring(0, 10));
                    if (!commitDay.isBefore(threshold)) return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }
}

