# Differential tests

Runs each scenario in `scenarios.edn` against Camunda 7.24 and the target service, normalizes ids (UUIDs numbered by first appearance) and timestamps, and diffs status, media type and JSON body.

## Run

    clojure -M:dev:test -e "(require 'clojure.test 'differential.harness-test) (clojure.test/run-tests 'differential.harness-test)"
    clojure -M:dev:test -m differential.harness

| Env | Meaning |
| --- | --- |
| `CAMUNDA_URL` | Use a running Camunda instead of a container |
| `CAMUNDA_DIST` | Extracted Camunda 7.24 Run distribution (`camunda-bpm-run-7.24.0.tar.gz` from downloads.camunda.cloud); copied into a JDK container and started with `internal/run.sh start` (H2) |
| `CAMUNDA_JDK_IMAGE` | JDK image for `CAMUNDA_DIST`; default `eclipse-temurin:21-jre` |
| `CAMUNDA_IMAGE` | Prebuilt image used when `CAMUNDA_DIST` is unset; default `camunda/camunda-bpm-platform:7.24.0` |
| `TARGET_URL` | Service under test; default `http://localhost:8081` |
| `TARGET_START=1` | Start the target with `wf.system/start`, resolved lazily; `wf.system/stop` is called afterwards |

With colima, Testcontainers may need `DOCKER_HOST=unix://$HOME/.colima/default/docker.sock` and `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock`.

The differential test skips with a message when Docker is unavailable and `CAMUNDA_URL` is unset.

## Import test

`test/integration/wf/import` reuses the approach for the Camunda importer: `wf.import.camunda` starts a copy of `camunda/dist` in a JDK 21 container on a PostgreSQL container (`CAMUNDA_DIST`, `CAMUNDA_JDK_IMAGE` override), `wf.import.import-test` (`^:docker`) compares the continuation of imported runs with runs left in Camunda.

## Scenarios

EDN vector; format documented at the top of `scenarios.edn`. Steps can save values from a response (`:save`) for later `${var}` use, and `:ignore` paths that legitimately differ.

`events.edn` (run by `events_test.clj` against an in-process H2 target) covers messages, signals, conditions and event subscriptions. By design these differ from Camunda and are not asserted:

- `tenantId` on `/signal` and `/condition` is refused (400); tenants are not supported.
- A conditional start condition shared with another definition deploys; Camunda rejects the second.
- A broadcast signal commits one transaction per run, not one for all.
- `processVariablesLocal` and `processVariablesToTriggeredScope` are merged into `processVariables`.
- Expression error messages differ.
- Untyped object values are stored as JSON.

The `:runtime` scenario covers definitions, instances and variables. By design these differ from Camunda:

- `startForm` is 404 (forms are deferred).
- Object and Json values are returned serialized, whatever `deserializeValues` says; Java-serialized and untyped map or array values are refused or stored as JSON; invalid Json text is refused.
- A numeric or boolean value in a GET `variables` filter matches numbers and booleans; Camunda compares it as a string.
- Execution ids of steps differ from the process instance id; the instance id is also accepted as an execution id.
- Scheduled suspension (`executionDate`), start instructions and tenants are refused (400).
- File variables, compared by hand: a bad File value is 400 (Camunda 500) and so is bad base64 (Camunda stores it as empty); the lowercase `mimetype` the JavaScript client sends is read (Camunda ignores it); values over the size limit are 413; downloads add `nosniff` and a sandbox policy, and Bytes are attachments too. A multipart upload needs a filename on its `data` part, and takes `valueType` `File` or `Bytes` only (no serialized objects).
- An empty start body is accepted.

`multi_instance_test.clj` compares multi-instance scenarios. By design these differ from Camunda and are normalized:

- A collection named by variable may be a Json array; Camunda needs a Java list.
- A parallel instance's `loopCounter` and element variable belong to its own activity instance, not the body's, and are removed when it ends.
- Camunda lists the finished instances of a multi-instance body, and asyncs waiting in one, as transition instances; only waiting async continuations are here.

