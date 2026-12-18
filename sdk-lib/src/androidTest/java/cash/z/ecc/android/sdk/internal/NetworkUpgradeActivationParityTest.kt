package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.internal.jni.RustBackend
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.ZcashNetwork
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull

/**
 * Checks that the NU8 height read from the Rust layer is where the consensus branch of the linked librustzcash changes.
 */
class NetworkUpgradeActivationParityTest {
    @Test
    fun nu8_height_is_where_the_branch_becomes_nu8() =
        runTest {
            RustBackend.loadLibrary()
            for (network in listOf(ZcashNetwork.Mainnet, ZcashNetwork.Testnet)) {
                val nu8 = assertNotNull(network.nu8ActivationHeight, network.networkName)
                val branchAt = { height: Long -> consensusBranchIdForHeight(network, BlockHeight(height)) }
                assertEquals(ZcashNetwork.NU8_CONSENSUS_BRANCH_ID.toLong(), branchAt(nu8.value), network.networkName)
                assertNotEquals(
                    ZcashNetwork.NU8_CONSENSUS_BRANCH_ID.toLong(),
                    branchAt(nu8.value - 1),
                    network.networkName
                )
            }
        }
}
