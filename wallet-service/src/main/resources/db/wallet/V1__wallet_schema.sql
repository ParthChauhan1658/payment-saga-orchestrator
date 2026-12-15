CREATE TABLE accounts (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    -- Funds not currently held. The CHECK is the last line of defence against overdrawing.
    balance BIGINT NOT NULL CHECK (balance >= 0),
    currency CHAR(3) NOT NULL
);

CREATE TABLE authorizations (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    idempotency_key VARCHAR(255) UNIQUE NOT NULL,
    account_id UUID NOT NULL REFERENCES accounts(id),
    amount BIGINT NOT NULL CHECK (amount > 0),
    status VARCHAR(20) NOT NULL CHECK (status IN ('AUTHORIZED', 'CAPTURED', 'VOIDED', 'FAILED')),
    created_at TIMESTAMPTZ DEFAULT now()
);

-- Capture and void carry their own idempotency keys; the authorizations table has room for only the
-- authorize call's. One row per key is what makes a retried capture or void a no-op.
CREATE TABLE authorization_operations (
    idempotency_key VARCHAR(255) PRIMARY KEY,
    authorization_id UUID NOT NULL REFERENCES authorizations(id),
    operation VARCHAR(10) NOT NULL CHECK (operation IN ('CAPTURE', 'VOID')),
    created_at TIMESTAMPTZ DEFAULT now()
);
