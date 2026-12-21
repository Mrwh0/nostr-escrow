-- Both the initial importer and the live worker stage a complete snapshot in pg_temp.incoming.
INSERT INTO localpleb.orders AS stored SELECT * FROM pg_temp.incoming
ON CONFLICT (order_id) DO UPDATE SET
    revision = excluded.revision, status = excluded.status,
    funding_txid = excluded.funding_txid, funding_vout = excluded.funding_vout
WHERE excluded.revision > stored.revision;

-- Reject a stale snapshot or changed immutable fields, including when only one row conflicts.
DO $$ BEGIN
    IF EXISTS (SELECT * FROM pg_temp.incoming EXCEPT SELECT * FROM localpleb.orders) THEN
        RAISE EXCEPTION 'Order snapshot differs from stored data; no changes committed';
    END IF;
END $$;
