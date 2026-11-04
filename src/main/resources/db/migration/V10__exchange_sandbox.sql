-- A bounded, segregated SIMULATED exchange. No account references or money cross into the main ledger.
CREATE TABLE lab_exchange_session (
    session_id UUID PRIMARY KEY,
    token_hash VARCHAR(64) NOT NULL,
    state VARCHAR(20) NOT NULL DEFAULT 'NEW' CHECK (state IN ('NEW','OPEN','VERIFIED')),
    delivery_paused BOOLEAN NOT NULL DEFAULT FALSE,
    frozen BOOLEAN NOT NULL DEFAULT FALSE,
    lose_response_armed BOOLEAN NOT NULL DEFAULT FALSE,
    reference_price NUMERIC(28,8) NOT NULL DEFAULT 100 CHECK (reference_price > 0),
    reference_at TIMESTAMPTZ,
    mark_price NUMERIC(28,8) NOT NULL DEFAULT 100 CHECK (mark_price > 0),
    revision BIGINT NOT NULL DEFAULT 0,
    sequence BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    expires_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp() + INTERVAL '24 hours'
);
CREATE TABLE lab_exchange_account (
    account_id UUID PRIMARY KEY,
    session_id UUID NOT NULL REFERENCES lab_exchange_session(session_id),
    actor VARCHAR(20) NOT NULL CHECK (actor IN ('USER','MAKER','TREASURY','SINK')),
    asset VARCHAR(10) NOT NULL CHECK (asset IN ('BTC','USDT')),
    opening_balance NUMERIC(28,8) NOT NULL CHECK (opening_balance >= 0),
    balance NUMERIC(28,8) NOT NULL CHECK (balance >= 0),
    reserved NUMERIC(28,8) NOT NULL DEFAULT 0 CHECK (reserved >= 0),
    pending NUMERIC(28,8) NOT NULL DEFAULT 0 CHECK (pending >= 0),
    position_margin NUMERIC(28,8) NOT NULL DEFAULT 0 CHECK (position_margin >= 0),
    UNIQUE(session_id,actor,asset), UNIQUE(session_id,account_id),
    CHECK (balance >= reserved + pending + position_margin)
);
CREATE TABLE lab_exchange_order (
    order_id UUID PRIMARY KEY,
    session_id UUID NOT NULL REFERENCES lab_exchange_session(session_id),
    command_id UUID NOT NULL,
    actor VARCHAR(20) NOT NULL CHECK (actor IN ('USER','MAKER')),
    market VARCHAR(10) NOT NULL CHECK (market IN ('SPOT','PERP')),
    side VARCHAR(10) NOT NULL CHECK (side IN ('BUY','SELL')),
    price NUMERIC(28,8) NOT NULL CHECK (price > 0),
    quantity NUMERIC(28,8) NOT NULL CHECK (quantity > 0),
    filled NUMERIC(28,8) NOT NULL DEFAULT 0 CHECK (filled >= 0),
    remaining NUMERIC(28,8) NOT NULL CHECK (remaining >= 0),
    reserved NUMERIC(28,8) NOT NULL CHECK (reserved >= 0),
    reserve_per_unit NUMERIC(28,8) NOT NULL CHECK (reserve_per_unit >= 0),
    reduce_only BOOLEAN NOT NULL DEFAULT FALSE,
    status VARCHAR(30) NOT NULL CHECK (status IN ('OPEN','PARTIALLY_FILLED','FILLED','CANCELED')),
    sequence BIGINT NOT NULL,
    UNIQUE(session_id,order_id), UNIQUE(session_id,sequence),
    CHECK (filled + remaining <= quantity),
    CHECK (market='PERP' OR reduce_only=FALSE)
);
CREATE INDEX lab_exchange_book ON lab_exchange_order(session_id,market,side,price,sequence)
    WHERE status IN ('OPEN','PARTIALLY_FILLED');
