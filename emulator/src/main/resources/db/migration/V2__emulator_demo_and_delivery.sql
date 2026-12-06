ALTER TABLE operations
    ADD COLUMN demo_fail_execution boolean NOT NULL DEFAULT false,
    ADD COLUMN delay_notification boolean NOT NULL DEFAULT false,
    ADD COLUMN repeat_notification boolean NOT NULL DEFAULT false;

ALTER TABLE operation_notifications
    ADD COLUMN repeat_after_delivery boolean NOT NULL DEFAULT false,
    ADD COLUMN last_outcome text;

CREATE INDEX operation_notifications_expired_idx ON operation_notifications (recover_after, operation_id)
    WHERE recover_after IS NOT NULL;
