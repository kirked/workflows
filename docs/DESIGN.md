# Workflow Engine: Design

A standalone workflow service in Clojure. It executes Camunda 7 BPMN and DMN models, exposes a Camunda 7-compatible REST API, and stores state as an insert-only event log in PostgreSQL (or H2 for local use). It runs as a plain JVM process with an embedded HTTP server; no servlet container or JEE server has to be installed.

Tables, columns, row lifespans and who uses them are in [STORAGE.md](STORAGE.md). The implementation plan is in [IMPL.md](IMPL.md).

The documents use these terms. The compatible API keeps Camunda's.

| Term | Meaning | Camunda's term |
| --- | --- | --- |
| **Process** | The model; stored, like decisions, as a definition | Process definition |
| **Run** | One execution of a process | Process instance |
| **Process step** | A task, event, gateway or subprocess in the model | Activity (`activityId`) |
| **Step** | One visit of a run to a process step | Activity instance |

A run that a call activity starts is a *called run*; the run at the top is the *root run*, and together they form a *run tree*.

## 1. Requirements

### 1.1 Decided

| Area | Decision |
| --- | --- |
| Compatibility baseline | Camunda 7.24, the final Community Edition release |
| API clients | External task workers and custom applications, both unchanged |
| Native API | A separate, smaller API over the same engine and data, for new clients (section 8.4) |
| Internal model | Our own. Camunda's concepts and names stop at the compatible API and the importer; its schema is not a model for ours |
| Service logic | External tasks, connectors, and Java delegates rewritten as Clojure handlers |
| Database | PostgreSQL 16 or later; H2 for local use and debugging only (section 6.10) |
| Source system | Camunda 7 Enterprise on PostgreSQL 16 |
| Scale | Two or more active nodes on one database; hundreds of step completions per second |
| Features | Users, groups and authorizations; human tasks; run modification, version migration and batches |
| Authentication | Configurable: direct (OIDC/JWT plus HTTP Basic) or delegated to an upstream gateway |
| HTTP server | All code targets Ring. Jetty is the default adapter; installations can use another (section 3.4) |
| Deployment | Plain HTTP behind a load balancer that terminates TLS, such as an AWS ELB |
| Authorization | One rule model for every authentication method. Roles are groups, taken from token claims or from local memberships (section 9.2) |
| History | Kept forever by default, partitioned by month for archiving and removal, tamper-evident |
| History deletion | Camunda's deletion calls and `historyTimeToLive` are supported; what happens to the underlying data is configurable (section 6.7) |
| Camunda import | Operator picks the scope: definitions only, plus open runs, or plus history |
| Cutover | Open runs move first and resume at once; a background task then imports the history the operator selected |
| Java serialization | Never supported, at any boundary |
| Licence | EPL 2.0; every dependency must allow use in an EPL 2.0 product (section 3.3) |

### 1.2 Out of scope

- Camunda Cockpit, Tasklist and Admin web apps, and the internal APIs they use. The service's own Web UI (UI-DESIGN.md) covers operating and administering runs, not working tasks.
- The Camunda Java API. Existing delegate jars do not run; their logic is ported.
- Java-serialized variables. They are refused by the API and never imported as values (section 11.6).
- CMMN (Case Management Model and Notation), the OMG standard for case work, in which people decide the order of activities as they go. `GET /case-definition/count` on the current system shows whether it is used.
- Multi-tenancy. `tenantId` is always `null` in responses. The design leaves room to add it (section 9.4).
- Databases other than PostgreSQL in production.
- Camunda 8 models, recognisable by their `zeebe:` extensions.

### 1.3 Deferred past the MVP

| Feature | MVP behaviour |
| --- | --- |
| Scripts in languages other than FEEL (Groovy, JavaScript and so on) | Languages are pluggable and only JUEL and FEEL are enabled (section 4.5). Models that use a disabled language are rejected at deployment, naming the element and the language |
| Generated forms, embedded HTML forms, Camunda Forms | Models that reference forms deploy, and a task's `formKey` is returned; the 20 form operations return 404 |
| TLS at the service itself, including mutual TLS | Plain HTTP only; the load balancer terminates TLS |
| Task list and forms in the Web UI | Users complete tasks through their own applications and the APIs |

### 1.4 Open questions

Each has a working assumption so that design and early phases can proceed.

| # | Question | Assumption |
| --- | --- | --- |
| Q1 | Which Camunda 7 version is the source on? | Earlier than 7.24; upgraded to the 7.24 schema before import |
| Q2 | Do any models use scripts, including in listeners, input/output mappings and conditions? | Yes, Groovy. The sample models have only comment-only script tasks, but the source database has about 600 Groovy uses in open runs. The plan is translation at import, otherwise rejection (section 4.5) |
| Q3 | Do clients use engine names other than `default`? | No; confirm from `GET /engine` and access logs |
| Q4 | Where can signed seals be stored outside the database, and who holds the signing key? | Write-once object storage; key in a secrets manager, not readable by database administrators |
| Q5 | Must personal data in history ever be erased on request? | Not by default: deletion calls hide data but keep it. Set the mode to `:erase` if it must go (section 6.7) |
| Q6 | Are the BPMN models that use FEEL written for Camunda 7 or Camunda 8? | Camunda 7, where FEEL appears as a script language (section 4.4) |

## 2. Principles

1. **Pure core, thin shell.** Execution semantics are pure functions over EDN. I/O, time, ids and handler calls happen in the shell.
2. **Validate at the edges.** HTTP bodies, XML, configuration, database rows, handler results and connector responses are checked with Malli on entry. The core trusts its input.
3. **Events are the truth.** Everything that happens is an inserted event, and no event is erased or removed without a recorded deletion. All other tables that clients can query are derived and can be rebuilt.
4. **Same transaction boundaries as Camunda.** Models rely on `asyncBefore`, `asyncAfter` and wait states for their commit points, so we keep them exactly.
5. **Fail at deployment, not at runtime.** Unsupported elements, unparseable expressions and unknown handler names are deployment errors.

## 3. Architecture

```
 workers, apps                     wf.http.outbound (connectors, JWKS)
      |                                     ^
+-----v-------------------------------------|---------+
| http: Ring, reitit, Malli coercion        |         |
|   authn -> authz                          |         |
|   /engine-rest: Camunda DTO <-> EDN       |         |
|   /api: EDN or JSON                       |         |
+-----|-------------------------------------|---------+
| command service (one transaction)  <-- job executor |
|   load -> decide -> evolve -> append -> project     |
+-----|---------------------|---------------|---------+
| pure core                 | registries              |
|   bpmn, dmn, el, engine   |   handlers, connectors  |
+-----|-----------------------------------------------+
| store: HugSQL, next.jdbc, HikariCP                  |
+-----|-----------------------------------------------+
      v
 PostgreSQL (H2 for local use): schema wf, event log + tables derived from it
```

Every node runs the same build. HTTP serving and job execution can be switched on or off per node by configuration.

### 3.1 Namespaces

| Namespace | Purpose | Pure |
| --- | --- | --- |
| `wf.schema.*` | Malli schemas: model, state, events, commands, configuration | yes |
| `wf.xml` | Safe XML parsing over the JDK's StAX reader | yes |
| `wf.bpmn.parse`, `wf.bpmn.validate` | BPMN XML to model EDN, then semantic checks | yes |
| `wf.dmn.*` | DMN parsing and decision table evaluation | yes |
| `wf.id` | Id generation and conversion to and from Camunda's text form | yes |
| `wf.el` | Expression language parser and evaluator | yes |
| `wf.feel` | Adapter for the FEEL engine | yes |
| `wf.engine.decide`, `wf.engine.evolve` | Execution semantics | yes |
| `wf.engine.modify`, `wf.engine.migrate` | Run modification and the execution of a migration (in `wf.engine.decide` until they move); `wf.engine.migrate` holds the pure plan generation and validation | yes |
| `wf.service.*` | Command handling, transactions | no |
| `wf.store.*` | SQL, encoding, projections | no |
| `wf.store.dialect` | What differs between PostgreSQL and H2 outside SQL text | no |
| `wf.audit` | Hash chain, seals, verification, archiving, erasing and purging | no |
| `wf.jobs` | Job acquisition, execution, retries | no |
| `wf.handlers`, `wf.connectors` | Registry and invocation of service logic | no |
| `wf.http.*` | Ring handler: routes, errors, long polling | no |
| `wf.http.dto` | Mapping between Camunda's JSON and our data | yes |
| `wf.http.jetty` | Default server adapter; the only namespace that refers to Jetty | no |
| `wf.auth.*` | Authentication and authorization | no |
| `wf.import.*` | Camunda 7 import tool | no |
| `wf.system` | Mount states, entry point | no |

Mount states live only in `wf.system` and hold resources: configuration, log publisher, datasource, registries, definition cache, notifier, job executor, HTTP server. Other namespaces receive what they need as arguments, so tests can run several isolated systems in one JVM.

### 3.2 Technology

| Concern | Choice |
| --- | --- |
| Runtime | Java 25, Clojure 1.12.8, tools.deps |
| Validation | Malli |
| XML | JDK StAX (namespace-aware, with line and column positions) |
| Database | next.jdbc, HugSQL, HikariCP, ragtime; H2 2.5.x for local use |
| JSON, CSV | charred |
| HTTP client | `wf.http.outbound` over JDK sockets (hato remains for tests) |
| Resilience | diehard |
| Configuration | aero, validated with Malli |
| Lifecycle | mount |
| Time | `java.time` types everywhere; `tick` for arithmetic |
| Case conversion | camel-snake-kebab, memoized over a closed set of keys |
| Logging | mu-log events sent through SLF4J to Logback |

Additions beyond the requested stack, each filling a gap:

| Library | Reason |
| --- | --- |
| reitit | Data-driven routing with Malli coercion |
| ring-core | Request and response handling, multipart parsing for deployments |
| ring-jetty-adapter | Default HTTP server, replaceable (section 3.4) |
| buddy | JWT verification and password hashing |
| `org.camunda.feel/feel-engine` 1.19.3 | The exact FEEL engine Camunda 7.24 ships (Apache 2.0); the `scala-shaded` build bundles Scala under private package names |
| cron-utils 9.2.1 | The cron parser Camunda 7.24 uses for timer cycles |

Writing our own FEEL engine was rejected: the language is large and small differences would silently change decisions.

### 3.3 Licences

The product is licensed under the Eclipse Public License 2.0. Dependencies are used as unmodified libraries and keep their own licences:

| Licence | Dependencies |
| --- | --- |
| EPL 1.0 or 2.0 | Clojure, Malli, reitit, next.jdbc, ragtime, mount, diehard, camel-snake-kebab, hiccup |
| Apache 2.0 | FEEL engine, HugSQL, HikariCP, mu-log, buddy, cron-utils |
| MIT | ring (including its Jetty adapter), aero, charred, hato, tick |
| BSD 2-clause | PostgreSQL driver |
| 0BSD | htmx (vendored in `ui/`) |
| Dual | Jetty (EPL 2.0 or Apache 2.0; we take Apache), Logback (EPL 2.0 or LGPL 2.1; we take EPL), H2 (MPL 2.0 or EPL 1.0) |

