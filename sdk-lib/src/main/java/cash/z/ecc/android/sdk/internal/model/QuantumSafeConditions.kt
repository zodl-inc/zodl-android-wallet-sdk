package cash.z.ecc.android.sdk.internal.model

/**
 * The three conditions for the move to a post-quantum (Quantum Safe) address to be available for an account, as the
 * wallet reports them. All three must hold, and [QuantumSafeGate] must allow the move, before the SDK offers it.
 *
 * @param isSeedAccount the account is derived from the wallet's seed, not imported from a viewing key.
 * @param isUpgradeActive NU8 is active at the block after the wallet's chain tip; never for a wallet that has not
 *        scanned.
 * @param isNetworkSupported the network is not mainnet.
 */
internal data class QuantumSafeConditions(
    val isSeedAccount: Boolean,
    val isUpgradeActive: Boolean,
    val isNetworkSupported: Boolean
) {
    /** Whether every condition holds. */
    val allHold: Boolean
        get() = isSeedAccount && isUpgradeActive && isNetworkSupported

    companion object {
        fun new(jni: JniQuantumSafeConditions) =
            QuantumSafeConditions(
                isSeedAccount = jni.isSeedAccount,
                isUpgradeActive = jni.isUpgradeActive,
                isNetworkSupported = jni.isNetworkSupported
            )
    }
}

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

    /**
     * `true` only when the move is buildable and every condition holds. A missing answer, such as an unknown account or
     * a failed read, is `false`.
     */
    fun isAvailable(
        conditions: QuantumSafeConditions?,
        isMoveBuildable: Boolean = IS_MOVE_BUILDABLE
    ): Boolean = isMoveBuildable && conditions?.allHold == true
}
