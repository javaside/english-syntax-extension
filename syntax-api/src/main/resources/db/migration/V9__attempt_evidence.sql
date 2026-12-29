-- Nullable for historical attempts. Evidence expires with the existing request cascade.
ALTER TABLE quota_attempt
    ADD COLUMN reason text CHECK (reason IN ('SUCCESS','STREAM_REJECTED','CANCELLED','NOT_SENT',
        'AUTH','BALANCE','RATE_LIMIT','REQUEST','PROVIDER','TIMEOUT','TRANSPORT','RESPONSE',
        'MISSING_USAGE','LENGTH','FILTER','OVERFLOW','UNKNOWN')),
    ADD COLUMN fallback_denied text CHECK (fallback_denied IS NULL OR (ordinal=1 AND fallback_denied IN ('ACCESS','POLICY'))),
    ADD COLUMN input_tokens bigint CHECK (input_tokens>=0),
    ADD COLUMN output_tokens bigint CHECK (output_tokens>=0),
    ADD COLUMN hidden_tokens bigint CHECK (hidden_tokens>=0),
    ADD CHECK (num_nonnulls(input_tokens,output_tokens,hidden_tokens) IN (0,3));
CREATE INDEX quota_recent ON quota_attempt(dispatched_at DESC, request_id, ordinal DESC);
