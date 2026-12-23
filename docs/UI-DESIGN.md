# Web UI: Design

Status: design closed for v1 and for reports (section 11). The implementation plan is in [UI-IMPL.md](UI-IMPL.md).

## 1. Scope

| Area | v1 |
| --- | --- |
| Operations | Definitions, runs, steps, variables, incidents, jobs, external tasks, run events; retry, suspend, activate, cancel, modify, migrate, restart, batches |
| Administration | Users, groups, memberships, access rules |
| Reports (after v1) | Section 11 |
| Later | Tasklist (human tasks and forms), deployment upload |

The UI is optional: a core without it behaves as today.

## 2. Decisions

| Topic | Decision |
| --- | --- |
| Architecture | A pure client of the native `/api`; no database access and no calls into `wf.service` or `wf.query` |
| Modes | Standalone process, or embedded in the core |
| Sign-in | OIDC (authorization code with PKCE), or a gateway that supplies a JWT. No local-account login |
| Identity at the core | The user's token is forwarded as `Authorization: Bearer` |
| Sessions | Encrypted cookie; no server-side session store |
| Rendering | Hiccup to HTML, htmx, our own caching layer |
| Freshness | htmx polling |
| Diagrams | SVG rendered in Clojure from the model's layout |
| Front end | Vendored htmx 4, our own CSS, a few small scripts; no Node build |
| Themes | Follow the system; per-browser override |
| Packaging | Same repository, separate source root and uberjar |
| Operator priorities | Triage failures, find one run, repair runs, health overview |
| Destructive actions | Preview, then confirm |
| Targets | WCAG 2.2 AA; evergreen browsers; desktop, tablet and full phone layouts |
| Locale | English; times in the browser's zone, UTC on hover and by toggle |

## 3. Architecture

```
browser --HTML/htmx--> UI handler --(api function)--> /api --> core
                                   standalone: HTTPS
                                   embedded:   in-memory Ring call
```

The UI is a Ring handler built from explicit dependencies, among them `api`, a function from a request map to a response map. Both modes send the same requests, so authentication, authorization and auditing happen only in the core.

| | Standalone | Embedded |
| --- | --- | --- |
| Start | UI uberjar with its own config | Core config flag (`WF_UI_ENABLED`, default false) |
| Path | Own host and port | `/ui` on the core's port |
| Core needs | `:direct` auth with OIDC | The same |
| Scaling | Independent; any instance serves any request | With the core |

Sources are `ui/src` and `ui/resources`, namespaces `wf.ui.*`. They require nothing from the core except small leaf namespaces (ids, authorization rules, token verification, outbound HTTP, the HTTP adapter); a test enforces this. The standalone jar contains no database driver. The core jar includes the UI and mounts it only when enabled.

API traffic is EDN. In standalone mode the core URL comes from configuration, never from a request, and must be `https` in the prod profile.

## 4. Security

### 4.1 Sign-in

| Method | Flow |
| --- | --- |
| OIDC | The UI redirects to the provider, checks `state`, `nonce` and PKCE, and keeps the tokens in the session |
| Gateway | A configured request header carries a JWT, forwarded on each call. The UI keeps no tokens; its cookie holds only the CSRF token and the user id |

- The forwarded token must satisfy the core's issuer, audience and claim settings (DESIGN 9.1).
- With an AWS ALB, forward `x-amzn-oidc-accesstoken`, not `x-amzn-oidc-data`, which the ALB signs with its own keys.
- A local account created by `create-admin` cannot sign in to the UI. The first UI administrator comes from `:group-map`.

### 4.2 Sessions

- One cookie holding an AEAD-encrypted payload: `HttpOnly`, `Secure`, `SameSite=Lax`, split if over the browser limit.
- All instances share the key; an old key stays accepted during rotation.
- Idle and absolute expiry. Polling does not extend the idle time.
- Token refresh is single-flight within an instance: concurrent requests share one call, whose result is held briefly for requests still carrying the old token. Across instances it relies on the provider's reuse grace period, so a provider that rotates refresh tokens must allow one when several instances run.
- Logout clears the cookie and calls the provider's end-session endpoint. A copied cookie stays valid until it expires; this is the cost of having no server state.

### 4.3 Browser controls

- CSRF: a token bound to the session on every unsafe request, plus an `Origin` check.
- CSP: `default-src 'self'`; no inline script or style, no `eval` (htmx 4: no `hx-on`, trigger filters or `js:` values).
- All text is escaped by the renderer; raw strings need an explicit, reviewed wrapper. Variable values, XML and stack traces are untrusted.
- `nosniff`, `frame-ancestors 'none'`, `Referrer-Policy: same-origin`, `Cache-Control: private, no-store` on pages.
- Files are downloaded through the UI with the core's download headers kept.

### 4.4 Roles

The core decides every request. The UI asks what the principal may do only to hide what would be refused, and shows a 403 plainly if it happens anyway. No role names are hard-coded: visibility follows permissions, so custom groups work.

## 5. Rendering

