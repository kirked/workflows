-- Projection statements shared by both dialects. Columns holding jsonb on PostgreSQL are written
-- by the dialect files (set-run-state, set-variable-meta).

-- :name select-run :? :1
SELECT run_id, root_id, definition_id, period, held FROM wf.runs WHERE run_id = :run-id

-- :name select-run-in :? :1
-- A run whose period is known: one month of closed runs, not all.
SELECT run_id, root_id, definition_id, period, held FROM wf.runs
WHERE run_id = :run-id AND period = :period

-- :name select-open-run :? :1
-- The common case; it reads the open partition only, not every month of closed runs.
SELECT run_id, root_id, definition_id, period, held FROM wf.runs WHERE run_id = :run-id AND open

-- :name insert-run :! :n
INSERT INTO wf.runs (run_id, open, period, root_id, parent_id, definition_id, business_key, status,
                     held, started_at, started_by, seq, restarted_from, removal_at)
VALUES (:run-id, true, :period, :root-id, :parent-id, :definition-id, :business-key, 'active',
        false, :started-at, :started-by, :seq, :restarted-from,
        (SELECT x.removal_at FROM wf.runs x
         WHERE x.run_id = :root-id AND x.period = :period AND x.run_id <> :run-id))

-- :name close-run :! :n
UPDATE wf.runs SET open = false, status = :status, ended_at = :ended-at, end_reason = :end-reason
WHERE run_id = :run-id AND open

-- :name set-run-status :! :n
UPDATE wf.runs SET status = :status WHERE run_id = :run-id AND open

-- :name set-run-seq :! :n
UPDATE wf.runs SET seq = :seq WHERE run_id = :run-id AND period = :period

-- :name set-run-definition :! :n
UPDATE wf.runs SET definition_id = :definition-id WHERE run_id = :run-id

-- :name set-run-start-step :! :n
UPDATE wf.runs SET start_process_step_id = :process-step
WHERE run_id = :run-id AND period = :period AND start_process_step_id IS NULL

-- :name set-tree-removal :! :n
-- The root's removal time covers every run of its tree, which all have the root's period.
UPDATE wf.runs SET removal_at = :removal-at
WHERE period = :period AND (root_id = :run-id OR run_id = :run-id)

-- :name set-decision-removal :! :n
UPDATE wf.decisions SET removal_at = :removal-at WHERE decision_id = :decision-id

-- :name set-batch-removal :! :n
UPDATE wf.batches SET removal_at = :removal-at WHERE batch_id = :batch-id

-- :name insert-step :! :n
INSERT INTO wf.steps (step_id, open, period, run_id, root_id, definition_id, parent_id,
                      process_step_id, step_type, status, completes_scope, started_at, seq)
VALUES (:step-id, true, :period, :run-id, :root-id, :definition-id, :parent-id,
        :process-step, :step-type, 'active', false, :started-at, :seq)

-- :name close-step :! :n
UPDATE wf.steps SET open = false,
                    status = CASE WHEN status = 'pending' THEN 'void'
                                  WHEN status = 'completed' THEN status
                                  ELSE :status END,
                    ended_at = COALESCE(ended_at, :ended-at)
WHERE step_id = :step-id AND open

-- :name finish-step-row :! :n
-- An async-after step has ended for history; its token is still waiting for the job.
UPDATE wf.steps SET status = 'completed', ended_at = :ended-at WHERE step_id = :step-id AND open

-- :name hold-step :! :n
-- An async-before step has not started: its row stays out of history until the job runs.
UPDATE wf.steps SET status = 'pending' WHERE step_id = :step-id AND open AND status = 'active'

-- :name release-step :! :n
UPDATE wf.steps SET status = 'active', started_at = :started-at
WHERE status = 'pending' AND open AND step_id = (SELECT step_id FROM wf.jobs WHERE job_id = :job-id)

-- :name close-run-steps :! :n
UPDATE wf.steps SET open = false,
                    status = CASE WHEN status = 'pending' THEN 'void'
                                  WHEN status = 'completed' THEN status
                                  ELSE 'cancelled' END,
                    ended_at = COALESCE(ended_at, :ended-at)
WHERE run_id = :run-id AND open

-- :name set-step-type :! :n
UPDATE wf.steps SET step_type = :step-type WHERE step_id = :step-id AND open

