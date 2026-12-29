#!/bin/sh
# Resume the hosted operator. Never initialize a missing database.
set -eu
umask 077
root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$root"
case "$#:${1-}" in
    0:) worker=--regtest-bot ;;
    1:--with-testnet3)
        worker=--catalog-bot
        : "${LOCALPLEB_TESTNET3_HOME:?Set the existing Testnet3 home}"
        : "${LOCALPLEB_TESTNET3_CATALOG:?Set the approved Testnet3 catalog}"
        test -r "$LOCALPLEB_TESTNET3_CATALOG" && test -r "$LOCALPLEB_TESTNET3_HOME/.env" &&
            test -f "$LOCALPLEB_TESTNET3_HOME/testnet3-bot/secure-pg/operator.enc" &&
            test -f "$LOCALPLEB_TESTNET3_HOME/testnet3-bot/secure-pg/data/PG_VERSION" || {
            echo "Missing Testnet3 catalog or initialized encrypted mailbox." >&2
            exit 1
        }
        ;;
    *) echo "Usage: $0 [--with-testnet3]" >&2; exit 1 ;;
esac
export LOCALPLEB_ESCROW_CHAIN=regtest
export LOCALPLEB_OPERATOR_HOME="${LOCALPLEB_OPERATOR_HOME:-$HOME/.local/share/nostr-escrow/hosted}"
install="$LOCALPLEB_OPERATOR_HOME/current"
# Match migrate_postgres.py: never fall back to a development build on a broken release link.
if [ ! -L "$install" ] && [ ! -e "$install" ]; then
    install="$root/build/install/nostr-escrow"
fi
bot="$install/bin/nostr-escrow"
export LOCALPLEB_REGTEST_CATALOG="${LOCALPLEB_REGTEST_CATALOG:-$LOCALPLEB_OPERATOR_HOME/catalog.json}"
export LOCALPLEB_CORE_DATADIR="${LOCALPLEB_CORE_DATADIR:-$LOCALPLEB_OPERATOR_HOME/core}"
export BITCOIN_BIN="${BITCOIN_BIN:-$LOCALPLEB_OPERATOR_HOME/bin}"
pg="$LOCALPLEB_OPERATOR_HOME/regtest-bot/secure-pg"
if [ -z "${LOCALPLEB_PUBLISH_RATINGS+x}" ] && [ -f "$LOCALPLEB_OPERATOR_HOME/regtest-bot/ratings-auto" ]; then
    if [ "$worker" = --catalog-bot ]; then
        echo "Choose LOCALPLEB_PUBLISH_RATINGS=auto or 0 for both networks. The Regtest marker alone is insufficient." >&2
        exit 1
    fi
    export LOCALPLEB_PUBLISH_RATINGS=auto
fi

if screen -S escrow-bot -Q windows >/dev/null 2>&1; then
    echo "Gobot already has a screen session. Check screen -ls." >&2
    exit 1
fi
test -x "$bot" && test -x "$BITCOIN_BIN/bitcoin-cli" && test -d "$LOCALPLEB_CORE_DATADIR/regtest" &&
    test -r "$LOCALPLEB_REGTEST_CATALOG" && test -r "$LOCALPLEB_OPERATOR_HOME/.env" &&
    test -f "$pg/operator.enc" && test -f "$pg/data/PG_VERSION" || {
    echo "Check the active release or installDist, Core, the catalog and the existing encrypted operator home." >&2
    exit 1
}
resume() (
    export LOCALPLEB_ESCROW_CHAIN="$1" LOCALPLEB_OPERATOR_HOME="$2"
    python3 -B scripts/migrate_postgres.py --secure --start
    python3 -B scripts/migrate_postgres.py --secure --verify
    "$bot" --check-localpleb-inbox --auth-reads
)
if [ "$worker" = --catalog-bot ]; then
    "$bot" --check-testnet3-wallet
fi
resume regtest "$LOCALPLEB_OPERATOR_HOME"
if [ "$worker" = --catalog-bot ]; then
    resume testnet3 "$LOCALPLEB_TESTNET3_HOME"
fi
screen -dmS escrow-bot "$bot" "$worker" --localpleb-inbox --auth-reads
