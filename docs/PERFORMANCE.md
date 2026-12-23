# Performance

Measurements against the targets of [IMPL.md](IMPL.md) section 6 (Phase 12), on PostgreSQL 16 with `jit = off`. The earlier schema-only and task list results are in [STORAGE.md](STORAGE.md) section 8.

## Rig and method

- **Hardware.** An Apple M1 Pro laptop (8 cores, 32 GB) running other work. PostgreSQL ran in a colima VM of **2 vCPUs, 4 GiB RAM** and 40 GB disk (container `postgres:16`, `shared_buffers` 1 GB, fsync on). The engine ran on the host and reached PostgreSQL through colima's port forward: 0.5 ms round trip for `SELECT 1`, 1.3 ms with 40 threads busy. During load the VM's two vCPUs were saturated, so most numbers are limited by the rig, not by the engine. A target can be judged only where the text says so.
- **Two engine nodes** are two service instances in one JVM, each with its own connection pool (20), job executor, external task service and `LISTEN` connection, against one database. Load goes through the service functions (`wf.service.command`, `wf.service.external`), not HTTP and not authorization. The sealer runs in the same JVM.
- **The load** is a run of five steps: start, an external task, a background (async) step, a gateway, the end. Six starter and six worker threads per node, started runs limited to 300 queued tasks. A **step completion** is a `step/completed` event, about 4.8 per run; there are about 22 events per run.
- **Programs** (`dev/wf/bench/`, not part of any test run; need Docker or `url=` of a PostgreSQL 16): `load` (`throughput`, `wake`, `recovery`), `queues` (claim and fetch cost against backlog), `soak` (soak and failover), `size` (history size), `tasks` (task list, existing), `ui` (UI queries), `reports` (run, decision and engine reports, batch progress), `pages` (report page response times). Example: `clojure -M:dev:local:test -m wf.bench.load throughput secs=60 [partitions=60]`.

## Results

| Target | Result on this rig | Verdict |
| --- | --- | --- |
| 500 step completions/s, two nodes | 420/s saturated with 4 monthly partitions (JVM 1.07 cores, PostgreSQL 1.06 cores); 369/s with 60 (232/s before the pruning fixes) | Not met here; see below |
| External task complete p99 100 ms | 54 ms at 150 steps/s (4 partitions); about 200 ms at saturation; 440 ms at 160 steps/s with 60 partitions | Met only lightly loaded, with few partitions |
| `fetchAndLock` wake-up p99 250 ms | 27 ms idle, 23 ms at 40 runs/s, 74 ms at 80 runs/s, from the return of the start command; 156, 77 and 246 ms from the start of the command | Met |
| Task list at 1M open tasks p95 200 ms | Worst of 22 requests 158 ms (candidate user, candidate groups); see STORAGE.md | Met (in its own container, `fsync = off`) |
| Dead node's work within one lock duration | Lock 10 s: all 14 to 43 jobs held by the killed node finished 10.3 s after the kill, 0.4 s after the last lock ran out; no lost or repeated work | Met |
| No effect of history size | 1 million closed runs, 30.8 million rows, 9 GB, 60 months: 226 to 234 steps/s against 222 to 224 without history (same 60 partitions); latencies equal | Met at this scale (see below) |
| History query without a month p95 200 ms | After the new index: 7 ms newest 50, 6 ms one definition, 8 ms one month, 5 ms by business key, 34 ms tasks of a user; count of a definition's instances 72 ms | Met at 1M runs |
| Commit to signed seal under 2 minutes | With the default 60 s interval: p50 30 s, p99 59.8 s, max 60.7 s over 1.84 million events | Met |

### Throughput and the limit of this rig

At full speed with 4 partitions, one step costs 2.5 ms of JVM CPU and 2.5 ms of PostgreSQL CPU. At 500 steps/s that is 1.3 JVM cores and 1.3 PostgreSQL cores plus the network, which a 2-vCPU VM shared with the port forward cannot give, so the target cannot be judged here; a 4 to 8 core database host should reach it with 4 partitions. Before the partition fixes described below, **60 monthly partitions** cost 5.5 ms of PostgreSQL CPU per step (2.2 times); now they cost 3.1 ms (1.2 times the 2.5 to 2.7 ms of 4 partitions). The cause is partitions in every statement that cannot prune: each statement locks and plans every month of the tables it touches, the per-backend fast-path lock slots (16) overflow, and backends then wait on the `LockManager` lightweight lock (the second most common wait in the samples). I did not find a setting that removes this on PostgreSQL 16; PostgreSQL 18 makes the fast-path slots scale with `max_locks_per_transaction`, which I have not tried.

