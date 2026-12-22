# Web UI: Implementation Plan

How we build [UI-DESIGN.md](UI-DESIGN.md); "U5" below means its section 5.

## 1. Approach

- Each phase ends with something that runs and has exit criteria.
- A phase is finished when its tests pass on H2 and PostgreSQL, lint, format and licence checks pass, and its documentation is updated.
- Core changes are native `/api` additions; `wf.http.native-coverage-test` and `GET /api/schema` stay correct.

| Milestone | After phase | What works |
| --- | --- | --- |
| U-M1: Signed in | 3 | Both modes start; sign-in, theme and layouts work |
| U-M2: Read only | 4 | Find a run and see where it is |
| U-M3: Operate | 6 | Triage and repair |
| U-M4: Release | 8 | Administration, hardening, documentation |

| Phase | Needs |
| --- | --- |
| 1, 2 | Nothing; they can run in parallel |
| 3 | 2, and `/api/me` (1a) |
| 4 | 3, 1a, and run search and trends (1b) |
| 5 | 4, and incident groups (1b) |
| 6 | 5, and the migration plan (1b) |
| 7 | 3 |
| 8 | 6, 7 |

## 2. Layout

```
ui/src/wf/ui/
  main.clj          standalone entry point
  config.clj        Malli schema, aero
  theme.clj         ui.edn: schema, merge, stylesheet
  system.clj        mount states (standalone only)
  handler.clj       (handler deps): reitit routes, middleware
  api.clj           the api function: http and in-memory
  auth/             oidc, gateway
  session.clj       encrypted cookie, refresh
  security.clj      CSRF, headers
  render/           hiccup to response, fragments, caching
  views/            one namespace per screen
  svg/              diagrams and charts
ui/resources/wf/ui/
  public/           htmx.min.js, app.css, app.js
  config.edn        UI settings
  ui.edn            themes and branding
test/ui/            unit and end-to-end
```

- `deps.edn`: add `hiccup/hiccup` (2.x, EPL 1.0); `ui/src` and `ui/resources` join the paths.
- `build.clj`: `ui` builds `target/wf-ui.jar` from `ui/` plus the leaf namespaces, and fails if it contains a JDBC driver.
- Leaf namespaces the UI may require: `wf.id`, `wf.authz`, `wf.authz.mapping`, `wf.auth.jwt`, `wf.auth.jwks`, `wf.http.outbound`, `wf.http.jetty`. A test walks the `ns` forms and fails on any other `wf.*`.
- htmx 4.0.2 (0BSD) is vendored with its version and hash recorded, and added to the third-party notices.
- CI: `tests.edn` gets a `:ui` suite; lint and format include `ui/src`.

## 3. Phases

### Phase 1: Core API

**1a. Identity and diagrams**

| Item | Detail |
| --- | --- |
| `GET /api/me` | `{:user-id :groups :authorization? :rules}`; the rules are those applying to the caller, so the UI decides with `wf.authz/permitted?` |
| BPMNDI | `wf.bpmn.parse` reads shapes, edge waypoints and label bounds; Malli schema; no effect on execution or on models without it |
| `GET /api/definitions/{id}/diagram` | Elements (id, type, name, bounds, waypoints); empty when the model has no layout |
| `GET /api/definitions/{id}/xml` | The deployed resource, served as a download |

Both definition routes need read permission on the definition.

**1b. Queries**

| Item | Detail |
| --- | --- |
| Run search | On `runs`: repeatable `variable=<name>:<op>:<value>` (`eq`, `like`), reusing the existing variables filter; `business-key-like` |
| `reports/incident-groups` | Count, first and last seen, by definition, process step, incident type and message; ids of a group through `incidents` filters on those four |
| `reports/trends` | Completed runs and new incidents per `hour` or `day`, aggregated in SQL |
| `reports/definition-statistics` | Add suspended runs; the home totals are sums of its rows |
| `reports/migration-plan` | Suggested instructions between two definitions, and validation findings for given runs; native today has no dry run |
| Indexes | Migration `019` for both dialects, from measured plans |
| Volume test | `dev/wf/bench` seeds 100k open runs and 5k incidents |

All apply authorization in SQL.

Exit: authorization tests for each new route; with the seeded volume on PostgreSQL, run search and incident groups answer within 1 s at the 95th percentile; results recorded in PERFORMANCE.md.

### Phase 2: Skeleton

