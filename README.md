# Nostr escrow mediator

Standalone Kotlin/JVM operator for LEP-01, LEP-02 and LEP-03 on disconnected
Bitcoin Core regtest, with opt-in seller-last v6 on a separate Testnet3 Core node.
The mediator receives NIP-17 messages, observes funding,
verifies signed settlements, delivers encrypted replies and supports a local
dispute console. It does not operate a shop, hold participant keys or require
a Compose client or marketplace.

## Build and test

Use JDK 21. In the separate `lep-protocol` checkout first run
`./gradlew localRelease`, `sha256sum --check --strict release.sha256` and
`./gradlew publishToMavenLocal`. This installs
`org.localpleb:lep-protocol-jvm:0.1.0-regtest.31` locally. Then in this repo:

```sh
./gradlew verifyLep test distZip
python3 -B scripts/test_encrypted_orders.py
```

## Hosted marketplace

Hosted Gobot accepts valid seller-last v6 requests from any two distinct
traders. No seller registration, approved buyer, product list or activation
date is required. This applies equally to Regtest and Testnet3. The network
comes from the authenticated request, never the product name. LEP checks
the original signed listing, amount, roles and terms. A listing author who
funds must have signed that direction. A private DM or negotiation cannot
create a contract. The mediator does not fetch products from a marketplace.

On startup the authenticated inbox replays outstanding requests, including
valid unexpired requests previously ignored by the rehearsal catalog.
Existing order IDs keep their original terms and nonce. Only the offline
rehearsals and explicit delivery fixture below use catalog files.

## Remote inboxes with disconnected Regtest

Build and run Gobot from this checkout. For an existing hosted operator
with disconnected Core already running:

```sh
# Only for a development home with no active release:
# ./gradlew verifyLep installDist
sh scripts/start_gobot.sh
curl -fsS http://127.0.0.1:8788/health
```