`modification_test.clj` compares process instance modification scenarios (instructions, errors, variables, listeners, multi-instance, async, events, call activities, compensation, the user operation log, `/modification/execute`). Camunda needs a login (`CAMUNDA_USER` and `CAMUNDA_PASSWORD`, default demo) for the log; set `MOD_ONLY=basic,errors` to run some scenarios. By design these differ from Camunda:

- Gateway arrivals added by `startTransition` are one historic entry here, one per arrival in Camunda; armed boundary and event subprocess start events have rows here before they fire.
- A local variable given for a start of a plain activity lands in the nearest enclosing scope.
- `/modification/execute` writes no user operation log entry, as in Camunda; `processInstanceQuery` filters are those of `GET /process-instance`.

`migration_test.clj` compares process instance migration (`/migration/generate`, `validate` and `execute`) against Camunda: generated plans (sorted), validation failure texts, execution errors and reports, and the instance after a migration (tree, kept ids, tasks, external tasks, jobs and their definitions, subscriptions, variables, history, user operation log, call activities, suspended instances, queries). `MIG_ONLY=generate,validate` runs some scenarios. By design these differ from Camunda: the order of generated instructions (sorted), and a null plan or an instruction without activity ids (400 here, 500 in Camunda).

`restart_test.clj` compares restart of finished runs (`/process-definition/{id}/restart`): the new instances (business key, start activity, variables, tasks, history), the validation errors in Camunda's order, restart by query, initial variables, canceled runs, a suspended definition and the user operation log. `RST_ONLY=basic,errors` runs some scenarios. By design these differ from Camunda: the runs of one call are started in the order given (Camunda uses a hash set), so Camunda's quirk of the variables of a previous run leaking into the next one in the same call is not reproduced; an unknown instruction type is a 400 whose body is Jackson's text in Camunda (only the status is compared); a first instruction's `ancestorActivityInstanceId` is not checked.

`batch_test.clj` compares batches (`/batch`, `/history/batch` and the asynchronous endpoints): batch DTOs, job definitions and jobs of a batch, statistics, suspension, failure and incident handling, deletion with and without history, every batch type, error messages, removal times, the cleanable batch report and the user operation log. `BAT_ONLY=lifecycle,types` runs some scenarios. User ids of batches are not compared.

`call_activity_test.clj` compares call activity scenarios. By design these differ from Camunda:

- A called instance's start, end and cancellation are applied after the caller's command, in the same transaction.
- A finished instance of a parallel multi-instance call activity drops its variables at once, not when the body ends.
- Output mappings do not run when a call activity is interrupted.
- `camunda:variableMappingClass`, `variableMappingDelegateExpression` and `caseRef` are refused at deployment.

External tasks (`/external-task`) are compared by hand, not by a scenario. By design these differ from Camunda:

- `historicProcessInstanceQuery` and tenants are not provided.
- Message throw and end events with `camunda:type="external"` create no external task.

Jobs, job definitions and incidents (`/job`, `/job-definition`, `/incident`) were also compared by hand. By design these differ from Camunda:

- Delayed suspension (`executionDate`) is refused (400).

## OpenAPI schemas

`dev/wf/openapi.clj` generates Malli schemas (`resources/openapi/camunda-7.24.malli.edn`) from `resources/openapi/camunda-7.24.json`. Regenerate with `(wf.openapi/write!)`; `openapi_test.clj` fails if the file is stale.

## Authorization

`differential.authz` creates every rule combination of `differential.authz-matrix` in a Camunda 7.24 with authorization and REST authentication on, asks it for its decisions and records them in `recorded/authz-matrix.edn`. `wf.authz-test` replays the recording without Camunda. To record again, use a copy of the distribution with these added to `configuration/default.yml`, on a fresh database:

    camunda.bpm.authorization.enabled: true
    camunda.bpm.run.auth.enabled: true

    CAMUNDA_URL=http://localhost:8080 clojure -M:dev:test -m differential.authz

As in Camunda's default `authorizationCheckRevokes: auto`, a global rule that lacks a permission denies it only once the user or one of their groups has some revoke rule.

## Compensation and transactions

`compensation_test.clj` (`cp-*` models). The comparison merges the per-instance nodes of a compensated multi-instance subprocess, drops the variables Camunda keeps listing for completed scopes, and drops the activity tree while an async compensation throw is pending.

