@file:Suppress("MaxLineLength", "TooManyFunctions")

package com.zodl.slipstream.internal.spend

import cash.z.ecc.android.sdk.exception.PcztException
import cash.z.ecc.android.sdk.exception.TorUnavailableException
import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.internal.Backend
import cash.z.ecc.android.sdk.internal.ext.asSeedSpendException
import cash.z.ecc.android.sdk.internal.ext.clearContents
import cash.z.ecc.android.sdk.internal.ext.requireSingleStepForPczt
import cash.z.ecc.android.sdk.internal.ext.toProposalException
import cash.z.ecc.android.sdk.internal.ext.toTPQMoveException
import cash.z.ecc.android.sdk.internal.jni.SeedSpendException
import cash.z.ecc.android.sdk.internal.transaction.MigrationTransactionMarks
import cash.z.ecc.android.sdk.internal.transaction.SubmitDeadlines
import cash.z.ecc.android.sdk.internal.transaction.submitTransaction
import cash.z.ecc.android.sdk.model.Account
import cash.z.ecc.android.sdk.model.AccountUuid
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.MemoContent
import cash.z.ecc.android.sdk.model.OvkPolicy
import cash.z.ecc.android.sdk.model.Pczt
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.RecipientAddress
import cash.z.ecc.android.sdk.model.SdkFlags
import cash.z.ecc.android.sdk.model.TransactionSizeBound
import cash.z.ecc.android.sdk.model.TransactionSubmitResult
import cash.z.ecc.android.sdk.model.Zatoshi
import cash.z.ecc.android.sdk.model.ZcashNetwork
import cash.z.ecc.android.sdk.model.toBackendEncoding
import co.electriccoin.lightwallet.client.CombinedWalletClient
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import com.zodl.slipstream.internal.SlipstreamEngine
import com.zodl.slipstream.internal.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

/**
 * The R25-R28/R30-R34/R17 send + PCZT delegation over the *published* backend artifact
 * (`SDK_ADAPTER_PLAN.md` T8; DECISIONS.md D6: the engine is never in this path except the
 * post-store poke). Every proof/propose/create call is a one-hop delegation to [Backend]/
 * `RustBackend` - keys, proofs, and the mempool round-trip never touch `SlipstreamNative`.
 *
 * Threading residual (MASTER_SPEC R2's two-lane model, `KOTLIN_ROSETTA.md` section 0.3): every
 * `backend.*` call here rides `sdk-lib`'s own `SdkDispatchers.DATABASE_IO` ("zc-io") internally;
 * every `SlipstreamNative` call the poll loop makes rides `SlipstreamDispatchers.SLIPSTREAM_IO`
 * ("slipstream-io"). The two lanes are never the same thread and never share a mutex - DB safety
 * between them is WAL + `busy_timeout` (DECISIONS.md D5), not thread exclusion. This means a spend
 * call and a poll tick CAN interleave their SQLite transactions; the residual window this leaves
 * open is the same one the upstream SDK itself accepts between its own `zc-io` writer and any
 * third-party reader - this class adds no new exposure beyond what D5's WAL/busy_timeout pact
 * already covers.
 */
