package com.cdata.testfailure.rootcauseanalysisreport;

import java.util.List;

/**
 * Immutable input collected from the Phase-3 UI dialog.
 *
 * @param startDate        inclusive start date in {@code yyyy-MM-dd} format
 * @param endDate          inclusive end date in {@code yyyy-MM-dd} format
 * @param failingProviders optional list of provider names to match (may be empty)
 * @param driversPath      absolute path to the drivers git repository root
 * @param version          build version, e.g. {@code "v25"} or {@code "v26"}
 */
public record RootCauseInput(
        String startDate,
        String endDate,
        List<String> failingProviders,
        String driversPath,
        String version
) {
    /** Backward-compat constructor without version (defaults to v25). */
    public RootCauseInput(String startDate, String endDate,
                          List<String> failingProviders, String driversPath) {
        this(startDate, endDate, failingProviders, driversPath, "v25");
    }
}

