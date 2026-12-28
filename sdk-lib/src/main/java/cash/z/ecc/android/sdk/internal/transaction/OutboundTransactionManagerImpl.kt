package cash.z.ecc.android.sdk.internal.transaction

import cash.z.ecc.android.sdk.internal.model.EncodedTransaction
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
import co.electriccoin.lightwallet.client.CombinedWalletClient

@Suppress("TooManyFunctions")
internal class OutboundTransactionManagerImpl(
    internal val encoder: TransactionEncoder,
    private val walletClient: CombinedWalletClient,
    private val sdkFlags: SdkFlags,
    private val network: ZcashNetwork,
    private val submitDeadline: suspend (FirstClassByteArray) -> SubmitDeadline?,
    private val walletTip: suspend () -> Long?
) : OutboundTransactionManager {
    /**
     * Creates a proposal for transferring funds from a ZIP-321 compliant payment URI
     *
     * @param account the account from which to transfer funds.
     * @param uri a ZIP-321 compliant payment URI
     *
     * @return the proposal or an exception
     */
    override suspend fun proposeTransferFromUri(
        account: Account,
        uri: String,
        sizeBound: TransactionSizeBound
    ): Proposal = encoder.proposeTransferFromUri(account, uri, sizeBound)

    override suspend fun proposeTransfer(
        account: Account,
        recipient: String,
        amount: Zatoshi,
        memo: String,
        sizeBound: TransactionSizeBound
    ): Proposal {
        val memoBytes =
            if (memo.isBlank()) {
                null
            } else {
                memo.toByteArray()
            }
        return encoder.proposeTransfer(account, recipient, amount, memoBytes, sizeBound)
    }

    override suspend fun proposeOrchardToIronwoodMigration(account: Account): Proposal =
        encoder.proposeOrchardToIronwoodMigration(account)

    override suspend fun proposeShielding(
        account: Account,
        shieldingThreshold: Zatoshi,
        memo: String,
        transparentReceiver: String?
    ): Proposal? {
        val memoBytes =
            if (memo.isBlank()) {
                null
            } else {
                memo.toByteArray()
            }
        return encoder.proposeShielding(account, shieldingThreshold, memoBytes, transparentReceiver)
    }

    override suspend fun proposeSendMax(
        account: Account,
        recipient: RecipientAddress,
        memo: MemoContent?,
        sizeBound: TransactionSizeBound
    ): Proposal = encoder.proposeSendMax(account, recipient, memo, sizeBound)

    override suspend fun createProposedTransactions(
        proposal: Proposal,
        account: Account,
        seed: FirstClassByteArray,
        ovkPolicy: OvkPolicy,
        sizeBound: TransactionSizeBound
    ): List<EncodedTransaction> = encoder.createProposedTransactions(proposal, account, seed, ovkPolicy, sizeBound)

    override suspend fun submit(encodedTransaction: EncodedTransaction): TransactionSubmitResult =
        walletClient.submitTransaction(
            encodedTransaction.raw,
            encodedTransaction.txId,
            sdkFlags,
            network,
            submitDeadline = submitDeadline(encodedTransaction.txId),
            walletTip = walletTip
        )

    override suspend fun createPcztFromProposal(
        accountUuid: AccountUuid,
        proposal: Proposal,
        sizeBound: TransactionSizeBound
    ) = encoder.createPcztFromProposal(accountUuid, proposal, sizeBound)

    override suspend fun redactPcztForSigner(pczt: Pczt): Pczt = encoder.redactPcztForSigner(pczt)

    override suspend fun pcztRequiresSaplingProofs(pczt: Pczt): Boolean = encoder.pcztRequiresSaplingProofs(pczt)

    override suspend fun addProofsToPczt(pczt: Pczt) = encoder.addProofsToPczt(pczt)

    override suspend fun extractAndStoreTxFromPczt(
        pcztWithProofs: Pczt,
        pcztWithSignatures: Pczt
    ) = encoder.extractAndStoreTxFromPczt(pcztWithProofs, pcztWithSignatures)

    override suspend fun isValidShieldedAddress(address: String) = encoder.isValidShieldedAddress(address)

    override suspend fun isValidTransparentAddress(address: String) = encoder.isValidTransparentAddress(address)

    override suspend fun isValidUnifiedAddress(address: String) = encoder.isValidUnifiedAddress(address)

    override suspend fun isValidTexAddress(address: String) = encoder.isValidTexAddress(address)

    //
    // Helper functions
    //

    companion object {
        @Suppress("LongParameterList")
        fun new(
            encoder: TransactionEncoder,
            lightWalletClient: CombinedWalletClient,
            sdkFlags: SdkFlags,
            network: ZcashNetwork,
            submitDeadline: suspend (FirstClassByteArray) -> SubmitDeadline?,
            walletTip: suspend () -> Long?
        ): OutboundTransactionManager =
            OutboundTransactionManagerImpl(
                encoder,
                lightWalletClient,
                sdkFlags,
                network,
                submitDeadline,
                walletTip
            )
    }
}
