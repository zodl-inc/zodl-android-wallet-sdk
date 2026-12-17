# Post-quantum migration: what we wait for from core

The app and the SDK API for moving funds to the PQ transparent address (`Synchronizer.getPqTransparentAddress`,
`proposePqMigration`, `AccountBalance.pqTransparent`, `TransactionOverview.pqTransparentReceived`) are built, and
`SdkSynchronizer` backs the address, the move and its fee with librustzcash. The app still wraps it in
`PqMockSynchronizer` until it switches (see the last section). Every place where Rust plugs
in carries a `RUST-PQ(<name>)` comment with the core function, the open issue and the value we expect back:

```
git grep -n "RUST-PQ("
```

| Marker | Where | Core needs | Expected result |
|---|---|---|---|
| `address` | `SdkSynchronizer.getPqTransparentAddress` | Done in the SDK: the backend's `getPqTransparentAddress` (`quantum_safe::receivers::pq_address`) returns the most recently issued `UnifiedAddressRequest::PQ_P2SH_ONLY` address and issues the first one from the provisioned receivers when none is issued yet (https://github.com/zcash/librustzcash/pull/3586) | A Revision 2 unified address (`tu...` on mainnet, `tutest...` on testnet) with only the typecode `0x04` receiver. Always the same. `null` before NU8 and before provisioning |
| `provision` | `SdkSynchronizer.provisionPqReceivers` | Done in librustzcash at 6727ff87 (`pq-transparent` feature of `zcash_client_sqlite`): `init_wallet_db` with the seed stores the receivers every account of that seed lacks and registers their keys (https://github.com/zcash/librustzcash/pull/3703), and `create_account` and `import_account_hd` do the same for the account they add (https://github.com/zcash/librustzcash/pull/3707). Since https://github.com/zcash/librustzcash/pull/3734 `init_wallet_db` with the seed also registers the key of each stored receiver that has none, such as the receiver at index 0 an earlier SDK build stored, and since https://github.com/zcash/librustzcash/pull/3723 `create_account` and `import_account_hd` store the receiver at index 0. Except on mainnet, the SDK passes the seed to `init_wallet_db` whenever its setup carries one (`initDataDb`, `init_data_db` in `lib.rs`); a failure is logged and never stops the wallet opening. On mainnet the migrations get the seed only when one requires it, and `CompactBlockProcessor` never looks up PQ history there, but upstream still provisions an account created from the seed. The backend's `provisionPqReceivers` (`quantum_safe::receivers::provision_pq_receivers`) checks the gate and the seed's fingerprint against the account, then runs `init_wallet_db` with the seed. Mainnet stays refused by the SDK's gate, although upstream itself derives on mainnet since https://github.com/zcash/librustzcash/pull/3642 | Success, idempotent; afterwards `getPqTransparentAddress` returns the account's address. While the move is not available it throws `PqMigrationNotActiveException` |
| `proposal` | `SdkSynchronizer.proposePqMigration` | Done in the SDK at 766afb2b: the backend's `proposePqMove` (`quantum_safe::pq_move::propose_pq_move`) runs `propose_move_to_pq_receiver` (https://github.com/zcash/librustzcash/pull/3679) after the Quantum Safe conditions, with the default confirmations policy. Per-pool draws cross JNI as `JniPqMoveDraws`; `PqDraw.All` is `MaxSpendMode::MaxSpendable`. Refusals cross as `PqMoveRejectedException` and become the `PqMigration*Exception`s | One-step version 7 `Proposal`: inputs from the chosen pools, one payment to the account's PQ receiver at index 0 carrying what the pools give less the ZIP 317 fee, and the change of a partial shielded move in one Ironwood note |
| `move-fee` | `SdkSynchronizer.getPqMoveFee` | Done in the SDK at 766afb2b: the backend's `getPqMoveFee` (`quantum_safe::pq_move::quote_pq_move`) runs `quote_move_to_pq_receiver` (https://github.com/zcash/librustzcash/pull/3679) on the same selection as `proposal` | The `Proposal.totalFeeRequired` that `proposePqMigration` would return for the same sources and amounts, also for amounts below that fee, so it can differ between amounts from the same pool |
| `sign` | `SdkSynchronizer.createProposedTransactions(proposal, account, seed)` | Done in the SDK at cd73e8aa: the backend's `createProposedTransactions` (`quantum_safe::pq_spend::spending_keys`) checks the seed's fingerprint against the account, derives the account's `UnifiedSpendingKey` at the ZIP 32 index the wallet records, and adds a `SeedPqSigner` (`SpendingKeys::with_pq_signer`, https://github.com/zcash/librustzcash/pull/3673) holding every key the wallet registered for the account, with the origin `WalletRead::get_pq_spending_key_origins` gives for it (https://github.com/zcash/librustzcash/pull/3710). A view-only account is refused with `AccountNotSeedDerivedException`, and a hardware-wallet account (which records the hardware wallet's seed) with `SeedMismatchException`; both keep the PCZT path | One `Success` for the single migration transaction; `SeedMismatchException` for another seed |
| `balance` | `AccountBalance.pqTransparent` | Done in the SDK at 766afb2b: the wallet stores PQ P2SH outputs as its own coins (https://github.com/zcash/librustzcash/pull/3614, https://github.com/zcash/librustzcash/pull/3649) and reports them apart from the unshielded balance (`AccountBalance::pq_balance`, https://github.com/zcash/librustzcash/pull/3668); `pq_balance` maps that balance, in `SdkSynchronizer` and `SlipstreamSynchronizer` alike. Since https://github.com/zcash/librustzcash/pull/3705 upstream counts an unlocked PQ coin as spendable once the key of its receiver is registered. A payment selects it only with the policy's untrusted confirmations (https://github.com/zcash/librustzcash/pull/3728), and since https://github.com/zcash/librustzcash/pull/3742 the summary counts it as spendable by the same rule, so the SDK reports upstream's PQ balance of the one summary it reads. History discovery of PQ receivers (https://github.com/zcash/librustzcash/pull/3669) goes through lightwalletd's `GetTaddressTransactions` with the receiver's own Revision 2 unified address; the server must support it (https://github.com/zcash/lightwallet-protocol/pull/39). The SDK stores each response in block order, funding transactions before their spends, and then calls `notify_address_checked`, which advances the receiver's checked history; a failed lookup records nothing and does not fail the sync. Since https://github.com/zcash/librustzcash/pull/3735 librustzcash requests a receiver's history from NU8 activation, or from where it was last checked, to the chain tip, and issues no request below NU8, and the SDK evaluates it in rounds of at most 121 blocks (`PQ_HISTORY_WINDOW_BLOCKS`, Slipstream's window of `NU7_DEFAULT_TX_EXPIRY_DELTA + 1`), which keeps the byte budget of a reply at 121 blocks. Each round stores and records its piece, then reads the receiver's pending request again; an enhancement cycle runs at most 500 rounds per receiver (Slipstream's `PQ_HISTORY_MAX_ROUNDS_PER_PASS`) and stops at the first round that records nothing. Upstream's `notify_address_checked` needs the height that ends the pending request, whose end moves with the tip, so the backend notifies the pending request narrowed to the range that was fetched. A response is bounded as Slipstream bounds it (`PqHistoryReply.kt`): no transaction above `MAX_BLOCK_BYTES`, at most `MAX_BLOCK_BYTES` for each block of the range in all, each transaction charged at least 20 bytes, and at most 12,100 transactions when the range spans more than one block; a single block has no count limit. A response past the count limit is dropped as it arrives and the first half of the range is asked for, until a response fits; that part is stored and recorded, and the next cycle asks for the rest. A response past a byte limit is a failed lookup that records nothing, and the next cycle asks again. A receiver whose lookups keep failing is logged as a warning at the first failure and every 10th in a row after it; its history stays where it was. Risk: a server that does not understand PQ lookups and answers with an empty list instead of an error is taken at its word, so the range is recorded as checked with nothing in it and a coin paid in it is not found until a rescan from the birthday The SDK's lightwalletd bindings lack `LightdInfo.pqTransparentSupport`, so it cannot ask the server first. Slipstream skips those requests | `spendable` and `pending` of the PQ address; zero before NU8. `spendable` is what the summary counts as spendable: 10 confirmations, unlocked, key registered. Selection still refuses a coin known only from the UTXO set until it has 100 confirmations, and an immature coinbase coin, which the summary counts; `pending` is the rest |
| `activity` | `TransactionOverview.pqTransparentReceived` | Done in the SDK at 766afb2b: the `v_transactions_pq` migration of `zcash_client_sqlite` adds `pq_received` to `v_transactions`, the gross value of the account's PQ coins (`coin_kind = 1`) the transaction created. `SdkSynchronizer` reads it in `AllTransactionView`, `SlipstreamSynchronizer` through `listTransactions` (`host_read.rs`); a scheduled migration transaction that is not broadcast reports 0. No marker is left in the code | Amount the transaction paid to our PQ address, `null` otherwise |
| `pool` | `TransactionPool.PQ_TRANSPARENT` | Core has no PQ pool type and does not track PQ outputs yet (`ReceiverFlags::PQ_P2SH` describes addresses only) | A way to tell a PQ output from a transparent one |
| `nu8-height` | `ZcashNetwork.nu8ActivationHeight` (no marker left in the code: the height is read from librustzcash) | nothing: both heights are set in the pinned `zcash_protocol` | Mainnet 3,685,000 (https://github.com/zcash/librustzcash/pull/3627), testnet 4,726,000. Entry points show once the tip reaches it |
| `single-tx` | `PqMigrationMixedInputsUnsupportedException` | Whether shielded and transparent inputs can share one transaction (open with the core team) | If not, the app must offer two steps |
| `spend-input` | `ProposalUnsafe.valueDrawnFromPqTransparent` (behind `Proposal.usesPqTransparentInputs`) | `ValuePool::PqTransparent` in `proposal.proto`, set on the PQ inputs of a payment proposal | `Proposal.amountDrawnFrom(PQ_TRANSPARENT)` is the sum of those inputs; the app then warns before a Send, Pay or Swap that uses them (MOB-2986) |
| `spend` | `Synchronizer.supportsPqSpending` | Done in the SDK at cd73e8aa: the payment proposals of an account derived from the seed use `SpendPolicy::default().with_transparent(TransparentSpendPolicy::any_account_pq_receiver())` (`quantum_safe::pq_spend::spend_policy`), which spends PQ coins after shielded funds; every other account keeps the shielded-only default and never selects them. librustzcash registers the spending key of each receiver it provisions (`provision`), without which it never selects a coin, and `createProposedTransactions` signs with the seed (`sign`). `proposeSendMax` still spends shielded funds only (`propose_send_max_transfer` takes shielded pools only) | `true` in `SdkSynchronizer` and `SlipstreamSynchronizer`; Spendable on Send, Pay and Swap then includes `AccountBalance.pqTransparent.spendable` |
| `synthetic-proposal`, `mock` | `ProposalUnsafe.synthetic`, `PqMockSynchronizer` | nothing: delete both once the markers above are real. `PqMockSynchronizer.reset()` and `failNextSubmit` serve the app's debug test tools. The mock prices its move with `Zip317.minimumFee` at the block after the chain tip (injectable as `moveFee`), and a submit failed by `failNextSubmit` shows in the history as an expired fake transaction while balances stay as they were | |

## Availability gate

`SdkSynchronizer.getPqTransparentAddress`, `proposePqMigration` and `getPqMoveFee` ask one gate before they
answer. The backend's `quantumSafeConditions` (JNI, `backend-lib/src/main/rust/quantum_safe/`) reports three
conditions for the account:

- the account is derived from the wallet's seed (an account imported from a viewing key has no PQ keys);
- NU8 is active at the block after the wallet's chain tip (never for a wallet that has not scanned);
- the network is not mainnet.

`Synchronizer.getQuantumSafeConditions(account)` returns them as the public `QuantumSafeConditions` (the read fails
with `RustLayerException.QuantumSafeConditionsException` for an unknown account or an unreadable wallet).
`SdkSynchronizer.isQuantumSafeAvailable` allows the move only when all three hold and the single switch,
`QuantumSafeGate.IS_MOVE_BUILDABLE` (`sdk-lib/.../internal/model/QuantumSafeGate.kt`), is on. `provisionPqReceivers`
asks the same gate. The switch is on since the pin moved to 766afb2b: the wallet keeps what the move delivers as its
own PQ coins and the SDK builds the move with librustzcash. The places that still wait on librustzcash carry an
`UPSTREAM(lrz): ...` marker:

```
git grep -n "UPSTREAM(lrz)"
```

## Status in librustzcash (nu8-optimistic 6727ff87)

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
- https://github.com/zcash/librustzcash/pull/3586 "ZIP 333 post-quantum transparent receivers: storage, provisioning and issuance",
  with the `pq_external_addresses` wallet migration.
- https://github.com/zcash/librustzcash/pull/3613 "Apply ZIP 317 Revision 3 transparent input weights from NU8".
- https://github.com/zcash/librustzcash/pull/3627 "zcash_protocol: Set the NU8 Mainnet activation height" (3,685,000).
- https://github.com/zcash/librustzcash/pull/3614 "represent PQ wallet coins and receivers" and
  https://github.com/zcash/librustzcash/pull/3649: the wallet stores the coins paid to the account's PQ P2SH receivers
  as its own (see the `balance` row).
- https://github.com/zcash/librustzcash/pull/3668 "PQ wallet accounting": the account balance reports PQ coins in
  `AccountBalance::pq_balance`, outside the unshielded balance.
- https://github.com/zcash/librustzcash/pull/3669 "PQ wallet discovery": the wallet requests the address history of
  each watched PQ receiver.
- https://github.com/zcash/librustzcash/pull/3673 "PQ wallet spending" (closes https://github.com/zcash/librustzcash/issues/3540).
- https://github.com/zcash/librustzcash/pull/3679 "propose PQ transfer" (closes https://github.com/zcash/librustzcash/issues/3542):
  `propose_move_to_pq_receiver` and `quote_move_to_pq_receiver`, which the SDK's move uses.

Open, and in the pin through the `nu8-optimistic` integration branch:

- https://github.com/zcash/librustzcash/pull/3703 and https://github.com/zcash/librustzcash/pull/3707: provisioning
  of PQ receivers and their keys in `init_wallet_db` and on account creation (see `provision`).
- https://github.com/zcash/librustzcash/pull/3705: the spendable PQ balance (see `balance`).
- https://github.com/zcash/librustzcash/pull/3706: shielding takes `&[TransparentReceiver]`; the SDK passes only
  P2PKH and P2SH receivers, so PQ coins are never shielded.
- https://github.com/zcash/librustzcash/pull/3710: `WalletRead::get_pq_spending_key_origins` (see `sign`).
- https://github.com/zcash/librustzcash/pull/3712: watched PQ receivers in `get_transparent_receivers`. The SDK's
  UTXO refresh still asks only for P2PKH and P2SH receivers, and finds PQ coins through the history pass.
- https://github.com/zcash/librustzcash/pull/3715: the ZIP 218 shielded action limits. From NU7 a proposal over a
  limit fails with `ProposalError::ShieldedActionLimitExceeded`, which the SDK reports as
  `ProposalTooLargeException`. `propose_send_max_transfer` checks the limits too, and the selection behind
  `propose_move_to_pq_receiver` and `quote_move_to_pq_receiver` stays within them, so the SDK checks none of these
  proposals itself.
- https://github.com/zcash/librustzcash/pull/3737: `propose_send_max_transfer` and `propose_move_to_pq_receiver`
  refuse a transaction too large for a block when proposing it.
- https://github.com/zcash/librustzcash/pull/3717: payments select a transparent coin only once it has the policy's
  untrusted confirmations.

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
  At 6727ff87 creating a PCZT for a PQ receiver still fails with `PcztError::PqReceiverNotSupported`; the SDK reports it as
  a clear `CreatePcztFromProposalException` (`UPSTREAM(lrz): PCZT support for post-quantum receivers`), so Ledger and
  Keystone cannot pay a PQ receiver yet.
- Light client protocol: https://github.com/zcash/lightwallet-protocol/pull/39 and https://github.com/zcash/zips/pull/1530
  (both open).

## The SDK's pin

`backend-lib/Cargo.toml` pins librustzcash at 6727ff87, the head of the `nu8-optimistic` integration branch (`main`
with the open NU8 wallet-support pull requests above merged on top), the NU8 crate generation
(`zcash_protocol` 0.12.0, `zcash_keys` 0.18.0, `orchard` 0.17, `sapling-crypto` 0.10, see
https://github.com/zcash/librustzcash/pull/3525), through `[patch.crates-io]` git revisions. The manifest is the
source of truth for the pin; this page can go stale. `zodl-slipstream`, `pczt_ledger`, `zcash_voting`,
`voting-circuits` and `zakura-wallet-lib` are pinned to revisions built against the same generation, so the build
graph holds one copy of each `zcash_*` crate. Nothing on this generation may be released while the patch block exists.

So the PQ code above is in the build. What keeps the markers open is the "Still missing" list: PCZT support and the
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
each time. librustzcash provisions on any network and before NU8 as well. The SDK opens a mainnet wallet without the
seed unless a migration requires it, and never looks up PQ history on mainnet; librustzcash requests no history below
NU8.
`PqMockSynchronizer` succeeds without storing anything.

## Switching from the mock to Rust

1. Done at cd73e8aa: `address`, `provision`, `proposal`, `move-fee`, `sign` and `spend` are implemented in
   `SdkSynchronizer`, and `QuantumSafeGate.IS_MOVE_BUILDABLE` is on.
2. Stop wrapping the synchronizer in `PqMockSynchronizer` in the app (`SynchronizerProvider`).
3. Delete `PqMockSynchronizer`, `ProposalUnsafe.synthetic` and this table's last row.

The app does not change: it only calls `Synchronizer`.
