# Workflow Engine: Storage

The data dictionary: every table and column, how long rows live, and which operations use them. The reasons behind the model are in [DESIGN.md](DESIGN.md) section 6; references such as "D6.5" point there.

## 1. The model in brief

There are 21 tables, all in the schema `wf`.

| Group | Table | One row is |
| --- | --- | --- |
| Log | `wf.events` | Something that happened. The source of truth |
| | `wf.files` | The bytes of a file |
| | `wf.seals` | A signed summary of the events since the previous seal |
| Models | `wf.deployments` | A set of files deployed together |
| | `wf.definitions` | One version of a process, decision or decision requirements model |
| | `wf.job_definitions` | One kind of job at one step of a process |
| Work | `wf.runs` | One run of a process |
| | `wf.steps` | One step of a run |
| | `wf.variables` | A variable |
| | `wf.tasks` | A human task |
| | `wf.participants` | A user or group linked to a task or definition |
| | `wf.incidents` | A problem that needs attention |
| | `wf.notes` | A comment or an attachment |
| | `wf.decisions` | One evaluation of a decision |
| Waiting | `wf.jobs` | Work to be done: an async step, timer, external task, batch step or removal |
| | `wf.subscriptions` | A message, signal or condition being waited for |
| Operations | `wf.batches` | A bulk operation |
| | `wf.filters` | A saved query |
| Access | `wf.identities` | A local user or group |
| | `wf.memberships` | A user's place in a group |
| | `wf.access_rules` | One authorization rule |
| Import | `wf.import_items` | Progress of one thing being imported from Camunda |

What keeps the list short:

- **No separate runtime and history tables.** A task is one row from creation to the end of its retention. `open` says whether it is still running.
- **No log tables.** Camunda's job log, external task log, user operation log, identity link log and variable details are queries on `wf.events`.
- **No execution table.** See below.
- **Job definitions** follow from the model and are recorded at deployment; `wf.job_definitions` also holds an operator's overrides.

### Process, run, step

| Here | Camunda's term | Meaning | Stored in |
| --- | --- | --- | --- |
| Process | Process definition | The model; the same for every run | `wf.definitions`, with decisions |
| Run | Process instance | One execution of a process | `wf.runs` |
| Process step | Activity | A step as drawn in the model: a task, event, gateway or subprocess | The model itself; referred to by `process_step_id` |
| Step | Activity instance | One visit of a run to a process step. A loop that passes a task three times gives three | `wf.steps`. It shows where a run is now, and its history |
| - | Execution | Camunda's internal pointer to a position in the model, which moves from step to step and splits at parallel gateways | Not needed: neither a table nor a column |

For example, 500 invoices being approved are 1 row in `wf.definitions`, 500 in `wf.runs`, and one in `wf.steps` for each step each invoice has reached.

The engine does need to know where an open run is. That is one value, `wf.runs.state`, always loaded and saved as a whole, whose positions are identified by step (D5.1). Where Camunda's API requires an `executionId`, clients get the step's id, or the run's own id for what belongs to the run as a whole.

## 2. Conventions

- **Derived tables.** Everything except `events`, `files`, `seals` and `import_items` is derived from events, in the same transaction, and can be rebuilt. Password hashes, lockout counters and job locks are the exceptions: they are never logged, and `rebuild` leaves them in place.
- **Names.** Tables are plural. A table's own id is `<singular>_id`, such as `step_id` in `wf.steps`, and a reference to it elsewhere has the same name, unless its role needs another (`root_id`, `parent_id`, `cause_id`). `wf.memberships` and `wf.import_items` have no id of their own, only a two-column key. SQL always writes the schema (`wf.tasks`) and never relies on `search_path`.
- **Ids** that the engine generates are `uuid` (UUIDv7). Names that people choose, such as user and group ids, are `text` (D6.8).
- **Times** are `timestamptz`.
- **JSON** columns are written and read through Malli schemas. No query looks inside one.
- **Foreign keys** are declared only from `runs` to `definitions`. Others would have to point at partitioned tables or at rows with a shorter life.

These columns mean the same wherever they appear:

