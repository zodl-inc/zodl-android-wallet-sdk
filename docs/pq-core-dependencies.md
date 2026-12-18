# Post-quantum migration: what we wait for from core

The PQ members of `Synchronizer` (`getPqTransparentAddress`, `proposePqMigration`, `getPqMoveFee`,
`provisionPqReceivers`, `AccountBalance.pqTransparent`, `TransactionOverview.pqTransparentReceived`) are backed by
librustzcash in `SdkSynchronizer` and `SlipstreamSynchronizer`. Nothing is mocked. What is still open, and the facts
the app has to know, is listed here. Places that wait on librustzcash carry an `UPSTREAM(lrz): ...` comment:

```
git grep -n "UPSTREAM(lrz)"
```

| Topic | Where | Status |
|---|---|---|
| PCZT for PQ receivers (Ledger, Keystone) | `CreatePcztFromProposalException`, `UPSTREAM(lrz)` in `backend-lib/src/main/rust/lib.rs` | Open: librustzcash fails with `PcztError::PqReceiverNotSupported`, so a hardware-wallet account cannot pay a PQ receiver or move to one |
| No PQ pool in core | `TransactionPool.PQ_TRANSPARENT`, `Proposal.amountDrawnFrom`, the deprecated `Proposal.usesPqTransparentInputs` | PQ coins are transparent-pool coins received on PQ P2SH receivers, so `proposal.proto` never has a PQ pool and the SDK cannot mark a PQ input; `amountDrawnFrom(PQ_TRANSPARENT)` is always zero. The payment proposal of a seed account takes transparent inputs only from PQ receivers (`quantum_safe::pq_spend::spend_policy`), so an app reads the transparent draw of a payment proposal as its PQ draw. Shielded and transparent inputs can share one transaction |

## Availability gate

`SdkSynchronizer.getPqTransparentAddress`, `proposePqMigration` and `getPqMoveFee` ask one gate before they
answer. The backend's `quantumSafeConditions` (JNI, `backend-lib/src/main/rust/quantum_safe/`) reports two
conditions for the account:

- the account is derived from the wallet's seed (an account imported from a viewing key has no PQ keys);
- NU8 is active at the block after the wallet's chain tip (never for a wallet that has not scanned).

The network is not a condition: mainnet is gated by NU8 like every other network, so the move, the PQ address and the
PQ history lookup are available on mainnet once NU8 is active there.

`Synchronizer.getQuantumSafeConditions(account)` returns them as the public `QuantumSafeConditions` (the read fails
with `RustLayerException.QuantumSafeConditionsException` for an unknown account or an unreadable wallet).
`SdkSynchronizer.isQuantumSafeAvailable` and `SlipstreamSynchronizer` allow the move only when both hold;
`provisionPqReceivers` asks the same gate. The wallet keeps what the move delivers as its own PQ coins and the SDK
builds the move with librustzcash. The places that still wait on librustzcash carry an `UPSTREAM(lrz): ...` marker:

```
git grep -n "UPSTREAM(lrz)"
```

## Status in librustzcash (crates.io `zcash_client_backend` 0.26.0)

Merged since this API was written, and all in the releases the SDK builds on (see below):

