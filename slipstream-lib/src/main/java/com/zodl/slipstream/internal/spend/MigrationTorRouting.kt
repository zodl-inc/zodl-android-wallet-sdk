package com.zodl.slipstream.internal.spend

import cash.z.ecc.android.sdk.exception.TorUnavailableException
import cash.z.ecc.android.sdk.internal.SubmittabilityCheck
import cash.z.ecc.android.sdk.internal.transaction.MigrationTransactionMarks
import cash.z.ecc.android.sdk.internal.transaction.SubmitDeadline
import cash.z.ecc.android.sdk.internal.transaction.submitTransaction
import cash.z.ecc.android.sdk.internal.transactionSubmittability
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.SdkFlags
import cash.z.ecc.android.sdk.model.TransactionSubmitResult
import cash.z.ecc.android.sdk.model.ZcashNetwork
import cash.z.ecc.android.sdk.util.WalletClientFactory
import co.electriccoin.lightwallet.client.CombinedWalletClient
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Sends a migration that requires Tor ([MigrationTransactionMarks.requiresTor], persisted, so it holds across
 * retries and restarts) over Tor, whatever the wallet's global Tor setting. Every request of such a submission
 * (the height check, the send and the verification) goes over Tor on a client of its own; when Tor is not
 * available the submission fails and nothing is sent directly. Every other transaction is routed as before, except
 * that a retry ([submit]) of an unplanned one requires Tor while a creation is unresolved
 * ([MigrationTransactionMarks.hasUnresolvedCreation]): it may be a transaction that was stored and never marked.
 */
internal class MigrationTorRouting(
    private val marks: MigrationTransactionMarks,
    /** A factory whose clients can use Tor even when the wallet's global Tor setting is off; `null` fails closed. */
    private val torWalletClientFactory: WalletClientFactory?,
    private val network: ZcashNetwork,
    private val walletTip: suspend () -> Long?,
    private val submittability: SubmittabilityCheck = { rawTx, next ->
        transactionSubmittability(network, rawTx, next)
    }
) {
    /** The flags of a submission that must use Tor. */
    val torFlags = SdkFlags(isTorEnabled = true, isExchangeRateEnabled = false)

    private val creation = Mutex()
    private var isPlanned: (FirstClassByteArray) -> Boolean = { false }

    /** How [submit] tells a transaction that has a submit plan; without it every transaction counts as unplanned. */
    fun plannedBy(check: (FirstClassByteArray) -> Boolean) {
        isPlanned = check
    }

    /**
     * Runs [block], which stores new transactions and then marks them, so that [requiresTor] cannot answer for
     * one of them in between: a background resubmission would otherwise send it by the ordinary route.
     */
    suspend fun <T> creating(block: suspend () -> T): T = creation.withLock { block() }

    suspend fun requiresTor(txId: FirstClassByteArray): Boolean {
        creation.withLock { }
        return marks.requiresTor(txId)
    }

    /** A client for [endpoint] that can use Tor; the caller disposes it. */
    suspend fun torClient(endpoint: LightWalletEndpoint): CombinedWalletClient =
        (torWalletClientFactory ?: throw TorUnavailableException()).create(endpoint)

    /**
     * A retry of [txId]: as [submitNew], but first requiring Tor, persistently, for an unplanned transaction while
     * a creation is unresolved. When that cannot be persisted it throws and nothing is sent.
     */
    @Suppress("LongParameterList")
    suspend fun submit(
        endpoint: LightWalletEndpoint?,
        raw: FirstClassByteArray,
        txId: FirstClassByteArray,
        submitDeadline: SubmitDeadline?,
        ordinary: suspend () -> TransactionSubmitResult
    ): TransactionSubmitResult {
        if (!requiresTor(txId) && !isPlanned(txId) && marks.hasUnresolvedCreation()) {
            marks.requireTor(listOf(txId))
        }
        return submitNew(endpoint, raw, txId, submitDeadline, ordinary)
    }

    /**
     * The first submission of a transaction just created: submits [raw] to [endpoint] over Tor if [txId] requires
     * it, else as [ordinary] does. [submitDeadline] holds on the Tor route; [ordinary] applies it itself.
     */
    @Suppress("LongParameterList")
    suspend fun submitNew(
        endpoint: LightWalletEndpoint?,
        raw: FirstClassByteArray,
        txId: FirstClassByteArray,
        submitDeadline: SubmitDeadline?,
        ordinary: suspend () -> TransactionSubmitResult
    ): TransactionSubmitResult {
        if (!requiresTor(txId)) return ordinary()
        val client = torClient(endpoint ?: throw TorUnavailableException())
        return try {
            client.submitTransaction(raw, txId, torFlags, network, submittability, submitDeadline, walletTip)
        } finally {
            withContext(NonCancellable) { client.dispose() }
        }
    }
}
