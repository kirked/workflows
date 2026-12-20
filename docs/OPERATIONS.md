# Operations

How to configure, run and look after the service. Design reasons are in [DESIGN.md](DESIGN.md) (cited as D<section>); tables and roles are in [STORAGE.md](STORAGE.md); import is in [IMPORT-RUNBOOK.md](IMPORT-RUNBOOK.md); measurements are in [PERFORMANCE.md](PERFORMANCE.md).

## Build and run

    clojure -T:build all            # target/wf.jar (production, no H2) and target/wf-local.jar (with H2)
    WF_PROFILE=prod java -jar target/wf.jar serve

Below, `wf <command>` stands for `java -jar target/wf.jar <command>`. The jar's subcommands are `serve` (the default), `migrate-db`, `create-admin`, `verify`, `clean`, `redact`, `archive`, `import` and `rebuild`. Exit codes: 0 done, 1 an error, a refusal or `verify` findings, 64 bad usage.

For development: `clojure -M:local -m wf.main serve` runs H2 in memory on `127.0.0.1:8080` and logs a warning that H2 is not for production.

## Profiles

`WF_PROFILE` picks `local` (default), `test` or `prod`.

| Profile | Database | Port | Seals |
| --- | --- | --- | --- |
| `local` | H2 in memory, loopback only | `WF_HTTP_PORT` (8080) | on, throwaway key, memory anchor |
| `test` | H2 in memory, loopback only | random | off |
| `prod` | PostgreSQL 16 or later; H2 refused | `WF_HTTP_PORT` (8080) | on; a real key and a file anchor are required |

Startup validates the configuration against `wf.schema.config` and fails with the reason. Extra checks: `:auth/mode :upstream` needs a shared secret header or trusted proxies and a user header; `:auth/oidc :issuer` must be `https` in `prod`; `:history/ttl` enforcement needs a `:mode`; `:interval-ms` plus `:wait-ms` of the sealer must stay under 120000; `prod` refuses `:dev-key?` and anything but a `:file` anchor.

## Configuration

Configuration is `resources/config.edn` (aero), read from the classpath. Environment variables cover the common keys. For anything else (OIDC, upstream auth, `:languages`, `:handlers`, Jetty options) put your own `config.edn`, a copy of the shipped one with your changes, ahead of the jar on the classpath, for example `java -cp conf:target/wf.jar wf.main serve`. Secrets use `#secret "NAME"`: the value of `$NAME`, else the contents of the file named by `$NAME_FILE`. The configuration is logged at startup with passwords redacted.

### Environment variables

| Variable | Key | Default |
| --- | --- | --- |
| `WF_PROFILE` | profile | `local` |
| `WF_DB_KIND` | `:db/kind` (`postgres` or `h2`) | `postgres` (non-local profiles) |
| `WF_DB_URL` | `:db/url` (`jdbc:postgresql:...`) | none |
| `WF_DB_USER`, `WF_DB_PASSWORD` | `:db/user`, `:db/password` (secrets, `_FILE` variants allowed) | none |
| `WF_DB_POOL_SIZE` | `:db/pool :max-size` | 10 |
| `WF_HTTP_HOST` | `:http :host` | `0.0.0.0` (`127.0.0.1` for local and test) |
| `WF_HTTP_PORT` | `:http :port` | 8080 |
| `WF_MAX_BODY_BYTES` | `:http :max-body-bytes` | 52428800 |
| `WF_AUTH_MODE` | `:auth/mode` (`direct` or `upstream`) | `direct` |
| `WF_AUTHORIZATION_ENABLED` | `:authorization/enabled` | `true` |
| `WF_MAX_BINARY_BYTES` | `:variables :max-binary-bytes` | 10485760 |
| `WF_JOBS_ENABLED` | `:jobs :enabled?` | `true` |
| `WF_SEALS_ENABLED` | `:audit/seals :enabled?` | `true` |
| `WF_SEAL_KEY_ID` | `:audit/seals :signing :key-id` | none |
| `WF_SEAL_PRIVATE_KEY` | `:audit/seals :signing :private-key` (secret; Ed25519 PKCS8 PEM) | none |
| `WF_SEAL_TRUSTED_KEYS_DIR` | `:audit/seals :trusted-keys-dir` (`<key-id>.pem` public keys) | none |
| `WF_SEAL_ANCHOR_PATH` | `:audit/seals :anchor :path` (anchor kind `:file`) | none |
| `WF_ARCHIVE_DIR` | `:archive :dir` | none |
| `WF_IMPORT_SOURCE_PASSWORD` | default source password of `import` | none |
| `WF_PREFLIGHT_PASSWORD` | default database password of the import preflight | none |

### Other keys

