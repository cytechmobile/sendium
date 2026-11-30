# Repository Agent Instructions

These instructions apply to all work in this repository.

## Prefer Simple, Proportionate Solutions

- Choose the smallest clear solution that fully addresses the actual problem. Prefer existing capabilities and configuration over new code or tooling.
- First identify where the problem is controlled: application code, workflow configuration, or external service settings. Fix it at that layer.
- Do not turn a one-time administrative change into a script, framework, synchronization mechanism, or new workflow unless repeated use or another concrete requirement justifies it.
- A request to fix an issue is not a request to build general-purpose tooling. Do not expand scope merely to make the solution reusable or future-proof.
- If a direct settings change is sufficient, explain that option before proposing repository changes. Do not create a PR solely because the request mentions one; explain when the effective fix lives outside Git.
- Before adding an abstraction, dependency, service, or maintenance command, explain what necessary benefit it provides over the simpler alternative.
- Keep changes focused. Include tests and documentation proportionate to the behavior changed; avoid scaffolding that only supports unnecessary complexity.

## Test Resource Cleanup

- Clean up containers, volumes, networks and background processes created for tests on success, failure or cancellation. Include shared resources created outside individual test harnesses.
- Use `try/finally`, shell traps or the existing test framework's cleanup facilities where possible. Before handing off, verify that no test-owned running resources remain.
- Retain test resources only for an explicit diagnostic need or at the user's request, and report their identifiers, the reason and the remaining cleanup at handoff.
- Remove only resources created for the task. Never stop Docker itself, prune broadly or delete unrelated resources.

## Application Logging

- Use `operation|status|field:value` for new or modified application log messages, for example `dlrCallback|retry|gatewayMsgId:{}|attempt:{}|reason:{}`. Apply the convention incrementally; do not bulk-convert unrelated logs.
- Use the same format for new or modified application exception messages that can surface in logs. Preserve typed failure reasons and appropriate causes; this does not require wrapping third-party exception text or adding a log event at every throw site. Apply the same correlation, sanitization and sensitive-data rules to exception fields.
- Use stable operation names that describe application behavior rather than Java method names. Use consistent field names across related events.
- Let the logger level express severity; use the status for the outcome, such as `accepted`, `success`, `retry`, or `error`.
- Include available message correlation identifiers in message-processing logs. Preserve their meaning and field names across events; do not invent identifiers when unavailable.
- Use parameterized logging and preserve appropriate exception details. Keep credentials and message payloads out of routine logs, and preserve existing masking.
- Sanitize dynamic field values so pipe delimiters, carriage returns, and newlines cannot break the log format. Reuse existing message-tracing helpers where appropriate.
- Preserve existing log levels, event filtering (including `message.trace.mode`), and logging volume when standardizing format. Add events or change verbosity only when explicitly required by the task.

## Release Notes and Commit Messages

- Classify changes by the distributed artifact and behavior they affect, not merely whether the work introduces something new. Sendium application releases publish Maven artifacts and rebuild the JVM and native application images.
- Use `feat:` for new capabilities and `fix:` for meaningful corrections to the distributed Sendium application, including its runtime behavior, APIs, configuration, installation, dependencies, and packaging.
- Use `ci:` for workflow automation, benchmark orchestration, performance-harness capabilities, and CI diagnostics that do not change the distributed Sendium application, even when they add a new capability for maintainers. Such tooling-only changes should not independently trigger an application release or image rebuild.
- Use `chore(quick-start):` for standalone Quick Start and optional monitoring-tooling changes that do not alter the distributed Maven artifacts or application images. These independently delivered tooling changes should not trigger an application release or image rebuild; installation changes to the distributed application still follow the `feat:`/`fix:` rule above.
- Use `test:`, `docs:`, `build:`, `refactor:`, or `chore:` when those more accurately describe the change. For changes affecting both the application and supporting tooling, choose the type based on the application impact and consolidate related supporting work into the same release entry.
- Do not relabel application changes to suppress releases. Conversely, do not classify tooling-only capabilities as application features merely because they are new. Review release automation when changing commit-type or versioning rules.
- Write application release notes around delivered capabilities and meaningful user or operator impact, not individual implementation tasks. Use one entry per cohesive application feature, consolidating its implementation steps, supporting documentation, and fixes made before its first release. Preserve distinct fixes to previously released behavior, breaking changes, and migration instructions.
- Include standalone documentation release notes only when they communicate a significant change for application users or operators; routine CI and benchmark documentation belongs with its tooling change.
- Before merging, review all commit messages that will land on `main`, including their bodies. Release Please can interpret additional conventional-commit messages in a body as separate changelog entries. Prefer a squash merge with one capability-level summary for a cohesive feature, and preserve the required DCO trailer.
- Before a release, review the generated changelog and consolidate redundant entries. Keep `CHANGELOG.md` and the release PR description consistent. Release Please may regenerate both, so verify the curated entries after its final run; do not assume a manual PR-description edit is persistent.

## Scope Ownership and Downstream Consumers

- Implement only behavior required by this repository's approved task. Do not expand scope based on features discovered in downstream consumers, related repositories, or hypothetical future integrations.
- A request to review compatibility or keep contracts reusable authorizes compatibility analysis and appropriate extension boundaries. It does not authorize implementing consumer-specific workflows, adapters, policies, or lifecycle behavior.
- Requirements belonging to another repository or team remain their responsibility. Record relevant findings and explain potential integration needs; do not implement them without explicit approval.
- Before adding behavior primarily motivated by another consumer, identify:
  1. Which current-task requirement needs it.
  2. Which repository or team owns that behavior.
  3. Whether the task can be completed without it.
  If it is not required for the approved task, defer it.
- Present any proposed scope expansion separately, with its motivation, implementation impact, and a recommendation. Wait for explicit approval before adding it to the implementation plan or writing code. General approval to proceed does not authorize an undisclosed expansion.
- Do not introduce speculative abstractions or implementation machinery merely to make future adoption easier. Prefer the smallest contract that satisfies the current task and leaves a clear extension path.
- When a missing prerequisite is discovered, distinguish work genuinely necessary to complete the approved task from optional support for another consumer. Do not describe optional consumer support as a required prerequisite.
- Apply this scope check when creating the plan, not only while coding. Clearly label cross-repository additions so they cannot enter scope through a broad task title or an assumed design decision.

## Commits

- Every commit must include a Developer Certificate of Origin `Signed-off-by:` trailer. Create commits with `git commit -s` and use the contributor's configured name and email.
- Cryptographic signing does not replace the DCO trailer. When a cryptographic signature is required, use both options: `git commit -S -s`.
- Before pushing, verify the commit message contains the expected `Signed-off-by:` trailer.

## Pull Requests

- A pull request may be opened only when its branch contains the latest `origin/main`.
- Immediately before opening a pull request, run `git fetch origin main` and `git rebase origin/main`.
- Verify `git rev-list --count HEAD..origin/main` returns `0`. Do not open the pull request if the branch is behind or the rebase is unresolved.
- Rebasing rewrites commits. Preserve all DCO trailers and recreate cryptographic signatures when required, for example with `git rebase --gpg-sign origin/main`.
- If a published branch must be updated after a rebase, use `git push --force-with-lease`, never `git push --force`.
