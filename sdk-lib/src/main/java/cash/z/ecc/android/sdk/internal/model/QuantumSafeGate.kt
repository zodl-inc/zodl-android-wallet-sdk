package cash.z.ecc.android.sdk.internal.model

import cash.z.ecc.android.sdk.model.QuantumSafeConditions

/**
 * The one switch between [QuantumSafeConditions] and the availability the synchronizer reports
 * (`Synchronizer.getPqTransparentAddress`, `Synchronizer.provisionPqReceivers` and `Synchronizer.proposePqMigration`).
 */
internal object QuantumSafeGate {
    /**
     * Whether the SDK can make the move end to end. Until it can, the move stays unavailable however the conditions
     * stand.
     *
     * librustzcash already stores the account's post-quantum receivers, issues its post-quantum address and pays it,
     * and the SDK does both behind this switch. It stays off because the wallet records a payment to that address
     * only as a payment to an outside address: the moved value would leave the account's balance and could not be
     * spent, and an address shown on the Receive screen would hide whatever it receives.
     *
     * UPSTREAM(lrz): post-quantum wallet coins (zcash/librustzcash#3614) and the move (COR-3362).
     */
    const val IS_MOVE_BUILDABLE: Boolean = false
}
