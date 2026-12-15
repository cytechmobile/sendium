# Filesystem outbound records — CBOR schemas

> Historical reference for the superseded Pending/Selected/Routed spool.
> See [Standalone Outbound Storage](14-outbound-storage.md) for the current pipeline.

[Outbound storage lifecycle](14-outbound-storage.md) · [Documentation map](DocumentationMap.md)

This documents the explicit accepted-source and selected/routed stage representations.
These are explicit field mappings, not Java object serialization. The standalone runtime supports
the memory default and four opt-in file profiles;
see [storage configuration](09-configuration-reference.md#outbound-message-storage-profile).

## API and ownership

`PendingSourceRecord` contains the existing typed `OutboundWork.SourceId`, an
accepted disposition (`READY` or `HELD`), `PendingMessageData`, and optional
`MultipartMembership`. The disposition is the original admission disposition,
not a checkpoint of subsequent router/routed ownership.
`PendingMessageData.capture(StandardMessage)` captures the accepted values using
an explicit mapping; `restore()` returns a new mutable runtime message each time.
Maps, lists and byte arrays are detached from both input and restored messages.
The source ID must equal the gateway UUID in `serial` (canonical UUID syntax,
case-insensitive). Custom `StandardMessage` subclasses are not supported by this
mapper. No existing memory snapshot or ingress behavior is changed by the codec.

`PendingRecordCodec.encode(record)` returns CBOR bytes.
`PendingRecordCodec.decode(bytes)` validates one complete envelope and returns a
record. The codec has no storage, acknowledgement, routing, or lifecycle side
effects. Later admission integration must fail before client success if a selected
durable representation cannot preserve the accepted data. The codec itself does not enable a profile;
the implemented [file pending backend](16-filesystem-pending-storage.md) owns publication and recovery.
Its spool marker (`sendium-pending-spool:3` followed by a newline) and disposable source-only recipe schema (version 2) are
separate from the accepted-record schema version 1 documented here. File admission supports priorities
3, 2 and 1, storing the record under `accepted/<priority>/<UUID-prefix>/<sourceId>.cbor`.

The spool marker versions the shared physical layout; each envelope has its own schema version.
Selected/routed schema version 1 does not mean an older spool format is compatible. Older formats
are rejected without automatic conversion or deletion. See the
[physical layout and recovery guide](16-filesystem-pending-storage.md#physical-layout).

## Version 1 envelope

The top-level value is a CBOR map with text keys, emitted in this order:

| Field | Type | Required meaning |
|---|---|---|
| `schemaVersion` | Positive signed 32-bit integer | `1` |
| `sourceId` | UUID text | Existing gateway/source UUID |
| `disposition` | Text enum | `READY` or `HELD` |
| `message` | Map | Explicit message fields below |
| `multipart` | Null or map | Recorded multipart membership below; null for ordinary sources |

All documented fields are present, including fields whose value is null.
Missing fields are corruption, not an instruction to use Java constructor
defaults. Null is permitted for message text/reference/container fields as listed
below; it is not interchangeable with empty text, an empty collection, zero or
false. Primitive fields cannot be null. Numeric range/type checks do not coerce
strings, booleans or fractional numbers into integer fields. `dcs` uses the signed
Java byte representation (-128 through 127), preserving all eight bits.

Version 1 is the explicit accepted-source schema implemented by #343. The earlier
complete-source development commit was not a released durable format. The
`multipart` key is required (null for ordinary sources). Intermediate development
records without this key or the required membership `originalSourceId` are rejected, rather than silently interpreted as a complete
durable schema. Saved membership does not itself implement process-restart recovery;
shared reconstruction is described below, and the [physical backend](16-filesystem-pending-storage.md)
uses these saved facts to rebuild multipart indexes and source-only readiness after restart.

## Durable stage envelopes

Each stage record is immutable once published. Its `message` uses the same explicit field vocabulary
[documented below](#explicit-message-field-inventory), but captures that stage's values rather than
rewriting accepted-source values. The execution projection restored from it is mutable and detached.
This applies to ordinary SMS as well as multipart work.

### Selected execution — schema version 1

Path: `selected/<UUID-prefix>/<SelectionId>.cbor`.

| Field | Type / meaning |
|---|---|
| `schemaVersion` | Integer `1` |
| `selectionId` | Canonical lowercase UUID text; stable selected-work identity |
| `sources` | Nonempty array of distinct canonical source UUIDs; includes owned multipart duplicates |
| `message` | Explicit selected execution snapshot; may be the assembled multipart result |

Exactly these four keys are required. The representative `message.serial` must belong to `sources`.
When `reassembledParts` is present, it contains distinct owned original source IDs and begins with
the representative serial; duplicate handles remain in `sources`, not independent assembled parts.
Priority must be 1, 2 or 3. Recovery also validates retained accepted ownership.

### Routed assignment — schema version 1

Path: `routed/<UUID-prefix>/<WorkId>.cbor`.

| Field | Type / meaning |
|---|---|
| `schemaVersion` | Integer `1` |
| `workId` | Canonical lowercase UUID text; stable routed-work identity |
| `selectionId` | Canonical lowercase UUID text; owning selection |
| `sources` | Nonempty array of distinct canonical source UUIDs |
| `destination` | Nonblank text; the single recorded worker destination |
| `message` | Explicit routing-time execution snapshot |

Exactly these six keys are required. One retained selection has one work identity and destination.
Recovery checks source/selection ownership and any overlapping selected source set. Destination strings
are stored as data; disposable destination directory names use SHA-256, never raw worker names.
Retrying an assignment cannot overwrite its recorded payload or destination.

### Routed terminal fact — schema version 1

Path: `routed-terminal/<UUID-prefix>/<WorkId>.cbor`.

The four required keys are `schemaVersion` (integer `1`), `workId`, `selectionId`, and `sources`, with
the same identity types as the routed envelope. There is **no message payload**. The identity and source
set must match the retained routed assignment; an orphan or mismatched fact fails recovery.

This fact means terminal processing and required tracking/DLR handoffs finished. It suppresses sending
while cleanup is resumed. It does not mean handset delivery occurred, nor does it persist individual
provider-part outcomes. Assignment and terminal files remain until final routed forget is authorized.

### Cleanup intent — schema version 1

Path: `terminal/<intentId>.cbor`. This is distinct from a routed terminal fact.

| Field | Type / meaning |
|---|---|
| `schemaVersion` | Integer `1` |
| `intentId` | Canonical lowercase UUID text; must match the filename |
| `sources` | Nonempty array of distinct canonical source UUIDs authorizing source cleanup |
| `closedGroups` | Array of distinct canonical multipart group UUIDs |
| `selections` | Array of distinct canonical selection UUIDs authorizing selected-record deletion |
| `routedWork` | Array of distinct canonical work UUIDs authorizing routed assignment/terminal deletion |

The encoder emits all six keys. The decoder permits absent `selections` and `routedWork` as empty sets;
that envelope allowance does not make old spool layouts supported. An intent stays present until its
authorized deletion is finished, so restart can replay interrupted source/stage cleanup. Missing
accepted files alone are not authorization to discard arbitrary downstream records.

### Validation and disposable state

Stage codecs reject duplicate keys, malformed or trailing CBOR, unsupported versions, invalid source
sets and noncanonical stage/source IDs. Physical recovery additionally validates file identity, placement,
ownership and matching terminal facts before allowing scheduling. Diagnostics do not include payloads.

`derived/` references are rebuildable, not an additional message store. Its version-2 publication recipe
contains `schemaVersion`, `publicationId`, `sources`, ordered `originals`, `priority`, and `assembled`,
without a message body. Closed-group markers retain multipart closure, not message payloads.

## Multipart admission and membership

`PendingMessageStore.admitPart(source, message, timeout)` atomically retains the
held source and assigns its group before returning `MultipartMembership`.
`OutboundCoordinator.acceptPart` exposes that confirmed result to SMPP ingress;
`findMultipart(source)` retrieves the immutable membership through the pending port.
Plain `admitHeld` remains available for held sources without a multipart assignment.

Each **new source ID** is accepted and retained. Join the open, unexpired matching
group or create a fresh group UUID. The first accepted source for an ordinal wins;
later sources reference it through `originalSourceId` and report `duplicate() == true`.
Their payloads never replace the original or route independently. The saved `groupOrder` is carried in every member record,
so a later recovery does not have to guess the order of groups with equal deadlines.
Internal retries using the same retained source ID return
its original membership and never overwrite its accepted payload. A source admitted
without multipart membership cannot be converted into one by retrying `admitPart`.

The matching key has account ID, system ID, sender, recipient, reference width/value,
declared total and normalized UDH. The parser checks the entire hex-encoded header:
UDHL must match its byte count; each information element must fit; exactly one
valid 8-bit or 16-bit concatenation element must exist; total is 1–255 and ordinal
is 1–total. Concatenation may appear before or after other IEs. Normalization uses
uppercase hex and replaces only the concatenation ordinal byte with zero. All
other bytes, including IE order and port information, are preserved; reordered IEs
are not asserted equivalent by this representation.

The first accepted part fixes an absolute deadline using the backend's clock and
the configured timeout. Later parts do not extend it, even if the configured timeout
changes. Expiry is inclusive: at the deadline, the group cannot receive new parts.
Complete groups, groups published for processing, and groups whose sources begin
completion also stop accepting new members. This does not remove retained sources
or their saved membership; source removal still requires terminal processing and
the required DLR handoff.

Example: A=part1, B=part1, C=part2, D=part3 produce one group with four accepted handles.
Assembly uses A+C+D; B's membership references A. Terminal completion includes A/B/C/D.
If incomplete at expiry, A publishes with B's handle and the other received original
ordinals publish independently. Publication includes duplicate handles atomically, even
before their ingress notifications are processed. Existing non-coordinated legacy
entrypoints retain their first-ordinal-wins behavior.

| Membership field | Stored type / meaning |
|---|---|
| `sourceId` | Canonical UUID text; original part UUID, must match envelope/source serial |
| `originalSourceId` | Canonical UUID text; first accepted source for this ordinal; equals `sourceId` for an original, differs for a duplicate |
| `groupId` | Canonical UUID text; stable assigned group instance |
| `ordinal` | Integer in 1–`key.total` |
| `deadline` | ISO-8601 UTC `Instant` text, preserving nanoseconds |
| `groupOrder` | Non-negative int64; stable group creation order within the backend's retained history |
| `key` | Explicit identity map below |

The key map contains required nullable text fields `accountId`, `systemId`, `sender`
and `recipient`; integer `referenceBits` (8 or 16), `reference` (0–255 or 0–65535
respectively), `total` (1–255); and required non-null text `normalizedUdh`.
Null remains distinct from empty text for matching identity. Non-null membership
requires `HELD` original disposition. Its key and ordinal must match the accepted
payload's parsed UDH and addresses; mismatches are corruption, not a request to
reassign the source on decode. Decode never calculates a new group UUID or deadline.

## Reconstructing runtime assembly

`PendingMultipartRecovery` reads a quiescent pending store through bounded
`sourcesAfter` pages. It indexes only source handles and multipart metadata,
validating the complete scan before publishing work or declaring recovery ready.
Group members must agree on their key, group UUID, creation order and deadline.
Each ordinal has one original source; duplicates must reference that retained original
in the same group and ordinal. Missing or conflicting originals fail reconstruction.

- A complete retained group is assembled in ordinal order using detached accepted
  payloads, retaining the original source IDs for completion and DLR handling.
- An incomplete expired group releases its original parts independently, each owning its duplicate handles.
- An incomplete unexpired group schedules its original deadline. Reconstructing
  at 12:00:50 with deadline 12:01:00 leaves ten seconds, regardless of downtime.
- `multipartSources(groupId)` returns only that group's retained handles, including
  duplicates, bounded by pending source capacity. It includes accepted parts whose ingress
  notifications have not been processed. Payloads are fetched only on assembly or
  expiry; there is no second cache containing the entire backlog's message bodies.
- A new part notification carries a source handle. Current membership and payload
  remain authoritative in pending storage, including after reconstruction.

For pending-only recovery, accepted-source CBOR, membership and deadlines are the reconstruction
inputs; disposable publication recipes are rebuilt. With file selected/routed storage, committed
stage records instead reserve their sources before multipart publication. Selected snapshots preserve
the committed execution result, and routed snapshots preserve the chosen destination.
No profile persists later take/release mutations or retry timing/counters.
Publication retries in a running process use the existing first-binding/idempotence
contract of `makeHeldReady`. Transient timer-publication failures retry after one
second without accepting new sources or making provider attempts. Corrupt recovery
input fails explicitly, leaving accepted ownership intact.

`SmppServerWorker.reconstructPendingParts(pending, pageSize)` is the startup
entrypoint after selecting its coordinator and opening the owning pending store,
before starting ingress/dispatch or accepting submissions. It uses the existing
coordinator publication boundary. Failed reconstruction prevents worker startup
and success acknowledgements; it does not fall back to legacy processing. Existing
non-record-driven entrypoints remain supported. Reassembly timeout reconfiguration
affects new admissions, not saved group deadlines or the active recovery component.

The application owns the scheduler and pending store; closing the recovery component
cancels its own timers only. The handler owns and stops its scheduler as before.
Durable backend opening, accepted-record indexing, downstream stage reconciliation and
profile validation belong to the backend/application assembly. File pending uses indexed multipart
recovery and disk-backed downstream ownership lookups; it does not create a whole-backlog payload map.
Unsupported profile combinations are rejected. The memory backend still
loses unfinished records when closed or restarted.

Recovery tests use copied codec-backed source records and a controlled clock/timer.
They verify reconstruction, not physical file publication or forced-process restart
durability. Full group payloads may be loaded while assembling one message (at most
255 parts); metadata indices can grow with the count of incomplete groups. Bounded
recovery access is not a claim of constant memory for those indices.

## Explicit message field inventory

Every public **instance** field of `StandardMessage` is preserved at capture time.
None is implicitly omitted, derived from a new wall-clock time, or obtained by
reflective message serialization. Fields that later change during routing or
provider processing retain their **accepted** value here: this is not a checkpoint
of later runtime execution. Constants, `fieldMap`, the logger, methods and Java
class identity are not message data and are not encoded.

The parameterized `PendingRecordMappingTest#roundTripsEveryPreservedField` discovers
public instance fields for test coverage only. A new field without an explicit
capture/restore mapping fails the test instead of silently inheriting serialization.

| Runtime field | Schema field | Stored type / reason |
|---|---|---|
| `from` | `from` | Nullable text; sender |
| `to` | `to` | Nullable text; recipient |
| `timestamp` | `timestamp` | Nullable text; original timestamp representation |
| `type` | `type` | Int32; message type |
| `body` | `body` | Nullable text; accepted body |
| `serial` | `serial` | UUID text; gateway identity |
| `message_center` | `messageCenter` | Nullable text; message center/input |
| `owner_id` | `ownerId` | Nullable text; account identity |
| `systemId` | `systemId` | Nullable text; system identity |
| `priority` | `priority` | Int32; selection/routing input |
| `acked` | `acked` | Boolean; accepted acknowledgement-related value |
| `msgId` | `msgId` | Int32; accepted message field |
| `expr` | `expr` | Int64; existing eligibility/order input |
| `rtxCnt` | `rtxCnt` | Int32; initial accepted value, not a durable retry checkpoint |
| `binbody` | `binbody` | Nullable text; unchanged existing binary-body representation |
| `binheader` | `binheader` | Nullable text; unchanged UDH representation |
| `flash` | `flash` | Boolean; message formatting |
| `mclass` | `mclass` | Int32; message class |
| `ttl` | `ttl` | Int32; validity input |
| `ddt` | `ddt` | Int32; deferred-delivery input |
| `dcs` | `dcs` | Signed int8; data coding |
| `onetwork` | `onetwork` | Int32; original network/routing input |
| `cnetwork` | `cnetwork` | Int32; current network at acceptance |
| `ingateway` | `ingateway` | Nullable text; ingress identity |
| `outgateway` | `outgateway` | Nullable text; accepted routing/worker input |
| `state` | `state` | Int32; accepted state, not a provider-outcome checkpoint |
| `cost` | `cost` | Int64; accepted processing input |
| `ctstamp` | `ctstamp` | Int64; accepted creation timestamp |
| `sutstamp` | `sutstamp` | Int64; accepted submit timestamp |
| `errcode` | `errcode` | Nullable text; accepted error-related value |
| `extrid` | `extrid` | Nullable text; external identity |
| `nextTarget` | `nextTarget` | Nullable text; routing input |
| `field1` | `field1` | Tagged extension; includes normal HTTP protocol ID input |
| `field2` | `field2` | Tagged extension; includes normal HTTP alternate DCS input |
| `field3` | `field3` | Tagged extension; includes normal HTTP reply-path input |
| `field4` | `field4` | Tagged extension; includes normal HTTP billing-info input |
| `field5` | `field5` | Tagged extension; accepted input only |
| `field6` | `field6` | Tagged extension; accepted input only |
| `field7` | `field7` | Tagged extension; accepted input only |
| `field8` | `field8` | Tagged extension; accepted input only |
| `field9` | `field9` | Tagged extension; accepted input only |
| `field10` | `field10` | Tagged extension; no later filter-phase marker synthesized |
| `paid` | `paid` | Boolean; accepted processing input |
| `metadata` | `metadata` | Nullable text; opaque metadata, not parsed/reformatted |
| `smsCnt` | `smsCnt` | Int32; initial accepted count |
| `smsSubmitCnt` | `smsSubmitCnt` | Int32; initial accepted count |
| `attrs` | `attrs` | Null or tagged string-keyed map; DLR/request and processing inputs |
| `reassembledParts` | `reassembledParts` | Null or array of nullable text; original source identities if present |
| `dlrReturnMetadata` | `dlrReturnMetadata` | Null or explicit DLR map below, despite runtime `@JsonIgnore` |
| `tlvs` | `tlvs` | Null or sorted text-keyed map of nullable text; SMPP TLVs |
| `dispatchType` | `dispatchType` | Int32; dispatch input |
| `hlrRoute` | `hlrRoute` | Nullable text; routing input |
| `marginPercentage` | `marginPercentage` | Finite float64; accepted processing input |
| `marginStatus` | `marginStatus` | Null or named known enum (`NOT_CALCULATED`, `KNOWN`, `UNKNOWN`) |

Preserving an initial count, state or routing field does not authorize persisting
later retries/outcomes or routing-time filter mutations as source state. Recovering
only the pending stage reruns selection/routing, as defined by the epic.

### DLR return map

`channel` is required non-null enum text (`HTTP` or `SMPP`). `accountId`, `systemId`,
`sourceAddress`, `destinationAddress` and `forwardDlrUrl` are required keys with
nullable text values. `dlrMask` is a required integer from `0` through `3`, preserving
the requested Kannel terminal HTTP receipt events across recovery. `httpCallbackFormat` is required
non-null enum text (`KANNEL_GET` or `JSON_POST`) so native callbacks retain their JSON POST format
instead of reverting to Kannel GET after recovery. Native callbacks do not use Kannel mask filtering.
These fields preserve
the corresponding `DlrReturnMetadata` record components verbatim. Request flags in the message's normal protocol fields/attrs
are preserved by the message mapping; no DLR backend is serialized here.

## Extension vocabulary

An extension is either CBOR null, or a map containing `type` and `value`:

| `type` | `value` | Restored Java value |
|---|---|---|
| `string` | Non-null text | `String` |
| `boolean` | Boolean | `Boolean` |
| `int8` | Integer in signed 8-bit range | `Byte` |
| `int16` | Integer in signed 16-bit range | `Short` |
| `int32` | Integer in signed 32-bit range | `Integer` |
| `int64` | Integer in signed 64-bit range | `Long` |
| `float32` | Finite number exactly representable as float32 | `Float` |
| `float64` | Finite number | `Double` |
| `bytes` | Native CBOR byte string, not base64 text | Detached `byte[]` |
| `list` | Array of extensions | Detached `ArrayList` |
| `map` | Text-keyed map of extensions | Detached map |

Map keys are emitted in Java `String` natural order (at every nesting level).
Array order is retained. Scalar tags distinguish, for example, integer `1` from
long `1L` even if CBOR's preferred integer representation uses the same width.
This is deterministic encoding by this schema/codec, not a claim of implementing
every RFC canonical-CBOR option or preserving original collection classes.

Example in diagnostic JSON notation (actual bytes are CBOR):

```json
{"type":"map","value":{"attemptLimit":{"type":"int32","value":3},"campaign":{"type":"string","value":"summer"}}}
```

Unsupported values include arbitrary application objects/enums, characters,
non-string map keys, other array types, NaN/infinities, cyclic containers and
nesting beyond 64 container levels (root is level 0; levels 0–64 are supported).
Shared acyclic containers may occur in several places and are copied as values.
The codec rejects unsupported data explicitly; it never substitutes `toString()`
or skips an unsupported entry. Custom before-insert filter object support is
deferred. Existing in-memory snapshot rules remain unchanged.

## Validation, compatibility and failures

- Positive unknown schema versions produce `PendingRecordException` with
  `kind() == UNSUPPORTED_VERSION` and the existing storage reason `UNSUPPORTED`.
- Malformed/truncated CBOR, missing required fields, invalid primitive types or
  ranges, unknown enum/type tags, mismatched gateway/source UUIDs, duplicate map
  keys, invalid extension values and trailing CBOR values produce
  `kind() == CORRUPT_RECORD` with storage reason `UNAVAILABLE`. A corrupt source
  cannot be treated as absent. These codec-specific details preserve the existing
  protocol-facing storage reason vocabulary.
- Encode/capture of unsupported application values produces storage reason
  `UNSUPPORTED`. All codec errors identify pending stage and codec context, with
  fixed diagnostics and no parser-cause chain containing payload values.
- Unknown optional keys within version 1 are ignored. They cannot change the
  meaning of required fields; semantic changes require a new version. Unknown
  fields are not promised to survive decode/re-encode.
- No Java class names are interpreted, no Jackson default typing is enabled,
  and the runtime `StandardMessage` JSON contract is untouched.
- The parser limits total CBOR nesting to 256, sufficient for this tagged
  extension vocabulary's 64-level limit and envelope overhead.
- There is no earlier durable pending schema to migrate in this delivery.
  Backward migration/version adapters are not implemented speculatively.

The codec detects structural and semantic corruption. It is not a checksum or
an authenticated format: arbitrary bit changes that still form valid supported
values cannot all be detected by the codec. File publication/integrity policy is
owned by the physical backend implementation.
