# Porting guide: Java delegates, beans, listeners, scripts and connectors

Models keep their Camunda names; what changes is the code behind each name. Java classes do not run here. Design: [DESIGN.md](DESIGN.md) sections 4.4, 4.5, 5.5 and 5.6; plan: [IMPL.md](IMPL.md) section 5. The import preflight lists every class, delegate expression and bean method a model uses, with counts of definitions and open runs, and writes a skeleton registry; start from that.

## Choosing a target

| Camunda construct | Port to | Notes |
| --- | --- | --- |
| `camunda:class`, `camunda:delegateExpression`, `camunda:expression` on a service task, send task or business rule task | Handler in the registry, under the same name | The default |
| Same, with side effects that may repeat or take long | Handler with `:mode :detached` on an `asyncBefore` step; or an external task worker | Must be idempotent |
| Logic best left in Java | `camunda:type="external"` and a worker (`/engine-rest/external-task` or `POST /api/jobs/claim`) | Edit the model, or keep the delegate name and make the handler start the work |
| Execution and task listeners | Handler under the listener's name | Same registry |
| `${bean.method(args)}` in conditions, mappings, listeners | Bean method in the registry | In-process only; an expression cannot wait for a worker, so port these first |
| `http-connector` | Nothing to port | Built in (hato); configure `:connectors :http` |
| `soap-http-connector` and other connectors | `http-connector` with an XML payload, or a handler | Deployment rejects other connector ids |
| Scripts in Groovy, JavaScript and so on | FEEL, a handler or an external task | Rejected at deployment unless a plugin enables the language (DESIGN 4.5) |
| Scripts in FEEL | Nothing; supported | Camunda 8 style `=` expressions are not accepted |
| Delegates that call `RuntimeService`, `TaskService` and so on | Redesign: return variables, or call the REST API | No Java API exists |

## The registry

A registry is a var holding a map. The `:handlers` setting names it (a symbol, or a vector of symbols that are merged):

```clojure
(ns acme.handlers)

(def registry
  {:delegates {"com.acme.ChargeCard" {:fn #'acme.billing/charge-card}
               "shipOrder"           {:fn #'acme.shipping/ship :mode :detached}}
   :beans     {"pricing" {"discount" #'acme.pricing/discount}}})
```

    ;; config.edn on your classpath
    :handlers acme.handlers/registry

Your project depends on the engine, builds an uberjar with its own `config.edn` and `acme.*` code, and runs `wf.main`. With a registry set, deployment rejects unknown bean methods and misplaced detached handlers; unknown delegate names fail the first time they run, with `no handler registered for <name>`.

**Delegate function.** Takes one map, returns nil or a map; the result is validated:

| Input key | Content |
| --- | --- |
| `:variables` | The visible variables as plain values, keyword keys |
| `:fields` | Evaluated `camunda:field` injections, keyword keys |
| `:execution` | `{:id :process-instance-id :process-definition-id :current-activity-id :current-activity-name :business-key :event-name ...}` (present keys only) |
| `:task` | The task, for task listeners |

| Result key | Meaning |
| --- | --- |
| `:variables` | Variables to set (keyword or string keys) |
| `:bpmn-error` | `{:code "X" :message "..."}`; caught by an error boundary or event subprocess |

Any other key is an invalid result and fails the step. A thrown exception is a technical failure: the job retries (default three attempts, or `camunda:failedJobRetryTimeCycle`) and then raises an incident.

**Bean method.** Takes the evaluated arguments and returns a value, or `{:result v :variables {...} :bpmn-error {...}}` to also set variables. `execution` and `task` arrive as plain maps, so a bean that changed variables through them returns `:variables` instead.

**Modes.** A synchronous handler runs inside the command's transaction and holds a connection; keep it fast. `:mode :detached` runs it from a job with no transaction open, then records the result; it may run more than once.

## Examples

### Java delegate to handler

Before:

```java
public class ChargeCard implements JavaDelegate {
  public void execute(DelegateExecution ex) {
    int amount = (Integer) ex.getVariable("amount");
    if (amount <= 0) throw new BpmnError("INVALID_AMOUNT", "Amount must be positive");
    ex.setVariable("receipt", gateway.charge(amount));
  }
}
```