- None of these requires our own code to change licence. Distributions must include each library's licence and any NOTICE file, and say where the source of EPL and MPL libraries is available.
- FEEL is an open OMG specification; the engine we use is open source.
- JUEL, including Camunda's fork, is Apache 2.0. We implement the syntax ourselves (section 4.4) and include none of its code.
- Code copied or translated from Camunda's Community Edition would stay under Apache 2.0 and need its notices, so we write from documented and observed behaviour instead. Enterprise Edition code is proprietary and must not be consulted. The OpenAPI document keeps its Apache 2.0 notice.
- The build fails on a dependency whose licence is not on an approved list, transitive ones included.

### 3.4 HTTP server

The application is one synchronous Ring handler. It uses only the Ring request and response maps, so any Ring server can run it. The server is chosen in configuration:

```clojure
:http {:adapter wf.http.jetty/start   ; loaded by name at startup
       :host    "0.0.0.0"
       :port    8080
       :options {}}                   ; passed to the adapter untouched
```

An adapter is a function `(start handler {:keys [host port options]})` that returns a function to stop the server. To use another server, put its library and a small adapter function on the classpath, as with handlers (section 5.5), and name it here. Jetty can then be excluded from the build.

| What an adapter provides | Needed | If missing |
| --- | --- | --- |
| Synchronous Ring handlers | Yes | - |
| Many blocked requests at once, normally through virtual threads | Yes | Waiting workers use up the threads and block other requests |
| No timeout on a request that is still waiting | Yes | Long polls are cut off |
| Request and response bodies streamed | Recommended | Large files are held in memory; http-kit is one such server |
| `:wf.http/client-gone?` in the request map: a function that returns true once the client has disconnected | Optional | A disconnected client's tasks stay locked until the lock expires (section 7.2) |

The default Jetty adapter provides all five. It runs each request on a virtual thread, with a configurable limit on concurrent requests. A shared test suite checks any adapter against this table.

Ring's Jetty adapter brings the servlet API as a library. No servlet code is written and nothing is deployed to a container.

## 4. Definitions

### 4.1 Parsing

XML is parsed by the JDK's StAX reader, which gives line and column positions that `data.xml` does not. Any DOCTYPE is rejected, so DTDs and external entities cannot occur. Input size and nesting depth are limited. The element tree then becomes a flat, id-indexed model:

```clojure
{:model/key "invoice"
 :model/executable? true
 :elements
 {"start"   {:id "start" :type :start-event :scope "invoice" :out ["f1"]}
  "charge"  {:id "charge" :type :service-task :scope "invoice" :in ["f1"] :out ["f2"]
             :async-before? true
             :impl {:kind :external :topic [:el/lit "charge-card"]}}
  "timeout" {:id "timeout" :type :boundary-event :attached-to "charge"
             :interrupting? true
             :event {:kind :timer :duration [:el/lit "PT1H"]}}}
 :flows
 {"f2" {:id "f2" :from "charge" :to "done"
        :condition [:el/> [:el/ref "amount"] [:el/lit 100]]}}}
```

The original XML is stored byte for byte and is the durable form. Compiled models are cached in memory by definition id and never persisted, so a release can improve the compiler without a data migration.

The `http://camunda.org/schema/1.0/bpmn` extension namespace and the older `http://activiti.org/bpmn` alias are both recognised.

### 4.2 BPMN coverage

| Group | Supported |
| --- | --- |
| Start events | None, message, timer, signal, conditional; error, escalation and compensation in event subprocesses |
| Intermediate and boundary events | Message, timer, signal, conditional, link, error, escalation, compensation, cancel |
| End events | None, message, signal, error, escalation, terminate, compensation, cancel |
| Tasks | Service, send, receive, user, business rule, manual, undefined |
| Gateways | Exclusive, parallel, inclusive, event-based |
| Structure | Embedded, event and transaction subprocesses; call activities; sequential and parallel multi-instance |
| Extensions | Async before/after, exclusive, job priority, retry cycle, input/output mappings, execution and task listeners, field injection, connectors, form keys, result variables, error event definitions on external tasks |

Conditional events are evaluated when armed and on each variable written or removed in or above their scope. An incident in a called run also appears on each calling activity; `causeIncidentId` names the one below it and `rootCauseIncidentId` the original.

Script tasks are supported when the language is FEEL. Rejected with a clear message: scripts in any other language (deferred, section 1.3), complex gateways, calls to CMMN cases, and models with `zeebe:` extensions. Data objects, lanes, pools and text annotations are accepted and ignored at execution, as in Camunda.

### 4.3 DMN coverage

Decision tables, literal expressions and decision requirement graphs. Hit policies are those Camunda 7 supports: UNIQUE, ANY, FIRST, RULE ORDER, and COLLECT with SUM, MIN, MAX and COUNT. Cell and literal expressions default to FEEL; `juel` is also accepted. Other languages are rejected.

Table evaluation is our own Clojure code. Only FEEL expressions go to the FEEL engine, through a value mapper that keeps Clojure data at the boundary.

### 4.4 Expressions

Two languages are supported:

| Language | Where | Evaluated by |
| --- | --- | --- |
| JUEL | `${...}` and `#{...}` anywhere in BPMN; DMN when a cell or decision says `juel` | Our own interpreter |
| FEEL | DMN by default; BPMN wherever Camunda 7 accepts a script and the language is `feel` | The FEEL engine |

**FEEL in BPMN.** Camunda 7 runs FEEL in BPMN as a script language: `<conditionExpression language="feel">`, `<camunda:script scriptFormat="feel">` in input/output mappings, and script tasks. We accept FEEL there because, unlike other script languages, it has no side effects and no access to the host. FEEL is parsed at deployment, and calls to external Java functions are disabled. Expressions with a leading `=` are Camunda 8 syntax and are not accepted.

**JUEL.** Camunda evaluates `${...}` with JUEL, which can call any method on any reachable Java object. We parse the same syntax into EDN and interpret it, so a deployed model cannot reach arbitrary JVM code.

- Literals, property and index access, arithmetic, comparison, logic, `empty`, ternary, and mixed text (`order-${id}`).
- Implicit objects: `execution`, `task`, `externalTask`, `caseExecution` (always null), and `authenticatedUserId`.
- An allowlist of methods on them, such as `execution.getVariable("x")` and `execution.processBusinessKey`.
- Camunda's built-in functions: `currentUser()`, `currentUserGroups()`, `now()`, `dateTime()`.
- Spin basics: `S()`, `JSON()` and `XML()` with `prop`, `elements`, `attr`, `value` and similar accessors.
- Common read-only methods on values, such as `size()`, `equals()`, `contains()` and getters on JSON data.
- Named beans resolved through the handler registry.

**Bean calls.** `${pricing.discount(order, 5)}` looks up `"discount"` under the bean `"pricing"` (section 5.5). An unknown bean method is a deployment error. If a name is both a variable and a bean, the variable wins, as in Camunda. Bean functions receive evaluated arguments; `execution` and `task` arrive as plain maps, so a bean that used to change variables through them returns `{:result ... :variables ...}` instead.

Beans may do I/O, so `decide` does not call them. On reaching a bean call with no known result, it returns an `:invoke` request; the shell calls the function and runs `decide` again from the same state with the result added to `ctx`. Re-running is safe because `decide` is pure, and each call site runs once per evaluation. Outcomes are recorded as events, so replay never calls a bean.

JUEL's type coercion rules (null to zero, string to number) are reproduced and covered by tests generated against Camunda.

### 4.5 Language registry

Expression and script languages are pluggable. Each is registered under its name (`juel`, `feel`, `groovy` and so on, as written in `language`, `scriptFormat` and DMN `expressionLanguage`) and implements one protocol:

- `parse` and `check`: run at deployment, with no side effects.
- `evaluate`: pure. It returns a value or an `:invoke` request, as JUEL bean calls do (section 4.4).
- `referenced-names`: the variables an expression reads, used for validation.

**Configuration.** Each language has a setting under `:languages`:

| Key | Meaning |
| --- | --- |
| `:enabled` | `true` or `false`. Default `true` for JUEL and FEEL, `false` for anything else. Any combination is valid, including none |
| `:contexts` | Where it may be used: `:condition`, `:mapping`, `:script-task`, `:listener`, `:dmn-input`, `:dmn-output`, `:dmn-literal`. Default is every context the language supports |
| `:limits` | Timeout, memory and size limits, for languages that run code |
| `:plugin` | A namespace that registers the language, loaded from the classpath, for languages that are not built in |

**Rules.**

- A model that uses a disabled language, or a language in a context it does not allow, is rejected at deployment with a message naming the element, the language and the setting.
- Disabling a language while open runs use it does not fail them silently. Their evaluations raise an incident naming the language, which clears when it is enabled again.
- With both JUEL and FEEL disabled, only models without expressions deploy. The engine and the REST API still run.
- Every evaluation records the language and its version, so replay uses the same one. Results must be pure or replayable. A language that reads clocks, random numbers or external state, or has side effects, goes through an `:invoke` request, so a recorded outcome is replayed and never run again.
- A language that can run code, such as Groovy, has a sandbox of its own (allowlist, no reflection, no I/O, time and memory limits) or runs outside the process. It is not enabled by default, and enabling it grants code execution to anyone with deployment rights (section 9.3).

**Groovy.** The source system has real Groovy uses, so the policy matters for import:

1. **Translate at import.** The importer rewrites common Groovy patterns (string and date operations, variable reads and writes) to FEEL or handler calls, and reports every script it could not translate. The preflight scan classifies scripts by what they do, so coverage is measured before import.
2. **Reject the rest.** A script that is not translated stays rejected at deployment, naming the element, until it is rewritten as FEEL, an external task or a handler.
3. **Optional later.** A Groovy plugin with a sandbox or a separate process can be added without changing the engine, if the preflight shows scripts that neither translate nor move to workers. It stays disabled by default.

#### Isolated Evaluation

Expression evaluation can optionally run in stateless worker processes, to protect the engine from runaway or compromised evaluation. It is off by default. It reduces risk:

- **Runaway evaluations.** A stuck thread cannot be killed in-process, and a timeout there is only cooperative. A worker is simply killed, with its memory.
- **Secrets.** The engine holds the database credentials and the seal signing key. A worker holds neither and has no network.
- **Scope.** The main exposure is the FEEL library and any language that can run code. Our JUEL interpreter works on parsed data, so its risk is low.

It is depth on top of the allowlist and the ban on external FEEL functions, not a replacement, and it does nothing for flaws in the REST, database or XML layers.

**Design.**