1. `handler`, taking `{:api :config :clock}`, and a stub `api` for tests.
2. `api/in-memory` over the core handler and `api/http` with EDN, timeouts and error mapping (401, 403, 404, 409, unreachable core).
3. Standalone `wf.ui.main` and its uberjar; embedded mounting at `/ui` from `wf.system` when `WF_UI_ENABLED`, using the configured Jetty adapter. All other UI settings are read by the UI from its own files (U6.2).
4. Renderer: page or fragment by `HX-Request`, base path on every link, `<time>` helper.
5. Layout: top menu, phone drop-down menu, themes and branding from `ui.edn` (U6.1), theme switch cookie, static assets with hashed names and long caching.

Exit: both modes serve an empty home page; a core with the UI off is unchanged; the leaf-namespace test and jar check pass.

### Phase 3: Sign-in and security

1. OIDC code flow with PKCE, `state` and `nonce`; ID token checked with `wf.auth.jwt`; provider calls through `wf.http.outbound`.
2. Gateway mode: configured token header; identity from `/api/me`.
3. AEAD session cookie (buddy-sign JWE): splitting, key rotation, idle and absolute expiry, single-flight refresh.
4. CSRF token and `Origin` check; CSP and other headers (U4.3); htmx 4 configured with `includeIndicatorCSS` off, explicit inheritance, and no eval-based attributes; decide per status what 4xx and 5xx responses swap.
5. Logout with the provider's end-session endpoint.
6. Configuration: prod refuses `http` URLs and missing or short keys.

Exit: end-to-end sign-in against a test issuer in both modes; tests for forged and expired cookies, CSRF, refresh races and every security header.

### Phase 4: Browse

1. Home: run search, counts (open runs, incidents, failed jobs, suspended, completed in 24 h), trends (SVG), definitions with problems.
2. Definitions: list; detail with diagram, step statistics, suspend and activate.
3. Runs: filtered list with cursor paging; detail with diagram and tabs for variables, steps, tasks, jobs, incidents, events.
4. `svg/diagram`: base drawing cached by definition id, overlays per request, step list fallback, pan and zoom.
5. Polling with content hash and `204`; stops when hidden or finished.
6. File variables downloaded through the UI.

Exit: every test model with layout renders; diagrams are never served without an authorized request; escaping tests with hostile names, values and stack traces; phone layouts for each screen.

### Phase 5: Triage

1. Incidents: full-width table grouped by default, flat list, trend; phone cards.
2. Group page: error, stack trace, affected runs.
3. Jobs: list, detail, retry, due date; external tasks likewise.
4. Preview component: collect up to 10,000 ids, show count, type the count above 10, submit those ids.
5. Bulk retry through `batch/create`; batches list, progress, suspend, delete.

Exit: a failed group is retried end to end; items appearing after the preview are untouched; a role without retry permission sees no control and gets 403 if it forges one.

### Phase 6: Repair

1. Edit variables, with type-aware input and validation errors from the core.
2. Suspend, activate, cancel.
3. Modify: pick instructions from the diagram or a step list (start before, start after, cancel).
4. Migrate: choose a target, review the suggested mapping and findings, confirm.
5. Restart finished runs.
6. Bulk forms of the above from the run list, using the preview component.

Exit: each operation tested end to end, including refusal and conflict (409) messages; all of it usable by keyboard.

### Phase 7: Administration

Users, groups, memberships and access rules, with their commands. The rule editor offers only the permissions valid for a resource type. Removing one's own administrative rights asks for a second confirmation.

Exit: a custom group can be created, granted and verified from the UI; a route-by-role matrix covers every UI route.

### Phase 8: Hardening and release

1. Accessibility pass to WCAG 2.2 AA in both themes: keyboard, screen reader, contrast, reflow.
2. Browser check: current Chrome, Firefox, Safari, and iOS and Android phones.
3. Response times at the seeded volume; polling load with 50 open screens.
4. Security review of the UI, findings added to SECURITY-REVIEW.md.
5. Documentation: OPERATIONS.md (configuration, keys, both modes, gateway setup), NATIVE-API.md, README, DESIGN.md sections 1.2, 1.3 and 8.3, AGENTS.md layout.

Exit: no open high or medium findings; documentation complete.

## 4. Risks

| Risk | Response |
| --- | --- |
| Session cookie too large with big tokens | Split; drop the ID token after sign-in; measure with the real provider in phase 3 |
| Provider rotates refresh tokens without a grace period | Run one instance or add affinity; documented |
| Variable search too slow | Require a definition filter with a variable filter; measure in 1b |
| Models with unusual or missing layout | Step list fallback; test with the real models early |
| Diagram work larger than expected | Phase 4 ships shapes and overlays first; labels and markers refine later |
