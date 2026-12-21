# Nostr escrow mediator

Standalone Kotlin/JVM operator for LEP-01, LEP-02 and LEP-03 on disconnected
Bitcoin Core regtest. The mediator receives NIP-17 messages, observes funding,
verifies signed settlements, delivers encrypted replies and supports a local
dispute console. It does not operate a shop, hold participant keys or require
a Compose client or marketplace.

## Build and test

Use JDK 21. In the separate `lep-protocol` checkout first run
`./gradlew localRelease` and `./gradlew publishToMavenLocal`. This installs
`org.localpleb:lep-protocol-jvm:0.1.0-regtest.2` locally. Then in this repo:

```sh
./gradlew verifyLep test distZip
python3 -B scripts/test_encrypted_orders.py
```

`verifyLep` checks the SHA-256 of the resolved LEP JAR before compilation.
If it differs, verify the protocol checkout and build inputs rather than
accepting a new digest under the old version. `./gradlew installDist` is for
development homes without an active release. Do not overwrite the installation
used by an active operator.

For integration tests provide `BITCOIN_BIN` (directory with `bitcoind` and
`bitcoin-cli`) and `NAK_BIN` (path to `nak` v0.23.0). Use Linux, PostgreSQL
16+ with `pg_config` and `psql`, Python 3, `cryptography` and `psycopg2`.

```sh
LOCALPLEB_CORE_TEST=1 LOCALPLEB_PG_TEST=1 ./gradlew test
```

The tests start disposable local services and use generated participants.
They do not use the live database. This is not a mainnet operator.

## CI

The workflow checks out an exact `Mrwh0/lep-protocol` commit, verifies its
release hashes and publishes to the runner's Maven Local only. The protocol
commit must be available to the runner before pushing the mediator. The
default GitHub token cannot read a different private repository.
Update the checkout SHA, version and JAR hash together when upgrading LEP.

Tests use PostgreSQL on temporary Unix sockets, disconnected Bitcoin Core
29.0 and a loopback `nak` relay. A skipped JVM test fails CI. Only the
distribution ZIP and checksum are uploaded; CI does not deploy the service.

## Operator home

Python and Kotlin both default to `~/.local/share/nostr-escrow`, independent
of the working directory. Override `LOCALPLEB_OPERATOR_HOME` with an absolute
private path when running another installation. For compatibility an existing
`.gradle/regtest-bot` within that home is recognized instead of `regtest-bot`.
If both layouts exist, startup fails rather than guessing which is current.

- `.env`: owner-only keys for the encrypted database, lookup and identity.
  Never print, source or commit this file. Preserve all key versions separately.
- `regtest-bot/secure-pg`: peer-authenticated local PostgreSQL socket,
  database and encrypted identity. No TCP listener.
- `regtest-bot/operator.lock`: held during service operation and exclusive
  maintenance. Locks do not protect against a second copy in another home.
- `backups/`: optional archive location. A local copy is not an off-host backup.

Point `LOCALPLEB_CORE_DATADIR` at the **parent** of the running node's
`regtest/` directory. This is separate from the database. If omitted, Core
uses the operator's `regtest-bot` directory, RPC `18788`.

Use `umask 077`. For a **new** operator supply a private test identity file
with matching `NOSTR_PARTICIPANT_NPUB` and `NOSTR_PARTICIPANT_NSEC` values.
It stays on disk; protect it separately. Do not initialize a second live
operator for the same identity.

```sh
python3 scripts/migrate_postgres.py --start
python3 scripts/migrate_postgres.py --init-empty /private/test-operator.env
python3 scripts/migrate_postgres.py --verify
```

For an existing encrypted operator, skip initialization. Use `--apply` only
for pending migrations with the bot stopped. `--restore ARCHIVE` instead
requires an empty cluster and the matching keys. Never restore over live data.

## Local service

For the existing LocalPleb development node, use:

```sh
export LOCALPLEB_OPERATOR_HOME="$HOME/.local/share/nostr-escrow"
export LOCALPLEB_CORE_DATADIR="$HOME/localplebKMP/.gradle/regtest-bot"
export BITCOIN_BIN="$HOME/localplebKMP/build/escrow-core/bin"
python3 scripts/migrate_postgres.py --start
python3 scripts/migrate_postgres.py --verify
```

Start the local relay on `ws://127.0.0.1:7777`, advertise a signed kind-10050
inbox list for the operator, and start Core with networking disabled.
Set `BITCOIN_BIN` to the Core binary directory. The mediator checks the chain,
reconciles saved orders, and acquires the operator lock before serving.

```sh
screen -dmS escrow-bot "$LOCALPLEB_OPERATOR_HOME/current/bin/nostr-escrow" --regtest-bot --local-relay
curl -fsS http://127.0.0.1:8788/health
python3 scripts/migrate_postgres.py --show
```

The local relay mode requires encrypted PostgreSQL. Do not enable Screen
logging: `review ORDER_ID refund|payout` displays private evidence. Use
`history ORDER_ID` for references. An `award` is a real operator decision,
not a preview. Never accept one from incoming relay text.

## Release switch

Deploy the reviewed `build/distributions/nostr-escrow.zip` outside the checkout.
Check the ZIP digest against the artifact tested by `:serverApp:mediatorInterop`.
Extract its `nostr-escrow/` contents into a new owner-only directory under
`$LOCALPLEB_OPERATOR_HOME/releases/` named for the version and digest prefix.
Preserve the launcher's execute bit. Never extract over a previous installation.

1. Back up the active database. Stop only `escrow-bot`, confirm the old JVM
   has exited and port 8788 is free. Leave the database and Core running.
2. Start the candidate using its absolute `bin/nostr-escrow` path and the
   same environment and local relay arguments. Check health, the loaded JARs
   and `--verify`. If it fails, stop it before starting the previous executable.
3. After verification, point `$LOCALPLEB_OPERATOR_HOME/current` at the new
   release directory. Keep the prior version for rollback. Recovery and
   initialization use this link; a broken link does not fall back to a build.
4. Run `--check-backup` again using the selected executable. A binary rollback
   does not require reverting order data. Check schema compatibility first.

## Recovery

```sh
python3 scripts/migrate_postgres.py --backup /private/new-archive.enc
python3 scripts/migrate_postgres.py --check-backup /private/new-archive.enc
```

The drill restores an isolated cluster and checks it with the installed
mediator without connecting to Core or relays. It cannot establish current
funding. Keep protected off-host copies of the archive and keys separately.
Stop the bot before `--rotate`, `--checkpoint`, `--apply`, `--restore` or
`--stop`. Rotation does not make older archives recoverable with new keys.

For a home migration, stop the old writer, save a final archive and compare
the restored data before starting the new writer. Stop the source cluster.
If rollback is needed, stop the new writer and take another backup first.
Reuse the previous cluster only if its state is still identical. Otherwise
restore the latest verified archive and matching keys into a fresh home;
never replay a stale database over newer settlements.
