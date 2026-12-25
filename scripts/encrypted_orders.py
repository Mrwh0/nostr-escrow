"""Offline migration, backup and key management for the local encrypted operator."""
import base64
from contextlib import closing
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import secrets
import stat
import tempfile

from cryptography.hazmat.primitives.ciphers.aead import AESGCM
import psycopg2
from psycopg2.extras import Json


MIGRATIONS = Path(__file__).parent / "migrations/secure"
READ = "SELECT data FROM localpleb.snapshot"
LEGACY_READ = """
SELECT json_build_object('generation',generation,'version',version,'payload',payload,
  'orders',coalesce((SELECT json_agg(r) FROM localpleb.orders r),'[]'::json))
FROM localpleb.mailbox
"""


def require(condition):
    if not condition:
        raise ValueError("Encrypted storage validation failed")


def private(path):
    info = path.lstat()
    require(stat.S_ISREG(info.st_mode) and info.st_uid == os.getuid() and not info.st_mode & 0o077)
    return path.read_bytes()


def create(path, content):
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "wb") as out:
        out.write(content)
        out.flush()
        os.fsync(out.fileno())
    directory = os.open(path.parent, os.O_RDONLY)
    try:
        os.fsync(directory)
    finally:
        os.close(directory)


def seal(key, context, plain):
    nonce = secrets.token_bytes(12)
    return base64.b64encode(nonce + AESGCM(key).encrypt(nonce, plain, context.encode())).decode()


def unseal(key, context, encoded):
    value = base64.b64decode(encoded, validate=True)
    return AESGCM(key).decrypt(value[:12], value[12:], context.encode())


CHAIN = os.environ.get("LOCALPLEB_ESCROW_CHAIN", "regtest")
require(CHAIN in ("regtest", "testnet3"))


class Vault:
    def __init__(self, env):
        self.env = env

    @staticmethod
    def variable(name):
        require(re.fullmatch(r"lookup|identity|data-[1-9][0-9]*", name))
        return f"LOCALPLEB_{CHAIN.upper()}_" + name.upper().replace("-", "_")

    def add_keys(self, additions):
        # Preserve unrelated dotenv entries byte for byte. Never execute or export the file.
        before = private(self.env) if self.env.exists() else b""
        lines = []
        for name, value in additions.items():
            variable = self.variable(name)
            require(len(value) == 32)
            if re.search(rf"(?m)^\s*(?:export\s+)?{variable}\s*=", before.decode()):
                require(hmac.compare_digest(self.key(name), value))
            else:
                lines.append(f"{variable}={value.hex()}\n")
        if not lines:
            return
        with tempfile.NamedTemporaryFile(dir=self.env.parent, prefix=".env.", delete=False) as tmp:
            tmp.write(before)
            if before and not before.endswith(b"\n"):
                tmp.write(b"\n")
            tmp.write("".join(lines).encode())
            tmp.flush()
            os.fsync(tmp.fileno())
        require((private(self.env) if self.env.exists() else b"") == before)
        os.replace(tmp.name, self.env)
        directory = os.open(self.env.parent, os.O_RDONLY)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)

    def key(self, name, generate=False):
        variable = self.variable(name)
        entries = [line for line in private(self.env).decode().splitlines()
                   if re.match(rf"^\s*(?:export\s+)?{variable}\s*=", line)]
        if not entries and generate:
            self.add_keys({name: secrets.token_bytes(32)})
            return self.key(name)
        require(len(entries) == 1 and re.fullmatch(rf"{variable}=[0-9a-f]{{64}}", entries[0]))
        return bytes.fromhex(entries[0].split("=", 1)[1])

    def initialize(self):
        if not self.env.exists():
            create(self.env, b"")
        for name in ("lookup", "identity", "data-1"):
            self.key(name, True)

    def encode(self, mailbox, rows, version):
        generation = secrets.token_hex(16)
        context = f"localpleb:{CHAIN}:{version}:{generation}"
        key = self.key(f"data-{version}")
        lookup_key = self.key("lookup")
        orders = []
        for row in rows:
            fields = row.split(",")
            lookup = hmac.digest(lookup_key, fields[0].encode(), "sha256").hex()
            revision = int(fields[3])
            encrypted = seal(key, f"{context}:order:{lookup}:{revision}", row.encode())
            orders.append(dict(lookup=lookup, revision=revision, payload=encrypted))
        result = dict(version=version, generation=generation, orders=orders,
                      payload=seal(key, context + ":mailbox", mailbox))
        require(self.decode(result) == (mailbox, sorted(rows)))
        return result

    def decode(self, snapshot):
        version = int(snapshot["version"])
        key = self.key(f"data-{version}")
        lookup_key = self.key("lookup")
        prefix = f"localpleb:{CHAIN}:{version}:"
        base = snapshot.get("checkpoint") or snapshot["generation"]
        mailbox = unseal(key, prefix + base + ":mailbox", snapshot["payload"])
        state = json.loads(mailbox)
        cursor = base
        pending = dict.fromkeys(state.get("pending", []))
        processed = dict.fromkeys(state.get("processed", []))
        for change in snapshot.get("journal", []):
            require(change["previous"] == cursor)
            context = prefix + cursor + ":delta:" + change["generation"]
            delta = json.loads(unseal(key, context, change["payload"]))
            state.setdefault("events", []).extend(delta["events"])
            state.setdefault("orders", {}).update(delta["orders"])
            pending.update(dict.fromkeys(delta["queued"]))
            for event_id in delta["acknowledged"]:
                del pending[event_id]
            processed.update(dict.fromkeys(delta["processed"]))
            cursor = change["generation"]
        require(cursor == snapshot["generation"])
        if snapshot.get("journal"):
            state.update(pending=list(pending), processed=list(processed))
            mailbox = json.dumps(state, separators=(",", ":")).encode()
        rows = {}
        for item in snapshot["orders"]:
            lookup, revision = item["lookup"], item["revision"]
            context = prefix + (item.get("sealed_at") or base)
            row = unseal(key, f"{context}:order:{lookup}:{revision}", item["payload"]).decode()
            fields = row.split(",")
            require(len(fields) == 21 and fields[5] == CHAIN)
            order_id = fields[0]
            require(order_id not in rows and hmac.compare_digest(
                hmac.digest(lookup_key, order_id.encode(), "sha256").hex(), lookup))
            record = state["orders"][order_id]
            require(record["revision"] == revision == int(fields[3]) and record["request"] == fields[-2])
            rows[order_id] = row
        require(rows.keys() == state.get("orders", {}).keys())
        return mailbox, sorted(rows.values())


