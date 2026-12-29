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
- When changing code, review the tests affected by the change. Remove obsolete or redundant tests, update tests for intentional behavior changes, and preserve coverage for behavior the system still promises.

## Code Comments

- Default to no implementation comments. Use `// WHY:` when a business decision, compatibility constraint, or invariant cannot be expressed in code. Do not add or rewrite `/** ... */` or `///` Javadoc comments. Existing Javadoc can remain when editing nearby code. Keep required license headers and tool directives in their prescribed formats.
- Run the staged comment check from the repository root using the Maven Wrapper for your shell.
  - macOS, Linux, or Git Bash — `./mvnw -q -N -Plocal-comment-check exec:exec`
  - Windows PowerShell or Command Prompt — `.\mvnw.cmd -q -N -Plocal-comment-check exec:exec`
- To run the check before each commit, enable the shared hook with `git config --local core.hooksPath .githooks`. If you already use custom hooks, add the check to your existing pre-commit hook.

## Application Logging

- Use [`ApplicationLog`](sendium-core/src/main/java/gr/cytech/sendium/util/ApplicationLog.java) for new or changed application log and exception messages; follow the [logging guidance](docs/08-monitoring-observability.md#writing-application-logs).

## Database Schema Changes

- When a schema exists only on an unreleased feature branch and the cutover calls for fresh stores, update the initial schema in place. Do not bump its version, add a migration, or introduce compatibility code solely for databases created by earlier drafts. Document which draft stores need to be recreated.
- Never edit a released migration. Add a new migration when changing a released schema.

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

### Release-note verification

Before merging a Release Please PR, the agent performing the merge must verify the generated notes against the exact release candidate and the diff from the previous release tag.

- Check stated defaults, limits, and opt-in behavior against the candidate's code, configuration, or tests. Label benchmark settings and results as such.
- Combine changes and pre-release corrections into one entry that describes the behavior users will get. Preserve distinct fixes to previously released behavior.
- Check merged PRs for operator-visible changes omitted by the generator. Add meaningful omissions without changing commit types to force inclusion.
- Correct `CHANGELOG.md` and the release PR description directly and keep their release notes consistent. Release Please can regenerate both, so recheck them after its final run. Do not merge if a material claim cannot be verified.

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

## Branch Names

- Use `<type>/<short-kebab-case-description>` for new branches, for example `chore/java-comment-cleanup`. Use the type that best describes the work, such as `feat`, `fix`, `docs`, or `ci`.
- Check workspace-generated branch names before the first push and rename them if needed. Keep published PR branches as-is unless a rename is requested.

## Commits

- Fold small corrections into your own commit before pushing. Once a PR is published, prefer squash merging cohesive changes. Rewrite the PR branch only when it materially helps review or a maintainer requests it. Preserve required DCO trailers and signatures.
- Every commit must include a Developer Certificate of Origin `Signed-off-by:` trailer. Create commits with `git commit -s` and use the contributor's configured name and email.
- Cryptographic signing does not replace the DCO trailer. When a cryptographic signature is required, use both options: `git commit -S -s`.
- Before pushing, verify the commit message contains the expected `Signed-off-by:` trailer.

## Pull Requests

- A pull request may be opened only when its branch contains the latest `origin/main`.
- Immediately before opening a pull request, run `git fetch origin main` and `git rebase origin/main`.
- Verify `git rev-list --count HEAD..origin/main` returns `0`. Do not open the pull request if the branch is behind or the rebase is unresolved.
- Rebasing rewrites commits. Preserve all DCO trailers and recreate cryptographic signatures when required, for example with `git rebase --gpg-sign origin/main`.
- If a published branch must be updated after a rebase, use `git push --force-with-lease`, never `git push --force`.
