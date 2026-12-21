# Workflows

A standalone workflow management service, written in Clojure. For compatibility, it executes Camunda 7 BPMN and DMN models. It stores all state as an insert-only, hash-chained event log in PostgreSQL (H2 for local use).

- **Native API** under `/api`, with its own model and terms.
- **Camunda 7.24 compatible REST API** under `/engine-rest` for existing clients.
- **Event sourced:** events are the truth; queryable tables are derived and can be rebuilt. Sealed, signed hash chains make tampering detectable (`verify`).
- **Camunda import:** moves definitions, identity and running instances from a Camunda 7 database, with history imported in the background.
- **Operations:** job executor, external tasks, HTTP connector with SSRF protection, OIDC or upstream authentication, OTLP metrics export, archive and restore.

## Quick start

Requires Java 25 and the Clojure CLI.

    clojure -M:local -m wf.main serve     # in-memory H2 on 127.0.0.1:8080

Production build (no H2 in the jar):

    clojure -T:build all
    WF_PROFILE=prod java -jar target/wf.jar serve

Other subcommands: `migrate-db`, `create-admin`, `verify`, `clean`, `redact`, `archive`, `import`, `rebuild`.

## Tests

    clojure -M:dev:local:test -m kaocha.runner unit integration

PostgreSQL tests use Testcontainers and need Docker. See [AGENTS.md](AGENTS.md) for the full test, differential and lint commands.

## Documentation

| Document | Contents |
| --- | --- |
| [DESIGN.md](docs/DESIGN.md) | behaviour, architecture, decisions |
| [OPERATIONS.md](docs/OPERATIONS.md) | configuration, deployment, health, troubleshooting |
| [NATIVE-API.md](docs/NATIVE-API.md) | the `/api` API |
| [PORTING.md](docs/PORTING.md) | moving delegates, listeners and scripts to handlers |
| [DIFFERENCES.md](docs/DIFFERENCES.md) | known differences from Camunda 7.24 |
| [IMPORT-RUNBOOK.md](docs/IMPORT-RUNBOOK.md) | importing from Camunda 7 |
| [STORAGE.md](docs/STORAGE.md) | tables and row lifespans |
| [SECURITY-REVIEW.md](docs/SECURITY-REVIEW.md) | security findings |
| [PERFORMANCE.md](docs/PERFORMANCE.md) | measurements |

## Licence

[Eclipse Public License 2.0](LICENSE). Dependencies keep their own licences (DESIGN section 3.3); `clojure -T:build licences/check` enforces an approved list.
