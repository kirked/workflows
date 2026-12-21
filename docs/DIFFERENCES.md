# Differences from Camunda 7.24

Where this service behaves differently from Camunda 7.24 (Community Edition, the compatibility baseline), why, and what to do about it. Sources: the differential tests (`test/differential/`, which compare normalised responses against a Camunda container), [DESIGN.md](DESIGN.md) and the importer ([IMPORT-RUNBOOK.md](IMPORT-RUNBOOK.md)). A scenario file lists what is compared; this file lists what is left different on purpose. Section numbers cited as D<n> are DESIGN sections.

## Out of scope or refused

| Difference | Reason | Workaround |
| --- | --- | --- |
| Cockpit, Tasklist and Admin web apps do not work | They use internal APIs | Use the REST APIs (D8.3 maps Cockpit tasks to operations) |
| Java API, delegates, listeners, Spring beans, plugins, engine configuration | No JVM engine embedded | Port to handlers, see PORTING.md |
| Scripts other than FEEL (Groovy, JavaScript, ...) are rejected at deployment | Code execution from models; D4.5 | FEEL, a handler or an external task; or a language plugin, an explicit operator decision |
| FEEL in BPMN is Camunda 7 style (no leading `=`); external Java functions are disabled | Camunda 8 syntax is a different language; host access | Rewrite the expression |
| JUEL runs in our own interpreter with a method allowlist (D4.4) | A deployed model must not reach arbitrary JVM code | Register a bean method; unsupported method calls fail at deployment |
| Java-serialized variables are refused (400) and never imported as values | Deserialization risk (D11.6) | Store JSON or XML |
| `soap-http-connector` and other connectors are rejected; only `http-connector` exists | Not worth the dependencies | `http-connector` with an XML payload; a handler |
| Complex gateways, CMMN and cases, Camunda 8 (`zeebe:`) models are rejected | Out of scope | None |
| Multi-tenancy: `tenantId` is always null; tenant endpoints are 404; `tenantIdIn` matches nothing; creating or addressing a tenant (deployment `tenant-id`, signal and condition `tenantId`, history time to live by key and tenant) is 400 | Not supported (D9.4) | One instance per tenant |
| Forms: the 20 start and task form operations (including `submit-form`, `form-variables`, `startForm`) are 404; the task `formKey` is returned | Deferred (D1.3) | Handle forms in the client |
| Telemetry endpoints are not provided | Not applicable | None |
| Databases other than PostgreSQL 16+ (production) and H2 (local only) | D1.1 | None |
| TLS at the service itself, including mutual TLS | Load balancer terminates TLS | Terminate at the gateway |
| Expression evaluation is bounded in-process, not isolated in killable worker processes: a runaway FEEL evaluation that ignores the interrupt keeps its pool thread until it ends or the node restarts (D4.5) | The worker mode is designed, not built | Watch `wf.eval.stuck`; restrict who can deploy |
| `http-connector` refuses loopback, private, link-local and reserved addresses outside the local and test profiles (Camunda's connector calls anything) | Deployment rights must not reach the service's own network (D5.6) | Set `:allow-private` for internal services, or `:block-private? false` |

## Identifiers and shape

| Difference | Reason | Workaround |
| --- | --- | --- |
| `executionId` is the step's id, or the run's id for run-level things. It changes at every step; the run's id is also accepted where the run has a single waiting step | No execution table (D5.1, D8.2) | Do not store an execution id past its wait; look it up again after an import |
| The list of executions has one entry per run, Camunda's two (root and child) | Same | None |
| Execution ids of an imported run are not kept (run, step, task, job and external task ids are) | Different model | Look them up again |
| A task created with a client `id` that is not a UUID shows a hashed UUID as a variable's `taskId` | Ids are UUIDs (D6.8) | None |
| Ids from custom id generators that are neither UUIDs nor numbers are shown as UUIDs | Same | Add a table of originals if the preflight finds any |
| A local variable set on a step that is not a scope lands in the nearest enclosing scope (D8.2); this includes a plain activity started by modification | Scopes only where needed | Use variables on the scope intended |
| Unknown JSON request properties are ignored, as in Camunda, and logged at debug level | Compatible | None |
| Dates use Camunda's format in the compatible API; the native API uses RFC 3339 | Compatibility | None |

## Behaviour of the engine

| Difference | Reason | Workaround |
| --- | --- | --- |
| A failing synchronous expression, decision or business rule task leaves an incident; Camunda answers 500 and rolls back | Failures are recorded in the log | Resolve the incident |
| A failing decision's message carries ours after Camunda's `Cannot evaluate decision <id>: `; expression error texts differ | Different engines | Do not match on texts |
| Unknown bindings and expression syntax errors are rejected at deployment | D4.4 | Fix the model |
| Whole numbers that fit are `Integer` outside the mapped result variable (D5.4); date results of business rule tasks are date variables | Typed values | None |
| Object and Json values are returned serialized whatever `deserializeValues` says; untyped map or array values are stored as JSON; invalid Json text is refused | No Java types | Send typed values |
| A numeric or boolean value in a `variables` filter matches numbers and booleans; Camunda compares text | Typed values | None |
| `PUT` of a bad File value is 400 (Camunda 500) and so is bad base64; the lowercase `mimetype` the JavaScript client sends is read; values over `:variables :max-binary-bytes` are 413; downloads add `nosniff` and a sandbox policy, and Bytes are attachments; a multipart upload needs a filename on `data` and `valueType` `File` or `Bytes` only | Safety | None |
| Empty start body is accepted; `complete` and `resolve` of a task without a body work (Camunda 500) | Leniency | None |
| `asyncBefore` on a joining gateway makes one job when the join is ready; Camunda makes one per arriving token | Different token model | None |
| A called run's start, end and cancellation are applied after the caller's command, in its transaction; a finished instance of a parallel multi-instance call activity drops its variables at once; output mappings do not run when a call activity is interrupted | Event-sourced call handling | None |
| `camunda:variableMappingClass`, `variableMappingDelegateExpression` and `caseRef` are refused at deployment | Java classes, cases | Use input and output parameters |
| Message throw and end events with `camunda:type="external"` create no external task | Not implemented | Use a handler or a send task |
| A collection named by variable in multi-instance may be a Json array (Camunda needs a Java list); a parallel instance's `loopCounter` and element variable belong to the instance, not the body | Typed values | None |
| Camunda lists finished instances of a multi-instance body and asyncs waiting in one as transition instances; only waiting async continuations are listed here | Model | None |
| Output mappings of an activity interrupted by a conditional event do not run | Same | None |
| A compensated multi-instance subprocess shows one node per instance, and a completed scope's kept variables are not listed; some nested compensation trees differ | Model | None |
| Job and acquisition metrics are always empty; the metrics reporter is `wf` | No such concepts | None |

## Runtime and events API

| Difference | Reason | Workaround |
| --- | --- | --- |
| `startForm` is 404; scheduled suspension (`executionDate`), start instructions and tenants are 400 | Deferred or unsupported | Suspend and activate immediately |
| Delayed suspension of jobs (`executionDate`) is 400 | Same | Same |
| A broadcast signal commits one transaction per run, not one for all | Scale; each run is a unit of work | Do not assume atomic broadcast |
| `processVariablesLocal` and `processVariablesToTriggeredScope` are merged into `processVariables` | Scope model | None |
| A conditional start condition shared by two definitions deploys; Camunda rejects the second | Leniency | None |
| `historicProcessInstanceQuery` for external tasks is not provided | Not implemented | Use history queries |
| `DELETE /job/{id}` is 409 for a batch job (delete the batch); due date recalculation is 409 for a start timer job | Model | None |
| `create-incident` needs `UPDATE_INSTANCE`; `signal` on a run id uses the run's only innermost step | Model | None |
| Modification: gateway arrivals added by `startTransition` are one historic entry; armed boundary and event subprocess start events have rows before they fire; `/modification/execute` writes no user operation log entry (as in Camunda) | Model | None |
| Migration: generated instruction order is sorted; a null plan or instruction without activity ids is 400 (Camunda 500) | Determinism | None |
| Restart: runs of one call start in the order given, so Camunda's variable leakage between them is not reproduced; unknown instruction type is 400 with a different body; a first instruction's `ancestorActivityInstanceId` is not checked | Camunda uses a hash set | None |
| Batches: user ids of batches are not compared | Test scope | None |

## Tasks, filters and queries

| Difference | Reason | Workaround |
| --- | --- | --- |
| A task's `executionId` is the step id | See Identifiers | None |
| `submit-form`, task forms and `form-variables` are 404 | Forms deferred | None |
| A process task cannot be made a subtask by `PUT`; a group `owner` identity link is accepted and ignored; a link without a type is a candidate link | Model | None |
| Comments and attachments are insert-only events; they survive a rebuild; attachment content is stored like a file variable (same size limit) and `url` attachments have no data | Event log | None |
| Definition versions keep counting after a cascade delete | Hidden, not removed (events are needed for replay) | None |
| Saved filters keep `taskIdIn`, `withCandidateGroups` and similar fields (Camunda drops them on read); expressions in filters evaluate `currentUser()`, `currentUserGroups()`, `now()` and `dateTime()` with plus and minus only; an expression in an `orQueries` group of an ad hoc query is 400 (Camunda 500); `PUT /filter/{id}` without `query` is 400 (Camunda 500) | Leniency and safety | None |
| Camunda orders NULL first when ascending; here it is last. Sorting by `id` on a client id orders by the stored UUID | Database behaviour | Sort on another field |
| `taskState` and `lastUpdated` are not compared: Camunda stamps a task on more edits | Event log | None |
| Case filters match nothing | No cases | None |
| Camunda-unlike history responses: activity filters on `activityName`, `activityType` and `completeScope` match nothing; `executedJobAfter/Before` match any job event; no `Execute` job entries in the user operation log; `GET /history/task/{id}` and `/history/incident/{id}` are not mounted (Camunda lacks them too) | Event-derived logs | Filter client side |
| The user operation log has no entries for deleted runs | Run no longer found (Camunda keeps them) | Query before deleting |
| Messages that name an id are not comparable because ids are numbered differently | Different ids | None |
| `GET /identity/password-policy` is 404 with a RestException body; the schema log has one entry (7.24.0) | No Spring layer | None |
| An unauthorised read of a decision or requirements definition by id is 403 (Camunda 500); a history time to live set for an unknown decision definition id is 404 (Camunda 500) | Correctness | None |
| `maxResults` has no cap on compatible lists, as in Camunda; native lists cap `limit` at 1000 | Parity | None |

## History, deletion and removal

| Difference | Reason | Workaround |
| --- | --- | --- |
| History is kept forever by default; `historyTimeToLive` is computed and reported, and enforced only when `:history/ttl :enforce?` is on | Safety (D6.7) | Enable enforcement with a mode; check the cleanable reports first |
| `GET /history/cleanup/configuration` reports `enabled: false` while enforcement is off; Camunda is always enabled | Same | Enable enforcement |
| Cleanup runs at once; the job is a record of the last run; the scheduler runs only while enforcement is on and the window is open | Design | None |
| Deleting history hides data in `:hide` mode (default); erase and purge are operator modes with a separate `clean` process | Tamper evidence (D6.5) | Set the mode, see OPERATIONS.md |
| A model without `historyTimeToLive` still deploys (Camunda 7.24's default rejects it) | Leniency | Add one |
| Deleting a running instance's history is 404 (as Camunda 7.24 does) | Parity | None |
| Removal times are not compared in tests (checked by integration tests: end plus time to live) | Test scope | None |

## Import

| Difference | Reason | Workaround |
| --- | --- | --- |
| Source must be PostgreSQL on the 7.24 schema; the target must be PostgreSQL | Keeps the importer small | Upgrade the source with Camunda's scripts first |
| Tenants in the source: import refused | No isolation | Import per tenant after splitting data |
| Unfinished batches: refused for `running` and `full` | Batches reference Camunda internals | Finish or delete them |
| Runs with a compensation already running are skipped and listed; they must be finished in Camunda or acknowledged | Cannot be interpreted with certainty | Let them finish |
| Java-serialized variables and file variables over the limit are left out and reported | D11.6 | Resolve before cutover |
| Imported history lacks job logs, external task logs, variable updates and details, the user operation log, identity link logs, candidate groups of past tasks and standalone tasks; variables keep their last value and deleted variables are left out | D11.5 | Keep the Camunda database as the archive |
| `full` history import is a background process with its own throttle; until done, history queries return only what has arrived | D11.5 | Watch `GET /api/status/import` |
| The group `camunda-admin` becomes `wf-admin`; clients addressing `camunda-admin` get 404 | D11.3 | Update clients |
| Imported runs are held until activation; a run that changed after the warm copy is withdrawn and imported again under a derived run id | Cutover safety | Re-resolve ids after activation |
| Imported definitions skip checks that would block deployment; those that fail are marked non-startable | Do not lose history | Fix and redeploy |
| Imported history is proven unchanged only from the moment of import | D6.5 | None |
| Execution ids are not preserved | See Identifiers | None |

## Operational

| Difference | Reason | Workaround |
| --- | --- | --- |
| No default admin user and no demo user; first administrator by `create-admin` | Security | None |
| Authorization is enforced by default | Security | `:authorization/enabled false` to match Camunda's default (not recommended) |
| `X-Forwarded-*` headers are not read (DESIGN 10 says trusted proxies may use them; the code does not) | Not implemented | Configure the gateway to pass identity headers (upstream mode) |
| Metrics are exported as OTLP/HTTP JSON (no OpenTelemetry SDK), not as a Prometheus endpoint | Different by design | Use an OTel collector for Prometheus; `/engine-rest/metrics` has Camunda's counters |
| No rate limiting; account lockout after 10 failed Basic logins until an administrator unlocks | Gateway concern | Rate limit at the gateway |
| Request bodies over `:http :max-body-bytes` (50 MiB) are 413; HTTP connector responses over `:connectors :http :max-response-bytes` (10 MiB) fail the call | Safety | Raise the limits |
| H2 is for local use: single node, no partitions, no archive, no import | D6.10 | Use PostgreSQL |

## Not compared

Connectors (Camunda Run lacks them), Java delegate field injection, form content, and the `exclusive` flag are not covered by the differential tests. A `CAMUNDA_URL` server for those suites needs the job executor off and no deployments (see `test/differential/README.md`).
