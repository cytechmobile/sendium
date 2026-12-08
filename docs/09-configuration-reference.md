# Configuration Reference

This page summarizes runtime configuration files, application paths, environment variables, and API discovery endpoints.

## Runtime Configuration Paths

By default, Sendium reads these files relative to the application working directory:

| Property | Default | Description |
| :--- | :--- | :--- |
| `smsg.routing.file.path` | `conf/routingTable.conf` | Routing rules file. |
| `smsg.properties.file.path` | `conf/smsg.properties` | Worker and SMPP configuration file. |
| `smsg.credentials.file.path` | `conf/credentials.yml` | HTTP and SMPP credential file. |

In the Docker image, the working directory is `/work`, so the default configuration directory is `/work/conf`.

## Docker Images

| Image | Runtime |
| :--- | :--- |
| `cytechmobile/sendium:latest` | JVM image based on Eclipse Temurin 25 JRE. |
| `cytechmobile/sendium:latest-native` | Native executable image. |

## Important Files

| File | Description |
| :--- | :--- |
| `credentials.yml` | Authentication profiles for HTTP and SMPP clients. |
| `smsg.properties` | Worker definitions, SMPP server/client configuration, retry behavior, logging-related worker settings. |
| `routingTable.conf` | Routing tables and rules used to select workers. |

## Simulated outbound delivery (test only)

The opt-in `simulator` worker accepts SMS without contacting a provider and
generates synthetic final DLRs through the normal DLR pipeline. It does **not**
send real SMS, verify upstream connectivity, or model handset delivery.

In `conf/smsg.properties`:

```properties
outSms.instance.demo.type=simulator
outSms.instance.demo.enable=true
outSms.instance.demo.outcome=delivered
outSms.instance.demo.generateDlrs=true
outSms.instance.demo.tps=10
```

Add `demo::default:` to your existing `[MESSAGE]` routing table **instead of**
the real provider route for the test traffic. Preserve the normal DLR route to
your SMPP server; do not route DLR messages to the simulator.

| Worker property | Default | Meaning |
| :--- | :--- | :--- |
| `outcome` | `delivered` | Fixed final result: `delivered`, `failed`, or `expired` (case-insensitive). |
| `generateDlrs` | `true` | Generate a receipt only if the submitting client requested one. `false` also skips correlation storage, so it does not leave waiting DLR records. |
| `tps` | `0` | Existing worker rate limit; `0` means unlimited. |

Invalid outcomes/booleans reject worker initialization rather than falling back.
The worker emits an explicit simulation warning when configured. Existing worker
pause, thread count and filter controls remain available. Outcome and receipt
settings are snapshotted per submission, so later edits do not change an in-flight
handoff retry.

Use the normal HTTP callback or SMPP receipt-request options and enable Sendium
DLR persistence as described in [DLR persistence](13-dlr-persistence.md). Both
PostgreSQL and file storage use the same simulator path. The simulator first waits
for correlation acceptance, then resolves the synthetic result. Failed handoffs
retain pending SMS ownership and retry without counting another simulated send;
once the DLR state is committed, the DLR backend owns callback retries or receipts
for disconnected SMPP clients. Crash recovery remains at least once, not exactly once.

There is no configurable receipt delay or random outcome. One simulated request
represents one logical routed SMS; long-message SMPP segmentation is not modeled.
Provider request metrics identify this traffic as `simulator.demo`; acceptance is
always synthetic provider acceptance, even when the later final DLR is failed or
expired. Do not mix these figures with real-provider delivery statistics.
No simulator is enabled by default and Quick Start configuration is unchanged.

## Common Docker Environment Variables

| Variable | Example | Description |
| :--- | :--- | :--- |
| `QUARKUS_LOG_LEVEL` | `INFO` | Root Quarkus log level. |
| `LOG_LEVEL` | `INFO` | Sendium package log level. |
| `QUARKUS_LOG_CONSOLE_ENABLE` | `false` | Enables or disables console logging. |
| `QUARKUS_LOG_FILE_ENABLE` | `true` | Enables or disables file logging. |
| `QUARKUS_LOG_FILE_PATH` | `/work/logs/smsg.log` | Main application log path. |
| `QUARKUS_LOG_FILE_SMPPCLIENT_PATH` | `/work/logs/smppclient.log` | SMPP client log path. |
| `QUARKUS_LOG_FILE_SMPPSERVER_PATH` | `/work/logs/smppserver.log` | SMPP server log path. |
| `QUARKUS_HTTP_ACCESS_LOG_ENABLE` | `true` | Enables HTTP access logging. |
| `QUARKUS_HTTP_ACCESS_LOG_DIRECTORY` | `/work/logs` | HTTP access log directory. |

