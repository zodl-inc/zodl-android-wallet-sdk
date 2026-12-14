package cash.z.ecc.android.sdk.internal.model

import cash.z.ecc.android.sdk.model.QuantumSafeConditions

/**
 * The one switch between [QuantumSafeConditions] and the availability the synchronizer reports
 * (`Synchronizer.getPqTransparentAddress` and `Synchronizer.proposePqMigration`).
 */
internal object QuantumSafeGate {
    /**
     * Whether librustzcash can give the account's post-quantum address and build the move. Until it can, the move
     * stays unavailable however the conditions stand.
     *
     * UPSTREAM(lrz): account post-quantum address in the wallet (COR-3357) and the move (COR-3362).
     */
    const val IS_MOVE_BUILDABLE: Boolean = false
}
