# Architecture Overview

Sendium is a Quarkus-based SMS gateway that accepts outbound messages from HTTP or downstream SMPP clients, normalizes them into internal messages, routes them through configurable routing tables, and delivers them through SMPP client workers to upstream SMSCs or carriers.

## One HTTP Client, One SMPP Provider

![An HTTP client sends a message to Sendium. credentials.yml authenticates the caller, routingTable.conf selects the provider-a worker, and smsg.properties supplies the outbound SMPP endpoint and bind credentials.](diagrams/sendium-configuration-flow.svg)

The HTTP client authenticates **to Sendium** with its API key. Sendium authenticates **to the SMPP provider** with the system ID and password issued by that provider. The three files below configure one standard-text route end to end.

**1. [`conf/credentials.yml`](03-auth-security.md) — authenticate the HTTP client**

```yaml
credentials:
  - type: HTTP
    accountId: "example-client"
    apiKey: "<long-random-api-key>"
```

Send this key as `Authorization: Bearer <apiKey>` when calling the [native `POST /api/v1/messages` endpoint](06-http-api.md#native-json-api).

**2. [`conf/routingTable.conf`](05-routing-engine.md) — select the outbound worker**

```ini
[default]
provider-a:type:==:0
```

The rule matches standard text SMS (`type` 0) and selects `provider-a`, the worker name defined below. It does not match Unicode or binary SMS.

**3. [`conf/smsg.properties`](04-smpp-configuration.md#smpp-client-configuration) — configure the provider bind**

```properties
outSms.instance.provider-a.enable = true
outSms.instance.provider-a.type = smppclient
outSms.instance.provider-a.host = <provider-host>
outSms.instance.provider-a.port = <provider-port>
outSms.instance.provider-a.username = <provider-system-id>
outSms.instance.provider-a.password = <provider-bind-password>
outSms.instance.provider-a.connections.transceivers = 1
```

Use the provider’s actual endpoint and bind settings, including `outSms.instance.provider-a.ssl = true` when the endpoint requires TLS. After starting Sendium, follow [Send Your First SMS](../README.md#send-your-first-sms), using the API key defined above and a sender and recipient accepted by your provider.

## Application Modules

The runtime is split into two Maven modules:

| Module | Purpose |
| :--- | :--- |
| `sendium-app` | Runnable Quarkus application, Docker image entry point, application properties, and packaging. |
| `sendium-core` | Gateway implementation: HTTP API, SMPP server/client workers, routing, queues, DLR tracking, configuration support, and webhook forwarding. |

## Standalone Accepted Pipeline

![Standalone SMS and delivery receipt flow: ingress enqueues work in Accepted, the router dispatches it to worker queues, and provider correlation links terminal receipts to the original SMS.](diagrams/sendium-accepted-pipeline.png)

The diagram focuses on outbound SMS and delivery receipts (DLRs). The same Accepted queue and router also handle mobile-originated messages (MOs), which a separate `ForwardWorker` instance sends to HTTP callbacks. Standalone uses timed enqueue for handoffs; queues and the provider correlation map can select their storage backends independently. See [Standalone Outbound Storage](14-outbound-storage.md) for configuration and recovery behavior.

## HTTP Submission Flow

The [native JSON API and Kannel-compatible API](06-http-api.md) validate credentials and the submission, attach return metadata when a receipt is requested, and enqueue the message in Accepted. HTTP `202` acknowledges admission to the configured queue.

```mermaid
sequenceDiagram
    participant Client as HTTP client
    participant API as HTTP ingress
    participant Queue as Accepted queue
    participant Router as StandardOutboundDispatch
    participant Destination as Worker queue
    participant Worker as SmppClientWorker
    participant SMSC as Upstream SMSC

    Client->>API: Submit SMS
    API->>API: Validate credentials and message
    API->>Queue: Enqueue StandardMessage
    API-->>Client: 202 Accepted with gateway UUID
    Router->>Queue: Remove accepted work
    Router->>Router: Match routing rules
    Router->>Destination: Enqueue routed message
    Worker->>Destination: Dequeue message
    Worker->>SMSC: submit_sm
```

## SMPP Server Flow

SMPP server workers validate credentials and connection limits, convert each submitted part into an internal message with its own gateway UUID, and enqueue it in Accepted with its original SMPP headers.

```mermaid
sequenceDiagram
    participant Client as Downstream SMPP client
    participant Server as SmppServerWorker
    participant Auth as BasicSmppAuthenticationProvider
    participant Submit as BasicSubmitSmProcessor
    participant Queue as Accepted queue
    participant Router as StandardOutboundDispatch

    Client->>Server: bind_transceiver / bind_transmitter
    Server->>Auth: Validate SMPP credentials
    Auth-->>Server: Bind accepted or rejected
    Client->>Server: submit_sm
    Server->>Submit: Validate and convert PDU
    Submit-->>Server: Valid submission event
    Server->>Queue: Enqueue StandardMessage
    Server-->>Client: submit_sm_resp (gateway UUID on success)
    Router->>Queue: Remove accepted work and route it
```

## Routing And Workers

`StandardOutgoingWorkerHandler` reads enabled `outSms.instance.*` definitions from configuration and starts the matching worker implementation. `StandardRoutingManager` keeps a routing target map containing configured routing tables and active workers.

| Component | Responsibility |
| :--- | :--- |
| `StandaloneOutboundPipeline` | Schedules Accepted dispatch and manages its lifecycle. |
| `StandardOutboundDispatch` | Removes work from Accepted and enqueues it for the selected worker. |
| `StandardRoutingManager` | Evaluates routing rules from the default routing table. |
| `StandardOutgoingWorkerHandler` | Starts, stops, and tracks configured worker instances. |
| `AbstractOutWorker` | Base worker behavior: queue subscription, thread count, TPS limiting, retry actions, pause/suspend behavior, and filters. |
| `SmppClientWorker` | Sends routed messages to upstream SMSCs through SMPP sessions. |
| `SmppServerWorker` | Accepts downstream SMPP clients and routes inbound submit messages or DLRs. |

## DLR Handling

On provider acceptance, the SMPP client worker records the source ID and return metadata in `ProviderCorrelationMap` if the message requested a receipt and the provider supplied a usable message ID. The key is `(provider name, provider message ID)`. The provider name defaults to the worker's full name; workers sharing an SMSC message-ID namespace can use the same `msg.hash.prefix`. A failed correlation write does not resend the SMS.

```mermaid
sequenceDiagram
    participant SMSC as Upstream SMSC
    participant Worker as SmppClientWorker
    participant Map as ProviderCorrelationMap
    participant Accepted as Accepted queue
    participant Router as Router
    participant Correlator as DlrCorrelator
    participant Forwarder as DLR ForwardWorker
    participant Client as HTTP or SMPP client

    SMSC-->>Worker: submit_sm_resp success with provider message ID
    Worker->>Map: Store source ID and return metadata
    SMSC->>Worker: Terminal deliver_sm receipt
    alt Accepted enqueue succeeds
        Worker->>Accepted: Enqueue raw provider DLR
        Worker-->>SMSC: deliver_sm_resp (success)
        Router->>Accepted: Remove raw provider DLR
        Router->>Correlator: Dispatch via worker queue
        Correlator->>Map: Find mapping by provider key
        opt Mapping found
            Correlator->>Accepted: Attempt to enqueue enriched DLR
            Correlator->>Map: Conditionally remove matched mapping
        end
        opt Enriched DLR queued
            Router->>Accepted: Remove enriched DLR
            Router->>Forwarder: Dispatch via worker queue
            Forwarder->>Client: HTTP callback or SMPP receipt
        end
    else Accepted enqueue fails
        Worker-->>SMSC: deliver_sm_resp (SYSERR)
    end
```

Intermediate receipts are acknowledged without consuming correlation. An unmatched terminal receipt is dropped. A terminal provider submission rejection can enqueue a client DLR directly, without creating a correlation. HTTP retries return to Accepted; receipts for unbound SMPP clients are dropped. See [DLR handling and retry settings](13-dlr-persistence.md#standalone-accepted-flow).

## MO Handling

`SmppClientWorker` captures the MO and its callback settings in an Accepted work item. The router dispatches it to a separate MO `ForwardWorker` instance.

```mermaid
sequenceDiagram
    participant SMSC as Upstream SMSC
    participant Worker as SmppClientWorker
    participant Accepted as Accepted queue
    participant Router as Router
    participant MOHook as MO ForwardWorker
    participant App as MO webhook endpoint

    SMSC->>Worker: deliver_sm MO
    Worker->>Accepted: Enqueue MO and callback settings
    Worker-->>SMSC: deliver_sm_resp (SYSERR if enqueue fails)
    Router->>Accepted: Remove MO
    Router->>MOHook: Dispatch via worker queue
    alt forward.mo.url is configured
        MOHook->>App: HTTP POST as JSON or FORM
    else no MO URL configured
        MOHook->>MOHook: Count and drop MO
    end
```

MO forwarding is configured per SMPP client worker instance in `smsg.properties`. The implementation lives in `sendium-core/src/main/java/gr/cytech/sendium/core/smpp/client/SmppClientWorker.java`, where `forward.mo.url`, `forward.mo.format`, and `parseMoAndCreateResponse` control the forwarding behavior.

```properties
outSms.instance.testRoute.forward.mo.url = https://example.com/mo
outSms.instance.testRoute.forward.mo.format = JSON
```

`forward.mo.format` supports `JSON` and `FORM`. If the configured value is invalid, Sendium falls back to `JSON`.

## Configuration And Reloading

Sendium expects runtime files in the configured `conf` directory.

| File | Used by | Notes |
| :--- | :--- | :--- |
| `credentials.yml` | HTTP API and SMPP server authentication | Watched and reloaded by `CredentialFileWatcher`. |
| `smsg.properties` | Quarkus and Sendium worker/runtime settings | Defines enabled workers, SMPP binds, logging, queue, retry, and forwarding settings. |
| `routingTable.conf` | Routing manager | Watched and reloaded by `RoutingFileWatcher`. Invalid reloads retain the previous routing state. |

## Persistence Boundaries

Accepted, each worker queue, and the provider correlation map default to memory and can independently use SQLite files or PostgreSQL. Persistent queues keep work that has not been dequeued. Reads are destructive: a crash or a failed handoff after a read can lose in-flight work. The queue handoffs and correlation changes are separate operations. See [Standalone Outbound Storage](14-outbound-storage.md) for retention and recovery boundaries.

## Related Documentation

* [Documentation Map](DocumentationMap.md)
* [HTTP API](06-http-api.md)
* [SMPP Configuration](04-smpp-configuration.md)
* [Routing Engine](05-routing-engine.md)
* [Webhooks](07-webhooks.md)
* [Docker Deployment](02-docker-deployment.md)
* [Standalone DLR Forwarding](13-dlr-persistence.md#standalone-accepted-flow)
