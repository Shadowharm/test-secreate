CREATE TABLE tasks (
    task_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    owner_id text NOT NULL,
    idempotency_key uuid NOT NULL,
    operation_id uuid NOT NULL,
    warehouse_code text NOT NULL,
    batch_code text NOT NULL,
    expected_quantity integer NOT NULL,
    actual_quantity integer NOT NULL,
    confirmed_state text NOT NULL DEFAULT 'PENDING',
    confirmed_state_version smallint,
    revision bigint NOT NULL DEFAULT 1,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT tasks_owner_idempotency_key UNIQUE (owner_id, idempotency_key),
    CONSTRAINT tasks_operation_id_key UNIQUE (operation_id),
    CONSTRAINT tasks_owner_check CHECK (owner_id ~ '[^[:space:]]'),
    CONSTRAINT tasks_inputs_check CHECK (
        warehouse_code ~ '^WH-[0-9]{2}$'
        AND batch_code ~ '^[A-Z0-9-]{3,20}$'
        AND expected_quantity BETWEEN 1 AND 1000000
        AND actual_quantity BETWEEN 0 AND 1000000
    ),
    CONSTRAINT tasks_state_version_check CHECK (
        (confirmed_state = 'PENDING' AND confirmed_state_version IS NULL)
        OR (
            confirmed_state_version IS NOT NULL AND (
                (confirmed_state = 'ACCEPTED' AND confirmed_state_version = 1)
                OR (confirmed_state IN ('COMPLETED', 'REJECTED', 'FAILED') AND confirmed_state_version = 2)
            )
        )
    ),
    CONSTRAINT tasks_revision_check CHECK (revision > 0)
);

CREATE TABLE task_work (
    task_id bigint PRIMARY KEY REFERENCES tasks (task_id),
    next_attempt_at timestamptz,
    series_no integer NOT NULL DEFAULT 1,
    attempts_started smallint NOT NULL DEFAULT 0,
    series_stopped_at timestamptz,
    delivery_blocked boolean NOT NULL DEFAULT false,
    auto_reconcile_at timestamptz,
    auto_reconcile_started_at timestamptz,
    CONSTRAINT task_work_series_check CHECK (series_no > 0 AND attempts_started BETWEEN 0 AND 6),
    CONSTRAINT task_work_delivery_schedule_check CHECK (
        next_attempt_at IS NULL
        OR (NOT delivery_blocked AND series_stopped_at IS NULL AND attempts_started < 6)
    ),
    CONSTRAINT task_work_auto_reconcile_schedule_check CHECK (
        auto_reconcile_at IS NULL OR auto_reconcile_started_at IS NULL
    )
);

CREATE TABLE delivery_attempts (
    attempt_id uuid PRIMARY KEY,
    task_id bigint NOT NULL REFERENCES tasks (task_id),
    series_no integer NOT NULL,
    attempt_no smallint NOT NULL,
    started_at timestamptz NOT NULL DEFAULT now(),
    recover_after timestamptz NOT NULL,
    finished_at timestamptz,
    outcome text,
    reason_code text,
    CONSTRAINT delivery_attempts_series_number_key UNIQUE (task_id, series_no, attempt_no),
    CONSTRAINT delivery_attempts_number_check CHECK (series_no > 0 AND attempt_no BETWEEN 1 AND 6),
    CONSTRAINT delivery_attempts_recovery_check CHECK (recover_after > started_at),
    CONSTRAINT delivery_attempts_outcome_check CHECK (
        (finished_at IS NULL AND outcome IS NULL AND reason_code IS NULL)
        OR (
            finished_at IS NOT NULL AND outcome IS NOT NULL
            AND outcome IN ('CONFIRMED', 'TEMPORARY_FAILURE', 'PERMANENT_ERROR', 'UNKNOWN')
        )
    )
);

CREATE TABLE external_states (
    task_id bigint NOT NULL REFERENCES tasks (task_id),
    state_version smallint NOT NULL,
    state text NOT NULL,
    snapshot jsonb NOT NULL,
    source text NOT NULL,
    occurred_at timestamptz NOT NULL,
    observed_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (task_id, state_version),
    CONSTRAINT external_states_version_check CHECK (
        (state = 'ACCEPTED' AND state_version = 1)
        OR (state IN ('COMPLETED', 'REJECTED', 'FAILED') AND state_version = 2)
    ),
    CONSTRAINT external_states_snapshot_check CHECK (jsonb_typeof(snapshot) = 'object')
);

CREATE TABLE task_results (
    task_id bigint PRIMARY KEY REFERENCES tasks (task_id),
    kind text NOT NULL,
    difference_quantity integer NOT NULL,
    executed_at timestamptz NOT NULL,
    CONSTRAINT task_results_difference_check CHECK (
        (kind = 'MATCHED' AND difference_quantity = 0)
        OR (kind IN ('SHORTAGE', 'SURPLUS') AND difference_quantity BETWEEN 1 AND 1000000)
    )
);