def migrate(cur, apply):
    cur.execute("SELECT pg_advisory_xact_lock(hashtext('localpleb.secure.migrate'))")
    cur.execute("SELECT to_regclass('localpleb.schema_migrations')")
    applied = {}
    if cur.fetchone()[0]:
        cur.execute("SELECT name,sha256 FROM localpleb.schema_migrations")
        applied = dict(cur.fetchall())
    pending = []
    for path in sorted(MIGRATIONS.glob("*.sql")):
        sql = path.read_bytes()
        digest = hashlib.sha256(sql).hexdigest()
        if path.name in applied:
            require(applied[path.name] == digest)
        else:
            pending.append(path.name)
            if apply:
                cur.execute(sql.decode())
                cur.execute("INSERT INTO localpleb.schema_migrations(name,sha256) VALUES (%s,%s)", (path.name, digest))
    return pending


def read(cur):
    cur.execute(READ)
    row = cur.fetchone()
    return row[0] if row else None


def write(cur, vault, previous, data):
    require(not data.get("journal") and not data.get("checkpoint"))
    cur.execute("SELECT localpleb.commit_snapshot(%s,%s)", (previous, Json(data)))
    if previous is not None:
        cur.execute("UPDATE localpleb.mailbox SET checkpoint=NULL")
        cur.execute("UPDATE localpleb.orders SET sealed_at=NULL WHERE sealed_at IS NOT NULL")
    stored = read(cur)
    require(vault.decode(stored) == vault.decode(data))
    return stored


def backup(vault, data, identity, path):
    version = data["version"]
    mailbox, rows = vault.decode(data)
    if data.get("journal"):
        data = vault.encode(mailbox, rows, version)
    unseal(vault.key("identity"), f"localpleb:{CHAIN}:identity", identity)
    plain = json.dumps(dict(snapshot=data, identity=identity)).encode()
    blob = seal(vault.key(f"data-{version}"), f"localpleb:{CHAIN}:backup:{version}", plain)
    create(path, json.dumps(dict(version=version, payload=blob)).encode())


