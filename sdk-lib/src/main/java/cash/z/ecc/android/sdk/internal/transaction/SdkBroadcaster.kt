package cash.z.ecc.android.sdk.internal.transaction

import cash.z.ecc.android.sdk.Broadcaster
import cash.z.ecc.android.sdk.model.Account
import cash.z.ecc.android.sdk.model.CreatedTransaction
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.OvkPolicy
import cash.z.ecc.android.sdk.model.Pczt
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.SdkFlags
import cash.z.ecc.android.sdk.model.TransactionSizeBound
import cash.z.ecc.android.sdk.model.TransactionSubmitResult
import cash.z.ecc.android.sdk.model.ZcashNetwork
import cash.z.ecc.android.sdk.util.WalletClientFactory
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlin.time.Instant

internal class SdkBroadcaster(
    private val txManager: OutboundTransactionManager,
    private val transactionSubmitter: TransactionSubmitter,
    private val pendingSubmitPlanStore: PendingSubmitPlanStore
) : Broadcaster {
    override suspend fun createProposedTransactions(
        proposal: Proposal,
        account: Account,
        seed: FirstClassByteArray,
        ovkPolicy: OvkPolicy,
        sizeBound: TransactionSizeBound,
        submitDeadline: Instant?
    ): List<CreatedTransaction> =
        pendingSubmitPlanStore.createAndMarkAwaitingSubmitPlan(
            isMigration = isMigrationProposal(proposal),
            migrationProposal = proposal,
            submitDeadline = submitDeadline
        ) {
            txManager
                .createProposedTransactions(proposal, account, seed, ovkPolicy, sizeBound)
                .map { it.toCreatedTransaction() }
        }

    override suspend fun createTransactionFromPczt(
        pcztWithProofs: Pczt,
        pcztWithSignatures: Pczt,
        submitDeadline: Instant?
    ): List<CreatedTransaction> =
        pendingSubmitPlanStore.createAndMarkAwaitingSubmitPlan(submitDeadline = submitDeadline) {
            listOf(
                txManager
                    .extractAndStoreTxFromPczt(pcztWithProofs, pcztWithSignatures)
                    .toCreatedTransaction()
            )
        }

    override suspend fun submit(
        transaction: CreatedTransaction,
        endpoint: LightWalletEndpoint
    ): TransactionSubmitResult = recordingEndpointAfterSubmit(transaction, endpoint)

    // A migration's transactions are marked by id when they are created, so that they are never rejected. A PCZT's
    // transaction was marked by id when the PCZT was created from a migration proposal (see
    // MigrationTransactionMarks), so creating a transaction from a PCZT marks nothing more.
    private suspend fun isMigrationProposal(proposal: Proposal) =
        pendingSubmitPlanStore.migrationMarks.isMigrationProposal(proposal)

    // Legacy Synchronizer APIs route through the same plan-store machinery as the public
    // Broadcaster so the sync-loop's resubmit step skips in-flight submits.
    @Suppress("LongParameterList")
    internal suspend fun createAndSubmitProposedTransactions(
        proposal: Proposal,
        account: Account,
        seed: FirstClassByteArray,
        endpoint: LightWalletEndpoint,
        ovkPolicy: OvkPolicy = OvkPolicy.Sender,
        sizeBound: TransactionSizeBound = TransactionSizeBound.CONSENSUS
    ): Flow<TransactionSubmitResult> =
        pendingSubmitPlanStore
            .createAndMarkAwaitingSubmitPlan(
                isMigration = isMigrationProposal(proposal),
                migrationProposal = proposal
            ) {
                txManager
                    .createProposedTransactions(proposal, account, seed, ovkPolicy, sizeBound)
                    .map { it.toCreatedTransaction() }
            }.createSubmitResultFlow { transaction ->
                recordingEndpointAfterSubmit(transaction, endpoint)
            }

    internal suspend fun createAndSubmitTransactionFromPczt(
        pcztWithProofs: Pczt,
        pcztWithSignatures: Pczt,
        endpoint: LightWalletEndpoint
    ): Flow<TransactionSubmitResult> =
        pendingSubmitPlanStore
            .createAndMarkAwaitingSubmitPlan {
                listOf(
                    txManager
                        .extractAndStoreTxFromPczt(pcztWithProofs, pcztWithSignatures)
                        .toCreatedTransaction()
                )
            }.asFlow()
            .map { transaction ->
                recordingEndpointAfterSubmit(transaction, endpoint)
            }

    // Record the endpoint after submit returns so the in-flight window stays at AwaitingPlan
    // and the sync loop's resubmit step doesn't race it. finally + NonCancellable fires on
    // every exit (Success/Failure/throw) — AwaitingPlan strands the tx (resubmit skips that
    // state), Ready is the state the resubmit loop retries through SubmitPlanExecutor. The
    // endpoint's answer is recorded with it, so a transaction becomes Rejected, which the resubmit loop skips, once
    // every endpoint answered explicitly, none accepted and every refusal was for good. The submission is recorded as
    // started first, so that while it has not answered (or if it never does: it threw or was cancelled, perhaps
    // after the request was sent) another endpoint's refusal cannot reject a transaction this one may accept.
    // The result returned carries the SDK's verdict, not the raw answer: Success once any endpoint accepted the
    // transaction, and a Failure's rejection only when the store recorded it as Rejected.
    private suspend fun recordingEndpointAfterSubmit(
        transaction: CreatedTransaction,
        endpoint: LightWalletEndpoint
    ): TransactionSubmitResult {
        var result: TransactionSubmitResult? = null
        pendingSubmitPlanStore.recordSubmitStarted(transaction.txId, endpoint)
        try {
            result = transactionSubmitter.submit(transaction, endpoint)
        } finally {
            withContext(NonCancellable) {
                pendingSubmitPlanStore.addSubmitEndpoint(transaction, endpoint, result)
            }
        }
        return pendingSubmitPlanStore.withVerdict(transaction.txId, checkNotNull(result))
    }
}

