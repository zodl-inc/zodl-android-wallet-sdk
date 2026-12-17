package cash.z.ecc.android.sdk.internal.model

import cash.z.ecc.android.sdk.model.QuantumSafeConditions

/**
 * The one switch between [QuantumSafeConditions] and the availability the synchronizer reports
 * (`Synchronizer.getPqTransparentAddress`, `Synchronizer.provisionPqReceivers` and `Synchronizer.proposePqMigration`).
 */
internal object QuantumSafeGate {
    /**
     * Whether the SDK can make the move end to end. While it cannot, the move stays unavailable however the
     * conditions stand.
     *
     * It is on: librustzcash stores the account's post-quantum receivers, issues its post-quantum address, proposes
     * and prices the move to it (zcash/librustzcash#3679), and keeps what that address receives as the account's own
     * post-quantum coins (zcash/librustzcash#3649, #3668), which the SDK reports in `AccountBalance.pqTransparent`.
     */
    const val IS_MOVE_BUILDABLE: Boolean = true
}
