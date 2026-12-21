# Native API

The `/api` API is the service's own: a small, uniform interface over the same engine as the Camunda-compatible `/engine-rest` API. Design: [DESIGN.md](DESIGN.md) section 8.4. The authoritative description is generated from the code: `GET /api/schema` returns an OpenAPI 3 document with every command, filter and report. Examples below were run against `wf.main serve` (local profile).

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

`GET /api/reports/{name}` returns `{"items": [...]}` and takes kebab-case parameters (see `GET /api/schema`): `run-durations`, `task-durations`, `task-counts`, `candidate-group-task-counts`, `decision-statistics`, `definition-statistics`, `step-statistics`, `history-step-statistics`, `cleanable` (`kind=run|decision|batch`), `metrics` and `metrics/{name}/sum`.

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
| 409 | `message/mismatch`, `run/suspended`, `job/locked`, `job/not-executable`, `deployment/has-instances`, `incident/not-resolvable`, `identity/exists`, `external-task/refused` |
| 413 | `request/too-large`, `variable/too-large` |
| 500 | `server/error` (`Internal error`; details are in the log only) |

Examples:

    curl -u alice:secret "http://localhost:8080/api/runs?bogus=1"
    {"error":"query/invalid","message":"Unknown filter \"bogus\" ...; allowed: business-key, definition-id, ..."}

    {"command":"task/complete","task-id":"00000000-0000-0000-0000-000000000000"}
    404 {"error":"task/not-found","message":"Cannot find task with id ...: task is null"}

## Differences from the compatible API

The native API has no tenants, forms, saved filters or login helpers (listed with reasons in `wf.http.native-coverage-test`), and no separate history API (use `open=false` and the run's events). Migration dry runs are a compatible-API feature only.
