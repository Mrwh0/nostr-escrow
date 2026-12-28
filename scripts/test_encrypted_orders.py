"""Private PostgreSQL fixtures for the JVM escrow lifecycle and Python disaster recovery tests."""
from contextlib import closing
import copy
import json
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import unittest

from cryptography.exceptions import InvalidTag
import psycopg2

from encrypted_orders import Vault, backup, identity_file, migrate, read, restore, seal, write
from migrate_postgres import manage_cluster, state_directory


def connect(socket, user=None):
    return psycopg2.connect(host=str(socket), port=5432, dbname="postgres", user=user)


def initialize(socket, operator, home=None):
    vault = Vault((home or socket) / ".env")
    vault.initialize()
    manage_cluster("start", socket, True)
    with closing(connect(socket)) as conn, conn, conn.cursor() as cur:
        migrate(cur, True)
        raw = json.dumps({"operator": operator}).encode()
        write(cur, vault, None, vault.encode(raw, [], 1))
    return vault


class EncryptedStorageTest(unittest.TestCase):
    def test_directory_selection_never_combines_operator_homes(self):
        with TemporaryDirectory() as tmp:
            home = Path(tmp)
            self.assertEqual(home / "regtest-bot", state_directory(home))
            legacy = home / ".gradle/regtest-bot"
            legacy.mkdir(parents=True)
            self.assertEqual(legacy, state_directory(home))
            (home / "regtest-bot").mkdir()
            with self.assertRaises(ValueError):
                state_directory(home)

    def test_dotenv_preserves_settings_and_refuses_duplicates(self):
        with TemporaryDirectory() as tmp:
            env = Path(tmp) / ".env"
            env.touch(mode=0o600)
            env.write_bytes(b"# settings\r\nOTHER=value")
            vault = Vault(env)
            vault.initialize()
            original = env.read_bytes()
            self.assertTrue(original.startswith(b"# settings\r\nOTHER=value\n"))
            self.assertEqual(env.stat().st_mode & 0o777, 0o600)
            vault.initialize()
            self.assertEqual(original, env.read_bytes())
            env.write_bytes(original + b"LOCALPLEB_REGTEST_LOOKUP=invalid\n")
            with self.assertRaises(ValueError):
                vault.key("lookup")

    def test_rotation_restore_and_permissions(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            source, dest = root / "source", root / "restore"
            source.mkdir(mode=0o700)
            vault = initialize(source, "a" * 64)
            try:
                with closing(connect(source, "lp_summary")) as conn, conn.cursor() as cur:
                    cur.execute("SELECT * FROM localpleb.order_summary")
                    with self.assertRaises(psycopg2.errors.InsufficientPrivilege):
                        cur.execute("SELECT payload FROM localpleb.mailbox")
                with closing(connect(source)) as conn, conn.cursor() as cur:
                    original = read(cur)
                    vault.key("data-2", True)
                    raw, rows = vault.decode(original)
                    rotated = write(cur, vault, original["generation"], vault.encode(raw, rows, 2))
                    conn.commit()
                    with self.assertRaises(psycopg2.Error):
                        write(cur, vault, original["generation"], vault.encode(raw, rows, 1))
                    conn.rollback()
                    self.assertEqual(rotated, read(cur))
                with closing(connect(source, "lp_writer")) as conn, conn.cursor() as cur:
                    with self.assertRaises(psycopg2.errors.InsufficientPrivilege):
                        cur.execute("UPDATE localpleb.mailbox SET version=1")
                    conn.rollback()
                    with self.assertRaises(psycopg2.errors.InsufficientPrivilege):
                        cur.execute("SELECT localpleb.commit_snapshot(NULL,'{}'::jsonb)")
                identity = seal(vault.key("identity"), "localpleb:regtest:identity", b"test")
                archive = root / "backup"
                backup(vault, rotated, identity, archive)
                saved = restore(vault, archive)
                self.assertEqual(rotated, saved["snapshot"])
                manage_cluster("start", dest, True)
                try:
                    with closing(connect(dest)) as conn, conn, conn.cursor() as cur:
                        migrate(cur, True)
                        restored = write(cur, vault, None, saved["snapshot"])
                        self.assertEqual((raw, rows), vault.decode(restored))
                        with self.assertRaises(psycopg2.Error):
                            write(cur, vault, None, saved["snapshot"])
                finally:
                    manage_cluster("stop", dest, True)
                blob = json.loads(archive.read_text())
                blob["version"] = 1
                archive.write_text(json.dumps(blob))
                with self.assertRaises(InvalidTag):
                    restore(vault, archive)
            finally:
                manage_cluster("stop", source, True)

    def test_missing_substituted_or_corrupted_rows(self):
        with TemporaryDirectory() as tmp:
            vault = Vault(Path(tmp) / ".env")
            vault.initialize()
            row = ["a" * 64, "FUNDED", "2400", "2", "0", "regtest"] + [""] * 13 + ["b" * 64, "test"]
            raw = json.dumps({"orders": {row[0]: {"request": row[-2], "revision": 2}}}).encode()
            original = vault.encode(raw, [",".join(row)], 1)
            for field in ("lookup", "revision", "payload"):
                changed = copy.deepcopy(original)
                changed["orders"][0][field] = 3 if field == "revision" else "A" * 64
                with self.assertRaises(InvalidTag):
                    vault.decode(changed)
            with self.assertRaises(ValueError):
                vault.decode(dict(original, orders=[]))
            with self.assertRaises(InvalidTag):
                vault.decode(dict(original, generation="0" * 32))
            wrong_key = Vault(Path(tmp) / "other")
            wrong_key.initialize()
            with self.assertRaises(InvalidTag):
                wrong_key.decode(original)


if __name__ == "__main__":
    if len(sys.argv) == 4 and sys.argv[1] == "init":
        initialize(Path(sys.argv[2]), sys.argv[3])
    elif len(sys.argv) == 5 and sys.argv[1] == "init-catalog":
        socket = Path(sys.argv[2])
        vault = initialize(socket, sys.argv[3], home=socket.parent.parent)
        identity_file(vault, socket / "operator.enc", source=Path(sys.argv[4]))
    elif len(sys.argv) == 3 and sys.argv[1] == "stop":
        manage_cluster("stop", Path(sys.argv[2]), True)
    elif len(sys.argv) == 3 and sys.argv[1] in ("verify", "verify-refund"):
        path = Path(sys.argv[2])
        expected = "REFUNDED" if sys.argv[1] == "verify-refund" else "COMPLETED"
        with closing(connect(path)) as connection, connection.cursor() as cursor:
            vault = Vault(path / ".env")
            head = read(cursor)
            raw, records = vault.decode(head)
            if len(records) != 1 or records[0].split(",")[1] != expected:
                sys.exit(f"Expected one encrypted order in state {expected}")
            if len(head["journal"]) < 4:
                sys.exit("Missing incremental writes")
            try:
                vault.decode(dict(head, journal=head["journal"][:-1]))
            except ValueError:
                pass
            else:
                sys.exit("Accepted a truncated journal")
            archive = path / "archive.enc"
            backup(vault, head, seal(vault.key("identity"), "localpleb:regtest:identity", b"test"), archive)
            if vault.decode(restore(vault, archive)["snapshot"]) != (raw, records):
                sys.exit("Backup compaction changed state")
            vault.key("data-2", True)
            write(cursor, vault, head["generation"], vault.encode(raw, records, 2))
            connection.commit()
    else:
        unittest.main()
