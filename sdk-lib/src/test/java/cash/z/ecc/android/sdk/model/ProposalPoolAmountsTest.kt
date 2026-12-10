package cash.z.ecc.android.sdk.model

import cash.z.ecc.android.sdk.internal.model.ProposalUnsafe
import cash.z.ecc.android.sdk.internal.model.ProposalUnsafe.SourcePool
import kotlin.test.Test
import kotlin.test.assertEquals

class ProposalPoolAmountsTest {
    private val proposal =
        Proposal.fromUnsafe(
            ProposalUnsafe.synthetic(
                inputs = mapOf(SourcePool.TRANSPARENT to 50_000_000L, SourcePool.ORCHARD to 120_000_000L),
                transactionRequest = "zcash:tpq?amount=1.69",
                fee = 5_000L,
                change = 0L
            )
        )

    @Test
    fun amount_drawn_from_a_pool_is_the_sum_of_its_inputs() {
        assertEquals(Zatoshi(50_000_000), proposal.amountDrawnFrom(TransactionPool.TRANSPARENT))
        assertEquals(Zatoshi(120_000_000), proposal.amountDrawnFrom(TransactionPool.ORCHARD))
        assertEquals(Zatoshi(0), proposal.amountDrawnFrom(TransactionPool.SAPLING))
    }

    @Test
    fun the_pq_pool_is_never_drawn_from() {
        assertEquals(Zatoshi(0), proposal.amountDrawnFrom(TransactionPool.PQ_TRANSPARENT))
    }

    @Test
    fun the_payment_is_what_is_drawn_minus_fee_and_change() {
        val withChange =
            Proposal.fromUnsafe(
                ProposalUnsafe.synthetic(
                    inputs = mapOf(SourcePool.ORCHARD to 200_000_000L),
                    transactionRequest = "zcash:tpq?amount=1.2",
                    fee = 5_000L,
                    change = 79_995_000L
                )
            )

        assertEquals(Zatoshi(79_995_000), withChange.changeAmount())
        assertEquals(Zatoshi(120_000_000), withChange.totalPaymentAmount())
        assertEquals(Zatoshi(5_000), withChange.totalFeeRequired())
    }

    @Test
    fun a_proposal_does_not_use_pq_transparent_inputs_until_core_marks_them() {
        assertEquals(false, proposal.usesPqTransparentInputs())
        assertEquals(Zatoshi(0), proposal.amountDrawnFrom(TransactionPool.PQ_TRANSPARENT))
    }
}