- https://github.com/zcash/librustzcash/pull/3567 "zcash_keys: Derive post-quantum transparent keys under ZIP 333". It is behind the `pq-transparent`
  feature: `SeedPqSigner::new(seed).public_key(origin)` and `pq_receiver(...)`. The ZIP 333 test vectors are still
  missing (https://github.com/zcash/librustzcash/issues/3574).
- https://github.com/zcash/librustzcash/pull/3556 "zcash_transparent: Add Bonsai key and signature types, and signing".
- https://github.com/zcash/librustzcash/pull/3558 "zcash_transparent: Sign PQ inputs in the transparent builder".
- https://github.com/zcash/librustzcash/pull/3579 "zcash_transparent: Give a `PqSigner` all PQ inputs of a bundle in one call".
- https://github.com/zcash/librustzcash/pull/3548 "zcash_transparent: Add unsigned PQ transparent builder support".
- https://github.com/zcash/librustzcash/pull/3563 "zcash_primitives: build and sign V7 PQ transparent transactions".
- https://github.com/zcash/librustzcash/pull/3551 "zcash_primitives: Size PQ transparent components for ZIP 317 fees".
- https://github.com/zcash/librustzcash/pull/3550 "zcash_address: Accept a post-quantum P2SH receiver in a decoded Revision 0 Unified Address".
- https://github.com/zcash/librustzcash/pull/3586 "ZIP 333 post-quantum transparent receivers: storage, provisioning and issuance",
  with the `pq_external_addresses` wallet migration.
- https://github.com/zcash/librustzcash/pull/3613 "Apply ZIP 317 Revision 3 transparent input weights from NU8".
- https://github.com/zcash/librustzcash/pull/3627 "zcash_protocol: Set the NU8 Mainnet activation height" (3,685,000).
- https://github.com/zcash/librustzcash/pull/3614 "represent PQ wallet coins and receivers" and
  https://github.com/zcash/librustzcash/pull/3649: the wallet stores the coins paid to the account's PQ P2SH receivers
  as its own.
- https://github.com/zcash/librustzcash/pull/3668 "PQ wallet accounting": the account balance reports PQ coins in
  `AccountBalance::pq_balance`, outside the unshielded balance.
- https://github.com/zcash/librustzcash/pull/3669 "PQ wallet discovery": the wallet requests the address history of
  each watched PQ receiver.
- https://github.com/zcash/librustzcash/pull/3673 "PQ wallet spending" (closes https://github.com/zcash/librustzcash/issues/3540).
- https://github.com/zcash/librustzcash/pull/3679 "propose PQ transfer" (closes https://github.com/zcash/librustzcash/issues/3542):
  `propose_move_to_pq_receiver` and `quote_move_to_pq_receiver`, which the SDK's move uses.

Merged later, and in the same releases:

- https://github.com/zcash/librustzcash/pull/3703 and https://github.com/zcash/librustzcash/pull/3707: provisioning
  of PQ receivers and their keys in `init_wallet_db` and on account creation.
- https://github.com/zcash/librustzcash/pull/3705: the spendable PQ balance.
- https://github.com/zcash/librustzcash/pull/3706: shielding takes `&[TransparentReceiver]`; the SDK passes only
  P2PKH and P2SH receivers, so PQ coins are never shielded.
- https://github.com/zcash/librustzcash/pull/3710: `WalletRead::get_pq_spending_key_origins`.
- https://github.com/zcash/librustzcash/pull/3712: watched PQ receivers in `get_transparent_receivers`. The SDK's
  UTXO refresh still asks only for P2PKH and P2SH receivers, and finds PQ coins through the history pass.
- https://github.com/zcash/librustzcash/pull/3715: the ZIP 218 shielded action limits. From NU7 a proposal over a
  limit fails with `ProposalError::ShieldedActionLimitExceeded`, which the SDK reports as
  `ProposalTooLargeException`. `propose_send_max_transfer` checks the limits too, and the selection behind
  `propose_move_to_pq_receiver` and `quote_move_to_pq_receiver` stays within them, so the SDK checks none of these
  proposals itself.
- https://github.com/zcash/librustzcash/pull/3737: `propose_send_max_transfer` and `propose_move_to_pq_receiver`
  refuse a transaction too large for a block when proposing it.
- https://github.com/zcash/librustzcash/pull/3728 (which replaced the closed
  https://github.com/zcash/librustzcash/pull/3717): payments select a transparent or PQ coin only once it has the
  trusted or untrusted confirmations the policy requires of it, and the balances report it as spendable from then on.

Issue https://github.com/zcash/librustzcash/issues/3433 (Bonsai signing) is closed as completed. Issue https://github.com/zcash/librustzcash/issues/3435 (PQ inputs and outputs in the
builders) is still open.

Still missing:

- Spending PQ coins with send-max: `propose_send_max_transfer` takes shielded pools only, so `proposeSendMax` leaves
  them out.
- A helper that services a PQ history request end to end: the caller must still store the response in block order,
  funding transactions first, and then call `notify_address_checked`, so the SDK keeps its own `pq_history`.
