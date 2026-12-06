CREATE TABLE paystack_checkout (
    id uuid PRIMARY KEY,
    reference text NOT NULL UNIQUE CHECK (reference ~ '^fb-[0-9a-f-]{36}$'),
    customer_id uuid NOT NULL REFERENCES customer(id),
    request_key uuid NOT NULL,
    amount_minor bigint NOT NULL CHECK (amount_minor BETWEEN 1 AND 100000000),
    checkout_url text,
    created_at timestamptz NOT NULL DEFAULT now(),
    next_verification_at timestamptz,
    provider_charge_id bigint UNIQUE,
    journal_reference uuid UNIQUE REFERENCES journal_posting(reference),
    UNIQUE (customer_id, request_key),
    CHECK ((journal_reference IS NULL) = (provider_charge_id IS NULL))
);
CREATE INDEX paystack_verification_queue_idx ON paystack_checkout (next_verification_at)
    WHERE journal_reference IS NULL AND next_verification_at IS NOT NULL;
