package cash.z.ecc.android.sdk.model

import cash.z.ecc.android.sdk.internal.model.JniQuantumSafeConditions

/**
 * The three conditions for the move to a post-quantum (Quantum Safe) address to be available for an account, as the
 * wallet reports them through `Synchronizer.getQuantumSafeConditions`.
 *
 * The conditions do not depend on librustzcash being able to build the move, so the move can stay unavailable
 * (`Synchronizer.getPqTransparentAddress` answers `null`) while every condition holds.
 *
 * The constructor is public so that tests and app-side simulators can build conditions; the SDK's own values come
 * from the wallet.
 *
 * @param isSeedAccount the account is derived from the wallet's seed, not imported from a viewing key.
 * @param isUpgradeActive NU8 is active at the block after the wallet's chain tip; never for a wallet that has not
 *        scanned.
 * @param isNetworkSupported the network is not mainnet.
 */
data class QuantumSafeConditions(
    val isSeedAccount: Boolean,
    val isUpgradeActive: Boolean,
    val isNetworkSupported: Boolean
) {
    /** Whether every condition holds. */
    val allHold: Boolean
        get() = isSeedAccount && isUpgradeActive && isNetworkSupported

    companion object {
        internal fun new(jni: JniQuantumSafeConditions) =
            QuantumSafeConditions(
                isSeedAccount = jni.isSeedAccount,
                isUpgradeActive = jni.isUpgradeActive,
                isNetworkSupported = jni.isNetworkSupported
            )
    }
}
