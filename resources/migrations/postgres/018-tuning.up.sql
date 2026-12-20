CREATE INDEX jobs_claim_order_idx
  ON wf.jobs (priority DESC, due_at NULLS FIRST, created_at)
  WHERE kind IN ('async', 'timer', 'batch') AND NOT suspended AND NOT held AND retries > 0;
--;;
-- the claim query anti-joins against suspended runs; without this it scans every open run
CREATE INDEX runs_suspended_idx ON wf.runs (run_id) WHERE open AND status = 'suspended';
--;;
-- closing a step deletes its jobs
CREATE INDEX jobs_step_id_idx ON wf.jobs (step_id) WHERE step_id IS NOT NULL;
--;;
-- ending a step looks for its open task
CREATE INDEX tasks_step_id_idx ON wf.tasks (step_id) WHERE step_id IS NOT NULL;
--;;
-- history lists without a month: newest first across all closed months
CREATE INDEX runs_started_at_idx ON wf.runs (started_at DESC NULLS LAST, run_id);