| Column | Meaning |
| --- | --- |
| `open` | True while the thing is running or current. Set to false once, when it ends |
| `period` | First day of the month in which the root run started. Standalone tasks, standalone decisions and batches use the month they started. Things that never end use `1970-01-01`, the base period |
| `run_id` | Run (Camunda's process instance); null for standalone tasks and decisions |
| `root_id` | Top run of the call activity tree; the run itself if it was not called |
| `definition_id` | Process or decision definition |
| `step_id` | Row in `wf.steps`, or the one that will be added once a waiting async step starts; Camunda's activity *instance* id, and the `executionId` in its API. Null for something that belongs to the run as a whole |
| `process_step_id` | The process step: the id of the BPMN element in the model, which Camunda calls `activityId` |
| `tenant_id` | Always null for now (D9.4) |

### Partitions

Two things are separated physically, without separate tables: running work from finished work, and one month from another.

| Tables | Partitioned |
| --- | --- |
| `runs`, `steps`, `variables`, `tasks`, `participants`, `incidents` | By `open`; finished rows then by month of `period` |
| `events`, `files`, `notes`, `decisions` | By month of `period` |
| All others | No |

```sql
CREATE TABLE wf.tasks (...) PARTITION BY LIST (open);
CREATE TABLE wf_part.tasks_open   PARTITION OF wf.tasks FOR VALUES IN (true);
CREATE TABLE wf_part.tasks_closed PARTITION OF wf.tasks FOR VALUES IN (false)
  PARTITION BY RANGE (period);
CREATE TABLE wf_part.tasks_2027_01 PARTITION OF wf_part.tasks_closed
  FOR VALUES FROM ('2027-01-01') TO ('2027-02-01');
```

- Partitions live in their own schema, `wf_part`, so that listing `wf` shows only the 21 tables. Nothing but the partition and archive functions refers to them.
- Runtime queries say `WHERE open`, which limits them to one partition whose size depends on work in progress, never on history. History queries leave it out and see both.
- Closing a row is `UPDATE ... SET open = false`. PostgreSQL moves it to the month's partition.
- Every unique constraint must contain the partition columns, so primary keys are the table's id with `open` and `period`, or with `period` alone. Ids are unique anyway, being UUIDs.
- A command waiting for the lock on a root run that closes meanwhile gets SQL state `40001`. The command service retries once and then finds the run ended.

## 3. Tables

"Null" marks columns that may be null.

### 3.1 Log

#### `wf.events`

Everything that ever happened, in order: the permanent record from which the other tables can be rebuilt.

Insert only. Rows are ordered and hash-chained within a stream (D6.3, D6.5).

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `period` | date | | Partition month of the stream; not hashed |
| `event_id` | bigint | | Global sequence; tells the sealer what is new; not hashed |
| `stream_kind` | text | | `run`, `run-history`, `task`, `decision`, `deployment`, `definition`, `batch`, `identity`, `access-rule`, `filter`, `tombstone`, `archive` |
| `stream_id` | uuid | | What the stream is about |
| `seq` | integer | | Position in the stream, from 1 without gaps |
| `root_id` | uuid | yes | Root run |
| `subject_id` | uuid | yes | The task, job, variable, step or incident concerned; serves the log queries |
| `tenant_id` | text | yes | |
| `type` | text | | Event type, such as `task/completed` |
| `version` | smallint | | Version of the shape of `data` |
| `at` | timestamptz | | When it happened |
| `recorded_at` | timestamptz | | When it was inserted; later than `at` for imported history |
| `actor` | text | yes | User who caused it; null for the engine itself |
| `op_id` | uuid | | Shared by all events of one command; Camunda's user operation id |
| `data` | json | yes | Contents. `json`, not `jsonb`, to keep the exact hashed text. Null only after erasure |
| `data_salt` | bytea | yes | Random salt for `data_hash`; null only after erasure |
| `data_hash` | bytea | | SHA-256 of salt and data |
| `prev_hash` | bytea | yes | `hash` of the previous event in the stream; null for the first |
| `hash` | bytea | | SHA-256 of `prev_hash`, the header columns and `data_hash` |

Primary key `(period, stream_id, seq)`. Indexes: `(type, at)`; `(subject_id)`; `(actor, at)` and `(op_id)` where `actor` is set; BRIN on `event_id`.

#### `wf.files`

The bytes of deployed models and file variables.

Insert only. Besides deployed files, it holds file variables, attachment contents and long text. A file variable's row is written by the command that sets it, with the run as owner and the run's `period`; the `variable/set` event holds its `file_id`, `size` and `sha256`. Bytes variables are not stored here: they are base64 in the event and in `variables.text_value`. The importer (D11.4, D11.5) writes imported file variables the same way; the owner is the run, or the `run-history` stream for imported history, and the id is derived from the owner and the Camunda byte array.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `period` | date | | Period of the owner; the base period for deployed files |
| `file_id` | uuid | | |
| `owner_id` | uuid | | Deployment, run, standalone task or batch it belongs to |
| `name` | text | yes | File or resource name |
| `media_type` | text | yes | |
| `size` | bigint | | Bytes |
| `sha256` | bytea | | Digest, also recorded in the event that refers to the file |
| `content` | bytea | | |
| `created_at` | timestamptz | | |

Primary key `(period, file_id)`. Index: `(owner_id)`.

#### `wf.seals`

Signed checkpoints that prove no event was changed, added or removed afterwards.

Insert only. One row a minute when there are new events (D6.5).

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `seal_id` | bigint | | 1, 2, 3 and so on |
| `last_event_id` | bigint | | Highest `events.event_id` covered; the next seal continues from here |
| `heads` | bytea | | For each stream with new events: stream id, last `seq` and its hash; 52 bytes each |
| `root` | bytea | | Merkle root of `heads` |
| `prev_hash` | bytea | yes | `hash` of the previous seal; null for the first |
| `hash` | bytea | | SHA-256 of the fields above |
| `key_id` | text | | Signing key used |
| `signature` | bytea | | Ed25519 signature of `hash` |
| `created_at` | timestamptz | | |

Primary key `(seal_id)`.

Implementation (`wf.audit.seal`): each head is 52 bytes (stream id 16, seq 4, hash 32), sorted by stream id; `root` is the Merkle root of the heads. `hash` is SHA-256 of `"wf-seal-1"`, `seal_id` and `last_event_id` (8 bytes each, big-endian), `root` and `prev_hash` (32 zero bytes for the first seal). `signature` is Ed25519 over `hash`; `key_id` and `created_at` are not hashed. The sealer takes the write side of `commit-lock` on H2 and waits for older open transactions on PostgreSQL, so a seal never skips a late commit. An external anchor (`:audit/seals :anchor`, file sink) receives each seal as a JSON line chained by `prev-line`. `verify` (CLI, `/api/status/seals?verify=true`, scheduled) checks seals, chains, per-seal heads and the anchor. Events after the last seal are counted, not flagged.

### 3.2 Models

#### `wf.deployments`

Which files were deployed together, when and by which client.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `deployment_id` | uuid | | |
| `tenant_id` | text | yes | |
| `name` | text | yes | |
| `source` | text | yes | Given by the client; used in duplicate filtering |
| `created_at` | timestamptz | | |

Primary key `(deployment_id)`. Its resources are the files with this `owner_id`.

#### `wf.definitions`

The models: one row per version of each BPMN process, DMN decision or decision requirements graph.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `definition_id` | uuid | | |
| `kind` | text | | `process`, `decision`, `requirements` (a decision requirements graph) |
| `tenant_id` | text | yes | |
| `model_key` | text | | The model's own id, Camunda's `key`. Named so because `KEY` is reserved in H2 |
| `version` | integer | | 1, 2, 3 and so on per key |
| `version_tag` | text | yes | |
| `name` | text | yes | |
| `category` | text | yes | |
| `deployment_id` | uuid | | |
| `file_id` | uuid | | The XML |
| `diagram_id` | uuid | yes | Diagram image, if one was deployed |
| `parent_id` | uuid | yes | Requirements graph a decision belongs to |
| `suspended` | boolean | | |
| `startable` | boolean | | False if the model says so, or if an imported model fails validation |
| `hidden` | boolean | | Deleted through the API, but still needed to read old runs |
| `time_to_live` | text | yes | `historyTimeToLive`, as days or an ISO 8601 duration |

Primary key `(definition_id)`. Unique: `(kind, tenant_id, model_key, version)`, with nulls not distinct.

#### `wf.job_definitions`

One row per asynchronous continuation and timer event of a deployed process, and three per batch (seed, execution, monitor). The id is derived from definition, step and kind (for a batch, from the batch and role), so events need not store a mapping.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `job_definition_id` | uuid | | |
| `definition_id` | uuid | yes | Null for a batch job definition |
| `process_step_id` | text | yes | Null for a batch job definition |
| `batch_id` | uuid | yes | Batch that a batch job definition belongs to |
| `type` | text | | `async-continuation`, `timer-start-event`, `timer-intermediate-transition`, `timer-transition`, or a batch's `batch-seed-job`, `batch-monitor-job` or its batch type |
| `configuration` | text | yes | `async-before`, `async-after`, or the timer text such as `DURATION: P1D`; a batch's id |
| `suspended` | boolean | | Jobs created from now on start suspended |
| `priority` | bigint | yes | Overrides the model's job priority |

Primary key `(job_definition_id)`. Indexes: `(definition_id)`, `(batch_id)`.

### 3.3 Work

#### `wf.runs`

One execution of a process, such as the handling of one invoice, from start to end.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `run_id` | uuid | | |
| `open` | boolean | | |
| `period` | date | | |
| `root_id` | uuid | | |
| `parent_id` | uuid | yes | Calling run |
| `tenant_id` | text | yes | |
| `definition_id` | uuid | | References `wf.definitions` |
| `business_key` | text | yes | |
| `status` | text | | `active`, `suspended`, `completed`, `terminated-internally`, `terminated-externally` |
| `held` | boolean | | Imported and not yet activated; refuses commands (D11.3) |
| `started_at` | timestamptz | | |
| `ended_at` | timestamptz | yes | |
| `started_by` | text | yes | |
| `start_process_step_id` | text | yes | Start event used |
| `end_reason` | text | yes | Camunda's `deleteReason` |
| `restarted_from` | uuid | yes | Finished run that this one restarts |
| `removal_at` | timestamptz | yes | When history may be removed; set when the root ends (D6.7) |
| `seq` | integer | | Last event of the run's stream |
| `state` | jsonb | yes | Scopes, tokens, joins and compensation records (D5.1). Null once ended |

Primary key `(run_id, open, period)`. Indexes: `(root_id)`; `(definition_id, started_at)`; `(business_key)`; `(removal_at)`; `(ended_at)`, in the closed partitions on PostgreSQL (migration 019, trend reports); on PostgreSQL also `(business_key text_pattern_ops)` for prefix searches.

The open row of the root run is the lock that serializes all work on a tree (D5.3).

#### `wf.steps`

The steps of each run: one row each time it enters a task, event, gateway or subprocess.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `step_id` | uuid | | Camunda's activity instance id |
| `open` | boolean | | |
| `period` | date | | |
| `run_id` | uuid | | |
| `root_id` | uuid | | |
| `definition_id` | uuid | | |
| `parent_id` | uuid | yes | Enclosing step, such as a subprocess; null directly under the run |
| `process_step_id` | text | | |
| `step_name` | text | yes | |
| `step_type` | text | | Camunda's activity type, such as `userTask` |
| `task_id` | uuid | yes | Human task created by it |
| `called_run_id` | uuid | yes | Run started by a call activity |
| `status` | text | | `active`, `completed`, `cancelled` |
| `completes_scope` | boolean | | Its end completed the enclosing scope |
| `started_at` | timestamptz | | |
| `ended_at` | timestamptz | yes | |
| `seq` | integer | | `seq` of the event that started it; orders steps within a run |

Primary key `(step_id, open, period)`. Indexes: `(run_id)`; `(definition_id, process_step_id)`; `(definition_id, ended_at)`, in the closed partitions on PostgreSQL (migration 020, step reports: their time window bounds the read, whatever the age of the history).

#### `wf.variables`

The data a run or task carries: each variable's current value, or its last one.

Earlier values are in `wf.events`.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `variable_id` | uuid | | |
| `open` | boolean | | |
| `period` | date | | |
| `run_id` | uuid | yes | |
| `root_id` | uuid | yes | |
| `scope_id` | uuid | | Run, step or task that holds it |
| `step_id` | uuid | yes | Step in which it was created |
| `task_id` | uuid | yes | Set for variables local to a task |
| `name` | text | | |
| `type` | text | | `null`, `boolean`, `short`, `integer`, `long`, `double`, `string`, `date`, `bytes`, `file`, `json`, `xml`, `object` |
| `text_value` | text | yes | Text, or the serialized form of json, xml and object values |
| `num_value` | numeric | yes | Numbers; dates as milliseconds; booleans as 0 or 1 |
| `file_id` | uuid | yes | Contents of file variables |
| `meta` | jsonb | yes | Format, class, file name, media type, encoding, size, digest |
| `status` | text | | `created`, or `deleted` if removed before its run ended |
| `hidden` | boolean | | Its history was deleted while its run is still open |
| `created_at` | timestamptz | | |

Primary key `(variable_id, open, period)`. Unique while open: `(scope_id, name)`. Indexes: `(run_id)`; `(task_id)`; `(name, first 100 characters of text_value)`; `(name, num_value)`.

#### `wf.tasks`

The to-do list for people: work that a person must claim and complete.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `task_id` | uuid | | |
| `open` | boolean | | |
| `period` | date | | |
| `client_id` | text | yes | Original id, if a client chose one that is not a UUID or number (D6.8) |
| `run_id` | uuid | yes | Null for a standalone task |
| `root_id` | uuid | yes | |
| `definition_id` | uuid | yes | |
| `step_id` | uuid | yes | |
| `parent_id` | uuid | yes | Parent task of a subtask |
| `process_step_id` | text | yes | Camunda's `taskDefinitionKey` |
| `name` | text | yes | |
| `description` | text | yes | |
| `assignee` | text | yes | |
| `owner` | text | yes | |
| `delegation` | text | yes | `pending`, `resolved` |
| `priority` | integer | | Default 50 |
| `due_at` | timestamptz | yes | |
| `follow_up_at` | timestamptz | yes | |
| `form_key` | text | yes | Returned to clients, not interpreted |
| `status` | text | | `active`, `completed`, `deleted` |
| `created_at` | timestamptz | | |
| `updated_at` | timestamptz | yes | |
| `ended_at` | timestamptz | yes | |
| `end_reason` | text | yes | |

Primary key `(task_id, open, period)`. Indexes: `(run_id)`; `(assignee)`; `(definition_id, process_step_id)`; `(created_at)`;  on PostgreSQL, in the open partition only, `(created_at DESC, task_id)`, `(assignee, created_at DESC, task_id)`, the same without `assignee` where `assignee IS NULL`, and `(owner)` where not null (migration 015; they match the default list order of the query builder, so that a list of the newest 50 stops after 50 rows); on H2, `(assignee, created_at, task_id)`.

A task is suspended when its run is; that is read from `wf.runs`.

#### `wf.participants`

Which users and groups may work on a task, or may start a process.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `participant_id` | uuid | | |
| `open` | boolean | | |
| `period` | date | | The task's, or the base period for a definition |
| `task_id` | uuid | yes | Exactly one of this and `definition_id` is set |
| `definition_id` | uuid | yes | For users and groups who may start a process |
| `role` | text | | `candidate` or a type chosen by the client |
| `user_id` | text | yes | Exactly one of this and `group_id` is set |
| `group_id` | text | yes | |
| `added_at` | timestamptz | | |
| `added_by` | text | yes | |
| `removed_at` | timestamptz | yes | |
| `removed_by` | text | yes | |

Primary key `(participant_id, open, period)`. Indexes: `(task_id)`; `(user_id)`; `(group_id)`; on PostgreSQL, in the open partition, `(group_id, task_id)` and `(user_id, task_id)` (migration 015), which candidate and involved-user queries probe by task.

The current assignee and owner are columns of `wf.tasks`. Former ones are added here as closed rows with the role `assignee` or `owner`, which history filters on involved users need.

#### `wf.incidents`

Problems that stopped a run and need someone to act, such as a job with no retries left.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `incident_id` | uuid | | |
| `open` | boolean | | |
| `period` | date | | |
| `run_id` | uuid | yes | Null when a timer start event fails |
| `root_id` | uuid | yes | |
| `definition_id` | uuid | yes | |
| `step_id` | uuid | yes | |
| `process_step_id` | text | yes | Where the run waits |
| `failed_process_step_id` | text | yes | What failed, if different |
| `job_id` | uuid | yes | Job without retries left |
| `cause_incident_id` | uuid | yes | Incident of the called run this one reports; else its own id |
| `root_incident_id` | uuid | yes | Incident where the chain started; else its own id |
| `type` | text | | `failedJob`, `failedExternalTask`, or a client's own type |
| `configuration` | text | yes | Given by the client for its own types |
| `message` | text | yes | |
| `annotation` | text | yes | |
| `cause_id` | uuid | yes | Incident in a called run that led to this one |
| `root_cause_id` | uuid | yes | First incident of that chain |
| `status` | text | | `open`, `resolved`, `deleted` |
| `created_at` | timestamptz | | |
| `ended_at` | timestamptz | yes | |

Primary key `(incident_id, open, period)`. Indexes: `(run_id)`; `(definition_id)`; `(created_at)` (migration 019).

#### `wf.notes`

Comments and attachments that people add to a task or run.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `period` | date | | |
| `note_id` | uuid | | |
| `kind` | text | | `comment`, `attachment` |
| `run_id` | uuid | yes | |
| `root_id` | uuid | yes | |
| `task_id` | uuid | yes | |
| `author` | text | yes | |
| `name` | text | yes | Attachment name |
| `type` | text | yes | Attachment type given by the client |
| `text` | text | yes | Comment, or attachment description |
| `url` | text | yes | Attachment stored elsewhere |
| `file_id` | uuid | yes | Attachment stored here |
| `created_at` | timestamptz | | |

Primary key `(period, note_id)`. Indexes: `(run_id)`; `(task_id)`.

The events `note/added`, `note/changed` and `note/removed` are on the stream of the task (the run's, for a process task), and rebuild restores the rows from them. `run_id` is the process instance the client named, not checked. Any change marks the task updated. An attachment's bytes go to `wf.files` like a file variable's (same size limit) and stay there after a removal. `removal_at` of a note is its root run's.

#### `wf.decisions`

Each time a DMN decision was evaluated, and where to find its inputs and outputs.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `period` | date | | |
| `decision_id` | uuid | | |
| `parent_id` | uuid | yes | Evaluation that required this one |
| `run_id` | uuid | yes | Null for a standalone evaluation |
| `root_id` | uuid | yes | |
| `definition_id` | uuid | | Decision definition |
| `step_id` | uuid | yes | Business rule task |
| `process_step_id` | text | yes | |
| `stream_id` | uuid | | With `period` and `seq`, the event that holds the inputs and outputs |
| `seq` | integer | | |
| `user_id` | text | yes | Set for a standalone evaluation |
| `evaluated_at` | timestamptz | | |
| `removal_at` | timestamptz | yes | Standalone evaluations only; others follow their run |

Primary key `(period, decision_id)`. Indexes: `(run_id)`; `(definition_id, evaluated_at)`.

### 3.4 Waiting

#### `wf.jobs`

The to-do list for machines: timers, background steps and external tasks that have not finished.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `job_id` | uuid | | |
| `kind` | text | | `async`, `timer`, `external`, `batch`, `removal` |
| `definition_id` | uuid | yes | |
| `run_id` | uuid | yes | Null for start timers, batch steps and removals |
| `root_id` | uuid | yes | |
| `step_id` | uuid | yes | |
| `process_step_id` | text | yes | |
| `job_definition_id` | uuid | yes | Null for external tasks, batch steps and removals |
| `failed_process_step_id` | text | yes | Where the last attempt failed |
| `batch_id` | uuid | yes | |
| `topic` | text | yes | External tasks only |
| `priority` | bigint | | Default 0 |
| `retries` | integer | yes | Null for an external task that has never failed |
| `due_at` | timestamptz | yes | Not before this time; null means now |
| `exclusive` | boolean | | Never runs beside another exclusive job of the same tree |
| `suspended` | boolean | | |
| `held` | boolean | | As for `wf.runs` |
| `lock_owner` | text | yes | Node, or external worker id |
| `lock_until` | timestamptz | yes | Claimable again after this |
| `error_message` | text | yes | Last failure; the stack trace is in its `job/failed` event |
| `created_at` | timestamptz | | |
| `payload` | jsonb | yes | What is needed to run it, such as a batch's slice of ids or the mode and scope of a removal |

Primary key `(job_id)`. Indexes: `(kind, due_at, priority desc)` for runnable jobs with retries left; `(topic, priority desc, created_at)` for runnable external tasks; `(root_id)` for locked jobs; `(batch_id)`; `(run_id)`; `(definition_id, process_step_id)`.

#### `wf.subscriptions`

Messages, signals and conditions that a run is waiting for, or that would start one, and the compensation handlers it has subscribed. A `compensation` row has no `name` or `step_id`, and `process_step_id` is the handler, the completed subprocess or its compensation event subprocess; the API calls the type `compensate`.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `subscription_id` | uuid | | |
| `kind` | text | | `message`, `signal`, `condition`, `compensation` |
| `name` | text | yes | Message or signal name |
| `definition_id` | uuid | | |
| `run_id` | uuid | yes | Null for a start event |
| `root_id` | uuid | yes | |
| `step_id` | uuid | yes | |
| `process_step_id` | text | | |
| `created_at` | timestamptz | | |

Primary key `(subscription_id)`. Indexes: `(kind, name)`; `(run_id)`; `(definition_id)`.

### 3.5 Operations

#### `wf.batches`

Bulk operations, such as cancelling a thousand runs, and their progress.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `batch_id` | uuid | | |
| `period` | date | | Locates its events |
| `type` | text | | Camunda's batch type, such as `instance-migration` |
| `suspended` | boolean | | |
| `total_jobs` | integer | | |
| `created_jobs` | integer | | |
| `jobs_per_seed` | integer | | |
| `items_per_job` | integer | | |
| `config` | jsonb | | What to do; the ids to do it to are in its `:batch/created` event |
| `started_by` | text | yes | |
| `started_at` | timestamptz | | |
| `execution_started_at` | timestamptz | yes | First job executed |
| `ended_at` | timestamptz | yes | Null while it runs |
| `removal_at` | timestamptz | yes | |

Primary key `(batch_id)`. Remaining and failed jobs are counted in `wf.jobs`; completed is the difference.

#### `wf.filters`

Saved task searches, shown as task lists in client applications.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `filter_id` | uuid | | |
| `resource_type` | text | | `Task` |
| `name` | text | | |
| `owner` | text | yes | |
| `query` | jsonb | | Conditions, in Camunda's form |
| `properties` | jsonb | yes | Free for clients |

Primary key `(filter_id)`.

The events `filter/created`, `filter/updated` and `filter/deleted` are on the stream of the filter (kind `filter`), and rebuild restores the rows from them; the owner's full access rule is not an event of the filter. `query` is Camunda's normalized form (empty `taskVariables`, `processVariables`, `caseInstanceVariables` and `orQueries` are kept). Deleting a filter also deletes the access rules about it. Camunda expressions (`${currentUser()}`, `${now()}` and the like) are stored as text and evaluated for the caller on each use. `query` and `properties` are in the events as JSON text.

### 3.6 Access

#### `wf.identities`

Local users and groups, for installations that do not take them from an identity provider.

See D9.1 and D9.2. Users known only through tokens have no row.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `kind` | text | | `user`, `group` |
| `identity_id` | text | | Chosen by people |
| `stream_id` | uuid | | Names its event stream |
| `name` | text | yes | Group name |
| `type` | text | yes | Group type |
| `first_name` | text | yes | |
| `last_name` | text | yes | |
| `email` | text | yes | |
| `password_hash` | text | yes | Users only; never in events |
| `failed_logins` | integer | | |
| `locked_until` | timestamptz | yes | |
| `revision` | integer | | Rises with each change; invalidates cached logins |

Primary key `(kind, identity_id)`.

#### `wf.memberships`

Which local users belong to which local groups.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `user_id` | text | | |
| `group_id` | text | | |

Primary key `(user_id, group_id)`. Index: `(group_id)`.

#### `wf.access_rules`

Who may do what: one permission granted to, or revoked from, a user, a group or everyone.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `access_rule_id` | uuid | | |
| `effect` | text | | `global`, `grant`, `revoke` |
| `user_id` | text | yes | `*` for global rules |
| `group_id` | text | yes | |
| `resource_type` | text | | Such as `process-definition` |
| `resource_id` | text | | An id, a key or `*` |
| `resource_uuid` | uuid | yes | `resource_id` as a UUID, where it is one; used in joins |
| `permissions` | text[] | | |

Primary key `(access_rule_id)`. Indexes: `(resource_type, resource_id)`; `(resource_uuid)`.

### 3.7 Import

#### `wf.import_items`

What has been imported from Camunda so far, so that an import can be resumed.

Can be dropped once the import is signed off.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `kind` | text | | `import`, `definition`, `run`, `user`, `group`, `membership`, `authorization`, `filter`, `history` (one per root run of imported history; `running:<id>` for a live run) and `history-control` (`selection`, with its progress; `control`, the pause switch) |
| `source_id` | text | | Id in Camunda; a name for imports and selections |
| `status` | text | | `pending`, `done`, `skipped`, `failed`, `withdrawn` |
| `fingerprint` | bytea | yes | Hash of the source rows; shows what changed since the warm copy |
| `reason` | text | yes | Why it was skipped or failed |
| `data` | jsonb | yes | Options and progress of an import or selection |
| `updated_at` | timestamptz | | |

Primary key `(kind, source_id)`.

## 4. Row lifespans

"Deletion" means a history deletion call, `redact`, or an enforced time to live (D6.7).

| Table | Created | Changed | Closed or finished | Removed |
| --- | --- | --- | --- | --- |
| `events` | Every command | Never; `data` and its salt nulled by `:erase` | - | `:purge`; `archive --drop` |
| `files` | With its owner's event | Never | - | `:erase`, `:purge`; `archive --drop` |
| `seals` | Every minute with new events | Never | - | Never |
| `deployments` | Deploy | Never | - | Deployment deleted |
| `definitions` | Deploy | Suspend, time to live | Hidden when deleted | Never |
| `job_definitions` | Deploy | Suspension, priority | With its definition | Never |
| `runs` | Start, call activity, import | Every command on it | Ends or is cancelled | Deletion; `archive --drop` |
| `steps` | Process step entered | Rarely | Step ends | With its run |
| `variables` | First set | Each set | Removed, or its scope ends | With its run; deletion of one variable |
| `tasks` | User task entered, or created by a client | Claim, assign, edit | Completed or cancelled | With its run; deletion |
| `participants` | Link added; assignee replaced | Never | Link removed, or its task ends | With its task |
| `incidents` | Retries run out, or a client reports one | Annotation | Resolved, or its run ends | With its run |
| `notes` | Client adds it | Comment edited | - | Client deletes it; with its run |
| `decisions` | Decision evaluated | Never | - | With its run; deletion |
| `jobs` | Wait state or async step reached; timer start event deployed; batch; deletion | Claim, failure, retries, suspension | - | As soon as it is done or cancelled; for a start timer, also when a newer version is deployed |
| `subscriptions` | Wait state reached; start event deployed | Never | - | Event received, scope ends, newer version deployed |
| `batches` | Client starts it | Progress, suspension | `ended_at` set | Deletion |
| `filters`, `identities`, `memberships`, `access_rules` | Client | Client; failed logins | - | Client |
| `import_items` | Import | Import | - | By hand after sign-off |

- With the default `:hide`, a deletion removes derived rows only. `events` and `files` keep everything.
- `:erase` and `:purge` leave one `removal` job per deletion; its `payload` lists, per `history/deleted` event, the stream, period, seqs, event id and effective mode (a deletion of single events is always erased). `clean` (`wf.service.removal`; on H2 the service itself, every 5 seconds) carries an item out when its event is sealed and the run has ended, and deletes the job when all items are done. Erasing nulls `data` and `data_salt` of the covered events, except `history/deleted` and `stream/purged`, and deletes the files with `owner_id` of the stream (those that the erased events name, for single events). Purging does that for the whole stream, appends a tombstone and deletes the events. The tombstone is a `stream/purged` event, seq 1 of a `tombstone` stream whose id is derived from the purged stream's (`wf.id/tombstone-id`), in the base period; `subject_id` is the purged stream. When every stream of a past month is purged, it writes the tombstones and calls `wf.drop_partitions(month)`, which drops the month's partitions of the ten tables if the eight derived ones hold no rows of it; otherwise rows are deleted. Every step is repeatable.
- Nothing except `jobs` and `subscriptions` is removed merely because it has finished. Their past is in `events`.
- `archive` detaches the month's partitions of all ten partitioned tables together, then exports them (layout in DESIGN 6.6). Seals are copied into the export and stay in the database. Its state is in the `archive` stream of the month (id `wf.id/period-id`, base period) with the events `period/archived`, `period/export-rewritten`, `period/dropped` and `period/restored`; the state is the last of archived, dropped and restored. Restoring attaches the tables with a temporary CHECK constraint so that attaching does not scan them.

## 5. Use by operation

Every command also inserts into `events`, updates `runs.seq` and `runs.state` if a run is involved, and first locks the root run's open row. That is not repeated below.

### Commands

| Operation | Reads | Writes |
| --- | --- | --- |
| Deploy | `deployments`, `definitions`, `files` (duplicates) | Inserts `deployments`, `definitions`, `job_definitions`, `files`, and `subscriptions` and timer `jobs` for the new version's start events; deletes those of the previous version's start events (see below) |
| Start a process | `definitions` | `runs`, `steps`, `variables`, and whatever the first wait states need |
| Reach a wait state | - | `steps`, plus `tasks` and `participants`, `jobs` or `subscriptions` |
| Complete task | `tasks`, `variables` | Closes `tasks`, `participants`, `steps`; `variables` |
| Claim, assign, delegate | `tasks` | `tasks`; closed `participants` for a replaced assignee or owner |
| Set variables | `variables` | `variables`, `files` for file values |
| `fetchAndLock` | `jobs` by topic, `runs`, `variables` | `jobs` lock columns only; no event |
| Complete external task | `jobs`, `variables` | Deletes `jobs`; closes `steps`; `variables` |
| Run async job or timer | `jobs` by due time, `variables` | Deletes `jobs`; then as for the steps it executes |
| Job or external task fails | `jobs` | `jobs`; `incidents` at zero retries |
| Correlate message, send signal | `subscriptions`, `variables`, `runs` (business key) | Deletes `subscriptions`; then as above |
| Evaluate decision | `definitions` | `decisions` |
| Suspend, activate | `runs`, `definitions`, `job_definitions` | `runs`, `definitions`, `job_definitions`, `jobs` |
| Modify, migrate | `runs`, `steps`, `variables` | All work and waiting tables of the run |
| End or cancel a run | All open rows of the run | Closes them; deletes `jobs` and `subscriptions` rows; sets `removal_at` |
| Batch | `batches`, `jobs` | `batches`, `jobs`; then as for the operation it repeats |

**Deploying a new version** never touches existing runs. They stay on their own version, and their jobs, tasks and subscriptions (rows with a `run_id`) are left alone. Only the previous version's start timers and start subscriptions (`run_id` null) are deleted; otherwise one message or timer would start a run of both versions. Deleting the latest version, by deployment or definition, gives the previous one new start subscriptions, as Camunda does. Message and signal start subscriptions are logged as `:definition/subscribed` and `:definition/unsubscribed` on the definition's stream, so `rebuild` restores them. They stay while a definition is suspended, but nothing starts from them. If such a start timer is already executing, whichever transaction commits first wins: either the run starts on the old version, or the job finds its row gone and rolls back.

### Queries

| Operation | Reads |
| --- | --- |
| Runtime lists: runs, tasks, variables, incidents | The table of that name, `WHERE open` |
| Camunda's executions, activity statistics | `runs` and `steps`, `WHERE open`; the activity instance tree of one run comes from `runs.state` |
| Jobs, external tasks | `jobs` |
| Job definitions | `job_definitions` |
| History lists | The `:history-*` entities of `resources/query/entities.edn`: the same tables without `open`, joined to `runs` for removal time and business key; they sort NULL first ascending, as Camunda does |
| Historic decisions | `decisions`, then `events` for inputs and outputs |
| Job log, external task log, identity link log, variable details, user operation log | `events` of the visible runs (authorized through the history process instance entity), turned into entries by `wf.history.log` and filtered, sorted and paged in memory; no projection tables. Capped at 5000 runs per query. Not covered: job definition ids, hostnames, removal times, `detail/{id}/data`, the Execute job operation, annotation updates |
| Historic job state, such as `withJobsRetrying` | `jobs` joined to `runs` |
| Metrics, history activity statistics | `steps`, `runs` and `decisions` timestamps in 15 minute buckets, `steps` and `incidents` grouped by activity. Job, acquisition and clean-up metrics are empty; task worker and user counts are not supported |
| Any list, with authorization on | Also `access_rules`; memberships come from the principal |

### Login and access

| Operation | Reads | Writes |
| --- | --- | --- |
| Basic login | `identities`, `memberships` | `identities` (failed logins) |
| Token or upstream login | `identities`, `memberships`, only to detect or link a local account | - |
| Manage users, groups, rules | `identities`, `memberships`, `access_rules` | The same |

### Maintenance

| Operation | Reads | Writes |
| --- | --- | --- |
| Seal | `events` by `event_id`, last row of `seals` | `seals` |
| Verify | Everything | Nothing |
| Rebuild | `events`, `files` | All derived tables |
| History deletion, `:hide` | `runs` and its rows | Deletes derived rows, or sets `variables.hidden` |
| History deletion, `:erase` and `:purge` | As above | As above, plus a `removal` job. `clean` then alters `events` and deletes from `files` |
| Time to live | `runs.removal_at`, `decisions.removal_at`, `batches.removal_at` | As for a deletion |

Statements for deletion, cleanup and the cleanable reports are in `sql/common/history.sql`. A root run that ends with a definition time to live gets a `history/removal-time-set` event (end plus days); its projection sets `removal_at` on the whole tree, and a called run inserted later copies its root's. A standalone decision evaluation carries `removal-time` in its event. A time to live change affects only runs ending later. `due-roots` pages by `(removal_at, run_id)`, skips trees with an open run, and cleanup appends a `history/deleted` per run stream of a tree in one transaction. A single historic variable deletion names every `variable/set` and `variable/removed` seq of that variable, so the event-based logs drop them.

Imported history (D11.5) is a `run-history` stream per run, in the month the root run started: `history/imported` first, then the live event types at their original times, loaded with COPY on PostgreSQL. Its rows have the run's own ids (variables keep the Camunda id), so a rebuild of one such stream deletes the rows its events name, not every row of the run. Deleting a run's history appends `history/deleted` to its own stream and, when it exists, to the `run-history` stream; `import-history-deleted` (sql/common/import.sql) tells the importer not to bring it back. Deleting one variable appends `history/deleted` with the variable's seqs to each of the two streams that hold them (`wf.service.history/variable-deletions`); erasure then nulls those events and deletes the files they name from the owner's stream.

| Archive | All partitions of one month, `seals` | Detaches the partitions; the export directory is written; `archive` stream events |
| Import, live | Camunda; `import_items` | Open rows in all work and waiting tables, `files`, `import_items` |
| Import, history | Camunda; `import_items` | `events`, `files` and closed rows; never open rows |

### Database roles

| Role | Rights |
| --- | --- |
| `wf_owner` | Owns both schemas; used for migrations and `archive` |
| `wf_service` | Select and insert on `events`, `files` and `seals`; full use of the rows in all other tables; no rights in `wf_part`; may call the function that creates partitions |
| `wf_maintenance` | What `clean` and `redact` need: update and delete on `events` and `files`, insert on `events` (tombstones), the `wf.drop_partitions` function, and `wf_part`. `archive` does not use it: detaching concurrently needs the table owner, so it runs as `wf_owner` |

## 6. Where Camunda's tables went

| Camunda 7 | Here |
| --- | --- |
| `ACT_RE_DEPLOYMENT` | `deployments` |
| `ACT_RE_PROCDEF`, `ACT_RE_DECISION_DEF`, `ACT_RE_DECISION_REQ_DEF` | `definitions` |
| `ACT_GE_BYTEARRAY` | `files` |
| `ACT_RU_EXECUTION` | `runs.state`; its open `steps` rows for queries |
| `ACT_HI_PROCINST` | `runs` |
| `ACT_HI_ACTINST` | `steps` |
| `ACT_RU_VARIABLE`, `ACT_HI_VARINST` | `variables` |
| `ACT_RU_TASK`, `ACT_HI_TASKINST` | `tasks` |
| `ACT_RU_IDENTITYLINK` | `participants`; `tasks.assignee` and `tasks.owner` |
| `ACT_RU_INCIDENT`, `ACT_HI_INCIDENT` | `incidents` |
| `ACT_HI_COMMENT`, `ACT_HI_ATTACHMENT` | `notes` |
| `ACT_HI_DECINST`, `ACT_HI_DEC_IN`, `ACT_HI_DEC_OUT` | `decisions`, with inputs and outputs in `events` |
| `ACT_RU_JOB`, `ACT_RU_EXT_TASK` | `jobs` |
| `ACT_RU_JOBDEF` | `job_definitions` |
| `ACT_RU_EVENT_SUBSCR` | `subscriptions` |
| `ACT_HI_JOB_LOG`, `ACT_HI_EXT_TASK_LOG`, `ACT_HI_OP_LOG`, `ACT_HI_IDENTITYLINK`, `ACT_HI_DETAIL` | `events` |
| `ACT_RU_BATCH`, `ACT_HI_BATCH` | `batches` |
| `ACT_RU_FILTER` | `filters` |
| `ACT_ID_USER`, `ACT_ID_GROUP` | `identities` |
| `ACT_ID_MEMBERSHIP` | `memberships` |
| `ACT_RU_AUTHORIZATION` | `access_rules` |
| `ACT_GE_PROPERTY`, `ACT_GE_SCHEMA_LOG` | Ragtime's own migrations table |
| `ACT_RU_METER_LOG`, `ACT_RU_TASK_METER_LOG` | Counted from `events` and `steps` |
| `ACT_ID_INFO`, `ACT_ID_TENANT*`, `ACT_RE_CASE_DEF`, `ACT_RU_CASE_*`, `ACT_HI_CASE*`, `ACT_RE_CAMFORMDEF` | Not supported |

## 7. H2

The same 21 tables and columns, in the same schema, with these differences:

| PostgreSQL | H2 |
| --- | --- |
| Partitions in `wf_part` | None; `open` and `period` are ordinary columns |
| `json`, `jsonb` | `text`, because H2's JSON type rewrites whitespace and would break hashes |
| `bytea`, `text[]` | `varbinary`, `varchar array` |
| Partial and BRIN indexes | Full indexes |
| Index on the first 100 characters of `text_value` | Index on the whole column |
| Open variables unique by index | Guaranteed only by the root lock |
| Three roles | One |

## 8. Measurements

An earlier draft of this schema, with other table and column names and an `execution_id` column, was created on PostgreSQL 16.9 and H2 2.5.252, with identical tables and columns. The schema as described here has not been run yet. On PostgreSQL it was filled with synthetic data: 200,000 open runs with a task and a job each, then 5 million finished rows and 2 million events over 60 months. Median times on a developer laptop, warm cache, excluding the network:

| Query | Planning | Execution |
| --- | --- | --- |
| My open tasks, newest 50 | 0.5 ms | 0.6 ms |
| Unassigned tasks of three groups, newest 50 | 1.0 ms | 3.4 ms |
| `fetchAndLock` of 10 | 0.6 ms | 0.6 ms |
| Lock an open root run | 0.7 ms | 0.1 ms |
| History of one run by id, month unknown | 17 ms | 0.6 ms |
| Finished tasks of one user, newest 50 | 17 ms | 5.5 ms |
| Latest 50 failures in the job log | 18 ms | 1.1 ms |

- Adding the finished rows did not noticeably change the first four.
- History queries without a month spend most of their time planning across all months. Prepared statements avoid repeating that, and archiving old months reduces it.
- These are single queries, not a load test; the targets are in [IMPL.md](IMPL.md) section 6. Load, soak, failover and history-size results are in [PERFORMANCE.md](PERFORMANCE.md).

### Task list latency at 1 million open tasks

Run with `clojure -M:dev:test -m wf.bench.tasks tasks=1000000 compare` (source in `dev/wf/bench/tasks.clj`; not part of the test suites). It starts PostgreSQL 16 in a container (`shared_buffers = 1GB`, `fsync = off`) or uses `url=`, loads 1 million open tasks by SQL (5,000 users, 200 groups, 100 definitions; 60% assigned, 40% unassigned with candidate groups, some with a candidate user; 90% in a run; every fifth with a variable), runs `VACUUM ANALYZE`, then times the SQL of 22 task list requests built by the real query builder (including authorization by 20 definitions, a page at offset 1000, and counts). `compare` runs everything twice: without and with migration 015. The p95 in ms over 100 rounds per case (JDBC, warm cache, `jit = off`), after 015:

| Request | p95 | Without 015 |
| --- | --- | --- |
| my tasks, newest 50 (busiest user: 6.1) | 2.8 | 9.4 |
| my tasks by due date | 10.3 | 5.4 |
| candidate group, newest 50 | 32.2 | 40.7 |
| candidate groups (3) | 155.3 | 158.3 |
| candidate user (via 3 groups) | 153.3 | 155.2 |
| candidate group or user with no tasks | 1.2; 11.3 | 2.7; 11.3 |
| involved user | 8.9 | 51.0 |
| name like | 18.1 | 159.9 |
| definition key, priority order | 90.6 | 93.1 |
| task variable | 82.6 | 93.4 |
| page 1000 of a candidate group | 32.5 | 32.9 |
| all tasks, newest 50 | 5.2 | 793.1 |
| all tasks, authorized for 20 definitions | 11.2 | 120.0 |
| my tasks, authorized | 8.3 | 3.0 |
| candidate group, authorized | 24.1 | 24.8 |
| count: my tasks; candidate group | 1.2; 14.5 | 2.7; 16.6 |
| count: all tasks; all tasks authorized | 39.1; 54.4 | 42.5; 55.0 |

All are under the 200 ms target of [IMPL.md](IMPL.md) section 6. Notes:

- The indexes of migration 015 let the default order (`created_at DESC NULLS LAST, task_id`) stop after 50 rows; their ordering must match the query exactly or the planner sorts everything. The joins to `wf.runs` and the parent task are applied after the limit only when such an index gives the order.
- The candidate filters read `task_id IN (SELECT ... OFFSET 0 ROWS)` on `wf.participants`. The fence makes the planner start from the participant rows; without it, a group with few or no tasks made it walk all 400,000 unassigned tasks in order (300 to 750 ms). The cost now grows with the number of candidate rows of the group or user (a group with 8,000 tasks: about 25 ms).
- Set `jit = off` on PostgreSQL: JIT compilation added 60 to 100 ms to each of these queries.
- The slowest remaining cases (about 90 ms) filter on a definition key with a priority order, or on a variable value; no index serves them.
- On H2 the same requests are covered for correctness only (migration 015 adds one index there).
