DO $$
BEGIN
    PERFORM pg_advisory_xact_lock(hashtext('cinemastar_payment_schema_upgrade'));

    IF to_regclass('payment_reconciliation') IS NULL
        AND to_regclass('vnpay_reconciliation') IS NOT NULL THEN
        ALTER TABLE vnpay_reconciliation RENAME TO payment_reconciliation;
    END IF;

    IF to_regclass('payment_reconciliation') IS NOT NULL THEN
        ALTER TABLE payment_reconciliation ADD COLUMN IF NOT EXISTS payment_method varchar(40);
        UPDATE payment_reconciliation r
        SET payment_method = p.payment_method
        FROM payment_transaction p
        WHERE p.id = r.transaction_id AND r.payment_method IS NULL;
    END IF;

    IF to_regclass('payment_refund_outbox') IS NULL
        AND to_regclass('vnpay_refund_outbox') IS NOT NULL THEN
        ALTER TABLE vnpay_refund_outbox RENAME TO payment_refund_outbox;
    END IF;

    IF to_regclass('payment_refund_outbox') IS NOT NULL THEN
        ALTER TABLE payment_refund_outbox ADD COLUMN IF NOT EXISTS payment_method varchar(40);
        UPDATE payment_refund_outbox r
        SET payment_method = p.payment_method
        FROM payment_transaction p
        WHERE p.id = r.payment_transaction_id AND r.payment_method IS NULL;
    END IF;
END;
$$;
@@END@@
