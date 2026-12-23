# Operations

How to configure, run and look after the service. Design reasons are in [DESIGN.md](DESIGN.md) (cited as D<section>); tables and roles are in [STORAGE.md](STORAGE.md); import is in [IMPORT-RUNBOOK.md](IMPORT-RUNBOOK.md); measurements are in [PERFORMANCE.md](PERFORMANCE.md).

## Build and run

    clojure -T:build all            # target/wf.jar (production, no H2), wf-local.jar (with H2), wf-ui.jar (Web UI)
    WF_PROFILE=prod java -jar target/wf.jar serve

Below, `wf <command>` stands for `java -jar target/wf.jar <command>`. The jar's subcommands are `serve` (the default), `migrate-db`, `create-admin`, `verify`, `clean`, `redact`, `archive`, `import` and `rebuild`. Exit codes: 0 done, 1 an error, a refusal or `verify` findings, 64 bad usage.

For development: `clojure -M:local -m wf.main serve` runs H2 in memory on `127.0.0.1:8080` and logs a warning that H2 is not for production.

## Scripts

`bin/` holds bash wrappers for a host with only Java (no `clojure` CLI). Put `wf.jar` (the production uberjar) next to them and copy `wf.env.example` to `wf.env` (mode 600). Real environment variables override `wf.env`; `WF_PROFILE` defaults to `prod`, `WF_JAR` and `WF_ENV_FILE` relocate the jar and file, `WF_JAVA_OPTS` sets JVM options (default `-XX:+ExitOnOutOfMemoryError`), and a `conf/` directory beside the scripts goes ahead of the jar on the classpath for your own `config.edn`.

| Script | Runs | Database login |
| --- | --- | --- |
| `wf-serve` | `serve` in the foreground | service |
| `wf-migrate` | `migrate-db` | owner |
| `wf-create-admin` | `create-admin` | service |
| `wf-verify`, `wf-rebuild`, `wf-import` | `verify`, `rebuild`, `import` | service |
| `wf-archive` | `archive` | owner |
| `wf-clean`, `wf-redact` | `clean`, `redact` | maintenance |
| `wf <subcommand>` | any subcommand, with its usual login | by subcommand |
| `wf-health [live\|ready]` | HTTP probe of this node (needs `curl`) | none |
| `wf-keygen <key-id> [dir]` | Ed25519 seal key pair (needs `openssl`) | none |

Logins come from `WF_SERVICE_DB_USER`, `WF_OWNER_DB_USER` and `WF_MAINTENANCE_DB_USER`, each with `..._DB_PASSWORD` or `..._DB_PASSWORD_FILE`. The service login falls back to `WF_DB_USER`; the others are required and a script refuses to run without them, so the service never holds the maintenance or owner login. Arguments and exit codes pass through; `wf-serve` and `wf-create-admin` keep stdin.

`wf-serve` execs Java, so a supervisor's SIGTERM starts the drain (readiness fails, then the service stops). The JVM exits with 143 after SIGTERM; tell systemd `SuccessExitStatus=143`, and keep its stop timeout longer than the drain wait.

## Web UI

The UI is a client of `/api` and runs in either of two ways:

- Embedded: `WF_UI_ENABLED=true` on the server; the UI is at `/ui` and calls the API in memory.
- Standalone: `java -jar target/wf-ui.jar serve` (from source, `clojure -M -m wf.ui.main`), on port 8090, with `WF_UI_CORE_URL` naming the server (`http://127.0.0.1:8080` by default in the `local` profile; required, and `https`, in `prod`). `clojure -T:build ui` builds the jar, which contains no database driver.

The theme switch keeps its choice in a cookie; the UTC time switch is kept in the browser.

A run's page offers what the caller may do to it: edit variables, suspend, activate, cancel, modify, migrate, and restart once it has ended. The run list offers the same for every run matching the filter, started as a batch on exactly the ids previewed. A modify, migrate or restart batch takes the runs of one definition version, so a mixed selection is previewed and started version by version. The migration preview checks every run previewed, 100 to a request and four requests at once. Object variables are edited as their serialized text, which is never deserialized; file and byte variables are replaced by upload.

