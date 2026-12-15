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

## Runtime Components

```mermaid
flowchart LR
    apps["Internal applications<br/>CRMs, websites, IoT"]
    downstream[Downstream SMPP clients]
    http["HTTP API<br/>Kannel-compatible /sendsms"]
    smppServer["SMPP server workers<br/>smppserver instances"]
    routerQueue["Router queue<br/>InMemoryQueueProvider"]
    router["Routing manager<br/>StandardRoutingManager"]
    workerManager["Worker manager<br/>StandardOutgoingWorkerHandler"]
    workerQueues[Worker queues]
    smppClients["SMPP client workers<br/>smppclient instances"]
    carriers["Upstream SMSCs<br/>carriers or SMPP providers"]
    dlrStore["DLR storage<br/>PostgreSQL or local file"]
    webhooks["HTTP webhooks<br/>DLR and MO callbacks"]
    config["Runtime config files<br/>credentials.yml<br/>smsg.properties<br/>routingTable.conf"]

    apps --> http
    downstream --> smppServer
    http --> routerQueue
    smppServer --> routerQueue
    routerQueue --> router
    router --> workerQueues
    workerQueues --> smppClients
    workerQueues --> smppServer
    smppClients --> carriers
    carriers --> smppClients
    smppServer --> downstream
    smppClients --> dlrStore
    dlrStore --> webhooks
    smppClients --> webhooks
    config --> http
    config --> smppServer
    config --> workerManager
    config --> router
```

## Message Flow

Sendium uses a queue-based pipeline. Inbound protocols create `StandardMessage` instances and enqueue them into the router queue. Router threads evaluate `routingTable.conf` and enqueue the message into one or more selected worker queues. Worker threads then perform the protocol-specific delivery work.

```mermaid
flowchart TD
    inbound[Inbound message]
    normalize[Normalize to StandardMessage]
    routerQueue[Router queue]
    route[Evaluate routingTable.conf]
    target{Target type}
    table["Routing table<br/>continue evaluation"]
    worker[Worker queue]
    deliver[Deliver through worker]
    retry[Retry or re-enqueue]
    fail[Failed routing queue]

    inbound --> normalize
    normalize --> routerQueue
    routerQueue --> route
    route --> target
    target -->|Table| table
    table --> route
    target -->|Worker| worker
    worker --> deliver
    deliver -->|temporary failure| retry
    retry --> routerQueue
    route -->|no route| retry
    route -->|unexpected failure| fail
```

## HTTP Submission Flow

The HTTP API exposes a Kannel-compatible `GET /sendsms` endpoint. `KannelResource` validates HTTP credentials from `credentials.yml`, decodes request parameters into a `StandardMessage`, attaches body-free callback metadata when `dlr-url` is present, and enqueues the message for routing. No PostgreSQL row is created at ingress.

```mermaid
sequenceDiagram
    participant Client as HTTP client
    participant API as KannelResource
    participant Creds as CredentialFileWatcher
    participant DLR as DlrStorage
    participant Queue as Router queue
    participant Router as StandardRoutingManager
    participant Worker as SmppClientWorker
    participant SMSC as Upstream SMSC

    Client->>API: GET /sendsms
    API->>Creds: Validate HTTP credentials
    API->>Queue: Enqueue StandardMessage
    API-->>Client: 202 Accepted with gateway UUID
    Router->>Queue: Dequeue message
    Router->>Router: Match routing rules
    Router->>Worker: Enqueue to selected worker
    Worker->>SMSC: submit_sm
    SMSC-->>Worker: submit_sm_resp(provider message ID)
    Worker->>DLR: Atomically record provider acceptance and correlation
```

## SMPP Server Flow

SMPP server workers accept binds from downstream SMPP clients. The server validates credentials, applies connection/window limits, converts submitted PDUs into internal messages, and puts them into the same router queue used by HTTP submissions.

