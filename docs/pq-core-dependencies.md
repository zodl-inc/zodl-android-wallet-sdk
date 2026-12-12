# Post-quantum migration: what we wait for from core

The app and the SDK API for moving funds to the PQ transparent address (`Synchronizer.getPqTransparentAddress`,
`proposePqMigration`, `AccountBalance.pqTransparent`, `TransactionOverview.pqTransparentReceived`) are built. The
numbers come from `PqMockSynchronizer` until `SdkSynchronizer` is backed by librustzcash. Every place where Rust plugs
in carries a `RUST-PQ(<name>)` comment with the core function, the open issue and the value we expect back:

```
git grep -n "RUST-PQ("
```

| Marker | Where | Core needs | Expected result |
|---|---|---|---|
| `address` | `SdkSynchronizer.getPqTransparentAddress` | `UnifiedAddressRequest::PQ_P2SH_ONLY` works for the account's keys (ZIP 273); keys exist for the account (see below). Key derivation is merged (https://github.com/zcash/librustzcash/pull/3567) and in the pinned crates behind the `pq-transparent` feature of `zcash_keys`, which the SDK does not enable yet; still blocked on wallet DB storage of PQ keys (https://github.com/zcash/librustzcash/issues/3536) | A unified address (`tu...` on mainnet, `tutest...` on testnet) with only the typecode `0x04` receiver. Always the same. `null` before NU8 |
| `proposal` | `SdkSynchronizer.proposePqMigration` | PQ output in the wallet layer, now `ProposalNotSupported` for `TransparentReceiver::PqP2sh` in `zcash_client_backend` (https://github.com/zcash/librustzcash/issues/3435); fee-included transfer for a partial amount, so the fee comes out of what arrives (https://github.com/zcash/librustzcash/pull/3185) | One-step `Proposal`: inputs from the chosen pools, one payment to the PQ address, ZIP 317 fee (PQ inputs are sized by bytes, `zcash_primitives/src/transaction/fees/transparent.rs`). `Zip317.pqCoinSpendFee(network, targetHeight)` already prices the cheapest PQ spend from librustzcash's own input size and fee rule: one single-key PQ coin in full to one transparent address is 53 logical actions (53,000 zatoshi from the ZIP 2009 reduction); shielded outputs or change add to that. Change back to Ironwood for a partial shielded move |
| `sign` | `SdkSynchronizer.createProposedTransactions` | Signing of PQ inputs, Bonsai: merged at the primitives level (https://github.com/zcash/librustzcash/pull/3556, https://github.com/zcash/librustzcash/pull/3558); still needs the wallet layer | One `Success` for the single migration transaction |
| `balance` | `AccountBalance.pqTransparent` | The wallet tracks PQ P2SH outputs, gap limit (https://github.com/zcash/librustzcash/issues/3446), stores PQ keys, receivers and coins (https://github.com/zcash/librustzcash/issues/3536), and the lightwallet protocol carries them (https://github.com/zcash/lightwallet-protocol/pull/39, https://github.com/zcash/zips/pull/1530) | `spendable` and `pending` of the PQ address; zero before NU8 |
| `activity` | `TransactionOverview.pqTransparentReceived` | Scan support for PQ outputs, or the SDK recording the txid of its own migration at submit | Amount the transaction paid to our PQ address, `null` otherwise |
| `pool` | `TransactionPool.PQ_TRANSPARENT` | Core has no PQ pool type and does not track PQ outputs yet (`ReceiverFlags::PQ_P2SH` describes addresses only) | A way to tell a PQ output from a transparent one |
| `nu8-height` | `ZcashNetwork.nu8ActivationHeight` (no marker left in the code: the height is read from librustzcash) | ZIP 280 fixes the mainnet NU8 height | Testnet is set in the pinned `zcash_protocol` (4,726,000); mainnet is still unset, so the property is null there. Entry points show once the tip reaches it |
| `single-tx` | `PqMigrationMixedInputsUnsupportedException` | Whether shielded and transparent inputs can share one transaction (open with the core team) | If not, the app must offer two steps |
| `spend-input` | `ProposalUnsafe.valueDrawnFromPqTransparent` (behind `Proposal.usesPqTransparentInputs`) | `ValuePool::PqTransparent` in `proposal.proto`, set on the PQ inputs of a payment proposal | `Proposal.amountDrawnFrom(PQ_TRANSPARENT)` is the sum of those inputs; the app then warns before a Send, Pay or Swap that uses them (MOB-2986) |
| `spend` | `Synchronizer.supportsPqSpending` | Spend policy that selects PQ transparent inputs: shielded first, PQ only if shielded is not enough | `true`; Spendable on Send, Pay and Swap then includes `AccountBalance.pqTransparent.spendable` |
| `synthetic-proposal`, `mock` | `ProposalUnsafe.synthetic`, `PqMockSynchronizer` | nothing: delete both once the markers above are real. `PqMockSynchronizer.reset()` and `failNextSubmit` serve the app's debug test tools | |

## Status in librustzcash (upstream main 5cb957bc6f, 2026-12-11)

Merged since this API was written, and all in the SDK's pin (see below):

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

Issue https://github.com/zcash/librustzcash/issues/3433 (Bonsai signing) is closed as completed. Issue https://github.com/zcash/librustzcash/issues/3435 (PQ inputs and outputs in the
builders) is still open.

Still missing:

- The wallet layer. `zcash_client_backend/src/data_api/wallet.rs` still returns `ProposalNotSupported` for
  `TransparentReceiver::PqP2sh` ("The builder cannot yet produce a post-quantum output").
- Wallet DB storage of PQ keys, receivers and coins: https://github.com/zcash/librustzcash/issues/3536 (open).
- Fee-included transfer, needed so the fee comes out of what arrives on a partial amount: https://github.com/zcash/librustzcash/pull/3185 (open).
- PCZT support for V7 and PQ: https://github.com/zcash/librustzcash/pull/3462 (open), https://github.com/zcash/librustzcash/pull/3572 (draft), https://github.com/zcash/librustzcash/issues/3532 (open).
- Light client protocol: https://github.com/zcash/lightwallet-protocol/pull/39 and https://github.com/zcash/zips/pull/1530
  (both open).
- The mainnet NU8 activation height. It is `None` in `zcash_protocol`; testnet activates NU8 at 4,726,000
  (https://github.com/zcash/librustzcash/commit/ec8192916), and `ZcashNetwork.nu8ActivationHeight` reads it from there.

## Where the SDK pin stands

`backend-lib/Cargo.toml` pins every librustzcash crate to upstream main 5cb957bc6f (the merge of
https://github.com/zcash/librustzcash/pull/3579) through `[patch.crates-io]`, on the NU8 crate generation
(`zcash_protocol` 0.12.0-pre.1, `zcash_keys` 0.18.0-pre.0, `orchard` 0.17.0-pre.0, `sapling-crypto` 0.10.0-pre.0,
see https://github.com/zcash/librustzcash/pull/3525). The manifest is the source of truth for the pin; this page can
go stale. `zodl-slipstream` 0.8.0, `zcash_voting` 5.3.0 and `pczt_ledger` 0.1.0-pre.0 come from their NU8 branches at
the same librustzcash revision, so the build has one generation of the `zcash_*` crates.

So the merged PQ code above is in the build. What keeps the markers open is the "Still missing" list: the wallet
layer, wallet DB storage, fee-included transfer and the light client protocol. The PQ key and signing APIs sit behind
the `pq-transparent` feature of `zcash_keys` and the `pq-signing` feature of `zcash_transparent`, which the SDK does
not enable yet. The pinned state is unreleased, so the SDK cannot be released from it.

## PQ keys of existing wallets

ZIP 333 (https://github.com/zcash/zips/pull/1521) derives PQ keys from the seed only. Existing UFVKs carry no PQ item.
So an account created before NU8 needs the seed once after the update. Core derivation exists (https://github.com/zcash/librustzcash/pull/3567).

The proposed SDK shape is `derivePqKeys(account, seed)` next to `getPqTransparentAddress`. It is not agreed yet, so it
is not in the API.

## Switching from the mock to Rust

1. Implement the `address`, `proposal` and `sign` markers in `SdkSynchronizer`.
2. Stop wrapping the synchronizer in `PqMockSynchronizer` in the app (`SynchronizerProvider`).
3. Delete `PqMockSynchronizer`, `ProposalUnsafe.synthetic` and this table's last row.

The app does not change: it only calls `Synchronizer`.
