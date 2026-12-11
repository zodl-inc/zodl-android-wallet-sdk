package cash.z.ecc.android.sdk.model

import cash.z.ecc.android.sdk.internal.NetworkUpgrade
import cash.z.ecc.android.sdk.internal.networkUpgradeActivationHeight

/**
 * The Zcash network.  Should be one of [ZcashNetwork.Testnet] or [ZcashNetwork.Mainnet].
 *
 * The constructor for the network is public to allow for certain test cases to use a custom "darkside" network.
 */
data class ZcashNetwork(
    val id: Int,
    val networkName: String,
    val saplingActivationHeight: BlockHeight,
    val orchardActivationHeight: BlockHeight
) {
    /**
     * The NU8 activation height of this network, read from the consensus rules of the linked librustzcash
     * (`zcash_protocol::consensus`) on every access, so the SDK never restates it. It is null on mainnet until NU8 is
     * scheduled there, on a custom network the Rust layer does not know, and while the native library is not loaded
     * yet.
     *
     * The post-quantum migration entry points of the app read it and are shown only once the chain tip reaches it, so
     * on testnet, where librustzcash has NU8 scheduled, they see NU8 as active from that height. The app gates the
     * post-quantum UI separately behind its own build flag.
     */
    val nu8ActivationHeight: BlockHeight?
        get() = networkUpgradeActivationHeight(this, NetworkUpgrade.Nu8)

    fun isMainnet() = id == ID_MAINNET

    fun isTestnet() = id == ID_TESTNET

    @Suppress("MagicNumber")
    companion object {
        const val ID_TESTNET = 0
        const val ID_MAINNET = 1

        /** The NU8 consensus branch ID. */
        const val NU8_CONSENSUS_BRANCH_ID = 0x42E1_3092

        // You may notice there are extra checkpoints bundled in the SDK that match the
        // sapling/orchard activation heights.

        val Testnet =
            ZcashNetwork(
                ID_TESTNET,
                "testnet",
                saplingActivationHeight = BlockHeight(280_000),
                orchardActivationHeight = BlockHeight(1_842_420)
            )

        val Mainnet =
            ZcashNetwork(
                ID_MAINNET,
                "mainnet",
                saplingActivationHeight = BlockHeight(419_200),
                orchardActivationHeight = BlockHeight(1_687_104)
            )

        fun from(id: Int) =
            when (id) {
                0 -> Testnet
                1 -> Mainnet
                else -> throw IllegalArgumentException("Unknown network id: $id")
            }
    }
}