```mermaid
sequenceDiagram
    participant Client as Downstream SMPP client
    participant Server as SmppServerWorker
    participant Auth as BasicSmppAuthenticationProvider
    participant Submit as BasicSubmitSmProcessor
    participant Queue as Router queue
    participant Router as StandardRoutingManager

    Client->>Server: bind_transceiver / bind_transmitter
    Server->>Auth: Validate SMPP credentials
    Auth-->>Server: Bind accepted or rejected
    Client->>Server: submit_sm
    Server->>Submit: Validate and convert PDU
    Submit-->>Server: Valid submission event
    Server-->>Client: Queue submit_sm_resp (gateway UUID)
    Server->>Queue: Enqueue StandardMessage
    Router->>Queue: Dequeue and route message
```

## Routing And Workers

`StandardOutgoingWorkerHandler` reads enabled `outSms.instance.*` definitions from configuration and starts the matching worker implementation. `StandardRoutingManager` keeps a routing target map containing configured routing tables and active workers.

| Component | Responsibility |
| :--- | :--- |
| `InMemoryQueueProvider` | Provides the shared router queue and named worker queues. |
| `StandardRoutingManager` | Consumes the router queue and evaluates routing rules from the default routing table. |
| `StandardOutgoingWorkerHandler` | Starts, stops, and tracks configured worker instances. |
| `AbstractOutWorker` | Base worker behavior: queue subscription, thread count, TPS limiting, retry actions, pause/suspend behavior, and filters. |
| `SmppClientWorker` | Sends routed messages to upstream SMSCs through SMPP sessions. |
| `SmppServerWorker` | Accepts downstream SMPP clients and routes inbound submit messages or DLRs. |

## DLR Handling

Outbound HTTP messages can include a Kannel-style `dlr-url`, while downstream SMPP submissions request receipts through `registered_delivery`. Ingress carries the body-free return metadata with the in-memory `StandardMessage` and creates no DLR storage row. After an upstream SMSC accepts `submit_sm`, the client worker atomically creates the `dlr_message` row and the exact `(provider name, provider message ID)` correlation. An upstream rejection creates a terminal pending-delivery row directly without a correlation. A successful response without a usable provider ID is accepted but cannot be tracked. The provider name defaults to the worker's full name; workers sharing an SMSC message-ID namespace can use the same `msg.hash.prefix`.

Different providers can reuse the same message ID independently. Reusing the same pair within one provider moves the correlation to the newest gateway message and clears it from the previous owner. With PostgreSQL, acceptance and resolve transactions take a composite-key advisory lock and lock affected gateway rows in canonical UUID order, preventing crossed rebind and resolve deadlocks. The single-process file backend serializes every operation through one owned SQLite connection instead. Intermediate `ACCEPTD` and `ENROUTE` receipts are acknowledged without invoking the tracker or consuming correlation. The first terminal receipt records its exact state and error, consumes every correlation for the gateway message, and retains the HTTP/SMPP row as `PENDING`.

