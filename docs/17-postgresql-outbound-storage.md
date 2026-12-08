# PostgreSQL Outbound Storage

## How a message moves through storage

The three storage settings are **Pending / Selected / Routed**: what Sendium accepted,
the prepared message it will route, and the destination and payload it will dispatch.
All four profiles in this guide use PostgreSQL for Pending. Setting Selected or Routed to
memory skips that stage's durable checkpoint, not the stage itself.

The statuses below are internal checkpoints in `message_execution`, not delivery results.

| Stage and responsible store | PostgreSQL work and commit boundary |
|---|---|
| **1. Accept — Pending** | Save the original submission in `message_source`; for ordinary work, create an `ACCEPTED` execution and link it to the source. **Commit before** returning HTTP `202` or SMPP success. Ordinary submissions can share a transaction (up to 100 requests, with a 100 ms collection window). Held and multipart submissions use a direct transaction; a part can be accepted before its execution exists. |
| **2. Select — Pending supplies inputs; Selected holds the prepared message** | Read eligible work and source payloads, assembling multipart content if needed. With **PostgreSQL Selected**, save and claim `SELECTED` snapshots in one bounded batch transaction, then publish them to the runtime queue. With **memory Selected**, Pending still reads and claims work in PostgreSQL, but the prepared snapshot stays in memory. |
| **3. Assign a destination — Routed** | Routing rules run in the application. With **PostgreSQL Routed**, save the destination and payload on the same execution row as `DESTINATION_ASSIGNED`, with **one commit per assignment**. With **memory Routed**, the assignment stays in memory. |
| **4. Claim and dispatch — Routed and the provider worker** | With **PostgreSQL Routed**, claim a bounded batch for one destination in descending priority, oldest execution first within a priority, and **commit before dispatch**. With **memory Routed**, take work from memory. The provider request and response happen outside the database transaction; `DESTINATION_ASSIGNED` does not mean a request was sent or accepted. |
| **5. Complete outbound — Routed** | After the final success or failure and any required handoffs, **PostgreSQL Routed** marks the execution `OUTBOUND_COMPLETE`: recovery should clean up, not dispatch it again. With **memory Routed**, there is no durable outbound completion marker. |
| **6. Remove sources and finish — Pending, Selected and Routed** | Delete the accepted sources and their ownership links, and clean up multipart membership as needed. Retire the selected snapshot and delete the execution. Where cleanup is staged, `SOURCES_REMOVED` records that the sources are gone but the execution still needs final cleanup. **It is not waiting for a delivery receipt (DLR).** |

With **all three stages in PostgreSQL**, steps 5 and 6 share **one transaction per
execution**, even if it owns several source rows. `OUTBOUND_COMPLETE` and `SOURCES_REMOVED`
are intermediate updates, not separately committed states: another session sees the assigned
row before the commit and no row after it. With **PostgreSQL / memory / PostgreSQL**,
completion, source removal and final execution deletion commit separately. With **memory
Routed**, Pending deletes the execution and sources together.

**`claim_owner`** is `NULL` for unclaimed work. A temporary UUID marks an active store claim
or a deferred dispatch retry pass. It is not a provider ID or proof of a send.
A new outbound owner clears stale claims during recovery after acquiring the database's
exclusive outbound lock.

**Batching:** the admission collection window is not a response-time guarantee.
Selection batches and per-destination dispatch windows use
`sendium.message.selection-batch-size` (default **100**) and available space.
Assignment and final cleanup are per execution, not per batch.
Priority applies at each PostgreSQL claim. It does not reorder work already prefetched or
handed to a provider. Sustained higher-priority traffic can delay lower-priority work.

## What survives a restart

| Pending / Selected / Routed | Recovery |
|---|---|
| `postgresql/memory/memory` | Recover accepted sources; repeat selection and routing. |
| `postgresql/postgresql/memory` | Restore committed selected snapshots and their source ownership; run routing again. |
| `postgresql/memory/postgresql` | Restore recorded destinations and dispatch payloads without rerouting them; select and route work without a recorded assignment again. |
| `postgresql/postgresql/postgresql` | Restore the latest committed checkpoint: select accepted sources, route selected snapshots, or resume dispatch to a recorded destination. |

Recovery finishes any committed outbound cleanup checkpoints without sending that work again.
If the provider accepted a request but Sendium crashed before committing completion,
recovery may resend it. **Outbound delivery is not exactly-once.** Provider attempt
outcomes, retry counts and retry timing are not durable outbound checkpoints. In a live
process, a failed required handoff is retried without repeating an already accepted provider
request. Handset DLR tracking has its own lifecycle.

## Configuration

