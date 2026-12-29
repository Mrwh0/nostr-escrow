# Testnet3 operator node

Android and Wasm continue to use Blockstream. Gobot uses the operator's
Bitcoin Core for Testnet3 in both relay modes, with no explorer fallback.
Run bitcoin-cli beside Core (locally or over authenticated SSH). Keep RPC
on loopback, credentials on the node, and Regtest on its own disconnected
Core instance. Do not change LEP, private delivery, or wallet derivation.

Require the Testnet3 genesis, a synchronized txindex, peers, a stable tip
and a separate loaded, watch-only descriptor wallet. Import only public
escrow addresses after admission checks. Reconcile existing contracts on
startup. Validate wallet candidates against the transaction bytes and live
UTXO set. Check signed releases and both deterministic recovery outcomes
against indexed transactions, including after outputs have been swept.
Only send already-authorized transactions; never unlock a funding wallet.
Pass the original verified order to release inspection on replay, refresh
and broadcast. Use LEP's funding validation against the indexed output and
live confirmations instead of hardcoding a second mediation delay.

Exercise the RPC adapter with a disposable Core and encrypted mailbox,
including reorgs, restart, ambiguous deposits, wrong chain, lagging wallet
and failed RPCs. Check the operator node read-only before provisioning.
Pause on failure. Roll back to Regtest-only service without rolling back
encrypted order databases, nonce journals or wallet state.