-- :name set-step-task :! :n
UPDATE wf.steps SET task_id = :task-id, step_type = 'userTask' WHERE step_id = :step-id

-- :name link-call-step :! :n
UPDATE wf.steps SET called_run_id = :called-run-id, step_type = 'callActivity'
WHERE step_id = :step-id

-- :name update-variable :! :n
UPDATE wf.variables SET type = :type, text_value = :text-value, num_value = :num-value,
                        file_id = :file-id, status = 'created'
WHERE scope_id = :scope-id AND name = :name AND open

-- :name insert-variable :! :n
INSERT INTO wf.variables (variable_id, open, period, run_id, root_id, scope_id, step_id, task_id,
                          name, type, text_value, num_value, file_id, status, hidden, created_at)
VALUES (:variable-id, true, :period, :run-id, :root-id, :scope-id, :step-id, :task-id, :name, :type,
        :text-value, :num-value, :file-id, 'created', false, :created-at)

-- :name remove-variable :! :n
UPDATE wf.variables SET open = false, status = 'deleted'
WHERE scope_id = :scope-id AND name = :name AND open

-- :name close-scope-variables :! :n
UPDATE wf.variables SET open = false WHERE scope_id = :scope-id AND open

-- :name close-run-variables :! :n
UPDATE wf.variables SET open = false WHERE run_id = :run-id AND open

-- :name hide-variable :! :n
UPDATE wf.variables SET hidden = true WHERE scope_id = :scope-id AND name = :name AND open

-- :name delete-closed-variable :! :n
DELETE FROM wf.variables WHERE scope_id = :scope-id AND name = :name AND NOT open

-- :name insert-task :! :n
INSERT INTO wf.tasks (task_id, open, period, client_id, run_id, root_id, definition_id, step_id,
                      parent_id, process_step_id, name, description, assignee, owner, delegation,
                      priority, due_at, follow_up_at, form_key, status, created_at)
VALUES (:task-id, true, :period, :client-id, :run-id, :root-id, :definition-id, :step-id,
        :parent-id, :process-step, :name, :description, :assignee, :owner, :delegation,
        :priority, :due-at, :follow-up-at, :form-key, 'active', :created-at)

-- :name insert-participant :! :n
INSERT INTO wf.participants (participant_id, open, period, task_id, role, user_id, group_id,
                             added_at, added_by)
VALUES (:participant-id, true, :period, :task-id, :role, :user-id, :group-id, :added-at, :added-by)

-- :name remove-user-participant :! :n
UPDATE wf.participants SET open = false, removed_at = :at, removed_by = :by
WHERE open AND task_id = :task-id AND role = :role AND user_id = :user-id

-- :name remove-group-participant :! :n
UPDATE wf.participants SET open = false, removed_at = :at, removed_by = :by
WHERE open AND task_id = :task-id AND role = :role AND group_id = :group-id

-- :name touch-task :! :n
UPDATE wf.tasks SET updated_at = :at WHERE task_id = :task-id

-- :name touch-note-task :! :n
UPDATE wf.tasks SET updated_at = :at
WHERE task_id = (SELECT task_id FROM wf.notes WHERE note_id = :note-id)

-- :name set-task-parent :! :n
UPDATE wf.tasks SET parent_id = :parent-id WHERE task_id = :task-id

-- :name close-task :! :n
UPDATE wf.tasks SET open = false, status = :status, ended_at = :ended-at, end_reason = :status
WHERE task_id = :task-id AND open

-- :name close-task-participants :! :n
UPDATE wf.participants SET open = false, removed_at = :ended-at
WHERE open AND task_id = :task-id

-- :name insert-note :! :n
INSERT INTO wf.notes (period, note_id, kind, run_id, root_id, task_id, author, name, type, text,
                      url, file_id, created_at)
VALUES (:period, :note-id, :kind, :run-id, :root-id, :task-id, :author, :name, :type, :text,
        :url, :file-id, :created-at)

-- :name set-note-text :! :n
UPDATE wf.notes SET text = :text, created_at = :at WHERE note_id = :note-id

-- :name delete-note :! :n
DELETE FROM wf.notes WHERE note_id = :note-id

-- :name insert-former-assignee :! :n
INSERT INTO wf.participants (participant_id, open, period, task_id, role, user_id, added_at, added_by,
                             removed_at, removed_by)
