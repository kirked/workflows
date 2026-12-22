# Security review

Phase 12 review of the code in this repository, done by reading the code and probing a running local service (H2, `local` profile). Severity is the review's judgement for a deployment as described in DESIGN section 9 (private network, TLS at the load balancer). Status is `fixed` (with a test), `open` (to do) or `accepted` (a deliberate trade-off, documented).

## Findings

| # | Area | Finding | Severity | Status |
| --- | --- | --- | --- | --- |
| 1 | Request size | No limit on request bodies: JSON and EDN bodies were read whole, and multipart uploads were held in memory. One large request could exhaust the heap | High | fixed: `wf.http.limits`, `:http :max-body-bytes` (default 50 MiB, `WF_MAX_BODY_BYTES`); 413 on both APIs for declared and undeclared (chunked) lengths. Tests: `limits_test`, `routes_test/hardening` |
| 2 | Outbound calls | The `http-connector` read any response in full | Medium | fixed: `:connectors :http :max-response-bytes` (default 10 MiB); the call fails when exceeded. Test: `connectors_test/response-size-limit` |
| 3 | Logging | The startup config log could show the password inside `:db/url` and Jetty keystore or truststore passwords in `:http :options` | Medium | fixed: `wf.config/redact` covers them. Test: `config_test/redaction` |
| 4 | Downloads | Diagram and deployment-resource downloads put the stored name and media type into headers unsanitised (header quoting) and lacked the sandbox policy that file downloads have | Medium | fixed: they use `wf.http.download/response` (attachment, `nosniff`, `Content-Security-Policy: sandbox`, sanitised filename and media type) |
| 5 | Headers | `X-Content-Type-Options` was set on downloads only | Low | fixed: set on every response (`routes_test/hardening`) |
| 6 | Outbound calls | A deployed model could call any host, including private addresses and cloud metadata endpoints, and DNS rebinding defeated the name-based allowlist | High where untrusted users can deploy | fixed: `:connectors :http :block-private?` (default on outside the local and test profiles) refuses hosts with any loopback, private, link-local, shared or reserved address (also IPv6 forms embedding one); the host is resolved once per hop and the connection goes to the checked address with Host and SNI kept; redirects are re-checked and capped (`:max-redirects`); `:allow-private` exempts names, IPs and CIDRs. `:allowed-hosts` remains a by-name check. Tests: `connectors_test` (`blocked-ranges`, `private-addresses-are-blocked-by-default`, `resolves-once-and-connects-to-the-checked-address`, `each-redirect-hop-is-resolved-and-checked`, `wire-format`). Follow-up review fixes in `wf.http.outbound`, also fixed: the method is a token on an allowlist (no request-line injection; the connector rejects others); one deadline now covers lookup, connect, TLS and writes (a watchdog closes the socket) as well as reads; a stream ending mid-line or before the blank line fails; non-identity `Content-Encoding` fails; chunk sizes and the CRLF after each chunk are validated; Teredo (2001::/32), NAT64 local-use (64:ff9b:1::/48) and 192.88.99.0/24 are blocked; `:allow-private` and `:jwks-allow-private` CIDRs are validated at config time; an unparseable URL host fails as a normal outbound failure. Tests: `outbound_test`, `config_test` (`allow-private-validation`). Residual: with `:block-private? false` or the local profile nothing is blocked, and deployment rights still equal outbound access to public hosts (DESIGN 9.3) |
| 7 | Expressions | Evaluation timeouts were cooperative: abandoned threads accumulated without bound, so anyone with deployment rights could cause denial of service | Medium | partly fixed: the in-process pool is bounded (`:evaluation`), a timed-out evaluation is interrupted, an expression that timed out is quarantined, and at `:max-stuck` stuck evaluations all evaluation is refused; JUEL (including regex matching) honours the interrupt; metrics `wf.eval.*` (OpenTelemetry). Tests: `lang_pool_test`. Not fixed: a runaway FEEL evaluation cannot be killed in the JVM and holds its thread (and a core) until it ends or the node restarts; the isolated worker of DESIGN 4.5 (kill, no secrets, no network, memory limit) is not built |
| 8 | Rate limiting | No request rate limit. Basic accounts lock after 10 failures, which an attacker can also use to lock a victim out (Camunda behaves the same) | Medium | accepted: put a gateway or the load balancer in front; an administrator unlocks with `user/unlock` |
| 9 | Seals | The `:file` anchor is written by the service, so a compromised service can rewrite it. The private key is held in process memory (no KMS or HSM) | Medium | accepted: keep the anchor on append-only or object-lock storage and the key in a secrets manager (DESIGN Q4) |
| 10 | CLI | `wf import ... --source-password-file` and `WF_IMPORT_SOURCE_PASSWORD` keep the password off the command line; the preflight accepts `--password`, visible in the process list | Low | accepted: use the environment variable `WF_PREFLIGHT_PASSWORD` |
| 11 | Authorization | `/api/status/cleanup` and several compatible-API routes that mirror Camunda (some history, cleanup, comment and attachment routes, identity password policy, tenant stubs) require authentication only | Low | accepted: parity with Camunda, no sensitive data |
| 12 | Compatible API | `maxResults` has no upper bound on compatible list routes (as in Camunda); the native API caps `limit` at 1000 | Low | accepted |
| 13 | Authorization | `:authorization/enabled false` turns every rule check off, for any authenticated user | Info | accepted: documented switch, default on |
| 14 | OIDC | Discovery and JWKS fetches had no size cap or redirect restriction | Low | fixed: fetches use `wf.http.outbound` with a 1 MiB cap, a 5 s deadline and no redirects (the hardening listed under finding 6 applies: whole-exchange deadline, strict framing, validated `:jwks-allow-private`); a `jwks_uri` may not downgrade https, and on a host other than the issuer's it may not resolve to a private address unless `:jwks-allow-private` covers it; the prod profile already requires an https issuer. Tests: `jwks_test` |
| 15 | Logging | The `::unhandled-error` log entry (and every logged exception) rendered the exception through `toString`, which includes `ex-info` data | Low | fixed: `wf.log/describe-throwable` logs class, message, stack and causes, with only the keys of `ex-data`. Test: `log_test/exceptions-do-not-log-data-values`. Messages are still logged as written |
| 16 | Operations | The `rebuild` subcommand was not implemented (exited 2) | Info | fixed: `wf rebuild [--stream id \| --root id] [--force]` (OPERATIONS.md). Tests: `rebuild_test` on H2 and PostgreSQL |
| 17 | Documentation | DESIGN 10 says `X-Forwarded-*` headers are honoured from trusted proxies; the code does not read them at all, so nothing can be spoofed through them | Info | fixed: DESIGN section 10 corrected |

