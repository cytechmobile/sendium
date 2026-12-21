# Manual performance workflow preparation

`.github/workflows/performance-tests.yml` is manual-only. Open **Actions →
Performance Tests → Run workflow**, select the application branch with **Use
workflow from**, and set the inputs below. GitHub requires the workflow file on
the default branch before dispatch is available.

The preparation stage validates requests, builds both Linux architectures and
publishes verified identities. The [protected AWS job](AWS_EXECUTION.md) resolves
compatibility and invokes CloudFormation/SSM. Separate [reporting and cleanup](REPORTING.md)
jobs finalize results without cloud credentials and delete run-owned resources.
The [offline permissions/failure audit](AUDIT.md) records the verified boundaries
and remaining hosted confirmations. A completed preparation run is not a benchmark observation.

Only provisioning/execution requires review in `sendium-performance`.
Diagnostics and cleanup use `sendium-performance-recovery` without required
reviewers, with separate read-only and deletion-only roles. See
[recovery environment configuration](REPORTING.md#configuration).

## Inputs and defaults

GitHub's [current workflow syntax](https://docs.github.com/en/actions/reference/workflows-and-actions/workflow-syntax#onworkflow_dispatchinputs)
allows 25 top-level dispatch inputs (checked 2026-10-16). The form exposes nine inputs.

| Input | Default | Validation |
|---|---:|---|
| `benchmark_target` | `sendium` | `sendium` or `kannel`; one target per dispatch |
| `application_runtime` | `jvm` | Sendium: `jvm` or `native`; leave `jvm` for Kannel, which uses its C runtime |
| `application_branch` | blank | Sendium branch to resolve to an exact application SHA; blank uses the dispatch branch. Controller remains on the default branch. |
| `storage_profile` | `memory` | Sendium queues and provider correlation use the same backend: `memory`, `file` (SQLite), or `postgresql`. Leave `memory` selected for Kannel. |
| `ingress_mode` | `http` | Sendium: `http` or `smpp`; Kannel: HTTP only |
| `sendium_instance_type` | `t4g.small` | Gateway instance type for either target; actual regional/type compatibility is preflight work |
| `harness_instance_type` | `t4g.small` | Same as above |
| `offered_rate` | 30 | Finite, positive messages/sec, at most 1,000,000,000; fractional rates supported |
| `measurement_seconds` | 600 | Integer, 1–3600 |

The preset controls the 120-second warm-up, delivery receipts (enabled),
simulated provider response and receipt delays (5 ms and 1,000 ms), worker TPS
(0, unlimited) and the 120-second drain limit.

Settings merge into `performance/presets/aws-private-jvm-v1.json` and pass the
existing workload schema/compatibility/lifecycle-budget checks before builds.
Instance overrides become the effective preset's two EC2 defaults. RDS sizing,
networking, JVM arguments, capacities and retention come from the preset.
Regional offerings, memory, AMI/instance architectures, exact engine/JRE identities
and expiry readiness are resolved/checked in the protected execution path.

Numbers arrive through the JSON-serialized `inputs` context, not shell fragments.
Whole-number fields reject fractional values, booleans and values outside Java
integer bounds; offered rate retains valid fractions. Unknown fields, malformed
types, invalid durations/delays and non-finite values fail preparation.

## Sources and privilege boundaries

- **Sendium application:** use the original dispatch `github.sha`, not a subsequent lookup
  of the moving branch. Record the branch/ref and exact source SHA.
- **Harness/controller:** snapshot the maintained default branch once in the
  validation job, record its Git SHA and pin every later control/harness checkout
  to that SHA. Record `harnessRevision` separately from `applicationCommit`.
- **Kannel application:** build the pinned upstream archive and selected build
  patches with the maintained controller's packaging code. The application job
  checks out the captured controller SHA for this target. Record source/archive/
  patch and binary identities, `applicationCommit: null`, and the original
  `dispatchRevision` separately. The branch selector does not select Kannel's
  upstream version or substitute a Sendium commit for its archive identity.
- **Workflow:** record `github.workflow_sha` separately. GitHub executes the
  workflow definition selected by dispatch; protected-environment admission for
  AWS jobs remains maintainer-controlled in Tasks 5.2/5.4.
- **Builds:** use separate application and harness jobs on native GitHub-hosted
  `ubuntu-24.04` (x86_64) and `ubuntu-24.04-arm` runners, with Temurin Java 25.
  Build both architectures without guessing EC2 architecture from a family name.
  The AWS job selects matching builds after type/AMI resolution.
- **Credentials:** validation, both build jobs and independent manifest aggregation
  have only `contents: read`; no environment, OIDC grant, cloud credentials or
  repository secrets are supplied. Checkout credentials are not persisted.
  Build Maven caches are not shared between the application and trusted harness.
- **Verification:** a fresh unprivileged job verifies every artifact as data. It
  executes neither the selected application nor a downloaded harness. Privileged
  orchestration likewise must not execute those artifacts.

## Running Kannel after merge

The controller/harness policy remains **default-branch-only**. Merge the complete
workflow/controller changes to `main` before using the new target; dispatching an
unmerged feature branch would still load the old maintained controller. No
controller-revision override is introduced.

After merge, dispatch **Performance Tests**, choose `benchmark_target: kannel`,
`ingress_mode: http`, and leave `application_runtime: jvm` (the Sendium-only
selector). Keep both instance types at `t4g.small`. Other workload controls use
the same preset and generator. Kannel forwards to the same SMPP simulator and
uses PostgreSQL 17 with verified TLS even when message-level DLR is disabled.
Kannel/SMPP ingress and Kannel/Sendium-native combinations fail validation before
builds or AWS provisioning.

Both architectures build on native hosted runners and verify the runtime bundle
on minimal AL2023 before protected AWS jobs can start. The separate
**Performance tooling verification** PR workflow also checks native ARM64/x86_64
packaging, Java harness tests, report fixtures and Python orchestration contracts
without AWS credentials. Its packaging results must pass before the first AWS
dispatch; local emulated ARM compilation exceeded its deadline during bring-up.

Reports, CPU-credit evidence and permanent archive manifests identify Kannel and
its source/storage profile. An unavailable report leaves database provisioning
unresolved rather than claiming a successful database deployment. The message
spool is ephemeral; PostgreSQL does not imply identical recovery semantics with
Sendium. See the [deployment profile](../deployment/README.md#kannel-aws-deployment-profile)
for schema, readiness and transport details. Live AWS execution remains to be
validated after merge; local integration results are not AWS capacity findings.

## Sendium build and runtime details

Sendium benchmarks require the standalone Accepted architecture. One
`storage_profile` applies to the Accepted queue, every configured worker queue
(including SMPP delivery), and the provider correlation map. The harness verifies
the effective configuration and waits for the `standalone-outbound` readiness
check to report the matching `correlationBackend` before generating traffic.

Memory and file runs skip RDS and database credentials. File storage uses SQLite
in the gateway's private per-run `outbound/` directory, which is deleted with the
benchmark instance. PostgreSQL uses the existing RDS instance, verified TLS,
and RDS metrics. Both benchmark EC2 nodes still report resource evidence in all
three modes. Reports retain the `messageStorageProfile` and `dlrStorage` fields.

After the controller changes land on `main`, compare `memory`, `file` and
`postgresql` on the same recorded application and harness SHAs. Keep the runtime,
ingress, offered rate and measurement duration identical. Use `t4g.small` for
both EC2 nodes and the preset's `db.t4g.small` for PostgreSQL. Verify matching
storage labels, receipt completion, resource evidence and successful cleanup
before comparing throughput and latency.

To benchmark a specific Sendium branch, set `application_branch` to a branch that supports the
requested storage profile. The unprivileged preparation job resolves the application branch
without executing its code. The application build uses that exact SHA; controller/harness and workflow
revisions remain separately recorded. Branch selection is Sendium-only. Dispatch provisions paid AWS
resources; do not dispatch just to test the form.

Execution, diagnostics, cleanup, publication and archival reuse the application SHA captured by the
preparation job when revalidating the request. They do not resolve the application branch again or
substitute the dispatch commit; workflow and controller identities remain independent.

The maintained `build_selected_application.py` helper validates the exact selected
checkout, Linux runner architecture, Java 25 and absence of cloud credential
providers before building. JVM mode uses `-DskipTests -pl sendium-app -am package`
to produce the existing packaged distribution, without pulling a native compiler.

The native build path uses the existing `native` Maven profile and the preset's
digest-pinned UBI9/Mandrel Java 25 builder, on a matching native ARM64/x86_64 runner.
It uses compatibility CPU flags and remote-container copying so Docker daemon
paths need not match the Maven process's filesystem. The actual compiler version,
builder digest, architecture and explicit compatibility arguments are recorded in
`sendium-app/target/performance-native-build.json` after successful compilation and
ELF validation, then incorporated into the application manifest. Failed builds
cannot emit a successful build identity. Integration tests are not run as part of
native compilation; DLR-inclusive execution is verified separately.

Native deployment validates the selected build identity against the resolved EC2
architecture before staging. The node checks the executable's ELF header and
executable mode, then launches it directly with the preset's native heap arguments.
It retains Java 25 for the configuration generator; the harness runs on Java in
both modes. Sampling follows the actual application process ID. Reports include
runtime/build provenance, and revision-comparison tooling rejects mixed runtimes.

Local runtime verification used the x86_64 native build of application `ac105f6`
on Amazon Linux 2023 with PostgreSQL 17. Short HTTP and SMPP cases each completed
four measured messages and all four DLRs; readiness failure, sampling, configuration
generation and redacted output collection also passed. This is startup/integration
evidence. ARM64 compilation/execution, PostgreSQL TLS in native mode and full AWS
performance workloads remain separate verification steps.

The maintained harness uses `-Pperformance -pl
performance/harness verify`, including its unit/socket tests. Ordinary repository
CI and AWS scenario runs remain separate acceptance evidence.

## Published build inputs

Artifact names include run ID **and attempt**. The normalized request is:

```text
performance-request-<runId>-<attempt>/request.json
```

It contains effective settings, run identity, application ref/commit,
harness/controller SHA, workflow SHA and the workflow URL. Each build publishes:

```text
performance-application-<architecture>-<runId>-<attempt>/
  application.tar.gz
  build-manifest.json
performance-harness-<architecture>-<runId>-<attempt>/
  harness.jar
  build-manifest.json
```

The application archive contains the **complete `quarkus-app/` tree**, including
libraries. Packaging rejects symlinks/special entries, bounds expanded/compressed
size and checks the source checkout's HEAD and actual build-runner architecture.
Harness packaging selects the primary shaded JAR without hardcoding the release
version or including intermediate/original/classifier JARs. Each manifest records
the component, run identity, exact source SHA, architecture, build Java version,
file name, byte size and SHA-256.

The independent `build-ready` job downloads all four builds, verifies strict
manifest fields/identity, fixed payload paths, exact sizes/digests and source
revisions, and publishes:

```text
performance-build-inputs-<runId>-<attempt>/build-inputs.json
```

All artifacts currently use the preset's 30-day retention. Preparation summaries
show settings/revisions and state that these are build inputs, not performance
findings. No runtime-generated credentials or private deployment configuration
exist at this stage. The helper's per-object transport limit is 1 GiB.

Fresh attempts have fresh identities/artifact names and never reuse another
attempt's inputs. For a complete retry, rerun all jobs or dispatch a new run so
validation emits the current attempt's request. A failed-jobs-only retry does not
recreate artifacts from an already completed validation job for the new attempt.

## Release compatibility

`release-please-config.json` explicitly includes the opt-in harness parent POM in
generic version updates, using its `x-release-please-version` marker. This avoids
relying on normal Maven-module discovery for a profile-only module. Preparation
tests check parent/root alignment and update registration; packaging tests also
use a different harness version to verify that file selection is version-agnostic.

## Verification

```sh
python -m pip install -r performance/workflow/requirements-dev.txt
python -m unittest discover -s performance/workflow -p 'test_*.py'
actionlint .github/workflows/performance-tests.yml
./mvnw -B -ntp -Pperformance -pl performance/harness verify
```

Tests cover defaults/all controls, boolean/fractional values, schema/budget/runtime
bounds, malformed inputs, source/attempt/architecture mismatch, complete archive
contents, digest tampering, manifest fields/paths, symlinks, escaped summaries,
workflow permission/source/runner contracts and release-parent alignment. Linux
runs the symlink test; Windows skips it without developer-mode privileges.
Workflow syntax/actionlint and local helper/Maven checks do not prove hosted-runner
execution; actual dispatch verification remains Task 5.4.
