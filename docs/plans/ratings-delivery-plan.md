# Mediator rating delivery

1. Verify each settlement against its own chain. Merge both mailboxes
   for the same mediator before reducing by trader public key. If either
   source is incomplete, pause instead of publishing a partial history.
2. Keep the loopback pilot and add opt-in marketplace delivery. Publish
   one kind 30382 per trader with a bare hex d, never a network marker.
   Never use inbox discovery, wallet keys or a chain override.
3. For a complete approved snapshot, reconcile each market's verified
   assertions. Sign once per trader, repair missing copies with the
   original event, and replace a withdrawn score with a rankless zero.
   Never sum counts from relays. A failed read is not an empty page.
4. Test partial delivery, restart, invalid profiles and chain reversal
   with disposable keys and local relays. These are mediator attestations,
   not public proof of settlement.
5. Automatic development mode enrolls a newly accepted escrow in the
   same encrypted commit as its first contract. Do not infer eligibility
   from timestamps, old orders or a later replay. Preserve manual mode
   for isolated pilots. Recheck both sources before replacing any scores.
6. Read the complete issuer history in bounded pages before any writes.
   Repeat the boundary second and deduplicate event IDs. For a crowded
   second, require a complete, bounded relay response before advancing.
   Pace large batches so Gobot never creates an unpageable timestamp.
   Exercise the 100th subject, restart, withdrawals and a failed later page.

## Verification

The focused suite passed 12 tests without skips, including the combined
encrypted catalog, disconnected Regtest settlements, a Testnet3 payout
with simulated Esplora responses, and reorg recovery. Two isolated relays
recovered the same signed event after partial delivery. Three cooperative
settlements and one dispute loss produced a single 75% / 4 trades score
for the losing trader and three positives for the other party.
