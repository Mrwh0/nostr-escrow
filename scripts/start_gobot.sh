#!/bin/sh
# Resume the hosted-inbox Regtest operator. Never initialize a missing database.
set -eu
umask 077
root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$root"
bot="$root/build/install/nostr-escrow/bin/nostr-escrow"
export LOCALPLEB_ESCROW_CHAIN=regtest
export LOCALPLEB_OPERATOR_HOME="${LOCALPLEB_OPERATOR_HOME:-$HOME/.local/share/nostr-escrow/hosted}"
export LOCALPLEB_REGTEST_CATALOG="${LOCALPLEB_REGTEST_CATALOG:-$LOCALPLEB_OPERATOR_HOME/catalog.json}"
export LOCALPLEB_CORE_DATADIR="${LOCALPLEB_CORE_DATADIR:-$LOCALPLEB_OPERATOR_HOME/core}"
export BITCOIN_BIN="${BITCOIN_BIN:-$LOCALPLEB_OPERATOR_HOME/bin}"
pg="$LOCALPLEB_OPERATOR_HOME/regtest-bot/secure-pg"

if screen -S escrow-bot -Q windows >/dev/null 2>&1; then
    echo "Gobot already has a screen session. Check screen -ls." >&2
    exit 1
fi
test -x "$bot" && test -x "$BITCOIN_BIN/bitcoin-cli" && test -d "$LOCALPLEB_CORE_DATADIR/regtest" &&
    test -r "$LOCALPLEB_REGTEST_CATALOG" && test -r "$LOCALPLEB_OPERATOR_HOME/.env" &&
    test -f "$pg/operator.enc" && test -f "$pg/data/PG_VERSION" || {
    echo "Check installDist, Core, the catalog and the existing encrypted operator home." >&2
    exit 1
}
python3 -B scripts/migrate_postgres.py --secure --start
python3 -B scripts/migrate_postgres.py --secure --verify
"$bot" --check-localpleb-inbox --auth-reads
screen -dmS escrow-bot "$bot" --regtest-bot --localpleb-inbox --auth-reads
