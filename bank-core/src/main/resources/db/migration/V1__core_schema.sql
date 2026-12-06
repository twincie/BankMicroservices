CREATE TABLE customer (
    id uuid PRIMARY KEY,
    full_name text NOT NULL CHECK (char_length(full_name) BETWEEN 2 AND 80),
    email text NOT NULL UNIQUE CHECK (char_length(email) <= 254 AND email = lower(email)),
    password_hash text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE customer_session (
    token_hash text PRIMARY KEY,
    customer_id uuid NOT NULL REFERENCES customer(id),
    expires_at timestamptz NOT NULL
);
CREATE INDEX customer_session_expiry_idx ON customer_session (expires_at);
CREATE INDEX customer_session_customer_idx ON customer_session (customer_id);

CREATE SEQUENCE customer_account_number START 9000000001 MAXVALUE 9999999999;

CREATE TABLE ledger_account (
    id uuid PRIMARY KEY,
    customer_id uuid UNIQUE REFERENCES customer(id),
    account_number text UNIQUE,
    kind text NOT NULL,
    CHECK (
        (kind = 'CUSTOMER' AND customer_id IS NOT NULL AND account_number IS NOT NULL
            AND account_number ~ '^9[0-9]{9}$')
        OR (kind = 'SANDBOX_CLEARING' AND customer_id IS NULL AND account_number IS NULL)
    )
);
CREATE UNIQUE INDEX one_clearing_account ON ledger_account (kind) WHERE kind = 'SANDBOX_CLEARING';
INSERT INTO ledger_account (id, kind) VALUES ('00000000-0000-0000-0000-000000000001', 'SANDBOX_CLEARING');

-- Each posting is a complete, balanced debit and credit in NGN minor units.
CREATE TABLE journal_posting (
    position bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    reference uuid NOT NULL UNIQUE,
    actor_id uuid NOT NULL REFERENCES customer(id),
    idempotency_key uuid NOT NULL,
    debit_id uuid NOT NULL REFERENCES ledger_account(id),
    credit_id uuid NOT NULL REFERENCES ledger_account(id),
    kind text NOT NULL CHECK (kind IN ('TRANSFER', 'SANDBOX_TOP_UP', 'SANDBOX_WITHDRAWAL', 'PAYSTACK_TOP_UP')),
    amount_minor bigint NOT NULL CHECK (amount_minor BETWEEN 1 AND 100000000),
    posted_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK (debit_id <> credit_id),
    CHECK (
        (kind IN ('SANDBOX_TOP_UP', 'PAYSTACK_TOP_UP') AND debit_id = '00000000-0000-0000-0000-000000000001'
            AND credit_id <> '00000000-0000-0000-0000-000000000001')
        OR (kind = 'SANDBOX_WITHDRAWAL' AND credit_id = '00000000-0000-0000-0000-000000000001'
            AND debit_id <> '00000000-0000-0000-0000-000000000001')
        OR (kind = 'TRANSFER' AND debit_id <> '00000000-0000-0000-0000-000000000001'
            AND credit_id <> '00000000-0000-0000-0000-000000000001')
    )
);
CREATE UNIQUE INDEX journal_request_idx ON journal_posting
    (actor_id, idempotency_key, (kind = 'PAYSTACK_TOP_UP'));
CREATE INDEX journal_debit_idx ON journal_posting (debit_id, position DESC);
CREATE INDEX journal_credit_idx ON journal_posting (credit_id, position DESC);

CREATE FUNCTION reject_journal_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Journal postings are append-only';
END;
$$;

CREATE TRIGGER journal_is_append_only
    BEFORE UPDATE OR DELETE OR TRUNCATE ON journal_posting
    FOR EACH STATEMENT EXECUTE FUNCTION reject_journal_mutation();