The five existing memory/file profiles remain available. File/PostgreSQL mixes, online migration
and active-active processing are not supported.

```properties
sendium.message.pending.backend=postgresql
sendium.message.router-queue.backend=memory
sendium.message.routed-work.backend=memory
```

Set `sendium.message.router-queue.backend=postgresql` to retain committed selections.
Independently set `sendium.message.routed-work.backend=postgresql` to retain recorded assignments.

Supply `SENDIUM_POSTGRESQL_JDBC_URL`, `SENDIUM_POSTGRESQL_USERNAME` and
`SENDIUM_POSTGRESQL_PASSWORD` through protected configuration. The named `sendium` datasource,
`sendium` schema and Flyway history are shared with PostgreSQL DLR handling. They activate when
either outbound storage or enabled DLR handling requires PostgreSQL. DLR mode remains independent;
non-PostgreSQL or build-time-absent DLR handling does not disable PostgreSQL pending storage.

One pool connection remains borrowed for outbound ownership and transactions. The default shared
pool maximum is 10; leave connections available for concurrent DLR work and other database users.
No transaction spans provider network requests. Only one Sendium outbound owner may use a database;
a competing owner fails startup. Losing the owning session fails storage closed, without transparent
reconnect or memory fallback. Requests already in flight are not fenced by the database lock.

## Capacity and recovery details

HTTP 202 / SMPP success follows a committed immutable accepted source. Every separately accepted
multipart occurrence consumes capacity, including duplicate ordinals. Capacity defaults to 10,000
sources; moving a source downstream does not free a slot. Database failure maps to HTTP 503 /
SMPP `STATUS_SYSERR`; capacity maps to HTTP 503 / SMPP `STATUS_THROTTLED`.

`message_source` holds full accepted envelopes using the existing versioned CBOR format.
`message_execution` records the execution checkpoints, and `message_execution_source` links
every owned source, including duplicates. The `execution_id` key remains the same through selection,
assignment and cleanup. An execution ID alone does not mean a selected snapshot has been committed.
`multipart_group` / `multipart_member` retain matching identity, original/duplicate membership,
closure and exact seconds/nanoseconds deadlines. Publication closes a group and binds every
retained contributing source atomically. Complete groups assemble originals in ordinal order;
expired incomplete groups publish each available original with its duplicates.

Startup validates accepted envelopes, relational membership and execution ownership before
admission/readiness opens. Indexed due-group polling and bounded ready selection do not hydrate
waiting multipart payloads for ordinary messages. Payload assembly occurs when selected.
Unknown/corrupt data fails recovery rather than being skipped or deleted.

- **Snapshots and runtime windows:** selected and routed snapshots use versioned CBOR.
  Recovery validates persisted state before admission, but loads payloads into bounded
  runtime windows. A smaller router capacity limits queued plus taken payloads, not the
  number of retained snapshots. A destination blocked on a pre-provider DLR requirement
  can defer that item and continue claiming other eligible rows. Once unclaimed work is exhausted,
  deferred work is retried in bounded passes so a still-blocked item does not stall the pass.
  Deferred claims retain ownership without saving retry timing and are cleared at recovery.
- **Stable recovery state:** runtime mutations do not overwrite accepted envelopes or
  committed snapshots. A repeated assignment returns the recorded identity and payload;
  conflicting destination or source ownership is rejected. After staged source removal,
  the execution keeps the source IDs until final cleanup so it can be retried safely.
- **Drain before changing backends:** switching Selected or Routed to memory is rejected
  while their checkpoints remain, including snapshots or assignments retained for cleanup.

PostgreSQL commit durability depends on PostgreSQL's WAL/fsync/synchronous-commit configuration
and the storage/replication guarantees of the database deployment. Do not disable commit durability
and assume Sendium compensates for it. There is no application memory fallback.

## Operations, backup and rollback

Restrict database and backup access: accepted envelopes contain message bodies and addressing data.
Use encrypted transport/storage as required by your deployment. Avoid exposing JDBC credentials in
command output, logs or backup manifests.

Back up and restore the **whole `sendium` schema consistently**, including Flyway history, source,
execution, multipart and DLR tables. Validate restore using a compatible binary on an isolated
database before resuming ingress. Never copy a subset of ownership tables or reset Flyway history.
An unexpected legacy `sendium_dlr` namespace must be investigated, not silently ignored/dropped.
No legacy-data conversion is supplied.
V1 is a fresh-schema installation. When testing a different draft of V1, use a fresh disposable
database rather than repairing Flyway history or discarding a database that contains required work.