def restore(vault, path):
    archive = json.loads(private(path))
    version = int(archive["version"])
    data = json.loads(unseal(vault.key(f"data-{version}"), f"localpleb:{CHAIN}:backup:{version}",
                             archive["payload"]))
    require(data["snapshot"]["version"] == version)
    vault.decode(data["snapshot"])
    unseal(vault.key("identity"), f"localpleb:{CHAIN}:identity", data["identity"])
    return data


def identity_file(vault, path, value=None, source=None):
    context = f"localpleb:{CHAIN}:identity"
    key = vault.key("identity")
    if not path.exists():
        if source is not None:
            value = seal(key, context, private(source))
        require(value is not None)
        create(path, value.encode())
    encoded = private(path).decode()
    plain = unseal(key, context, encoded)
    if source is not None:
        require(plain == private(source))
    if value is not None:
        require(plain == unseal(key, context, value))
    return encoded


def run(args, socket, keys, csv_reader):
    os.umask(0o077)
    vault = Vault(keys)
    options = dict(dbname="postgres", host=str(socket), port=5432, connect_timeout=5,
                   options="-c search_path=pg_catalog -c lock_timeout=5000")
    if args.show:
        options["user"] = "lp_summary"
    with closing(psycopg2.connect(**options)) as conn, conn, conn.cursor() as cur:
        if args.show:
            cur.execute("SELECT reference, revision, key_version FROM localpleb.order_summary ORDER BY reference")
            print(f"Encrypted {CHAIN} orders | reference    revision    key version")
            for reference, revision, version in cur:
                print(f"{reference}  {revision:>8}  {version:>13}")
            return
        pending = migrate(cur, args.apply or args.restore is not None)
        if not any((args.apply, args.restore, args.verify, args.rotate, args.backup, args.compare_source, args.inspect,
                    args.checkpoint)):
            print("Dry run; pending:", ", ".join(pending) or "none")
            return
        if pending == ["003_operator_journal.sql"] and args.backup:
            cur.execute(LEGACY_READ)
            data = cur.fetchone()[0]
        else:
            require(not pending or args.apply or args.restore)
            data = read(cur)
        identity = socket / "operator.enc"
        if args.restore:
            require(data is None)
            archive = restore(vault, args.restore)
            identity_file(vault, identity, value=archive["identity"])
            data = write(cur, vault, None, archive["snapshot"])
        elif args.init_empty:
            require(data is None and not identity.exists() and re.fullmatch("[0-9a-f]{64}", args.operator_id))
            require(not (socket.parent / "local-relay-mailbox.json").exists())
            vault.initialize()
            identity_file(vault, identity, source=args.init_empty)
            mailbox = json.dumps({"operator": args.operator_id}).encode()
            data = write(cur, vault, None, vault.encode(mailbox, [], 1))
        elif args.apply and data is None:
            vault.initialize()
            identity_file(vault, identity, source=socket.parent / "operator.env")
            mailbox = private(socket.parent / "local-relay-mailbox.json")
            data = write(cur, vault, None, vault.encode(mailbox, csv_reader(args.csv), 1))
        require(data is not None)
        encrypted_identity = identity_file(vault, identity)
        mailbox, rows = vault.decode(data)
        if args.compare_source:
            require(mailbox == private(args.csv.parent / "local-relay-mailbox.json"))
            require(rows == sorted(csv_reader(args.csv)))
        if args.rotate:
            version = data["version"] + 1
            vault.key(f"data-{version}", True)
            data = write(cur, vault, data["generation"], vault.encode(mailbox, rows, version))
        if args.checkpoint and data.get("journal"):
            data = write(cur, vault, data["generation"], vault.encode(mailbox, rows, data["version"]))
        if args.backup:
            backup(vault, data, encrypted_identity, args.backup)
        if args.inspect:
            selected, = [x for x in data["orders"] if x["lookup"].startswith(args.inspect)]
            require(len(args.inspect) >= 12)
            row, = [x.split(",") for x in rows if hmac.digest(
                vault.key("lookup"), x.split(",")[0].encode(), "sha256").hex() == selected["lookup"]]
            print(f"status={row[1]} sats={row[2]} revision={row[3]} direct={not row[9]}")
        print(f"Verified {len(rows)} orders, {len(json.loads(mailbox).get('events', []))} events, key v{data['version']}.")
