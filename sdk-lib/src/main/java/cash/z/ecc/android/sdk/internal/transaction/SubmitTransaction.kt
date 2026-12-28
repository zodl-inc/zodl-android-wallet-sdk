@file:Suppress("TooManyFunctions")

package cash.z.ecc.android.sdk.internal.transaction

import cash.z.ecc.android.sdk.internal.SubmissionRefusal
import cash.z.ecc.android.sdk.internal.SubmittabilityCheck
import cash.z.ecc.android.sdk.internal.Twig
import cash.z.ecc.android.sdk.internal.TypesafeBackend
import cash.z.ecc.android.sdk.internal.checkSubmittable
import cash.z.ecc.android.sdk.internal.ext.toHexReversed
import cash.z.ecc.android.sdk.internal.transactionSubmittability
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.SdkFlags
import cash.z.ecc.android.sdk.model.TransactionSubmitResult
import cash.z.ecc.android.sdk.model.ZcashNetwork
import co.electriccoin.lightwallet.client.CombinedWalletClient
import co.electriccoin.lightwallet.client.ServiceMode
import co.electriccoin.lightwallet.client.health.withOhttpDecisiveCall
import co.electriccoin.lightwallet.client.model.BlockHeightUnsafe
import co.electriccoin.lightwallet.client.model.RawTransactionUnsafe
import co.electriccoin.lightwallet.client.model.Response
import co.electriccoin.lightwallet.client.model.SendResponseUnsafe
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException

/** Local result codes for a transaction the SDK refuses to submit. Nothing is sent. */
internal const val SUBMIT_REFUSED_WRONG_BRANCH = TransactionSubmitResult.Failure.CODE_WRONG_CONSENSUS_BRANCH
internal const val SUBMIT_REFUSED_EXPIRED = TransactionSubmitResult.Failure.CODE_EXPIRED

/** The code of an attempt cut off before its submit deadline, a transport failure. Not a code any server returns. */
internal const val SUBMIT_CUT_OFF_CODE = -9104

/**
 * Submits [rawTransaction] unless the network would reject it. The height of the
 * server the transaction is about to go to is read first, on this same client, and a transaction built
 * for another consensus branch than the next block's, or one that has expired by then, is refused
 * locally: submitting it can only leak it. The next block is the one after the higher of that height
 * and the wallet's own tip ([walletTip], when it is known). Every network upgrade (NU7, NU8) changes
 * the consensus branch, so a transaction signed just before an activation and submitted just after it
 * is such a case. The transaction is read and judged by the Rust layer, which parses it with librustzcash;
 * when it cannot be judged it is not refused. When the height cannot be read nothing is submitted.
 * Production callers keep the default [submittability], the Rust layer's check bound to [network]; a plain JVM unit
 * test, which has no native library, substitutes a stand-in.
 *
 * With a [submitDeadline] (see [SubmitDeadline]) nothing is requested once it is too late to start an attempt, which
 * is checked again right before the send. Every caller that sends a stored transaction passes the deadline stored for
 * it; only the migration broadcaster, whose transactions have none, omits it.
 */
@Suppress("LongParameterList", "ReturnCount")
internal suspend fun CombinedWalletClient.submitTransaction(
    rawTransaction: FirstClassByteArray,
    txId: FirstClassByteArray,
    sdkFlags: SdkFlags,
    network: ZcashNetwork,
    submittability: SubmittabilityCheck = { rawTx, next -> transactionSubmittability(network, rawTx, next) },
    submitDeadline: SubmitDeadline? = null,
    walletTip: suspend () -> Long?
): TransactionSubmitResult {
    if (submitDeadline?.isPastLimit == true) return submitDeadlinePassed(txId)
    try {
        val resultWithoutSending =
            submitDeadline.cuttingOff(onCutOff = { submitDeadlinePassed(txId) }) {
                resultWithoutSending(rawTransaction, txId, sdkFlags, walletTip, submittability)
            }
        if (resultWithoutSending != null) return resultWithoutSending
        if (submitDeadline?.isPastLimit == true) return submitDeadlinePassed(txId)
        return submitDeadline.cuttingOff(onCutOff = { submitCutOff(txId) }) {
            submitUnchecked(rawTransaction, txId, sdkFlags)
        }
    } finally {
        // The submission's connection (and circuit) is not reused after it: release it at once instead
        // of keeping it open for as long as this client lives.
        if (sdkFlags.isTorEnabled) {
            withContext(NonCancellable) { closeGroup(txId.submitGroup) }
        }
    }
}

