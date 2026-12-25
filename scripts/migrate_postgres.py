"""Local regtest PostgreSQL migration. Dry run by default; --apply writes; --verify authenticates."""
import argparse
import base64
from contextlib import contextmanager, nullcontext
import csv
import fcntl
import hashlib
import json
import os
from pathlib import Path
import pwd
import re
import subprocess
import sys
from tempfile import TemporaryDirectory


ROOT = Path(__file__).resolve().parents[1]
OPERATOR_HOME = Path(os.environ.get("LOCALPLEB_OPERATOR_HOME", Path.home() / ".local/share/nostr-escrow")).resolve()
MIGRATIONS = ROOT / "scripts/migrations"


def state_directory(home):
    if os.environ.get("LOCALPLEB_ESCROW_CHAIN") == "testnet3":
        if not os.environ.get("LOCALPLEB_OPERATOR_HOME"):
            raise ValueError("Set a dedicated Testnet3 operator home")
        return home / "testnet3-bot"
    if os.environ.get("LOCALPLEB_ESCROW_CHAIN", "regtest") != "regtest":
        raise ValueError("Unknown escrow chain")
    current = home / "regtest-bot"
    legacy = home / ".gradle/regtest-bot"
    if legacy.exists() and current.exists():
        raise ValueError("Ambiguous operator state: both current and legacy directories exist")
    return legacy if legacy.exists() else current


CSV = state_directory(OPERATOR_HOME) / "orders.csv"
PRIVATE = CSV.parent / "postgres"
SECURE = CSV.parent / "secure-pg"
KEYS = OPERATOR_HOME / ".env"
CURRENT = OPERATOR_HOME / "current"
# A broken release link is an installation error, not permission to run an old build.
INSTALL = CURRENT if CURRENT.is_symlink() or CURRENT.exists() else ROOT / "build/install/nostr-escrow"
EXECUTABLE = INSTALL / "bin/nostr-escrow"
COLUMNS = (
    "order_id,status,amount_sat,revision,created_at,network,initiator_npub,counterparty_npub,"
    "mediator_npub,product_event_id,example_amount,escrow_address,script_pubkey,delay_blocks,"
    "initiator_btc_pubkey,counterparty_btc_pubkey,mediator_btc_pubkey,funding_txid,funding_vout,"
    "request_wrap_id,encrypted_request_base64"
)


def snapshot(path):
    with path.open(encoding="utf-8", newline="") as source:
        rows = csv.reader(source, strict=True)
        if next(rows, None) != COLUMNS.split(","):
            raise ValueError("Unexpected CSV header")
        seen = set()
        lines = []
        for number, row in enumerate(rows, 2):
            # OrderCsv emits only identifiers, numbers and Base64. Never allow
            # psql commands, COPY terminators or multiline fields from a file.
            if len(row) != len(COLUMNS.split(",")) or not all(re.fullmatch(r"[A-Za-z0-9_+/=]*", x) for x in row):
                raise ValueError(f"Unexpected CSV fields at row {number}")
            if row[0] in seen or row[5] != "regtest":
                raise ValueError(f"Duplicate order or non-regtest network at row {number}")
            seen.add(row[0])
            try:
                wrap = json.loads(base64.b64decode(row[-1], validate=True))
                if wrap["id"] != row[-2] or wrap["kind"] != 1059:
                    raise ValueError
            except (ValueError, KeyError, TypeError):
                raise ValueError(f"Invalid encrypted request at row {number}") from None
            lines.append(",".join(row))
    if not lines:
        raise ValueError("Empty order snapshot")
    return lines


def migrations():
    files = sorted(MIGRATIONS.glob("*.sql"))
    if not files:
        raise ValueError("No migrations found")
    for path in files:
        if not re.fullmatch(r"\d+_[a-z0-9_]+\.sql", path.name):
            raise ValueError("Unexpected migration filename")
        data = path.read_bytes()
        yield path.name, hashlib.sha256(data).hexdigest(), data.decode()


