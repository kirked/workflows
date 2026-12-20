# Workflow Engine: Implementation Plan

How we build the system described in [DESIGN.md](DESIGN.md). Section references (such as "D5.3") point there. Tables and columns are in [STORAGE.md](STORAGE.md).

## 1. Approach

- Each phase ends with something that runs and has explicit exit criteria.
- The preflight scanner comes early. Running it on your real models tells us which BPMN elements, expressions and delegates matter, and later phases are ordered by its results.
- Differential tests against a Camunda 7.24 container start in phase 0 and grow with each phase.
- A phase is finished when its tests pass, its endpoints validate against the OpenAPI schemas, and its documentation is updated.

### Milestones

| Milestone | After phase | What works |
| --- | --- | --- |
| M1: Inventory | 1 | Models parse; the preflight report describes your existing estate |
| M2: Workers | 5 | Existing external task workers run unchanged against the engine, on a cluster |
| M3: Feature complete | 10 | All BPMN, DMN, human task, history and operations features in the MVP, through both APIs |
| M4: MVP in production | 12 | Import rehearsed and verified; load, failover and security checks passed |

### Dependencies

```
0 -> 1 -> 2 -> 3 -> 4 -> 5 -> 6 -> 10 -> 11 -> 12
          |              |
          |              +--> 8 (human tasks)
          |              +--> 9 (history)
          +--> 7 (DMN; attaches to the engine after 3)
```

Phases 7, 8 and 9 can run in parallel with 6. Phase 11 also needs 7, 8 and 9, because it fills their tables.

## 2. Project layout

```
deps.edn
build.clj
resources/
  config.edn              aero, profiles: local, test, prod
  logback.xml
  migrations/             ragtime SQL, same ids in both
    postgres/  h2/
  sql/                    HugSQL, one file per table (D6.9)
    common/  postgres/  h2/
  openapi/camunda-7.24.json
src/wf/                   namespaces from D3.1
dev/                      user.clj, schema generator
test/
  unit/  integration/  contract/  differential/  cluster/
  models/                 BPMN and DMN fixtures
```

Each statement lives either in `sql/common` or, under the same file and statement name, in both `sql/postgres` and `sql/h2`:

```sql
-- sql/postgres/jobs.sql
-- :name extend-lock :<! :1
UPDATE wf.jobs SET lock_until = :until
WHERE job_id = :job-id AND lock_owner = :owner
RETURNING job_id, lock_until

-- sql/h2/jobs.sql
-- :name extend-lock :? :1
SELECT job_id, lock_until FROM FINAL TABLE (
  UPDATE wf.jobs SET lock_until = :until
  WHERE job_id = :job-id AND lock_owner = :owner)
```

`wf.store.sql` loads `common` and the configured dialect with `hugsql.core/map-of-db-fns` and returns one map, which is passed as an argument. Nothing is interned into namespaces with `def-db-fns`, so both databases can be loaded at once.

## 3. Dependencies

Versions checked on 2026-12-15.