/**
 * Runs [block], but no longer than until the cut-off of this deadline; [onCutOff] is the result then. A cancellation
 * of the caller is not a cut-off and is thrown as usual.
 */
private suspend fun <T> SubmitDeadline?.cuttingOff(
    onCutOff: () -> T,
    block: suspend () -> T
): T {
    if (this == null) return block()
    var outcome = onCutOff
    withTimeoutOrNull(untilCutOff) {
        val value = block()
        outcome = { value }
    }
    return outcome()
}

/**
 * The result of a submission that sends nothing, or `null` when the transaction may be sent.
 *
 * A transaction that was mined but not scanned yet looks expired from here, and the server already has it. As
 * everywhere else, the network is trusted over the local view: that send landed, so it is not a failure. Only a block
 * of the main chain counts. A transaction the server holds in its mempool or in an orphaned block was refused for a
 * reason (wrong branch, expired) that keeps it from ever being mined.
 */
private suspend fun CombinedWalletClient.resultWithoutSending(
    rawTransaction: FirstClassByteArray,
    txId: FirstClassByteArray,
    sdkFlags: SdkFlags,
    walletTip: suspend () -> Long?,
    submittability: SubmittabilityCheck
): TransactionSubmitResult? {
    val serverHeight =
        withOhttpDecisiveCall {
            getLatestBlockHeight(
                serviceMode = sdkFlags ifTor txId.submitGroup
            )
        }
    val refusal =
        submissionRefusal(rawTransaction, txId, serverHeight, walletTip(), submittability)
    return when {
        refusal == null -> {
            null
        }

        refusal.isLocalRefusal() && isTransactionMined(txId, sdkFlags) -> {
            Twig.info {
                "SUCCESS (verified mined): refused locally but already submitted: " +
                    txId.byteArray.toHexReversed()
            }
            TransactionSubmitResult.Success(txId)
        }

        else -> {
            refusal
        }
    }
}

/** The Tor group of one transaction's submission: its height read, send and verification share one circuit. */
internal val FirstClassByteArray.submitGroup: ServiceMode
    get() = ServiceMode.Group("submit-${byteArray.toHexReversed()}")

/**
 * The failure to return instead of submitting, or null when the transaction may be submitted. Judged at
 * the height after the higher of the server's latest block and the wallet's tip, so a server that lags
 * the wallet cannot make an old-branch transaction look valid. The transaction is judged at that height by
 * [submittability].
 */
internal fun submissionRefusal(
    rawTransaction: FirstClassByteArray,
    txId: FirstClassByteArray,
    serverHeight: Response<BlockHeightUnsafe>,
    walletTip: Long? = null,
    submittability: SubmittabilityCheck,
): TransactionSubmitResult.Failure? =
    when (serverHeight) {
        is Response.Success -> {
            val next = BlockHeight.new(maxOf(serverHeight.result.value, walletTip ?: 0L) + 1)
            when (checkSubmittable(rawTransaction.byteArray, next, submittability)) {
                SubmissionRefusal.WRONG_BRANCH -> {
                    refused(txId, SUBMIT_REFUSED_WRONG_BRANCH, "Built for another consensus branch than block $next")
                }

                SubmissionRefusal.EXPIRED -> {
                    refused(txId, SUBMIT_REFUSED_EXPIRED, "Expired before block $next")
                }

                else -> {
                    null
                }
            }
        }

        is Response.Failure -> {
            TransactionSubmitResult.Failure(
                txId = txId,
                grpcError = true,
                code = serverHeight.code,
                description = "Could not read the server height before submitting: ${serverHeight.description}",
                isTorFailure = serverHeight is Response.Failure.OverTor,
            )
        }
    }

/**
 * The wallet's own tip for the submission check: its chain tip, the end of its scan queue, which is what the engine
 * builds against and can be ahead of the highest block it has scanned. The highest scanned block counts too, in case
 * the chain tip cannot be read. Null when neither can be read, in which case the server's height alone is judged.
 */
internal suspend fun walletTipForSubmission(backend: TypesafeBackend): Long? =
    listOfNotNull(
        readWalletHeight("chain tip") { backend.getChainTipHeight()?.value },
        readWalletHeight("scanned height") { backend.getMaxScannedHeight()?.value },
    ).maxOrNull()

