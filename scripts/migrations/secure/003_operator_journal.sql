-- NULL means a v2 checkpoint. Keep old archives and the first write after upgrade compatible.
ALTER TABLE localpleb.mailbox ADD COLUMN checkpoint text;
ALTER TABLE localpleb.orders ADD COLUMN sealed_at text;
CREATE TABLE localpleb.journal (
    sequence bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    checkpoint text NOT NULL,
    previous text NOT NULL UNIQUE,
    generation text NOT NULL UNIQUE CHECK (generation ~ '^[0-9a-f]{32}$'),
    payload text NOT NULL
);
CREATE INDEX journal_replay ON localpleb.journal (checkpoint, sequence);

CREATE VIEW localpleb.snapshot AS
SELECT json_build_object(
    'generation', m.generation, 'checkpoint', m.checkpoint, 'version', m.version, 'payload', m.payload,
    'orders', coalesce((SELECT json_agg(r) FROM localpleb.orders r), '[]'::json),
    'journal', coalesce((SELECT json_agg(json_build_object('previous',j.previous,
        'generation',j.generation,'payload',j.payload) ORDER BY j.sequence)
        FROM localpleb.journal j WHERE j.checkpoint=m.checkpoint), '[]'::json)
) AS data FROM localpleb.mailbox m;
GRANT SELECT ON localpleb.snapshot TO lp_writer;
REVOKE EXECUTE ON FUNCTION localpleb.commit_snapshot(text,jsonb) FROM lp_writer;

CREATE FUNCTION localpleb.commit_delta(expected text, delta jsonb) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE
    base text;
    changed integer;
    successor text := delta->>'generation';
BEGIN
    UPDATE localpleb.mailbox
       SET checkpoint = coalesce(checkpoint,generation), generation = successor
     WHERE generation = expected AND version = (delta->>'version')::integer
       AND successor <> expected
     RETURNING checkpoint INTO base;
    IF NOT FOUND OR jsonb_typeof(delta->'orders') IS DISTINCT FROM 'array' THEN
        RAISE EXCEPTION 'Invalid or stale operator update';
    END IF;
    INSERT INTO localpleb.journal(checkpoint,previous,generation,payload)
        VALUES(base,expected,successor,delta->>'payload');
    INSERT INTO localpleb.orders AS stored (lookup,revision,payload,sealed_at)
        SELECT r.lookup,r.revision,r.payload,successor
        FROM jsonb_to_recordset(delta->'orders') AS r(lookup text,revision bigint,payload text)
        ON CONFLICT (lookup) DO UPDATE SET revision=excluded.revision,
            payload=excluded.payload, sealed_at=successor
        WHERE excluded.revision >= stored.revision;
    GET DIAGNOSTICS changed = ROW_COUNT;
    IF changed <> jsonb_array_length(delta->'orders') THEN
        RAISE EXCEPTION 'Stale order revision';
    END IF;
END $$;
REVOKE ALL ON FUNCTION localpleb.commit_delta(text,jsonb) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION localpleb.commit_delta(text,jsonb) TO lp_writer;