```clojure
{:paths ["src" "resources"]
 :deps
 {org.clojure/clojure                      {:mvn/version "1.12.8"}
  org.clojure/data.xml                     {:mvn/version "0.2.0-alpha11"}
  metosin/malli                            {:mvn/version "0.20.4"}
  metosin/reitit-ring                      {:mvn/version "0.11.0"}
  metosin/reitit-malli                     {:mvn/version "0.11.0"}
  ring/ring-core                           {:mvn/version "1.15.6"}
  ring/ring-jetty-adapter                  {:mvn/version "1.15.6"}
  com.github.seancorfield/next.jdbc        {:mvn/version "1.4.72"}
  com.layerware/hugsql-core                {:mvn/version "0.5.3"}
  com.layerware/hugsql-adapter-next-jdbc   {:mvn/version "0.5.3"}
  com.zaxxer/HikariCP                      {:mvn/version "7.1.0"}
  org.postgresql/postgresql                {:mvn/version "42.7.15"}
  dev.weavejester/ragtime.next-jdbc        {:mvn/version "0.12.1"}
  aero/aero                                {:mvn/version "1.1.6"}
  mount/mount                              {:mvn/version "0.1.24"}
  com.cnuernber/charred                    {:mvn/version "1.050"}
  hato/hato                                {:mvn/version "1.0.0"}
  diehard/diehard                          {:mvn/version "0.12.1"}
  tick/tick                                {:mvn/version "1.0.3"}
  camel-snake-kebab/camel-snake-kebab      {:mvn/version "0.4.3"}
  com.brunobonacci/mulog                   {:mvn/version "0.10.1"}
  ch.qos.logback/logback-classic           {:mvn/version "1.6.8"}
  net.logstash.logback/logstash-logback-encoder {:mvn/version "9.0"}
  buddy/buddy-sign                         {:mvn/version "3.6.1-359"}
  buddy/buddy-hashers                      {:mvn/version "2.0.167"}
  org.camunda.feel/feel-engine$scala-shaded
  {:mvn/version "1.19.3"
   :exclusions  [org.scala-lang/scala-library com.lihaoyi/fastparse_2.13]}
  com.cronutils/cron-utils                 {:mvn/version "9.2.1"}}
 :aliases
 {:dev   {:extra-paths ["dev"]}
  :local {:extra-deps {com.h2database/h2 {:mvn/version "2.5.252"}}}
  :test  {:extra-paths ["test"]
          :extra-deps
          {lambdaisland/kaocha          {:mvn/version "1.91.1392"}
           org.clojure/test.check       {:mvn/version "1.1.3"}
           http-kit/http-kit            {:mvn/version "2.9.0"}
           org.testcontainers/testcontainers-postgresql {:mvn/version "2.0.5"}}}}}
```

Notes:

- `data.xml` 0.2.x has long carried an alpha label, but the 0.0.8 release has no namespace support, which BPMN requires.
- The shaded FEEL jar bundles Scala, but its POM still lists it; the exclusions keep the duplicate out.
- FEEL stays pinned to the version in Camunda 7.24. Upgrades need a differential test run.
- H2 is only in the `:local` alias, used for development, tests and the local uberjar (`clojure -M:dev:local`). The production build does not contain it.
- Only `wf.http.jetty` refers to Jetty. Installations that use another server exclude `ring/ring-jetty-adapter` and name their own adapter in the configuration (D3.4).
- Licences are summarised in D3.3. CI checks them and generates the third-party notices file.
- Hashing and signing (SHA-256, Ed25519) use the JDK; no extra library is needed.

## 4. Phases

### Phase 0: Foundations

1. `deps.edn`, `build.clj` (production and local uberjars), formatting and clj-kondo configuration, CI with the licence check.
2. `wf.system`: mount states, aero configuration with a Malli schema, startup failure on invalid values.
3. mu-log publisher to SLF4J; Logback JSON output.
4. HikariCP, HugSQL and ragtime with the directories in section 2, and `wf.store.dialect`. On PostgreSQL 16: advisory lock for migrations; the schemas `wf` and `wf_part`, and the three roles in STORAGE.md section 5.
5. H2 for local use (D6.10): `local` profile, refusal in `prod`, loopback binding, startup warning. A test checks that both dialects define the same statements and that both sets of migrations give the tables, columns and nullability documented in STORAGE.md, so the dictionary cannot fall behind. CI runs store tests on both databases from here on.
6. Ring handler with reitit: liveness, readiness and the Camunda-style error format. Server adapters (D3.4):
   - Adapter loading by name, with a clear startup error if it is missing.
   - `wf.http.jetty`: pass a `VirtualThreadPool` as `:thread-pool`, since the Ring adapter has no option for virtual threads, and set its concurrency limit, which otherwise defaults to 200. Remove the `Server` header.
   - `:wf.http/client-gone?`: a Jetty handler inserted through `:configurator` reads from the connection without blocking; end of stream means the client has gone. Read the request body in full first. Call the next handler directly, because `proxy-super` is not safe under concurrent requests.
   - Adapter test suite: large bodies in a small heap, many waiting requests, a wait longer than the idle timeout, disconnects. Run it on Jetty and, as the second server, on http-kit with a test-only adapter; there the large body cases are skipped, since it holds bodies in memory.
   - A clj-kondo rule that forbids Jetty and servlet classes outside `wf.http.jetty`.
7. OpenAPI document in the repository; dev tool that generates Malli schemas from it.
8. Differential harness: start Camunda 7.24 and this service, send the same requests, normalize ids and timestamps, compare.
9. `wf.id` (D6.8): UUIDv7 generator and the conversions between API text and UUID, with generative round-trip tests. Both are a few lines of Clojure; PostgreSQL 16 has no UUIDv7 function, and the JDK gives no help before version 26.

