# Standalone Outbound Storage

HTTP and SMPP submissions, provider delivery receipts (DLRs), and mobile-originated messages (MOs)
enter one Accepted queue. Sendium acknowledges ingress after enqueue succeeds. The dispatcher
polls Accepted, evaluates the routing rules, and enqueues each item for its selected worker.
Configure the [Accepted work routes](05-routing-engine.md) before the catch-all SMS rule.

## Choose backends

Accepted, each worker queue, and the provider correlation map independently support `memory`
(default), `postgresql`, and `file`.

| Component | Setting |
|---|---|
| Accepted | `sendium.message.accepted.backend` |
| Worker queue | `outSms.instance.<name>.queue.backend` in `smsg.properties` |
| Provider correlation | `sendium.message.provider-correlation.backend` |

`outSms.default.queue.backend` can set a default for worker queues. Enable a worker after its
backend is configured. A persistent queue keeps its backlog when that worker is disabled.
Drain or preserve the previous backlog before switching a worker's backend during a stop and re-enable.

### PostgreSQL

Enable the named outbound datasource with `sendium.message.postgresql.enabled=true` and set
`SENDIUM_OUTBOUND_POSTGRESQL_JDBC_URL`, `SENDIUM_OUTBOUND_POSTGRESQL_USERNAME`, and
`SENDIUM_OUTBOUND_POSTGRESQL_PASSWORD`. Flyway initializes `sendium_outbound`; each PostgreSQL
worker opens or creates its own `<name>_queue` table on enable. Use lowercase letters, digits,
and underscores in the name, starting with a letter or underscore (up to 57 characters).
The name `accepted` is reserved for PostgreSQL.

Standalone PostgreSQL worker queues batch timed enqueues by default. Override the settings per
worker in `smsg.properties`, for example:

```properties
outSms.instance.provider.queue.backend=postgresql
outSms.instance.provider.queue.enqueue-batch.size=50
outSms.instance.provider.queue.enqueue-batch.max-wait-ms=100
```

The size defaults to `50` (allowed range `1`–`500`) and the positive wait defaults to `100`
milliseconds. Set the size to `1` to write one item per transaction without waiting to collect
more items. The worker still takes ownership through the buffer. Changes to both settings apply
when the worker starts its next batch, without restarting it. If a reload contains an invalid
setting, the worker logs a warning and keeps the last valid settings.

The worker queue starts a write when the batch fills or the oldest item reaches the wait limit.
A timed enqueue succeeds when the worker queue takes ownership of the item in its bounded
in-memory buffer. The queue flushes pending items, including requeued work, on normal close and
reports later write failures in `flushQueueBatch` logs. PostgreSQL Accepted enqueues still wait
for a database commit. A crash before a worker-queue commit can lose items already removed from
Accepted.

Standalone workers default to one thread and one item per dequeue. For a PostgreSQL-backed
receipt correlator (`dlrcorrelator`), the CI benchmark uses the following tuning. Use it as a
starting point when receipt processing falls behind:

```properties
outSms.instance.correlate.queue.dequeue-batch.size=20
outSms.instance.correlate.threadCount=2
```

The allowed dequeue batch size is `1`–`100`. A change applies the next time the worker thread fetches a batch.
If the value is not a whole number or is out of range when the worker starts, the worker uses its
default of `1` and logs an `invalidDequeueBatchSize` warning. An invalid value on reload is logged the
same way, and the worker keeps its current size.
Each worker thread holds its fetched items in memory until it processes them. On normal shutdown,
the worker enqueues any unprocessed items back to its queue, after items already queued there.
A crash can lose fetched items that were not yet processed.

Each receipt costs a write to Accepted and a mapping delete. With PostgreSQL storage in a local
test at 300 offered messages per second, one thread forwarded about 64 receipts per second and
two forwarded about 116. The extra database work lowered provider throughput from about 138 to
119 messages per second in that run. Each thread holds its own batch: two threads with a batch
size of 20 can have up to 40 dequeued receipts waiting or in progress at once.

### File

Set `sendium.message.file.path` to a writable local directory. Sendium creates `accepted.db`,
`worker_<name>.db`, and `provider-correlation.db` as needed. File-backed worker names use the
same character and length rules as PostgreSQL. Retain the directory across restarts. A deployment
using only memory and file backends needs no PostgreSQL connection.

## Processing and recovery

The Accepted dispatcher and worker dequeue logic use the storage-neutral `OutboundQueue`
contract. It does not expose a Java `BlockingQueue`; embedded queue providers still use the
existing `Queue` API. The SQLite and PostgreSQL queue classes delegate database operations to a
JDBC implementation and still support callers using the existing `Queue` API. A successful timed
enqueue transfers ownership to the queue. Whether the item is already durable depends on the
backend and whether it buffers writes.

- Each accepted SMPP part has its own gateway message ID and keeps its wire headers.
- `sendium.message.accepted.capacity` bounds the memory Accepted queue (default `10000`).
  `sendium.message.accepted.poll-batch-size` limits the items removed and routed in one cycle (default `500`).
  The next cycle starts immediately after progress; if no work progresses, the router waits 100 ms.
- Polling removes queued work. Persistent queues keep work that has not been polled. A crash
  after a destructive poll can lose in-flight work, including any unprocessed items in a batch.
- Standalone handoffs use timed enqueue with a five-second default. A routing miss is enqueued
  back in Accepted. If a selected worker queue rejects or fails the enqueue, Sendium logs and
  counts the failed handoff and continues routing without re-enqueueing that item.
- The SMPP destination records the provider mapping after acceptance. Correlation is keyed by
  provider namespace and provider message ID. In persistent stores, `sent_at` records provider
  acknowledgement time and `payload` contains DLR return metadata. Mappings expire after seven
  days; a matched terminal DLR consumes its mapping. See the [standalone forwarding rules](13-dlr-persistence.md#standalone-accepted-flow)
  for client delivery and retries.
- With a PostgreSQL correlation map, a dedicated writer commits up to 50 queued mappings per
  transaction off the SMPP I/O thread, without waiting to fill the batch. The in-memory queue has
  no capacity limit or send-side backpressure. When PostgreSQL is unavailable, the writer keeps
  retrying the current writes with backoff, so memory use can grow as new acknowledgements arrive.
  If a row is rejected, the writer tries the rolled-back batch individually and reports any invalid
  mapping. The receipt correlator waits for a pending write for its provider message ID before
  looking it up. Shutdown gives the writer up to five seconds to drain and logs if mappings
  remain. The accepted SMS is never resent to recover a mapping. A crash or incomplete shutdown
  can lose mappings whose writes have not committed.
- Run one active Sendium instance per queue set and correlation map. For a stopped file instance,
  back up the entire storage directory. Queue rows and correlation mappings may also live in
  different backends; there is no cross-store snapshot or transaction.

The cutover uses fresh storage. Sendium does not import the superseded Pending/Selected/Routed
spool or old standalone DLR data. Preserve any older stores and their compatible binary separately.
If you ran an earlier PR build with `accepted_at` and `return_metadata` columns, use a fresh
outbound PostgreSQL schema or a fresh SQLite `provider-correlation.db`. SQLite queue files do not
need to be recreated for this column rename.

The staged Java API (`OutboundCoordinator`, `PendingMessageStore`, `SelectedRouterStore`,
and `RoutedWorkStore`) was removed with those backends. The existing embedded `QueueProvider`
and router queue integration still supports shared SMPP multipart assembly.
