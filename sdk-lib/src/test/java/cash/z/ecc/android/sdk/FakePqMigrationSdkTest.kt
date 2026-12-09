package cash.z.ecc.android.sdk

import cash.z.ecc.android.sdk.model.Zatoshi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FakePqMigrationSdkTest {
    private val sdk = FakePqMigrationSdk(fee = Zatoshi(20_000L))

    @Test
    fun pqBalanceStartsAtZero() =
        runBlocking {
            assertEquals(Zatoshi(0L), sdk.observePqBalance().first())
        }

    @Test
    fun defaultSelectionMovesWholeTransparentOnly() =
        runBlocking {
            val proposal = sdk.proposeMigration(sdk.defaultSelection())

            assertEquals(setOf(PqSourcePool.TRANSPARENT), proposal.fromPools.keys)
            assertEquals(Zatoshi(10_000_000L - 20_000L), proposal.amountReceived)
            assertEquals(Zatoshi(20_000L), proposal.fee)
        }

    @Test
    fun shieldedAndTransparentAreSummedIntoOneProposal() =
        runBlocking {
            val selection =
                PqMigrationSelection(
                    includeTransparent = true,
                    shieldedAmounts = mapOf(PqSourcePool.ORCHARD to Zatoshi(100_000_000L))
                )

            val proposal = sdk.proposeMigration(selection)

            assertEquals(Zatoshi(110_000_000L - 20_000L), proposal.amountReceived)
            assertEquals(setOf(PqSourcePool.TRANSPARENT, PqSourcePool.ORCHARD), proposal.fromPools.keys)
        }

    @Test
    fun amountAboveBalanceIsRejectedPerPool() {
        val selection =
            PqMigrationSelection(
                includeTransparent = false,
                shieldedAmounts = mapOf(PqSourcePool.SAPLING to Zatoshi(999_000_000_000L))
            )

        val failure = assertFailsWith<PqMigrationFailure> { runBlocking { sdk.proposeMigration(selection) } }

        assertEquals(PqMigrationException.AmountExceedsBalance(PqSourcePool.SAPLING), failure.reason)
    }

    @Test
    fun emptySelectionIsRejected() {
        val selection = PqMigrationSelection(includeTransparent = false, shieldedAmounts = emptyMap())

        val failure = assertFailsWith<PqMigrationFailure> { runBlocking { sdk.proposeMigration(selection) } }

        assertEquals(PqMigrationException.NothingSelected, failure.reason)
    }

    @Test
    fun transparentPoolCannotCarryCustomAmount() {
        assertFailsWith<IllegalArgumentException> {
            PqMigrationSelection(true, mapOf(PqSourcePool.TRANSPARENT to Zatoshi(1L)))
        }
        assertTrue(PqSourcePool.ORCHARD.isShielded)
    }
}
