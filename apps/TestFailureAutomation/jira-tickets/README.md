# Build & Test Failure System — Phase Descriptions

## Phase 1: Provider Failure Detection
Automated system that monitors all CData providers by scraping the build prep dashboard. It identifies which providers are currently failing, calculates how long they've been failing, and generates an HTML report (`providers-report.html`) with failure duration, test pass ratio, and historical trends. This gives QA a daily snapshot of provider health across all versions.

## Phase 2: Provider Setup & Debug Environment
One-click setup that prepares a provider for local debugging. It reads the provider name, checks out the correct branch from Azure DevOps, opens the project in IntelliJ IDEA, and configures the test environment. This eliminates manual setup steps and gets developers ready to run tests within seconds.

## Phase 3: Root Cause Analysis
Investigates WHY a provider started failing by correlating failure dates with merged PRs. It fetches PR data from Azure DevOps and Jira tickets, filters by impact area (Core, ExecModel, ProviderBase, or specific provider), and generates a report linking each failing provider to the likely root cause PR/ticket. This cuts investigation time from hours to minutes.

## Phase 4: Integrated AI Fix Workflow
End-to-end automated fix pipeline powered by GitHub Copilot. When triggered with "Fix [ProviderName]", it reads Phase-1 data, generates fresh Phase-3 analysis, parses IntelliJ test history for exact failures, matches failures to fix skills (IsArray, ColumnCapabilities, etc.), directly edits test files, and automatically saves the Jira ticket to C:\Users\NiteshSingh\Downloads\jira-ticket-<Provider>-<date>.txt. The AI agent loops until all tests pass — no manual intervention required.

