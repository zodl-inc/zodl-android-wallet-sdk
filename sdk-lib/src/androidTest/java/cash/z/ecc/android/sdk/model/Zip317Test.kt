package cash.z.ecc.android.sdk.model

import androidx.test.filters.SmallTest
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals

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

    /** The deprecated function keeps the value it always returned: the fee before ZIP 2009. */
    @Test
    @SmallTest
    @Suppress("DEPRECATION")
    fun marginalFeeWithoutAHeightIsTheFeeBeforeZip2009() =
        runTest {
            assertEquals(Zatoshi(5_000), Zip317.marginalFee())
        }

    private companion object {
        /** The height from which ZIP 2009 applies on each network. */
        val REDUCTION_HEIGHTS =
            listOf(
                ZcashNetwork.Mainnet to 3_590_000L,
                ZcashNetwork.Testnet to 4_465_026L
            )
    }
}