SELECT :participant-id, false, period, task_id, 'assignee', assignee, COALESCE(updated_at, created_at),
       NULL, :at, :by
FROM wf.tasks WHERE task_id = :task-id AND assignee IS NOT NULL

-- :name insert-former-assignee-if-changed :! :n
INSERT INTO wf.participants (participant_id, open, period, task_id, role, user_id, added_at, added_by,
                             removed_at, removed_by)
SELECT :participant-id, false, period, task_id, 'assignee', assignee, COALESCE(updated_at, created_at),
       NULL, :at, :by
FROM wf.tasks WHERE task_id = :task-id AND assignee IS NOT NULL AND assignee <> :assignee

-- :name set-task-assignee :! :n
UPDATE wf.tasks SET assignee = :assignee, updated_at = :at WHERE task_id = :task-id

-- :name set-task-delegate :! :n
UPDATE wf.tasks SET owner = CASE WHEN owner IS NULL THEN assignee ELSE owner END,
                    delegation = 'pending', assignee = :assignee, updated_at = :at
WHERE task_id = :task-id

-- :name insert-former-owner :! :n
INSERT INTO wf.participants (participant_id, open, period, task_id, role, user_id, added_at, added_by,
                             removed_at, removed_by)
SELECT :participant-id, false, period, task_id, 'owner', owner, COALESCE(updated_at, created_at),
       NULL, :at, :by
FROM wf.tasks WHERE task_id = :task-id AND owner IS NOT NULL
  AND owner IS DISTINCT FROM CAST(:owner AS varchar)

-- :name set-task-fields :! :n
UPDATE wf.tasks SET name = :name, description = :description, owner = :owner,
                    delegation = :delegation, priority = :priority, due_at = :due-at,
                    follow_up_at = :follow-up-at, updated_at = :at
WHERE task_id = :task-id

-- :name close-step-task-variables :! :n
UPDATE wf.variables SET open = false
WHERE open AND scope_id IN (SELECT task_id FROM wf.tasks WHERE open AND step_id = :step-id)

-- :name close-step-task :! :n
UPDATE wf.tasks SET open = false, status = :status, ended_at = :ended-at, end_reason = :end-reason
WHERE step_id = :step-id AND open

-- :name close-step-participants :! :n
UPDATE wf.participants SET open = false, removed_at = :ended-at
WHERE open AND task_id IN (SELECT task_id FROM wf.tasks WHERE open AND step_id = :step-id)

-- :name close-run-tasks :! :n
UPDATE wf.tasks SET open = false, status = 'deleted', ended_at = :ended-at, end_reason = :end-reason
WHERE run_id = :run-id AND open

-- :name close-run-participants :! :n
UPDATE wf.participants SET open = false, removed_at = :ended-at
WHERE open AND task_id IN (SELECT task_id FROM wf.tasks WHERE run_id = :run-id AND period = :period)

-- :name insert-incident :! :n
INSERT INTO wf.incidents (incident_id, open, period, run_id, root_id, definition_id, step_id,
                          process_step_id, job_id, type, configuration, message, status, created_at,
                          cause_incident_id, root_incident_id)
VALUES (:incident-id, true, :period, :run-id, :root-id, :definition-id, :step-id,
        COALESCE((SELECT process_step_id FROM wf.steps WHERE step_id = :step-id),
                 CAST(:process-step AS varchar)),
        :job-id, :type, :configuration, :message, 'open', :created-at, :incident-id, :incident-id)

-- :name insert-caller-incident :! :n
INSERT INTO wf.incidents (incident_id, open, period, run_id, root_id, definition_id, step_id,
                          process_step_id, type, status, created_at, cause_incident_id,
                          root_incident_id)
SELECT CAST(:incident-id AS uuid), true, i.period, s.run_id, i.root_id, r.definition_id, s.step_id,
       s.process_step_id, i.type, 'open', i.created_at, i.incident_id, i.root_incident_id
FROM wf.incidents i
JOIN wf.steps s ON s.called_run_id = i.run_id
JOIN wf.runs r ON r.run_id = s.run_id
WHERE i.incident_id = :cause-incident-id

-- :name close-caller-incidents :! :n
UPDATE wf.incidents p SET open = false, ended_at = :ended-at,
  status = COALESCE((SELECT r.status FROM wf.incidents r WHERE r.incident_id = p.root_incident_id),
                    'deleted')