| Key | Meaning | Default |
| --- | --- | --- |
| `:http :adapter` | symbol of the server adapter (D3.4) | `wf.http.jetty/start` |
| `:http :options` | passed to the adapter; Jetty adds `:concurrency-limit` (200) and `:accept-queue` (1024) | `{}` |
| `:auth/basic` | `{:enabled? true :cache-ttl seconds (0 to 3600)}` | enabled |
| `:auth/oidc` | `{:issuer :audience :user-claim [..] :groups-claim [..] :group-map {..} :link-accounts? :algorithms [..] :clock-skew :jwks-min-refresh :jwks-max-age :jwks-allow-private [..]}` (D9.1); key fetches are capped at 1 MiB and 5 s, follow no redirects, and a `jwks_uri` on another host than the issuer must not be private unless listed in `:jwks-allow-private` | none |
| `:auth/upstream` | `{:user-header :groups-header :shared-secret-header :shared-secret :trusted-proxies [..] :group-map :link-accounts?}` | none |
| `:languages` | per language `{:enabled :contexts :limits {:timeout-ms :max-result-size :max-depth} :plugin}` (D4.5) | JUEL and FEEL on |
| `:handlers` | symbol or vector of vars holding handler registries (PORTING.md) | `nil` |
| `:evaluation` | in-process expression pool: `:max-threads` 16 (`WF_EVAL_MAX_THREADS`), `:queue` 64, `:max-stuck` 8, `:quarantine-ms` 60000 (D4.5) | see left |
| `:connectors :http` | `:allowed-hosts` (nil allows any host; else `host`, `host:port` or `*.domain`), `:block-private?` (refuse loopback, private, link-local and reserved addresses; default true in prod, `WF_CONNECTORS_BLOCK_PRIVATE`; false in the local and test profiles), `:allow-private` (host names, `*.domain`, IPs or CIDRs exempt from that), `:max-redirects` 5, `:timeout-ms` 20000, `:max-concurrent` 10, `:failure-threshold` 5, `:delay-ms` 30000, `:max-response-bytes` 10485760 | see left |
| `:jobs` | `:lock-ms` 300000, `:poll-ms` 2000, `:concurrency` (pool size less 2) | see left |
| `:audit/seals` | `:interval-ms` (60000), `:wait-ms` (5000), `:dev-key?`, `:signing {:key-id :private-key :private-key-file}`, `:trusted-keys {id {:public-key :public-key-file :until-seal}}`, `:anchor {:kind :file\|:memory :path}`, `:verify {:enabled? :interval-ms :full-interval-ms}` | see profiles |
| `:history/deletion` | `{:mode :hide\|:erase\|:purge}` (D6.7) | `:hide` |
| `:history/ttl` | `{:enforce? :mode :window {:start "22:00" :end "06:00"} :batch-ttl :definitions {key {:enforce? :mode}}}` | enforcement off |

Keep `:connectors :http :timeout-ms` well under `:jobs :lock-ms`. Outside the local and test profiles a connector refuses any host that resolves to a loopback, private, link-local (cloud metadata), shared or reserved address, checked once per hop on the address that is then connected to; list internal services models may call in `:allow-private`. Also set `:allowed-hosts` in production when the models' destinations are known, because without it a deployed model can call any public host (SECURITY-REVIEW.md, finding 6).

A runaway expression cannot be killed in the JVM. It is interrupted at its deadline; one that ignores that (FEEL) stays "stuck" on its pool thread. Watch `wf_eval_stuck` in `/api/status/metrics`: above zero means a model has a runaway expression (it is refused for a minute after each timeout), and at `:max-stuck` all expression evaluation fails with incidents until the stuck ones end or the node restarts.

## Database

PostgreSQL 16 or later; H2 only for local use. `serve` and every subcommand that touches the database apply pending migrations at start under an advisory lock, so several nodes can start together. `migrate-db` does only that.

**Roles** (STORAGE.md, Database roles). Migration `002-roles` creates three `NOLOGIN` roles and needs `CREATEROLE` or a superuser; `012-grants` and later grants set their rights. The operator creates login roles, grants them membership and chooses who runs what:

| Role | Used for |
| --- | --- |
| `wf_owner` | Owns the schemas. Run `migrate-db` and `archive` as this login |
| `wf_service` | `serve`. Can insert and select events, files and seals but not change or delete them, and has no rights in `wf_part` |
| `wf_maintenance` | `clean` and `redact`: update and delete events and files, insert tombstones, drop partitions |

Set `WF_DB_USER` and `WF_DB_PASSWORD` to the login that fits the command. Serving as `wf_service` after running `migrate-db` as `wf_owner` is the intended split. The tamper evidence of D6.5 depends on the service never holding the maintenance role.

