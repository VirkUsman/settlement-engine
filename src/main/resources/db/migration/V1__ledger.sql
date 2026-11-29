CREATE TABLE accounts (
    id             uuid PRIMARY KEY,
    code           varchar(64)  NOT NULL UNIQUE,
    name           varchar(200) NOT NULL,
    currency       char(3)      NOT NULL,
    normal_side    char(1)      NOT NULL CHECK (normal_side IN ('D', 'C')),
    allow_negative boolean      NOT NULL DEFAULT false,
    balance        bigint       NOT NULL DEFAULT 0,
    version        bigint       NOT NULL DEFAULT 0,
    created_at     timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT balance_non_negative CHECK (allow_negative OR balance >= 0)
);

CREATE TABLE journal_entries (
    id              uuid PRIMARY KEY,
    idempotency_key varchar(128) NOT NULL UNIQUE,
    request_hash    char(64)     NOT NULL,
    description     varchar(500) NOT NULL DEFAULT '',
    reversal_of     uuid UNIQUE REFERENCES journal_entries (id),
    created_at      timestamptz  NOT NULL DEFAULT now()
);

CREATE TABLE postings (
    id         bigserial PRIMARY KEY,
    entry_id   uuid    NOT NULL REFERENCES journal_entries (id),
    account_id uuid    NOT NULL REFERENCES accounts (id),
    side       char(1) NOT NULL CHECK (side IN ('D', 'C')),
    amount     bigint  NOT NULL CHECK (amount > 0),
    line_no    int     NOT NULL
);
CREATE INDEX postings_entry_idx ON postings (entry_id);
CREATE INDEX postings_account_idx ON postings (account_id);

-- Debits must equal credits, checked at COMMIT so lines can be inserted one by one.
CREATE FUNCTION check_entry_balanced() RETURNS trigger AS $$
DECLARE
    v_entry uuid;
    d bigint;
    c bigint;
    n int;
BEGIN
    IF TG_TABLE_NAME = 'postings' THEN v_entry := NEW.entry_id; ELSE v_entry := NEW.id; END IF;
    SELECT COALESCE(SUM(amount) FILTER (WHERE side = 'D'), 0),
           COALESCE(SUM(amount) FILTER (WHERE side = 'C'), 0),
           COUNT(*)
      INTO d, c, n
      FROM postings WHERE entry_id = v_entry;
    IF d <> c OR n < 2 THEN
        RAISE EXCEPTION 'journal entry % is not balanced: debits=% credits=% lines=%', v_entry, d, c, n
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER postings_balanced
    AFTER INSERT ON postings
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_entry_balanced();

CREATE CONSTRAINT TRIGGER entries_have_postings
    AFTER INSERT ON journal_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_entry_balanced();

-- The ledger is append-only. Mistakes are fixed with a reversal entry.
CREATE FUNCTION forbid_mutation() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION '% is append-only, post a reversal entry instead', TG_TABLE_NAME
        USING ERRCODE = '55000';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER journal_entries_append_only
    BEFORE UPDATE OR DELETE ON journal_entries
    FOR EACH ROW EXECUTE FUNCTION forbid_mutation();
CREATE TRIGGER journal_entries_no_truncate
    BEFORE TRUNCATE ON journal_entries
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_mutation();
CREATE TRIGGER postings_append_only
    BEFORE UPDATE OR DELETE ON postings
    FOR EACH ROW EXECUTE FUNCTION forbid_mutation();
CREATE TRIGGER postings_no_truncate
    BEFORE TRUNCATE ON postings
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_mutation();

CREATE TABLE settlement_batches (
    id             uuid PRIMARY KEY,
    currency       char(3)     NOT NULL,
    status         varchar(16) NOT NULL CHECK (status IN ('OPEN', 'SETTLED', 'FAILED')),
    entry_id       uuid REFERENCES journal_entries (id),
    failure_reason text,
    created_at     timestamptz NOT NULL DEFAULT now(),
    settled_at     timestamptz
);

CREATE TABLE obligations (
    id               bigserial PRIMARY KEY,
    batch_id         uuid   NOT NULL REFERENCES settlement_batches (id),
    payer_account_id uuid   NOT NULL REFERENCES accounts (id),
    payee_account_id uuid   NOT NULL REFERENCES accounts (id),
    amount           bigint NOT NULL CHECK (amount > 0),
    CHECK (payer_account_id <> payee_account_id)
);
CREATE INDEX obligations_batch_idx ON obligations (batch_id);
