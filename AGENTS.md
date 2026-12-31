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

## Testing

### Where to find and run tests

Run Maven from the repository root. On Windows, use `.\mvnw.cmd` in place of `./mvnw`.

| What to run | Where and how |
|---|---|
| Focused test | Look under `sendium-core/src/test/java` or `sendium-app/src/test/java`. Surefire runs `*Test` classes, including some that boot Quarkus. Example: `./mvnw -pl sendium-core -am "-Dtest=QueueTest" test`. Use `ClassName#methodName` to select one method. |
| Contract checks | Look alongside the component's tests; there is no separate contract runner. For example, run `FileQueueContractTest` through Surefire. When changing a shared guarantee, run the cases that prove it for each affected implementation through Surefire or Failsafe as appropriate. |
| Focused integration test | Failsafe runs `*IT` classes during `verify`. Example: `./mvnw -pl sendium-app -am "-Dit.test=PostgresqlQueueProfileIT" "-Dfailsafe.failIfNoSpecifiedTests=false" verify`. The filter selects integration tests; Surefire still runs its normal tests. This example needs Docker for Testcontainers. Confirm the named test ran in `sendium-app/target/failsafe-reports/`. |
| Full Maven suite | `./mvnw verify`. This does not run the packaged container smoke checks. |
| Packaged JVM or native smoke | Both run [`utils.NativeE2eSmoke`](sendium-core/src/test/java/utils/NativeE2eSmoke.java) against a built Docker image. Use the build and smoke steps in [Run Tests](.github/workflows/run_tests.yml) for JVM and [Native E2E Tests](.github/workflows/native_e2e.yml) for native. For a focused local run, use the workflow's smoke command once with `SENDIUM_E2E_IMAGE` set to the built image and `SENDIUM_E2E_ACCEPTED_STORAGE` set to `memory`, `file`, or `postgresql`. The PostgreSQL scenario needs a database reachable from the container. A focused run does not replace the CI matrix. |

### How to choose and verify coverage

- **Search before adding a test.** Check existing unit, contract, integration, and packaged coverage for the behavior. Extend or parameterize an existing case when it proves the same guarantee. Add a separate case for a distinct requirement, failure mode, or runtime boundary. Name the observable behavior, for example `leavesRemainingMessagesWhenDrainLimitIsReached`. Label parameterized cases so a failure identifies the input or condition.
- **Use the simplest test that can detect the failure.** An in-memory test can prove the dispatcher respects a batch limit; real PostgreSQL is needed to prove concurrent dequeues cannot return the same row. Explain in the PR description what distinct risk any intentional overlap or added matrix entry covers.
- **Prove regression tests fail for the intended reason.** Derive expected results from the requirement, protocol, or a worked example. Run the new assertion against the buggy revision or a targeted fault, then against the fix. If neither failing run is possible, state what blocked it and what you verified instead. A compile error or unrelated setup failure is not regression proof.
- **Run focused tests during development and Maven `verify` for affected modules before handoff.** Run the checks below when the change affects the packaged runtime. Run both when both boundaries are affected. If CI owns a required check, link the run at handoff and state whether it passed, is pending, or is blocked.
  - **Packaged JVM:** Image or distribution contents, container startup, CLI or configuration wiring, or resources loaded from the packaged application.
  - **Packaged native:** Reflection or reachability metadata, runtime serialization of new or changed types, resource inclusion, JNI/FFI, or native startup and packaging.
- **Audit your test diff before handoff.** Look for missing failure cases, assertions coupled to implementation details, nondeterminism, and guarantees already covered elsewhere. Reuse expensive fixtures only when tests keep mutable state isolated. Clean up owned resources on failure and use job-level cleanup where cancellation can bypass normal teardown.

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