## Checked, no issue found

- **XML.** BPMN and DMN go through the StAX parser in `wf.xml`: any DOCTYPE, DTD or entity is refused, with limits of 8 MB, depth 100 and 500000 nodes. Probes (billion laughs, external entity, depth 101) were rejected. Spin XML (`wf.el.spin`) refuses DOCTYPE too. Request bodies are capped (finding 1) and a 57 MB model is refused.
- **Expressions.** JUEL is interpreted over parsed data with a method allowlist; `getClass`, `hashCode`, `java` and `System` access were refused. FEEL has external functions disabled and a deployment-time check. Other languages are disabled unless a plugin is configured (a language that runs code is an explicit operator decision).
- **Authentication.** JWT: asymmetric algorithms only, `alg` and `kty` checked, issuer, audience, expiry and not-before enforced, `crit` refused, key by `kid`. Upstream mode refuses to start without a shared-secret header or trusted proxies, strips the identity headers it does not trust and compares the secret in constant time. Passwords use bcrypt with SHA-512 through buddy; an unknown or locked account still pays for a hash (no timing oracle); lockout is serialised per account; Camunda hashes are upgraded on first login. The Basic cache holds an HMAC digest, expires in 30 s and is checked against the account revision.
- **Authorization.** Every route of both APIs has an entry in the policy map in `wf.http.authz`; a missing entry is denied, and `every-route-has-an-entry` fails when a route lacks one. Native lists and reads go through `authz/scoped`, which applies rules in SQL, and throw if an entity has no mapping. Escalation paths (user, group, membership and rule commands) need `wf-admin`-level permissions. `/api/runs/{id}/events` needs run and history read, which equals variable read, so it exposes nothing more.
- **SQL.** All values are bound parameters. Identifiers (sort columns, filters, tables) come only from registries, never from input. Probes with injection text in `sortBy`, filters, `limit` and `after` returned 400 or 404. The import source uses operator-supplied `--schema` and `--prefix`, which is operator input, and opens the source read-only.
- **Downloads and files.** File responses are attachments with `nosniff` and a sandbox policy, the filename is sanitised, and the media type is validated. Sizes are limited by `:variables :max-binary-bytes` (413).
- **Errors.** Unexpected exceptions answer `Internal error` with no detail; validation errors name only the request.
- **Other.** EDN is read with `edn/read-string` (no code execution); Java serialization is never used or accepted; there is no CORS middleware (same-origin only); `X-Forwarded-*` is unused.
- **Hash chain and seals.** Prod refuses a development key or a non-file anchor; keys rotate through `:trusted-keys` or `:trusted-keys-dir`; the service role cannot update or delete events (DB roles in STORAGE.md).

