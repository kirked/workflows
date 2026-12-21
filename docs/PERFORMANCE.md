# Performance

Measurements against the targets of [IMPL.md](IMPL.md) section 6 (Phase 12), on PostgreSQL 16 with `jit = off`. The earlier schema-only and task list results are in [STORAGE.md](STORAGE.md) section 8.

## Rig and method

- **Hardware.** An Apple M1 Pro laptop (8 cores, 32 GB) running other work. PostgreSQL ran in a colima VM of **2 vCPUs, 4 GiB RAM** and 40 GB disk (container `postgres:16`, `shared_buffers` 1 GB, fsync on). The engine ran on the host and reached PostgreSQL through colima's port forward: 0.5 ms round trip for `SELECT 1`, 1.3 ms with 40 threads busy. During load the VM's two vCPUs were saturated, so most numbers are limited by the rig, not by the engine. A target can be judged only where the text says so.
- **Two engine nodes** are two service instances in one JVM, each with its own connection pool (20), job executor, external task service and `LISTEN` connection, against one database. Load goes through the service functions (`wf.service.command`, `wf.service.external`), not HTTP and not authorization. The sealer runs in the same JVM.
- **The load** is a run of five steps: start, an external task, a background (async) step, a gateway, the end. Six starter and six worker threads per node, started runs limited to 300 queued tasks. A **step completion** is a `step/completed` event, about 4.8 per run; there are about 22 events per run.
- **Programs** (`dev/wf/bench/`, not part of any test run; need Docker or `url=` of a PostgreSQL 16): `load` (`throughput`, `wake`, `recovery`), `queues` (claim and fetch cost against backlog), `soak` (soak and failover), `size` (history size), `tasks` (task list, existing). Example: `clojure -M:dev:local:test -m wf.bench.load throughput secs=60 [partitions=60]`.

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

## Changes made

- Migration 018 (`018-tuning`, both dialects): indexes `jobs_claim_order_idx`, `runs_suspended_idx` (PostgreSQL only), `jobs_step_id_idx`, `tasks_step_id_idx`, `runs_started_at_idx`.
- `projection.sql`: the step-end variable and participant statements read open tasks only; `set-run-seq` and `set-run-state` carry the period; a new `select-open-run` is tried before `select-run`.
- Not a change in behavior: every statement above returns the same rows; the full unit and integration suites pass on both dialects.

## Gaps

- Not run: 100 million closed rows, a sized database host, HTTP and authorization in the path, three or more nodes, a soak longer than 30 minutes, a failover with a replica promoted (only a restart of the same server).
- The two nodes share one JVM and one CPU budget with the database VM; a real second node would add latency but remove JVM contention.
- Numbers on a noisy laptop vary by 5 to 10 percent between runs.