WHERE p.root_id = :root-id AND p.open AND p.root_incident_id <> p.incident_id
  AND NOT EXISTS (SELECT 1 FROM wf.incidents r
                  WHERE r.incident_id = p.root_incident_id AND r.open)

-- :name resolve-incident :! :n
UPDATE wf.incidents SET open = false, status = :status, ended_at = :ended-at
WHERE incident_id = :incident-id AND open

-- :name close-step-incidents :! :n
UPDATE wf.incidents SET open = false, status = :status, ended_at = :ended-at
WHERE step_id = :step-id AND open AND root_incident_id = incident_id

-- :name close-run-incidents :! :n
UPDATE wf.incidents SET open = false, status = :status, ended_at = :ended-at
WHERE run_id = :run-id AND open AND root_incident_id = incident_id

-- :name insert-job :! :n
INSERT INTO wf.jobs (job_id, kind, definition_id, run_id, root_id, step_id, process_step_id, topic,
                     priority, retries, due_at, exclusive, suspended, held, created_at,
                     job_definition_id)
VALUES (:job-id, :kind, :definition-id, :run-id, :root-id, :step-id,
        COALESCE((SELECT process_step_id FROM wf.steps WHERE step_id = :step-id AND period = :period),
                 CAST(:process-step AS varchar)),
        :topic, :priority, :retries, :due-at, :exclusive, :suspended, :held, :created-at,
        :job-definition-id)

-- :name fail-job :! :n
UPDATE wf.jobs SET retries = :retries,
                   error_message = COALESCE(CAST(:message AS varchar),
                                            CASE WHEN kind = 'external' THEN NULL ELSE 'failed' END),
                   due_at = COALESCE(CAST(:due-at AS timestamp with time zone), due_at),
                   failed_process_step_id = process_step_id
WHERE job_id = :job-id

-- :name update-job :! :n
UPDATE wf.jobs SET retries = COALESCE(CAST(:retries AS integer), retries),
                   due_at = COALESCE(CAST(:due-at AS timestamp with time zone), due_at),
                   priority = COALESCE(CAST(:priority AS bigint), priority),
                   suspended = COALESCE(CAST(:suspended AS boolean), suspended)
WHERE job_id = :job-id

-- :name set-run-jobs-suspended :! :n
UPDATE wf.jobs SET suspended = :suspended WHERE run_id = :run-id

-- :name set-run-held :! :n
UPDATE wf.runs SET held = :held WHERE run_id = :run-id

-- :name set-run-jobs-held :! :n
UPDATE wf.jobs SET held = :held WHERE run_id = :run-id

-- :name set-start-jobs-suspended :! :n
UPDATE wf.jobs SET suspended = :suspended WHERE definition_id = :definition-id AND run_id IS NULL

-- :name set-start-jobs-suspended-by-job-definition :! :n
UPDATE wf.jobs SET suspended = :suspended
WHERE job_definition_id = :job-definition-id AND run_id IS NULL

-- :name set-start-jobs-priority :! :n
UPDATE wf.jobs SET priority = :priority
WHERE job_definition_id = :job-definition-id AND run_id IS NULL

-- :name insert-job-definition :! :n
INSERT INTO wf.job_definitions (job_definition_id, definition_id, process_step_id, type,
                                configuration, suspended)
VALUES (:job-definition-id, :definition-id, :process-step, :type, :configuration, :suspended)

-- :name set-job-definition-suspended :! :n
UPDATE wf.job_definitions SET suspended = :suspended WHERE job_definition_id = :job-definition-id

-- :name set-job-definition-priority :! :n
UPDATE wf.job_definitions SET priority = CAST(:priority AS bigint)
WHERE job_definition_id = :job-definition-id

-- :name set-definition-job-definitions-suspended :! :n
UPDATE wf.job_definitions SET suspended = :suspended WHERE definition_id = :definition-id

-- :name delete-definition-job-definitions :! :n
DELETE FROM wf.job_definitions WHERE definition_id = :definition-id

-- :name set-incident-annotation :! :n
UPDATE wf.incidents SET annotation = :annotation WHERE incident_id = :incident-id

-- :name delete-start-jobs :! :n
DELETE FROM wf.jobs WHERE definition_id = :definition-id AND run_id IS NULL AND kind = 'timer'

