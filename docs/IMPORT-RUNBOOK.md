# Import runbook: Camunda 7 to this service

Design and rules: DESIGN section 11. Every command below is `wf import --source-url <jdbc-url> [--source-user u] [--source-password-file f] ...` against the target configured by `WF_PROFILE` and its database settings. The importer only reads the source. Each step records its progress in `wf.import_items`, so it can be stopped and run again; `--status` (or `GET /api/status/import`) shows where it is.

Exit codes: 0 done, 1 `--verify` found differences, 64 bad usage or a bad `--history-file`.

## Always, before any scope

1. **Preparation.**
   - Keep the Camunda database unchanged and backed up until sign-off. Rehearse on a clone first; repeat rehearsals until the reports are clean and the window is known.
   - Create the target database (`migrate-db`) and an admin (`create-admin <user-id>`).
   - Run the preflight (`wf.import.preflight` over the model files; it changes nothing). Fix or accept every item: unsupported elements, scripts, unparseable expressions, tenants and unfinished batches (both refuse a `running` or `full` import), Java-serialized variables and files over `:variables :max-binary-bytes` (reported and left out), missing bean and delegate names. Runs whose compensation is already running (handlers started, thrower still waiting) stay skipped: let them finish in Camunda, or acknowledge them. Completed compensable activities and waiting inclusive joins are imported.
   - Fill the handler registry for every bean method and delegate the preflight lists.
2. **Abort at any point before activation.** Nothing in Camunda changed except what you did by hand (suspended definitions): restart Camunda, undo those steps, and drop or recreate the target database. After activation there is no reverse import (DESIGN 11.8).

## Scope `definitions`

Deployments, identity, authorizations and filters only; Camunda keeps running its instances and both engines coexist.

1. Preparation (above).
2. **Import:** `--scope definitions`. Check the report for definitions marked non-startable. Definitions suspended in Camunda arrive suspended.
3. **Verify:** `--verify`; counts per definition on both sides must match.
4. **Switch new starts:** suspend the definitions in Camunda without their runs, then reactivate each job definition except start timers, and keep call-activity targets active (DESIGN 11.8). Point starters and workers (both engines) at the new base URL for those definitions.
5. **Sign-off:** a new instance of each definition completes here; nothing starts in Camunda. Abort: reactivate definitions in Camunda and point clients back.

## Scope `running`

Adds the open runs.

1. Preparation (above).
2. **Warm copy** (Camunda still running): `--scope running`. Runs are imported held; skipped runs are listed with reasons. Decide for each: fix in Camunda and re-import, or acknowledge (`--acknowledge <who>`) to leave it out.
3. **Dry run** on a clone: `--dry-run` advances the imported runs with stub handlers.
4. **Quiesce:** stop all Camunda nodes and anything that writes to the database. Downtime starts here.
5. **Delta:** `--delta` re-imports trees that changed (new revision), withdraws those that ended or vanished and adds new ones. Note the counts.
6. **Verify:** `--verify`; exit code 1 means differences, listed in the report. Resolve and repeat steps 5 and 6, or abort.
7. **Activate:** `--activate` releases the held runs and arms start events. Point clients at the new base URL and start the job executor. Downtime ends; record its length.
8. **Sign-off:** open runs finish on the new engine with the expected path and variables; workers fetch and complete tasks; counts per definition and step are as in the verification report. Keep Camunda untouched until the owners agree.

## Scope `full`

As `running`, plus finished history in the background.

1. Preparation (above) and a **selection file** (EDN), in order of priority:

   ```clojure
   {:history [{:state :running}                          ; earlier steps of live runs
              {:definitions ["invoice"] :from "2024-01-01"}
              {:from "2025-07-01"}]
    :rate {:rows-per-second 2000 :pause-when {:command-p99-ms 100}}}
   ```

   `:from` is inclusive and `:to` exclusive, on the start time of the root run. `:rate` is optional.
2. Steps 2 to 6 of `running`, with `--scope full --history-file <file>` at the warm copy. This stores the selection; a bad file stops the command with exit 64 before anything is imported.
3. **Activate:** `--activate` also starts the history import afterwards, in the same process. Run it where it can stay up, or use `--history` later.
4. **Operate the history:**
   - `--history` runs or resumes the stored selection (or the one in `--history-file`); roots already done are not redone.
   - `--pause` stops it after the tree it is on, from any process; `--resume` clears the pause and continues.
   - `--status` or `GET /api/status/import` show the selection, counts of roots done and skipped, rows and how often it waited.
   - Watch command latency of live work. If it rises, lower `:rows-per-second` or set `:pause-when`, pause, and resume later. The importer uses its own small connection pool.
5. **Verify history:** per selection, counts of runs, steps, tasks and variables against `ACT_HI_*`; `wf verify` for the log. Skipped roots (definition not imported, history deleted here) are listed with reasons.
6. **Sign-off:** all selections `done`, the verification report is clean, history queries (`/engine-rest/history/*`, `/api/runs`) agree with Camunda on sampled runs, and the owners accept. Then Camunda may be retired, and `import_items` dropped (STORAGE).

## If something goes wrong

- Background history failed or was stopped: fix the cause and run `--history` again; it resumes.
- Wrong selection: runs already imported stay; delete a run's history through the API to remove it, and the importer will not bring it back.
- Activation done but the result is not accepted: there is no reverse import. Decide at the verification step.