## Dependency and licence scan

- `clojure -T:build licences/check`: 108 libraries checked, 0 unapproved (no OpenTelemetry dependencies: metrics are exported by the service's own OTLP/HTTP JSON encoder on the JDK HTTP client, so the SDK, its exporters and their transitive modules are not in the jar). The telemetry endpoint is operator configuration and deliberately exempt from the connector private-address block; the exporter follows no redirects, logs no headers, path or userinfo, and has no unbounded queue.
- **No vulnerability scan was run.** None of osv-scanner, OWASP dependency-check, grype or trivy is installed, and downloading one or its vulnerability database needs approval that was not given. To scan, run one of these in CI:
  - `osv-scanner --lockfile=deps.edn` (needs the tool and network access to the OSV database), or
  - OWASP dependency-check (`dependency-check --scan target/wf.jar`; needs the tool and the NVD database).
- Resolved versions worth a manual look until a scan runs (from `clojure -X:deps list`): Bouncy Castle 1.78.1, jackson-core 2.17.0 (with tools.jackson 3.0.1 and annotations 2.20 alongside), commons-fileupload2-core 2.0.0-M5, PostgreSQL JDBC 42.7.15, Jetty 12.1.14, ring 1.15.6, logback 1.6.8, FEEL engine 1.19.3, hato 1.0.0.

## Fixed in this review: files

`src/wf/http/limits.clj` (new), `routes.clj`, `errors.clj`, `native.clj`, `definitions.clj`, `decisions.clj`, `deployments.clj`, `src/wf/connectors.clj`, `src/wf/config.clj`, `src/wf/schema/config.clj`, `src/wf/system.clj`, `resources/config.edn`.

Follow-up fixes (findings 6, 7, 14, 15, 16): `src/wf/http/outbound.clj` (new), `src/wf/connectors.clj`, `src/wf/auth/jwks.clj`, `src/wf/auth/core.clj`, `src/wf/log.clj`, `src/wf/lang.clj`, `src/wf/el/eval.clj`, `src/wf/projection.clj`, `src/wf/http/seals.clj`, `src/wf/system.clj`, `src/wf/schema/config.clj`, `resources/config.edn`, `resources/sql/*/projection.sql`.

## Web UI

Review of `ui/` (UI-IMPL Phase 8), by reading the code and the `ui` tests, with browser checks in one Chromium-based browser. Severity and status as above. No high finding.

| # | Area | Finding | Severity | Status |
| --- | --- | --- | --- | --- |
| U1 | Headers | The UI sent no `Strict-Transport-Security` | Medium | fixed: sent when `:public-url` is https (required in `prod`). Test: `auth_test/https-only-gets-hsts` |
| U2 | Errors | A read refused or failed inside a posting route answered 500 and logged the core's answer | Low | fixed: the matching error page. Test: `handler_test/a-read-that-fails-in-an-action` |
| U3 | Authorization | Unlock was offered to users who are not administrators, and group retry answered 200 "no open incidents" to users without retry permission. The core refused the action either way | Low | fixed: the button needs `wf-admin`; group retry answers 403. Test: `admin_test` |
| U4 | Sessions | Sessions are sealed cookies with no server state, so sign-out cannot revoke a copied cookie; it works until the idle or absolute limit (30 minutes, 12 hours) | Medium | accepted by the project owner, 2026-12-22; not fixed: deliberate (UI-DESIGN.md, sessions). Cookies are `HttpOnly`, `Secure` and `__Host-` over https; changing `WF_UI_SESSION_KEY` without `WF_UI_SESSION_OLD_KEYS` ends every session |
| U5 | OIDC | No `id_token_hint` at sign-out (the ID token is not kept); a provider may ask the user to confirm, or not return them | Low | accepted |
| U6 | OIDC | Refresh is single-flight per instance. With several instances and a provider that rotates refresh tokens, two instances can use one token and the user is signed out | Low | accepted: use sticky sessions or a rotation grace period at the provider |
| U7 | Cookies | Cookies are scoped to a host, not a port: two UIs (or other applications) on one host name can overwrite each other's session, seen as "The form has expired". A sealed cookie from another key is refused | Low | accepted: one host name per UI (OPERATIONS.md, Troubleshooting) |
| U8 | Cookies | The theme cookie (`wf_theme`, light or dark) is not `Secure` | Info | accepted: a preference only |
| U9 | Logging | The standalone UI logs exceptions with their `ex-data` (finding 15 covers the server only). No secret was found in any | Low | accepted |
| U10 | Rate limiting | No limit on sign-in attempts or polling; while the provider is down each `/auth/login` retries discovery | Low | accepted: as finding 8 |

### Checked, no issue found

- **CSRF.** Every unsafe request needs the UI's own `Origin` and the session's token, compared in constant time, before any route. No `GET` changes state.
- **CSP.** `default-src 'self'`, no inline script or style, `form-action 'self'`, `frame-ancestors 'none'`, `base-uri 'none'`; htmx evaluation features are unused.
- **Gateway.** The UI forwards the token and the core verifies it; a client that sends the header itself gains nothing without a valid token. Changes re-check who the token names, and another user starts a new session.
- **OIDC.** Code flow with PKCE S256, `state` bound to a login cookie, `nonce`, issuer and audience checked; provider calls go through `wf.http.outbound` with size and time limits and no redirects; `https` cannot be downgraded.
- **Open redirect.** Return targets must be paths inside the UI (`local-target`).
- **XSS.** Hiccup escapes every value, variable values and BPMN names included. The only raw markup is the diagram SVG, built with the same escaping. Theme logos are served with a `sandbox` policy.
- **`ui.edn`.** Closed maps and anchored colour patterns, so nothing reaches the stylesheet but hex colours; the name is escaped. The logo path is operator input.
- **Body limits.** Forms are read up to 64 KiB (450 KB for paths ending `/bulk`), else 413.
- **Caching.** Pages are `private, no-store`. The diagram cache is keyed by definition id and used only after the core has shown that caller the definition.
- **Downloads.** File variables pass the core's attachment, `nosniff` and sandbox headers through.
- **Embedded mode.** The UI forwards only `accept`, `content-type` and `authorization` to the server's handler, so no identity header can be injected.
- **Dependencies.** No vulnerability scan was run here either; vendored htmx 4.0.2 needs adding to whatever scan is used.