def sql_for(args, rows):
    yield "BEGIN; SET LOCAL search_path = pg_catalog, pg_temp; SET LOCAL lock_timeout = '5s';"
    yield "SELECT pg_advisory_xact_lock(hashtext('localpleb.orders.migrate'));"
    if args.apply:
        yield """
        CREATE SCHEMA IF NOT EXISTS localpleb;
        REVOKE ALL ON SCHEMA localpleb FROM PUBLIC;
        CREATE TABLE IF NOT EXISTS localpleb.schema_migrations (
            name text PRIMARY KEY, sha256 text NOT NULL, applied_at timestamptz NOT NULL DEFAULT now()
        );
        """
    yield r"SELECT to_regclass('localpleb.schema_migrations') IS NOT NULL AS ledger \gset"
    for name, digest, ddl in migrations():
        yield rf"""
\if :ledger
SELECT NOT EXISTS(SELECT FROM localpleb.schema_migrations WHERE name = '{name}') AS pending,
       EXISTS(SELECT FROM localpleb.schema_migrations WHERE name = '{name}' AND sha256 <> '{digest}') AS changed \gset
\if :changed
DO $$ BEGIN RAISE EXCEPTION 'Applied migration changed: {name}'; END $$;
\endif
\else
\set pending true
\endif
\if :pending
\echo pending: {name}
"""
        if args.apply:
            yield ddl
            yield f"INSERT INTO localpleb.schema_migrations(name, sha256) VALUES ('{name}', '{digest}');"
        elif args.verify:
            yield "DO $$ BEGIN RAISE EXCEPTION 'Pending schema migration'; END $$;"
        yield r"\endif"
    if not (args.apply or args.verify):
        yield "ROLLBACK;"
        return
    yield "CREATE TEMP TABLE incoming (LIKE localpleb.orders INCLUDING CONSTRAINTS) ON COMMIT DROP;"
    yield rf"\copy incoming ({COLUMNS}) FROM stdin WITH (FORMAT csv)"
    yield from rows
    yield r"\."
    if args.apply:
        yield (ROOT / "scripts/merge_orders.sql").read_text()
    else:
        yield """
        DO $$ BEGIN
            IF EXISTS (SELECT * FROM pg_temp.incoming EXCEPT SELECT * FROM localpleb.orders) THEN
                RAISE EXCEPTION 'Order snapshot differs from stored data';
            END IF;
        END $$;
        """
    yield """
    SELECT 'matched=' || (SELECT count(*) FROM incoming) || ' stored=' || count(*) FROM localpleb.orders;
    COMMIT;
    """


def manage_cluster(action, directory=PRIVATE, encrypted=False):
    """Manage only the project-owned PostgreSQL instance, never the system cluster."""
    os.umask(0o077)
    data = directory / "data"
    binaries = Path(subprocess.check_output(["pg_config", "--bindir"], text=True).strip())
    ctl = [binaries / "pg_ctl", "-D", data]
    if action == "start":
        directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    info = directory.lstat()
    if directory.is_symlink() or info.st_uid != os.getuid() or info.st_mode & 0o777 != 0o700:
        sys.exit("Expected an owner-only PostgreSQL directory.")
    if action == "start" and not (data / "PG_VERSION").exists():
        subprocess.run([binaries / "initdb", "-D", data, "--auth-local=peer", "--auth-host=reject",
                        "--no-locale", "-E", "UTF8", "-c", "listen_addresses=",
                        "-c", f"unix_socket_directories={directory}", "-c", "log_min_error_statement=panic",
                        "-c", "log_error_verbosity=terse"], check=True)
        if encrypted:
            user = pwd.getpwuid(os.getuid()).pw_name
            if not re.fullmatch(r"[a-zA-Z0-9_-]+", user):
                sys.exit("Unsupported Unix account name")
            with (data / "pg_ident.conf").open("a") as mapping:
                for role in ("lp_writer", "lp_summary"):
                    mapping.write(f"\nlocalpleb {user} {role}\n")
            rules = data / "pg_hba.conf"
            rules.write_text("local postgres lp_writer,lp_summary peer map=localpleb\n" + rules.read_text())
    if action == "start":
        if subprocess.run([*ctl, "status"], stdout=subprocess.DEVNULL).returncode == 0:
            print("Local PostgreSQL is already running.")
            return
        subprocess.run([*ctl, "-l", directory / "server.log", "-w", "start"], check=True)
    elif action == "stop":
        subprocess.run([*ctl, "-m", "fast", "-w", "stop"], check=True)
    else:
        sys.exit(subprocess.run([*ctl, "status"]).returncode)


