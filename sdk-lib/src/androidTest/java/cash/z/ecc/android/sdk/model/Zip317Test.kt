package cash.z.ecc.android.sdk.model

import androidx.test.filters.SmallTest
import cash.z.ecc.android.sdk.internal.jni.RustBackend
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * [Zip317] through the Rust backend: the fees come from librustzcash across the JNI boundary.
 */
class Zip317Test {
    @Test
    @SmallTest
    fun marginalFeeIsFiveThousandZatoshiBeforeZip2009AndOneThousandFromIt() =
        runTest {
            for ((network, reduction) in REDUCTION_HEIGHTS) {
                assertEquals(Zatoshi(5_000), Zip317.marginalFee(network, BlockHeight.new(reduction - 1)))
                assertEquals(Zatoshi(1_000), Zip317.marginalFee(network, BlockHeight.new(reduction)))
            }
        }

    /** The minimum fee is the marginal fee times the two grace actions of the rule, at the same height. */
    @Test
    @SmallTest
    fun minimumFeeIsTwoMarginalFees() =
        runTest {
            for ((network, reduction) in REDUCTION_HEIGHTS) {
                for (height in listOf(BlockHeight.new(reduction - 1), BlockHeight.new(reduction))) {
                    assertEquals(
                        Zatoshi(2 * Zip317.marginalFee(network, height).value),
                        Zip317.minimumFee(network, height)
                    )
                }
            }
        }

    @Test
    @SmallTest
    fun graceActionsAreTwo() =
        runTest {
            assertEquals(2, Zip317.graceActions())
        }

    /** The minimum fee is the marginal fee times the grace actions, across the JNI boundary too. */
    @Test
    @SmallTest
    fun minimumFeeIsTheMarginalFeeTimesTheGraceActions() =
        runTest {
            for ((network, reduction) in REDUCTION_HEIGHTS) {
                val height = BlockHeight.new(reduction)
                assertEquals(
                    Zatoshi(Zip317.marginalFee(network, height).value * Zip317.graceActions()),
                    Zip317.minimumFee(network, height)
                )
            }
        }

    /**
     * One post-quantum coin spent in full to one transparent address costs 53 logical actions on both sides of the
     * ZIP 2009 reduction, which is before NU8 on both networks, with no synchronizer and no post-quantum wallet layer.
     */
    @Test
    @SmallTest
    fun tpqCoinSpendFeeIsFiftyThreeLogicalActions() =
        runTest {
            for ((network, reduction) in REDUCTION_HEIGHTS) {
                assertEquals(Zatoshi(265_000), Zip317.tpqCoinSpendFee(network, BlockHeight.new(reduction - 1)))
                assertEquals(Zatoshi(53_000), Zip317.tpqCoinSpendFee(network, BlockHeight.new(reduction)))
                for (height in listOf(BlockHeight.new(reduction - 1), BlockHeight.new(reduction))) {
                    assertEquals(
                        Zatoshi(TPQ_COIN_SPEND_LOGICAL_ACTIONS * Zip317.marginalFee(network, height).value),
                        Zip317.tpqCoinSpendFee(network, height)
                    )
                }
            }
        }

    /**
     * From NU8, ZIP 317 Revision 3 counts a post-quantum input byte as one fifth of a legacy input byte, so the same
     * spend costs 10 logical actions, and still 53 at the block before.
     */
    @Test
    @SmallTest
    fun tpqCoinSpendFeeIsTenLogicalActionsFromNu8() =
        runTest {
            RustBackend.loadLibrary()
            for (network in listOf(ZcashNetwork.Mainnet, ZcashNetwork.Testnet)) {
                val nu8 = assertNotNull(network.nu8ActivationHeight, network.networkName)
                val before = BlockHeight.new(nu8.value - 1)
                assertEquals(Zatoshi(10_000), Zip317.tpqCoinSpendFee(network, nu8), network.networkName)
                assertEquals(
                    Zatoshi(NU8_TPQ_COIN_SPEND_LOGICAL_ACTIONS * Zip317.marginalFee(network, nu8).value),
                    Zip317.tpqCoinSpendFee(network, nu8)
                )
                assertEquals(
                    Zatoshi(TPQ_COIN_SPEND_LOGICAL_ACTIONS * Zip317.marginalFee(network, before).value),
                    Zip317.tpqCoinSpendFee(network, before)
                )
            }
        }

    /** The deprecated function keeps the value it always returned: the fee before ZIP 2009. */
    @Test
    @SmallTest
    @Suppress("DEPRECATION")
    fun marginalFeeWithoutAHeightIsTheFeeBeforeZip2009() =
        runTest {
            assertEquals(Zatoshi(5_000), Zip317.marginalFee())
        }

    private companion object {
        /** The logical actions of one single-key PQ input and one P2PKH output under ZIP 317 before NU8. */
        const val TPQ_COIN_SPEND_LOGICAL_ACTIONS = 53L

        /** The logical actions of the same spend under ZIP 317 Revision 3, from NU8. */
        const val NU8_TPQ_COIN_SPEND_LOGICAL_ACTIONS = 10L

        /** The height from which ZIP 2009 applies on each network. */
        val REDUCTION_HEIGHTS =
            listOf(
                ZcashNetwork.Mainnet to 3_590_000L,
                ZcashNetwork.Testnet to 4_465_026L
            )
    }
}
