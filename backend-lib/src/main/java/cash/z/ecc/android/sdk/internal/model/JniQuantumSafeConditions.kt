package cash.z.ecc.android.sdk.internal.model

import androidx.annotation.Keep

/**
 * Serves as cross layer (Kotlin, Rust) communication class: the three conditions for the move to a post-quantum
 * (Quantum Safe) address to be available for an account. It is constructed from native code by
 * `quantumSafeConditions` in `lib.rs`, which is why it must be kept: the class name and the
 * `(boolean, boolean, boolean)` constructor signature are part of the JNI contract.
 *
 * @param isSeedAccount the account is derived from the wallet's seed, not imported from a viewing key.
 * @param isUpgradeActive NU8 is active at the block after the wallet's chain tip; never for a wallet that has not
 *        scanned.
 * @param isNetworkSupported the network is not mainnet.
 */
@Keep
class JniQuantumSafeConditions(
    val isSeedAccount: Boolean,
    val isUpgradeActive: Boolean,
    val isNetworkSupported: Boolean,
)
