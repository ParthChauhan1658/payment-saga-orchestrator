-- SHA-256 of the canonical request body, so that a retry can be told apart from a different request
-- that reuses the key. Orders from before this column get '', which no request hashes to.
ALTER TABLE orders ADD COLUMN request_hash VARCHAR(64) NOT NULL DEFAULT '';
ALTER TABLE orders ALTER COLUMN request_hash DROP DEFAULT;
