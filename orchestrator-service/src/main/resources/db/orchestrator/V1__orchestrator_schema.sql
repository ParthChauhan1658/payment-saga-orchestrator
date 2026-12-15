CREATE TABLE orders (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    idempotency_key VARCHAR(255) UNIQUE NOT NULL,
    total_amount BIGINT NOT NULL CHECK (total_amount > 0),
    currency CHAR(3) NOT NULL,
    status VARCHAR(20) NOT NULL CHECK (status IN (
        'INITIATED', 'AUTHORIZING', 'AUTHORIZED', 'CAPTURING', 'CAPTURED', 'FAILED', 'COMPENSATING', 'COMPENSATED')),
    created_at TIMESTAMPTZ DEFAULT now(),
    updated_at TIMESTAMPTZ DEFAULT now()
);

CREATE TABLE order_payment_steps (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id UUID NOT NULL REFERENCES orders(id),
    sequence INT NOT NULL CHECK (sequence >= 1),
    payment_method VARCHAR(20) NOT NULL CHECK (payment_method IN ('WALLET', 'CARD')),
    -- The payment method's own account id. Not in the original table design, but the saga has to
    -- remember which account each step charges for as long as the order is unfinished.
    account_id VARCHAR(255) NOT NULL,
    amount BIGINT NOT NULL CHECK (amount > 0),
    status VARCHAR(20) NOT NULL CHECK (status IN ('PENDING', 'AUTHORIZED', 'CAPTURED', 'FAILED', 'VOIDED')),
    external_authorization_id VARCHAR(255),
    created_at TIMESTAMPTZ DEFAULT now(),
    updated_at TIMESTAMPTZ DEFAULT now(),
    UNIQUE (order_id, sequence)
);

CREATE TABLE saga_events (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id UUID NOT NULL REFERENCES orders(id),
    event_type VARCHAR(50) NOT NULL,
    payload JSONB NOT NULL,
    created_at TIMESTAMPTZ DEFAULT now()
);

CREATE INDEX saga_events_order_idx ON saga_events (order_id, created_at);