CREATE TABLE incidents (
    incident_id uuid PRIMARY KEY,
    task_id bigint REFERENCES tasks (task_id),
    problem_key text NOT NULL,
    kind text NOT NULL,
    status text NOT NULL DEFAULT 'OPEN',
    source text NOT NULL,
    reason_code text NOT NULL,
    message text NOT NULL,
    opened_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    closed_at timestamptz,
    closed_by_type text,
    closed_by_id text,
    closure_reason text,
    CONSTRAINT incidents_kind_check CHECK (
        kind IN ('DELIVERY', 'RESULT_TIMEOUT', 'EXTERNAL_FAILURE', 'INVALID_MESSAGE', 'DISCREPANCY')
        AND (task_id IS NOT NULL OR kind = 'INVALID_MESSAGE')
    ),
    CONSTRAINT incidents_closure_check CHECK (
        (
            status = 'OPEN' AND closed_at IS NULL AND closed_by_type IS NULL
            AND closed_by_id IS NULL AND closure_reason IS NULL
        )
        OR (
            status = 'CLOSED' AND closed_at IS NOT NULL AND closed_by_type IS NOT NULL
            AND closure_reason IS NOT NULL AND closure_reason ~ '[^[:space:]]'
            AND (
                (closed_by_type = 'SYSTEM' AND closed_by_id IS NULL)
                OR (closed_by_type = 'USER' AND closed_by_id IS NOT NULL AND closed_by_id ~ '[^[:space:]]')
            )
        )
    )
);

CREATE TABLE message_diagnostics (
    diagnostic_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    defect_key text NOT NULL,
    incident_id uuid NOT NULL REFERENCES incidents (incident_id),
    source text NOT NULL,
    reason_code text NOT NULL,
    operation_id uuid,
    state_version integer,
    details jsonb NOT NULL,
    observed_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT message_diagnostics_defect_key UNIQUE (defect_key),
    CONSTRAINT message_diagnostics_details_check CHECK (jsonb_typeof(details) = 'object')
);

CREATE TABLE reconciliations (
    reconciliation_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    task_id bigint NOT NULL REFERENCES tasks (task_id),
    trigger_type text NOT NULL,
    actor_id text,
    started_at timestamptz NOT NULL DEFAULT now(),
    recover_after timestamptz NOT NULL,
    before_state jsonb,
    checked_at timestamptz,
    outcome text,
    after_state jsonb,
    external jsonb,
    message text,
    CONSTRAINT reconciliations_actor_check CHECK (
        (trigger_type = 'AUTO' AND actor_id IS NULL)
        OR (trigger_type = 'MANUAL' AND actor_id IS NOT NULL AND actor_id ~ '[^[:space:]]')
    ),
    CONSTRAINT reconciliations_recovery_check CHECK (recover_after > started_at),
    CONSTRAINT reconciliations_result_check CHECK (
        (
            checked_at IS NULL AND outcome IS NULL
            AND after_state IS NULL AND external IS NULL AND message IS NULL
        )
        OR (
            checked_at IS NOT NULL AND outcome IS NOT NULL AND outcome IN (
                'MATCH', 'APPLIED', 'NOT_FOUND', 'STALE', 'MISMATCH', 'UNAVAILABLE', 'INVALID_RESPONSE'
            )
            AND external IS NOT NULL AND jsonb_typeof(external) = 'object' AND message IS NOT NULL
        )
    ),
    CONSTRAINT reconciliations_snapshots_check CHECK (
        (before_state IS NULL OR jsonb_typeof(before_state) = 'object')
        AND (after_state IS NULL OR jsonb_typeof(after_state) = 'object')
    )
);

CREATE TABLE operation_history (
    sequence bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    task_id bigint NOT NULL REFERENCES tasks (task_id),
    type text NOT NULL,
    occurred_at timestamptz NOT NULL DEFAULT now(),
    actor_type text NOT NULL,
    actor_id text,
    source text,
    message text NOT NULL,
    attempt_id uuid REFERENCES delivery_attempts (attempt_id),
    incident_id uuid REFERENCES incidents (incident_id),
    diagnostic_id bigint REFERENCES message_diagnostics (diagnostic_id),
    reconciliation_id bigint REFERENCES reconciliations (reconciliation_id),
    state_version integer,
    reason_code text,
    CONSTRAINT operation_history_actor_check CHECK (
        (actor_type = 'SYSTEM' AND actor_id IS NULL)
        OR (actor_type = 'USER' AND actor_id IS NOT NULL AND actor_id ~ '[^[:space:]]')
    )
);

CREATE INDEX tasks_owner_registry_idx ON tasks (owner_id, created_at DESC, task_id DESC);
CREATE INDEX task_results_report_idx ON task_results (executed_at DESC, task_id DESC);
CREATE INDEX task_work_due_delivery_idx ON task_work (next_attempt_at, task_id)
    WHERE next_attempt_at IS NOT NULL;
CREATE INDEX task_work_due_reconcile_idx ON task_work (auto_reconcile_at, task_id)
    WHERE auto_reconcile_at IS NOT NULL;
CREATE UNIQUE INDEX delivery_attempts_one_active_idx ON delivery_attempts (task_id)
    WHERE finished_at IS NULL;
CREATE INDEX delivery_attempts_recovery_idx ON delivery_attempts (recover_after, task_id)
    WHERE finished_at IS NULL;
CREATE UNIQUE INDEX incidents_open_problem_idx ON incidents (problem_key)
    WHERE status = 'OPEN';
CREATE INDEX incidents_queue_idx ON incidents (status, opened_at DESC, incident_id DESC);
CREATE INDEX incidents_task_status_idx ON incidents (task_id, status);
CREATE UNIQUE INDEX reconciliations_one_auto_idx ON reconciliations (task_id)
    WHERE trigger_type = 'AUTO';
CREATE INDEX reconciliations_latest_idx ON reconciliations (task_id, checked_at DESC, reconciliation_id DESC)
    WHERE checked_at IS NOT NULL;
CREATE INDEX operation_history_task_sequence_idx ON operation_history (task_id, sequence);
