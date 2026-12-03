# PostgreSQL Outbound Storage

## Supported profile and configuration

Standalone Sendium supports:

| Pending / selected / routed | Restart behavior |
|---|---|
| `postgresql/memory/memory` | Recover accepted sources; repeat selection and routing. |
| `postgresql/postgresql/memory` | Restore committed selection IDs, source membership and payloads; repeat routing. |
| `postgresql/memory/postgresql` | Restore recorded work IDs, destination and routed payloads; reselect only work not yet routed. |
| `postgresql/postgresql/postgresql` | Restore selected snapshots and recorded routed assignments; routed work is never rescheduled for routing. |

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

## Acceptance and recovery

HTTP 202 / SMPP success follows a committed immutable accepted source. Every separately accepted
multipart occurrence consumes capacity, including duplicate ordinals. Capacity defaults to 10,000
sources; moving a source downstream does not free a slot. Database failure maps to HTTP 503 /
SMPP `STATUS_SYSERR`; capacity maps to HTTP 503 / SMPP `STATUS_THROTTLED`.

`message_source` holds full accepted envelopes using the existing versioned CBOR format.
`message_execution` and `message_execution_source` retain source-derived ready work and complete
source ownership. A preallocated execution UUID becomes its `SelectionId`; that alone is not a
durable selected snapshot. Runtime claims are reset only by a new exclusive owner.
`multipart_group` / `multipart_member` retain matching identity, original/duplicate membership,
closure and exact seconds/nanoseconds deadlines. Publication closes a group and binds every
retained contributing source atomically. Complete groups assemble originals in ordinal order;
expired incomplete groups publish each available original with its duplicates.

Startup validates accepted envelopes, relational membership and execution ownership before
admission/readiness opens. Indexed due-group polling and bounded ready selection do not hydrate
waiting multipart payloads for ordinary messages. Payload assembly occurs when selected.
Unknown/corrupt data fails recovery rather than being skipped or deleted.

With memory selected storage and no recorded durable assignment, selection and routing repeat after process replacement. With PostgreSQL
selected storage, the execution row transitions from `ACCEPTED` to `SELECTED` with a versioned, full-message
CBOR snapshot in the same transaction. A bounded batch commits completely or not at all; runtime
publication happens after commit. Complete ownership stays in `message_execution_source`, not inferred
from payloads or duplicated in the snapshot.

Recovery validates all selected snapshots and ownership before admission, then restores only the
configured routing window. A smaller router capacity limits queued plus taken runtime payloads,
not the number of committed selections retained in PostgreSQL. Recovered selections keep their IDs
and committed snapshots without preparing/assembling them again. A runtime release can carry mutations
within the current process without overwriting that restart snapshot. Taking or marking selected work
routed does not delete its source ownership. With memory routed storage, routing repeats from the
committed selection after restart. Changing selected storage to memory while selected checkpoints
remain is rejected, including snapshots retained under routed work for later cleanup; drain first.

With PostgreSQL routed storage, recording transitions the execution to `DESTINATION_ASSIGNED` and atomically
stores one `WorkId`, destination and versioned full-message snapshot. It does not persist a memory
selection snapshot. Repeating a retained assignment returns the original identity and payload;
conflicting destination or source ownership is rejected. Restart sends the recorded payload to its
recorded destination without running routing rules again, even if rules or filters have changed.
Runtime release mutations stay local; restart and deferral restore the recorded payload.

Workers hydrate only the requested destination's bounded window, using
`sendium.message.selection-batch-size` as the per-destination prefetch bound (queued plus taken).
A blocked pre-provider DLR take can relinquish its slot while an indexed sequence cursor advances
past it, allowing eligible work beyond the first window to progress. Deferral does not complete work,
release accepted-source ownership or persist retry scheduling.

After terminal provider processing and required handoffs, completion records `OUTBOUND_COMPLETE` authorization.
Pending cleanup then atomically deletes all owned sources/multipart membership and transitions to
`SOURCES_REMOVED`, retaining only the cleanup source IDs alongside the snapshots until selected cleanup and
final forgetting succeed. Repeated terminal completion returns those same IDs. Startup pages terminal
and cleaned receipts and finishes cleanup without returning them to provider workers.
Changing routed storage to memory while any assignment or cleanup receipt remains is rejected.
Pending completion without routed storage deletes its execution and sources together.

The `message_execution.status` values describe internal outbound work, not handset delivery:

| Status | Meaning |
|---|---|
| `ACCEPTED` | Accepted sources have an execution identity, but no committed selected snapshot or destination assignment. Held multipart sources may exist before an execution is published. |
| `SELECTED` | The prepared message snapshot is committed; routing still needs to choose a destination. |
| `DESTINATION_ASSIGNED` | The destination and dispatch payload are committed. This does not establish that a provider request was sent or accepted. |
| `OUTBOUND_COMPLETE` | Outbound processing reached its final outcome and required handoffs succeeded; sources may be removed. This can follow success or final failure and is not a handset DLR state. |
| `SOURCES_REMOVED` | Accepted sources are deleted; the retained execution records cleanup ownership until final forgetting. It is not waiting for a DLR. |

With `postgresql/postgresql/postgresql`, outbound completion, source removal, selected cleanup
and execution deletion share one transaction: `OUTBOUND_COMPLETE` and `SOURCES_REMOVED` are not
separately committed checkpoints on that path. Other profiles can commit cleanup in stages.
These names do not change the `TEXT` representation, partial-index design or transaction boundaries.
This PR's V1 migration is a fresh-schema installation, not an upgrade from earlier PR revisions.
Use a fresh disposable database when testing the revised V1; do not repair Flyway history to
reuse a database initialized with an older draft, or discard a database containing required work.

Accepted envelopes are not overwritten by filter/provider mutations. A crash after provider acceptance but before required handoff/cleanup can
cause resending on restart: **this is not exactly-once provider delivery**. Provider attempt outcomes,
retry counts and retry timing are not durable checkpoints. In a live process, failed required handoffs
retain sources and retry the handoff, not an already accepted provider request. Completion frees
sources only after terminal processing and required handoffs; later handset DLR delivery is separate.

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
The storage selector accepts each of the four PostgreSQL profiles in the table above.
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
