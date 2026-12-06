CREATE TABLE operations (
    operation_id uuid PRIMARY KEY,
    contract_version smallint NOT NULL DEFAULT 1,
    warehouse_code text NOT NULL,
    batch_code text NOT NULL,
    expected_quantity integer NOT NULL,
    actual_quantity integer NOT NULL,
    state text NOT NULL,
    state_version smallint NOT NULL,
    occurred_at timestamptz NOT NULL,
    accepted_at timestamptz,
    execute_at timestamptz,
    rejection_code text,
    rejection_message text,
    CONSTRAINT operations_id_state_key UNIQUE (operation_id, state),
    CONSTRAINT operations_contract_version_check CHECK (contract_version = 1),
    CONSTRAINT operations_inputs_check CHECK (
        warehouse_code ~ '^WH-[0-9]{2}$'
        AND batch_code ~ '^[A-Z0-9-]{3,20}$'
        AND expected_quantity BETWEEN 1 AND 1000000
        AND actual_quantity BETWEEN 0 AND 1000000
    ),
    CONSTRAINT operations_state_check CHECK (
        (
            state = 'ACCEPTED' AND state_version = 1
            AND accepted_at IS NOT NULL AND accepted_at = occurred_at AND execute_at IS NOT NULL
            AND rejection_code IS NULL AND rejection_message IS NULL
        )
        OR (
            state IN ('COMPLETED', 'FAILED') AND state_version = 2
            AND accepted_at IS NOT NULL AND execute_at IS NULL
            AND rejection_code IS NULL AND rejection_message IS NULL
        )
        OR (
            state = 'REJECTED' AND state_version = 2
            AND accepted_at IS NULL AND execute_at IS NULL
            AND rejection_code IS NOT NULL AND rejection_code = 'UNKNOWN_WAREHOUSE'
            AND rejection_message IS NOT NULL AND rejection_message ~ '[^[:space:]]'
        )
    )
);

CREATE TABLE operation_executions (
    operation_id uuid PRIMARY KEY,
    outcome text NOT NULL,
    executed_at timestamptz NOT NULL,
    result_kind text,
    difference_quantity integer,
    failure_code text,
    failure_message text,
    CONSTRAINT operation_executions_operation_state_fk FOREIGN KEY (operation_id, outcome)
        REFERENCES operations (operation_id, state),
    CONSTRAINT operation_executions_outcome_check CHECK (
        (
            outcome = 'COMPLETED' AND result_kind IS NOT NULL AND difference_quantity IS NOT NULL
            AND (
                (result_kind = 'MATCHED' AND difference_quantity = 0)
                OR (result_kind IN ('SHORTAGE', 'SURPLUS') AND difference_quantity BETWEEN 1 AND 1000000)
            )
            AND failure_code IS NULL AND failure_message IS NULL
        )
        OR (
            outcome = 'FAILED' AND result_kind IS NULL AND difference_quantity IS NULL
            AND failure_code IS NOT NULL AND failure_code = 'EXECUTION_FAILED'
            AND failure_message IS NOT NULL AND failure_message ~ '[^[:space:]]'
        )
    )
);

CREATE TABLE operation_receipts (
    receipt_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    operation_id uuid NOT NULL REFERENCES operations (operation_id),
    attempt_id uuid NOT NULL,
    received_at timestamptz NOT NULL DEFAULT now(),
    outcome text NOT NULL,
    CONSTRAINT operation_receipts_outcome_check CHECK (
        outcome IN ('ACCEPTED', 'REJECTED', 'REPLAY', 'PAYLOAD_CONFLICT')
    )
);

CREATE TABLE operation_notifications (
    operation_id uuid PRIMARY KEY REFERENCES operations (operation_id),
    next_attempt_at timestamptz,
    attempts_started smallint NOT NULL DEFAULT 0,
    started_at timestamptz,
    recover_after timestamptz,
    last_finished_at timestamptz,
    stop_reason text,
    CONSTRAINT operation_notifications_attempts_check CHECK (attempts_started BETWEEN 0 AND 3),
    CONSTRAINT operation_notifications_schedule_check CHECK (
        next_attempt_at IS NULL OR (started_at IS NULL AND stop_reason IS NULL AND attempts_started < 3)
    ),
    CONSTRAINT operation_notifications_active_check CHECK (
        (started_at IS NULL AND recover_after IS NULL)
        OR (
            started_at IS NOT NULL AND recover_after IS NOT NULL AND recover_after > started_at
            AND stop_reason IS NULL AND attempts_started > 0
        )
    )
);

CREATE INDEX operations_due_execution_idx ON operations (execute_at, operation_id)
    WHERE execute_at IS NOT NULL;
CREATE INDEX operation_notifications_due_idx ON operation_notifications (next_attempt_at, operation_id)
    WHERE next_attempt_at IS NOT NULL;
CREATE INDEX operation_receipts_history_idx ON operation_receipts (operation_id, receipt_id);