-- :name close-start-incidents :! :n
UPDATE wf.incidents SET open = false, status = 'deleted', ended_at = :ended-at
WHERE definition_id = :definition-id AND run_id IS NULL AND open

-- :name delete-start-incidents :! :n
DELETE FROM wf.incidents WHERE definition_id = :definition-id AND run_id IS NULL

-- :name set-batch-created-jobs :! :n
UPDATE wf.batches SET created_jobs = :created-jobs WHERE batch_id = :batch-id

-- :name start-batch-execution :! :n
UPDATE wf.batches SET execution_started_at = COALESCE(execution_started_at, :at)
WHERE batch_id = :batch-id

-- :name end-batch :! :n
UPDATE wf.batches SET ended_at = :ended-at WHERE batch_id = :batch-id AND ended_at IS NULL

-- :name set-batch-suspended :! :n
UPDATE wf.batches SET suspended = :suspended WHERE batch_id = :batch-id

-- :name set-batch-jobs-suspended :! :n
UPDATE wf.jobs SET suspended = :suspended WHERE batch_id = :batch-id

-- :name set-batch-job-definitions-suspended :! :n
UPDATE wf.job_definitions SET suspended = :suspended WHERE batch_id = :batch-id

-- :name insert-batch-job-definition :! :n
INSERT INTO wf.job_definitions (job_definition_id, batch_id, type, configuration, suspended)
VALUES (:job-definition-id, :batch-id, :type, CAST(:batch-id AS varchar), false)

-- :name insert-batch-job :! :n
INSERT INTO wf.jobs (job_id, kind, batch_id, topic, priority, retries, due_at, exclusive, suspended,
                     held, created_at, job_definition_id)
VALUES (:job-id, 'batch', :batch-id, NULL, 0, :retries, :due-at, false, :suspended, false,
        :created-at, :job-definition-id)

-- :name delete-batch-incidents :! :n
DELETE FROM wf.incidents WHERE job_id IN (SELECT job_id FROM wf.jobs WHERE batch_id = :batch-id)

-- :name delete-batch-jobs :! :n
DELETE FROM wf.jobs WHERE batch_id = :batch-id

-- :name delete-batch-job-definitions :! :n
DELETE FROM wf.job_definitions WHERE batch_id = :batch-id

-- :name delete-batch-row :! :n
DELETE FROM wf.batches WHERE batch_id = :batch-id

-- :name clear-batches :! :n
DELETE FROM wf.batches

-- :name clear-batch-job-definitions :! :n
DELETE FROM wf.job_definitions WHERE batch_id IS NOT NULL

-- :name delete-job :! :n
DELETE FROM wf.jobs WHERE job_id = :job-id

-- :name delete-step-jobs :! :n
DELETE FROM wf.jobs WHERE step_id = :step-id

-- :name delete-step-subscriptions :! :n
DELETE FROM wf.subscriptions WHERE step_id = :step-id

-- :name delete-run-jobs :! :n
DELETE FROM wf.jobs WHERE run_id = :run-id

-- :name delete-run-subscriptions :! :n
DELETE FROM wf.subscriptions WHERE run_id = :run-id

-- :name insert-subscription :! :n
INSERT INTO wf.subscriptions (subscription_id, kind, name, definition_id, run_id, root_id, step_id,
                              process_step_id, created_at)
VALUES (:subscription-id, :kind, :name, :definition-id, :run-id, :root-id, :step-id,
        (SELECT process_step_id FROM wf.steps WHERE step_id = :step-id), :created-at)

-- :name insert-compensation-subscription :! :n
INSERT INTO wf.subscriptions (subscription_id, kind, definition_id, run_id, root_id,
                              process_step_id, created_at)
VALUES (:subscription-id, 'compensation', :definition-id, :run-id, :root-id, :process-step-id,
        :created-at)

-- :name delete-subscription :! :n
DELETE FROM wf.subscriptions WHERE subscription_id = :subscription-id

-- :name insert-start-subscription :! :n
INSERT INTO wf.subscriptions (subscription_id, kind, name, definition_id, process_step_id, created_at)
VALUES (:subscription-id, :kind, :name, :definition-id, :process-step-id, :created-at)