```mermaid
sequenceDiagram
    participant Ingress as HTTP/SMPP ingress
    participant Router as Router queue
    participant Worker as SmppClientWorker
    participant SMSC as Upstream SMSC
    participant Tracker as StandardMessageTracker
    participant Service as DlrService
    participant Database as DLR storage (PostgreSQL or file)
    participant HTTP as HTTP DLR dispatcher
    participant App as Originating HTTP application
    participant SMPPApp as Originating SMPP client

    alt HTTP ingress with dlr-url
        Ingress->>Ingress: Attach HTTP return metadata
        Ingress->>Router: Enqueue accepted message
    else SMPP ingress requesting DLR
        Ingress->>Ingress: Attach SMPP return metadata
        Ingress-->>SMPPApp: Queue submit_sm_resp (gateway message ID)
        Ingress->>Router: Enqueue accepted message
    end
    Router->>Worker: Route outbound message
    Worker->>SMSC: submit_sm
    alt Provider accepts with message ID
        SMSC-->>Worker: submit_sm_resp success (provider message ID)
        Worker->>Tracker: recordProviderAccepted
        Tracker->>Service: Persist return metadata and provider pair
        Service->>Database: Atomically upsert DLR row and correlation
    else Provider rejects
        SMSC-->>Worker: submit_sm_resp failure
        Worker->>Tracker: recordProviderRejected
        Tracker->>Service: Persist terminal pending delivery
        Service->>Database: Upsert DLR row without correlation
    else Provider accepts without message ID
        SMSC-->>Worker: submit_sm_resp success
        Worker->>Worker: Log and skip DLR tracking
    end

    SMSC->>Worker: deliver_sm delivery receipt
    alt ACCEPTD or ENROUTE receipt
        Worker-->>SMSC: deliver_sm_resp (success)
    else Terminal receipt
        Worker->>Tracker: createAndEnqueueDLR
        Tracker->>Service: resolveDlr(provider pair, exact state/error)
        Service->>Database: Lock, resolve, consume correlations, retain pending delivery
        Database-->>Service: Resolved message state
        alt persistence succeeds
            Worker-->>SMSC: deliver_sm_resp (success)
        else persistence fails
            Worker-->>SMSC: deliver_sm_resp (SYSERR)
        end
    end

    alt HTTP delivery channel
        loop Poll durable due rows
            HTTP->>Database: Start fenced attempt
            HTTP->>App: HTTP GET callback
            HTTP->>Database: Delete on success or persist retry/failure
        end
    else SMPP delivery channel
        Tracker->>Router: Enqueue internal MSG_DLR
        Router->>SMPPApp: deliver_sm receipt part(s)
        SMPPApp-->>Router: deliver_sm_resp for every part
        Router->>Database: Delete only after all responses succeed
    end
```

HTTP and SMPP delivery are acknowledgement-driven and at-least-once. A crash after the receiver accepts a callback or response can cause the same receipt, including already acknowledged multipart SMPP parts, to be delivered again.

## MO Handling

Mobile-originated messages received from upstream SMPP providers are handled by the SMPP client worker. If the worker instance has an MO forwarding URL configured, `SmppClientWorker` forwards the MO through `ForwardMoService` using the configured forwarding format.

```mermaid
sequenceDiagram
    participant SMSC as Upstream SMSC
    participant Worker as SmppClientWorker
    participant Config as smsg.properties
    participant MOHook as ForwardMoService
    participant App as MO webhook endpoint

    SMSC->>Worker: deliver_sm MO
    Worker->>Worker: parseMoAndCreateResponse
    Worker->>Config: Read forward.mo.url and forward.mo.format
    alt forward.mo.url is configured
        Worker->>MOHook: Forward MO context
        MOHook->>App: HTTP POST as JSON or FORM
    else no MO URL configured
        Worker->>Worker: Skip HTTP forwarding
    end
    Worker-->>SMSC: deliver_sm_resp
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

Most runtime queues are in memory. DLR messages, provider correlations, and terminal HTTP/SMPP delivery state use the selected DLR backend: PostgreSQL by default, or a local SQLite file for a single instance. Sendium persists required state before HTTP routing and acceptance, while downstream SMPP submissions receive a generated UUID before persistence and are routed only after persistence succeeds. Queued and in-flight messages remain process-local.

Neither DLR backend makes multipart assembly or router and worker queues durable; the separately selected [outbound storage profile](14-outbound-storage.md) governs those. See [DLR Persistence](13-dlr-persistence.md) for retention, restart guarantees, and the remaining crash windows.

## Related Documentation

* [Documentation Map](DocumentationMap.md)
* [HTTP API](06-http-api.md)
* [SMPP Configuration](04-smpp-configuration.md)
* [Routing Engine](05-routing-engine.md)
* [Webhooks](07-webhooks.md)
* [Docker Deployment](02-docker-deployment.md)
* [DLR Persistence](13-dlr-persistence.md)
