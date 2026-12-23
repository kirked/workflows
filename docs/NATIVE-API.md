# Native API

The `/api` API is the service's own: a small, uniform interface over the same engine as the Camunda-compatible `/engine-rest` API. The Web UI uses only this API. Design: [DESIGN.md](DESIGN.md) section 8.4. The authoritative description is generated from the code: `GET /api/schema` returns an OpenAPI 3 document with every command, filter and report. Examples below were run against `wf.main serve` (local profile).

## Concepts

- **Command**: anything that changes state is `POST /api/commands` with one body `{"command": "<namespace/name>", ...}`. A command is one transaction; the answer carries an `op-id` that groups every event it caused.
- **Resource**: anything that reads is `GET /api/{resource}` (a list) or `GET /api/{resource}/{id}`. Running and finished things share one resource; `open=true` or `open=false` narrows a list.
- **Ids** are plain UUIDs. Keys are kebab-case in JSON and EDN. Times are RFC 3339 UTC.
- **Terms**: a *run* is a process instance, a *step* an activity instance, a *process step* an activity; see the table at the top of DESIGN.md.

Resources: `deployments`, `definitions`, `runs`, `steps`, `variables`, `tasks`, `incidents`, `notes`, `decisions`, `jobs`, `external-tasks`, `subscriptions`, `job-definitions`, `batches`, `users`, `groups`, `access-rules`.

## Formats

JSON and EDN. The response format follows `Accept` (`application/json` or `application/edn`), else the request `Content-Type`, else JSON; an `Accept` that allows neither is 406. Bodies are JSON or EDN by `Content-Type`. Request bodies over `:http :max-body-bytes` (50 MiB) are 413.

## Authentication and authorization

Every `/api` route except `GET /api/status/live` and `/api/status/ready` needs credentials: `Authorization: Basic ...` for a local account, `Authorization: Bearer <jwt>` when OIDC is configured, or the gateway's headers in upstream mode (OPERATIONS.md). No credentials gives 401 with `WWW-Authenticate: Basic realm="default"`.

Authorization uses a model of global, grant and revoke rules by user, group and resource, similar to Camunda 7's (DESIGN 9.2). Lists return only what the caller may read, and counts and paging agree with that. A denied command or read is 403 `authorization/denied`.

    curl -u alice:secret http://localhost:8080/api/definitions

## Commands

    POST /api/commands
    {"command": "run/start", "definition": {"key": "invoice"}, "business-key": "A-17",
     "variables": {"amount": {"type": "integer", "value": 120}}}

    200 {"op-id": "01a29...", "run": {"run-id": "01a29...", "status": "active"}}

A *definition* is `{"id": uuid}` or `{"key": "...", "version": n}` (latest when `version` is omitted). A variable is `{"type": ..., "value": ...}`; types are null, boolean, short, integer, long, double, string, date, bytes, file, json, xml and object. A file is `{"type": "file", "filename": "a.txt", "mime": "text/plain", "value": "<base64>"}`; read back, and in a claimed job, it has `ref` in place of `value`, and `GET /api/files/{ref}` downloads it (always an attachment, with `nosniff` and a sandbox policy).

An unknown or invalid command is 400 with `error` `command/unknown` or `request/invalid` and Malli's explanation under `explain`. Command groups (the full list is in `GET /api/schema`):

| Group | Commands |
| --- | --- |
| Runs | `run/start`, `run/cancel`, `run/modify`, `run/restart`, `run/migrate`, `run/suspend`, `run/activate`, `variables/set` |
| Tasks | `task/claim`, `unclaim`, `assign`, `delegate`, `resolve`, `complete`, `update`, `create`, `delete`, `bpmn-error`, `escalate`, `add-identity`, `remove-identity` (all prefixed `task/`) |
| Notes | `note/add`, `note/change`, `note/delete` |
| Messages and signals | `message/correlate`, `message/trigger`, `signal/deliver`, `conditions/evaluate` |
| Definitions | `definition/suspend`, `definition/activate`, `definition/delete`, `definition/set-history-time-to-live`, `decision/evaluate`, `decision/set-history-time-to-live`, `deployment/delete`, `deployment/redeploy` |
| Jobs and incidents | `job/set-retries`, `set-due-date`, `set-priority`, `suspend`, `activate`, `execute`, `delete`, `recalculate-due-date`, `job-definition/*`, `incident/create`, `incident/resolve`, `incident/annotate` |
| External tasks | `external-task/complete`, `fail`, `bpmn-error`, `lock`, `extend-lock`, `unlock`, `set-retries`, `set-priority` |
| Batches | `batch/create` (with a `kind`), `batch/suspend`, `batch/activate`, `batch/delete` |
| History | `history/delete-run`, `delete-variable`, `delete-decision`, `delete-run-variables`, `set-removal-time`, `cleanup`, `operation/annotate` |
| Identity and access | `user/create`, `update`, `set-password`, `delete`, `unlock`; `group/create`, `update`, `delete`; `membership/create`, `delete`; `access-rule/create`, `update`, `delete` |