@Suppress("TooGenericExceptionCaught")
private inline fun readWalletHeight(what: String, read: () -> Long?): Long? =
    try {
        read()
    } catch (e: Exception) {
        Twig.warn(e) { "Could not read the wallet's $what for the submission check" }
        null
    }

/** Whether this failure is the SDK's own refusal to submit, as opposed to an answer from the network. */
internal fun TransactionSubmitResult.Failure.isLocalRefusal(): Boolean =
    isWrongConsensusBranch || isExpired || isSubmitDeadlinePassed

private fun submitDeadlinePassed(txId: FirstClassByteArray) =
    refused(
        txId,
        TransactionSubmitResult.Failure.CODE_SUBMIT_DEADLINE_PASSED,
        "The submit deadline is near or past"
    )

private fun submitCutOff(txId: FirstClassByteArray) =
    TransactionSubmitResult.Failure(
        txId = txId,
        grpcError = true,
        code = SUBMIT_CUT_OFF_CODE,
        description = "Cut off before the submit deadline"
    )

private fun refused(
    txId: FirstClassByteArray,
    code: Int,
    description: String
) = TransactionSubmitResult.Failure(txId = txId, grpcError = false, code = code, description = description)

private suspend fun CombinedWalletClient.submitUnchecked(
    rawTransaction: FirstClassByteArray,
    txId: FirstClassByteArray,
    sdkFlags: SdkFlags
): TransactionSubmitResult {
    val initialResult =
        withOhttpDecisiveCall {
            submitTransaction(
                tx = rawTransaction.byteArray,
                serviceMode =
                    sdkFlags ifTor txId.submitGroup
            )
        }.toSubmitResult(txId)

    // Trust the network over the submit-side error: if the server confirms it has this tx,
    // the broadcast already landed (Zebra's MempoolError::InMempool / AlreadyQueued, zcashd's
    // already-in-chain, or any future variant). Skip the misleading failure UI.
    if (initialResult is TransactionSubmitResult.Failure && !initialResult.grpcError) {
        if (fetchKnownTransaction(txId, sdkFlags) != null) {
            Twig.info {
                "SUCCESS (verified known to server): submit transaction for: ${txId.byteArray.toHexReversed()}"
            }
            return TransactionSubmitResult.Success(txId)
        }
    }

    return initialResult
}

private suspend fun CombinedWalletClient.isTransactionMined(
    txId: FirstClassByteArray,
    sdkFlags: SdkFlags
): Boolean = fetchKnownTransaction(txId, sdkFlags) is RawTransactionUnsafe.MainChain

@Suppress("TooGenericExceptionCaught")
private suspend fun CombinedWalletClient.fetchKnownTransaction(
    txId: FirstClassByteArray,
    sdkFlags: SdkFlags
): RawTransactionUnsafe? =
    try {
        val response =
            fetchTransaction(
                txId = txId.byteArray,
                serviceMode =
                    sdkFlags ifTor txId.submitGroup
            )
        when (response) {
            is Response.Success -> response.result
            else -> null
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Twig.warn(t) {
            "Failed to verify whether server knows tx ${txId.byteArray.toHexReversed()}; treating as unknown"
        }
        null
    }

internal fun Response<SendResponseUnsafe>.toSubmitResult(txId: FirstClassByteArray): TransactionSubmitResult =
    when (this) {
        is Response.Success -> {
            if (result.code == 0) {
                Twig.info {
                    "SUCCESS: submit transaction completed for: ${txId.byteArray.toHexReversed()}"
                }
                TransactionSubmitResult.Success(txId)
            } else {
                Twig.error {
                    "FAILURE! submit transaction ${txId.byteArray.toHexReversed()} " +
                        "completed with response: ${result.code}: ${result.message}"
                }
                TransactionSubmitResult.Failure(
                    txId = txId,
                    grpcError = false,
                    code = result.code,
                    description = result.message
                )
            }
        }

        is Response.Failure -> {
            Twig.error {
                "FAILURE! submit transaction failed with gRPC response: $code: $description"
            }
            TransactionSubmitResult.Failure(
                txId = txId,
                grpcError = true,
                code = code,
                description = description,
                isTorFailure = this is Response.Failure.OverTor,
            )
        }
    }
