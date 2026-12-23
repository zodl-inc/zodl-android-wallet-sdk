package cash.z.ecc.android.sdk

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.TransactionPool
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.mockito.Mockito.mock
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * The default `proposeImmediateMigration(source, destination)` of [OrchardMigrationSdk], as an implementation written
 * before the overload existed sees it: only ORCHARD → IRONWOOD reaches its no-argument Orchard sweep.
 */
class OrchardMigrationSdkDefaultImmediateMigrationTest {
    private class OrchardSweepCalled : RuntimeException()

    private class LegacySdk(
        delegate: OrchardMigrationSdk
    ) : OrchardMigrationSdk by delegate {
        var orchardSweeps = 0
        val sentinel = OrchardSweepCalled()

        override suspend fun proposeImmediateMigration(): Proposal {
            orchardSweeps++
            throw sentinel
        }

        override suspend fun proposeImmediateMigration(
            source: TransactionPool,
            destination: TransactionPool
        ): Proposal = super<OrchardMigrationSdk>.proposeImmediateMigration(source, destination)

        override suspend fun proposeImmediateMigration(
            source: TransactionPool,
            destination: TransactionPool,
            requireTor: Boolean
        ): Proposal = super<OrchardMigrationSdk>.proposeImmediateMigration(source, destination, requireTor)
    }

    @Test
    fun a_required_tor_sweep_fails_closed_without_sweeping() =
        runTest {
            val sdk = LegacySdk(mock(OrchardMigrationSdk::class.java))
            assertFailsWith<UnsupportedOperationException> {
                sdk.proposeImmediateMigration(TransactionPool.ORCHARD, TransactionPool.IRONWOOD, requireTor = true)
            }
            assertEquals(0, sdk.orchardSweeps)
        }

    @Test
    fun a_sweep_not_requiring_tor_is_the_ordinary_one() =
        runTest {
            val sdk = LegacySdk(mock(OrchardMigrationSdk::class.java))
            assertFailsWith<OrchardSweepCalled> {
                sdk.proposeImmediateMigration(TransactionPool.ORCHARD, TransactionPool.IRONWOOD, requireTor = false)
            }
            assertEquals(1, sdk.orchardSweeps)
        }

    @Test
    fun orchard_to_ironwood_delegates_to_the_no_argument_sweep() =
        runTest {
            val sdk = LegacySdk(mock(OrchardMigrationSdk::class.java))
            val thrown =
                assertFailsWith<OrchardSweepCalled> {
                    sdk.proposeImmediateMigration(TransactionPool.ORCHARD, TransactionPool.IRONWOOD)
                }
            assertSame(sdk.sentinel, thrown)
            assertEquals(1, sdk.orchardSweeps)
        }

    @Test
    fun every_other_pair_fails_closed_without_sweeping_orchard() =
        runTest {
            val sdk = LegacySdk(mock(OrchardMigrationSdk::class.java))
            for (source in TransactionPool.entries) {
                for (destination in TransactionPool.entries) {
                    if (source == TransactionPool.ORCHARD && destination == TransactionPool.IRONWOOD) continue
                    val thrown =
                        assertFailsWith<TransactionEncoderException.ImmediateMigrationUnsupportedPoolsException> {
                            sdk.proposeImmediateMigration(source, destination)
                        }
                    assertEquals(source, thrown.source)
                    assertEquals(destination, thrown.destination)
                }
            }
            assertEquals(0, sdk.orchardSweeps)
        }
}
