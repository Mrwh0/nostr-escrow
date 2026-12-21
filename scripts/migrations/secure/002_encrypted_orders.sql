CREATE ROLE lp_writer LOGIN;
CREATE ROLE lp_summary LOGIN;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
CREATE SCHEMA localpleb;
REVOKE ALL ON SCHEMA localpleb FROM PUBLIC;
GRANT USAGE ON SCHEMA localpleb TO lp_writer, lp_summary;

CREATE TABLE localpleb.schema_migrations (
    name text PRIMARY KEY, sha256 text NOT NULL, applied_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE localpleb.mailbox (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    generation text NOT NULL CHECK (generation ~ '^[0-9a-f]{32}$'),
    version integer NOT NULL CHECK (version > 0),
    payload text NOT NULL
);
CREATE TABLE localpleb.orders (
    lookup text PRIMARY KEY CHECK (lookup ~ '^[0-9a-f]{64}$'),
    revision bigint NOT NULL CHECK (revision > 0),
    payload text NOT NULL
);
CREATE VIEW localpleb.order_summary AS
    SELECT left(lookup, 12) AS reference, revision, version AS key_version
    FROM localpleb.orders CROSS JOIN localpleb.mailbox;
GRANT SELECT ON localpleb.order_summary TO lp_summary;
GRANT SELECT ON localpleb.mailbox, localpleb.orders TO lp_writer;

CREATE FUNCTION localpleb.commit_snapshot(previous text, snapshot jsonb) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE
    current_generation text;
    current_version integer;
    next_version integer := (snapshot->>'version')::integer;
    changed integer;
BEGIN
    LOCK TABLE localpleb.mailbox IN EXCLUSIVE MODE;
    SELECT generation, version INTO current_generation, current_version FROM localpleb.mailbox;
    IF current_generation IS DISTINCT FROM previous OR previous = snapshot->>'generation'
       OR next_version < current_version OR jsonb_typeof(snapshot->'orders') IS DISTINCT FROM 'array' THEN
        RAISE EXCEPTION 'Invalid or stale snapshot';
    END IF;
    INSERT INTO localpleb.mailbox (generation,version,payload)
        VALUES (snapshot->>'generation', next_version, snapshot->>'payload')
        ON CONFLICT (singleton) DO UPDATE SET generation = excluded.generation,
            version = excluded.version, payload = excluded.payload;
    INSERT INTO localpleb.orders AS stored
        SELECT * FROM jsonb_to_recordset(snapshot->'orders') AS r(lookup text, revision bigint, payload text)
        ON CONFLICT (lookup) DO UPDATE SET revision = excluded.revision, payload = excluded.payload
        WHERE excluded.revision >= stored.revision;
    GET DIAGNOSTICS changed = ROW_COUNT;
    IF changed <> jsonb_array_length(snapshot->'orders') OR changed <> (SELECT count(*) FROM localpleb.orders) THEN
        RAISE EXCEPTION 'Missing or stale order';
    END IF;
END $$;
REVOKE ALL ON FUNCTION localpleb.commit_snapshot(text,jsonb) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION localpleb.commit_snapshot(text,jsonb) TO lp_writer;