- An evaluator protocol sits at the `wf.engine.expr` seam. The in-process implementation is the default, with limits on time, result size and recursion depth. `decide` stays pure with it, and tests use it.
- The worker implementation is a small separate jar holding `wf.el` and `wf.feel`, with no database driver, run as a warm pool behind the same protocol.
- A second JVM is not a sandbox. The worker is confined by the OS: non-root, no network, no filesystem beyond its jar, an empty environment, memory and CPU limits. On Linux this is a container, `nsjail` or `bwrap`.
- Pipes carry data only (EDN or JSON with `*read-eval*` off, never Java serialization), and only the variables the expression references.
- Workers never call beans. They return `:invoke` requests for the engine to carry out.
- Every call has a timeout, because the root lock is held while it runs. A timed-out or dead worker raises an incident and is replaced.
- Deployment-time `parse` and `check` run in the worker too, since model files are untrusted input.

**Configuration.** Isolation is set per language. It is mandatory for any language the registry marks as code-capable, and recommended for FEEL in production.

**Built: the bounded in-process evaluator.** The worker mode above is not built. What exists is the in-process evaluator with its failure containment, always on (`:evaluation` config, `wf.lang`):

- Evaluations run on a fixed pool (`:max-threads`, 16) with a bounded queue (`:queue`, 64). A full queue refuses the evaluation, which becomes an incident ("capacity is exhausted"), so a flood cannot grow threads or memory.
- Each call has a deadline (the language's `:timeout-ms`). At the deadline the evaluation is interrupted. JUEL checks for the interrupt at every node and inside regex matching, so it stops promptly, including a catastrophic regex. FEEL cannot be interrupted from outside, and the JVM cannot stop a thread, so a FEEL evaluation that ignores the interrupt keeps running and its thread stays occupied: it counts as stuck.
- An expression that timed out and is still running is refused for `:quarantine-ms` (60 s), so retries do not start more copies. The mark is dropped when the evaluation ends.
- At `:max-stuck` stuck evaluations (8) all evaluation is refused until some end, which keeps threads for the service's own work and bounds the CPU a runaway can hold to that many cores.
- Metrics `wf.eval.active`, `wf.eval.queued`, `wf.eval.stuck`, `wf.eval.timeouts` and `wf.eval.rejected` go out as OTLP metrics (section 10); alert on `wf.eval.stuck` above zero.

What the worker mode would add and this does not: killing a runaway evaluation (stuck threads end only when they finish or on restart), separation from the service's secrets and network, and a limit on memory. Until it is built, deployment rights remain a denial of service risk limited to the bounds above (SECURITY-REVIEW 7).

**Cost.** Each evaluation is a round trip, and each worker JVM takes seconds to start and a few hundred MB of memory. Latency per call is measured against the performance targets before the mode is built.

## 5. Execution

### 5.1 State

A run's state is a tree of scopes holding tokens:

```clojure
{:run/id #uuid "0198f..."
 :run/status :active
 :definition/id #uuid "0198e..."
 :scopes {"r1" {:parent nil}}
 :tokens {"a1" {:process-step "charge" :scope "r1"
                :waiting {:kind :external-task :job-id "j1"}}}
 :joins {}
 :compensations []}
```

All ids are UUIDs, shortened here. There are no separate ids for scopes and tokens, and so nothing like Camunda's executions:

- A scope is the run itself or a step that contains others (a subprocess, a multi-instance body) or has an input or output mapping or a boundary event. It has the id of that run or step.
- A token is where a path currently is, and has the id of the step it is at. The id is allocated on arrival, so a token waiting at an async-before step already has one, although the row in `steps` is added only when the step starts.

Multi-instance splits an activity into a body `X#multiInstanceBody`, which takes the flows, boundary events and body async settings, and the activity `X` inside it (`wf.bpmn.multi-instance`). The body token is the scope of one token per instance and holds the `nrOf` counters. `loopCounter` and the element variable are on the instance token when parallel and on the body when sequential. Instances are queued, and a token is created only when one starts.

Compensation is held in `:compensations`, one subscription per completed activity with a compensation boundary, owned by the enclosing scope (events `:compensation/subscribed` and `removed`). A subprocess, transaction, event subprocess or multi-instance body that completes holding subscriptions (or having a compensation event subprocess) keeps its local variables and becomes a subscription of its parent. A throw takes its own scope's subscriptions, starts every handler at once as siblings of the throw, and waits for them; a compensated scope gets a new token that takes over its variables. A cancel end cancels the rest of the transaction, compensates it and leaves by the cancel boundary. Differences from Camunda 7: a compensated multi-instance subprocess shows one node per instance, and a completed scope's kept variables are not listed.

The compatible API returns these as `executionId` (section 8.2). Variables are kept outside this map and loaded with it. File values are loaded as references, and their content is fetched only when read; other values, bytes included, are held in full.

### 5.2 Decide and evolve

```clojure
(decide model state command ctx) ; => {:events [...] :invoke nil-or-request}
(evolve state event)             ; => state
```

- `decide` is the only place with BPMN semantics. `ctx` supplies the clock, id generator and resolved variables.
- `evolve` is a total function with no decisions; replaying events always yields the same state.
- When the model reaches a handler, connector or bean call, `decide` returns an `:invoke` request and stops. The shell runs it and issues a follow-up `:step/complete`, `:step/bpmn-error` or `:step/fail` command. The loop ends when no token can move.

Commands: start, complete step, throw BPMN error, correlate message, deliver signal, fire timer, set variables, evaluate conditions, claim/complete task, suspend, activate, modify, migrate, cancel.

### 5.3 Transactions and concurrency

One command, with everything it triggers up to the next wait state or async boundary, is one database transaction:

1. Lock the **root** run row with `SELECT ... FOR UPDATE`.
2. Load the state snapshot and variables.
3. Run the decide/invoke/evolve loop.
4. Insert hash-chained events; update the derived tables, including the new snapshot.
5. Commit. Notifications are delivered only on commit: `NOTIFY` on PostgreSQL, an in-process signal on H2.

Locking the root covers a whole call activity tree, so parent and child never deadlock. Work on different root runs never contends. If the run ends while another command waits for its lock, PostgreSQL reports a serialization failure, because the row has moved to another partition (section 6.2); the command service retries once and then answers as for any ended run. The event table's primary key on stream and sequence number is a second guard against lost updates. One command may drive several runs of a tree (a call starting, returning, failing or being cancelled); all commit in its transaction.

A failure rolls back to the previous wait state, and the caller (or the job's retry logic) sees the error, as in Camunda. The trade-off is that a synchronous handler holds a connection while it runs. Two mitigations:

- All outbound calls have timeouts.
- A handler may be registered as `:detached`. It must sit on an `asyncBefore` process step; the job runs it with no open transaction and then records the result. It may run more than once, so it must be idempotent.

### 5.4 Variables

Internally a variable is a typed value that keeps Camunda's distinctions:

```clojure
{:type :integer :value 42}
{:type :date :value #time/instant "2026-01-02T03:04:05.678Z"}
{:type :json :value {:a 1} :raw "{\"a\": 1}"}
{:type :object :format "application/json" :class "com.acme.Order" :raw "{...}"}
{:type :file :filename "a.pdf" :mime "application/pdf" :ref #uuid "0198f..."
 :size 1024 :sha256 "9f86d0..." :encoding "UTF-8"}
```

Supported types: null, boolean, short, integer, long, double, string, date, bytes, file, json, xml, and object. Objects with JSON or XML serialization round-trip unchanged and appear to handlers as Clojure data. A value in `application/x-java-serialized-object` format is refused with 400; the engine neither stores nor deserializes such data.

**Files and bytes.**

- A client sends a file's content with its value: base64 in JSON, or a multipart upload. The command service stores it in `files`, owned by the run, in the command's transaction, and the event holds `:ref`, `:size` and `:sha256`. The event chain therefore covers the content through its digest, and `rebuild` keeps it. Content that no event refers to is not stored. A client cannot name a `:ref`, so it cannot reach another run's file.
- Copying a variable (a call activity mapping by name) copies the reference; the content is stored once.
- `:mime` and `:encoding` are optional and are what the client said. Downloads are always attachments, with `nosniff` and a sandbox content security policy.
- Bytes stay inline in the event and the variable row.
- Each file or bytes value is limited to `:variables :max-binary-bytes` (10 MiB by default, `WF_MAX_BINARY_BYTES`); a larger one is refused with 413.
- Expressions, scripts and handlers see a file as the map `{:filename :mime :encoding :size :ref}`, never its content, and bytes as a byte array. An expression that returns the map stores it as JSON, not as a file; map a variable by name to pass the file on.

Scope rules follow Camunda: a write updates the nearest enclosing scope that has the variable, otherwise it creates one on the run.

### 5.5 Handlers

The registry maps names found in BPMN to Clojure functions:

```clojure
{:delegates {"com.acme.ChargeCard" {:fn #'acme.billing/charge-card}
             "shipOrder"           {:fn #'acme.shipping/ship :mode :detached}}
 :beans     {"pricing" {"discount" #'acme.pricing/discount}}}

(defn charge-card [{:keys [variables fields execution]}]
  (if (pos? (:amount variables))
    {:variables {:receipt "r-1"}}
    {:bpmn-error {:code "INVALID_AMOUNT" :message "Amount must be positive"}}))
```

`camunda:class`, `camunda:delegateExpression` and `camunda:expression` all resolve here, for service tasks and listeners. Existing models deploy unedited; only the logic behind each name is ported. Handlers take a plain map and return a plain map validated by Malli. A thrown exception is a technical failure and triggers retries. Handler code ships on the classpath, in a project that depends on the engine; the `:handlers` setting names the vars that hold registries. When one is set, deployment rejects unknown bean methods and misplaced detached handlers.

### 5.6 Connectors

`http-connector` is implemented on `wf.http.outbound` (a small HTTP/1.1 client over the JDK's sockets) with the same inputs (`url`, `method`, `headers`, `payload`) and outputs (`statusCode`, `response`, `headers`). Diehard provides a timeout, a circuit breaker per host, and a concurrency limit. Retries are left to the job executor by default, because a non-idempotent call must not be repeated silently. Optional host allowlisting limits where a deployed model can send requests.

**Outbound address rules.** Deployment rights are equivalent to outbound network access, so a model must not reach the service's own network by default. With `:block-private?` on (the default outside the `local` and `test` profiles) each request resolves its host once, and the request is refused if any resolved address is loopback, private (RFC 1918, unique local), link-local (which holds the cloud metadata endpoints), shared (100.64.0.0/10), multicast, unspecified, documentation or otherwise reserved, including IPv6 forms that embed such an IPv4 address (mapped, NAT64, 6to4). The connection then goes to an address that was checked, with the host name kept for `Host` and TLS server name and certificate verification, so a second lookup cannot answer differently (DNS rebinding). Every redirect hop is resolved and checked again, and redirects are capped (`:max-redirects`, 5). `:allow-private` exempts host names, `*.domain` patterns, IP addresses and CIDR ranges (an internal service that models may call). The check is on top of `:allowed-hosts`, which stays a check by name. There is no HTTP proxy support, so a proxy cannot bypass the check. Response and headers are size-bounded and one deadline covers the whole exchange.

A response with any status is a result. Redirects are followed for GET, HEAD and 303 only, each hop checked against the allowlist and the address rules, with credentials dropped on a change of origin. On an `asyncBefore` task the request runs with no open transaction, as a detached handler does; elsewhere it runs inside the command. Configuration is under `:connectors {:http ...}`. Response header names are lower-case.

`soap-http-connector` is not supported: deployment rejects it with an error. SOAP calls can use `http-connector` with an XML envelope as the payload.

## 6. Persistence

### 6.1 Approach

Every table and column is described in [STORAGE.md](STORAGE.md); this section gives the reasons. Sections 6.1 to 6.9 describe PostgreSQL, and section 6.10 lists what differs on H2.

There are 21 tables in their own schema, `wf`:

| Group | Tables |
| --- | --- |
| Log | `events`, `files`, `seals` |
| Models | `deployments`, `definitions` |
| Work | `runs`, `steps`, `variables`, `tasks`, `participants`, `incidents`, `notes`, `decisions` |
| Waiting | `jobs`, `subscriptions` |
| Operations | `batches`, `filters` |
| Access | `identities`, `memberships`, `access_rules` |
| Import | `import_items` |

`events`, `files` and `seals` are insert only, apart from erasing and purging (section 6.7). The other tables answer queries. They are written in the same transaction as the events and can be rebuilt from them, except for a few values that are deliberately not logged: password hashes, lockout counters and job locks. `import_items` is the importer's own progress.

**One table per thing, not two.** Camunda keeps running work in `ACT_RU_*` tables and a second copy of it in `ACT_HI_*`. Here a task is one row with an `open` flag, which serves both the runtime and the history endpoints. Partitioning on that flag keeps open rows physically apart (section 6.2), so history can grow forever without slowing down the work in progress.

**Updates are allowed in derived tables.** A purely insert-only design was rejected: finding the latest row per item would make every task list and job poll expensive.

### 6.2 Partitions

Partitions separate rows in two ways:

- **Open from closed.** `runs`, `steps`, `variables`, `tasks`, `participants` and `incidents` are partitioned by `open`. Runtime queries say `WHERE open` and touch one partition, whose size depends only on work in progress. When something ends, its row is updated and PostgreSQL moves it to the closed side.
- **By month.** The closed side of those tables, and the whole of `events`, `files`, `notes` and `decisions`, are partitioned by month on a `period` column, for archiving and removal.

`period` is the month in which the **root run started**, not the month of the event. Consequences:

- A run tree, with all its events, variables and tasks, sits in the same period in every table. Archiving or removing a period never splits a run.
- The primary key of `events` can include `period` and still guarantee one row per stream and sequence number. PostgreSQL requires the partition key in every unique constraint, so partitioning by event time would lose that guarantee.
- A period can be archived only when all its root runs have ended. Section 6.6 covers long ones.

Streams that never end (definitions, identities, access rules, filters) and tombstones (section 6.7) use a fixed early `period` in a partition that is never archived.

The partitions are in a second schema, `wf_part`, which only the partition and archive functions use; all SQL goes through the tables in `wf`. The service creates partitions three months ahead, through a database function that can do nothing else, and alerts if that fails; the importer creates past ones. There is no default partition, because `DETACH PARTITION ... CONCURRENTLY` does not allow one. No foreign keys point at partitioned tables.

The cost falls on history queries: one that does not say which month it wants has to consider every attached month. With 60 months, planning took 12 to 19 ms in our test, usually more than running the query. Filters such as "started before" skip later periods, prepared statements avoid repeated planning, and archiving reduces the number of months.

### 6.3 Event log

- **Streams.** Events belong to a stream with its own sequence numbers and hash chain. There is one stream per run, standalone task, standalone decision evaluation, deployment, definition, batch, identity, access rule, filter, tombstone and archived period. The imported history of a run has a stream of its own, with an id derived from the run's.
- **`op_id`** groups all events from one command; with `actor` it yields Camunda's user operation log.
- **`subject_id`** is the task, job, variable, step or incident that an event concerns. It is indexed, so the log of one job is read directly from events.
- **`data`** is encoded and decoded by the Malli schema for `type`, so keywords, instants and typed values survive the trip through JSON. It is `json`, not `jsonb`, because `json` keeps the exact text that was hashed.
- **`at` and `recorded_at`** differ for imported history, so a reader can tell what this engine witnessed from what it was told.
- **`version`** allows old event shapes to be upgraded on read. Stored events are never rewritten.
- **One event per variable value.** `:variable/set` holds exactly one value. Other events refer to it by sequence number and never copy it, so one variable can be erased without touching anything else. Decision inputs and outputs are held only in `:decision/evaluated`.
- **`event_id`** uses a plain sequence because PostgreSQL 16 does not support identity columns on partitioned tables.
- **`rebuild`** recreates the derived tables from the log in one transaction, replaying each stream through the same mapping the commands use, and honouring deletion events. `wf rebuild [--stream id | --root id] [--force]` covers everything, one stream or one run tree. It refuses to run while a node seems to be serving the database (unexpired job locks, or on PostgreSQL a session listening for job notifications) unless `--force` is given, prints progress, and changes nothing if it fails. Password hashes, lockout counters and job locks are not derived and are kept.

Event types include `:run/started`, `:step/started`, `:step/completed`, `:step/cancelled`, `:flow/taken`, `:variable/set`, `:variable/removed`, `:task/created`, `:task/assigned`, `:job/created`, `:job/failed`, `:job/completed`, `:subscription/opened`, `:incident/raised`, `:incident/resolved`, `:decision/evaluated`, `:run/modified`, `:run/migrated`, `:run/imported`, `:history/imported`, `:run/import-withdrawn`, `:run/ended`, `:operation/annotated`, `:history/removal-time-set`, `:history/deleted`, `:stream/purged`, `:definition/subscribed` and `:definition/unsubscribed`.

### 6.4 What has no table

Camunda 7 has about 50 tables. Much of what they hold is available here without one:

| Camunda has tables for | Here |
| --- | --- |
| Executions | One value, `runs.state`. The engine always reads and writes the tree of scopes and tokens as a whole; `steps` answers queries about it |
| Finished runs, steps, tasks, variables and incidents | The same rows as the open ones |
| Job log, external task log, identity link log, variable details, user operation log | Queries on `events` |
| Decision inputs and outputs | The `:decision/evaluated` event that the `decisions` row points to |
| External tasks, separate from jobs | One `jobs` table; both are work that someone claims, locks, completes or fails |
| Job definitions | Derived from the model. Ids and an operator's overrides are in `definitions.jobs` |
| Comments and attachments, separately | `notes` |
| Process, decision and requirements definitions, separately | `definitions` |
| Metrics | Counts over `events` and `steps` |

STORAGE.md section 6 maps every Camunda table. The compatible API combines these into the responses clients expect.

### 6.5 Tamper evidence

The goal is that nobody, including a database administrator, can change, remove or insert history unnoticed. Three layers:

1. **Hash chain per stream.** Each event stores `hash = SHA-256(prev_hash, header fields, data_hash)`, where `data_hash = SHA-256(data_salt, data)`. Header fields are length-prefixed, with null distinct from empty and UUIDs as their 16 bytes, and exclude `period` and `event_id`. One chain per stream, not one global chain, so that runs do not wait for each other. File contents are covered by a digest in the event that references them, and deployed XML by a digest in the definition's events.
2. **Signed seals.** Once a minute, one node reads the events added since the last seal, takes the latest hash of each stream among them, computes a Merkle root over these, links it to the previous seal and signs it with Ed25519. The result is one row in `seals`. This exposes the removal of whole streams or of a stream's latest events, which a chain alone cannot.
3. **External anchor.** Each signed seal is also written outside the database (Q4). Without this, someone holding both the database and the key could rebuild everything.

**Not missing late commits.** Event ids are drawn before commit, so a slow transaction can commit an id lower than one already sealed. The sealer therefore reads the sequence's current value, then takes a transaction id of its own, and seals up to that value only once every transaction older than its own has finished. This requires each command to obtain its transaction id before it draws event ids, which locking the root or writing anything does. A transaction that stays open delays sealing for everyone, so seal age is monitored. A transaction snapshot lists running transaction ids only below its `xmax`, so the sealer counts every id from `xmax` up to its own as running as well; otherwise the newest open transaction, with no later one finished, would go unseen.

`verify` recomputes chains and seals for a stream, a period or everything, and compares them with the anchored seals. Erased contents and missing streams are accepted only with a matching deletion event or tombstone. An event whose id falls within a seal that does not cover it was added afterwards, and is reported. It does not check the derived tables, which are not hashed; `rebuild` (section 6.3) recreates them from the verified events. A scheduled run raises an alert on any mismatch.

Prevention complements detection: the service's database role can only insert into and select from `events`, `files` and `seals`, and has no access to `wf_part`. Erasing, purging, archiving and partition removal use a separate maintenance role that the service does not hold.

Limits: changes made in the interval before a seal is written may go unnoticed, and imported history is proven unchanged only from the moment of import.

**Deletion.** History can be deleted without breaking the evidence (section 6.7). Chains still verify after contents are erased because they cover `data_hash`, and the salt, erased with the contents, prevents guessing the old value from it.

### 6.6 Archiving and removal

`archive --period 2027-01` (PostgreSQL only; on H2 it fails with a message, as there are no partitions to detach). It runs as the table owner (`WF_DB_USER` = `wf_owner`), because `DETACH PARTITION ... CONCURRENTLY` cannot run inside a function. The export directory is `:archive {:dir}` (`WF_ARCHIVE_DIR`).

1. Checks that every root run in the period has ended, and lists those that have not. With `--move-open`, trees still open are moved to the current period first (the root row is locked, then `period` is updated in every table of the tree); hashes are unaffected, as they exclude `period`.
2. Refuses if a removal job still has items in the period (run `clean` first), if an event of the period is not yet sealed, or if `verify` of the period fails.
3. Detaches the partitions with `DETACH PARTITION ... CONCURRENTLY`. Live work is not blocked, and nothing can change the detached tables.
4. Exports the detached tables, so the export is exact, then checks the export as `verify --export` does and appends `:period/archived` (manifest hash, counts, first and last seal) to the `archive` stream of the month (id from `wf.id/period-id`; base period).

An interrupted `archive` is resumed by running it again (a half-finished detach is completed with `FINALIZE`). This puts detaching before exporting; the export is the same, and a failure leaves the data in detached tables rather than an export of rows that could still change.

**Export.** `<dir>/<yyyy-mm>/` holds one `<table>.csv.gz` per partitioned table (`COPY ... CSV HEADER`, UTC, bytea as `\x` hex; null is an unquoted empty field, an empty string is quoted), `seals.csv.gz` (the seals covering the period's events, contiguous), `streams.csv.gz` (per stream: id, kind, last seq, last hash), `manifest.json` and `manifest.sig`. The manifest has the format version, period, revision, per-file row count, size and SHA-256, the event count, stream count, event id range and the seal range. `manifest.sig` is an Ed25519 signature over the SHA-256 of `manifest.json` with a key of the seal key ring. The hash of the manifest is recorded in the log, so replacing the export is detected.

**Offline check.** `verify --export 2027-01` checks the signature, every checksum, the hash chains, the counts, the seals in the export (partial: the first seal's link to its predecessor is not available), that stream heads agree with the seals and that no data is missing without a deletion. `verify` of the database also checks every archived export lightly (signature, checksums, no extra files, manifest hash as recorded), and accepts a stream that has gone from the log if an export lists it with at least the sealed head.

**Drop and restore.** `archive --drop` first re-checks the whole export, then drops the detached tables and appends `:period/dropped`. `archive --restore` takes the detached tables, or, if they are gone, creates them and loads the export, attaches them, verifies the period (on failure, detaches again) and appends `:period/restored`. It deletes the export, so a stale copy cannot keep erased data. `archive --list` shows the state of each month: the last of archived, dropped and restored.

Nothing is archived automatically. Partitions are dropped automatically only by an enforced time to live in `:purge` mode.

### 6.7 Deletion and time to live

A deletion is itself a recorded event, `:history/deleted`, holding who asked, when, why and what was covered. To API clients the result is the same as in Camunda. What happens to the underlying data depends on the mode:

| Mode | Effect | What remains |
| --- | --- | --- |
| `:hide` | Rows in the derived tables are removed | All events; an operator can still read them |
| `:erase` | As `:hide`, then `data` and `data_salt` are nulled and stored files deleted | Ids, timestamps, actors, event types and hashes |
| `:purge` | As `:erase`, then the event rows are removed | A tombstone |

```clojure
{:history/deletion {:mode :hide}
 :history/ttl      {:enforce?    false
                    :window      {:start "22:00" :end "06:00"}
                    :batch-ttl   nil
                    :definitions {"invoice" {:enforce? true :mode :erase}}}}
```

These are the defaults, plus an example override. Enforcement has no default mode: startup fails if it is on and no mode is given.

**Deletion calls**

- Deleting a run's history requires that it has ended; otherwise the call returns 404 (Camunda 7.24 reports a running instance as not found). Called runs are separate and keep their history. Both rules are Camunda's.
- Camunda 7.24 has REST deletions only for a historic process instance, the variables of one, one historic variable and a batch. Others (decision instance, task, detail, logs, incident) exist only as the engine's `delete-expired!` and later native commands.
- A historic variable can be deleted while its run is open. Its history and details disappear at once (the row is marked `hidden`) and its current value is unaffected. Erasure waits until the run ends, because live state must be rebuildable from events.
- `:purge` applies to whole streams. For a single variable or decision inside a run it acts as `:erase`, since removing one event would break the chain.
- Values copied elsewhere, such as into a decision's inputs, another variable or a called run, are separate data and must be deleted separately.
- Camunda's `DELETE_HISTORY` permissions apply. Bulk deletions run as batches.
- Deleting a deployment or definition with `cascade` cancels its open runs and deletes their history in the configured mode. The definition itself is hidden, as its events are still needed for replay.
- Deleting a historic batch, a comment or an attachment uses the same modes.
- User operation log entries survive a deletion, as in Camunda. After `:erase` they lose their property changes; after `:purge` only the deletion itself is listed.

**Time to live**

- When a root run ends, the whole tree gets a removal time: the root's end plus its definition's `camunda:historyTimeToLive`, Camunda's default strategy. No value means no removal time. Standalone decisions use their decision definition's value, and batches use `:batch-ttl`.
- Values may be days or ISO 8601 durations. A model without one still deploys, unlike Camunda 7.24's default.
- Changing a definition's time to live affects runs that end later. `set-removal-time` changes existing ones.
- Removal times appear in history responses, and the cleanable reports count what is due, whether or not enforcement is on.
- With enforcement on, a job claims due trees during the window and deletes them in the configured mode. `POST /history/cleanup` runs it at once. A tree with any run still open is never touched.
- With enforcement off, nothing is removed, including by an explicit removal time. `POST /history/cleanup` still succeeds but finds no work, and the cleanup configuration reports `enabled: false`.

**Carrying it out**

1. In one transaction, the service appends `:history/deleted`, removes the derived rows and, for `:erase` and `:purge`, adds a `jobs` row of kind `removal`.
2. The `clean` process, the only continuous holder of the maintenance role, claims such jobs, waits until that event is sealed, then erases or purges. The service itself never alters events.
3. Before purging a stream it writes a tombstone: a `:stream/purged` event in its own stream, in the partition that is never archived, with the purged stream's id, last sequence number, last hash and deletion details. Tombstones are chained and sealed like any event.
4. When every stream in a month is due for purging, it writes the tombstones and drops the partitions instead of deleting rows.

`rebuild` honours deletion events, so deleted items do not come back. A run's imported history (section 11.5) is deleted along with its native stream.

**Operator command.** `redact` erases or purges a chosen run, variable or decision whatever the configured mode, including items that are already hidden, and requires a reason.

**Archives and backups.** Archived periods are out of reach of API calls (deleting an archived run returns 404), but a deletion pending when the month was archived is carried out by `clean`, and `redact` and an enforced `:erase` or `:purge` reach the export. `clean` writes the tombstones first (from the export's stream index), applies the same erase or purge to the detached tables if they are still there, and rewrites the export in place: `data` and `data_salt` nulled, files and purged streams dropped, as in the database. It signs a new revision of the manifest and appends `:period/export-rewritten`. The export never keeps erased data. Archive storage must therefore allow rewriting and deletion, unlike seal storage. Database backups are not rewritten: erased data is gone for good only when the last backup holding it expires.

### 6.8 Identifiers

Every id the engine generates is a `uuid` column: 16 bytes in each row and index entry, against 37 for the same id as `text`. The type is built into PostgreSQL and H2, so no extension is needed. New ids are UUIDv7, generated in `wf.id`, which keeps index inserts local.

Names chosen by people stay `text`: user, group, tenant and worker ids, and the resource id of an access rule, which may be `*` or a definition key. Users and groups also have an internal UUID, which names their event stream. A rule whose resource has a UUID stores that beside the text, so authorization joins compare UUIDs.

The API promises only opaque strings, and some of Camunda's ids are not UUIDs. `wf.id` converts in both directions at the edge, so clients see the original id, with one exception below:

| Id in the API | Where it comes from | Stored as |
| --- | --- | --- |
| UUID, lower case | New ids; Camunda's UUID generator | Itself |
| Whole number, such as `12345` | Camunda's database id generator, the default when none is configured | The number inside a version 8 UUID |
| Any other text | `POST /task/create` with an `id` | A version 8 UUID made from the text's SHA-256 hash, with the text in `tasks.client_id` |
| | Custom id generators in Camunda | The same UUID, without the text |
| `key:version:id` | Process and decision definitions | The UUID; key and version are columns |
| `activity:id` | Activity instances | The UUID; the activity is a column |

- The last two drop the prefix when the result would exceed 64 characters, as in Camunda. A lookup finds the row by UUID, then checks that the prefix is right.
- Version 8 is reserved for these conversions. A version 8 UUID received as text is treated as "any other text".
- Every string converts to some UUID, so an unknown or malformed id is simply not found, with Camunda's usual response, and never causes a type error in SQL.
- The exception is ids from a custom generator in Camunda that are neither UUIDs nor numbers. Looking one up by its old id still works, because it hashes to the same UUID, but responses show the UUID. The preflight reports whether there are any; if so, a table holding the original text can be added.
- Events and state hold the UUID, never the API form.

### 6.9 SQL

All SQL is in HugSQL files, separated by database:

```
resources/sql/common/       works unchanged on both
resources/sql/postgres/     PostgreSQL versions
resources/sql/h2/           H2 versions, same file and statement names
resources/migrations/postgres/
resources/migrations/h2/    same migration ids
```

At startup `:db/kind` selects `common` plus one dialect directory. The statements are loaded into a map that is passed to the store functions, so callers never know which database is in use and tests can run both in one JVM. A statement belongs in `common` only if identical text runs on both; otherwise it must exist in both dialect directories. Tests check this, and that both sets of migrations produce the tables and columns in STORAGE.md. PostgreSQL statements are never weakened to suit H2.

Camunda's list endpoints accept dozens of optional filters, so each filter is a HugSQL snippet chosen from an allowlist, and sort columns come from a fixed map. User input only ever reaches the database as a bound parameter. Ragtime runs migrations under a PostgreSQL advisory lock, so several nodes can start together.

### 6.10 H2 for local use

H2 lets a developer run and debug the service with no database server, in memory or in a local file:

```clojure
{:db/kind :h2
 :db/url  "jdbc:h2:mem:wf;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"}
```

Never for production. The H2 driver is not in the production build, the `prod` profile refuses `:h2`, and startup logs a warning. With H2 the HTTP server listens on the loopback address unless told otherwise.

The REST API, execution, hash chain, seals, `verify` and `rebuild` behave the same. The differences:

| Concern | PostgreSQL | H2 |
| --- | --- | --- |
| Nodes | Many | One; an embedded database belongs to one process |
| Partitions | By `open` and month | None; `open` and `period` are ordinary columns. `archive` is unavailable and purging always deletes rows |
| Open variable names | Unique by index | Kept unique by the lock on the root run |
| Indexes | Partial where useful | Full |
| JSON | `json` and `jsonb` columns | `text` columns. H2's JSON type rewrites whitespace, which would break hashes. No query looks inside JSON, on either database |
| Upserts, returned rows | `ON CONFLICT`, `RETURNING` | `MERGE`, `SELECT ... FROM FINAL TABLE` |
| Claiming work | `FOR UPDATE SKIP LOCKED` | The same |
| Notifications | `LISTEN/NOTIFY` | In process |
| Migration lock | Advisory lock | Not needed |
| Knowing which events can be sealed | Transaction ids (section 6.5) | An in-process lock shared with commands |
| Tamper evidence | Separate roles, external anchor | Detection only: one role, a development signing key, seals in a local file |
| `:erase` and `:purge` | Separate `clean` process | Runs inside the service |
| Import from Camunda | Yes | No |

Non-SQL differences sit behind `wf.store.dialect`. Nothing outside `wf.store.*` may test for the database kind, except configuration checks and the command line.

Commands such as `verify` need the service stopped when the database is a file; with an in-memory database they run from the REPL. The `local` profile can open H2's web console, on the loopback address only, to inspect a running database.

## 7. Jobs, timers and external tasks

### 7.1 Job executor

- Async steps, timers, external tasks, batch steps and removals are all rows in `jobs`. A row exists only while there is something left to do; what became of it is in `events`.
- Nodes claim due jobs with `FOR UPDATE SKIP LOCKED`, setting `lock_owner` and `lock_until` in a short transaction, then run each one in its own transaction on a virtual thread. Locks are transient and are not logged; failures, retry counts and completions are. A semaphore limits concurrency to less than the connection pool size.
- `LISTEN/NOTIFY` (in-process signals on H2) wakes idle executors; a timed poll covers future-dated jobs and lost notifications. The listener needs a dedicated connection that bypasses any transaction-pooling proxy.
- At most one exclusive job per root run is claimed at a time.
- Before committing, a job checks that it still owns its lock. A node that stalled past its lock expiry cannot commit a duplicate result.
- Failures decrement retries in a separate transaction. The default is three attempts; `camunda:failedJobRetryTimeCycle` is honoured. At zero retries an incident is raised.
- If a node dies, its jobs become claimable when the lock expires.

### 7.2 External tasks

`fetchAndLock` claims rows from the same table with the same `SKIP LOCKED` technique. Semantics kept exactly:

- Per-topic lock duration, variable filters, business key and definition filters, `localVariables`, priority and create-time sorting.
- Long polling through `asyncResponseTimeout`, up to the 30 minute maximum. Waiting requests park on a virtual thread and wake on notification, on the next lock expiry, or on a periodic check.
- Optional limit of one waiting request per worker id, matching Camunda's setting.
- Only the lock owner may complete, fail, extend or throw an error for a task; expired locks can still complete if nobody else has taken the task.
- `errorDetails`, per-failure `retries` and `retryTimeout`, and BPMN errors with variables.

If the server adapter can report disconnected clients (section 3.4), a waiting request checks on each wake-up and again just before claiming, and is dropped without locking tasks if its client has gone. A client that leaves during the claim itself, or behind a load balancer that keeps its own connection open, is not noticed. Its tasks become available again when their lock expires.

## 8. REST APIs

There are two, both thin layers over the same commands, queries, authentication and authorization:

| | Compatible API | Native API |
| --- | --- | --- |
| Path | `/engine-rest` | `/api` |
| Purpose | Existing Camunda clients run unchanged | New clients, operators' tools, Clojure programs |
| Shape | Camunda's, oddities included | Our own model |
| Described in | Sections 8.1 to 8.3 | Section 8.4 |

### 8.1 Scope

The base path of the compatible API is `/engine-rest`, with `/engine/default/...` as an alias. The published 7.24 OpenAPI document has 399 operations; we target 382, of which 362 are in the MVP.

| Group | Operations | Resources |
| --- | --- | --- |
| Core runtime | 113 | Deployment, process definition, process instance, execution, external task, message, signal, condition, event subscription, variable instance, engine, version |
| Tasks, jobs, decisions, identity | 157 | Task and its sub-resources, process instance comments, job, job definition, incident, decision definitions, user, group, identity, authorization, filter |
| History | 74 | All historic resources, history cleanup, user operation log |
| Operations | 18 | Batch, migration, modification, metrics, schema log |
| Deferred | 20 | Start forms (15) and task forms (5), including `submit-form` and `form-variables` |
| Not provided | 17 | Tenant, telemetry |

Deferred and not-provided paths return 404 with a Camunda-style error body. Tenant query filters are accepted: `withoutTenantId` has no effect and `tenantIdIn` matches nothing. Requests that would create or address something in a tenant, such as a deployment with `tenant-id`, return 400, so that nobody assumes isolation that does not exist.

### 8.2 Compatibility rules

- The OpenAPI document (Apache 2.0) is kept in the repository. Request and response schemas are generated from it as Malli data and then corrected where the document and Camunda's behaviour differ, by entries in `resources/openapi/overrides.edn` that each record what Camunda 7.24 was seen to do. `wf.http.history-schema-test` checks every implemented history, metrics, cleanup and history-time-to-live response against these schemas.
- DTO mapping happens only in `wf.http.dto`. Camel case never appears past it.
- Dates use Camunda's default format, `yyyy-MM-dd'T'HH:mm:ss.SSSZ`, for example `2026-01-02T03:04:05.678+0000`.
- Errors use `{"type", "message", "code"}` with Camunda's exception names and status codes, because clients branch on them.
- Deployment accepts multipart uploads with `deploy-changed-only` and `enable-duplicate-filtering`.
- `executionId` is the step's id, or the run's id for what belongs to the run as a whole. Known differences from Camunda:
  - It changes at every step, where Camunda often keeps one id along a path. Clients should not store it for longer than the wait it belongs to.
  - Camunda often gives a process instance and its only path the same id. A request with the run's id is therefore also accepted for a message or signal if exactly one step in it is waiting for that.
  - Local variables set on a step that is not a scope go to the nearest enclosing scope. On parallel paths, Camunda keeps them with the path.
- Unknown JSON properties in requests are ignored, as in Camunda. They are logged at debug level, since they often reveal a typo or an unimplemented option.

### 8.3 Managing failed runs

What operators do in Cockpit today maps to these operations, all in the MVP:

| Need | Operation |
| --- | --- |
| Find failures | `GET /incident`, `GET /process-definition/statistics?incidents=true` |
| See the error | `GET /job/{id}/stacktrace`, `GET /external-task/{id}/errorDetails` |
| Retry | `PUT /job/{id}/retries`, `PUT /external-task/{id}/retries`, `POST /process-instance/job-retries` for many |
| Fix data | `PUT /process-instance/{id}/variables/{varName}`, `PUT /task/{id}/variables/{varName}` |
| Skip or repeat a step | `POST /process-instance/{id}/modification` |
| Run a finished run again | `POST /process-definition/{id}/restart`; the new run points to the original (`restartedProcessInstanceId`) |
| Change a timer | `PUT /job/{id}/duedate` |
| Stop or cancel | `PUT /process-instance/{id}/suspended`, `DELETE /process-instance/{id}` |

Cockpit itself cannot run against this engine, because it depends on internal APIs. The service's Web UI does this work over the native API (UI-DESIGN.md): incident groups with group retry, run pages with variables, modification, migration and restart, batches and administration. It needs no compatible API.

The UI is a separate module (`ui/`, `wf.ui.*`), run embedded at `/ui` or standalone (`wf-ui.jar`). It renders on the server, calls only `/api` with the signed-in user's token, so authorization is the server's, and keeps its session in an encrypted cookie. Sign-in is OIDC or a gateway-supplied JWT (OPERATIONS.md, Web UI).

### 8.4 Native API

The native API exposes the model in STORAGE.md directly. Anything that changes state is a command; everything else is a read.

| Endpoint | Purpose |
| --- | --- |
| `POST /api/commands` | Run one command |
| `GET /api/{resource}` | List, with filters |
| `GET /api/{resource}/{id}` | Read one; a run includes its scopes, open tasks, jobs and incidents |
| `GET /api/runs/{id}/events` | What happened, in order. `stream=history` gives instead the run's imported history (11.5): its own sequence numbers and hash chain, `at` the original time and `recorded-at` the import; the response says `"stream": "history"`. The default is the run's own stream |
| `POST /api/jobs/claim` | Claim external tasks, with long polling |
| `POST /api/deployments` | Deploy files (multipart) |
| `GET /api/files/{id}` | Download a file |
| `GET /api/reports/{name}` | Reports: `run-durations`, `task-durations`, `task-counts`, `candidate-group-task-counts`, `decision-statistics`, `definition-statistics`, `step-statistics`, `history-step-statistics`, `cleanable` (`kind=run\|decision\|batch`), `metrics` and `metrics/{name}/sum`; kebab-case parameters, `{:items [...]}` |
| `GET /api/schema` | OpenAPI document generated from the Malli schemas |
| `GET /api/status/{live,ready,import,seals,cleanup}` | Health, import progress, seal status and the history cleanup job |

A command gives a file variable as `{"type": "file", "filename": ..., "mime": ..., "value": base64}`. A file read back, and in a claimed job, has `ref` in place of `value`.

Resources are `deployments`, `definitions`, `runs`, `steps`, `variables`, `tasks`, `incidents`, `notes`, `decisions`, `jobs`, `external-tasks`, `subscriptions`, `job-definitions`, `batches`, `users`, `groups` and `access-rules`. A task lists its identity links; a job and an external task give their stack trace and error details.

Besides the commands of section 5.2, `/api/commands` runs `deployment/redeploy`, `definition/set-history-time-to-live`, `history/set-removal-time` (`kind` run, decision or batch), `history/cleanup`, `history/delete-run-variables`, `message/trigger`, the `external-task/*` commands (complete, fail, bpmn-error, lock, extend-lock, unlock, set-retries, set-priority) and `batch/create`. `batch/create` takes a `kind` (run-cancel, run-suspension, run-modify, run-migrate, run-restart, job-retries, external-task-retries, variables-set, message-correlate, history-run-delete, history-decision-delete, removal-time-runs, removal-time-decisions, removal-time-batches) with its items and settings.

`wf.http.native-coverage-test` fails when an operation of the compatible API has no native counterpart, when a queryable entity has no resource, or when an engine command is neither native nor listed as internal. The deliberate exceptions, each with its reason, are forms, tenants, telemetry, Camunda discovery and login helpers, saved filters, migration dry runs and the history logs (the events of a run carry them).

```clojure
;; POST /api/commands
{:command      :run/start
 :definition   {:key "invoice"}
 :business-key "A-17"
 :variables    {"amount" 120.50M
                "order"  {:type :json :value {:lines 3}}}}

;; 200
{:op-id   #uuid "0198f..."
 :run {:run-id #uuid "0198f..." :status :active}}
```

- **Commands** are those of section 5.2 plus commands for jobs, batches, deletion and access, validated by the same Malli schemas the engine uses. The schema document lists them all.
- **One resource for running and finished.** `open=true` or `open=false` narrows a list; there is no separate history API.
- **Few filters.** Each list takes equality and range filters on its indexed columns. Sorting is by time, newest first, and paging uses a cursor, so cost does not grow with the page number.
- **Formats.** EDN or JSON by `Accept` and `Content-Type`, with the same keys in both. JSON uses kebab-case keys and RFC 3339 times. Ids are always plain UUIDs.
- **Errors** are a map with `:error`, a namespaced keyword such as `:task/not-found`, a `:message`, and Malli's explanation for invalid input.
- Liveness and readiness need no login. Everything else follows section 9.

## 9. Security

### 9.1 Authentication

Chosen with `:auth/mode`:

| Mode | Behaviour |
| --- | --- |
| `:direct` | `Authorization: Bearer` is verified against the OIDC provider's keys (issuer, audience, expiry, algorithm allowlist). `Basic` is verified against local accounts. Either can be disabled. |
| `:upstream` | Identity and groups come from configured headers set by a gateway |

Upstream mode refuses to start unless a proof of origin is configured: a shared secret header or a list of trusted proxy addresses (mutual TLS can follow once the service supports TLS). Otherwise anyone who can reach the port could claim any identity.

Every method produces the same principal, a user id and a set of groups, and everything after that point is identical.

| Method | User id | Groups |
| --- | --- | --- |
| OIDC/JWT | A configured claim | Configured claims, translated by `:group-map`; unmapped values are ignored |
| Basic | Local account | Local memberships |
| Upstream | Header | Header, translated the same way |

```clojure
{:auth/mode  :direct
 :auth/basic {:enabled? true}
 :auth/oidc  {:issuer         "https://id.example.com"
              :audience       "workflow"
              :user-claim     ["preferred_username"]
              :groups-claim   ["realm_access" "roles"]
              :group-map      {"workflow-ops"    "wf-operator"
                               "workflow-admins" "wf-admin"}
              :link-accounts? false}}
```

- The user claim should match the user ids already used in task assignments and rules, and must not be something users can change themselves.
- **Overlapping identities.** Rules refer to users by id, so a token for `demo` would act as the local account `demo`. Such a token is refused unless `:link-accounts?` is on, in which case the two are the same person and local memberships are added to the token's groups. The same applies to upstream mode.
- Local passwords are hashed with a modern algorithm through buddy; imported Camunda hashes (salted SHA-512) are verified once and then upgraded. Hashes are kept only in `identities`; the event log records that a password changed, never the hash. Repeated failures lock an account for increasing periods, and an administrator can unlock it, as in Camunda.
- Successful Basic checks are cached for a short time, since workers authenticate on every poll. The cache holds a keyed digest, never the password, and is checked against the account's current `revision`, so a password change takes effect at once. Memberships and rules are not cached with it.
- Basic credentials must reach the load balancer over TLS. Between it and the service they travel in plain HTTP, so that network must be private.

### 9.2 Authorization

Camunda's model is kept: global, grant and revoke rules over a resource type, a resource id or `*`, and a permission set. Precedence is also kept: user over group over global, and grant over revoke at the same level. Permissions are keyword sets internally and become Camunda's names or bitmasks only at the API and import boundaries. As in Camunda, some rules are created automatically; for example, assigning a task gives the assignee access to it.

This is also the role-based access control for local accounts: a role is a group with rules, and giving someone a role means adding a membership. A new installation starts with these groups:

| Group | Allows |
| --- | --- |
| `wf-admin` | Everything, including users, groups and rules. The import renames Camunda's `camunda-admin` to this id (section 11.3) |
| `wf-operator` | Read everything except identity data; start, retry, suspend, modify, migrate and cancel runs; suspend and activate process definitions; edit variables; run batches |
| `wf-deployer` | Create and read deployments; read definitions |
| `wf-worker` | Fetch, lock, complete and fail external tasks |
| `wf-user` | Start processes and read definitions; tasks are reached through assignment and candidacy |
| `wf-viewer` | Read definitions, runs, tasks and history |

They are ordinary groups and rules. They can be changed, narrowed to certain process definitions, or deleted, and upgrades do not touch them. All management goes through Camunda's user, group and authorization endpoints, and every change is an event with an actor.

The `create-admin` command creates the first local administrator, reading the password from standard input or a file. It also restores the `wf-admin` rules if they were removed by mistake. There is no default password. With OIDC only, `:group-map` supplies the first administrator.

List queries apply authorization inside SQL, so counts and paging are correct. As in Camunda, enforcement is a configuration switch, but ours defaults to on.

### 9.3 Other controls

- No code execution from deployed content by default: only JUEL and FEEL are enabled, no reflection from expressions, no Java deserialization. Enabling a language that can run code (section 4.5) is an explicit operator decision.
- Deployment rights are equivalent to configuring outbound calls, so connectors support a host allowlist and refuse private, loopback and link-local addresses by default (section 5.6).
- Variable values and credentials are never logged. Logged exceptions show their class, message and stack, and the keys of their `ex-info` data, never its values.
- OIDC discovery and key fetches have a size cap, a deadline and no redirects. The `jwks_uri` of a discovery document may not downgrade `https`, and on a host other than the issuer's it must not resolve to a private address unless `:jwks-allow-private` covers it. In the prod profile the issuer must be `https`.

### 9.4 Room for multi-tenancy

Not supported now. Only what would be costly to add later is done up front:

- **Events.** `tenant_id` is in the event header and covered by the hash, always null. Adding it later would need a second hash format.
- **Tables.** `deployments`, `definitions` and `runs` have a nullable `tenant_id`. Definition versions are unique by `UNIQUE NULLS NOT DISTINCT (kind, tenant_id, model_key, version)`, so null behaves as one ordinary tenant. Other tables can gain the column later, as adding a nullable column is immediate, and be filled by `rebuild`.
- **Lookups.** Finding a definition by key, or the target of a message or signal, happens in one namespace.
- **Filters.** Authorization conditions are added to queries in one place, where a tenant condition would go too.
- **Context.** Commands and queries take a context map holding the principal. A tenant would be another key, not a new argument everywhere.

Adding it would then mean tenant memberships, the tenant endpoints, the `tenant-id` paths and parameters, filtering, and import. Runs would inherit the tenant of their definition, as in Camunda.

## 10. Operations

**Logging.** mu-log events carry run, definition, step and operation ids as context. A small custom publisher writes them to SLF4J, and Logback outputs JSON. Library logs use the same backend, giving one stream.

**Metrics.** Not Prometheus: engine code emits `:wf/metric` mu-log events through `wf.telemetry/record!` (one volatile read while off), and a separate publisher aggregates them in memory and a small exporter of our own sends them as OTLP/HTTP JSON (`:telemetry :otel`), with no dependency on the OpenTelemetry SDK; a Prometheus backend is driven through an OTel collector. The exporter keeps cumulative state, so a failed export is dropped after bounded retries without a queue. The endpoint is operator configuration and exempt from the connector private-address block. Catalogue, name mapping, dashboard and alerts: OPERATIONS.md. Covered: command latency, job acquisition lag, queue depth per topic, retries, incidents, pool usage, long-poll waiters, seal age, deletions waiting to be carried out, history due for removal, partitions available and import progress.

**Configuration.** One aero file with profiles (`local`, `test`, `prod`), validated at startup. `local` uses H2; the others use PostgreSQL. Secrets come from environment variables or mounted files.

**Load balancer.** The service is expected to run on a private network behind a load balancer that terminates TLS, such as an AWS ELB:

- Its idle timeout must be longer than the longest `asyncResponseTimeout` that workers use. Defaults are often around a minute, while long polls can last 30.
- The service's idle timeout for open connections must be longer than the load balancer's, or some requests fail when a connection is reused just as it closes.
- Health checks use the readiness endpoint, which fails as soon as shutdown begins. Waiting long polls are then answered with an empty list so that workers reconnect to another node.
- `X-Forwarded-*` headers are not read at all. Upstream authentication uses its own identity headers, accepted only with the shared secret or from a trusted proxy address.
- Request bodies over `:http :max-body-bytes` (50 MiB by default) are refused with 413.

**Retention.** By default history is kept forever: deletion calls hide it, and time to live is calculated and reported but not enforced. Enforcement can be switched on globally or per definition (section 6.7). Archiving by period is a separate operator action (section 6.6).

**Rebuild.** A command recreates the derived tables from events, for one run, a period or everything attached. CI also uses it to prove that projections match the log.

**Packaging.** One uberjar and one container image with the subcommands `serve`, `migrate-db`, `import`, `rebuild`, `verify`, `archive`, `clean`, `redact` and `create-admin`. `clean` is needed only when `:erase` or `:purge` is in use. A second uberjar for local use adds the H2 driver.

## 11. Import from Camunda 7

"Import" means moving data from Camunda 7 into this engine. "Version migration" means moving a run between definition versions inside this engine.

### 11.1 Scope options

Chosen per import with `--scope`:

| Scope | Moves | Camunda 7 afterwards | Best when |
| --- | --- | --- | --- |
| `definitions` | Deployments, definitions, identity, authorizations, filters | Stays in use until its runs finish | Runs are short-lived, or lowest risk is the priority |
| `running` | The above plus open runs | Stopped; database kept as an archive | Old history is rarely needed |
| `full` | The above, then selected history in the background | Stopped; database kept until the background import is signed off | Audit or reporting needs one system |

Scopes build on each other, and a later import can widen the scope of an earlier one. `full` is the expected choice here. Its downtime is the same as for `running`, because history is imported after work has resumed.

### 11.2 Preconditions

- The source is PostgreSQL on the 7.24 schema. Camunda's own scripts do that upgrade; supporting a single source version keeps the importer small.
- Source access is read-only, ideally to a replica or clone for rehearsals.
- No unfinished Camunda batches for `running` and `full`.
- The target is PostgreSQL.
- No tenants in the source. Importing them without isolation would expose one tenant's data to another, so the importer refuses.
- If several named engines exist, each has its own tables and is imported separately.

### 11.3 Steps

1. **Preflight.** Reads the source and writes an EDN and Markdown report. Changes nothing. It lists unsupported elements, scripts by language (including FEEL), Camunda 8 models, bean and delegate names missing from the handler registry, unparseable expressions, Java-serialized variables, tenants, CMMN data, open batches and the id formats in use, each with the definitions and numbers of runs affected. It also writes a skeleton handler registry containing every bean method and delegate found.
2. **Definitions and identity.** Original ids (section 6.8), keys, versions, XML and current time to live values are kept. The group `camunda-admin` is renamed `wf-admin` everywhere it appears: the group itself, its memberships and the authorization rules that name it. If `wf-admin` already exists, the two are merged and duplicate rules dropped. Clients that address `camunda-admin` by id get 404 afterwards, and the preflight lists any configuration that mentions it. Imported definitions skip the checks that would block deployment; those that fail are marked non-startable and reported. Password hashes and salts are carried over.
3. **Warm copy.** While Camunda still runs, all open runs are translated and imported as *held*: no job runs, no worker sees them, and commands on them are refused. `import_items` stores a fingerprint of each run tree, hashed from all its source rows.
4. **Quiesce.** Stop all Camunda nodes. Downtime starts; the source no longer changes.
5. **Delta.** Fingerprints are recomputed inside PostgreSQL. Only trees that changed are imported again: a new `:run/imported` event and its variable events replace the earlier state, and runs that have since ended get `:run/import-withdrawn`. New runs are added.
6. **Verify** live data (section 11.7).
7. **Activate.** Held runs are released, clients are pointed at the new base URL and the job executor starts. Downtime ends.
8. **Background history** (`full`). See 11.5.

Downtime therefore depends on how much changed since the warm copy and on verification, not on the size of the history. Rehearsals measure it. Repeating step 3 shortly before step 4 shortens it further.

The importer records its progress in `import_items`, so it can be stopped, resumed and rerun without duplicates.

### 11.4 Translating open runs

| Camunda source | Target |
| --- | --- |
| `ACT_RU_EXECUTION` | Scopes and tokens; leaf active executions become tokens and scope executions become scopes, identified by step id instead of execution id; event-scope executions become compensation records, `SUPER_EXEC_` becomes the call link |
| `ACT_RU_VARIABLE`, `ACT_GE_BYTEARRAY` | `variables`, `files` |
| `ACT_RU_TASK`, `ACT_RU_IDENTITYLINK` | `tasks`, `participants` |
| `ACT_RU_JOB` | `jobs`, by handler type, keeping due date, retries and priority |
| `ACT_RU_EXT_TASK` | `jobs` with topic, worker, lock expiry and retries |
| `ACT_RU_EVENT_SUBSCR` | `subscriptions` |
| `ACT_RU_INCIDENT` | `incidents` |
| `ACT_HI_*` rows still open | What the runtime tables lack, such as start times and who started the run; `steps` rows for steps in progress |

Camunda's execution tree is compacted in ways that depend on the model, so each tree is interpreted against its parsed definition, not by row shape alone. Any run that cannot be interpreted with certainty is skipped and reported, never guessed. Since Camunda is stopped afterwards, activation is refused until the operator has acknowledged every skipped run.

Each imported run's stream is built by hand: `:run/started` (stamped with the original start time), a `:run/imported` marker, then the events that rebuild the state (steps, waits, one `:variable/set` per variable, incidents, suspension). It replays like a native one, and its variables can be erased individually. The marker holds no state; nothing is replayed from it.

Until `:run/import-activated` an imported run is held: `runs.held` and `jobs.held` are set, jobs are not claimed, commands are refused (`409 run/held`) and messages and signals do not reach it. Activation appends the event to every held run and arms the start events of the imported definitions. A run that changed after the warm copy is withdrawn (`:run/import-withdrawn`, its steps cancelled, the run ended as canceled and hidden) and imported again under a derived run id; the id of such a run therefore changes. Definitions suspended in the source are suspended after their deployment (`:definition/suspension-set`, which also covers their start timers); job definitions keep their own state and runs their own suspension. File variables are stored in `wf.files` (name and MIME type kept, owned by the stream that holds the event) and referred to by `:variable/set`; one over the limit of `:variables :max-binary-bytes` (10 MiB by default) is left out and reported. Things the importer cannot carry are listed in the report with the source id and reason: Java-serialized and oversize file variables, tenants (the import is refused), a compensation already running, CMMN and forms. A waiting inclusive join is a join token with one arrival per open activity instance at the gateway, as for parallel joins, and fires by the usual rule when the next branch arrives or leaves. Compensation event scopes become holders: each `compensate` event subscription becomes `:compensation/subscribed` (in creation order, owned by the scope of its execution; a scope's own subscription, named by its event scope execution, gets that execution as `:holder`, and the local variables of the event scope become variables of the holder). Job locks are copied after projection so that a worker's lock survives.

Source options: `--source-url`, `--source-user`, `--source-password-file` (or `WF_IMPORT_SOURCE_PASSWORD`), `--schema`, `--prefix` and `--zone` (the Camunda JVM time zone, default UTC; its timestamps carry none). Actions: `--scope definitions|running|full`, `--dry-run`, `--delta`, `--acknowledge <who>`, `--activate`, `--verify`, `--status`. `full` imports as `running` and reports the background history as pending (not built yet). `GET /api/status/import` returns the item counts per kind and status.

External task ids and locks are preserved, so a worker that fetched a task from Camunda before the cutover can complete it against the new engine. Run, step, task and job ids are kept as well. Execution ids are not, so a client that stored one must look it up again after the cutover.

### 11.5 Background history

The operator chooses what to bring over, in order of priority:

```clojure
{:history
 [{:state :running}                                      ; earlier steps of live runs
  {:definitions ["invoice"] :from "2024-01-01"}
  {:from "2025-07-01"}]
 :rate {:rows-per-second 5000
        :pause-when {:command-p99-ms 100}}}
```

An entry selects finished root runs by definition key and by start time (`:from` inclusive, `:to` exclusive; a date or an instant); `:state :running` selects the runs imported live.

- **No conflict with live work.** Anything open at cutover belongs to the new engine; the background task imports only what had already finished in Camunda. The two sets never overlap, even if a run ends in the new engine before its earlier history arrives.
- **Separate streams.** Imported history goes into its own event stream per run (kind `run-history`, id derived from the run id), with original timestamps and actors in `at` and `actor` and the import time in `recorded_at`. It opens with `:history/imported`, which gives the projection its context, then holds `:run/started`, steps, tasks, variables, incidents, `:run/ended` and the removal time, reusing the live event types. Live hash chains are not touched. Seals and `verify` treat the streams like any other (D6.5).
- **Closed rows only.** It writes only events and closed rows, in the partitions for the months when the runs started (created first). Execution never reads it, so order and speed do not affect open runs. A run imported live (`:state :running`) gets a stream of only the steps and tasks that had ended by its warm copy, with the live run's id; steps it has already are left out.
- **Deletions are respected.** Removal times are carried over from Camunda as absolute times. If a run's history is deleted or purged here, the importer skips it, and reruns do not bring it back; deleting a run's history also deletes its imported stream. The deletion that withdrawing a live copy makes does not count: a run that ended in Camunda after the warm copy gets its history.
- **Throttled.** It runs as its own process with its own small connection pool, limited by rate and pausing while a latency probe is above the limit. The probe is the p99 of a few cheap round-trips to the database, because the service does not measure its commands' latency in process.
- **Controllable.** It can be paused, resumed and run again with further selections; roots already imported are not redone. Each root run, with its called runs, is one transaction. Events are loaded with `COPY` on PostgreSQL and with inserts on H2; derived rows are written by the projection in the same transaction.
- **Files.** A file variable of imported history is stored like a live one, owned by the history stream; oversize ones are left out as for live runs, and the variable stays with a null value.
- **Deleting a variable.** Deleting one historic variable (or all of a run) names its events on the run's own stream and on the history stream, so that it is hidden, erased in `:erase` and `:purge` mode with its file, and stays gone after a rebuild (6.7).
- **Not imported.** Job logs, external task logs, variable updates and details, the user operation log, identity link logs, candidate groups of past tasks and standalone tasks. Variables are their last value; deleted variables are left out. History of a tree is found by `ROOT_PROC_INST_ID_`.

Finished runs can also be imported before cutover, since they no longer change. Until the task completes, history queries return only what has arrived; `GET /api/status/import` reports progress per selection. The Camunda database must be kept, unchanged, until the operator signs off the result.

### 11.6 Java-serialized variables

Their bytes are never read or copied. The preflight lists each one by definition, variable name and class.

- **Open runs:** resolve them in Camunda before cutover, by storing JSON instead and rewriting or finishing the affected runs. Otherwise the run is skipped, unless the operator lists the variable as safe to drop.
- **History:** the variable's name, type and class are kept, and its value is marked as not imported.

### 11.7 Verification

- Row counts per definition, process step, state and topic on both sides.
- For every open run, the activity instance tree and a checksum of each variable.
- For history, counts and checksums per selection and month, reported as the background task proceeds.
- A dry run against a clone, in which imported runs are advanced with stub handlers.
- Full rehearsals until the report is clean and the window length is known.

### 11.8 Coexistence and rollback

With scope `definitions`, both engines run for a time:

- Process definitions are suspended in Camunda without their runs, which stops new starts, including start timers. Two side effects need handling, and the importer generates the calls for both:
  - Suspending a definition also suspends its job definitions, so jobs created later by existing runs would never execute. Each job definition except start timers must be reactivated, individually by id.
  - A suspended definition cannot be started by a call activity either. Definitions that open runs still call must stay active, with direct starts blocked at the client or gateway.
- Workers poll both engines.
- Messages that continue an existing run go to the new engine first, then to Camunda if nothing matched. This logic belongs in the calling application or its gateway.

The source is never modified by the importer, so rollback before activation is simply restarting Camunda. After activation there is no reverse import: rolling back loses work done since. The decision point is therefore the verification report in step 6. The background history import can fail and be repeated without affecting live work.

## 12. Testing strategy

| Layer | Method |
| --- | --- |
| Parsers, expressions | Example and property tests; Camunda's behaviour recorded as fixtures |
| Core | Generated models and command sequences checked against invariants: no lost tokens, replay equals snapshot, ended runs have no open rows, jobs or subscriptions |
| Store | The same suite on PostgreSQL 16 in Testcontainers and on H2 in memory. Partitions, roles, clustering, import and performance are tested on PostgreSQL only |
| Audit | Events edited, deleted, reordered and inserted directly in the database; every case must be detected. Deletions in each mode must verify, and the same changes without a deletion event must not |
| API | Compatible responses validated against Camunda's OpenAPI schemas and native ones against our own, on both databases |
| HTTP server | The adapter suite (section 3.4) on Jetty and on one other server, so that the code stays independent of Jetty |
| Ids | Generated strings survive conversion to a UUID and back; UUIDs sort the same as text and as column values |
| Access | The same rule matrix for a local account, a token and an upstream header must give the same result |
| Compatibility | Differential tests: the same scenario runs against a Camunda 7.24 container and this engine, and normalized responses are compared |
| Clients | Official Java and JavaScript external task clients run unmodified |
| Cluster | Nodes killed mid-job; no lost or doubly committed work |
| Import | Generated Camunda databases covering each construct at each wait state; background history import under live load |

Differential testing is the main defence against subtle incompatibility, since much of Camunda's behaviour is undocumented.

## 13. Risks

| Risk | Response |
| --- | --- |
| Undocumented Camunda behaviour that clients rely on | Differential tests, prioritised by what your models and clients actually use |
| Expression differences | Deployment-time parsing, coercion fixtures, preflight over all existing models |
| Execution tree translation errors | Model-aware translation, skip and report when uncertain, rehearsals |
| Effort to port Java delegates and beans | Preflight inventory and generated registry skeleton early; delegates can also be converted to external tasks |
| API surface (362 operations in the MVP) | Generated schemas, shared query builder, delivery in order of use |
| Unlimited history growth | Open rows in their own partitions; monthly partitions and archiving for the rest |
| Something works on H2 but fails on PostgreSQL | CI must pass on PostgreSQL; H2 results never stand in for it |
| Long runs block archiving of their period | `--move-open` moves them to the current period |
| Signing key lost or exposed | Key ids allow rotation; anchored seals limit what an exposed key can forge |
| "Deleted" history still exists under `:hide` | Documented default; use `:erase` or `:purge` where data must go |
| Enforcing time to live removes history unexpectedly | Off by default and needs an explicit mode; check the cleanable reports before switching it on |
| Camunda 7 support ending | Community Edition ended in October 2025; confirm Enterprise dates against your contract |