-- :name delete-start-subscriptions :! :n
DELETE FROM wf.subscriptions WHERE definition_id = :definition-id AND run_id IS NULL

-- :name insert-decision :! :n
INSERT INTO wf.decisions (period, decision_id, parent_id, run_id, root_id, definition_id,
                          step_id, process_step_id, stream_id, seq, user_id, evaluated_at, removal_at)
VALUES (:period, :decision-id, :parent-id, :run-id, :root-id, :definition-id,
        :step-id, :process-step-id, :stream-id, :seq, :user-id, :evaluated-at, :removal-at)

-- :name set-definition-time-to-live :! :n
UPDATE wf.definitions SET time_to_live = :time-to-live WHERE definition_id = :definition-id

-- :name delete-decisions-by-seqs :! :n
DELETE FROM wf.decisions WHERE stream_id = :stream-id AND seq IN (:v*:seqs)

-- :name select-events-by-seqs :? :*
SELECT seq, type, version, CAST(data AS varchar) AS data
FROM wf.events WHERE stream_id = :stream-id AND seq IN (:v*:seqs)

-- Deleting one run's derived rows, in dependency order.

-- :name delete-run-participants :! :n
DELETE FROM wf.participants WHERE task_id IN (SELECT task_id FROM wf.tasks WHERE run_id = :run-id)

-- :name delete-run-tasks :! :n
DELETE FROM wf.tasks WHERE run_id = :run-id

-- :name delete-run-steps :! :n
DELETE FROM wf.steps WHERE run_id = :run-id

-- :name delete-run-variables :! :n
DELETE FROM wf.variables WHERE run_id = :run-id

-- :name delete-run-incidents :! :n
DELETE FROM wf.incidents
WHERE (run_id = :run-id AND root_incident_id = incident_id)
   OR root_incident_id IN (SELECT incident_id FROM wf.incidents WHERE run_id = :run-id)

-- :name delete-run-decisions :! :n
DELETE FROM wf.decisions WHERE run_id = :run-id

-- :name delete-run-notes :! :n
DELETE FROM wf.notes
WHERE run_id = :run-id OR task_id IN (SELECT task_id FROM wf.tasks WHERE run_id = :run-id)

-- :name delete-run-row :! :n
DELETE FROM wf.runs WHERE run_id = :run-id

-- :name delete-task-stream-participants :! :n
DELETE FROM wf.participants WHERE task_id = :stream-id

-- :name delete-task-stream-task :! :n
DELETE FROM wf.tasks WHERE task_id = :stream-id

-- :name delete-task-stream-variables :! :n
DELETE FROM wf.variables WHERE task_id = :stream-id AND run_id IS NULL

-- :name delete-task-stream-notes :! :n
DELETE FROM wf.notes WHERE task_id = :stream-id

-- :name delete-decision-stream :! :n
DELETE FROM wf.decisions WHERE stream_id = :stream-id

-- Whole-table clears for a full rebuild.

-- :name clear-notes :! :n
DELETE FROM wf.notes

-- :name clear-participants :! :n
DELETE FROM wf.participants

-- :name clear-tasks :! :n
DELETE FROM wf.tasks

-- :name clear-steps :! :n
DELETE FROM wf.steps

-- :name clear-variables :! :n
DELETE FROM wf.variables

-- :name clear-incidents :! :n
DELETE FROM wf.incidents

-- :name clear-decisions :! :n
DELETE FROM wf.decisions

-- :name clear-job-definitions :! :n
DELETE FROM wf.job_definitions
WHERE definition_id IN (SELECT stream_id FROM wf.events WHERE stream_kind = 'definition')

-- :name clear-jobs :! :n
DELETE FROM wf.jobs

-- :name clear-subscriptions :! :n
DELETE FROM wf.subscriptions

-- :name clear-runs :! :n
DELETE FROM wf.runs

-- Only rows that have events: definitions and deployments may also be written by hand or import.

-- :name clear-definitions :! :n
DELETE FROM wf.definitions
WHERE definition_id IN (SELECT stream_id FROM wf.events WHERE stream_kind = 'definition')

-- :name clear-deployments :! :n
DELETE FROM wf.deployments
WHERE deployment_id IN (SELECT stream_id FROM wf.events WHERE stream_kind = 'deployment')

