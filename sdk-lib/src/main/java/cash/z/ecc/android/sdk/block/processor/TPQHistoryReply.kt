package cash.z.ecc.android.sdk.block.processor

import co.electriccoin.lightwallet.client.model.RawTransactionUnsafe
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile

/**
 * The largest block, `MAX_BLOCK_BYTES` of `zcash_protocol::constants` (the consensus `MAX_BLOCK_SIZE`), and so the
 * largest transaction a post-quantum history reply may hold, as Slipstream's `PqReplyLimits::transaction_bytes`.
 */
internal const val TPQ_HISTORY_MAX_TRANSACTION_BYTES = 2_000_000

/**
 * The most blocks one post-quantum history lookup asks for: one history window of Slipstream,
 * `NU7_DEFAULT_TX_EXPIRY_DELTA + 1` of `zcash_protocol::consensus`. librustzcash requests a receiver's history from NU8
 * to the chain tip in one request (zcash/librustzcash#3735), so each lookup takes the first window of it, which keeps
 * the reply's byte budget at [TPQ_HISTORY_REPLY_BYTES_PER_BLOCK] for at most this many blocks.
 */
internal const val TPQ_HISTORY_WINDOW_BLOCKS = 121

/** The most transactions Slipstream accepts per block of a window (`PQ_HISTORY_MAX_TXS_PER_BLOCK`). */
private const val TPQ_HISTORY_MAX_TRANSACTIONS_PER_BLOCK = 100

/**
 * The most transactions the reply to a range of more than one block may hold, Slipstream's
 * `PQ_HISTORY_MAX_TXS_PER_REQUEST`. A reply past it is asked again in halves; a single block has no count limit, as
 * a payer can put any number of transactions into one block.
 */
internal const val TPQ_HISTORY_MAX_REPLY_TRANSACTIONS =
    TPQ_HISTORY_MAX_TRANSACTIONS_PER_BLOCK * TPQ_HISTORY_WINDOW_BLOCKS

/**
 * The bytes the reply may hold in all for each block of the requested range, `MAX_BLOCK_BYTES` as Slipstream's
 * `PqReplyLimits::bytes_per_block`: a range of `n` blocks holds at most `n` full blocks of transactions.
 */
internal const val TPQ_HISTORY_REPLY_BYTES_PER_BLOCK = 2_000_000L

/**
 * The least a transaction of a reply is charged against its byte budget, Slipstream's
 * `TPQ_HISTORY_MIN_TRANSACTION_BYTES`: no transaction mined since Sapling is shorter, and it keeps a reply to a single
 * block, which has no count limit, to at most 100,000 transactions.
 */
internal const val TPQ_HISTORY_MIN_TRANSACTION_BYTES = 20

/**
 * The limits of a post-quantum history reply, as Slipstream's `PqReplyLimits`: at most [transactions] transactions
 * when the range spans more than one block, none larger than [transactionBytes], and at most [bytesPerBlock] for each
 * block of the range in all, each transaction charged at least [TPQ_HISTORY_MIN_TRANSACTION_BYTES].
 */
internal data class TPQHistoryReplyLimits(
    val transactions: Int,
    val transactionBytes: Int,
    val bytesPerBlock: Long
) {
    companion object {
        val DEFAULT =
            TPQHistoryReplyLimits(
                transactions = TPQ_HISTORY_MAX_REPLY_TRANSACTIONS,
                transactionBytes = TPQ_HISTORY_MAX_TRANSACTION_BYTES,
                bytesPerBlock = TPQ_HISTORY_REPLY_BYTES_PER_BLOCK
            )
    }
}

/** A post-quantum history reply, collected by [collectWithin]. */
internal sealed interface TPQHistoryReply {
    /** The whole reply, within the limits. */
    data class Complete(
        val transactions: List<RawTransactionUnsafe>
    ) : TPQHistoryReply

    /** The reply to a range of more than one block went past the count limit; the range is asked again in halves. */
    data object TooManyTransactions : TPQHistoryReply

    /** The reply went past a byte limit: the server is misbehaving, and nothing of the reply is kept. */
    data object TooManyBytes : TPQHistoryReply
}

/**
 * Collects the reply to a post-quantum history request over [blocks] blocks while it stays within [limits], as
 * Slipstream's `PqReplyReceived::take` does: each transaction is charged its size, and at least
 * [TPQ_HISTORY_MIN_TRANSACTION_BYTES]; the count limit is checked first, then the byte limits.
 *
 * @return the whole reply, or the limit a transaction went past; the rest of the reply is then not read, as the
 * collection of the stream is cancelled
 */
internal suspend fun Flow<RawTransactionUnsafe>.collectWithin(
    limits: TPQHistoryReplyLimits,
    blocks: Long
): TPQHistoryReply {
    val totalBytes = limits.bytesPerBlock * blocks
    var transactions = 0
    var bytes = 0L
    var overflow: TPQHistoryReply? = null
    val reply =
        transformWhile { transaction ->
            val size = transaction.data.size
            transactions++
            bytes += maxOf(size, TPQ_HISTORY_MIN_TRANSACTION_BYTES)
            overflow =
                when {
                    blocks > 1 && transactions > limits.transactions -> TPQHistoryReply.TooManyTransactions
                    size > limits.transactionBytes || bytes > totalBytes -> TPQHistoryReply.TooManyBytes
                    else -> null
                }
            if (overflow == null) {
                emit(transaction)
            }
            overflow == null
        }.toList()
    return overflow ?: TPQHistoryReply.Complete(reply)
}