**Partition pruning fixes.** Statements on the command path that named neither `open` nor `period` for a partitioned table now do, as `set-run-seq` and `set-run-state` already did (every run of a tree, imported ones included, has the root's period): `set-run-start-step`, `set-tree-removal`, the `removal_at` subselect of `insert-run`, the `process_step_id` subselect of `insert-job`, `close-run-participants` (tasks subselect), `release-step` and `set-step-type` (`open`), `find-run` (the open row first, then any), the projection's run lookup (`select-run-in` when the start event gives the period), `authz/run-info` (open first), and the external task claim, which no longer reads `job/failed` events for a job that never failed. A start command with a generated run id no longer checks that the run does not exist. Measured as below (45 s runs after 15 s warm-up, two nodes, `jit = off`):

| | 4 partitions before | 4 after | 60 before | 60 after |
| --- | --- | --- | --- | --- |
| Step completions/s, saturated | 402 | 424 | 232 | 369 |
| PostgreSQL CPU per step | 2.70 ms | 2.53 ms | 5.54 ms | 3.10 ms |
| JVM CPU per step | 2.52 ms | 2.50 ms | 2.94 ms | 2.60 ms |
| Start command p50 / p99 | n/a | 130 / 194 ms | 249 / 454 ms | 150 / 253 ms |
| `LockManager` waits (share of backend samples) | n/a | n/a | 2305 of about 17000 | 920 of about 16000 |
| Relation locks held per busy backend, mean (max) | 112 (347) | 78 (242) | 531 (2116) | 141 (1136) |

The lock row comes from separate runs with `locks=1`, which samples `pg_locks` every 50 ms and slows the system down (the 60-partition baseline then did 214 steps/s), so compare only the lock figures; it is a mean over sampled backends inside a transaction, not an exact count per transaction. The 4-partition baseline was run on a copy of the tree before the changes.

What remains at 60 partitions (3.1 against 2.5 ms of PostgreSQL CPU per step, 369 against 424 steps/s): statements that filter by `period` as a parameter still plan with more partitions (mean planning 0.6 to 2.5 ms against under 0.5 ms for `set-run-state`, `set-run-start-step`, `insert-job`), the `LockManager` wait does not vanish (920 samples), and `UPDATE wf.runs SET state` is the largest statement after the event insert. The next candidates are caching the run's period across the statements of one command by sending fewer statements (`set-run-seq`, `set-run-state` and `set-run-start-step` could be one update), and PostgreSQL 18.

The saturated external task complete p99 (about 200 ms) is queueing: every pool connection is busy, so latency is pool wait plus work. It is not the latency of an idle system.

### Failover and soak

`wf.bench.soak minutes=30 failover=restart failover-at=12`: 40 work runs/s and 10 user task runs/s with a user completing tasks, task list and history queries every 250 ms, sealer at 60 s, `docker restart` of the database at minute 12.

- 90,242 runs, 1.84 million events, 31 seals. All runs ended; no job or step completed twice; no jobs left; **hash chains and seals verify**.
- The restart caused 34 failed calls (connection errors seen by the caller), no other errors; pools refilled and the load went on within about 10 s (the sampler's step).
- Memory after a GC: 57 MB in the first minutes, 68 to 82 MB at the end (the bench's latency recorders hold about 6 MB of that; there was no step at the restart, apart from one sample at 155 MB). Connections stayed at 51 (two pools of 20, sealer, listeners, admin), pool waiters at most 8 (only at start), queue depth at most 6, oldest unsealed event at most 60.6 s. Query p50 1.6 ms, p99 13 ms.
- 30 minutes is too short to rule out a slow leak; the small rise is not explained.

### History size

`wf.bench.size scales=100000,1000000` loads closed runs with SQL over 60 months (5 steps, 22 events, 2 variables and half a task per run) and measures the engine and the queries again. **1,000,000 runs are 30.8 million rows, 9 GB, which is 31 percent of the 100 million closed rows of the target.** The effect was measured at 0, 0.1 and 1 million runs; the rest is extrapolation: index depth grows by one level at most, and partitioning keeps planning cost per month, so the effect should stay small, but it was not run. History queries that count (`count: instances of one definition`, 72 ms) grow linearly with rows and would pass 200 ms near 3 million runs.

Two things the first run (before fixes) showed:

- The engine fell from 187 to **45 steps/s** with 1 million closed runs. The cause was `UPDATE wf.variables ... WHERE scope_id IN (SELECT task_id FROM wf.tasks WHERE step_id = ?)`, run on every step end: it read every task in every closed month (115 ms each). The subquery now reads open tasks only (the task and its variables are closed earlier by `task/ended`), and migration 018 indexes `tasks (step_id)`. After the fix the rate with 1 million runs equals the rate without history.
- History lists sorted by start time took 197 ms p95, a sort of every closed run. Index `runs (started_at DESC NULLS LAST, run_id)` brought them to 7 ms.

Not fixed: a run's events by stream id without its period (`select-stream-events`, used by projection rebuild) takes 4 s at 1 million runs, because the primary key leads with `period`. The API paths pass the period.

### Queue cost against backlog

`wf.bench.queues` loads N due background jobs and N external tasks (20 topics) and times the executor's candidate query (`LIMIT 72`) and `fetchAndLock` on one topic. p50 in ms; before and after migration 018:

| Backlog | Claim before | Claim after | Fetch, one topic |
| --- | --- | --- | --- |
| 1,000 | 1.6 | 1.0 | 1.0 |
| 10,000 | 8.4 | 1.1 | 3.4 |
| 100,000 | 86 | 1.2 | 6 |
| 300,000 | 270 | 1.0 | 13 |

The claim query sorted all due jobs and scanned all open runs for suspended ones on every poll. A partial index in the claim order and a partial index on suspended runs fix both. `fetchAndLock` still sorts a topic's tasks when it does not order by priority, so it grows with the tasks of one topic. Deleting the jobs of a closed step scanned the table (25 ms at 600,000 jobs); it is now indexed (0.5 ms).

## UI queries

The run search and report requests the UI makes ([UI-IMPL.md](UI-IMPL.md) Phase 1b; target: run search and incident groups p95 1 s). `wf.bench.ui` loads 100,000 open runs (10 definitions, 5 variables each), 200,000 runs completed within the last 30 days, 5,000 open and 20,000 resolved incidents, and sends each request 100 times, one at a time, through the Ring handler (authentication and authorization included for the restricted user, who may read 3 of the 10 definitions; no HTTP server or network in front). Same VM as above, on a laptop that was busy with other work (load average 1.3 to 2.4 for the figures below, measured again in Phase 8). **The target is met: the slowest request is 107 ms p95** (run again in Phase 12: 108 ms). The last column is an earlier run of 20 rounds without migration 019.

| Request | p50 ms | p95 ms | p95 ms restricted | p95 ms before 019, all / restricted |
| --- | --- | --- | --- | --- |
| run search: variable eq, 10 matches | 1 | 2 | 3 | 3 / 4 |
| run search: variable eq, 25% match | 65 | 67 | 72 | 86 / 85 |
| run search: numeric eq, 10 matches | 1 | 2 | 3 | 2 / 4 |
| run search: variable like, prefix | 12 | 25 | 27 | 31 / 35 |
| run search: two variables | 71 | 79 | 74 | 88 / 91 |
| run search: variable, no match | 1 | 1 | 2 | 8 / 5 |
| run search: like, leading %, no match | 24 | 26 | 28 | 30 / 33 |
| run search: business key prefix | 2 | 2 | 10 | 46 / 51 |
| run search: business key leading % | 28 | 30 | 30 | 15 / 51 |
| run search: business key, no match | 41 | 41 | 44 | 47 / 50 |
| incident groups | 2 | 3 | 4 | 3 / 3 |
| incident groups, one definition | 3 | 5 | 6 | 3 / 3 |
| trends by hour, 24 h | 5 | 6 | 5 | 30 / 27 |
| trends by day, 30 d | 105 | 107 | 67 | 69 / 47 |
| definition statistics | 21 | 25 | 32 | 28 / 44 |

- Migration 019 (`019-ui-queries`): `runs (ended_at)` for closed runs, `incidents (created_at)`, and on PostgreSQL `runs (business_key text_pattern_ops)`, which serves prefix searches (42 to 1 ms p50).
- Trends over 30 days got slower with `runs_ended_at_idx` (p95 69 to about 110 ms): here the window holds the whole history, and in SQL tests on the loaded data a generic prepared plan read it all through the index (about 96 ms) instead of by parallel sequential scan (50 ms). The index is for the normal case, a window that is a small part of a long history, where a scan would grow with that history.
- Variable and leading-`%` searches have no index that fits: the cost grows with the matches (25 percent of runs: about 70 ms) or with the runs searched. Not measured beyond 100,000 open runs.
- Other differences between the two runs are within what a loaded machine produces, or are not explained (business key with a leading `%`, unrestricted: 15 to 30 ms).

## Run reports

The reports of [UI-DESIGN.md](UI-DESIGN.md) section 11 (target: p95 1.5 s). `wf.bench.reports` loads the data of the UI bench (100,000 open runs; 200,000 runs completed within the last 30 days, 10 definitions) without its incidents, and adds 5 steps per completed run and 3 per open one, 100,000 open tasks, 20,000 open jobs, about 1.2 million job and run events and 100,000 decision evaluations of one decision. Each request is sent 50 times through the Ring handler, as in the UI bench, by an administrator and by a user who may read 3 of the definitions. **The target is met for every query.**

| Report, p95 ms (all / restricted) | 24 h | 7 d | 30 d |
| --- | --- | --- | --- |
| run percentiles | 14 / 10 | 82 / 55 | 353 / 188 |
| run percentiles, one definition | 7 / 9 | 29 / 30 | 112 / 113 |
| step percentiles | 34 / 40 | 50 / 51 | 113 / 118 |
| step heat | 46 / 50 | 60 / 61 | 122 / 125 |

The backlog (no range) takes 45 ms, 31 ms restricted.

The decision and engine reports, from a later run of the same bench, which also loads 220 batches (20 running, each with 1,000 open execution jobs):

| Report, p95 ms (all / restricted) | 24 h | 7 d | 30 d |
| --- | --- | --- | --- |
| decision outcomes | 47 / 48 | 345 / 340 | 728 / 720 |
| job throughput by hour | 113 / 43 | 262 / 210 | 1030 / 817 |
| job throughput by day | 44 / 35 | 256 / 207 | 1037 / 820 |
| job throughput, one definition | 35 / 34 | 217 / 215 | 929 / 930 |

- Decision outcomes over 30 days match 100,000 evaluations, read 50,000 and report `truncated`. The restricted user has history read on the decision.
- Job throughput over 30 days is the closest to the target (1.0 s). Its cost grows with the job events in the range, not with older history; no rollup or new index is used.
- Batch progress for the Engine page is `GET /api/batches`: 10 ms p95 with 20 running batches (an administrator; the restricted user may read no batch).
- Migration 020 (`020-report-queries`) indexes closed steps by `(definition_id, ended_at)`. With 5 more months of closed steps (7.3 million step rows; `history=5`) one definition's step percentiles over 24 h took 0.5 to 1.2 s before it and 5 ms after (7 d 30 ms, 30 d 140 ms); step heat was 300 to 460 ms before. The index is 279 MB at that size. Those figures are `EXPLAIN ANALYZE` of the statements; the whole bench with `history=5` and the index gave p95 6, 36 and 130 ms for step percentiles (24 h, 7 d, 30 d) and 11, 56 and 155 ms for step heat, and met the target everywhere (slowest 920 ms, the job latency prototype restricted over 30 d). Run again in Phase 12, through the routes: step percentiles 7, 30 and 129 ms, step heat 12, 53 and 152 ms, slowest 1047 ms (job throughput by day, 30 d). The other reports use existing indexes.
- Write cost, `load throughput secs=60 partitions=4`, two runs each, before and after 020: 415 and 408 against 424 and 410 step completions/s, PostgreSQL CPU per step 2.65 and 2.69 against 2.59 and 2.65 ms. No measurable difference.

## UI screens and polling

Phase 8, same data and machine. The standalone UI handler (gateway mode, poll interval 5 s) on Jetty over loopback HTTP, calling the API in memory as one administrator, on PostgreSQL with a pool of 10. Each screen was rendered 50 times, one at a time.

| Screen | KiB | p50 ms | p95 ms | max ms |
| --- | --- | --- | --- | --- |
| Home | 24 | 60 | 72 | 73 |
| Runs | 38 | 26 | 32 | 33 |
| Runs, variable filter | 4 | 5 | 8 | 8 |
| Runs, business key | 12 | 76 | 87 | 88 |
| Definitions | 9 | 5 | 6 | 8 |
| Definition | 5 | 8 | 11 | 11 |
| Run | 6 | 15 | 23 | 25 |
| Incidents, grouped | 55 | 120 | 130 | 132 |
| Incidents, all | 41 | 120 | 123 | 125 |
| Jobs | 4 | 5 | 6 | 6 |
| Batches | 4 | 4 | 5 | 6 |

Then 50 simulated screens polled as their pages ask, spread over the seven of these that poll (Home every 30 s, the others every 5 s). Nothing changed during the run, so every poll answered 204, which costs the same API calls and rendering as a change.

| Load | Polls/s | p50 ms | p95 ms | p99 ms | max ms | CPU |
| --- | --- | --- | --- | --- | --- | --- |
| 50 screens at their intervals, 120 s | 8.7 | 25 | 192 | 244 | 262 | 16.5 s (about 0.14 cores) |
| 50 screens without pause, 30 s | 113 | 318 | 1113 | 2139 | 2866 | 18.6 s |

- The expected load of 50 open screens is small: all 1039 polls succeeded and the slowest screen (all incidents) was 245 ms p95.
- Without pause is 13 times that rate, to show headroom: still no errors, but latency rises above 1 s at p95.
- CPU is the whole JVM, load generator included, and not the database.
- Not measured: the browser's own rendering, a network, OIDC or token verification, a standalone UI calling a remote server, many users with restricted rules, data changing during the polls.

## Report pages

[UI-IMPL.md](UI-IMPL.md) Phase 12 (target: every report page within 2 s at p95). `wf.bench.pages` loads the data of `wf.bench.reports`, serves the standalone UI (gateway mode) on Jetty over loopback HTTP with the API called in memory, on PostgreSQL with a pool of 10, and requests each page 50 times, one at a time. A page without figures fails the run. Same machine, load average 2 to 3.4. **The target is met: the slowest page is 1.46 s p95** (Engine, 30 days, while polled).

| Page, p95 ms | alone | restricted user | while 50 screens poll |
| --- | --- | --- | --- |
| Durations, 24 h / 7 d / 30 d | 32 / 108 / 375 | 18 / 58 / 199 | 63 / 96 / 435 |
| Durations, one definition, 7 d / 30 d | 84 / 268 | 80 / 259 | 85 / 297 |
| Backlog | 125 | 44 | 130 |
| Backlog, one definition | 41 | 27 | 42 |
| Flow heatmap, 24 h / 7 d / 30 d | 34 / 73 / 148 | 35 / 69 / 143 | 52 / 77 / 152 |
| Decisions, 24 h / 7 d / 30 d | 58 / 360 / 756 | 63 / 360 / 749 | 65 / 524 / 873 |
| Engine, 24 h / 7 d / 30 d | 149 / 307 / 1104 | 63 / 237 / 861 | 115 / 439 / 1460 |
| Engine, one definition, 30 d | 1042 | 981 | 1166 |

- The polling screens are Backlog and Engine (24 h, 7 d, 30 d ranges), each every 30 s. 439 polls in 270 s: p50 101 ms, p95 617 ms, max 900 ms, no failures. The data did not change, so every poll answered 204, which costs the same API calls and rendering as a change.
- Not measured: the browser's rendering, a network, token verification, a UI calling a remote server, data changing during the run.

## Changes made

- Migration 018 (`018-tuning`, both dialects): indexes `jobs_claim_order_idx`, `runs_suspended_idx` (PostgreSQL only), `jobs_step_id_idx`, `tasks_step_id_idx`, `runs_started_at_idx`.
- `projection.sql`: the step-end variable and participant statements read open tasks only; `set-run-seq` and `set-run-state` carry the period; a new `select-open-run` is tried before `select-run`.
- Not a change in behavior: every statement above returns the same rows; the full unit and integration suites pass on both dialects.

## Gaps

- Not run: 100 million closed rows, a sized database host, HTTP and authorization in the path, three or more nodes, a soak longer than 30 minutes, a failover with a replica promoted (only a restart of the same server).
- The two nodes share one JVM and one CPU budget with the database VM; a real second node would add latency but remove JVM contention.
- Run reports were seeded with 10 definitions (the design expects hundreds) and one decision. Step incident counts read all incidents of the definition, whatever the range.
- Numbers on a noisy laptop vary by 5 to 10 percent between runs.
