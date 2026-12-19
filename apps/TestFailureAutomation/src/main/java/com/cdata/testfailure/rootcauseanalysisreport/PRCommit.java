package com.cdata.testfailure.rootcauseanalysisreport;

import java.util.List;

/**
 * Represents a single "Merged PR" commit extracted from the git log.
 * <p>
 * Example commit subject: {@code Merged PR 78446: DRIVERS-53386: BigCommerce}
 */
public record PRCommit(
        /** Numeric Azure DevOps PR ID, e.g. 78446. */
        int prNumber,

        /** All DRIVERS-NNN keys found in the commit subject. May be empty. */
        List<String> jiraKeys,

        /** Human-readable description after stripping "Merged PR NNN:" and Jira tokens. */
        String description,

        /** Full git commit hash (40 chars). */
        String commitHash,

        /**
         * Author date in ISO-8601 format as returned by {@code %ai},
         * e.g. {@code 2026-04-05 14:32:10 +0530}.
         */
        String commitDate,

        /**
         * Committer date (merge date) in ISO-8601 format as returned by {@code %ci},
         * e.g. {@code 2026-04-07 09:15:00 +0530}. This is when the PR was actually merged.
         */
        String mergedDate,

        /** Git author name as returned by {@code %an}, e.g. {@code Erika Furukawa}. */
        String author,

        /** Files changed by this commit. May be empty if git log didn't include file info. */
        List<String> changedFiles,

        /**
         * Impact area classified from changed file paths.
         * One of: {@code "Core"}, {@code "ProviderBase"}, {@code "ExecModel"},
         * {@code "Provider"}, {@code "Other"}, or {@code "Unknown"}.
         */
        String impactArea,

        /**
         * Full commit body (PR description from Azure DevOps merge commit).
         * May be empty if not fetched.
         */
        String body,

        /**
         * Specific provider folder names extracted from changed file paths.
         * e.g. ["Office365", "Salesforce"] when files are in ProviderOffice365/ or ProviderSalesforce/.
         * Empty list when no provider-specific folders were detected.
         */
        List<String> affectedProviderNames
) {
    /** Convenience constructor without changedFiles/impactArea/body/affectedProviders (backward compat). */
    public PRCommit(int prNumber, List<String> jiraKeys, String description,
                    String commitHash, String commitDate, String mergedDate, String author) {
        this(prNumber, jiraKeys, description, commitHash, commitDate, mergedDate, author,
             List.of(), "Unknown", "", List.of());
    }

    /** Convenience constructor without affectedProviderNames (for existing call sites). */
    public PRCommit(int prNumber, List<String> jiraKeys, String description,
                    String commitHash, String commitDate, String mergedDate, String author,
                    List<String> changedFiles, String impactArea, String body) {
        this(prNumber, jiraKeys, description, commitHash, commitDate, mergedDate, author,
             changedFiles, impactArea, body, List.of());
    }
}