CREATE TABLE lab_exchange_delivery (
    delivery_id UUID PRIMARY KEY,
    session_id UUID NOT NULL REFERENCES lab_exchange_session(session_id),
    kind VARCHAR(20) NOT NULL CHECK (kind IN ('DEPOSIT','WITHDRAW','SPOT','PERP')),
    debit_actor VARCHAR(20) NOT NULL,
    credit_actor VARCHAR(20) NOT NULL,
    amount NUMERIC(28,8) NOT NULL CHECK (amount >= 0),
    quantity NUMERIC(28,8) NOT NULL CHECK (quantity >= 0),
    price NUMERIC(28,8) NOT NULL CHECK (price >= 0),
    buy_budget NUMERIC(28,8) NOT NULL CHECK (buy_budget >= 0),
    sell_budget NUMERIC(28,8) NOT NULL CHECK (sell_budget >= 0),
    reduce_only BOOLEAN NOT NULL DEFAULT FALSE,
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','HELD','SETTLED')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    duplicate_count INTEGER NOT NULL DEFAULT 0 CHECK (duplicate_count >= 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    settled_at TIMESTAMPTZ,
    UNIQUE(session_id,delivery_id),
    CHECK ((status='SETTLED')=(settled_at IS NOT NULL))
);
CREATE TABLE lab_exchange_trade (
    trade_id UUID PRIMARY KEY,
    session_id UUID NOT NULL REFERENCES lab_exchange_session(session_id),
    market VARCHAR(10) NOT NULL CHECK (market IN ('SPOT','PERP')),
    buy_order_id UUID NOT NULL,
    sell_order_id UUID NOT NULL,
    price NUMERIC(28,8) NOT NULL CHECK (price > 0),
    quantity NUMERIC(28,8) NOT NULL CHECK (quantity > 0),
    notional NUMERIC(28,8) NOT NULL CHECK (notional > 0),
    sequence BIGINT NOT NULL,
    delivery_id UUID NOT NULL UNIQUE,
    UNIQUE(session_id,sequence),
    FOREIGN KEY(session_id,buy_order_id) REFERENCES lab_exchange_order(session_id,order_id),
    FOREIGN KEY(session_id,sell_order_id) REFERENCES lab_exchange_order(session_id,order_id),
    FOREIGN KEY(session_id,delivery_id) REFERENCES lab_exchange_delivery(session_id,delivery_id)
);
CREATE TABLE lab_exchange_position (
    session_id UUID NOT NULL REFERENCES lab_exchange_session(session_id),
    actor VARCHAR(20) NOT NULL CHECK (actor IN ('USER','MAKER')),
    quantity NUMERIC(28,8) NOT NULL DEFAULT 0,
    entry_price NUMERIC(28,8) NOT NULL DEFAULT 0 CHECK (entry_price >= 0),
    margin NUMERIC(28,8) NOT NULL DEFAULT 0 CHECK (margin >= 0),
    realized_pnl NUMERIC(28,8) NOT NULL DEFAULT 0,
    PRIMARY KEY(session_id,actor),
    CHECK ((quantity=0 AND margin=0 AND entry_price=0) OR (quantity<>0 AND entry_price>0))
);
CREATE TABLE lab_exchange_command (
    session_id UUID NOT NULL REFERENCES lab_exchange_session(session_id),
    command_id UUID NOT NULL,
    type VARCHAR(40) NOT NULL,
    request TEXT NOT NULL,
    status VARCHAR(20) NOT NULL CHECK (status IN ('APPLIED','ACCEPTED','REJECTED')),
    reason VARCHAR(500) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(session_id,command_id)
);
CREATE TABLE lab_exchange_event (
    event_id UUID PRIMARY KEY,
    session_id UUID NOT NULL REFERENCES lab_exchange_session(session_id),
    sequence BIGINT NOT NULL,
    type VARCHAR(50) NOT NULL,
    detail VARCHAR(500) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE(session_id,sequence)
);
CREATE TABLE lab_exchange_ledger (
    entry_id UUID PRIMARY KEY,
    session_id UUID NOT NULL REFERENCES lab_exchange_session(session_id),
    delivery_id UUID,
    account_id UUID NOT NULL,
    actor VARCHAR(20) NOT NULL,
    asset VARCHAR(10) NOT NULL,
    delta NUMERIC(28,8) NOT NULL,
    balance_after NUMERIC(28,8) NOT NULL CHECK (balance_after >= 0),
    reason VARCHAR(50) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY(session_id,account_id) REFERENCES lab_exchange_account(session_id,account_id),
    FOREIGN KEY(session_id,delivery_id) REFERENCES lab_exchange_delivery(session_id,delivery_id),
    UNIQUE(delivery_id,account_id,reason)
);
CREATE INDEX lab_exchange_ledger_account ON lab_exchange_ledger(session_id,account_id);
CREATE TABLE lab_exchange_inbox (
    session_id UUID NOT NULL REFERENCES lab_exchange_session(session_id),
    message_id VARCHAR(100) NOT NULL,
    delivery_id UUID NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(session_id,message_id),
    FOREIGN KEY(session_id,delivery_id) REFERENCES lab_exchange_delivery(session_id,delivery_id)
);
CREATE TABLE lab_exchange_response_loss (
    session_id UUID NOT NULL,
    command_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(session_id,command_id),
    FOREIGN KEY(session_id,command_id) REFERENCES lab_exchange_command(session_id,command_id)
);
CREATE FUNCTION reject_exchange_sandbox_history_mutation() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'simulated exchange history is append-only';
END;
$$;
CREATE TRIGGER lab_exchange_ledger_immutable BEFORE UPDATE OR DELETE ON lab_exchange_ledger
    FOR EACH ROW EXECUTE FUNCTION reject_exchange_sandbox_history_mutation();
CREATE TRIGGER lab_exchange_trade_immutable BEFORE UPDATE OR DELETE ON lab_exchange_trade
    FOR EACH ROW EXECUTE FUNCTION reject_exchange_sandbox_history_mutation();
CREATE TRIGGER lab_exchange_command_immutable BEFORE UPDATE OR DELETE ON lab_exchange_command
    FOR EACH ROW EXECUTE FUNCTION reject_exchange_sandbox_history_mutation();
CREATE TRIGGER lab_exchange_event_immutable BEFORE UPDATE OR DELETE ON lab_exchange_event
    FOR EACH ROW EXECUTE FUNCTION reject_exchange_sandbox_history_mutation();
CREATE TRIGGER lab_exchange_inbox_immutable BEFORE UPDATE OR DELETE ON lab_exchange_inbox
    FOR EACH ROW EXECUTE FUNCTION reject_exchange_sandbox_history_mutation();
CREATE TRIGGER lab_exchange_response_loss_immutable BEFORE UPDATE OR DELETE ON lab_exchange_response_loss
    FOR EACH ROW EXECUTE FUNCTION reject_exchange_sandbox_history_mutation();
CREATE FUNCTION protect_exchange_sandbox_delivery() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='DELETE' OR (OLD.status='SETTLED' AND NEW.status<>'SETTLED') OR
      (to_jsonb(NEW)-'status'-'attempts'-'duplicate_count'-'settled_at') IS DISTINCT FROM
      (to_jsonb(OLD)-'status'-'attempts'-'duplicate_count'-'settled_at') THEN
        RAISE EXCEPTION 'simulated delivery facts and settled result cannot be changed';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER lab_exchange_delivery_facts BEFORE UPDATE OR DELETE ON lab_exchange_delivery
    FOR EACH ROW EXECUTE FUNCTION protect_exchange_sandbox_delivery();