-- :name update-deployment :! :n
UPDATE wf.deployments SET name = :name, source = :source, created_at = :created-at
WHERE deployment_id = :deployment-id

-- :name insert-deployment :! :n
INSERT INTO wf.deployments (deployment_id, tenant_id, name, source, created_at)
VALUES (:deployment-id, NULL, :name, :source, :created-at)

-- :name delete-deployment :! :n
DELETE FROM wf.deployments WHERE deployment_id = :deployment-id

-- :name update-definition :! :n
UPDATE wf.definitions SET kind = :kind, model_key = :model-key, version = :version,
  version_tag = :version-tag, name = :name, category = :category, deployment_id = :deployment-id,
  file_id = :file-id, parent_id = :parent-id, suspended = :suspended, startable = :startable,
  hidden = false, time_to_live = :time-to-live
WHERE definition_id = :definition-id

-- :name insert-definition :! :n
INSERT INTO wf.definitions (definition_id, kind, tenant_id, model_key, version, version_tag, name,
  category, deployment_id, file_id, parent_id, suspended, startable, hidden, time_to_live)
VALUES (:definition-id, :kind, NULL, :model-key, :version, :version-tag, :name, :category,
  :deployment-id, :file-id, :parent-id, :suspended, :startable, false, :time-to-live)

-- :name set-definition-suspended :! :n
UPDATE wf.definitions SET suspended = :suspended WHERE definition_id = :definition-id

-- :name hide-definition :! :n
UPDATE wf.definitions SET hidden = true WHERE definition_id = :definition-id

-- Reading events for rebuild.

-- :name select-streams :? :*
SELECT stream_kind, stream_id, MIN(event_id) AS first_event
FROM wf.events GROUP BY stream_kind, stream_id ORDER BY first_event

-- :name select-root-streams :? :*
SELECT stream_kind, stream_id, MIN(event_id) AS first_event
FROM wf.events WHERE root_id = :root-id GROUP BY stream_kind, stream_id ORDER BY first_event

-- :name select-one-stream :? :*
SELECT stream_kind, stream_id, MIN(event_id) AS first_event
FROM wf.events WHERE stream_id = :stream-id GROUP BY stream_kind, stream_id

-- :name select-stream-events :? :*
SELECT period, stream_kind, stream_id, seq, root_id, subject_id, type, version, at, actor, op_id,
       CAST(data AS varchar) AS data
FROM wf.events WHERE stream_id = :stream-id ORDER BY seq

-- :name select-deletion-events :? :*
SELECT stream_id AS event_stream_id, seq, version, CAST(data AS varchar) AS data
FROM wf.events WHERE type = 'history/deleted' AND data IS NOT NULL ORDER BY event_id

-- :name select-child-starts :? :*
SELECT period, stream_kind, stream_id, seq, root_id, subject_id, type, version, at, actor, op_id,
       CAST(data AS varchar) AS data
FROM wf.events WHERE root_id = :root-id AND type = 'run/started' AND data IS NOT NULL

-- Identity and access (wf.service.identity). password_hash, failed_logins and locked_until are
-- not derived: only the service and rebuild write them.

-- :name update-identity :! :n
UPDATE wf.identities SET stream_id = :stream-id, name = :name, type = :type,
  first_name = :first-name, last_name = :last-name, email = :email, revision = :revision
WHERE kind = :kind AND identity_id = :identity-id

-- :name insert-identity :! :n
INSERT INTO wf.identities (kind, identity_id, stream_id, name, type, first_name, last_name, email,
  revision)
VALUES (:kind, :identity-id, :stream-id, :name, :type, :first-name, :last-name, :email, :revision)

-- :name set-identity-revision :! :n
UPDATE wf.identities SET revision = :revision WHERE kind = :kind AND identity_id = :identity-id

-- :name delete-identity :! :n
DELETE FROM wf.identities WHERE kind = :kind AND identity_id = :identity-id

-- :name delete-membership :! :n
DELETE FROM wf.memberships WHERE user_id = :user-id AND group_id = :group-id

-- :name insert-membership :! :n
INSERT INTO wf.memberships (user_id, group_id) VALUES (:user-id, :group-id)

-- :name update-rule :! :n
UPDATE wf.access_rules SET effect = :effect, user_id = :user-id, group_id = :group-id,
  resource_type = :resource-type, resource_id = :resource-id, resource_uuid = :resource-uuid,
  permissions = :permissions
