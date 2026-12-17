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

## Scenarios

EDN vector; format documented at the top of `scenarios.edn`. Steps can save values from a response (`:save`) for later `${var}` use, and `:ignore` paths that legitimately differ.

`events.edn` (run by `events_test.clj` against an in-process H2 target) covers messages, signals, conditions and event subscriptions. By design these differ from Camunda and are not asserted:

- `tenantId` on `/signal` and `/condition` is refused (400); tenants are not supported.
- Conditional start events have no subscription and are not listed by `/event-subscription`.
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

External tasks (`/external-task`) are compared by hand, not by a scenario. By design these differ from Camunda:

- `retries-async`, `historicProcessInstanceQuery` and tenants are not provided.
- Message throw and end events with `camunda:type="external"` create no external task.

Jobs, job definitions and incidents (`/job`, `/job-definition`, `/incident`) were also compared by hand. By design these differ from Camunda:

- Batch retries (`POST /job/retries`, `/process-instance/job-retries`), `DELETE /job/{id}` and due date recalculation are not provided.
- Delayed suspension (`executionDate`) is refused (400).

## OpenAPI schemas

`dev/wf/openapi.clj` generates Malli schemas (`resources/openapi/camunda-7.24.malli.edn`) from `resources/openapi/camunda-7.24.json`. Regenerate with `(wf.openapi/write!)`; `openapi_test.clj` fails if the file is stale.

## Authorization

`differential.authz` creates every rule combination of `differential.authz-matrix` in a Camunda 7.24 with authorization and REST authentication on, asks it for its decisions and records them in `recorded/authz-matrix.edn`. `wf.authz-test` replays the recording without Camunda. To record again, use a copy of the distribution with these added to `configuration/default.yml`, on a fresh database:

    camunda.bpm.authorization.enabled: true
    camunda.bpm.run.auth.enabled: true

    CAMUNDA_URL=http://localhost:8080 clojure -M:dev:test -m differential.authz

As in Camunda's default `authorizationCheckRevokes: auto`, a global rule that lacks a permission denies it only once the user or one of their groups has some revoke rule.
