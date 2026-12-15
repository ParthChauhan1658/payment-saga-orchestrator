-- Demo accounts for the README walkthrough. Run after wallet-service and card-service have started once
-- (they create their own tables). Safe to run again.
INSERT INTO wallet.accounts (id, balance, currency)
VALUES ('11111111-1111-1111-1111-111111111111', 100000, 'inr')
ON CONFLICT (id) DO NOTHING;

INSERT INTO card.accounts (id, balance, currency)
VALUES ('22222222-2222-2222-2222-222222222222', 100000, 'inr')
ON CONFLICT (id) DO NOTHING;