@contextmanager
def maintenance_lock(directory):
    # Keep the inode in place: unlinking it would allow a second writer.
    fd = os.open(directory / "operator.lock", os.O_CREAT | os.O_WRONLY | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, "wb") as handle:
        try:
            fcntl.lockf(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            sys.exit("Local mediator or maintenance is running. Stop it before exclusive maintenance.")
        yield


def check_backup(archive):
    import encrypted_orders

    executable = EXECUTABLE
    if not os.access(executable, os.X_OK):
        sys.exit("Check the active operator release, or run ./gradlew installDist for an undeployed home")
    # Authenticate before starting a disposable database. Never restore into the live socket.
    encrypted_orders.restore(encrypted_orders.Vault(KEYS), archive)
    with TemporaryDirectory(prefix="lp-recovery-") as tmp:
        socket = Path(tmp).resolve()
        manage_cluster("start", socket, True)
        try:
            options = argparse.Namespace(restore=archive, show=False, apply=False, verify=False,
                                         compare_source=False, rotate=False, backup=None, inspect=None, checkpoint=False)
            encrypted_orders.run(options, socket, KEYS, snapshot)
            subprocess.run([executable, "--check-regtest-backup", socket], cwd=OPERATOR_HOME, check=True,
                           stderr=subprocess.DEVNULL, timeout=180)
        finally:
            manage_cluster("stop", socket, True)
    print("Offline recovery drill passed. Live database unchanged.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--apply", action="store_true", help="Apply pending SQL and initialize from legacy data once")
    mode.add_argument("--init-empty", type=Path, metavar="IDENTITY_FILE",
                      help="Initialize a new encrypted operator from a private test identity file")
    mode.add_argument("--verify", action="store_true", help="Authenticate encrypted storage or compare the legacy CSV")
    mode.add_argument("--show", action="store_true", help="Display the live read-only order summary")
    mode.add_argument("--rotate", action="store_true", help="Rotate the encrypted data key with the bot stopped")
    mode.add_argument("--checkpoint", action="store_true", help="Fold encrypted journal into a new checkpoint")
    mode.add_argument("--backup", type=Path, help="Write an authenticated encrypted backup to a new file")
    mode.add_argument("--check-backup", type=Path, help="Rehearse encrypted recovery on disposable PostgreSQL")
    mode.add_argument("--restore", type=Path, help="Restore only into an empty encrypted cluster")
    mode.add_argument("--inspect", help="Decrypt status and amount for one redacted lookup prefix")
    mode.add_argument("--compare-source", action="store_true", help="Compare encrypted migration against original files")
    for action in ("start", "status", "stop"):
        mode.add_argument("--" + action, dest="cluster", action="store_const", const=action,
                          help=f"Private PostgreSQL instance: {action}")
    parser.add_argument("--csv", type=Path, default=CSV)
    target = parser.add_mutually_exclusive_group()
    target.add_argument("--secure", action="store_true", help="Encrypted local operator database")
    target.add_argument("--legacy", action="store_true", help="Original plaintext PostgreSQL cluster")
    target.add_argument("--socket", type=Path, help="Override the private Unix socket directory")
    target.add_argument("--system", action="store_true", help="Use system PostgreSQL via sudo -u postgres psql")
    args = parser.parse_args()
    secure = not (args.legacy or args.system or args.socket)
    if CSV.parent.name == "testnet3-bot" and not secure:
        parser.error("Testnet3 requires a dedicated encrypted store")
    if args.check_backup:
        if not secure:
            parser.error("--check-backup requires an encrypted archive")
        try:
            return check_backup(args.check_backup)
        except Exception as exc:
            sys.exit(f"Offline recovery drill failed ({type(exc).__name__}). Check archive, keys and mediator build.")
    if args.cluster:
        if args.system or args.socket:
            parser.error("Cluster controls only support the default private database")
        if secure and args.cluster == "stop":
            with maintenance_lock(SECURE.parent):
                return manage_cluster("stop", SECURE, True)
        return manage_cluster(args.cluster, SECURE if secure else PRIVATE, secure)
    if secure:
        import encrypted_orders
        try:
            if args.init_empty:
                args.apply = True
                args.operator_id = subprocess.check_output(
                    [EXECUTABLE, "--regtest-operator-id", args.init_empty.resolve()],
                    stderr=subprocess.DEVNULL, text=True, timeout=30).strip()
            exclusive = args.rotate or args.restore or args.apply or args.checkpoint
            with maintenance_lock(SECURE.parent) if exclusive else nullcontext():
                return encrypted_orders.run(args, SECURE, KEYS, snapshot)
        except Exception as exc:
            sys.exit(f"Encrypted operation failed ({type(exc).__name__}); check cluster, keys and snapshot integrity.")
    if args.init_empty or args.rotate or args.backup or args.restore or args.inspect or args.compare_source or args.checkpoint:
        parser.error("Encrypted database required; select --secure")
    socket = Path("/var/run/postgresql") if args.system else (args.socket or PRIVATE).resolve()
    if not socket.is_dir() or "," in str(socket):
        raise ValueError("Expected a local socket directory")
    command = ["sudo", "-n", "-u", "postgres", "--"] if args.system else []
    command += ["psql", "-X", "-w", "-h", str(socket), "-p", "5432", "-d", "postgres",
                "-v", "ON_ERROR_STOP=1", "-v", "VERBOSITY=terse"]
    env = {"PATH": os.defpath, "LC_ALL": "C"}
    if args.show:
        sql = """BEGIN READ ONLY;
                 SELECT to_char(created AT TIME ZONE 'UTC', 'HH24:MI') AS utc, order_prefix AS id,
                        status, amount_sat AS sats, revision AS rev, funding_prefix || ':' || funding_vout AS funding
                 FROM localpleb.order_summary ORDER BY created DESC, order_prefix;
                 COMMIT;"""
        subprocess.run([*command, "-q", "-P", "pager=off", "-c", sql], env=env, cwd="/", check=True, timeout=10)
        return
    rows = snapshot(args.csv)
    print(f"Validated {len(rows)} regtest orders.", flush=True)
    command += ["-qAt", "-f", "-"]
    result = subprocess.run(command, input="\n".join(sql_for(args, rows)) + "\n", text=True,
                            env=env, cwd="/", timeout=120)
    if result.returncode:
        sys.exit("Migration failed. Check PostgreSQL and sudo authorization." if args.system else "Migration failed.")
    print("Applied and verified." if args.apply else "Verified." if args.verify else "Dry run; no changes.")


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, csv.Error, subprocess.SubprocessError) as exc:
        sys.exit(str(exc))