**Exit:** the service starts from an uberjar with only PostgreSQL present, and the local build starts with no external service at all; `GET /engine-rest/version` and `/engine` pass the differential harness. The production uberjar contains no H2 classes.

### Phase 1: Models and preflight

1. `wf.xml`: DTD and entity blocking, size and depth limits.
2. Malli schema for the model; BPMN parser for every element in D4.2, including elements the engine cannot run yet.
3. `wf.el`: lexer, precedence parser, EDN AST, evaluator, coercion rules, allowlisted methods and functions.
4. FEEL parsing through the FEEL engine, for DMN and for BPMN conditions, mappings and script tasks (D4.4).
5. Semantic validation with element ids and line numbers (`data.xml` supplies locations).
6. DMN parser to EDN; no evaluation yet.
7. Preflight scanner (D11.3 step 1) over a directory of files or a Camunda database, producing EDN and Markdown. It inventories bean methods with their argument counts and usage, expression languages, scripts, Camunda 8 models, form references, tenants, id formats and Java-serialized variables, and writes a skeleton handler registry.

**Exit:** every model you can provide either parses or appears in the report with a reason. EL fixtures recorded from Camunda pass. Hostile XML samples are rejected.

**Decision point:** review the report. Confirm the answers to Q2 (scripts) and Q6 (FEEL in BPMN), size the bean and delegate porting work, and reorder phases 5 to 8 if needed.

### Phase 2: Core engine

Pure code, no database.

1. Schemas for state, events and commands.
2. FEEL evaluation adapter and value mapping, covering dates, durations, contexts and lists. Conditions need it here; DMN uses it in phase 7.
3. `evolve`, then `decide` for: none start and end events, all non-service wait states as generic tokens, exclusive, parallel and inclusive gateways, embedded subprocesses, terminate end.
4. Variable scoping and input/output mappings, in JUEL and FEEL; FEEL script tasks.
5. Event waits: message, timer, signal; event-based gateway; interrupting and non-interrupting boundary events.
6. Error events and propagation through scopes.
7. An in-memory driver that runs the decide/invoke/evolve loop for tests and the REPL, including re-running `decide` with bean results (D4.4).
8. Generative tests for the invariants in D12.

**Exit:** invariants hold over generated models and command sequences. The inclusive gateway join matches Camunda on a dedicated fixture set, as it is the hardest rule to get right.

### Phase 3: Persistence and runtime API

1. Migrations for the 21 tables in STORAGE.md, for both databases, including the unused `tenant_id` columns and uniqueness rules (D9.4). On PostgreSQL, partitions by `open` and month with automatic creation ahead of time (D6.2).
2. Malli-driven encoding of events, state and variables to JSON; event version upgrade hook. One event per variable value, with no copies in other events (D6.3).
3. Hash chain on every event, with `tenant_id` among the hashed fields and UUIDs hashed as 16 bytes; a transaction id obtained before any event id, which sealing relies on (D6.5). This and the event layout in step 2 come first because neither can be changed for events already written.
4. Command service: root lock, load, loop, append, project, notify; one retry on SQL state `40001`, raised when the run ended while the command waited (D5.3).
5. Projections to the derived tables, including closing rows, and the `rebuild` command, which honours `:history/deleted`.
6. Deployment endpoints: multipart, duplicate filtering, changed-only, cascading delete in `:hide` mode.
7. Query builder: filters, sorting, paging and counts from HugSQL snippets.
8. Process definition, process instance, execution, variable instance, message, signal and event subscription endpoints. Asynchronous variants wait for phase 10.
9. Native API (D8.4): the command endpoint, the generic list and read endpoints with cursor paging, deployments, files, a run's events and the schema document, in EDN and JSON. Later phases add their commands and resources to it as they add them to the compatible API.

**Exit:** start, inspect, signal, correlate and delete work over REST and match Camunda. The same scenarios work through the native API, and both APIs show the same data. Rebuilding the derived tables gives identical rows. Concurrent commands on one run produce a gapless event sequence with a valid hash chain. On PostgreSQL, the service role cannot update or delete events. The API tests also pass on H2. No variable value appears in any event other than its own `:variable/set`, apart from decision inputs and outputs.

### Phase 4: Identity and access

