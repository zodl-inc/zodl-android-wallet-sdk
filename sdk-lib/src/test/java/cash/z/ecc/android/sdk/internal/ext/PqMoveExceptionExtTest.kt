package cash.z.ecc.android.sdk.internal.ext

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.internal.jni.PqMoveRejectedException
import cash.z.ecc.android.sdk.model.TransactionPool
import kotlinx.coroutines.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

class PqMoveExceptionExtTest {
    @Test
    fun cancellation_is_rethrown_as_it_is() {
        val cancellation = CancellationException("cancelled")

        assertSame(cancellation, cancellation.toPqMoveException())
    }

    @Test
    fun a_rejection_becomes_the_typed_exception_of_its_reason() {
        assertEquals(
            TransactionEncoderException.PqMigrationNotActiveException,
            rejection(PqMoveRejectedException.NOT_ACTIVE).toPqMoveException()
        )
        assertEquals(
            TransactionEncoderException.PqMigrationAmountBelowFeeException,
            rejection(PqMoveRejectedException.BELOW_FEE).toPqMoveException()
        )
        assertIs<TransactionEncoderException.ProposalSyncRequiredException>(
            rejection(PqMoveRejectedException.SYNC_REQUIRED).toPqMoveException()
        )
        assertIs<TransactionEncoderException.ProposalTooLargeException>(
            rejection(PqMoveRejectedException.TOO_LARGE).toPqMoveException()
        )
        assertIs<TransactionEncoderException.PqMigrationMixedInputsUnsupportedException>(
            rejection(PqMoveRejectedException.MIXED_INPUTS).toPqMoveException()
        )
    }

    @Test
    fun a_pool_reason_names_its_pool() {
        val exceeds =
            rejection(PqMoveRejectedException.EXCEEDS_SPENDABLE, TransactionPool.SAPLING.name).toPqMoveException()
        val invalid =
            rejection(PqMoveRejectedException.INVALID_SOURCE, TransactionPool.TRANSPARENT.name).toPqMoveException()

        assertEquals(
            TransactionPool.SAPLING,
            assertIs<TransactionEncoderException.PqMigrationAmountExceedsSpendableException>(exceeds).pool
        )
        assertEquals(
            TransactionPool.TRANSPARENT,
            assertIs<TransactionEncoderException.PqMigrationInvalidSourceException>(invalid).pool
        )
    }

    @Test
    fun an_unknown_reason_a_pool_reason_without_a_pool_and_any_other_failure_are_the_parameters_wrapper() {
        assertIs<TransactionEncoderException.ProposalFromParametersException>(
            rejection("a_reason_from_a_newer_backend").toPqMoveException()
        )
        assertIs<TransactionEncoderException.ProposalFromParametersException>(
            rejection(PqMoveRejectedException.EXCEEDS_SPENDABLE).toPqMoveException()
        )
        assertIs<TransactionEncoderException.ProposalFromParametersException>(
            RuntimeException("the database is locked").toPqMoveException()
        )
    }

    private fun rejection(
        reason: String,
        pool: String? = null
    ) = PqMoveRejectedException(reason, pool, "refused")
}