Use database roles scoped to this schema/database rather than a superuser. The effective Flyway
migration role needs the DDL permissions required by the shipped migrations and access to its
history table; the runtime role needs `CONNECT`, schema `USAGE`, table reads/writes and sequence
usage for source/execution/multipart/DLR processing. Outbound also takes a session advisory lock.
If separating migration and runtime credentials, provision both deliberately and verify the named
Flyway/datasource configuration before deployment; removing DDL privileges from the startup
migration role is not a supported way to skip migration. Backup access must read all relevant
tables, sequences and history consistently. Restore privileges apply to the isolated destination.
The qualification fixture uses administrative synthetic test credentials, not a proof of your
production role grants.

For a stopped-application logical backup/restore check:

1. Stop ingress and all application/DLR writers for the database; pausing only routing is insufficient.
   Keep PostgreSQL running for `pg_dump`. Preserve the original database.
2. Use a protected PostgreSQL service/password-file configuration, not passwords in command-line
   arguments. Take a whole-database custom-format dump, for example
   `PGSERVICE=sendium-backup pg_dump --format=custom --file=sendium.dump`.
3. Restore into a separate, empty database with compatible software, for example
   `PGSERVICE=sendium-restore pg_restore --exit-on-error --dbname=sendium-restored sendium.dump`.
   Restrict access to the dump because it includes accepted message content.
4. Validate Flyway history, recover using the original profile, check recorded assignments and
   outstanding DLR state, and verify terminal cleanup. Do not alter the original database during
   this check or reset migration history. Resume real ingress only after the restore is verified.

Before changing backend/profile or reverting to an older binary, stop ingress and drain all
outbound work and required handoffs; account for the independent DLR lifecycle too. Changing selectors
does not migrate data. If draining is impossible, stop processing and preserve the database, backups
and compatible software for resumption. Do not start a memory/file profile against an abandoned
PostgreSQL backlog and treat it as a migration. Older binaries require their own empty compatible database.

`sendium-sms-storage` readiness, bounded storage-operation timers and the retained-source gauge
are described in [Monitoring](08-monitoring-observability.md#postgresql-pending-storage).
Readiness does not prove an empty backlog or that every provider is available.
Selected operations reuse `sendium.sms.storage.operation` with `backend="postgresql"` and fixed
`selected_open`, `selected_select`, `selected_take`, `selected_release`, `selected_mark_routed`,
`selected_complete` and `selected_close` operation labels. Counts are activity, not backlog totals.
Routed operations use fixed `routed_open`, `routed_attach`, `routed_record`, `routed_take`,
`routed_release`, `routed_defer`, `routed_complete`, `routed_sources`, `routed_terminal`,
`routed_forget`, `routed_profile` and `routed_close` labels. Startup source validation is a traversal;
recurring destination refills are indexed and limited, not a whole-backlog payload load.

## Packaged restart and mixed-traffic qualification

The existing smoke runner accepts:

```text
SENDIUM_E2E_STORAGE_PROFILE=postgresql/memory/memory
SENDIUM_E2E_PENDING_RESTART=true
SENDIUM_E2E_DLR_BACKEND=postgresql
```

Use a dedicated test database and an explicitly selected fresh JVM/native image via `SENDIUM_E2E_IMAGE`.
The storage selector accepts all four [PostgreSQL profiles](#what-survives-a-restart).
The runner uses `SENDIUM_POSTGRESQL_*` settings, checks committed sources from a separate JDBC
connection, forcibly replaces the paused application container, then verifies HTTP, ordinary SMPP,
multipart duplicate ownership, provider payloads, DLR handoffs and terminal cleanup.
For host-side probes it maps `host.docker.internal` in the JDBC URL to `localhost`.
PostgreSQL selected/routed profiles also inspect committed stage identities. Routed profiles gate
new routing after replacement, proving that the recorded destination can dispatch without rerouting.
The runner waits for all five outbound tables to drain; independent final handset receipts are not
outbound cleanup.

After replacement, the runner requires the ordinary HTTP and SMPP sources to complete while
both accepted occurrences of the incomplete first multipart part remain retained. Only then does
it send the final ordinal and require the aggregate and duplicate ownership to drain. This proves
ordinary progress does not wait for multipart completion.

Core qualification separately records `EXPLAIN (ANALYZE, BUFFERS)` and hydrated-envelope counts at
10,000/100,000 sources, forced-process cuts, shared-pool failures and isolated backup/restore.
The scale datasets are indexed-retrieval samples, not PostgreSQL capacity defaults or a fixed-heap
promise. The 100,000-entry/512 MiB memory-DLR capacity proof belongs to that backend and is not a
mandatory PostgreSQL end-to-end drain gate. Shipped pending capacity still defaults to 10,000.
Fresh native restart scenarios remain a separate gate; a JVM result does not establish native
format compatibility. Never run the smoke runner against a production database.