- A page and its fragments are the same hiccup functions; a request with `HX-Request` gets the fragment.
- Static parts (layout, navigation skeleton, diagram base drawing) are cached as strings. Diagrams are keyed by definition id, which never changes content.
- Data is never cached across principals. A cached diagram is served only after the core has authorized that principal for the definition.
- Polled fragments carry a content hash; the next poll sends it back and gets `204` when unchanged, so htmx swaps nothing. This saves rendering output and DOM churn, not the API call.
- Polling stops when the tab is hidden and when the thing shown has finished.
- Every screen works from its URL: filters and paging cursors are query parameters.

## 6. Themes and branding

Colours are CSS custom properties, defined once for light and once for dark. `prefers-color-scheme` applies by default. A toggle (system, light, dark) stores a cookie that the server renders as an attribute on `<html>`, so there is no flash on load. Diagram SVG uses the same properties. State is never shown by colour alone.

### 6.1 `ui.edn`

Themes and branding live in their own file, `ui.edn`, apart from the other UI settings. `WF_UI_THEME` names it; without it the built-in `wf/ui/ui.edn` applies (copper light, graphite dark with rust, U8).

```clojure
{:name  "Workflow"
 :light {:bg "#f7f3ee" :surface "#fffdfa" :accent "#92450f" :logo "logo-light.svg"}
 :dark  {:bg "#111113" :surface "#1a1a1d" :accent "#e07a45" :logo "logo-dark.svg"}}
```

| Key | Content |
| --- | --- |
| `:name` | Product name in the top menu and page titles |
| `:light`, `:dark` | Colours `:bg` `:surface` `:line` `:text` `:muted` `:accent` `:on-accent` `:bad` `:warn` `:good`, and an optional `:logo` |

- A closed Malli schema validates the file at startup; an unknown key or bad value stops the UI with the path of the error.
- All keys are optional and merge over the built-in file.
- Colours are `#rgb` or `#rrggbb` only, so a value cannot inject CSS.
- A logo is an SVG or PNG file, relative to `ui.edn`, served by the UI and shown only as an image.
- The properties are generated as a stylesheet with a hashed name, so the CSP needs no inline styles.
- Whoever overrides colours is responsible for their contrast.

### 6.2 Settings separation

UI settings are never part of the server configuration, in either mode.

| File | Holds | Override |
| --- | --- | --- |
| `wf/ui/config.edn` | Core URL, sign-in, session keys, base path, polling | `WF_UI_CONFIG` |
| `wf/ui/ui.edn` | Themes and branding | `WF_UI_THEME` |

Each has its own schema. The UI loads and validates both itself, standalone or embedded. The one server setting is `WF_UI_ENABLED`, which only says whether the server mounts the UI.

## 7. Diagrams

The core parses the diagram interchange (BPMNDI) of a definition and returns shapes, edges and labels as data; the UI draws SVG. Overlays show open steps, incidents and counts per process step. A model without layout is shown as a step list. Diagrams zoom and pan by button, keyboard (arrows, `+`, `-`, `0`), drag, pinch and Ctrl or Cmd with the wheel.

On a run's modify and restart screens steps can also be picked in the drawing (click, or Tab and Enter or Space), after choosing what a pick does. A pick sets the matching control in the list below, which is the accessible alternative and what is submitted; without script only the list is offered. Picking a step to cancel takes every open instance of it; a single instance is chosen in the list. Bulk forms use the list only.

## 8. Screens

| Screen | Content |
| --- | --- |
| Home | Run search; open runs, incidents, failed jobs, suspended runs, completed in 24 hours; trends; definitions with problems; recent runs |
| Definitions | List; detail with diagram, step statistics, suspend and activate |
| Runs | List with search by business key and variable; detail with diagram, steps, variables, tasks, jobs, incidents, events |
| Incidents | Full-width table, grouped by default, with retry per group and failure trend below; a group opens its own page with the error, stack trace and runs |
| Jobs | List; error detail, retry, due date |
| Batches | List, progress, suspend, delete |
| Administration | Users, groups, memberships, access rules |

Visual direction:

- A top menu on every screen; on phones it opens as a drop-down.
- Home leads with run search, then health counts, trends and definitions.
- Lists use the full width; detail is a separate page, not a side pane.
- Default theme: copper in light mode, graphite with a rust accent in dark mode. State colours stay distinct from the accent and always carry a label or symbol.

| Role | Property | Light | Dark |
| --- | --- | --- | --- |
| Page | `--bg` | `#f7f3ee` | `#111113` |
| Surface | `--surface` | `#fffdfa` | `#1a1a1d` |
| Line | `--line` | `#e3d9cc` | `#303035` |
| Text | `--text` | `#241d17` | `#ededee` |
| Muted text | `--muted` | `#6a5d50` | `#a6a6ad` |
| Accent (rust) | `--accent` | `#92450f` | `#e07a45` |
| On accent | `--on-accent` | `#ffffff` | `#1c0b02` |
| Incident | `--bad` | `#a8123a` | `#ff7a93` |
| Warning | `--warn` | `#7a5600` | `#e8c15a` |
| Success | `--good` | `#2d6a3e` | `#72d39a` |

### 8.1 Safeguards

