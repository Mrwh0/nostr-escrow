CREATE TABLE localpleb.orders (
    order_id text PRIMARY KEY CHECK (order_id ~ '^[0-9a-f]{64}$'),
    status text NOT NULL CHECK (status IN (
        'AWAITING_FUNDING', 'UNCONFIRMED', 'OUTPUT_MISSING', 'FUNDED',
        'FULFILLED', 'RELEASE_REQUESTED', 'BROADCAST', 'COMPLETED',
        'REFUND_REQUESTED', 'REFUND_READY', 'REFUNDED', 'RESOLVED', 'DISPUTED'
    )),
    amount_sat bigint NOT NULL CHECK (amount_sat BETWEEN 1 AND 2100000000000000),
    revision bigint NOT NULL CHECK (revision > 0),
    created_at bigint NOT NULL CHECK (created_at >= 0),
    network text NOT NULL CHECK (network = 'regtest'),
    initiator_npub text NOT NULL CHECK (initiator_npub ~ '^npub1[a-z0-9]{58}$'),
    counterparty_npub text NOT NULL CHECK (counterparty_npub ~ '^npub1[a-z0-9]{58}$'),
    mediator_npub text NOT NULL CHECK (mediator_npub ~ '^npub1[a-z0-9]{58}$'),
    product_event_id text CHECK (product_event_id ~ '^[0-9a-f]{64}$'),
    example_amount boolean NOT NULL,
    escrow_address text NOT NULL CHECK (escrow_address ~ '^bcrt1p[a-z0-9]{58}$'),
    script_pubkey text NOT NULL CHECK (script_pubkey ~ '^5120[0-9a-f]{64}$'),
    delay_blocks integer NOT NULL CHECK (delay_blocks > 0),
    initiator_btc_pubkey text NOT NULL CHECK (initiator_btc_pubkey ~ '^0[23][0-9a-f]{64}$'),
    counterparty_btc_pubkey text NOT NULL CHECK (counterparty_btc_pubkey ~ '^0[23][0-9a-f]{64}$'),
    mediator_btc_pubkey text NOT NULL CHECK (mediator_btc_pubkey ~ '^0[23][0-9a-f]{64}$'),
    funding_txid text CHECK (funding_txid ~ '^[0-9a-f]{64}$'),
    funding_vout integer CHECK (funding_vout >= 0),
    request_wrap_id text NOT NULL CHECK (request_wrap_id ~ '^[0-9a-f]{64}$'),
    encrypted_request_base64 text NOT NULL,
    CHECK ((funding_txid IS NULL) = (funding_vout IS NULL)),
    CHECK (initiator_npub <> counterparty_npub AND initiator_npub <> mediator_npub
           AND counterparty_npub <> mediator_npub)
);

CREATE INDEX orders_status_time ON localpleb.orders (status, created_at DESC);
CREATE INDEX orders_funding ON localpleb.orders (funding_txid, funding_vout)
    WHERE funding_txid IS NOT NULL;

CREATE VIEW localpleb.order_summary AS
SELECT to_timestamp(created_at) AS created, left(order_id, 12) AS order_prefix,
       status, amount_sat, revision, product_event_id IS NULL AS direct,
       left(funding_txid, 12) AS funding_prefix, funding_vout
FROM localpleb.orders;