internal interface TransactionSubmitter {
    suspend fun submit(
        transaction: CreatedTransaction,
        endpoint: LightWalletEndpoint
    ): TransactionSubmitResult
}

/**
 * Submits to an endpoint over the connection the wallet is configured for, except for a transaction [requiresTor]
 * names: that one is sent with [torWalletClientFactory] and every call of its submission (the server height read,
 * the send and the verification) is made in Tor mode, whatever the global Tor setting is. When Tor cannot be used
 * the submission fails; it is never sent directly instead.
 */
@Suppress("LongParameterList")
internal class EndpointTransactionSubmitter(
    private val walletClientFactory: WalletClientFactory,
    private val torWalletClientFactory: WalletClientFactory?,
    private val sdkFlags: SdkFlags,
    private val network: ZcashNetwork,
    private val requiresTor: suspend (FirstClassByteArray) -> Boolean,
    private val submitDeadline: suspend (FirstClassByteArray) -> SubmitDeadline?,
    private val walletTip: suspend () -> Long?
) : TransactionSubmitter {
    override suspend fun submit(
        transaction: CreatedTransaction,
        endpoint: LightWalletEndpoint
    ): TransactionSubmitResult {
        val deadline = submitDeadline(transaction.txId)
        val isTorRequired = requiresTor(transaction.txId)
        val factory =
            (if (isTorRequired) torWalletClientFactory else walletClientFactory)
                ?: return torUnavailable(transaction.txId)
        val walletClient = factory.create(endpoint)
        try {
            return walletClient.submitTransaction(
                transaction.raw,
                transaction.txId,
                if (isTorRequired) sdkFlags.copy(isTorEnabled = true) else sdkFlags,
                network,
                submitDeadline = deadline,
                walletTip = walletTip
            )
        } finally {
            withContext(NonCancellable) {
                walletClient.dispose()
            }
        }
    }

    private fun torUnavailable(txId: FirstClassByteArray) =
        TransactionSubmitResult.Failure(
            txId = txId,
            grpcError = true,
            code = TOR_UNAVAILABLE_CODE,
            description = "Tor is required for this transaction and is not available",
            isTorFailure = true
        )

    private companion object {
        const val TOR_UNAVAILABLE_CODE = -1
    }
}

private fun List<CreatedTransaction>.createSubmitResultFlow(
    submit: suspend (CreatedTransaction) -> TransactionSubmitResult
): Flow<TransactionSubmitResult> {
    var anySubmissionFailed = false
    return asFlow()
        .map { transaction ->
            if (anySubmissionFailed) {
                // Skip both submit and addSubmitEndpoint — later legs of dependent proposals
                // (shield → spend) stay AwaitingPlan and are skipped by the resubmit loop.
                TransactionSubmitResult.NotAttempted(transaction.txId)
            } else {
                val submission = submit(transaction)
                when (submission) {
                    is TransactionSubmitResult.Success -> {
                        // Expected state
                    }

                    is TransactionSubmitResult.Failure,
                    is TransactionSubmitResult.NotAttempted -> {
                        anySubmissionFailed = true
                    }
                }
                submission
            }
        }
}
