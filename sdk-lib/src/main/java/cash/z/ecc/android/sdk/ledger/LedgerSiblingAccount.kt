package cash.z.ecc.android.sdk.ledger

import cash.z.ecc.android.sdk.model.AccountUuid
import cash.z.ecc.android.sdk.model.Zip32AccountIndex

/**
 * Another account of the same Ledger device as the account a transaction spends from, passed to
 * `Synchronizer.signPcztWithLedger` so that an output paying it is shown on the device as that
 * account rather than as an address (Zcash app 3.10.0 or later; see
 * [LedgerAppVersion.supportsAccountExtension]).
 *
 * The account's viewing key is read from the wallet, not taken from the caller: the account must be
 * in the wallet, imported from the device under `Account.LEDGER_KEY_SOURCE`, and its viewing key must
 * carry an Orchard component. [zip32AccountIndex] is the index it was paired with (its
 * [LedgerAccountBinding.zip32AccountIndex]), at most 100, the highest the device accepts as an
 * output's destination.
 *
 * @param accountUuid The account in the wallet.
 * @param zip32AccountIndex The account's ZIP 32 index on the device.
 */
data class LedgerSiblingAccount(
    val accountUuid: AccountUuid,
    val zip32AccountIndex: Zip32AccountIndex
)
