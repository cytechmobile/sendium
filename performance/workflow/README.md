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
allows 25 top-level dispatch inputs (checked 2026-10-16). The form exposes 15 inputs
(13 required), with worker TPS and maximum drain controlled by the preset instead.

| Input | Default | Validation |
|---|---:|---|
| `benchmark_target` | `sendium` | `sendium` or `kannel`; one target per dispatch |
| `application_runtime` | `jvm` | Sendium: `jvm` or `native`; leave `jvm` for Kannel, which uses its C runtime |
| `application_branch` | blank | Sendium branch to resolve to an exact application SHA; blank uses the dispatch branch. Independent of controller/harness selection. |
| `controller_revision` | blank | Reviewed, full lowercase 40-character controller/harness commit SHA from this repository; blank snapshots the default branch. This code executes with AWS roles. |
| `storage_profile` | `memory/memory/memory` | Sendium pending/selected/routed: existing memory/file profiles or any of the four [PostgreSQL profiles](#postgresql-outbound-storage). Leave the default for Kannel. |
| `dlr_storage` | `postgresql` | Sendium DLR storage: `postgresql`, `file` or `memory`. Leave the default for Kannel. |
| `ingress_mode` | `http` | Sendium: `http` or `smpp`; Kannel: HTTP only |
| `sendium_instance_type` | `t4g.small` | Gateway instance type for either target; actual regional/type compatibility is preflight work |
| `harness_instance_type` | `t4g.small` | Same as above |
| `offered_rate` | 30 | Finite, positive messages/sec, at most 1,000,000,000; fractional rates supported |
| `warmup_seconds` | 120 | Integer, 0–600 |
| `measurement_seconds` | 600 | Integer, 1–3600 |
| `dlr_enabled` | `true` | Boolean; `false` remains false through normalization |
| `provider_response_delay_ms` | 5 | Integer, 0–10000 |
| `provider_dlr_delay_ms` | 1000 | Integer, 0–60000 |

The `worker_tps` and `drain_seconds` input blocks are commented out of the workflow.
Normalization uses the preset defaults: `workerTps: 0` (unlimited) and
`drainTimeoutSeconds: 120`. Both settings remain active internally; hiding their
form controls does not disable the outgoing worker limit mechanism or drain phase.

Settings merge into `performance/presets/aws-private-jvm-v1.json` and pass the
existing workload schema/compatibility/lifecycle-budget checks before builds.
Instance overrides become the effective preset's two EC2 defaults. RDS, storage,
networking, JVM arguments, capacities and retention remain preset settings.
Regional offerings, memory, AMI/instance architectures, exact engine/JRE identities
and expiry readiness are resolved/checked in the protected execution path.

Numbers arrive through the JSON-serialized `inputs` context, not shell fragments.
Whole-number fields reject fractional values, booleans and values outside Java
integer bounds; offered rate retains valid fractions. Unknown fields, malformed
types, invalid durations/delays and non-finite values fail preparation.

## Sources and privilege boundaries

- **Sendium application:** use the original dispatch `github.sha`, not a subsequent lookup
  of the moving branch. Record the branch/ref and exact source SHA.
- **Harness/controller:** snapshot the default branch, or explicit `controller_revision`, once in the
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

## Running Kannel

The default controller/harness source is the default branch. Pre-merge tooling verification
can instead select a reviewed exact `controller_revision` from a compatible integration
branch as described in [protected execution](AWS_EXECUTION.md#pre-merge-controller-selection).

Dispatch **Performance Tests**, choose `benchmark_target: kannel`,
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

`storage_profile` is independent of JVM/native runtime and HTTP/SMPP ingress and defaults to
`memory/memory/memory`. It controls all three backends. The old `pending_backend` dispatch input and
`pending-backend` sentinel have been removed; API/CLI callers must use `storage_profile` instead.
Unsupported combinations are rejected before deployment.
For file pending storage, the gateway node creates a private writable
`pending/` directory under its existing per-run root and passes explicit backend/path settings to
the application process. Existing spool content is not cleared on reconfiguration. This uses the
instance's existing root volume: it survives application restarts but is deleted with the temporary
benchmark instance; it is not a new retained production volume or a backup.

The effective configuration, `results.json` application metadata, and Markdown summary record
`messageStorageProfile`. Publication rejects results labeled with a different profile from the
normalized request, so durable runs cannot silently be reported as memory runs.
Kannel retains its own spool settings and rejects Sendium's durable outbound choices. The selected
application revision must implement the requested profile; choosing `file` does not retrofit older builds.

`dlr_storage` selects Sendium's DLR backend independently of the storage profile, runtime and ingress,
and defaults to `postgresql`. With `file`, the gateway node creates a private `dlr/` directory beside
`pending/` under its per-run root and sets `SENDIUM_DLR_STORAGE_BACKEND=file` and
`SENDIUM_DLR_STORAGE_FILE_PATH` for the application process. Traffic starts only after the
`sendium-dlr-storage` readiness check reports `backend=file`. The effective configuration,
`results.json` application metadata and Markdown summary record `dlrStorage`, and publication rejects
results labelled with a different storage from the request. Compare runs using otherwise identical
inputs. Kannel rejects Sendium's `file` and `memory` choices. The selected
application revision must include the file DLR backend; choosing `file` does not retrofit older
builds. The DLR files live on the temporary instance's root volume and are deleted with it.

With `memory`, the gateway sets `SENDIUM_DLR_STORAGE_BACKEND=memory`, creates no DLR directory,
and requires readiness to report `backend=memory` before traffic starts. Memory DLR state is
process-local and disappears on restart, independently of any file-backed SMS stages.
The selected application revision must implement memory DLR; this tooling does not retrofit it
onto older applications. No new memory-capacity, retry-timing or workload controls are added.

File- and memory-DLR runs with memory/file outbound storage provision no RDS instance, database secret, subnet group or parameter group.
The controller skips PostgreSQL availability checks, the Sendium node reads no database secret
and the generator emits no datasource settings or PostgreSQL credentials. Reports record
`database.provisioned: false` and `resourceMetricsRequired: false`, state "No database provisioned",
and omit the RDS resources section. Diagnostics still collect both EC2 nodes' resource evidence.
PostgreSQL runs (including Kannel) retain their database, verified TLS and RDS metrics.
The shared private network and CA bundle download are unchanged.

### PostgreSQL outbound storage

The workflow accepts `postgresql/memory/memory`, `postgresql/postgresql/memory`,
`postgresql/memory/postgresql` and `postgresql/postgresql/postgresql` with JVM/native and
HTTP/SMPP ingress. DLR storage remains independent; file/PostgreSQL outbound mixes and
all Sendium durable outbound choices for Kannel are rejected before deployment.

Provisioning, regional availability checks, gateway-only secret access, deployment inspection
and RDS evidence collection use the union of PostgreSQL outbound and PostgreSQL DLR requirements.
Both use one run-owned database, not a database per stage. File/memory DLR selection therefore
does not disable the database when pending storage is PostgreSQL. The gateway passes all three
backend selectors to the application and creates no filesystem pending spool for PostgreSQL.
Effective configuration and results preserve the exact profile separately from the DLR backend,
including failed/unavailable reports; unresolved database state is not reported as database-free.

The application and selected harness must include PR #430's shared `sendium` datasource
configuration before execution. This tooling does not duplicate those application/harness changes
or migrate older artifacts. Neither PR needs to be merged to `main` to benchmark:

1. Publish a reviewed `perf/*` integration branch containing the application and tooling changes.
2. Select that branch in **Use workflow from**, so the workflow definition includes these inputs.
3. Set `controller_revision` to that integration commit's full SHA. Leave `application_branch`
   blank to build the same dispatch commit, or select a compatible application branch explicitly.
4. Choose the profile/workload and review all three source identities in the preparation summary
   before approving AWS execution. Keep the integration branch unchanged during the run.

Selecting only `application_branch` does not change the controller/harness: blank
`controller_revision` still uses default-branch code. All later jobs use the captured controller
SHA, including builds, provisioning, reporting, recovery and archive. The selected workflow
branch must be allowed in both protected environments; do not widen permissions to all branches.
The controller is executable privileged code, not just benchmark input: review it and the
workflow before dispatch, including recovery/archive paths that have no separate reviewer gate.
See [the execution security boundary](AWS_EXECUTION.md#pre-merge-controller-selection).

The existing pool maximum of 10 is unchanged; outbound holds one session,
leaving the remaining pool capacity for DLR work.

No new traffic matrix, recovery workload, memory limit, database tuning or automatic benchmark
dispatch is introduced. AWS provisioning is paid and still requires the existing approval gate.

To compare the memory implementation with file DLR, first merge this controller change to `main`.
Dispatch **Performance Tests** from `main` with `application_branch=feat/334-memory-dlr`, keep
`storage_profile`, runtime, ingress and workload identical, and vary only `dlr_storage=file` versus
`dlr_storage=memory`. `storage_profile=memory/memory/memory` describes SMS stages, **not** the DLR backend.
The request, effective configuration, measured/failed reports and permanent archive preserve the
selected DLR backend. `disabled` is not a dispatch option in this update.

To benchmark the filesystem-stage feature branch, first merge this workflow/controller change to
`main`. Run **Performance Tests** using workflow branch `main`, set
`application_branch=feat/345-filesystem-stages` and `storage_profile=file/file/file`, then choose
the desired runtime/ingress/workload. The unprivileged preparation job resolves the application branch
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