Administration manages users, groups, memberships and access rules; the server decides what each user may see and change. A local user whose id matches an identity-provider user is refused at sign-in unless `:link-accounts?` is true in `:auth/oidc` (or `:auth/upstream`), which also merges the user's local group memberships with the token's groups.

The Reports pages (durations, backlog, flow heatmap, decisions, engine) show only what the caller may read, and figures about the past also need history read. Backlog and Engine refresh every 30 s while their tab is visible, whatever `WF_UI_POLL_SECONDS` says; the others reload on demand. Response times are in [PERFORMANCE.md](PERFORMANCE.md), Report pages.

### UI settings

The server's configuration has one UI key, `:ui {:enabled?}` (`WF_UI_ENABLED`, default false), which only says whether the server mounts the UI. Everything else is read by the UI itself, embedded or standalone, from two files with their own schemas. Both are validated at startup; an unknown key or bad value stops it, naming the path. `WF_PROFILE` applies as above.

`wf/ui/config.edn` (aero). `WF_UI_CONFIG` names a file whose keys are merged over the built-in ones.

| Variable | Key | Default | Applies to |
| --- | --- | --- | --- |
| `WF_UI_PUBLIC_URL` | `:public-url`, the origin browsers use (no path); required in `prod` | the request's address | both |
| `WF_UI_POLL_SECONDS` | `:poll-seconds`, how often a screen showing running work asks for changes, 1 to 3600 (Home uses six times this) | 5 | both |
| `WF_UI_MAX_UPLOAD_BYTES` | `:max-upload-bytes`, largest file the UI accepts for a variable, up to 104857600; the server's `WF_MAX_BINARY_BYTES` also applies | 10485760 | both |
| `WF_UI_TIMEOUT_MS` | `:timeout-ms`, limit on each call to the server | 30000 | standalone |
| `WF_UI_CORE_URL` | `:core-url` | see above | standalone |
| `WF_UI_BASE_PATH` | `:base-path`, prefix of every link, such as `/ui` | empty | standalone |
| `WF_UI_HTTP_HOST` | `:http :host` | `0.0.0.0` (`127.0.0.1` for local and test) | standalone |
| `WF_UI_HTTP_PORT` | `:http :port` | 8090 | standalone |
| none | `:http :adapter`, `:http :options` | `wf.http.jetty/start`, 32 KiB request and response headers | standalone |

