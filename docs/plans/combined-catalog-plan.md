# Combined local catalog mediator

LocalPleb's launcher expects `--catalog-bot --local-relay`. Start one
service with the existing operator-approved catalog, validating both
encrypted homes against the same operator before starting either worker.
Keep the chain monitors, locks, storage keys, order state and nonce journals
separate. Keep the existing single-chain commands and LEP pin.

Use one NIP-17 history/live subscription and paced sender per identity.
Each mailbox checks signed requests against its own chain and later
messages against its own order records. Dispatch operator commands to
exactly one matching order. Keep local HTTP diagnostics on Regtest only.
The [ratings worker](ratings-delivery-plan.md) now combines eligible
settlements from both mailboxes under one issuer. Do not migrate
identities or create missing mailboxes.

Exercise two disposable PostgreSQL clusters, disconnected Core, simulated
Testnet3 observations and signed messages on a temporary relay. Cover
wrong identity, overlapping homes, restart, duplicate delivery, console
routing and unambiguous rating eligibility. Verify the packaged distribution and run
the existing single-chain and encrypted recovery checks.

## Verification

```sh
export LOCALPLEB_CORE_TEST=1 LOCALPLEB_PG_TEST=1
export BITCOIN_BIN=/path/to/bitcoin/bin NAK_BIN=/path/to/nak
./gradlew verifyLep test distZip installDist
python3 -B scripts/test_encrypted_orders.py
```

`KeyPathRegtestTest.sameMediatorServesBothEncryptedNetworks` uses a new
operator, disconnected Core, disposable clusters, simulated Testnet3 and
a temporary loopback relay. A saved Testnet3 wrap and live Regtest wrap
produce separate contracts. Each buyer copy is acknowledged only in its
source mailbox. Reopening both homes preserves the two pending copies per
order and each network's order count. The test also checks both maintenance
locks from another process, wrong genesis, wrong identity, same home,
unknown and ambiguous console IDs, Regtest-only quotes and cross-chain rating approvals.

Local results: 56 JVM tests and four Python storage tests passed, no skips.
The packaged command also rejected missing homes and a relative home before
creating any state. No public Testnet3 transactions or live operator restarts
were part of this verification.