## Queries

    GET /api/runs?business-key=A-17&open=true&limit=20
    GET /api/runs/{id}                       a run with its scopes, open tasks, jobs and incidents
    GET /api/tasks?assignee=alice&open=true

- Each list takes equality and range filters on its columns (`started-at-from`, `started-at-to`, ...). An unknown filter is 400 and the message lists the allowed ones. `open=true|false` narrows to running or finished.
- `GET /api/users` also takes `member-of-group` (a group id), and `GET /api/groups` takes `member` (a user id).
- `GET /api/definitions` also takes `latest=true` (only the newest version of each key) and `model-key-like` (case-insensitive, `%` wildcards).
- Order is by time, newest first.
- **Paging** is by cursor: `limit` is 1 to 1000 (default 50); when more rows exist the answer has `next`; pass it as `after`. A bad `limit` or `after` is 400.

        GET /api/runs?limit=50
        {"items": [...], "next": "..."}
        GET /api/runs?limit=50&after=<next>

- `GET /api/runs/{id}/events?after=<seq>&limit=<n>[&stream=history]` lists a run's events in order (`seq`, `type`, `data`, `actor`, `at`, `op-id`) with `next` when there are more. `stream=history` gives the run's imported Camunda history instead.
- `GET /api/schema` is the OpenAPI document. `GET /api/files/{id}` downloads a file.

## Deployments

    curl -u alice:secret -F name=billing -F source=ci -F file=@invoice.bpmn http://localhost:8080/api/deployments

Multipart fields: `name`, `source`, `enable-duplicate-filtering`, `deploy-changed-only`, `activation-time` and one or more file parts (BPMN, DMN and other resources). The answer has `deployment`, `definitions` and `duplicate?`. Invalid models are refused at deployment with 400 `deployment/invalid` naming the element.

## Caller and definition resources

- `GET /api/me`: `{"user-id": "lim", "groups": [...], "authorization?": true, "rules": [...]}`. `rules` are the access rules that apply to the caller (`type`, `user-id`, `group-id`, `resource-type`, `resource-id`, `permissions`), empty when `authorization?` is false.
- `GET /api/definitions/{id}/diagram`: `{"elements": [{"id", "type", "name"?, "bounds"? | "waypoints"?, "label"?}]}`, sorted by `id`, from the BPMN DI. `bounds` and `label` are `{"x","y","width","height"}`; `waypoints` is a list of `{"x","y"}`; sequence flows have `type` `sequence-flow`. The list is empty without DI.
- `GET /api/definitions/{id}/elements`: `{"elements": [{"id", "type", "name"?, "scope"?, "attached-to"?}], "flows": [{"id", "source", "target", "name"?}]}`, the flow nodes and the sequence flows, each sorted by `id`, with or without DI. `scope` is the enclosing subprocess. A flow `id` is the `flow-id` of a `start-transition` instruction. A decision definition has neither.
- `GET /api/definitions/{id}/xml`: the deployed resource, as an `application/xml` attachment.

The `diagram`, `elements` and `xml` routes are 404 `definition/not-found` for a definition the caller cannot read.

## Run search

`GET /api/runs` also takes:

- `variable=<name>:<op>:<value>`, repeatable, all must match; `op` is `eq` or `like` (`%` and `_` wildcards). Needs `definition-id` or `definition-key`, else 400. `eq` compares text, and also the number or boolean the value spells.
- `business-key-like=<pattern>`, `definition-key=<key>`.
- `run-id-in=<id>,<id>`.

        GET /api/runs?definition-key=invoice&variable=customer:eq:acme&variable=amount:eq:120&open=true

## External tasks (job claim)

    POST /api/jobs/claim
    {"worker-id": "w1", "max-tasks": 5, "wait-ms": 20000,
     "topics": [{"topic": "charge-card", "lock-ms": 30000}]}

    200 {"tasks": [{"job-id": "...", "topic": "charge-card", "run-id": "...", "variables": {...}, "retries": null, ...}]}