After (the model still says `camunda:class="com.acme.ChargeCard"`):

```clojure
(defn charge-card [{:keys [variables]}]
  (let [amount (:amount variables)]
    (if (pos? amount)
      {:variables {:receipt (gateway/charge amount)}}
      {:bpmn-error {:code "INVALID_AMOUNT" :message "Amount must be positive"}})))
```

### Delegate expression and field injection

Before: `camunda:delegateExpression="${notifier}"` with `<camunda:field name="channel"><camunda:string>mail</camunda:string></camunda:field>` and `@Component("notifier")`.

After: register the delegate under the name the expression resolves to, and read `:fields`:

```clojure
{:delegates {"notifier" {:fn (fn [{:keys [fields variables]}]
                               (notify! (:channel fields) (:to variables))
                               nil)}}}
```

### Bean method in an expression

Before: `${pricing.discount(order, 5)}` with a Spring bean `pricing`.

After: the model is unchanged; register `{:beans {"pricing" {"discount" #'acme.pricing/discount}}}` and take plain data:

```clojure
(defn discount [order pct] (* (:total order) (/ pct 100.0)))
```

A variable with the same name as a bean wins over the bean. The method is called when the expression is first reached; the result is recorded, so replay never calls it again.

### Listener

An execution or task listener (`camunda:class`, `delegateExpression`, `expression`) is a registry entry like any delegate; `:execution` has `:event-name` ("start", "end", "take") and `:task` is present for task listeners. Variable changes go back through `:variables`.

### Script to FEEL

Before (Groovy): `<camunda:script scriptFormat="groovy">execution.setVariable("total", price * qty)</camunda:script>`

After, as an output mapping with FEEL, or a handler for anything with effects:

```xml
<camunda:outputParameter name="total">
  <camunda:script scriptFormat="feel">price * qty</camunda:script>
</camunda:outputParameter>
```

A condition: `<conditionExpression language="feel">amount &gt; 100</conditionExpression>`. Groovy that reads or writes variables translates to FEEL; Groovy that does I/O belongs in a handler or a worker.

### Connector

`<camunda:connector><camunda:connectorId>http-connector</camunda:connectorId>` with `url`, `method`, `headers` and `payload` inputs works unchanged and returns `statusCode`, `response` and `headers` (lower-case names). Any status is a result, not a failure. Redirects are followed for GET, HEAD and 303 only. Calls to loopback, private and link-local addresses are refused unless the host is in `:allow-private` (default on outside the local and test profiles), so a model that calls an internal service needs an entry there. Set `:allowed-hosts`, `:timeout-ms` (under the job lock time) and `:max-response-bytes` in `:connectors :http`; retries are the job executor's. Credentials are never logged.

### External task worker

Existing workers using the Camunda REST API or the official Java and JavaScript clients run unchanged against `/engine-rest/external-task/fetchAndLock`. New workers can use `POST /api/jobs/claim` and the `external-task/*` commands (NATIVE-API.md).

## Testing a port

Use the in-memory driver; no database is needed:

```clojure
(require '[wf.engine.driver :as d] '[wf.bpmn.validate :as v])
(def model (first (:models (v/validate-source (.getBytes (slurp "invoice.bpmn"))))))
(def drv (d/driver model
                   {:delegates {"com.acme.ChargeCard" {:fn #'acme.billing/charge-card}}
                    :beans {"pricing" {"discount" #'acme.pricing/discount}}}))
(d/start! drv {"amount" 5})
(d/state drv)
(d/assert-replay! drv)
```

`assert-replay!` checks that replaying the events gives the same state. More driver calls (`waiting`, `complete!`, `events`) are in the `wf.engine.driver` docstring.

## Checklist per item

1. Find it in the preflight report (definitions, open runs, usage count).
2. Choose a target from the table above.
3. Write the function with plain data in and out; keep I/O in synchronous handlers short, or use `:detached` or a worker.
4. Register under the original name; add it to the registry var named by `:handlers`.
5. Test with the driver, then deploy the model unedited and run a scenario against the service.
6. Repeat the preflight until no names are missing.