WHERE access_rule_id = :access-rule-id

-- :name insert-rule :! :n
INSERT INTO wf.access_rules (access_rule_id, effect, user_id, group_id, resource_type,
  resource_id, resource_uuid, permissions)
VALUES (:access-rule-id, :effect, :user-id, :group-id, :resource-type, :resource-id,
  :resource-uuid, :permissions)

-- :name delete-rule :! :n
DELETE FROM wf.access_rules WHERE access_rule_id = :access-rule-id

-- :name delete-filter :! :n
DELETE FROM wf.filters WHERE filter_id = :filter-id

-- :name clear-filters :! :n
DELETE FROM wf.filters

-- :name select-filter :? :1
SELECT filter_id, resource_type, name, owner,
  CAST(query AS VARCHAR) AS query, CAST(properties AS VARCHAR) AS properties
FROM wf.filters WHERE filter_id = :filter-id

-- :name delete-stream-memberships :! :n
DELETE FROM wf.memberships WHERE user_id IN
  (SELECT identity_id FROM wf.identities WHERE kind = 'user' AND stream_id = :stream-id)

-- :name delete-stream-identity :! :n
DELETE FROM wf.identities WHERE stream_id = :stream-id

-- :name clear-memberships :! :n
DELETE FROM wf.memberships

-- :name clear-access-rules :! :n
DELETE FROM wf.access_rules

-- :name select-identity-secrets :? :*
SELECT kind, identity_id, password_hash, failed_logins, locked_until
FROM wf.identities WHERE stream_id = :stream-id

-- :name restore-identity-secrets :! :n
UPDATE wf.identities SET password_hash = :password-hash, failed_logins = :failed-logins,
  locked_until = :locked-until
WHERE kind = :kind AND identity_id = :identity-id

-- :name select-identity :? :1
SELECT kind, identity_id, name, type, first_name, last_name, email, password_hash, failed_logins,
  locked_until, revision
FROM wf.identities WHERE kind = :kind AND identity_id = :identity-id

-- :name set-password-hash :! :n
UPDATE wf.identities SET password_hash = :password-hash
WHERE kind = 'user' AND identity_id = :identity-id

-- :name replace-password-hash :! :n
UPDATE wf.identities SET password_hash = :password-hash
WHERE kind = 'user' AND identity_id = :identity-id AND password_hash = :old

-- :name record-failed-login :! :n
UPDATE wf.identities SET failed_logins = failed_logins + 1, locked_until = :locked-until
WHERE kind = 'user' AND identity_id = :identity-id

-- :name reset-failed-logins :! :n
UPDATE wf.identities SET failed_logins = 0, locked_until = NULL
WHERE kind = 'user' AND identity_id = :identity-id

-- :name select-membership :? :1
SELECT user_id FROM wf.memberships WHERE user_id = :user-id AND group_id = :group-id

-- :name select-user-groups :? :*
SELECT group_id FROM wf.memberships WHERE user_id = :user-id ORDER BY group_id

-- :name select-group-members :? :*
SELECT user_id FROM wf.memberships WHERE group_id = :group-id ORDER BY user_id

-- :name select-rule :? :1
SELECT access_rule_id, effect, user_id, group_id, resource_type, resource_id, permissions
FROM wf.access_rules WHERE access_rule_id = :access-rule-id

-- :name select-rules :? :*
SELECT access_rule_id, effect, user_id, group_id, resource_type, resource_id, permissions
FROM wf.access_rules
WHERE effect = 'global' OR user_id = :user-id OR group_id IN (:v*:group-ids)
ORDER BY access_rule_id

-- :name select-same-rule :? :1
SELECT access_rule_id FROM wf.access_rules
WHERE effect = :effect AND resource_type = :resource-type AND resource_id = :resource-id
  AND (user_id = :user-id OR group_id = :group-id)

-- :name select-resource-rules :? :*
SELECT access_rule_id FROM wf.access_rules
WHERE resource_type = :resource-type AND resource_id = :resource-id

-- :name select-any-identity-event :? :1
SELECT event_id FROM wf.events WHERE stream_kind IN ('identity', 'access-rule') LIMIT 1

-- :name count-locked-jobs :? :1
SELECT COUNT(*) AS n FROM wf.jobs WHERE lock_until > :now