It long-polls up to `wait-ms`. Other topic options: `variable-names`, `local?`, `extension-properties?`; request options `use-priority?`, `newest?`. Complete, fail or release with the `external-task/*` commands, using the claimed `job-id` as `external-task-id`:

    {"command": "external-task/complete", "external-task-id": "<job-id>", "worker-id": "w1",
     "variables": {"receipt": {"type": "string", "value": "r-1"}}}

Only the lock owner may complete. A bad claim body is 400 `request/invalid`.

## Reports and status

`GET /api/reports/{name}` returns `{"items": [...]}` and takes kebab-case parameters (see `GET /api/schema`): `run-durations`, `task-durations`, `task-counts`, `candidate-group-task-counts`, `decision-statistics`, `definition-statistics`, `step-statistics`, `history-step-statistics`, `incident-groups`, `trends`, `run-percentiles`, `step-percentiles`, `step-heat`, `backlog`, `decision-outcomes`, `job-throughput` (the last six answer with their own shapes, below), `migration-plan`, `cleanable` (`kind=run|decision|batch`), `metrics` and `metrics/{name}/sum`. `definition-statistics` items include `suspended`, the number of suspended open runs. `step-statistics` items are `process-step-id`, `instances` (open) and `incidents` (open), one for each step that has either.

The reports below, `migration-plan` aside, cover only what the caller may read; past figures also need history read.

**`incident-groups`** (`limit` 1 to 1000, default 100; `after`): open incidents grouped by definition, process step, type and message, largest group first. `next` is present when there are more.

    {"items": [{"definition-id", "definition-key", "version", "name", "process-step-id", "type", "message",
                "count", "first-seen", "last-seen"}], "next": "100"}

**`trends`** (`unit=hour|day` required; `from`, `to`): runs completed and incidents created in each period, empty periods included. `to` defaults to now, `from` to 24 hours (`hour`) or 30 days (`day`) before `to`. Periods are UTC; the first and last count only what lies inside `from` and `to`. More than 1000 periods is 400.

    {"unit": "hour", "items": [{"time": "2027-01-10T09:00:00Z", "completed": 12, "incidents": 1}]}

**Run reports.** Durations are whole milliseconds. `range` is `24h`, `7d` (default) or `30d`, ending now; `from` and `to` in the answer are its bounds. Percentiles are interpolated (as SQL `percentile_cont`).

- **`run-percentiles`** (`range`; `definition-id`, `definition-key`): runs completed in the range (cancelled ones are not counted), by definition version, ordered by key and version. `trend` covers all of them, one entry per UTC day of their end, empty days included (without percentiles); the first and last day are partial, so `30d` has 31 entries.

      {"range": "7d", "from", "to",
       "items": [{"definition-id", "definition-key", "version", "name", "count", "p50", "p90", "p95"}],
       "trend": [{"time": "2027-01-10T00:00:00Z", "count": 12, "p50", "p90", "p95"}]}

- **`step-percentiles`** (`definition-id` required; `range`): steps of one definition completed in the range, slowest `p50` first. `step-type` is the BPMN element name.

      {"range", "from", "to",
       "items": [{"process-step-id", "name", "step-type", "count", "p50", "p90", "p95"}]}

- **`step-heat`** (`definition-id` required; `range`): figures to shade a diagram. `visits` are steps started in the range, `open` steps open now, `incidents` incidents raised in the range (open or not), `median` of the steps completed in the range, absent when there are none. A step appears if it has any of them.

      {"range", "from", "to", "items": [{"process-step-id", "visits", "open", "incidents", "median"}]}

- **`backlog`** (`definition-id`, `definition-key`): open runs, human tasks, engine jobs and external tasks by age, by definition version and, except for runs, process step. Age is since creation (runs: start).

      {"as-of", "boundaries": {"hour", "day", "week"},
       "items": [{"kind": "run|task|job|external-task", "job-kind": "async|timer|batch", "definition-id",
                  "definition-key", "version", "name", "process-step-id",
                  "under-1h", "from-1h", "from-24h", "over-7d", "total"}]}

  `from-1h` is 1 to 24 hours old, `from-24h` 1 to 7 days. `job-kind` is on jobs only. The boundaries select a bucket in the lists: `from` boundary inclusive, `to` exclusive, with `started-at-from` / `started-at-to` on `/api/runs` and `created-at-from` / `created-at-to` on `/api/tasks`, `/api/jobs` and `/api/external-tasks` (add `open=true` for runs and tasks, `kind=<job-kind>` for jobs).

