package cash.z.ecc.android.sdk.model

import androidx.test.filters.SmallTest
import cash.z.ecc.android.sdk.GiftCardWallets
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals

/**
 * [Zip317] through the Rust backend: the constants come from librustzcash across the JNI boundary.
 */
class Zip317Test {
    @Test
    @SmallTest
    fun marginalFeeIsFiveThousandZatoshi() =
        runTest {
            assertEquals(Zatoshi(5_000), Zip317.marginalFee())
        }

    @Test
    @SmallTest
    fun marginalFeeIsTheSameOnEveryCall() =
        runTest {
            assertEquals(Zip317.marginalFee(), Zip317.marginalFee())
        }

    @Test
    @SmallTest
    fun minimumFeeIsTenThousandZatoshi() =
        runTest {
            assertEquals(Zatoshi(10_000), Zip317.minimumFee())
        }

    @Test
    @SmallTest
    fun graceActionsAreTwo() =
        runTest {
            assertEquals(2, Zip317.graceActions())
        }

    /** `zip317::MINIMUM_FEE` is the marginal fee times the grace actions, across the JNI boundary too. */
    @Test
    @SmallTest
    fun minimumFeeIsTheMarginalFeeTimesTheGraceActions() =
        runTest {
            assertEquals(Zatoshi(Zip317.marginalFee().value * Zip317.graceActions()), Zip317.minimumFee())
        }

    /** The gift card pre-filter reads the minimum fee from librustzcash, not a restated constant. */
    @Test
    @SmallTest
    fun giftCardMinimumFeeIsTheZip317MinimumFee() =
        runTest {
            assertEquals(Zip317.minimumFee(), GiftCardWallets.Default.minimumFee())
        }
}