The launcher uses `~/.local/share/nostr-escrow/hosted` by default, not
the old standalone operator or a Gradle cache. It expects the existing
encrypted operator home, `bin/bitcoin-cli` and `core/`
(the parent of the running node's `regtest/`, or a link to that parent).
Override those paths with the variables below. The launcher uses the
operator home's `current/bin/nostr-escrow` when deployed. Only homes
without a `current` entry fall back to `build/install`; a dangling link
fails startup. It verifies storage and
authenticated reads before starting `screen -r escrow-bot`. Allow a few
seconds for `remote-inboxes-regtest` health. Do not rebuild the installation
while its worker is running. Keep private state and backups outside Git.

Gobot welcomes both traders on the first live message in a new mediated
listing chat. Its two encrypted copies and the incoming wrap are saved
together. No greetings for private DMs, old history or active contracts.
The operator review binds up to 32 authenticated messages per trader to
the exact listing, invitation, network and ordered roles. Discussion is
context, not authorization or a substitute for formal dispute evidence.

For an existing encrypted Regtest operator, start its PostgreSQL cluster
and disconnected Core first. Check recovery and pending deliveries before
switching transport: the same mailbox and nonce journal are reused.
Do not run another worker against this directory. Use an approved inbox
set shared with the clients, for example:

```sh
export LOCALPLEB_OPERATOR_HOME=/private/regtest-home
export LOCALPLEB_CORE_DATADIR=/private/regtest-core
export BITCOIN_BIN=/path/to/bitcoin/bin
build/install/nostr-escrow/bin/nostr-escrow --check-localpleb-inbox --auth-reads
```

This one-shot check validates the disconnected chain, encrypted identity,
encrypted mailbox and empty outbox, then authenticates a recipient read.
It verifies the operator's current signed list or signs a preview in memory.
It does not publish, process orders or start the settlement worker.

Only if the operator chooses to publicly advertise the hosted inbox, run
`--publish-localpleb-inbox <operator-hex-pubkey> --auth-reads` on the same
binary. This signs a public kind 10050 with a single `relay` tag. It verifies
the stored event, skips an identical list and refuses a different one.
It does not update other providers. Before starting the worker, the optional
`--check-localpleb-delivery <wrap-id> --auth-reads` verifies a prearranged
`LocalPleb delivery check` message in the newest 200 wraps from the
configured buyer, with exactly the three fixture participants as `p` tags.
Only this fixture check needs `LOCALPLEB_REGTEST_CATALOG` or
`LOCALPLEB_TESTNET3_CATALOG`, depending on the selected mailbox.
It prints only the verified rumor ID, not message contents, and never
processes orders. After registration, start the worker:

```sh
build/install/nostr-escrow/bin/nostr-escrow --regtest-bot --localpleb-inbox --auth-reads
```

This requires a signed kind 10050 list for each participant, including
the operator. Only configured, advertised destinations are eligible.
Startup does not publish an inbox list. `--auth-reads` explicitly authorizes
the encrypted operator to answer NIP-42 on its own recipient subscriptions
at `wss://nostr.read-books.org/inbox` only, including history pages and
reconnects. It never authenticates anonymous writes. The alternative
`--regtest-bot --remote-inboxes` accepts a comma-separated list in
`LOCALPLEB_REMOTE_INBOXES` for other providers without authenticated reads.
The HTTP monitor is not a Nostr relay. This
mode does not start Testnet3 or a local relay. Public reputation delivery
is off unless explicitly enabled as described below.

## Testnet3 Core

Android and Wasm use Blockstream. Gobot uses **only the operator's Core**
for Testnet3, in both local and hosted relay modes. Keep RPC on loopback
(`127.0.0.1:18332`), with `txindex=1`, a synced tip and active peers.
Use Bitcoin Core 29 with wallet support. No inbound RPC, walletnotify,
ZMQ or explorer fallback is required.

Run `./gradlew installDist` for a development install. Use the same release
for the checks and worker. By default Gobot runs `bitcoin-cli` on this
machine. If Core is on another machine, set these two variables in the
operator environment before starting Gobot:

```sh
export LOCALPLEB_TESTNET3_SSH=blackbox
export LOCALPLEB_TESTNET3_CLI=/absolute/path/on/node/to/bitcoin-cli
bot=build/install/nostr-escrow/bin/nostr-escrow
"$bot" --check-testnet3
```

The SSH host must already be trusted and support noninteractive login.
Use a dedicated account with an owner-only `~/.ssh` directory. SSH reuses
its connection for 30 seconds. The CLI reads its normal node-local
configuration; RPC passwords and cookies do not travel to the bot. RPC
parameters, including signed transactions, go over stdin.

**One-time provisioning on the node**, after checking the network and
`listwalletdir`: create a new blank watch-only descriptor wallet only
if `gobot-testnet3-watch` does not already exist.

```sh
bitcoin-cli -testnet -rpcconnect=127.0.0.1 -rpcport=18332 -named createwallet \
  wallet_name=gobot-testnet3-watch disable_private_keys=true blank=true \
  descriptors=true load_on_startup=true
```

For an existing unloaded wallet use `loadwallet gobot-testnet3-watch true`
instead. Check `"$bot" --check-testnet3-wallet` from the bot host. Gobot
requires this exact wallet, private keys disabled, no external signer, no
scan in progress and the same processed tip as Core. It does not create,
load, unload, sign with or unlock wallets. When multiple wallets are loaded,
use `-rpcwallet=mediator_wallet` explicitly for unrelated funding operations.

Gobot imports an inactive `addr(...)` descriptor for each approved escrow
before issuing the quote and checks existing contracts at startup. The
descriptor timestamp comes from the signed order, not the restart time.
Core may rescan historical blocks. Keep watch-wallet backups current after
imports. These descriptors reveal contract addresses, not participant keys.
The worker polls every minute and rechecks before settlement. It validates
the exact UTXO against transaction bytes, checks the active block and uses
txindex for releases and both trader recovery outcomes, even after a sweep.
RPC failures pause verification; a timeout does not establish non-payment.
Check the original txid before retrying. Never replace the encrypted order
database or nonce journal with a wallet backup.

## Hosted Testnet3

Complete [Testnet3 Core](#testnet3-core) first. For the **same** mediator operating both networks, use one hosted process
instead of running two bots. Stop the previous worker before switching.
Keep the existing Regtest home and set the absolute Testnet3 home:

```sh
export LOCALPLEB_TESTNET3_HOME=/private/testnet3-home
export LOCALPLEB_PUBLISH_RATINGS=0
sh scripts/start_gobot.sh --with-testnet3
curl -fsS http://127.0.0.1:8788/health
```

The launcher checks both existing stores and authenticated reads before
starting `--marketplace-bot --localpleb-inbox --auth-reads`. Verify the active
release supports these flags. Health should report `remote-inboxes-marketplace`
and both chains. The default launcher remains Regtest-only. Both encrypted
homes must hold the same mediator identity. Hosted catalog environment
variables are ignored by the worker, including the old `--catalog-bot` alias.
One NIP-42 reader handles history and live delivery; each mailbox validates
the order network and keeps its own settlement monitor and pending copies.
Do not switch a local mailbox to the hosted transport with pending replies.
An existing Regtest `ratings-auto` marker does not opt Testnet3 into public
ratings. Choose `0` to pause publication or `auto` after approval for both.

For a **Testnet3-only** operator, use the dedicated home and variables in
the Testnet3 section. With the encrypted cluster started and verified, use
`--check-localpleb-inbox --auth-reads` and the separate registration step
above if needed. Run `--testnet3-bot --localpleb-inbox --auth-reads` instead
of `--testnet3-bot --local-relay`. Health is on `127.0.0.1:8789/health`.
Never start this mode alongside the combined bot.
Keep ratings off for a single-chain worker if this issuer has a combined history.

To roll back before accepting live Testnet3 orders, stop the combined
worker, restore the previous release selection and run the launcher without
`--with-testnet3`. Keep both databases and the watch wallet intact. If there
are live Testnet3 obligations, keep a compatible monitor operating for them;
Regtest-only mode cannot settle them. Do not publish single-chain scores
over a combined issuer history.

## Local rehearsal for Regtest and Testnet3

LocalPleb's `scripts/start_local_escrow.sh` uses `--catalog-bot --local-relay`.
The operator runs one process with one Nostr identity, one offline catalog,
one NIP-17 subscription and one paced sender. There is no extra chat for
disputes. By default new requests must match the signed network and catalog. Later
messages refer to orders in that network's encrypted mailbox.

Build `./gradlew installDist`. Use two **different** private operator homes,
each with its own encryption keys, PostgreSQL cluster and nonce journal.
For new installations only, initialize each encrypted mailbox with the same
test Nostr identity file, following the network-specific instructions below.
Never replace an existing identity or copy one chain's database to the other.
If existing identities differ, keep operating those mailboxes separately.

Start or resume both encrypted clusters, disconnected Regtest Core and the
local relay with the signed kind-10050 inbox announcements. Then run:

```sh
export LOCALPLEB_OPERATOR_HOME=/private/regtest-home
export LOCALPLEB_TESTNET3_HOME=/private/testnet3-home
export LOCALPLEB_CATALOG=/private/catalog-policy.json
export LOCALPLEB_CORE_DATADIR=/private/core-data
export BITCOIN_BIN=/path/to/core/bin
build/install/nostr-escrow/bin/nostr-escrow --catalog-bot --local-relay
```

The shared policy uses the [Regtest catalog format](#regtest). Only include
listings and direct-order limits approved for **both** test networks. The
combined command does not merge per-chain catalog files. It acquires both
maintenance locks, checks the two encrypted identities against the catalog
and reconciles both chains before serving. Both chains must be available
at startup. Testnet3 requires [its own Core](#testnet3-core).

`GET http://127.0.0.1:8788/health` reports `local-catalog` and both network
names after startup, not live chain freshness. HTTP quotes, previews, status
and transactions remain Regtest-only. In the local console, use the original
order ID. Unknown or ambiguous IDs are rejected. Check the network shown
by `review` before deciding. Do not start another bot or a preauthorization
desk for this identity. Stop the combined process before maintenance on
either home. Use that home's network-specific settings for backups.

## Testnet3 only (experimental)

Complete the [Core checks](#testnet3-core) first. The local command below uses the
existing local NIP-17 relay. For hosted delivery see [Hosted Testnet3](#hosted-testnet3).

For a new Testnet3 deployment use a test identity file (mode 0600,
`NOSTR_PARTICIPANT_NPUB` and `NOSTR_PARTICIPANT_NSEC`) matching the approved
operator and signed test listings. Use a dedicated Testnet3 home. For combined
mode, stop after `--verify` and use the combined command above instead of
starting this separate bot.
In a dedicated shell, with `IDENTITY_FILE` and `CATALOG_FILE` set to absolute
paths, run from this repository:

```sh
export LOCALPLEB_ESCROW_CHAIN=testnet3
export LOCALPLEB_OPERATOR_HOME="$HOME/.local/share/nostr-escrow-testnet3"
export LOCALPLEB_TESTNET3_CATALOG="$CATALOG_FILE"
python3 -B scripts/migrate_postgres.py --secure --start
# First initialization only, never for an existing mailbox:
python3 -B scripts/migrate_postgres.py --secure --init-empty "$IDENTITY_FILE"
python3 -B scripts/migrate_postgres.py --secure --verify
build/install/nostr-escrow/bin/nostr-escrow --testnet3-bot --local-relay
```

Keep these variables set for all database operations. The private cluster
is under `testnet3-bot/secure-pg`. The process uses loopback port 8789 and
the existing dispute console. It submits signed transactions to Core
only after LEP authorization. It does not sweep fees. Preserve the database,
keys and one-use nonce journal; never roll a signing device back to a snapshot.

The optional `regtestSellers` catalog maps up to 20 additional seller
public keys (hex) to 1-10 signed products each. These approvals only cover
the exact seller-last Regtest listings with the pinned initiator, not
direct orders, older protocols or Testnet3.

## Generic Regtest admissions (opt-in)

For a local rehearsal, add `genericRegtestSince` to the operator's offline
catalog JSON as a positive Unix timestamp in **seconds**. Set it once at
activation (`date +%s`), not on each restart. Use the same `--catalog-bot
--local-relay` or `--regtest-bot --local-relay` command as before. The
catalog remains the authority for pinned orders and Testnet3. No live
marketplace query, seller inventory import or trader registration is needed.

On disconnected Regtest only, additional authenticated seller-last v6
requests created at or after activation may come from either listing
direction or be listing-free agreements. The signed listing must be from
one of the two traders. An author who funds must explicitly sign that
direction. The existing LEP amount, network, role, time, fee and nonce
checks still apply. A counterparty needs a reachable NIP-17 inbox and
their own keys to participate; receiving a contract does not mean they
accepted or delivered anything. Admission does not pay or score an order.
With [automatic ratings](#automatic-marketplace-ratings) enabled, a newly
admitted escrow can count only after a qualifying confirmed settlement.

Limit the pilot to 32 unexpired generic requests across the mailbox and
30 per initiator, including completed requests until their original
deadline. Capacity and ambiguous-direction refusals are non-payable
`escrow.update` / `declined` replies to the requester only (at most 32 per UTC request
day). They reference the exact initiation and carry `capacity_reached` or
`funding_direction_required`. Replays do not create a contract. A new
purchase needs a fresh invitation. Invalid, stale, pre-activation or wrong-chain requests do not
trigger these replies. The pilot does not authorize preapprovals, Testnet3
orders or legacy requests. Public rating delivery is a separate opt-in.

Remove `genericRegtestSince` and restart with the catalog to close the
pilot to new requests. Already admitted orders retain their admission
in encrypted storage for fulfillment and refund under their original
conditions. Use a build that understands the new `genericRegtest` order
field for recovery; do not downgrade the mailbox after accepting an order.

## Regtest

`--regtest-bot --local-relay` opens the PostgreSQL mailbox in recovery mode
unless `LOCALPLEB_REGTEST_CATALOG` points to an operator-approved JSON file
with `buyer`, `seller`, `operator` (hex public keys) and `listings` (signed
kind-30018 events). `buyer` is the BTC funder and `seller` the payout
recipient, regardless of who published the listing. A buyer-authored
listing requires signed `localpleb_direction` of `BUY_WITH_BTC` or `SELL_BTC`
and a seller-last v6 order with the exact approved responder. A response
in chat does not authorize funding. Legacy listings without a direction
and the separate preauthorization desk remain seller-authored only.
Optional `directLimitSat` allows direct orders between
the pinned parties up to that amount; omitted or zero disables them.
Use a separate disposable operator home and disconnected Regtest node.
Only fresh precommitted LEP orders are admitted. The bot issues the contract,
watches funding and reports settlement in the same chat. No seller setup
round is required. This is not a v6 preauthorization. The separate v6 desk
cannot service these orders. The console shows the separate service output
for applicable payouts. Preserve authenticated order references for offline
recovery of `operator-fee` outputs. The bot does not sweep them.

For seller-last v6 orders the catalog bot signs only payouts on the key path.
New regtest.22 orders allow the seller to send `escrow.refund.consent`
instead of fulfillment. The bot stores the authenticated gift wrap in the
encrypted mailbox. At 144 confirmations it rechecks the consent and deposit
before signing the initiator + mediator leaf. The initiator must claim.
Without consent a dispute requires operator review. Both refund outcomes
pay the committed 1% service fee unless below dust. Only confirmed agreed
refunds count positive for both traders; a dispute loss counts negative
for the losing trader. Earlier orders retain their original fees.
The bot observes already submitted regtest.20
key-path refunds but will not resubmit them or give them trade credit.
The 1,008-block trader-only emergency leaf is unchanged.

The catalog bot saves a one-use encrypted seed in
`regtest-bot/async-v6-nonces/` before quoting. Do not copy, roll back or
restore this directory from backups. Keep its `.used` markers. PostgreSQL
stores the public nonce and committed reply copies, not the seed. The bot
burns the seed before signing; interruption before the SQL commit can block
immediate settlement. Do not retry with an old seed. Review the delayed
recovery paths instead. Never run multiple writers for the same operator.

`PreauthorizationDesk` is a separate v6 Regtest component, not an enabled
v5 inbox route. It requires a locally reviewed plan, witness-free native
SegWit funding skeleton and authenticated invitation, proposal and trader
nonce wraps. It checks the deposit and disconnected node, generates its
nonce last, signs once and atomically saves the encrypted replies before
returning them. No nonce seed, secret nonce or signed parent is journaled.
The wallet still validates its complete parent, fee and signatures.

An exact request retry returns the original four encrypted deliveries.
Renewal requires explicit local selection of the current attempt to
replace, fresh trader public nonces and unchanged funding and settlement.
An old signature is not revoked. Local files alone cannot detect a consistent
rollback of the entire operator home. Dispatch checks retained relay evidence
before issuing or resending an approval.
Do not use it as an automatic production signing endpoint.

### Interrupted v6 writes

Keep `v6-approvals/` and `v6-checkpoints/` together in the operator home.
The desk stages a self-encrypted `.pending` record, persists a SHA-256
checkpoint of its ciphertext, then promotes it to `.json`. Each stage uses
atomic replacement and directory sync under the operator lock. The pending
record binds the preceding ciphertext digest. A retry completes a matching
interrupted write before evaluating the request, including when an older
request arrives first. No reply leaves the desk before commit.

After interruption rerun the same locally approved command. If the desk
reports a missing or stale record, stop and reconcile the two directories
against a trusted backup. Do not delete markers or pending records to retry.
Older authenticated records without a checkpoint are enrolled on first use;
this cannot detect a rollback predating enrollment. The sibling checkpoints
detect restoring only one side, not malicious control of both directories.

### Relay rollback check

Both dispatch commands read a bounded page from the existing private
mediator inbox, including when the operator supplies exact request IDs.
An incomplete or full page blocks authorization. After committing locally,
the desk publishes and reads back one self-addressed NIP-17 receipt before
delivering any trader replies. It contains the invitation and order references,
attempt ID and a digest of the four encrypted replies, not the database or
private signing material. The traders still receive two wraps each.

The desk retains the exact receipt and remembers earlier receipt IDs across
renewals. If the relay has a self-authenticated receipt for this invitation
that local history cannot account for, stop and reconcile against a trusted
backup. Do not clear the relay or start with an empty operator home. No relay
event authorizes a replacement. Exact retries restore missing copies with the
original event IDs. Pre-receipt records acquire a receipt on exact replay.

This only detects retained evidence. An empty, reset or selectively filtered
relay cannot prove that an approval was never issued. Keep a single operator
home per identity; independent concurrent homes are not coordinated by this check.

### Read-only v6 dispute review

Either trader can send `/dispute reason` and `/evidence details` as text
in the original three-person order chat. With the same environment and
locally reviewed terms as private dispatch, run:

```sh
bin/nostr-escrow --review-dispute-v6 /absolute/path/to/policy.json 17879 7777
```

The first port is the private setup relay; the second is the existing
loopback chat relay (default 7777). Both reads are finite. No event is
published. The operator must have the committed approval, matching private
receipt, a live confirmed deposit and the original chat terms notice.
The report binds both traders' evidence to the invitation, listing, order,
attempt and funding outpoint. The digest identifies the reviewed snapshot,
not an award. Treat the report as private; do not redirect to public logs.
An omitted relay message cannot be detected from this view alone.

The review accepts up to 32 distinct dispute and evidence entries. A full
relay page or a pending approval blocks review. CSV runs from the funding
confirmation, not the complaint. Review cannot freeze an output, revoke
a signature, issue an award, sign a spend or broadcast a transaction.

### Negotiated cancellation of a funded order

For an undisputed refund, both traders must independently approve the
same refund in the original order chat. Compare the transaction ID shown
in both approvals. After 144 funding confirmations, explicitly run:

```sh
bin/nostr-escrow --cancel-regtest-v6 policy.json 17879 7777 REFUND_TXID
```

The desk verifies both seals, current attempt, deposit and exact refund,
then commits the encrypted approvals and refund authorization before
delivery. Retry the same command after a delivery interruption. It cannot
replace a committed dispute outcome. No Bitcoin transaction is broadcast.
Only the initiator can complete this refund. Unlike a dispute refund,
confirmed voluntary cancellation counts positively for both traders.

### Mediator decision

If the terms were fulfilled, select `payout`; otherwise select `refund`.
Use the evidence digest and corresponding transaction ID from the report.
The operator alone makes this decision. After 144 confirmations:

```sh
bin/nostr-escrow --award-dispute-v6 policy.json 17879 7777 payout EVIDENCE_DIGEST PAYOUT_TXID
```

This signs the selected Bitcoin transaction and sends the mediator's
signature to the original three-person chat. It does not broadcast. Only
the recipient can complete this script path. Retry the exact same decision
after interrupted delivery. The desk rejects a different outcome or new
signing round once committed. This cannot revoke a previously signed spend.

### Automatic marketplace ratings

One NIP-85 kind 30382 per trader, signed by the existing mediator. The
`d` tag is the trader's hex public key, not an order or network. The
combined catalog worker gathers eligible orders across the encrypted
Regtest and Testnet3 mailboxes, then rebuilds one score. Ambiguous IDs,
different issuers or a missing refresh for an approved source pause the
batch. A reorg removes only the affected contributions. If eligibility
changes later, update the operator's selection, not the Nostr address.

For automatic development ratings set `LOCALPLEB_PUBLISH_RATINGS=auto`
at startup. For persistent activation with `scripts/start_gobot.sh`, use
an empty owner-only `regtest-bot/ratings-auto` file under the operator home.
An explicit environment setting overrides this marker. Start with `0`
to stop hosted publication. Do not combine automatic mode with a manual
order list or a separate signing identity. Inform participants that
confirmed development outcomes contribute to public trader scores.

Only new escrows admitted while automatic mode is on are enrolled. The
encrypted mailbox journals enrollment with the contract. Existing orders,
replays, greetings and private purchases are not enrolled retroactively.
Restart does not reset enrollment. Neither a new order nor a pending spend
earns credit. The worker signs cumulative replacements once confirmed.
One worker must own the complete history for a given issuer.
Use the combined catalog command for
two chains; never let a single-chain worker replace their combined totals.

### Manual pilot alternative

With both traders' consent, place the **complete** set of approved
order IDs (not listing or transaction IDs) in `rating-orders.txt` inside
the active `regtest-bot` directory (also for combined mode), or in
`testnet3-bot` for a Testnet3-only worker. Use 1-32 distinct lowercase 64-hex
IDs, one per line, mode `0600`. Replace the file atomically; for example,
with `dir` set to that directory and two approved orders:

```sh
tmp=$(mktemp "${dir:?}/.ratings.XXXXXXXX") &&
  printf '%s\n' "${order1:?}" "${order2:?}" > "$tmp" &&
  mv "$tmp" "$dir/rating-orders.txt"
```

`LOCALPLEB_RATING_ORDERS` overrides this file with a comma-separated list
for the process lifetime. **Migration:** the old periodic worker required
`LOCALPLEB_RATING_IDENTITY_FILE`. If it is still set, automatic publication
is disabled rather than silently changing issuers. Review the approvals
and unset that variable before starting the bot to publish as the mediator.

The worker checks once per minute. Missing, empty, malformed, duplicate,
unknown or non-private approvals pause publication without withdrawing
existing scores. A valid replacement list removes omitted orders from
the next totals. Chain refresh must complete before publication. A
confirmed cooperative payout or agreed refund credits both traders; a
confirmed dispute counts only against the loser. A reorg retracts just
the affected contributions. Removing a file stops future syncs; it does
not delete prior assertions from the relay. Never run multiple writers
for the same issuer and marketplace.

### Public rating delivery

Local modes default to `ws://127.0.0.1:7777`. Remote inbox mode defaults
to no publisher. `LOCALPLEB_PUBLISH_RATINGS=auto` (new admissions) or
`LOCALPLEB_PUBLISH_RATINGS=1` (manual list) sends the totals to
`wss://nostr.read-books.org` instead. The issuer's
public key must be in the market's `mediators.allow`. Never run separate
workers for subsets of the same issuer's history: use the combined bot.
Neither the issuer nor the market is derived from inbox advertisements.
For a complete approved batch the publisher checks
the latest verified assertion on each market and sends the same signed
copy only to markets missing that revision. Incomplete reads pause the
batch. A zero-count withdrawal has no rank.

The publisher reads 100 events **per page**, not per issuer. It repeats
the oldest second on full pages so tied events cannot be skipped. If a
whole page shares a timestamp, it requests up to 600 events ending at
that second and waits for the relay's end-of-stored-events marker. A
missing boundary, 600 events in one second, or a read exceeding the
one-minute budget per market leaves the batch for retry without writes.
New writes are paced below five per second on hosted markets and below
100 per second on loopback. These checks do not block escrow processing.

A signature authenticates the mediator's statement, not public proof of
the underlying trades. Development totals may include test coins. No
transaction, order, network, counterparty or chat data is in the assertion.
The two-market test uses disposable keys and maps both example URLs to
private loopback fixtures.

### Standalone v6 marketplace ratings (opt-in Regtest)

`KeyPathRegtestTest.multiSellerRatingPilot` runs a separate exercise using
fresh Core, encrypted PostgreSQL and a temporary relay. By default it uses
fresh traders. The optional `LOCALPLEB_RATINGS_FIXTURE` points only to
LocalPleb's disposable `ratings-market` test directory (20 BIP-39 test
clients, signed NIP-15 events and the test mediator's `demo-issuer.env`
with its matching `demo-issuer.pub` hex key). Never point it at user accounts or set
it on a running service. `LOCALPLEB_RATING_EXTRA` selects 0-10 additional
payouts. The test exports a full signed seller snapshot after checking
reversal and reinstatement; it does not contact a live marketplace.

Use the same operator identity, home, private relay and disconnected Core as
dispatch. `pilot.json` is a JSON array of 1–32 local v6 policy objects
(`{"terms": ...}`). The terms identify the orders; the current attempt and
outcome come from authenticated records, never from the file. Include the
complete consenting pilot, not just the trades in the latest batch.

```sh
bin/nostr-escrow --ratings-regtest-v6 pilot.json 17879
```

This previews the aggregate locally. To publish, set `LOCALPLEB_RATING_ORDERS`
to the exact comma-separated order IDs and leave `LOCALPLEB_RATING_IDENTITY_FILE`
unset. The mediator signs under the operator lock. Never reuse an issuer with
another pilot: each batch replaces that issuer's entire snapshot.

```sh
bin/nostr-escrow --publish-ratings-regtest-v6 pilot.json 17879 7777
```

Only signed NIP-85 kind 30382 user totals go to the marketplace loopback
relay. This is a one-shot batch, not a subscription. Repeat after chain
changes and before the 30-day expiry. A failed batch may have delivered
some assertions; retry the full set. Core must have unpruned block history.
This bounded pilot scans backwards for settlements without requiring txindex.
Neither a mediator decision nor a mempool spend changes a rating. A confirmed
key-path settlement credits both parties; a confirmed matching decision
counts only against the losing party. Unknown and trader-only paths are
unrated. Missing local approvals or required relay receipts block the batch.

### Unattended v6 catalog rehearsal (disconnected Regtest only)

This command is for v6 invitations, not new precommitted LEP checkout.
After authorization a separate worker watches the exact approved outpoint
and signed parent on tip or mempool changes. On restart the desk rediscovers
orders from the group relay, checks the saved approval and private receipt,
and resumes observation without creating another signature. Keep both relay
histories and the complete operator home. Observations are local diagnostics,
not new chat messages or SQL rows. `NOT_SEEN` and `UNRESOLVED` are not
permission to pay again. Confirmation is reversible after a reorg.

`bin/nostr-escrow --rehearse-catalog-v6 catalog-policy.json 17879` polls
the operator's sealed group invitations on loopback 7777. The local policy
pins `buyer`, `seller`, `operator` (hex public keys) and `listings` (up to
ten complete signed kind-30018 events). Only use disposable identities.
The operator must approve this file before startup. The desk rebuilds the
reference from the local listing ID, title and invitation salt, checks the
price and fixed 308-sat mining fee, then requires the matching private
invitation, funding plan and both traders' nonces via the normal v6 checks.
The relay cannot choose the catalog or request replacement. No cancellation,
dispute decision, trader signature, funding, broadcast or rating publication
is automated. Keep the private relay running throughout a trade.

### Private v6 dispatch (Regtest)

The one-shot command signs one locally approved request, not every request
in an inbox. Use a dedicated loopback `nak` relay, a disconnected Core
datadir and a separate operator home. Port 7777 is reserved for the
marketplace and refused here. There is no relay discovery or public fallback.
Set `ESCROW_IDENTITY_FILE` to the owner-only operator identity file,
`LOCALPLEB_OPERATOR_HOME` to the persistent private rehearsal directory,
`BITCOIN_BIN` to the Core binary directory, and `LOCALPLEB_CORE_DATADIR`
to the isolated node directory. `LOCALPLEB_CORE_RPC_PORT` defaults to 18788.

```sh
bin/nostr-escrow --sync-regtest-v6 /absolute/path/to/policy.json 17879
```

`policy.json` contains `{"terms": ...}` using the independently agreed
`PreauthorizedEscrow` fields below. First run after the invitation: send the
complete contract to both traders. Run again after the funding setup, proposal
and both public nonces arrive: verify and authorize the exact spend. For an
initial attempt, the policy can optionally pin `attempt`. Multiple distinct
setups require explicit selection. For renewal, set both `attempt` and
`replaceAttempt` in the local policy. No relay message authorizes renewal.
Discovery fails closed at 100 gift wraps for the recipient. Use fresh
disposable infrastructure for rehearsals; never clear an ongoing order.

For manual recovery using exact incoming event IDs, the alternative is:

```sh
bin/nostr-escrow --dispatch-regtest-v6 /absolute/path/to/review.json 17879
```

The operator creates and checks the local JSON approval. Do not run a file
supplied by a relay participant as the approval. The root fields are:

- `terms`: the LEP `PreauthorizedEscrow` object (`invitation`, `initiator`,
  `counterparty`, `mediator`, `sats`, `refund`, `mining`).
- `funding`: `txid`, integer `vout` and `signedHash` (SHA-256 of the signed
  funding bytes). `skeleton` is the witness-free transaction in lowercase
  hex. Never include the signed parent or secret material.
- `attempt`: the 32-byte signing attempt ID in lowercase hex. Only supply
  `replaceAttempt` to explicitly replace the previously approved attempt.
- `invitationId`, `proposalId`, `initiatorNonceId`, `counterpartyNonceId`:
  distinct outer kind-1059 event IDs addressed to the mediator, not rumor IDs.

The relay must retain these four incoming events for retries. The desk
authenticates the sealed messages against the local approval. Dispatch
checks existing deliveries, sends only missing encrypted copies and reads
them back. Relay retention does not prove that a trader saved the response.
On interrupted delivery rerun the same command with the same home and
approval. If an unsigned trader nonce is lost, use a fresh ceremony instead.
The command never funds or settles an escrow.

```sh
LOCALPLEB_CORE_TEST=1 BITCOIN_BIN=/path/to/core/bin NAK_BIN=/path/to/nak \
  ./gradlew test --tests '*KeyPathRegtestTest.v6*'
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

The workflow checks out the `Mrwh0/lep-protocol` release tag, verifies its
release hashes and publishes to the runner's Maven Local only. The protocol
commit must be available to the runner before pushing the mediator. The
default GitHub token cannot read a different private repository.

For the optional Android buyer / Chrome seller integration, follow the
`Isolated Android buyer` section of `docs/plans/offline-seller-regtest-plan.md`
in the matching localplebKMP checkout. `LOCALPLEB_ANDROID_BUYER` selects an
explicit physical ADB serial and opts into the two `PhysicalBuyer` tests.
Without a serial the backend suite runs without device tests. Selecting
a phone without `LOCALPLEB_WASM_CLIENT` fails instead of silently skipping.
The tests expect the separate `com.localpleb.shared.asyncbuyer`
instrumentation package already installed; they never install or reset apps.

### Backend settlement checks

With the pinned LEP artifact installed, set `BITCOIN_BIN` to the directory
containing `bitcoin-cli` and `bitcoind` and `NAK_BIN` to the local nak
executable. Use the encrypted PostgreSQL test prerequisites. No phone, UI,
active operator home or existing relay is needed.

```sh
LOCALPLEB_PG_TEST=1 LOCALPLEB_CORE_TEST=1 ./gradlew test \
  --tests '*KeyPathRegtestTest.asyncV6*' \
  --tests '*KeyPathRegtestTest.concurrentSellerLastSettlements' \
  --tests '*OperatorInboxTest.liveOperatorResubscribesAfterRelayRestart' \
  --tests '*ReputationTest*'
```

Expect ten tests with no skips. The batch interleaves two payouts and two
agreed refunds for the same listing, reopens the encrypted mailbox, checks
signed kind-30382 counts across a reorg, then spends the four recovered
fee outputs to a new disconnected Core address. The live listener test
restarts a separate loopback relay and checks delivery of a queued copy.
These are test fixtures, not an automatic fee withdrawal or a live issuer.
Update the checkout ref, version and JAR hash together when upgrading LEP.
There is no Gradle switch to build against a previous protocol version.

Tests use PostgreSQL on temporary Unix sockets, disconnected Bitcoin Core
29.0 and a loopback `nak` relay. A skipped JVM test fails CI. Only the
distribution ZIP and checksum are uploaded; CI does not deploy the service.

## Storage by command

- `--catalog-bot --local-relay` requires both encrypted homes. It does not
  initialize either mailbox or use plaintext files as a fallback.
- `--regtest-bot --local-relay` opens the encrypted PostgreSQL mailbox for
  existing orders and approved catalog requests. It does not fall back to CSV or create a blank mailbox.
- `--rehearse-catalog-v6` and the v6 dispatch commands still use separate
  approval and checkpoint files under `regtest-bot`. PostgreSQL backups do
  not cover these files. Back them up together with the writer stopped,
  preserve the private relay history and protect `ESCROW_IDENTITY_FILE`.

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
export LOCALPLEB_CORE_DATADIR=/path/to/disconnected-core
export BITCOIN_BIN=/path/to/bitcoin/bin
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

Gobot welcomes both traders on the first live message in a new mediated
listing chat. Its two encrypted copies and the incoming wrap are saved
together. The operator does not greet old history on startup, private
DMs, or an existing order. The welcome is not part of the traders' evidence.

For listed trades the encrypted catalog bot can also show available
three-person discussion in `review`. It checks the authenticated sender,
ordered roles, network, exact listing and random `order_id` for pre-contract
messages (`localpleb-trade-chat` = `v2:<network>:<order_id>`). Simultaneous
purchases by the same traders have independent reviews. Discussion alone
never reserves a contract or starts a signing round.

For LEP regtest.30 and later orders, use that same customer ID in the console,
CSV and encrypted order index. The first accepted initiation fixes the
canonical `init_event_id` (`e` in replies); another initiation cannot
overwrite it. A declined ID cannot be readmitted on retry. Historical
orders still use their original event-based IDs. Upgrade all readers
before new purchases; do not migrate stored records or run a second worker.
The mailbox retains original encrypted wraps, up to 32 context messages per
trader per discussion, with a separate limit of 1,500 discussions. Relay
gaps, older clients and storage limits can leave context incomplete.
The review token covers context IDs as well as formal evidence. Group chat
is untrusted testimony, not a command, proof of delivery or consent. It
does not replace the explicit `/evidence` required for an award. Never
export private messages to an external reviewer without authorization.

For a v5 spend broadcast by the traders, use `settlement ORDER_ID` in the
local console. Startup and the funding worker check missing deposits against
both expected transaction IDs and the actual witness. Only confirmed matches
appear. LEP regtest.12 persists `COMPLETED` or `REFUNDED` and sends encrypted
`traders-v5` notices with the public witness signatures. These are observations,
not signed releases, and do not affect ratings. On a reorg, a newer revision
reports `OUTPUT_MISSING` if the deposit is still unavailable, or the observed
funding state if it returns. Reconfirmation restores the outcome. Unknown spends,
multiple observed deposits and missing funding records remain unclassified.
The backwards block scan is intended only for small disconnected Regtest chains.

If a queued release loses the outpoint, the mediator suspends submission,
keeps the signed copy for identification and checks for a confirmed trader
spend. If the original deposit becomes spendable again but the previously
observed settlement is absent, `SETTLEMENT_HELD` permits only `/status`.
Do not pay or sign again. A prior signature is still valid; inspect Core and
coordinate with both traders. The mediator can recognize either transaction
on a replacement branch without broadcasting the suspended release.

For a fresh manual check, use `settlement ORDER_ID HEIGHT TXID`
in the local console. Supply the spending transaction's block height and ID.
The mediator needs one distinct confirmed deposit in its authenticated order
history. It checks both transactions on disconnected Core, reconstructs the
fee-bearing payout or eligible fee-free outcome, and checks the trader leaf
witness. A rejection is inconclusive, not evidence of fee avoidance. Repeat
after a reorg. This inspection does not change order status, rate either
trader, send messages or broadcast transactions.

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