The sign-in variables are listed under [Sign-in](#sign-in).

`ui.edn`: themes and branding. `WF_UI_THEME` names a file whose keys are merged over the built-in `wf/ui/ui.edn` (copper light, graphite dark). All keys are optional:

```clojure
{:name  "Acme Workflow"                        ; top menu and page titles
 :light {:accent "#92450f" :logo "logo.svg"}
 :dark  {:accent "#e07a45" :logo "logo-dark.svg"}}
```

The colour keys of `:light` and `:dark` are `:bg :surface :line :text :muted :accent :on-accent :bad :warn :good`, each `#rgb` or `#rrggbb`; whoever changes them is responsible for contrast. `:logo` is an SVG or PNG file, relative to `ui.edn`; without one a mark in the accent colour is shown. The files are read at startup, so restart to apply changes.

### Sign-in

Every page needs a sign-in; there is no local-account login, so a user made by `create-admin` cannot use the UI. The UI sends the signed-in user's token to `/api`, so the server must accept it: set `:auth/oidc` there (issuer, audience, `:user-claim`, `:groups-claim`) and `:group-map`, without which the token's groups are ignored. The first UI administrator comes from `:group-map`.

| Variable | Key | Default |
| --- | --- | --- |
| `WF_UI_AUTH_MODE` | `:auth :mode`, `oidc` or `gateway` | `oidc` |
| `WF_UI_OIDC_ISSUER` | `:auth :oidc :issuer` | required for `oidc`; `https` in `prod` |
| `WF_UI_OIDC_CLIENT_ID` | `:auth :oidc :client-id` | required for `oidc` |
| `WF_UI_OIDC_CLIENT_SECRET` (or `_FILE`) | `:auth :oidc :client-secret` | none (public client) |
| none | `:auth :oidc :scopes` | `openid profile offline_access` |
| none | `:auth :oidc :authorize-params`, extra sign-in parameters such as `audience` | `{}` |
| none | `:auth :oidc :algorithms`, `:clock-skew`, `:allow-private` (CIDRs) | as the server's `:auth/oidc` |
| `WF_UI_GATEWAY_HEADER` | `:auth :gateway :header` | `x-amzn-oidc-accesstoken` |
| `WF_UI_GATEWAY_LOGOUT_URL` | `:auth :gateway :logout-url` | none; `https` in `prod` |
| `WF_UI_SESSION_KEY` (or `_FILE`) | `:session :key`, 32 random bytes in base64 | required in `prod`; else a throwaway key |
| `WF_UI_SESSION_OLD_KEYS` (or `_FILE`) | `:session :old-keys`, separated by commas or spaces | none |
| `WF_UI_SESSION_IDLE_MINUTES` | `:session :idle-minutes` | 30 |
| `WF_UI_SESSION_MAX_HOURS` | `:session :max-hours` | 12 |

The embedded UI needs these too, and the server refuses to start with `:ui {:enabled? true}` when they are missing or invalid. In `prod`, `:public-url`, the issuer and the gateway logout URL must be `https` and the session key must be set.

`oidc`: the authorization code flow with PKCE. Register a client with redirect URI `<public-url><base>/auth/callback` and post-logout redirect URI `<public-url><base>/auth/signed-out`, where `<base>` is `/ui` embedded and `:base-path` standalone. The access token must be a JWT the server accepts. Without a refresh token (some providers need `offline_access` allowed for the client) the user signs in again when the access token expires.

`gateway`: a proxy such as an AWS ALB signs users in and adds a JWT to each request in the configured header. Forward `x-amzn-oidc-accesstoken`, not `x-amzn-oidc-data`, which the ALB signs with its own keys. The UI must be reachable only through the proxy. Signing out clears the UI's cookie and links to the logout URL.

Sessions are encrypted cookies (`HttpOnly`, `Secure`, `SameSite=Lax`, named `__Host-wf_session` behind `https`); the server keeps no session state, so a copied cookie works until it expires. Generate a key with `openssl rand -base64 32` and give every instance the same one. To rotate, move it to the old keys, set a new one, restart, and drop the old one after `:max-hours`. Large tokens split the cookie (up to 6 parts), so proxies in front must allow about 32 KiB of request and response headers. Over plain `http` some browsers (Safari) refuse `Secure` cookies, even on `localhost`.

Signing out clears the cookies and, in `oidc` mode, ends the provider session if it has an end-session endpoint (no `id_token_hint` is sent, so it may ask for confirmation). Refreshes are shared within one instance only. With several instances and a provider that rotates refresh tokens, use sticky sessions or a reuse grace period.

Unsafe requests need a CSRF token and an `Origin` equal to `:public-url`, so a proxy must not remove `Origin`. Every response carries a `Content-Security-Policy` (`default-src 'self'`), `nosniff`, `Referrer-Policy: same-origin` and, except for assets, `Cache-Control: private, no-store`. With an `https` `:public-url` they also carry `Strict-Transport-Security: max-age=31536000`.

### Server settings for the UI

Both modes need the server to accept the token the UI forwards, so it runs with `:auth/mode :direct` and `:auth/oidc`, in a `config.edn` of your own (see Configuration). `:upstream` mode cannot be used: the UI sends a token, not identity headers. The token's `iss` must equal `:issuer` and its `aud` must contain `:audience`; some providers add `aud` only when asked (`:authorize-params`) or configured, and AWS Cognito access tokens have none by default.

```clojure
:auth/oidc {:issuer       "https://id.example.com"
            :audience     "workflow"
            :user-claim   ["preferred_username"]
            :groups-claim ["groups"]
            :group-map    {"workflow-admins" "wf-admin", "workflow-ops" "wf-operator"}}
```

Standalone, `oidc`:

    WF_PROFILE=prod
    WF_UI_CORE_URL=https://wf-api.internal.example.com
    WF_UI_PUBLIC_URL=https://wf.example.com
    WF_UI_OIDC_ISSUER=https://id.example.com
    WF_UI_OIDC_CLIENT_ID=workflow-ui
    WF_UI_OIDC_CLIENT_SECRET_FILE=/run/secrets/ui_client_secret
    WF_UI_SESSION_KEY_FILE=/run/secrets/ui_session_key

Embedded, set `WF_UI_ENABLED=true` on the server and the same variables without `WF_UI_CORE_URL`.

### Gateway setup

1. Configure the proxy to authenticate every request to the UI against your provider and to add the access token, a JWT, in `WF_UI_GATEWAY_HEADER`. It should remove or overwrite that header on incoming requests.
2. Allow only the proxy to reach the UI port (security group or firewall), and keep the `Origin` header.
3. Allow request and response headers of about 32 KiB.
4. Set `WF_UI_AUTH_MODE=gateway`, `WF_UI_PUBLIC_URL`, `WF_UI_SESSION_KEY` and, to offer a full sign-out, `WF_UI_GATEWAY_LOGOUT_URL`. No OIDC variables are needed on the UI.
5. Give the server the `:auth/oidc` settings above, matching the token the proxy adds.

With an AWS ALB, use an HTTPS listener with an `authenticate-oidc` (or `authenticate-cognito`) action before forwarding to the UI's target group, and health-check `<base>/auth/signed-out`, which needs no token.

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
| `WF_COMPAT_API` | `:http :compat?` | false |
| `WF_UI_ENABLED` | `:ui :enabled?`, mount the web UI (see Web UI) | false |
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
| `:telemetry :otel` | `{:enabled? (WF_OTEL_ENABLED) :endpoint (WF_OTEL_ENDPOINT) :headers {..} :resource {..} :interval-ms 10000 :timeout-ms 10000 :max-attempts 3 :retry-backoff-ms 500 :sample-ms :slow-every}`; see Metrics | off |

Keep `:connectors :http :timeout-ms` well under `:jobs :lock-ms`. Outside the local and test profiles a connector refuses any host that resolves to a loopback, private, link-local (cloud metadata), shared or reserved address, checked once per hop on the address that is then connected to; list internal services models may call in `:allow-private`. Also set `:allowed-hosts` in production when the models' destinations are known, because without it a deployed model can call any public host (SECURITY-REVIEW.md, finding 6).

Outbound requests (connector and OIDC fetches) use their own minimal HTTP/1.1 client: no proxy support (`HTTP_PROXY` and similar are ignored, so connectors cannot reach hosts that are only reachable through a proxy), one connection per request (no keep-alive or pooling), identity encoding only (a response with any other `Content-Encoding` fails), and only GET, HEAD, POST, PUT, PATCH, DELETE and OPTIONS. `:timeout-ms` is one deadline for the lookup, connect, TLS handshake, request write and response. `:allow-private` entries shaped like an IP or CIDR are validated at startup (address and prefix length).

A runaway expression cannot be killed in the JVM. It is interrupted at its deadline; one that ignores that (FEEL) stays "stuck" on its pool thread. Watch `wf.eval.stuck` (Prometheus `wf_eval_stuck`; see Metrics): above zero means a model has a runaway expression (it is refused for a minute after each timeout), and at `:max-stuck` all expression evaluation fails with incidents until the stuck ones end or the node restarts.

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

The metrics `wf.seal.age` and `wf.seal.anchor.lag` show seal age and anchor lag; alert when `wf.seal.oldest.unsealed.age` (Prometheus `wf_seal_oldest_unsealed_age_seconds`) passes about 2 minutes. A transaction held open delays sealing for everyone (D6.5).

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
| `GET /api/status/seals[?verify=true&stream=<uuid>]` | `system/read` | Seal status and, on request, a verification |
| `GET /api/status/import` | `system/read` | Import progress |
| `GET /api/status/cleanup` | authenticated | History cleanup state: enabled, window, last run |

The service has no Prometheus endpoint; metrics are exported as OTLP (next section). `/engine-rest/metrics` is Camunda's metrics API (needs `WF_COMPAT_API=true`).

Logs are JSON through mu-log, SLF4J and Logback, with run, definition, step and operation ids as context. A logged exception shows its class, message, top stack frames and causes, and only the keys of its `ex-info` data, never the values (request and variable content). On shutdown readiness fails first and waiting long polls are answered with empty lists so that workers reconnect elsewhere.

## Metrics

Metrics are `:wf/metric` mu-log events (`:metric`, `:value`, `:attrs`). A separate publisher, started only when `:telemetry :otel :enabled?` is true, aggregates them in memory and exports them as OTLP/HTTP with a JSON body to `:endpoint`; the Logback publisher ignores them. The service has its own small encoder and exporter on the JDK HTTP client and does not depend on the OpenTelemetry SDK. With telemetry off an emission costs one volatile read. A gauge probe thread samples the database and pool every `:sample-ms` (30 s; the slower probes for history, partitions and import every `:slow-every` samples, default 10). Probes are independent: one failing probe is logged and skipped.

    WF_OTEL_ENABLED=true
    WF_OTEL_ENDPOINT=http://collector:4318     # OTLP/HTTP JSON; /v1/metrics is added if missing (gRPC and protobuf are not supported)
    # :headers {"authorization" "Bearer ..."} (values are redacted in the logged config and never logged by the exporter)
    # :resource {"service.name" "wf" "service.instance.id" "node-1"}  set a distinct instance id per node
    # :interval-ms 10000  :timeout-ms 10000 (per request)  :max-attempts 3  :retry-backoff-ms 500 (doubles, capped at 5 s)

The exporter POSTs an `ExportMetricsServiceRequest` in the OTLP JSON encoding to `{endpoint}/v1/metrics` with `Content-Type: application/json`, plus the configured headers. Counters and histograms are cumulative since the service started (cumulative temporality; the start time is fixed per process), gauges are the last value per attribute set, and every export repeats the full state, so a missed export loses nothing. Nothing is sent while no metric has been emitted. A request is retried (up to `:max-attempts`, exponential backoff) on a network error, timeout or HTTP 408, 429, 500, 502, 503 or 504; other statuses, and exhausted retries, drop that export with a warning (`:wf.telemetry.otlp/export-dropped`: host and port, attempts, reason; no URL path, userinfo or headers) and count it in `wf.telemetry.export.failures`. There is no queue, so memory stays bounded and the engine never waits on the collector. On shutdown the exporter stops and sends one final export. `https` endpoints use the JVM default trust store (use `-Djavax.net.ssl.trustStore` for a private CA); redirects are not followed.

The collector is usually on a private address. The telemetry endpoint is the operator's own setting and is not subject to the connector private-address block (`:connectors :http`), which governs only addresses that models call. Do not point it at anything the models should not reach; changing it needs access to the service configuration.

For Prometheus, run an OpenTelemetry Collector with an OTLP receiver on HTTP and the Prometheus exporter (or remote write) and scrape that. A minimal collector configuration:

    receivers:
      otlp:
        protocols:
          http:
            endpoint: 0.0.0.0:4318
    exporters:
      prometheus:
        endpoint: 0.0.0.0:9464
    service:
      pipelines:
        metrics:
          receivers: [otlp]
          exporters: [prometheus]

Prometheus then scrapes `collector:9464`. The collector maps names: dots become underscores; the unit adds a suffix (`ms` becomes `_milliseconds`, `s` becomes `_seconds`; units in braces such as `{job}` and the empty unit add none); counters get `_total`; histograms become `_bucket`, `_sum` and `_count`. So `wf.seal.oldest.unsealed.age` (s) is `wf_seal_oldest_unsealed_age_seconds`, `wf.job.retries` is `wf_job_retries_total` and `wf.command.duration` (ms) is `wf_command_duration_milliseconds_bucket`.

| Metric | Kind, unit | Attributes | Meaning |
| --- | --- | --- | --- |
| `wf.command.duration` | histogram, ms | `command`, `outcome` (`ok`, `error`) | One command in its transaction |
| `wf.job.acquisition.lag` | histogram, ms | `kind` | From a job being due (or created) to a node locking it |
| `wf.job.queue.depth` | gauge | `kind` | Due, unlocked jobs |
| `wf.job.queue.oldest.age` | gauge, s | | Oldest due, unlocked job |
| `wf.telemetry.export.failures` | counter | | Metric exports dropped after all attempts failed (the exporter's own health) |
| `wf.job.retries` | counter | | Failed attempts that will be retried (job executor failures; external task failures with retries left) |
| `wf.task.queue.depth` | gauge | `topic` | External tasks available |
| `wf.incidents.raised` | counter | `type` | Incidents raised |
| `wf.incidents.open` | gauge | | Open incidents |
| `wf.db.pool.connections` | gauge | `state` (`active`, `idle`, `max`) | Pool use of this node |
| `wf.db.pool.pending` | gauge | | Threads waiting for a connection |
| `wf.longpoll.waiters` | gauge | | Fetches waiting on this node |
| `wf.seal.last.id` | gauge | | Latest seal id |
| `wf.seal.age` | gauge, s | | Age of the latest seal |
| `wf.seal.unsealed.events` | gauge | | Events not yet sealed |
| `wf.seal.oldest.unsealed.age` | gauge, s | | Commit to seal delay |
| `wf.seal.anchor.lag` | gauge | | Seals not yet anchored |
| `wf.seal.anchor.errors` | counter | | Failed anchor writes |
| `wf.seal.runs` | counter | `result` | Sealing passes |
| `wf.audit.verify.ok` | gauge | | 1 when the last verification was clean |
| `wf.audit.verify.errors` | gauge | | Errors in the last verification |
| `wf.eval.active` | gauge | | Evaluations running |
| `wf.eval.queued` | gauge | | Evaluations waiting for a thread |
| `wf.eval.stuck` | gauge | | Timed-out evaluations still running |
| `wf.eval.timeouts` | counter | | Evaluations over their time limit |
| `wf.eval.rejected` | counter | | Evaluations refused (pool full, suspended, quarantined) |
| `wf.history.deletions.waiting` | gauge | | Erasures and purges not yet carried out |
| `wf.history.due` | gauge | | Run trees past their removal time |
| `wf.partitions.available` | gauge | | Months from now with event partitions (PostgreSQL only; H2 reports nothing) |
| `wf.import.items` | gauge | `kind`, `status` | Import items |
| `wf.import.history.rows` | gauge | | History rows imported |

Gauges are per node: aggregate with `max`, `min` or `sum` as fits (the shipped rules do). Counters count what this node saw; sum across nodes. Seal and verification gauges come from the sealer node only. `wf.job.retries` counts retries of external task and job executor failures, not those of start and batch definition-stream jobs.

**Dashboards and alerts.** `ops/grafana-dashboard.json` (import into Grafana with a Prometheus data source) and `ops/alerts.yml` (Prometheus rule file) use the Prometheus names above. They have not been loaded into Grafana or checked with `promtool`; check them against your collector's naming first. Alert thresholds:

| Alert | Condition | Action |
| --- | --- | --- |
| WfSealingLate | `wf_seal_oldest_unsealed_age_seconds` over 120 for 5 m | Long transaction, stopped sealer node or unreachable anchor |
| WfAnchorBehind | `wf_seal_anchor_lag` over 3, or any `wf_seal_anchor_errors_total` in 10 m | Fix anchor storage |
| WfVerifyFailing | `wf_audit_verify_ok` 0 or `wf_audit_verify_errors` above 0 | Treat as tamper evidence until explained |
| WfEvaluationStuck | `wf_eval_stuck` above 0 for 5 m | Find the runaway expression; restart the node if needed |
| WfEvaluationRejecting | any `wf_eval_rejected_total` increase for 10 m | Pool full or quarantined |
| WfJobBacklog | `wf_job_queue_oldest_age_seconds` over 300 for 10 m | Executor stopped, pool exhausted or a lock leak |
| WfJobAcquisitionSlow | p95 of `wf_job_acquisition_lag_milliseconds` over 5 s | Raise `:jobs :concurrency` or add nodes |
| WfCommandSlow | p95 of `wf_command_duration_milliseconds` over 1 s | Database or lock contention |
| WfCommandErrors | error outcomes over 5 percent of commands | Check logs |
| WfPoolSaturated | `wf_db_pool_pending` above 0 for 5 m | Raise `WF_DB_POOL_SIZE` |
| WfIncidentsRising | over 10 incidents raised in 15 m | Check the failing model or service |
| WfPartitionsLow | `wf_partitions_available` under 2 for 1 h | Partition creation is failing |
| WfHistoryDeletionsStuck | `wf_history_deletions_waiting` above 0 for a day | Run `clean` as `wf_maintenance` |
| WfNodeSilent | `wf_db_pool_connections` absent for 5 m | Node down or export broken |

**Dependencies and testing.** None added: the encoder (`wf.telemetry.otlp`) uses the JSON library and JDK HTTP client already present. Tested against hand-written expected JSON for each metric kind (`wf.telemetry.otlp-test`) and an in-JVM HTTP receiver (`wf.telemetry.otlp-export-test`: path, headers, content type, cumulative values over several intervals, retry, drop and recovery, unreachable endpoint, flush on close). **Not tested against a real OpenTelemetry Collector or Prometheus.** To verify interoperability, save the collector configuration above as `otel.yaml` and run (needs a download of the image):

    docker run --rm -p 4318:4318 -p 9464:9464 -v "$PWD/otel.yaml:/etc/otelcol-contrib/config.yaml" otel/opentelemetry-collector-contrib:latest

then start the service with `WF_OTEL_ENABLED=true WF_OTEL_ENDPOINT=http://localhost:4318`, do some work and check `curl localhost:9464/metrics` for `wf_command_duration_milliseconds_bucket` and `wf_job_retries_total`; a rejected request shows in the collector log and as `wf.telemetry.export.failures`.

## Backup and restore

The database is the only state; events are the truth and every other table can be rebuilt from them. Back up with `pg_dump -Fc` (consistent snapshot, nodes may keep running) and, separately, the roles (`pg_dumpall --roles-only`; roles and their memberships are cluster-level and the dump does not contain them), the seal anchor file and the `:archive :dir` exports. For continuous protection use PostgreSQL base backups with WAL archiving instead; the steps below then apply to the restored cluster.

**Restore procedure** (rehearsed in `wf.service.backup-drill-test`: dump, restore into a fresh PostgreSQL 16 container, verify, rebuild):

1. Create the roles first (`psql -f roles.sql`), then `pg_restore` the dump as the superuser, so ownership and grants come back unchanged. Migrations and grants come back with the dump; do not run `migrate-db` before restoring.
2. Restore the anchor file from the same time as the backup if you need a verification of that point. With the current anchor file, a restored database that is behind it reports `:seal-missing` for every seal the backup lacks. That finding is the measure of lost work (RPO) and not a sign of tampering, as long as the seals the backup does contain still match the anchor.
3. Run `wf verify` (against the anchor), then `wf archive --list` and `wf verify --export yyyy-mm` for each archived month.
4. Optionally run `wf rebuild` with every node stopped to recreate the derived tables from the events; the drill checks that the rebuilt tables equal the restored ones. Needed only if the dump was of events only or the derived tables look wrong.
5. Start the nodes. Jobs and timers due while the service was down run at once; long-poll workers reconnect on their own. Locks held in the dump expire after their lock time.

**Archive interplay.** `archive --drop` leaves the export in `:archive :dir` as the only copy of that month, so the export directory belongs in the backup set and must be copied at least as often as it changes. A restored database whose archived month is dropped can attach it again with `archive --restore --period yyyy-mm`, which loads the month from the export when its tables are gone (checked in the drill; verify is clean afterwards and rebuild is stable). A database backup taken before an `archive --drop` still contains the tables; one taken after it needs the export. Do not mix an old dump with a newer export directory for the same month without running `archive --list` first.

**Assumptions.** RPO equals the backup interval for `pg_dump`, or the WAL archive delay with continuous archiving, plus nothing for the service, since every commit is durable at once. Seals add a detection window: events newer than the last anchored seal (normally under two minutes) are covered by the database's own integrity but not yet by the anchor. RTO is the restore time of the database plus verification; verification and rebuild read all events, so on a large database they take about as long as a full scan; skip `rebuild` for a full dump, and run `verify --from-seal n` to check only the recent part first. The drill's own timings (a small database) say little about size; measure with your data.

## Rolling upgrade behind a load balancer

Several nodes may share one database; the sealer signs on one at a time and a node that is down only stops being a target. A rolling upgrade is a restart of one node after another. The drill `wf.service.rolling-upgrade-test` runs two nodes on PostgreSQL behind a small in-JVM balancer (raw sockets, health check on `/api/status/ready`, idle timeout, optional disconnect propagation) with two starters and four workers going continuously. Results:

- **Graceful restart.** With the drain order below, no request failed over a rolling restart of both nodes, no started instance was lost, none finished its task twice, and every task was done once. Order: readiness fails (503), wait for the balancer to notice (several health check intervals), then stop; waiting long polls are answered with empty lists and workers reconnect to the other node. The drill waits 400 ms with a 100 ms check; set the wait to at least two check intervals plus the check timeout.
- **Abrupt restart** (the process killed without failing readiness): in the drill one request failed, a completion in flight, and the instance and task states stayed correct. A fetch whose response was lost stays locked until its `lockDuration` ends; no work is lost or run twice because completion needs the lock. Workers should retry on connection errors and treat an error on `complete` as "the task may be handed out again".
- **Long polls.** `fetchAndLock` waits up to `asyncResponseTimeout` (at most 30 minutes) and answers in 250 ms steps or on a database notification. A balancer idle timeout shorter than the poll cuts the client off with its own error (504 in the drill) while the backend carries on; tasks can be locked for a client that is no longer there. Set the balancer's idle timeout above the longest `asyncResponseTimeout` (balancer defaults of about a minute are too short for long polls; check your product's setting), or keep worker polls below it.
- **Client disconnects.** The service sees a closed client connection during a long poll, stops waiting and locks nothing. A claim made at the very moment the client leaves is now released at once (fixed here: `fetch-and-lock` rechecks after claiming and unlocks). That needs the balancer to close its backend connection when the client closes; otherwise the service cannot know. Without propagation the drill shows the worst case: a task claimed for a gone client is locked until its `lockDuration` ends, then handed out again. Use short lock durations for long-polling workers and enable the balancer's client-abort propagation where it has a setting; the drill used only a purpose-built balancer, so check this for your product (for example by cancelling a long poll and watching `wf.longpoll.waiters`).
- **Needed configuration:** health check on `/api/status/ready`; deregistration delay at least as long as the drain wait and the longest in-flight request; balancer idle timeout above the longest poll; one distinct `service.instance.id` per node for metrics; `:jobs :lock-ms` longer than the longest job and shorter than the time you accept for a dead node's work to wait.
- Migrations run at start of the first new node under an advisory lock. Make a migration compatible with the previous version's code (add before use) if old and new nodes run together; this service's migrations so far only add.

## Load balancer and limits

- The load balancer idle timeout must exceed the longest `asyncResponseTimeout` workers use (up to 30 minutes); the service's own idle timeout must exceed the balancer's. See the previous section for the measured effects.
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
| UI: "The form has expired" | The session changed under the page: signed in again elsewhere, or two UIs on one host name (cookies ignore the port). Give each UI its own host name and reload |
| UI: sign-in loops or "not accepted" by the API | The server's `:audience`, `:issuer` or `:user-claim` does not match the token, or the UI's cookie headers are cut by a proxy (32 KiB) |
| UI: pages stop updating | A hidden tab does not poll; only screens showing unfinished work do |
| Jobs stuck | Check `:jobs :enabled?`, and that no lock outlives `:jobs :lock-ms`; a dead node's jobs become claimable when their lock expires |
| Slow history queries across many months | See PERFORMANCE.md; archive old months |
