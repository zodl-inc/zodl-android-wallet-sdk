package cash.z.ecc.android.sdk.internal.ext

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.internal.jni.TPQMoveRejectedException
import cash.z.ecc.android.sdk.model.TransactionPool
import kotlinx.coroutines.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

class TPQMoveExceptionExtTest {
    @Test
    fun cancellation_is_rethrown_as_it_is() {
        val cancellation = CancellationException("cancelled")

        assertSame(cancellation, cancellation.toTPQMoveException())
    }

    @Test
    fun a_rejection_becomes_the_typed_exception_of_its_reason() {
        assertEquals(
            TransactionEncoderException.TPQMigrationNotActiveException,
            rejection(TPQMoveRejectedException.NOT_ACTIVE).toTPQMoveException()
        )
        assertEquals(
            TransactionEncoderException.TPQMigrationAmountBelowFeeException,
            rejection(TPQMoveRejectedException.BELOW_FEE).toTPQMoveException()
        )
        assertIs<TransactionEncoderException.ProposalSyncRequiredException>(
            rejection(TPQMoveRejectedException.SYNC_REQUIRED).toTPQMoveException()
        )
        assertIs<TransactionEncoderException.ProposalTooLargeException>(
            rejection(TPQMoveRejectedException.TOO_LARGE).toTPQMoveException()
        )
        assertIs<TransactionEncoderException.TPQMigrationMixedInputsUnsupportedException>(
            rejection(TPQMoveRejectedException.MIXED_INPUTS).toTPQMoveException()
        )
    }

    @Test
    fun a_pool_reason_names_its_pool() {
        val exceeds =
            rejection(TPQMoveRejectedException.EXCEEDS_SPENDABLE, TransactionPool.SAPLING.name).toTPQMoveException()
        val invalid =
            rejection(TPQMoveRejectedException.INVALID_SOURCE, TransactionPool.TRANSPARENT.name).toTPQMoveException()

        assertEquals(
            TransactionPool.SAPLING,
            assertIs<TransactionEncoderException.TPQMigrationAmountExceedsSpendableException>(exceeds).pool
        )
        assertEquals(
            TransactionPool.TRANSPARENT,
            assertIs<TransactionEncoderException.TPQMigrationInvalidSourceException>(invalid).pool
        )
    }

    @Test
    fun an_unknown_reason_a_pool_reason_without_a_pool_and_any_other_failure_are_the_parameters_wrapper() {
        assertIs<TransactionEncoderException.ProposalFromParametersException>(
            rejection("a_reason_from_a_newer_backend").toTPQMoveException()
        )
        assertIs<TransactionEncoderException.ProposalFromParametersException>(
            rejection(TPQMoveRejectedException.EXCEEDS_SPENDABLE).toTPQMoveException()
        )
        assertIs<TransactionEncoderException.ProposalFromParametersException>(
            RuntimeException("the database is locked").toTPQMoveException()
        )
    }

    private fun rejection(
        reason: String,
        pool: String? = null
    ) = TPQMoveRejectedException(reason, pool, "refused")
}