Placed before most query endpoints exist, since adding authorization to finished queries is far more work.

1. Local users, groups, memberships; password hashing; verification of Camunda hashes; lockout after repeated failures.
2. One principal shape for every method (D9.1).
3. Direct mode: OIDC discovery and key rotation, JWT checks, claim and group mapping, refusal of tokens that match a local account unless linked; Basic with a short-lived cache.
4. Upstream mode with mandatory proof of origin.
5. Authorization rules with Camunda's precedence and automatic rules, applied in the query builder and command service.
6. Roles for local accounts (D9.2): the starting groups and their rules, and the `create-admin` command.
7. User, group, identity and authorization endpoints.

**Exit:** a matrix of rule combinations gives the same allow/deny results as Camunda, and the same results whether the user arrives by Basic, token or upstream header. Each starting role can do what D9.2 lists and nothing more, checked against every endpoint that exists and extended as later phases add them. Removing a membership or changing a password takes effect on the next request. Spoofed identity headers are refused.

### Phase 5: Jobs, external tasks and service logic

1. Job claiming, lock ownership check on commit, concurrency limit, notifications through the dialect layer, fallback poll.
2. `asyncBefore`, `asyncAfter`, exclusive jobs, priorities, retry cycles, incidents.
3. Timers: dates, durations, ISO 8601 cycles and cron; timer start events, where a new version's start timers supersede the previous version's and jobs of existing runs are untouched.
4. All external task endpoints, including long polling, client disconnects where the adapter reports them, and release of waiting requests at shutdown. `POST /api/jobs/claim` uses the same code.
5. Handler registry, delegates, beans, listeners, field injection, detached mode.
6. HTTP connector with diehard policies and the host allowlist; reject `soap-http-connector` at deploy.
7. Job, job definition and incident endpoints.
8. Language registry (D4.5) and the evaluator protocol; a benchmark of worker-process evaluation latency before building the isolated mode.

**Exit (M2):** official Java and JavaScript external task clients run unmodified. With three nodes and random kills, no job is lost and no result is committed twice. Throughput meets the target in section 6.

### Phase 6: Advanced BPMN

1. Multi-instance, sequential and parallel, with completion conditions and Camunda's `nrOf...` variables.
2. Call activities: binding types, variable mappings, business key, error propagation, cancellation in both directions.
3. Event subprocesses.
4. Escalation, link and conditional events.
5. Compensation and transaction subprocesses.

**Exit:** the BPMN coverage table in D4.2 is fully covered by differential scenarios. Nested combinations (such as a multi-instance call activity inside a transaction) are included.

### Phase 7: DMN

1. Decision tables with all supported hit policies and aggregations; literal expressions; requirement graphs.
2. Business rule tasks with result mapping and version binding.
3. Decision and decision requirements endpoints; insert-only decision history.

**Exit:** Camunda's own DMN example tables and your deployed decisions give identical results, including error cases.

### Phase 8: Human tasks

