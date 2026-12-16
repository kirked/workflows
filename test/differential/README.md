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

## OpenAPI schemas

`dev/wf/openapi.clj` generates Malli schemas (`resources/openapi/camunda-7.24.malli.edn`) from `resources/openapi/camunda-7.24.json`. Regenerate with `(wf.openapi/write!)`; `openapi_test.clj` fails if the file is stale.