## Outbound Message Storage Profile

The standalone application reads these global, startup-only settings from Quarkus configuration
(`application.properties`, JVM `-D` properties, or the environment). They are not hot-reloaded worker
settings in `smsg.properties`.

| Property | Environment variable | Default |
| :--- | :--- | :--- |
| `sendium.message.pending.backend` | `SENDIUM_MESSAGE_PENDING_BACKEND` | `memory` |
| `sendium.message.pending.path` | `SENDIUM_MESSAGE_PENDING_PATH` | None; required for `file` pending |
| `sendium.message.router-queue.backend` | `SENDIUM_MESSAGE_ROUTER_QUEUE_BACKEND` | `memory` |
| `sendium.message.routed-work.backend` | `SENDIUM_MESSAGE_ROUTED_WORK_BACKEND` | `memory` |
| `sendium.message.pending.capacity` | `SENDIUM_MESSAGE_PENDING_CAPACITY` | `10000` |
| `sendium.message.router-queue.capacity` | `SENDIUM_MESSAGE_ROUTER_QUEUE_CAPACITY` | `1000` |
| `sendium.message.selection-batch-size` | `SENDIUM_MESSAGE_SELECTION_BATCH_SIZE` | `100` |

**`memory/memory/memory`**, **`file/memory/memory`**, **`file/file/memory`**, **`file/memory/file`**, **`file/file/file`**,
**`postgresql/memory/memory`**, **`postgresql/postgresql/memory`**, **`postgresql/memory/postgresql`**
and **`postgresql/postgresql/postgresql`** are selectable. Missing backend settings default to `memory`;
explicitly empty, unknown, or unsupported values fail startup. Values are case-sensitive. Requests
such as a durable selected/routed backend with memory pending, or file/PostgreSQL mixes, fail
with an error naming the supported profiles and configuration keys. There is no
fallback to a less durable backend.

For `postgresql` pending, configure the shared `SENDIUM_POSTGRESQL_*` connection/pool settings below;
no pending path is needed. One borrowed pool connection owns outbound storage and its transactions
for the process lifetime. Size the shared pool for additional DLR/concurrent database work.
Acceptance follows commit; startup reconciliation precedes admission. Memory selected storage repeats
selection on restart. With `router-queue.backend=postgresql`, committed selected IDs, payloads and
complete source ownership restore without reselection; runtime release mutations do not overwrite
the committed restart snapshot. With memory routed storage, routing repeats after restart.
With `routed-work.backend=postgresql`, committed execution IDs, destinations and routed payloads restore
without rerouting; these assignments outrank selected scheduling. Terminal authorization resumes cleanup
without resending. Workers hydrate at most `selection-batch-size` queued plus taken messages per requested
destination; pre-provider deferral advances bounded traversal past blocked work.
An ambiguously completed provider send can repeat in every durable profile.
Drain all retained selected snapshots, including those owned by routed work, before switching selected storage to memory. Drain routed
assignments and terminal cleanup receipts before switching routed storage to memory; startup rejects
profiles that would ignore retained checkpoints.
DLR storage remains independently selected. See [PostgreSQL Outbound Storage](17-postgresql-outbound-storage.md)
for database durability, backup and drain-before-switch requirements.

Validation runs before Sendium's file-watcher and router/worker startup observers. The validated
profile is retained for the process lifetime. Startup logs the effective profile and its durability limits.
Memory pending is non-durable: accepted messages and in-flight work can be lost on restart. The current
standalone pipeline binds HTTP/SMPP to one shared coordinator and executes bounded selection, routing,
lifecycle-aware provider submission (SMPP clients or the simulator), retries and terminal handoffs. All capacity/batch settings must be positive.