1. Task lifecycle: create, claim, assign, delegate, resolve, complete, BPMN error, escalation; due and follow-up dates.
2. Task listeners, including timeout listeners.
3. Participants (Camunda's identity links), comments, attachments, standalone tasks (including ids chosen by the client) and subtasks.
4. Form keys returned as task data; no other form support in the MVP.
5. Task queries, including `or` queries and variable filters; saved filters.

**Exit:** your custom application's task flows pass against the engine. Task list queries meet the latency target on a million-task data set.

### Phase 9: History and audit

1. Historic query endpoints, over the same tables as the runtime ones.
2. Variable details, job log, external task log, identity link log and user operation log, as queries on events.
3. Sealing job with the rule for late commits (tested with concurrent and rolled back writers), Ed25519 signatures with key rotation, external anchor, `verify` command and scheduled check.
4. Deletion calls in `:hide` mode, with Camunda's status codes and permissions (D6.7).
5. Time to live: removal times, endpoints on process and decision definitions, cleanable reports, cleanup job with window and per-definition enforcement.
6. `clean` process for `:erase` and `:purge`: `removal` jobs, tombstones, whole-partition drop; `redact`. On H2 the same work runs inside the service, deleting rows.
7. `archive` (PostgreSQL only) with export, detach, drop, restore and `--move-open`; rewriting exports after erasure.
8. Metrics endpoints.

Bulk deletion and the `set-removal-time` operations are batches, so they follow in phase 10.

**Exit:** all history operations except those batches validate against the schema. Deletion and time to live give the same API results as Camunda in differential tests. After a deletion in each mode, `verify` passes and `rebuild` does not bring the data back; after `:erase` and `:purge`, a search of the database and exports finds no trace of the values. Every kind of direct change to sealed events is detected, including removal of whole streams. A period can be archived, dropped and restored without blocking live work, and verifies at each stage.

### Phase 10: Operations

1. Run modification: start before, start after, start transition, cancel. Done: `:run/modify` (engine, native command, `POST /process-instance/{id}/modification`, `/modification/execute`; the asynchronous variants belong to the batches). The command carries instructions, `skip-custom-listeners?`, `skip-io-mappings?`, `annotation` and `silent?` (no user operation log entry, as in the synchronous bulk call); the event `:run/modified` keeps them without values, and the changes follow as ordinary step, flow and variable events. Cancelling the last live activity ends the run as canceled. Generative tests with random modifications are in `unit.wf.engine.generative.modification-test`; differential scenarios in `differential.modification-test`.
2. Version migration. Done: `POST /migration/generate`, `/validate` and `/execute` (synchronous; the asynchronous variants belong to the batches) and the native command `:run/migrate`. `wf.engine.migrate` is the pure part (Camunda's activity compatibility rules, failure texts and `mapEqualActivities`); `wf.http.migration` has `generate`, `validate-plan` and `migrate` for the batches to reuse. The command carries the target definition, instructions (with `update-event-trigger?`), plan variables and the skip flags. The engine cancels armed tokens that are not kept, emits `:run/migrated` (token renames and moves, scopes added and dissolved, steps to re-arm), then arms missing boundaries and event subprocess starts of the target and re-arms catch events with an updated trigger. The projection moves open rows of steps, tasks, incidents, subscriptions and jobs (with their job definitions) to the target; finished history keeps the source. Unmapped tokens fail with ENGINE-23004 and change nothing. Generative tests: `unit.wf.engine.generative.migration-test`; differential scenarios: `differential.migration-test`. Also fixed: an async-before token has no historic activity instance until its job runs, and an async-after step is finished in history when its job is created, as in Camunda.
3. Restart of finished runs. Done: `POST /process-definition/{id}/restart` (synchronous; `restart-async` belongs to the batches, which reuse `wf.http.restart/restart`) and the native command `:run/restart`. Each new run is an ordinary `:run/start` that carries `instructions` (run through `modify!` instead of the start event), `restarted-from`, the skip flags and, on the first run of a call, `restart-count`; the runs of one call share an operation id. `wf.service.instance/restart!` validates all runs first (history read, then start rights), then starts them, taking variables from the original's events (last values, or the initial ones). The projection fills `runs.restarted_from`, which history shows as `restartedProcessInstanceId`, and the user operation log shows `RestartProcessInstance` (`nrOfInstances`, `async`) before the `Create` entries. Tests: `wf.restart-test` (seeded random restarts, rebuild equals the live tables, hash chains) and `differential.restart-test`.
4. Batches: seed, execute and monitor work; suspension; all asynchronous endpoints left from earlier phases, including bulk history deletion and `set-removal-time`. Done: a batch is a `:batch` stream (`:batch/created` holds the configuration and every item; `seeded`, `executed`, `monitored`, `ended`, `suspension-set` and `deleted` follow), projected to `batches`. Its work runs as `batch` jobs in the job executor (kind `batch`, `batch_id` set, no run; each batch has a seed, a monitor and a type job definition derived from its id); each execution job runs in one transaction through the command service's `:batch-runner` (`wf.http.batch/runner`), so it commits or rolls back whole, and failures follow Camunda's retries and incidents. Endpoints: `/batch` (list, count, get, suspended, delete with `cascadeToHistory`, statistics), `/history/batch` (list, count, get, delete, cleanable report, `set-removal-time`), and the asynchronous forms of process instance delete, suspend, job retries, variables, message, modification, migration, restart, `/job/retries`, `/external-task/retries-async`, historic process and decision instance deletion, the three `set-removal-time` endpoints and the two historic-query-based ones. The user operation log of a batch is rebuilt from its events, so entries survive deletion of its row. Native: resource `batches` and commands `:batch/suspend`, `:batch/activate`, `:batch/delete`. Differential scenarios: `differential.batch-test`; integration: `wf.batch-test`. Not provided: tenants, `deleteReason` of a historic batch.

5. Exit audit. Done: `wf.http.coverage-test` derives the groups from the OpenAPI document (399 operations: 17 Tenant and Telemetry tagged are not provided; the 15 process definition form operations and the 5 task form operations are deferred; the other 362 are the MVP), matches every operation to a mounted route and fails when an MVP operation has none; the table is `test/integration/wf/http/api-coverage.tsv` (regenerate with `(wf.http.coverage-test/write-table!)`). Result: 362 implemented, 20 deferred, 17 not provided, 0 missing. Added in the audit: `DELETE /job/{id}`, `POST /job/{id}/duedate/recalculate`, execution `signal`, `create-incident`, message subscription `get` and `trigger`, process definition `statistics` and `static-called-process-definitions`, `redeploy`, `/deployment/registered`, `/schema/log`, `/identity/password-policy`, `DELETE /metrics/task-worker`, `GET /task/report/candidate-group-count`, the process instance duration, task and decision requirements history reports, user operation `set-annotation` and `clear-annotation`, and the binary data of historic variables and details. Native additions: commands `:job/delete`, `:job/recalculate-due-date`, `:incident/create`, `:operation/annotate`, `:history/delete-run`, `:history/delete-variable` and `:history/delete-decision`, each with a matrix row in `wf.http.authz-test`. Native completion: redeploy, `set-removal-time`, history cleanup, external task commands, `message/trigger`, `batch/create`, the reports under `/api/reports`, and the `external-tasks` and `subscriptions` resources; `wf.http.native-coverage-test` derives the compatible-to-native mapping from the table and fails on a gap.

**Exit (M3):** all 362 MVP operations are implemented, and the native API covers everything the engine does. The failure handling tasks in D8.3 are rehearsed with the people who use Cockpit today. Modification and migration keep the core invariants in generative tests (`unit.wf.engine.generative.modification-test` and `migration-test`, in the default unit suite; `wf.batch-test/batches-match-direct-execution` runs the same kinds of change through batches).

### Phase 11: Camunda 7 import

All items are built (`wf.import.*`, the `import` subcommand, `GET /api/status/import`, `docs/IMPORT-RUNBOOK.md`). The `^:docker` test `wf.import.import-test` runs Camunda 7.24 from `camunda/dist` in a JDK 21 container on a PostgreSQL container, leaves one run at each wait state, imports into H2 and PostgreSQL, finishes the run in both engines and compares variables and started steps. `wf.import.history-test` compares the compatible history API on imported runs with Camunda (also for a run that finished before its earlier history arrived), and covers delta, withdraw, add, pause, the rate and the skip of deleted history. `wf.bench.history` times commands while history is imported (numbers below).

1. Source reader for PostgreSQL, read-only, converting ids with `wf.id`. Test sources with UUID, numeric and custom ids; the last keep working for lookups but are shown as UUIDs (D6.8).
2. `definitions` scope: deployments, identity, authorizations, filters.
3. Execution tree translation for every wait state, with the skip-and-report rule.
4. `running` scope: variables (one event each), tasks, jobs, subscriptions, incidents, locks, and open `steps` rows.
5. Warm copy as held runs, source fingerprints, delta import and activation (D11.3).
6. `import_items` for resuming, verification report, dry run with stub handlers.
7. Background history (D11.5): selection file, event conversion loaded with `COPY`, past partitions, removal times, skipping runs already deleted here, throttling, pause and resume, progress endpoint.
   First numbers (`wf.bench.history`, laptop, Docker on colima, 4000 finished runs, 56000 history rows, one PostgreSQL and a single command stream): `:run/start` p99 69 ms and task completion p99 40 ms with no import; with the import at full speed (322 rows/s here) 47 ms and 27 ms; capped at 2000 rows/s the same. The import did not slow commands measurably, but the cap did not bind and the pause threshold was not reached, so they are exercised only by `history-test` with a fake clock and probe. The sustained 500 steps/s and `fetchAndLock` wake-up targets are not measured here; they need the sized two-node setup of phase 12.
8. Runbooks for each scope: preparation, warm copy, quiesce, delta, verify, activate, abort, sign-off.
9. Follow-ups, tested by `wf.import.extras-test` (`^:docker`, H2 and PostgreSQL, in `:hide`, `:erase` and `:purge`): definitions suspended in the source are imported suspended; file variables (live and history, up to `:variables :max-binary-bytes`) download byte for byte through `/engine-rest` and `/api`; deleting a single imported historic variable, or all of a run's, reaches the history stream, erases it with its file and survives rebuild and `verify`; `GET /api/runs/{id}/events?stream=history`.
10. Gaps closed, tested in `wf.import.import-test` against Camunda: runs waiting at an inclusive join (one, two of three, two of two arrivals) and runs holding compensation (plain activities, sub-processes with their variables, transactions with a later cancel, multi-instance bodies, compensation event subprocesses) finish with the same path and variables, and the subscriptions arrive in Camunda's order.
   Still skipped and reported: a compensation already running at the import (its handler and thrower steps), Java-serialized variables and oversize files.

**Exit:** for each construct and wait state, a run started in Camunda and imported finishes with the same path and variables as one left in Camunda. Background history runs at full rate while the latency targets in section 6 hold, and gives the same result when runs finish before their earlier history arrives. Two consecutive rehearsals on a clone of your database give clean reports and a measured downtime.

### Phase 12: Production readiness

1. Load, soak and failover tests at target scale; index and query tuning.
2. Security review: XML, expressions, authentication, authorization, outbound calls, both APIs, dependency and licence scan.
3. Dashboards, alerts, backup and restore drill, rolling upgrade test behind a load balancer. Check its idle timeout against long polls, and whether it passes on client disconnects.
4. Documentation: operations guide, native API guide, handler porting guide, list of known differences from Camunda 7.

**Exit (M4):** targets in section 6 are met and the import runbook has been rehearsed end to end.

### After the MVP

Not scheduled:

- Scripts in languages other than FEEL; a sandboxed language must be chosen first.
- Forms (20 operations).
- TLS at the service, including mutual TLS as proof of origin. The default Jetty adapter already has the options; what remains is configuration, certificate renewal and tests.
- An operations UI over the endpoints in D8.3.
- Multi-tenancy. The groundwork is in D9.4; what remains is tenant memberships and endpoints, filtering, inheritance by runs, and import.

## 5. Porting Java delegates and beans

Runs alongside phases 5 to 11, driven by the preflight inventory.

1. List every class, delegate expression and bean method with its usage count and number of open runs.
2. Choose per item: Clojure handler, HTTP connector, or external task worker (often easiest for logic that must stay in Java).
3. Port using the pattern in D5.5 and test with the in-memory driver.
4. Register under the original name, so models need no edits.

Bean methods used in conditions and mappings must stay in-process, since an expression cannot wait for a worker. Port these first; every path through the model depends on them.

A delegate that calls Camunda services such as `RuntimeService` needs redesign, usually by returning variables or sending a message through the API.

## 6. Performance targets

Proposed; confirm against your real load.

| Measure | Target |
| --- | --- |
| Sustained step completions, two nodes | 500 per second |
| External task complete, p99 | 100 ms |
| `fetchAndLock` wake-up after task creation, p99 | 250 ms |
| Task list query at 1 million open tasks, p95 | 200 ms |
| Recovery of a dead node's work | Within one lock duration |
| Effect of history size on the targets above | None measurable with 100 million closed rows and 60 periods |
| History query without a month, 60 periods, p95 | 200 ms |
| Time from commit to signed seal | Under 2 minutes |

Each phase from 3 onward adds its scenarios to a benchmark that runs in CI, so regressions show up early. All measurements are on PostgreSQL. First results for the schema alone are in STORAGE.md section 8.

## 7. First steps

1. Find out the Camunda version (Q1) and engine names (Q3):

   ```bash
   curl -s https://your-camunda-host/engine-rest/version
   ```

   ```bash
   curl -s https://your-camunda-host/engine-rest/engine
   ```

2. Decide where seals are anchored and who holds the key (Q4), and whether deletion must erase personal data (Q5), before phase 9.
3. Check which FEEL models are for Camunda 8 (Q6): they contain `zeebe:` extensions. From the directory holding your models:

   ```bash
   grep -rl "camunda.org/schema/zeebe" --include="*.bpmn" .
   ```

4. Provide sample BPMN and DMN files, and if possible a clone of a Camunda database, for phase 1.
5. Start phase 0.
