# Generic Regtest admission

Keep the offline catalog as the default. An operator can explicitly enable
new local Regtest v6 requests from a chosen Unix second onward, without
approving individual traders or listings. Never infer authority from a
relay search. Keep Testnet3, the preauthorization desk, ratings approvals
and all Bitcoin spending conditions unchanged.

Validate the authenticated request and current terms before allocating a
nonce. Bound new generic admissions per initiator and mailbox. Record the
admission in the encrypted order so restart or closing the pilot to new
orders cannot prevent fulfillment or agreed refunds. Only send bounded,
non-payable private explanations for authenticated policy refusals.

Test with fresh identities, unlisted products in both directions, direct
agreements, malformed requests, policy transitions, duplicate delivery,
encrypted restart, disconnected Core and simulated Testnet3.

## Verification

With `LOCALPLEB_CORE_TEST=1`, `LOCALPLEB_PG_TEST=1`, `BITCOIN_BIN` and
`NAK_BIN` configured as in `combined-catalog-plan.md`, run
`./gradlew verifyLep test installDist distZip` and
`python3 -B scripts/test_encrypted_orders.py`. Local results: 58 JVM and
four storage tests passed, none skipped. The combined relay test delivers
the buyer's contract for an unlisted Regtest seller, rejects that seller
on Testnet3, and reopens the mailbox before enforcing the sender quota.
Separate Core runs confirmed a 7,278-sat direct payout and a 98,514-sat
agreed listing refund after closing admission, including reorg recovery.