**Partitions.** `serve` creates monthly partitions three months ahead through a database function and alerts if that fails. Partitions are by `open` and by month of the root run start (D6.2). Nothing is archived or dropped automatically except by an enforced `:purge` time to live.

**Pool.** `WF_DB_POOL_SIZE` sets the pool; the job executor uses the pool size less 2 (`:jobs :concurrency`). Each node also holds listener connections for `LISTEN` and the external task poller, and one connection for the sealer; the listener connections must bypass transaction-pooling proxies.

## Authentication and the first administrator

    echo "$PASSWORD" | wf create-admin alice
    wf create-admin alice --password-file /run/secrets/admin_pw

`create-admin` creates the user and puts it in `wf-admin` (or restores the `wf-admin` rules). There is no default password. Starting groups are `wf-admin`, `wf-operator`, `wf-deployer`, `wf-worker`, `wf-user` and `wf-viewer` (D9.2).

In upstream mode the service must not be reachable except through the gateway; set `:shared-secret-header` and `:shared-secret` (use `WF_...` secret files) or `:trusted-proxies`. `X-Forwarded-*` headers are not read at all. Basic credentials and tokens travel in plain HTTP behind the load balancer, so that network must be private.

## Sealing keys and rotation

Seals are signed with Ed25519 (D6.5). Generate a key pair with any tool that writes PKCS8 and X.509 PEM, for example:

    openssl genpkey -algorithm ED25519 -out seal-2026.pem
    openssl pkey -in seal-2026.pem -pubout -out trusted/seal-2026.pem

Give the service `WF_SEAL_KEY_ID=seal-2026` and the private PEM as `WF_SEAL_PRIVATE_KEY` or `WF_SEAL_PRIVATE_KEY_FILE`, `WF_SEAL_TRUSTED_KEYS_DIR=trusted` (a `<key-id>.pem` public key for the signing id and for every earlier key), and `WF_SEAL_ANCHOR_PATH` (a file on append-only or object-lock storage; the service cannot rewrite it safely, so storage should enforce that). Only one node signs at a time.

To rotate: create a new pair, add its public key to the trusted directory (or `:trusted-keys` with `:until-seal` for a key that signed only up to a seal number), switch `WF_SEAL_KEY_ID` and the private key, restart. Seals signed by the old key still verify while its public key stays trusted. A lost private key means only that new seals need a new key; keep every public key as long as the seals it signed exist.

Metrics at `/api/status/metrics` show seal age and anchor lag; alert when `wf_seal_oldest_unsealed_age_seconds` passes about 2 minutes. A transaction held open delays sealing for everyone (D6.5).

## Subcommands

All use the same configuration and environment as `serve`.

| Command | Purpose |
| --- | --- |
| `verify [--stream <uuid>] [--period yyyy-mm] [--from-seal n] [--no-anchor] [--json]` | Recomputes hash chains and seals and compares them with the anchor. Exit 1 on an error finding. `--export yyyy-mm` checks an archive export without the database (needs `:archive :dir` and trusted keys) |
| `clean [--once] [--interval-ms n]` | Carries out erasure, purge and export rewrites recorded as removal jobs. Needed only with `:erase` or `:purge`; run as `wf_maintenance`. Runs until stopped unless `--once` (default interval 5000 ms) |
| `redact (--run id \| --variable id \| --decision id) --mode erase\|purge --reason text [--actor name]` | Records an operator deletion of one item whatever the configured mode; `clean` carries it out |
| `archive --period yyyy-mm [--move-open]` | Detaches a month, exports it with a signed manifest, and records it (PostgreSQL only; run as `wf_owner`; needs `:archive :dir`) |
| `archive --drop --period yyyy-mm` | Re-checks the export, then drops the detached tables (the export becomes the only copy) |
| `archive --restore --period yyyy-mm` | Reattaches a month, loading it from the export if the tables are gone |
| `archive --list` | State of each month |
| `import ...` | Import from Camunda 7; see IMPORT-RUNBOOK.md for the steps and flags |
| `rebuild [--stream id \| --root id] [--force]` | Recreates the derived tables from events; see Rebuild |
| `migrate-db` | Apply migrations and exit |
| `create-admin <user-id> [--password-file path]` | First administrator |

`archive` refuses when a root run in the period is still open (use `--move-open`), when a removal job still has items in it, when an event is unsealed or when `verify` of the period fails. An interrupted `archive` is finished by running it again. Archiving and `clean` rewrite files in `:archive :dir`, so that storage must allow rewriting and deletion (unlike the seal anchor).