@Suppress("LongParameterList")
internal class SlipstreamSpendService(
    private val backend: Backend,
    private val walletClient: CombinedWalletClient,
    private val engine: SlipstreamEngine,
    private val sdkFlags: SdkFlags,
    private val network: ZcashNetwork,
    private val walletTip: suspend () -> Long?,
    /** Production: `SaplingParams.ensureDownloaded` (over Tor when enabled). Injected so tests never download. */
    private val ensureSaplingParams: suspend () -> Unit,
    private val readRawTransaction: suspend (FirstClassByteArray) -> FirstClassByteArray,
    /** The wallet's migration marks (see [MigrationTransactionMarks]); in memory by default (tests). */
    private val migrationMarks: MigrationTransactionMarks = MigrationTransactionMarks(null, ""),
    /** The server [walletClient] talks to; a submission that requires Tor goes to it over a Tor client. */
    private val defaultEndpoint: LightWalletEndpoint? = null,
    /** [ensureSaplingParams] over Tor only: for a proposal that requires Tor. */
    private val ensureSaplingParamsOverTor: suspend () -> Unit = { throw TorUnavailableException() },
    private val torRouting: MigrationTorRouting =
        MigrationTorRouting(migrationMarks, null, network, walletTip),
    /** The wallet's submit deadlines (see [SubmitDeadlines]); in memory by default (tests). */
    private val submitDeadlines: SubmitDeadlines = SubmitDeadlines(null, "")
) {
    /**
     * Proposes the move of [sources], already validated and encoded as [draws] (see `toJniTPQMoveDraws`), to
     * [account]'s own post-quantum receiver, with the same backend call and failure mapping as
     * `SdkSynchronizer.proposeTPQMigration`.
     */
    suspend fun proposeTPQMove(
        account: Account,
        draws: LongArray
    ): Proposal =
        runCatchingCancellable {
            Proposal.fromUnsafe(backend.proposeTPQMove(account.accountUuid.value, draws))
        }.getOrElse {
            throw it.toTPQMoveException()
        }

    /** The fee of the move [proposeTPQMove] would build for the same [draws], with the same failure mapping. */
    suspend fun quoteTPQMoveFee(
        account: Account,
        draws: LongArray
    ): Zatoshi =
        runCatchingCancellable {
            Zatoshi(backend.getTPQMoveFee(account.accountUuid.value, draws))
        }.getOrElse {
            throw it.toTPQMoveException()
        }

    @Throws(
        TransactionEncoderException.InsufficientFundsException::class,
        TransactionEncoderException.ProposalTooLargeException::class,
        TransactionEncoderException.ProposalSyncRequiredException::class,
        TransactionEncoderException.ProposalRecipientCannotReceiveMemoException::class,
        TransactionEncoderException.ProposalUnsupportedRecipientException::class,
        TransactionEncoderException.ProposalInvalidAmountException::class,
        TransactionEncoderException.ProposalFromParametersException::class
    )
    suspend fun proposeTransfer(
        account: Account,
        recipient: String,
        amount: Zatoshi,
        memo: String,
        sizeBound: TransactionSizeBound = TransactionSizeBound.CONSENSUS
    ): Proposal =
        runCatchingCancellable {
            Proposal.fromUnsafe(
                backend.proposeTransfer(
                    account.accountUuid.value,
                    recipient,
                    amount.value,
                    memo.toMemoBytesOrNull(),
                    sizeBound.toBackendEncoding()
                )
            )
        }.getOrElse {
            throw it.toProposalException(TransactionEncoderException::ProposalFromParametersException)
        }

    /**
     * Proposes sending the account's entire currently spendable shielded balance to [recipient],
     * with the ZIP 317 fee deducted from it - the same backend call and the same failure mapping
     * the upstream `TransactionEncoderImpl.proposeSendMax` uses, so a nothing-spendable or
     * fee-exceeds-balance refusal surfaces as [TransactionEncoderException.InsufficientFundsException]
     * and a rejected proposal as the typed exception for its reason.
     */
    @Throws(
        TransactionEncoderException.InsufficientFundsException::class,
        TransactionEncoderException.ProposalTooLargeException::class,
        TransactionEncoderException.ProposalSyncRequiredException::class,
        TransactionEncoderException.ProposalRecipientCannotReceiveMemoException::class,
        TransactionEncoderException.ProposalUnsupportedRecipientException::class,
        TransactionEncoderException.ProposalInvalidAmountException::class,
        TransactionEncoderException.ProposalFromParametersException::class
    )
    suspend fun proposeSendMax(
        account: Account,
        recipient: RecipientAddress,
        memo: MemoContent?,
        sizeBound: TransactionSizeBound = TransactionSizeBound.CONSENSUS
    ): Proposal =
        runCatchingCancellable {
            Proposal.fromUnsafe(
                backend.proposeSendMaxTransfer(
                    account.accountUuid.value,
                    recipient.encoding,
                    memo?.asMemoBytes()?.bytes?.byteArray,
                    sizeBound.toBackendEncoding()
                )
            )
        }.getOrElse {
            throw it.toProposalException(TransactionEncoderException::ProposalFromParametersException)
        }

    @Throws(
        TransactionEncoderException.InsufficientFundsException::class,
        TransactionEncoderException.ProposalTooLargeException::class,
        TransactionEncoderException.ProposalSyncRequiredException::class,
        TransactionEncoderException.ProposalRecipientCannotReceiveMemoException::class,
        TransactionEncoderException.ProposalUnsupportedRecipientException::class,
        TransactionEncoderException.ProposalInvalidAmountException::class,
        TransactionEncoderException.ProposalFromUriException::class
    )
    suspend fun proposeFulfillingPaymentUri(
        account: Account,
        uri: String,
        sizeBound: TransactionSizeBound = TransactionSizeBound.CONSENSUS
    ): Proposal =
        runCatchingCancellable {
            Proposal.fromUnsafe(backend.proposeTransferFromUri(account.accountUuid.value, uri, sizeBound.toBackendEncoding()))
        }.getOrElse {
            throw it.toProposalException(TransactionEncoderException::ProposalFromUriException)
        }

    @Throws(
        TransactionEncoderException.InsufficientFundsException::class,
        TransactionEncoderException.ProposalTooLargeException::class,
        TransactionEncoderException.ProposalSyncRequiredException::class,
        TransactionEncoderException.ProposalShieldingException::class
    )
    suspend fun proposeShielding(
        account: Account,
        shieldingThreshold: Zatoshi,
        memo: String,
        transparentReceiver: String?
    ): Proposal? =
        runCatchingCancellable {
            backend
                .proposeShielding(account.accountUuid.value, shieldingThreshold.value, memo.toMemoBytesOrNull(), transparentReceiver)
                ?.let(Proposal::fromUnsafe)
        }.getOrElse {
            throw it.toProposalException(TransactionEncoderException::ProposalShieldingException)
        }

    /**
     * Proposes the one-shot Orchard to Ironwood crossing: a single transaction carrying the
     * account's entire Orchard balance, which any chain observer can read off as such. The
     * scheduled, denomination-splitting alternative is [com.zodl.slipstream.MigrationSdk].
     */
    @Throws(
        TransactionEncoderException.InsufficientFundsException::class,
        TransactionEncoderException.ProposalTooLargeException::class,
        TransactionEncoderException.ProposalFromParametersException::class
    )
    suspend fun proposeOrchardToIronwoodMigration(account: Account): Proposal =
        runCatchingCancellable {
            Proposal.fromUnsafe(backend.proposeOrchardToIronwoodMigration(account.accountUuid.value))
        }.getOrElse {
            throw it.toProposalException(TransactionEncoderException::ProposalFromParametersException)
        }.also { migrationMarks.markProposal(it) }

    /**
     * Store-first (S-SPEND): `create` already wrote the transactions into `data.db`, so the FIRST
     * poke fires BEFORE any broadcast; the second poke covers whatever the submit fallback itself
     * stored (mined/expiry updates).
     *
     * The Sapling parameters are fetched only when [proposal] needs Sapling proofs (see
     * [ensureSaplingParamsFor]).
     */
    fun createProposedTransactions(
        proposal: Proposal,
        account: Account,
        seed: FirstClassByteArray,
        ovkPolicy: OvkPolicy = OvkPolicy.Sender,
        sizeBound: TransactionSizeBound = TransactionSizeBound.CONSENSUS
    ): Flow<TransactionSubmitResult> =
        flow {
            val requiresTor = migrationMarks.proposalRequiresTor(proposal)
            ensureSaplingParamsFor(
                backend,
                proposal,
                if (requiresTor) ensureSaplingParamsOverTor else ensureSaplingParams
            )
            // Marked here, before any submit: the transactions are already in the wallet database, so a resubmission
            // pass may answer for them while this flow is still submitting, or after the submit threw. A mark made
            // only as the results are emitted would leave that window unmarked, and one refusal for good then
            // rejects a migration transaction (a migration is never rejected), or a resubmission goes out without
            // the Tor it requires.
            val txIds =
                torRouting.creating {
                    migrationMarks.guardingCreation(proposal) {
                        val seedBytes = seed.byteArray.copyOf()
                        try {
                            backend.createProposedTransactions(
                                proposal.toUnsafe(),
                                account.accountUuid.value,
                                seedBytes,
                                discardOvk = ovkPolicy == OvkPolicy.Discard,
                                sizeBound = sizeBound.toBackendEncoding()
                            )
                        } catch (e: SeedSpendException) {
                            throw e.asSeedSpendException() ?: e
                        } finally {
                            seedBytes.clearContents()
                        }.also { ids ->
                            migrationMarks.markTransactionsOf(proposal, ids.map(::FirstClassByteArray))
                        }
                    }
                }
            engine.notifyTxChange()
            for (txId in txIds) {
                emit(submit(FirstClassByteArray(txId)))
            }
            engine.notifyTxChange()
        }

    @Throws(PcztException.MultiStepProposalUnsupportedException::class)
    suspend fun createPcztFromProposal(
        accountUuid: AccountUuid,
        proposal: Proposal,
        sizeBound: TransactionSizeBound = TransactionSizeBound.CONSENSUS
    ): Pczt {
        proposal.requireSingleStepForPczt()
        return Pczt(backend.createPcztFromProposal(accountUuid.value, proposal.toUnsafe(), sizeBound.toBackendEncoding()))
            .also { pczt ->
                // Marked by its transaction id, which signing and proving do not change, however the PCZT is carried.
                migrationMarks.markPcztOf(proposal, pczt)
            }
    }

    suspend fun redactPcztForSigner(pczt: Pczt): Pczt = Pczt(backend.redactPcztForSigner(pczt.toByteArray()))

    suspend fun pcztRequiresSaplingProofs(pczt: Pczt): Boolean = backend.pcztRequiresSaplingProofs(pczt.toByteArray())

    /**
     * For a PCZT of a transaction that requires Tor, the Sapling parameters are fetched over Tor only; nothing is
     * fetched when that requirement cannot be read.
     */
    suspend fun addProofsToPczt(pczt: Pczt): Pczt {
        if (migrationMarks.pcztRequiresTor(pczt)) ensureSaplingParamsOverTor() else ensureSaplingParams()
        return withContext(Dispatchers.Default) {
            Pczt(backend.addProofsToPczt(pczt.toByteArray()))
        }
    }

    fun createTransactionFromPczt(
        pcztWithProofs: Pczt,
        pcztWithSignatures: Pczt
    ): Flow<TransactionSubmitResult> =
        flow {
            val txId = backend.extractAndStoreTxFromPczt(pcztWithProofs.toByteArray(), pcztWithSignatures.toByteArray())
            engine.notifyTxChange()
            emit(submit(FirstClassByteArray(txId)))
            engine.notifyTxChange()
        }

    private suspend fun submit(txId: FirstClassByteArray): TransactionSubmitResult {
        val raw = readRawTransaction(txId)
        val deadline = submitDeadlines.deadlineOf(txId)
        return torRouting.submitNew(defaultEndpoint, raw, txId, deadline) {
            walletClient.submitTransaction(
                raw,
                txId,
                sdkFlags,
                network,
                submitDeadline = deadline,
                walletTip = walletTip
            )
        }
    }

    suspend fun getTransparentBalance(tAddr: String): Zatoshi = Zatoshi(backend.getTotalTransparentBalance(tAddr))
}

private fun String.toMemoBytesOrNull(): ByteArray? = takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8)
