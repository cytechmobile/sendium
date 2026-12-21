# Docker Deployment

This guide explains how to run Sendium with Docker for local testing or simple deployments.

Outbound storage defaults to memory. For a file-backed deployment, mount a private writable
local volume at `SENDIUM_MESSAGE_FILE_PATH` and select `file` for Accepted, the worker queues
and the correlation map as needed. Retain the volume across replacements. See
[Standalone Outbound Storage](14-outbound-storage.md) for all backend settings and recovery behavior.

## Generated Quick Start

The recommended evaluation path generates random local credentials, Docker Compose, PostgreSQL 17 with a persistent named volume, and the three required configuration files:

```bash
curl -fsSLo quick-start.sh \
  https://raw.githubusercontent.com/cytechmobile/sendium/main/quick-start.sh
less quick-start.sh
sh quick-start.sh
```

Requirements:

- Docker with Docker Compose v2.
- `curl` and a POSIX shell on Linux, macOS, or WSL.
- A WSL filesystem directory, such as a directory under `~`, if Unix secret-file permissions must be enforced. If the script's permission probe cannot enforce mode `600`, it rejects the target unless `--allow-windows-mount` is explicitly supplied.

The interactive script supports:

| Mode | Generated upstream behavior |
| :--- | :--- |
| `ProSMS` | Configures `smpp.prosms.gr:2775`, no TLS, and one transceiver after approved credentials are supplied. Without approved credentials, it links to [ProSMS registration](https://prosms.gr/sms-tool/?v=2&m=8) and generates local-only configuration. |
| `Existing SMPP provider` | Prompts for host, port, system ID, password, and TLS, then configures one transceiver. |
| `Local setup only` | Starts the HTTP API and local SMPP server without an outbound route. |

Use `--provider local`, `--provider prosms`, or `--provider custom` to select a mode non-interactively. Run `sh quick-start.sh --help` for supported environment variables and all options.

The default generated layout is:

```text
sendium/
  .sendium.env
  compose.yml
  conf/
    credentials.yml
    smsg.properties
    routingTable.conf
  logs/
```

`.sendium.env`, `credentials.yml`, and `smsg.properties` contain secrets. The generated `.gitignore` excludes them, but they still require access-controlled storage and backups. The local PostgreSQL service is private to the Compose network and does not publish a database port.

The generated `SENDIUM_HTTP_API_KEY` authenticates the native JSON API (`POST /api/v1/messages`), which is the primary first-message example. Separate `SENDIUM_HTTP_USER`/`SENDIUM_HTTP_PASSWORD` credentials preserve Kannel-compatible `/sendsms` access; both HTTP credentials use accountId `quickstart-http`. Load the protected `.sendium.env` as shown in the [README example](../README.md#send-your-first-sms). The script prints a native submission command referencing the variable, never its secret value.

Using `--force` regenerates the HTTP API key, HTTP/SMPP credentials and configuration while preserving the generated local database password required by the existing PostgreSQL volume. The local password is retained separately from an external database password, so switching to an external database and later returning to the bundled database does not break authentication. When startup is enabled, Quick Start recreates the containers so the new credentials and worker configuration take effect together. With `--no-start`, it prints the required `docker compose up -d --force-recreate --remove-orphans` command instead.

To use an operator-managed PostgreSQL database, set `SENDIUM_DLR_POSTGRESQL_JDBC_URL`, `SENDIUM_DLR_POSTGRESQL_USERNAME`, and `SENDIUM_DLR_POSTGRESQL_PASSWORD` together before running Quick Start. The script maps those inputs to the standalone outbound datasource settings, and the generated Compose file omits the local PostgreSQL service. See [Standalone Outbound Storage](14-outbound-storage.md) for storage settings and recovery behavior.

To generate a separate runtime using the native image, first stop any generated runtime using the same local ports:

```bash
docker compose -f sendium/compose.yml --project-directory sendium down

sh quick-start.sh \
  --directory sendium-native \
  --image cytechmobile/sendium:latest-native
```

### Optional Quick Start monitoring

```sh
sh quick-start.sh --provider local --monitoring
# Generate all selected files only: no Docker required and no containers touched
sh quick-start.sh --provider local --monitoring --no-start --directory preview
```

`--monitoring` adds Prometheus and Grafana to the same Compose project as Sendium,
with the existing **SMS Operations** and **Application Health** dashboards.
Prometheus scrapes `sendium:8080/q/metrics` through the Compose network.
The normal Quick Start is unchanged without this option.

- Prometheus targets: <http://127.0.0.1:9090/targets>
- SMS Operations: <http://127.0.0.1:3000/d/sendium-sms-operations>
- Application Health: <http://127.0.0.1:3000/d/sendium-application-health>

Monitoring ports bind only to `127.0.0.1`. Metrics can contain account identifiers;
do not expose this development stack publicly. Grafana anonymous access and sign-up
are disabled. Log in as `admin` with the random password in `.grafana.env` inside
the generated runtime. This restricted, git-ignored file is separate from
`.sendium.env`, so unrelated containers do not receive Grafana credentials.
Protect both files and backups; Quick Start never prints their passwords.

Checkout runs copy assets from the adjacent `monitoring/` directory. A standalone
script downloads both dashboards and provisioning YAML from one pinned repository
commit. Set `SENDIUM_MONITORING_REF` to a trusted commit or release tag to override
that reference. The source is printed and saved in `monitoring/source.txt`.
Downloads have bounded timeouts and must finish before existing generated files
are replaced. Local checkout assets take precedence over the override.
Container images are pinned independently in generated Compose.

Rerun with the same `--directory` and `--force --monitoring` to regenerate.
`--force` replaces generated monitoring files, including `monitoring/prometheus.yml`;
back up extra scrape targets or other manual customizations before regenerating.
HTTP/SMPP credentials rotate as usual; Grafana and bundled database passwords
are retained. If Grafana credentials are missing or malformed, restore
`.grafana.env` from backup instead of generating a replacement that cannot reset
the existing Grafana database.

Stop monitoring without deleting history:

```sh
docker compose -f sendium/compose.yml --project-directory sendium stop prometheus grafana
docker compose -f sendium/compose.yml --project-directory sendium up -d prometheus grafana
```

Rerunning with `--force` **without** `--monitoring` removes monitoring services from
generated Compose; startup removes their old containers as orphans. It preserves
monitoring files, `.grafana.env`, and named data volumes. Re-enable with
`--force --monitoring` in the same directory/project to recover history.
Never use `down --volumes` unless you intend to erase persistent data.

To intentionally reset Grafana only (this erases its saved dashboards/settings):
stop and remove its container with `docker compose ... stop grafana` and
`docker compose ... rm -f grafana`, then remove only its named
`<project>_grafana-data` volume with `docker volume rm`. Verify the exact volume
name in `docker volume ls` first. Keep `.grafana.env` and run
`docker compose ... up -d grafana` to initialize the new database with that password.
Do not delete PostgreSQL or Prometheus volumes. Deleting a runtime directory does
not delete Docker volumes: reusing its project name may reconnect a Grafana
database whose original password differs from newly generated credentials.

`--no-start` always means generate only for **all** selected services. It neither
starts nor stops existing containers, even when disabling monitoring. Apply the
printed `up -d --force-recreate --remove-orphans` command later.

- **Port conflicts:** inspect the Docker error for the owner of
3000/9090 (monitoring) or 8080/27777 (Sendium); stop only the conflicting service
  or deliberately edit generated port bindings before starting manually.
- **Readiness:** inspect `docker compose ... logs prometheus grafana`.
- **Missing data:** allow at least one 15-second scrape interval; native images may
not expose JVM panels. See the [dashboard guide](../monitoring/README.md) for
  metric semantics. Older application images may lack the SMS dashboard metrics
  even when Prometheus reports a successful scrape.
- **Downloads:** errors leave the prior runtime unchanged; check connectivity and
  the selected Git reference, then retry.

## Manual Deployment

### Prerequisites

- Docker installed on the host machine.
- A working directory with `conf` and `logs` subdirectories.
- The required configuration files inside `conf`: `credentials.yml`, `smsg.properties`, and `routingTable.conf`.

### Directory Layout

```text
sendium-runtime/
  conf/
    credentials.yml
    smsg.properties
    routingTable.conf
  logs/
```

### Ports

| Port | Purpose |
| :--- | :--- |
| `8080` | HTTP API, Swagger UI, and OpenAPI JSON. |
| `27777` | Example SMPP server port from the README quick start. |

The SMPP port depends on `outSms.instance.<name>.srv.port` in `smsg.properties`.
Set `outSms.instance.<name>.srv.host = 0.0.0.0` inside the container for the Docker port mapping to reach the SMPP server. The host-side example below still limits access to loopback.

### Volumes

| Host path | Container path | Purpose |
| :--- | :--- | :--- |
| `./conf` | `/work/conf` | Runtime configuration files. |
| `./logs` | `/work/logs` | Application, SMPP, and HTTP access logs. |

### Docker Images

Sendium publishes two Docker image variants:

| Image | Runtime |
| :--- | :--- |
| `cytechmobile/sendium:latest` | JVM image based on Eclipse Temurin 25 JRE. |
| `cytechmobile/sendium:latest-native` | Native executable image. |

### Run Command

This example uses PostgreSQL provider correlation and expects PostgreSQL on port `5432` of the Docker host. Export the database password from an access-controlled secret source before starting Sendium:

```bash
export SENDIUM_OUTBOUND_POSTGRESQL_PASSWORD='replace-with-a-secret'

docker run -d --name sendium \
  --add-host host.docker.internal:host-gateway \
  -e SENDIUM_MESSAGE_POSTGRESQL_ENABLED=true \
  -e SENDIUM_MESSAGE_PROVIDER_CORRELATION_BACKEND=postgresql \
  -e SENDIUM_OUTBOUND_POSTGRESQL_JDBC_URL=jdbc:postgresql://host.docker.internal:5432/sendium \
  -e SENDIUM_OUTBOUND_POSTGRESQL_USERNAME=sendium \
  -e SENDIUM_OUTBOUND_POSTGRESQL_PASSWORD \
  -e QUARKUS_LOG_FILE_ENABLE=true \
  -e QUARKUS_LOG_CONSOLE_ENABLE=false \
  -e QUARKUS_LOG_FILE_PATH=/work/logs/smsg.log \
  -e QUARKUS_LOG_FILE_SMPPCLIENT_PATH=/work/logs/smppclient.log \
  -e QUARKUS_LOG_FILE_SMPPSERVER_PATH=/work/logs/smppserver.log \
  -e QUARKUS_HTTP_ACCESS_LOG_DIRECTORY=/work/logs \
  -p 127.0.0.1:8080:8080 \
  -p 127.0.0.1:27777:27777 \
  -v ./conf:/work/conf \
  -v ./logs:/work/logs \
  cytechmobile/sendium:latest

unset SENDIUM_OUTBOUND_POSTGRESQL_PASSWORD
```

To run the native image instead, use `cytechmobile/sendium:latest-native`.

## Startup Checks

After starting the container:

1. Check container status with `docker ps`.
2. Open `http://localhost:8080/swagger-ui` to confirm the HTTP API is available.
3. Check `http://localhost:8080/q/health/ready` and confirm `standalone-outbound` is `UP` before
   sending traffic. It reports the selected `correlationBackend`.
4. Inspect `logs/smsg.log`, `logs/smppclient.log`, and `logs/smppserver.log` if startup fails.

## Configuration Files

| File | Documentation |
| :--- | :--- |
| `credentials.yml` | [Authentication and Security](03-auth-security.md) |
| `smsg.properties` | [SMPP Configuration](04-smpp-configuration.md), [Configuration Reference](09-configuration-reference.md) |
| `routingTable.conf` | [Routing Engine](05-routing-engine.md) |

## Operational Notes

- Keep secrets out of public issues, logs, and screenshots.
- Use explicit versioned Docker image tags in production instead of floating tags such as `latest` or `latest-native`.
- Map `logs` to persistent storage if logs are required after container replacement.
- Review `QUARKUS_LOG_CONSOLE_ENABLE` and `QUARKUS_LOG_FILE_ENABLE` based on your logging stack.
- When exposing SMPP externally, firewall the port and configure credential IP allowlists where possible.
- Before exposing HTTP externally, terminate HTTPS at a trusted proxy and configure every proxy/access-log layer to omit query strings because `/sendsms` carries credentials and message data in its URL.
- Before exposing SMPP externally, configure SMPP TLS or another appropriately protected private transport rather than publishing the plaintext example port.

## Stop And Remove

For a generated Docker Compose runtime, run these commands inside its directory:

```bash
docker compose logs -f
docker compose down
```

`docker compose down` retains the generated PostgreSQL volume. Adding `--volumes` permanently removes it and should only be used when database deletion is intended.

For the manual `docker run` example:

```bash
docker stop sendium
docker rm sendium
```

See [Standalone Outbound Storage](14-outbound-storage.md) before changing how the database volume is managed.
