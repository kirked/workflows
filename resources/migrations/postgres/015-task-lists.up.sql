CREATE INDEX tasks_open_created_idx
  ON wf_part.tasks_open (created_at DESC NULLS LAST, task_id ASC NULLS LAST);
--;;
CREATE INDEX tasks_open_assignee_created_idx
  ON wf_part.tasks_open (assignee, created_at DESC NULLS LAST, task_id ASC NULLS LAST);
--;;
CREATE INDEX tasks_open_unassigned_created_idx
  ON wf_part.tasks_open (created_at DESC NULLS LAST, task_id ASC NULLS LAST) WHERE assignee IS NULL;
--;;
CREATE INDEX tasks_open_owner_idx ON wf_part.tasks_open (owner) WHERE owner IS NOT NULL;
--;;
CREATE INDEX participants_open_group_idx ON wf_part.participants_open (group_id, task_id);
--;;
CREATE INDEX participants_open_user_idx ON wf_part.participants_open (user_id, task_id);
