# Troubleshooting

This guide lists common problems and the first checks to run.

## Container Does Not Start

Check:

- `docker logs sendium`
- `logs/smsg.log` if file logging is enabled
- The `conf` directory is mounted to `/work/conf`
- `credentials.yml`, `smsg.properties`, and `routingTable.conf` exist
- The configured SMPP and HTTP ports are not already in use

## HTTP API Returns 401

Check:

- The credential entry has `type: HTTP`.
- The submitted `username` or `user` matches the configured `systemId`.
- The submitted `password` or `pass` matches the configured `password`.
- If `allowedIps` is configured, the request source IP is allowed.
- The credential file was saved correctly and hot reloaded.

## HTTP API Returns 400

The `/sendsms` endpoint requires:

- `username` or `user`
- `password` or `pass`
- `from`
- `to`
- `text`

Check the response body for the missing parameter.

## Message Is Accepted But Not Delivered

Check:

- `routingTable.conf` has a matching rule for the message type.
- The target worker name in `routingTable.conf` matches a configured worker in `smsg.properties`.
- The SMPP client worker is enabled with `outSms.instance.<name>.enable = true`.
- The upstream SMPP provider accepted the bind.
- Default `message.trace.mode = necessary` logs `submitMessage|accepted`, `submitToProvider|submitted`, `receiveDlr|processed`, and `deliverToClient|sent` in `operation|status|field:value` format without exposing addresses or message content. Temporarily set `message.trace.mode = all` to include route/enqueue/submit-response detail.
- `smppclient.log` contains connection errors. Submit response detail requires temporary `print.resps = true` and should be treated as sensitive.

## Routing Falls Through Unexpectedly

Check:

- Rules are evaluated top-to-bottom.
- The fallback rule uses the `default` operator.
- Message attributes match the names documented in [Routing Engine](05-routing-engine.md).
- String comparisons are case-sensitive unless `equalsIgnoreCase` is used.

## SMPP Client Cannot Bind

Check:

- `host`, `port`, `username`, and `password` are correct.
- `connections.transceivers`, `connections.transmitters`, or `connections.receivers` is greater than zero.
- TLS settings match the provider requirement.
- Firewall rules allow outbound traffic to the provider.
- The provider has allowlisted your source IP if required.

## SMPP Server Rejects Binds

Check:

- The credential entry has `type: SMPP`.
- The SMPP client is using the configured `systemId` and `password`.
- `srv.maxConnections`, `srv.maxConnectionsPerIP`, `conf.maxConnectionsPerUser.default`, or per-user limits are not exceeded.
- If `allowedIps` is configured, the bind source IP is allowed.

## DLR Callback Is Not Received

Check:

- Native JSON submissions include `callbackUrl`; Kannel submissions include a URL-encoded `dlr-url` and a `dlr-mask` that selects the receipt's outcome.
- The callback endpoint is reachable from the Sendium container or host.
- The callback URL uses supported placeholders from [Webhooks](07-webhooks.md).
- The receiving endpoint returns a `2xx` status.
- The [standalone DLR routes](05-routing-engine.md) select the correlator and DLR forwarder. Check logs for missing provider correlation, failed queue handoffs, or exhausted HTTP attempts.

## MO Callback Is Not Received

Check:

- `forward.mo.url` is configured on the SMPP client worker receiving MO messages.
- `forward.mo.format` is set to `JSON` or `FORM`.
- The callback endpoint is reachable from the Sendium container or host.
- The receiving endpoint returns a `2xx` status, and the `provider_mo` route selects the MO forwarder.
- Full incoming MO detail requires temporary `print.mos = true` and should be treated as sensitive.

## Logs Are Missing

Check:

- `QUARKUS_LOG_FILE_ENABLE=true` is set when using file logs.
- `/work/logs` is mounted to a writable host directory.
- `QUARKUS_LOG_FILE_PATH`, `QUARKUS_LOG_FILE_SMPPCLIENT_PATH`, and `QUARKUS_LOG_FILE_SMPPSERVER_PATH` point to valid paths.
- Console logging is enabled if you expect logs in `docker logs`.

## Maven Waits on JBoss Repository Metadata

Inherited dependency POMs introduce JBoss repositories. Maven may retry their
optional `/.meta/prefixes.txt` discovery requests during an outage, then continue
with warnings because the prefix files are not required artifacts.

`.mvn/maven.config` disables only automatic prefix-file discovery for the four
JBoss repository IDs observed in builds. Actual dependency downloads remain
enabled, as does prefix discovery for Maven Central and other repositories.
This does not enable dependency caching or offline mode, and actual artifact
requests can still be delayed by an outage.

The mitigation is reversible: remove the corresponding
`aether.remoteRepositoryFilter.prefixes.resolvePrefixFiles.<repositoryId>=false`
lines to restore default discovery. For a one-off check, pass the same property
with `=true` on the Maven command line. An outage being resolved does not itself
require reverting; reassess if those repositories provide useful prefix files.

## Asking For Help

Before opening a public issue or discussion, remove credentials, system IDs, IP addresses, phone numbers, and message content from configs and logs.

Use:

- [GitHub Discussions](https://github.com/cytechmobile/sendium/discussions) for questions and setup help.
- [GitHub Issues](https://github.com/cytechmobile/sendium/issues) for reproducible bugs.
- `info@sendium.org` for security-sensitive reports.