For `file` pending, set `sendium.message.pending.path` explicitly to a writable local spool directory.
Only one process may own it. Startup validates and reconstructs retained sources before admission;
unsafe storage fails closed. Retain the directory across process/container restarts. With memory routed,
routing repeats after restart; memory selected also repeats selection. With file selected, committed
selections (including identities, full source membership and selected payloads) restore without reselection.
With file routed, committed assignments restore their payload and destination without selection/routing
again, regardless of selected backend. Required DLR handoffs must succeed before accepted/selected cleanup.
Power-loss durability and exactly-once delivery are not guaranteed.
Drain the spool or preserve it for later file-profile recovery before switching to memory or rolling back;
changing the selector does not migrate retained messages. Opening a spool with outstanding selected files
under a memory selected backend, or outstanding routed files under memory routed, is rejected without fallback.
Preserve a compatible binary and the entire spool
if it cannot be drained; see the [rollback procedure](16-filesystem-pending-storage.md#rollback-or-switching-back-to-memory).

Pending capacity counts retained accepted sources (including held multipart parts); router capacity
counts the runtime window of queued plus taken unassigned selections. File-selected recovery keeps
excess records on disk when capacity is lowered; it does not discard them or load the whole backlog.
Routed capacity equals pending source capacity, so
normal source-retaining operation does not introduce a smaller destination-record bound. Partial terminal
cleanup may still occupy routed slots after sources are removed; such cleanup failures require retry.
Selection and each destination take loop process at most the configured batch size per poll.
For file routed storage, that batch size also bounds queued plus taken runtime payloads per requested
destination; unopened destinations remain on disk. Reduced capacities do not discard recovered work.
See [Outbound Message Storage](14-outbound-storage.md).

The producer and startup observer live only in `sendium-app`. Embedding `sendium-core` does not
activate this validation, configure an outbound coordinator, or enforce the standalone profile list.
Embedding applications own their assembly. Outbound message selectors do not change the independently
configured DLR subsystem below.

## PostgreSQL Receipt Snapshot Metrics

| Property | Environment variable | Default |
| :--- | :--- | :--- |
| `sendium.metrics.storage.enabled` | `SENDIUM_METRICS_STORAGE_ENABLED` | `true` |
| `sendium.metrics.storage.interval` | `SENDIUM_METRICS_STORAGE_INTERVAL` | `60s` |
| `sendium.metrics.storage.timeout` | `SENDIUM_METRICS_STORAGE_TIMEOUT` | `2s` |
| `sendium.metrics.storage.max-rows` | `SENDIUM_METRICS_STORAGE_MAX_ROWS` | `100000` |

The single `enabled` switch defaults to `true` and controls only receipt snapshot reads from the selected DLR backend (PostgreSQL or file). Set it to `false` and restart to stop those reads. The standalone memory Pending/Selected/Routed gauges are always bound; admission/provider/receipt event counters, storage operations and normal processing are unchanged. Receipt collection only exists when the DLR persistence subsystem is configured. It reads at most `max-rows + 1` statuses and publishes complete counts only within the budget; disabled, failed, over-budget, uninitialized or stale snapshots are NaN, not zero.

Interval must be at least 1 second, query timeout a positive whole-second duration and row budget between 1 and 2147483646. These settings require restart. For PostgreSQL, timeout applies to the JDBC statement; connection acquisition retains the existing shared datasource limit (5 seconds by default). For file storage, it is an elapsed deadline that interrupts the snapshot query. No overlapping collection runs or scrape-triggered SQL are used. Memory occupancy stays live rather than following the refresh interval. See [Monitoring And Observability](08-monitoring-observability.md#storage-collection-controls-and-availability) for availability signals, cost limitations and shared-store deployment guidance.

## DLR Storage Environment Variables

| Variable | Default | Description |
| :--- | :--- | :--- |
| `SENDIUM_DLR_STORAGE_BACKEND` | `postgresql` | Startup-only DLR backend: `postgresql`, `file`, `memory` or `disabled`, independently of outbound storage. Memory is process-local; disabled rejects receipt-requesting ingress rather than promising receipts. Other values fail startup. |
| `SENDIUM_DLR_STORAGE_FILE_PATH` | None | Required for `file`: a local directory exclusively owned by one Sendium process, separate from the pending SMS path. |
| `SENDIUM_DLR_STORAGE_FILE_FAILED_RETENTION` | `7D` | File backend: positive retention of finally failed deliveries, measured from the failure. |
| `SENDIUM_POSTGRESQL_JDBC_URL` | Empty | Shared Sendium PostgreSQL JDBC URL. |
| `SENDIUM_POSTGRESQL_USERNAME` | Empty | PostgreSQL role name when required by the database authentication method. |
| `SENDIUM_POSTGRESQL_PASSWORD` | Empty | PostgreSQL password when required; provide through an access-controlled environment or secret. |
| `SENDIUM_POSTGRESQL_POOL_MIN_SIZE` | `0` | Minimum shared datasource pool size. |
| `SENDIUM_POSTGRESQL_POOL_MAX_SIZE` | `10` | Maximum shared datasource pool size. |
| `SENDIUM_POSTGRESQL_ACQUISITION_TIMEOUT` | `5S` | Maximum wait for a pooled connection. |
| `SENDIUM_DLR_DELIVERY_CLAIM_DURATION` | `5M` | Lease duration for an active HTTP or SMPP DLR delivery attempt. |
| `SENDIUM_DLR_BATCH_SIZE` | `100` | Maximum provider outcomes/receipt events per batch transaction (1–1,000). |
| `SENDIUM_DLR_BATCH_MAX_DELAY` | `500ms` | Positive maximum batch collection wait; full batches flush earlier. Database/backlog waiting is additional. |
| `SENDIUM_DLR_BATCH_QUEUE_CAPACITY` | `10000` | Positive bound on provider events queued, persisting or completing per process. |

PostgreSQL is the default DLR persistence backend, and startup is fail-closed. Startup requires a valid datasource URL and any username, password, certificates, or tokens required by the database authentication method; a bare launch fails rather than falling back to local or in-memory storage. Selecting a non-PostgreSQL DLR backend leaves the shared PostgreSQL datasource and migration inactive only when outbound storage does not require them. File storage is limited to one process and has documented corruption limits; PostgreSQL is recommended for critical or high-volume DLR production. See [DLR Persistence](13-dlr-persistence.md) for the complete durability contract.

### Core Embedding

`sendium.dlr.persistence.enabled` is a build-time setting. The `sendium-core` module leaves it undefined, which means disabled; the standalone `sendium-app` sets it to `true`.

When disabled, Sendium does not create its DLR services or DLR readiness check. The shared PostgreSQL
datasource and Flyway migration still activate when PostgreSQL outbound storage requires them.
Submissions are still accepted and routed, but no gateway DLR state is stored and Sendium emits no
delivery receipts of its own. An application that embeds `sendium-core` must declare the property as
`true` before Quarkus augmentation to opt into the complete DLR subsystem. The claim duration is
configured with `sendium.dlr.delivery-claim-duration`. DLR persistence alone does not make ingress
database-dependent; PostgreSQL pending admission does. If a required provider/DLR handoff fails,
outbound ownership remains retained for handoff retry rather than resending a provider-accepted request.

## Logs

| Log | Description |
| :--- | :--- |
| `smsg.log` | Main application log. |
| `smppclient.log` | SMPP client connection and message activity. |
| `smppserver.log` | SMPP server bind, session, and message activity. |
| `httpapi.log` | HTTP API access log when file logging is enabled. |

`httpapi.log` records the HTTP method, request path, protocol, response status, bytes sent, response time, referer, and user agent by default. It intentionally omits the query string because the Kannel-compatible `/sendsms` API carries credentials, phone numbers, callback URLs, and message text in query parameters.

If you customize `quarkus.http.access-log.pattern`, avoid `%r`, `%q`, `%{QUERY_STRING}`, and `%{q,...}` unless the resulting logs are treated as sensitive data.

Worker diagnostic flags such as `log.pdus`, `log.bytes`, `print.msgs`, `print.resps`, and `print.mos` are disabled by default. Enabling them can write SMPP credentials, phone numbers, provider identifiers, callback URLs, and message bodies to logs.

Lifecycle trace logs use `operation|status|field:value` and are controlled by `message.trace.mode`. The default `necessary` mode keeps `submitMessage|accepted`, `submitToProvider|submitted`, `receiveDlr|processed`, and `deliverToClient|sent`; use `off` to disable all message-flow logs or `all` to include route/enqueue/response/retry detail. Internal event identifiers and filtering behavior are unchanged.

## OpenAPI

When the HTTP server is running, Sendium exposes:

| Endpoint | Description |
| :--- | :--- |
| `/swagger-ui` | Interactive Swagger UI. |
| `/openapi.json` | OpenAPI JSON document. |
| `/q/health/ready` | Readiness status and selected DLR storage availability. |
| `/q/metrics` | Prometheus metrics, including DLR storage and datasource metrics. |

## Related Documentation

- [Docker Deployment](02-docker-deployment.md)
- [Authentication and Security](03-auth-security.md)
- [SMPP Configuration](04-smpp-configuration.md)
- [Routing Engine](05-routing-engine.md)
- [DLR Persistence](13-dlr-persistence.md)
- [Outbound Message Storage](14-outbound-storage.md)
