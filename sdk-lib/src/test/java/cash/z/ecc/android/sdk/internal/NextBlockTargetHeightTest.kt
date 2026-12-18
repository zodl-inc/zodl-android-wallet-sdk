package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.ZcashNetwork
import kotlin.test.Test
import kotlin.test.assertEquals

class NextBlockTargetHeightTest {
    /** A transaction is built for the block after the chain tip; without a tip, for a height with the highest fee. */
    @Test
    fun theTargetHeightIsTheBlockAfterTheChainTip() {
        assertEquals(
            BlockHeight.new(3_600_001),
            nextBlockTargetHeight(BlockHeight.new(3_600_000), ZcashNetwork.Mainnet)
        )
        for (network in listOf(ZcashNetwork.Mainnet, ZcashNetwork.Testnet)) {
            assertEquals(network.saplingActivationHeight, nextBlockTargetHeight(null, network))
        }
    }
}
