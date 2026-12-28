# Remote Regtest inbox transport

Add an explicit encrypted Regtest worker using the current operator home,
lock, nonce journal, catalog and disconnected Core. Use an operator-selected
WSS discovery set, not the public listing relay. Only deliver to signed
inboxes in that set; never fall back to discovery or local Nostr transport.
Do not start Testnet3 or the local reputation publisher in this mode.
Check routing, replay and recovery without opening a local relay. Keep any
public kind 10050 announcement and test delivery separate from startup.

Use `--regtest-bot --localpleb-inbox --auth-reads` to authorize recipient
NIP-42 only at `wss://nostr.read-books.org/inbox`. Paged history must use
the same authenticated subscription path as live replay. Do not allow
the general remote relay list to opt in to operator authentication.

Before launch, check authenticated replay and preview a verified 10050
for the encrypted operator without starting workers. Require the exact
operator public key and a separate publish command for registration.
Refuse to overwrite a different list. Verify signed readback and make
repeated registration a no-op.

## Hosted verification

Verified the existing buyer, seller and encrypted operator against the
Regtest catalog. Each registered a signed kind 10050 advertising only
`wss://nostr.read-books.org/inbox`. A repeat operator check read the
matching list and skipped publication. No other provider was updated.

One approved kind 14 with the three participants was wrapped separately
for each and sent with a two-minute NIP-40 expiration. Buyer and seller
verified live and reconnected reads, including recipient isolation. The
one-shot operator check authenticated, decrypted the third copy and
verified the same rumor ID, buyer and membership without processing any
orders. The encrypted store reopened with unchanged order/event counts
and no pending deliveries. Disconnected Core reported zero peers.
After expiration, authenticated trader reads returned no test copies.
The remote spool held three matching rows before expiration and zero
after cleanup. All three public lists still passed signed readback.

These checks do not enable the ongoing settlement worker, initiate an
agreement or authorize payments. Do not treat delivery as settlement.