## Rebuild

    wf rebuild                    # every stream
    wf rebuild --stream <uuid>    # one stream (a run, task, definition and so on)
    wf rebuild --root <uuid>      # the streams of one run tree
    wf rebuild --force            # go on although a node seems to be serving

`rebuild` recreates the derived tables (everything except events, files, seals and import items) from the events, in one transaction: if it fails, nothing changes. It honours deletion events, so deleted items stay deleted, and keeps password hashes, lockout counters and job locks. It prints a line per 1000 streams and a final count. Exit codes: 0 done, 1 refused, failed or no events for the stream or tree, 64 bad usage.

When to use it: after restoring a backup of the events only, after a fix to the projection code, or to repair derived tables that `verify` or an operator found damaged. `verify` checks the events, not the derived tables.

Run it with the service stopped. Everything is rebuilt in one transaction, so a full rebuild of a large database holds locks on the derived tables for its whole run and needs space for the old and new rows; plan a maintenance window and try `--stream` or `--root` first. `rebuild` refuses to start when it sees unexpired job locks or (PostgreSQL) a session listening for job notifications; a node with jobs disabled shows neither, so stop all nodes first, and use `--force` only when you know no node is writing. Run it as the service's database role (`wf_service`); it needs no maintenance rights. State that no event carries is lost (the `unprojected` notes in `wf.projection`: for example job payload changes without events), so take a backup first.

## Health, metrics and logs

| Endpoint | Auth | Meaning |
| --- | --- | --- |
| `GET /api/status/live` | none | `{"status":"UP"}` while the process runs |
| `GET /api/status/ready` | none | 200 `UP`, or 503 `DOWN` when the database is unreachable or shutdown has begun; use it for load balancer health checks |
| `GET /api/status/metrics` | `system/read` | Prometheus text: `wf_seal_*` (unsealed events, oldest unsealed age, last seal id and age, anchor lag and errors, runs), `wf_audit_verify_*` and `wf_eval_*` (expression evaluations running, queued, stuck, timed out and refused) |
| `GET /api/status/seals[?verify=true&stream=<uuid>]` | `system/read` | Seal status and, on request, a verification |
| `GET /api/status/import` | `system/read` | Import progress |
| `GET /api/status/cleanup` | authenticated | History cleanup state: enabled, window, last run |

`/engine-rest/metrics` is Camunda's metrics API, not Prometheus. Other metrics listed in D10 (command latency, queue depth, pool usage) are not exported yet.

Logs are JSON through mu-log, SLF4J and Logback, with run, definition, step and operation ids as context. A logged exception shows its class, message, top stack frames and causes, and only the keys of its `ex-info` data, never the values (request and variable content). On shutdown readiness fails first and waiting long polls are answered with empty lists so that workers reconnect elsewhere.

## Load balancer and limits

- The load balancer idle timeout must exceed the longest `asyncResponseTimeout` workers use (up to 30 minutes); the service's own idle timeout must exceed the balancer's.
- Request bodies over `:http :max-body-bytes` get 413 on both APIs; file and bytes variables over `:variables :max-binary-bytes` get 413; outbound responses over `:connectors :http :max-response-bytes` fail the call.
- There is no rate limiting; apply it at the gateway.

## Retention

History is kept forever by default. Deletion calls hide data (`:hide`); `:erase` nulls event data and files; `:purge` also removes streams and leaves tombstones (D6.7). Time to live is computed and reported but enforced only when `:history/ttl :enforce?` is on (with a `:mode`); check `GET /api/reports/cleanable` first.

## Troubleshooting

| Symptom | Likely cause |
| --- | --- |
| Startup fails with `Invalid configuration` | The message names the key or the cross-check that failed (see Profiles) |
| `Cannot load ... is it on the classpath?` | A configured adapter, handler registry or language plugin is missing from the classpath |
| `/api/status/ready` is 503 | Database unreachable, or the service is shutting down |
| 401 with `WWW-Authenticate: Basic` | No or wrong credentials; an account locks after 10 failures until an administrator runs `user/unlock` |
| 403 | Authorization denied; check the user's groups and rules (`GET /api/access-rules`) |
| 413 | Body, file or bytes over a limit above |
| Seals late (`wf_seal_oldest_unsealed_age_seconds` high) | A long-open database transaction, a stopped sealer node or an unreachable anchor path |
| `verify` reports `:error` findings | Treat as tamper evidence or a backup restore problem; compare with the anchor and rebuild a copy of the database from backup |
| `archive` refuses | See the list under Subcommands; the message names the cause |
| Jobs stuck | Check `:jobs :enabled?`, and that no lock outlives `:jobs :lock-ms`; a dead node's jobs become claimable when their lock expires |
| Slow history queries across many months | See PERFORMANCE.md; archive old months |