**`decision-outcomes`** (`definition-id` of one decision version, required; `range` as for run reports, default `7d`): what one decision returned. `evaluations` counts those in the range and `days` splits it by UTC day, empty days included (first and last partial). `rules` and `outputs` come from the newest 50,000 evaluations only: `read` is how many, `truncated` says there are more. `count` in `rules` is the evaluations that matched the rule, most first; literal expressions have no rules. `outputs` has one entry per output (literal results by `name`; `id`, `name` and `label` are present where the decision has them), with the 100 most frequent values and `other`, the number of further results. It needs history read on the decision; without it the figures are zero. Deleted history is not counted.

    {"range": "7d", "from", "to", "evaluations": 6, "read": 6, "truncated": false,
     "days": [{"time": "2027-01-10T00:00:00Z", "count": 6}],
     "rules": [{"rule-id": "low", "count": 5}],
     "outputs": [{"id": "o1", "name": "band", "label", "values": [{"type": "string", "value": "low", "count": 5}],
                  "other": 0}]}

**`job-throughput`** (`range`, default `7d`; `unit=hour|day`, default `hour` for `24h`, else `day`; `definition-id`, `definition-key` of a process): engine jobs and external tasks completed and failed (each failed attempt) in each UTC hour or day, empty periods included (first and last partial). `p50` and `p95` are milliseconds from the due date, else creation, to completion, so retries and suspension count; they are absent when nothing completed. A job run before it is due counts as 0. Deleted jobs and batch jobs are not counted. It needs history read on the process definition. It is read from the event log, so jobs of deleted run history still count; where history was erased rather than hidden, only unrestricted callers see them, latency runs from creation, and a filter by definition omits them.

    {"range": "24h", "from", "to", "unit": "hour",
     "items": [{"time": "2027-01-10T09:00:00Z", "completed": 40, "failed": 1, "p50": 120, "p95": 900}]}

**`migration-plan`** (`source-definition-id` and `target-definition-id` required; `update-event-triggers`; `instruction=source:target[:update]`, repeatable; `run-ids`, at most 100, comma separated): a preview, nothing is changed. `instructions` are the suggested ones; `instruction-findings` and each run's `failures` judge the given instructions, or the suggested ones when none are given. A run with no failures would migrate. It needs read access to both definitions, not the permission to migrate.

    {"source-definition-id", "target-definition-id",
     "instructions": [{"source", "target", "update-event-trigger?"}],
     "instruction-findings": [{"instruction", "failures": [...]}],
     "runs": [{"run-id", "failures": [...]}]}

`GET /api/status/{live,ready,seals,import,cleanup}` are described in OPERATIONS.md. Metrics are not served over HTTP; they are exported as OTLP (OPERATIONS.md, Metrics).

## Errors

A failed call returns `{"error": "<namespace/name>", "message": "...", "explain": {...}}` (`explain` only for invalid input) with a status:

| Status | Typical `error` |
| --- | --- |
| 400 | `request/invalid`, `command/unknown`, `query/invalid`, `deployment/invalid`, `message/invalid`, `batch/bad-request`, `identity/bad-request` |
| 401 | none (empty body) |
| 403 | `authorization/denied` |
| 404 | `run/not-found`, `task/not-found`, `job/not-found`, `file/not-found`, `definition/not-found`, `history/not-found`, `incident/not-found`, `identity/not-found` |
| 406 | `request/not-acceptable` |
| 409 | `message/mismatch`, `run/suspended`, `job/locked`, `job/not-executable`, `job/failed`, `deployment/has-instances`, `incident/not-resolvable`, `identity/exists`, `external-task/refused` |
| 413 | `request/too-large`, `variable/too-large` |
| 500 | `server/error` (`Internal error`; details are in the log only) |

`job/failed`: `job/execute` ran the job and it failed; the failure and any incident are recorded, and `message` is the job's error.

Examples:

    curl -u alice:secret "http://localhost:8080/api/runs?bogus=1"
    {"error":"query/invalid","message":"Unknown filter \"bogus\" ...; allowed: business-key, definition-id, ..."}

    {"command":"task/complete","task-id":"00000000-0000-0000-0000-000000000000"}
    404 {"error":"task/not-found","message":"Cannot find task with id ...: task is null"}

## Differences from the compatible API

The native API has no tenants, forms, saved filters or login helpers (listed with reasons in `wf.http.native-coverage-test`), and no separate history API (use `open=false` and the run's events). Batch migration dry runs are a compatible-API feature only; `reports/migration-plan` previews up to 100 runs.
