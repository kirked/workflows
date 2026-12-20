CREATE INDEX wf.jobs_claim_order_idx ON wf.jobs (priority DESC, due_at NULLS FIRST, created_at);
--;;
CREATE INDEX wf.jobs_step_id_idx ON wf.jobs (step_id);
--;;
CREATE INDEX wf.tasks_step_id_idx ON wf.tasks (step_id);
--;;
CREATE INDEX wf.runs_started_at_idx ON wf.runs (started_at DESC NULLS LAST, run_id);