## Event subprocesses, escalation, links and conditions

`events_subprocess_test.clj` also covers incident propagation to callers. It uses `differential.call-activity-test`'s target and Camunda (job executor off). Not asserted, by design:

- Output mappings of an activity interrupted by a conditional event do not run.
- A local variable set on an activity without its own scope lands in the enclosing scope (D8.2), so conditional events there see it.

## Coverage table (D4.2)

`coverage_test.clj` (`cov-*` models) covers the BPMN coverage table and its nestings. Run it like the other scenario tests; `CAMUNDA_URL` should have the job executor off and no deployments. Left different:

- `asyncBefore` on a joining gateway makes one job when the join is ready; Camunda makes one per arriving token.
- A failing synchronous expression leaves an incident; Camunda answers 500 and rolls back.
- Camunda's activity instance tree shows only some of the scopes around the handlers of a nested compensation; those scenarios omit the tree.

Not compared: connectors (Camunda Run lacks them), Java delegate field injection, form content, the `exclusive` flag.

## Tasks

`task_test.clj` (`task-life.bpmn`) covers the `/task` lifecycle, update, variables, task listeners including `complete` and `timeout`, the errors for finished and suspended tasks, standalone tasks with client ids, subtasks, identity links, comments (task and process instance) and attachments. `CAMUNDA_URL` should have the job executor off, no deployments and no example application (`start --rest`). Left different:

- `executionId` is the step id; Camunda gives a task whose scope has no execution of its own the process instance's.
- `complete` and `resolve` without a body work; Camunda 7.24 answers 500.
- `submit-form`, task forms and `form-variables` are deferred with forms.
- A task variable's `taskId` shows a hashed uuid for a client-chosen id.
- A process task cannot be made a subtask by `PUT`; `parentTaskId` is ignored for it.
- A group `owner` identity link is accepted and ignored; a link without a type is a candidate link.
- Comments and attachments are insert-only events: they survive a projection rebuild, and a comment on a completed task keeps no process instance ids beyond those given.
- Attachment content is stored like a file variable (same size limit); `url` attachments have no data.
- Definition versions keep counting after a cascade delete.

## Decisions and business rule tasks

`decision_test.clj` (inline models) compares Camunda's decision evaluate endpoint with `wf.dmn.eval`, compares date variables as decision inputs, runs business rule tasks on both sides and compares the `/decision-definition` and `/decision-requirements-definition` endpoints. Only the endpoint test uses `TARGET_START` (or `TARGET_URL`). The date input test always starts its own Camunda, so it needs `CAMUNDA_DIST` or the image. With `CAMUNDA_DIST` it also reads the invoice example's decisions from the distribution. A `CAMUNDA_URL` server needs `camunda.bpm.default-serialization-format=application/json`, the job executor off and no deployments. Left different:

- A failing decision (binding, evaluation or mapping) leaves an incident; Camunda answers 500 and rolls back.
- An unauthorized read of a decision or requirements definition by id is 403; Camunda answers 500.
- A history time to live set for an unknown decision definition id is 404; Camunda answers 500.
- An evaluation failure carries our message after Camunda's "Cannot evaluate decision <id>: ".
- Unknown bindings and expression syntax errors are rejected at deployment.
- Outside the mapped result variable, a whole number that fits is an `Integer` here (DESIGN 5.4).
- Date-valued results of a business rule task are date variables; Camunda stores a Java object, which its JSON serialization cannot write.

## History

`history_test.clj` (`hist-life.bpmn`) compares `/history/*` (process, activity, task, variable, incident lists with counts, sorting, paging and `orQueries`; job, external task, identity link and user operation logs; details; process definition statistics) and `/metrics`. Needs `CAMUNDA_URL` with the job executor off (`start --rest` is not required). Left different:

- Ids of users (`userId`, `assignerId`, `startUserId`), durations, `removalTime`, job definition ids, hostnames, EL error texts and worker ids on external task failure logs are not compared.
- Activity instance filters on `activityName`, `activityType` and `completeScope` match nothing; `executedJobAfter/Before` match any job event.
- The user operation log has no `Execute` job entries and is compared with `entityTypeIn`; Camunda answers 500 for `processDefinitionKey` together with `processDefinitionId`.
- `GET /history/task/{id}` and `/history/incident/{id}` do not exist in Camunda and are not mounted.
- Metric values are not compared (they accumulate across scenarios); the reporter is `wf`.

