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
| `address` | `SdkSynchronizer.getPqTransparentAddress` | `UnifiedAddressRequest::PQ_P2SH_ONLY` works for the account's keys (ZIP 273); keys exist for the account (see below) | A unified address (`tu...` on mainnet, `tutest...` on testnet) with only the typecode `0x04` receiver. Always the same. `null` before NU8 |
| `proposal` | `SdkSynchronizer.proposePqMigration` | PQ output in the builder, now `Error::ProposalNotSupported` for `TransparentReceiver::PqP2sh` (librustzcash#3435) | One-step `Proposal`: inputs from the chosen pools, one payment to the PQ address, ZIP 317 fee (PQ inputs are sized by bytes, `zcash_primitives/src/transaction/fees/transparent.rs`; an iOS note quotes about 53 fee actions per input, unverified), change back to Ironwood for a partial shielded move |
| `sign` | `SdkSynchronizer.createProposedTransactions` | Signing of PQ inputs, Bonsai (librustzcash#3433) | One `Success` for the single migration transaction |
| `balance` | `AccountBalance.pqTransparent` | The wallet tracks PQ P2SH outputs, gap limit (#3446), and the lightwallet protocol carries them (lightwallet-protocol#39, zips#1530) | `spendable` and `pending` of the PQ address; zero before NU8 |
| `activity` | `TransactionOverview.pqTransparentReceived` | Scan support for PQ outputs, or the SDK recording the txid of its own migration at submit | Amount the transaction paid to our PQ address, `null` otherwise |
| `pool` | `TransactionPool.PQ_TRANSPARENT` | Core has no PQ pool type and does not track PQ outputs yet (`ReceiverFlags::PQ_P2SH` describes addresses only) | A way to tell a PQ output from a transparent one |
| `nu8-height` | `ZcashNetwork.nu8ActivationHeight` | ZIP 280 fixes the NU8 height | Mainnet and testnet heights; entry points show once the tip reaches it |
| `single-tx` | `PqMigrationMixedInputsUnsupportedException` | Whether shielded and transparent inputs can share one transaction (open with the core team) | If not, the app must offer two steps |
| `spend-input` | `ProposalUnsafe.valueDrawnFromPqTransparent` (behind `Proposal.usesPqTransparentInputs`) | `ValuePool::PqTransparent` in `proposal.proto`, set on the PQ inputs of a payment proposal | `Proposal.amountDrawnFrom(PQ_TRANSPARENT)` is the sum of those inputs; the app then warns before a Send, Pay or Swap that uses them (MOB-2986) |
| `spend` | `Synchronizer.supportsPqSpending` | Spend policy that selects PQ transparent inputs: shielded first, PQ only if shielded is not enough | `true`; Spendable on Send, Pay and Swap then includes `AccountBalance.pqTransparent.spendable` |
| `synthetic-proposal`, `mock` | `ProposalUnsafe.synthetic`, `PqMockSynchronizer` | nothing: delete both once the markers above are real. `PqMockSynchronizer.reset()` and `failNextSubmit` serve the app's debug test tools | |

## Open question: PQ keys of existing wallets

PQ keys come from the seed. The SDK does not keep the seed, so for an account created before NU8 either core derives
the PQ viewing key from what the wallet already stores, or the app has to hand the seed over once after the update. It
is not decided; if it is the latter, a `derivePqKeys(account, seed)` is added next to `getPqTransparentAddress`.

## Switching from the mock to Rust

1. Implement the `address`, `proposal` and `sign` markers in `SdkSynchronizer`.
2. Stop wrapping the synchronizer in `PqMockSynchronizer` in the app (`SynchronizerProvider`).
3. Delete `PqMockSynchronizer`, `ProposalUnsafe.synthetic` and this table's last row.

The app does not change: it only calls `Synchronizer`.