- PCZT v3 stabilisation: https://github.com/zcash/librustzcash/issues/3674 (open).
- Paying an external PQ receiver works: since e7a3eb01 the wallet
  layer pays an external `TransparentReceiver::PqP2sh` in a V7 transaction after NU8. Before NU8 the input selector
  refuses the address with `GreedyInputSelectorError::UnsupportedAddress`, as any recipient with no receiver the
  wallet can pay. After NU8 a payment below 57 zatoshis fails with `ProposalError::PqPaymentBelowDustThreshold`, and
  `ProposalError::PqReceiverRequiresV7` fires only for a proposal pinned to a version other than V7, which the wallet
  never does. The SDK maps the address refusals to `ProposalUnsupportedRecipientException` and the dust refusal to
  `ProposalInvalidAmountException` (as it does a zero payment, `PaymentError::ZeroValuedTransparentOutput`).
  `Synchronizer.isPqTransparentAddress(address)` (`pq_recipient` in `backend-lib`) tells the app which addresses the
  wallet pays this way, so it can hide the memo and warn hardware-wallet accounts; the recipient's wallet stores such a
  payment (#3614) and, since https://github.com/zcash/librustzcash/pull/3673, can spend it.
- Wallet DB storage of PQ keys, receivers and coins: https://github.com/zcash/librustzcash/issues/3536 (open).
- PCZT support for V7 and PQ: https://github.com/zcash/librustzcash/pull/3462 (open), https://github.com/zcash/librustzcash/pull/3572 (draft), https://github.com/zcash/librustzcash/issues/3532 (open).
  In the releases the SDK builds on, creating a PCZT for a PQ receiver still fails with `PcztError::PqReceiverNotSupported`; the SDK reports it as
  a clear `CreatePcztFromProposalException` (`UPSTREAM(lrz): PCZT support for post-quantum receivers`), so Ledger and
  Keystone cannot pay a PQ receiver yet.
- Light client protocol: https://github.com/zcash/lightwallet-protocol/pull/39 and https://github.com/zcash/zips/pull/1530
  (both open).

## The SDK's pin

`backend-lib/Cargo.toml` is the source of truth for the pin; this page can go stale. It takes the librustzcash NU8
crate generation from crates.io (`zcash_client_backend` 0.26.0, `zcash_client_sqlite` 0.24.0 and the matching
`zcash_protocol`, `zcash_keys`, `zcash_primitives` releases, on `orchard` 0.17 and `sapling-crypto` 0.10) and patches
no librustzcash crate. `zodl-slipstream`, `pczt_ledger`, `zcash_voting`, `voting-circuits`, `voting-crypto-deps` and
`zakura-wallet-lib` come from `[patch.crates-io]` git revisions built against the same generation, so the build graph
holds one copy of each `zcash_*` crate. Nothing may be released while that patch block exists.

So the PQ code above is in the build. What stays open is the "Still missing" list: PCZT support and the
light client protocol. The SDK enables the `pq-transparent` feature of `zcash_keys` (which turns on `pq-signing` of
`zcash_transparent`) and of `zcash_client_sqlite`, which provisions the account's receivers.

## PQ keys of existing wallets

ZIP 333 (https://github.com/zcash/zips/pull/1521) derives PQ keys from the seed only. Existing UFVKs carry no PQ item.
So an account created before NU8 needs the seed once after the update. Core derivation exists (https://github.com/zcash/librustzcash/pull/3567).

librustzcash takes it whenever the wallet database is opened with the seed, which the SDK does on every start whose
setup carries the seed: `init_wallet_db` then stores the PQ receivers of every account of that seed that lacks them
and registers their keys. `Synchronizer.provisionPqReceivers(account, seed)` runs the same provisioning on demand,
while the move is available (otherwise it throws `PqMigrationNotActiveException`); a seed whose fingerprint is not
the account's is refused before anything is stored. `init_wallet_db` also registers the key of the receiver at
index 0 that a wallet provisioned by an earlier SDK build holds without it: apps that do not open the wallet with the
seed call it once after the update, for example on unlock. When nothing is missing it derives nothing, so repeating it is cheap. Spending
takes the seed as well: `createProposedTransactions(proposal, account, seed)` derives the account's keys from it
each time. librustzcash provisions on any network and before NU8 as well, and the SDK opens the wallet with the seed on every
network; librustzcash requests no history below NU8, so `CompactBlockProcessor` looks up none there.