## History deletion and time to live

`history_delete_test.clj` (`hist-del.bpmn`) compares the deletions Camunda has REST routes for (`DELETE /history/process-instance/{id}`, its `/variable-instances`, `/history/variable-instance/{id}`), `PUT /process-definition/{id}/history-time-to-live` and by key, the cleanable process, decision and batch reports and `POST /history/cleanup` with its job. Needs `CAMUNDA_URL` without authorization. Left different:

- `removalTime` is not compared (the integration tests check end plus time to live); ids and dates of the cleanup job are not either.
- `GET /history/cleanup/configuration` reports `enabled: false` while `:history/ttl` enforcement is off; Camunda is always enabled.
- Time to live by key and tenant is 400 here ("Tenants are not supported"), 404 in Camunda; an unknown definition id is 404, Camunda answers 500.
- Camunda reports a running instance as 404 (not 400, as DESIGN 6.7 once said), and so do we. Deleting history needs `DELETE_HISTORY` on the definition; a caller without it gets 403 before the 404 of a running instance.
- Run in `:hide` mode; `wf.service.removal-test` checks that the API answers the same in `:erase` and `:purge`. The user operation log entries of a deleted run are not listed here, because the run is no longer found; Camunda keeps them.
- Cleanup runs at once and the job is only a record of the last run; the scheduler runs only while enforcement is on and the window is open.

## Task queries and filters

`task_query_test.clj` (`task-life.bpmn` plus standalone tasks) compares `GET` and `POST` `/task` and `/task/count` (every filter, `orQueries`, variable filters, sorting, paging, return options, error messages) and the `/filter` resource (create, read, update, delete, list, count, singleResult, `itemCount`). It needs `CAMUNDA_URL` (or the distribution) with the job executor off and no leftover tasks; the `All tasks` filter Camunda Run creates is ignored by name. Left different:

- A `GET` variable value is typed here (`n_eq_30` matches the number 30); Camunda compares text.
- Camunda drops `taskIdIn`, `withCandidateGroups` and similar fields of a saved query on read; they are kept here.
- Expressions in a saved filter evaluate `currentUser()`, `currentUserGroups()`, `now()` and `dateTime()` with plus and minus only; an expression in an `orQueries` group of an ad hoc query is 400, Camunda answers 500.
- Camunda orders NULL first when ascending; here it is last. Sorting by `id` on a client id orders by the stored uuid.
- `taskState` and `lastUpdated` are not compared: Camunda stamps a task on more edits (a local variable) than the event log does.
- `PUT /filter/{id}` without a `query` is 400; Camunda answers a 500 NullPointerException.
- Case and tenant filters match nothing; tenants are not supported.

`operations_test.clj` (`ops-main`, `ops-wait`, `ops-call` and `ops-drd`) compares the Phase 10 audit operations: `DELETE /job/{id}`, due date recalculation, execution `signal`, `create-incident`, message subscriptions and `trigger`, process definition statistics and static called definitions, redeploy, the history reports (process instance duration, task count and duration, decision requirements statistics), annotation set and clear, the candidate group count, task worker metrics, `/schema/log` and the password policy. It needs `CAMUNDA_URL` with Run authorization (`demo`/`demo`), the job executor off, `--rest` and no deployments. Left different:
- Ids in messages: the id numbering differs from Camunda's, so messages that name an id are not compared. The list of executions has one entry per run here, two (root and child) in Camunda; the scenario takes the execution from the event subscription or the task.
- User operation log entries are not compared (the target runs without a user); annotation is checked by status only, and by `wf.http.history-schema-test`.
- `GET /identity/password-policy` is 404 with a RestException body; Camunda Run answers a Spring 404 page. The schema log has one entry (version `7.24.0`, service start time).
- `DELETE /job/{id}` is 409 for a batch job (delete the batch), and due date recalculation is 409 for a start timer job.
- `create-incident` needs `UPDATE_INSTANCE`, and `signal` on a run id uses the run's only innermost step.
