package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.internal.jni.RustBackend
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.ZcashNetwork

/**
 * A network upgrade whose activation height the SDK reads from the Rust layer, named as in `zcash_protocol`'s
 * `NetworkUpgrade`. [code] only selects the upgrade across JNI and must match `parse_network_upgrade` in the Rust
 * layer; the activation heights themselves live in librustzcash, never here.
 */
@Suppress("MagicNumber")
internal enum class NetworkUpgrade(
    val code: Int
) {
    Nu8(8)
}

/**
 * The activation height of [upgrade] on [network], by the consensus rules of the Rust layer, or null when the upgrade
 * has no activation height there or it cannot be read: the native library is not loaded yet, the network is a custom
 * one the Rust layer does not know, or the call fails.
 */
@Suppress("TooGenericExceptionCaught")
internal fun networkUpgradeActivationHeight(
    network: ZcashNetwork,
    upgrade: NetworkUpgrade
): BlockHeight? =
    if (RustBackend.isLoaded && (network.isMainnet() || network.isTestnet())) {
        try {
            RustBackend.networkUpgradeActivationHeight(network.id, upgrade.code)?.let { BlockHeight(it) }
        } catch (e: Exception) {
            Twig.error(e) { "Could not read the $upgrade activation height on ${network.networkName}" }
            null
        }
    } else {
        null
    }