Cancel, modify, migrate, delete and bulk retry first show what will be affected and how many. Above 10 items the user also types the count. One action covers at most 10,000 items. The action runs on the items previewed, not on a filter re-evaluated later.

### 8.3 Repair

- Modify starts before or after a step or along a sequence flow. Where a step's enclosing scope has several instances, the user chooses which one to start under, or new ones.
- A single run's modify cancels the chosen instance. A bulk modify cancels every instance of a chosen step: instance ids differ from run to run.
- Restart offers the start instructions only; the core takes no cancellation there.
- Bulk modify, migrate and restart work on one definition version, as their batches do. A mixed selection lists the versions, each with its own preview and batch.
- The bulk migration preview checks every previewed run against the mapping, 100 per request, and lists the first 200 that fail.
- Object variables are edited as serialized text and never deserialized. File and byte variables are replaced by upload (`WF_UI_MAX_UPLOAD_BYTES`, then the core's limit) and files downloaded through the UI.

### 8.2 Layout and locale

- Phone layouts cover every screen: tables reflow to cards, navigation collapses, diagrams pan and zoom.
- Everything works by keyboard; htmx swaps keep focus and announce changes in a live region.
- The server renders UTC in `<time>` elements; a small script converts them to the browser's zone.

## 9. Core changes needed

| Change | Why |
| --- | --- |
| `GET /api/me`: user, groups, applicable rules | Identity display and hiding refused actions; no endpoint exists |
| Definition diagram and source XML | Section 7; the native API has no way to read either |
| BPMNDI parsing | Section 7 |
| `GET /api/definitions/{id}/elements` | Choosing steps and sequence flows to modify, restart or migrate, with or without DI |
| `/ui` mounting and `WF_UI_ENABLED` | Embedded mode |
| `latest` and `model-key-like` on `GET /api/definitions` | Definition list and search |
| Open incidents per step in `step-statistics` | Diagram overlays on a definition |

The priorities also need new native queries, all in v1:

| Query | Behaviour |
| --- | --- |
| Run search | By variable name and value, and by partial business key; authorization applied in SQL |
| Incident groups | Open incidents counted by definition, process step and message, with the ids of a group for retry |
| Failure trends | New incidents and completed runs by hour or day |
| Migration plan | Suggested mapping and validation findings, for the preview |

Lists get no totals. A preview pages through the matching ids up to the bulk limit and shows that count, or "more than" the limit.

### 9.1 Volumes

The target is about 100,000 open runs, thousands of open incidents and hundreds of definitions. Every screen is paged or aggregated in the core; the UI never loads a whole list to count or group it. Run search and incident grouping need indexes, on both dialects, measured at this size.

DESIGN.md sections 1.2, 1.3 and 8.3 will need to say that the UI now exists.

## 10. Testing

Handler tests with a stub `api` function; end-to-end tests against the embedded core with a test OIDC issuer; escaping, CSRF, session and CSP tests; a route-by-role matrix.

## 11. Reports and dashboards

For operators, process owners and platform engineers. A `Reports` top-menu entry with fixed pages; no user-built or saved views, stored SLA targets or export. Filters (definition, version, range) are in the URL, so a page can be shared.

| Page | Shows |
| --- | --- |
| Durations | p50, p90 and p95 of completed runs by definition and version, with a daily trend; for one definition, its steps, slowest first |
| Flow heatmap | One definition version's diagram shaded by visits, open now, incidents or median time, with the figure on each step and a table below |
| Backlog | Open runs, human tasks, jobs and external tasks by age (under 1 h, 1 to 24 h, 1 to 7 days, older), by definition and step, linking to the lists |
| Decisions | Evaluations per day, hits per rule and output values of one decision |
| Engine | Jobs completed and failed per hour or day, time from due to completion (p50, p95), and batch progress |

- **Range:** 24 hours, 7 days or 30 days (default 7). Computed on demand; no rollup tables.
- **Coverage:** figures cover the history still present; deleted or archived runs drop out. The Engine page reads the event log, so it still counts jobs of runs whose history was only hidden.
- **Access:** existing read rules, applied in SQL. A caller sees figures only for definitions they may read; past data also needs history read.
- **Freshness:** Backlog and Engine poll every 30 s; the others reload on demand.
- **Charts:** server-rendered SVG in theme colours. Heatmap shading is one hue, and every chart has its figures as text or a table.

### 11.1 Core changes

New reports under `/api/reports`: run and step durations, step heat figures, backlog by age, decision statistics, job throughput and latency. Both dialects.

| Source | Note |
| --- | --- |
| `wf.runs`, `wf.steps` | Durations, heatmap, backlog; need indexes by definition and end time |
| `wf.tasks`, `wf.jobs` | Backlog |
| `wf.decisions` and `decision/evaluated` events | Rule ids and outputs are only in the event; at most 50,000 evaluations are read, and the page says when it truncates |
| `job/created`, `job/failed`, `job/completed` events | Finished jobs are deleted from `wf.jobs`; latency includes execution, since claiming is not an event |

Target: each page within 2 s (p95) at the volume of 9.1 and 30 days of history. These are the heaviest queries the UI makes, so they are measured first; any that miss come back for a decision on rollups or a shorter range.
