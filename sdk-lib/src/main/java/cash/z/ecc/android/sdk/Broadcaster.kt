package cash.z.ecc.android.sdk

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.model.Account
import cash.z.ecc.android.sdk.model.CreatedTransaction
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.OvkPolicy
import cash.z.ecc.android.sdk.model.Pczt
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.TransactionSizeBound
import cash.z.ecc.android.sdk.model.TransactionSubmitResult
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint

/**
 * Creates transactions without immediately submitting them, and submits stored
 * transaction bytes to a specific lightwalletd endpoint.
 *
 * Transactions created through this API wait for the caller to submit them.
 * Once submitted, automatic retry uses the submitted endpoints instead of the
 * synchronizer's default endpoint.
 */
interface Broadcaster {
    /**
     * Creates and stores the transactions in [proposal] without submitting them.
     *
     * Created transactions will not be automatically resubmitted until they are
     * submitted through this API.
     *
     * The keys come from [seed], as in [Synchronizer.createProposedTransactions]: the account's spending key and the
     * post-quantum keys of the post-quantum transparent coins the proposal spends.
     *
     * @param account the account for which the proposal was created.
     * @param seed the seed [account] was derived from. The SDK wipes its own copy once the transactions are built.
     * @param ovkPolicy the outgoing viewing key to encrypt the transactions' outputs to. Use
     *        [OvkPolicy.Discard] when nobody holding the spending key may learn the recipients.
     * @param sizeBound the limits the transactions must stay within; consensus alone by default.
     *        Nothing is built when a transaction exceeds it, and
     *        [cash.z.ecc.android.sdk.exception.proposalTooLargeReason] on the failure returns the
     *        [TransactionEncoderException.ProposalTooLargeException] naming the exceeded cap.
     *
     * @throws TransactionEncoderException.AnchorNotFoundException if the transactions could
     *         not be created because no anchor was computable at the height the proposal
     *         anchors to. Scanning creates a checkpoint at every height a proposal can anchor
     *         to, so the expected recovery is to sync further and then create a new proposal;
     *         the failed proposal anchors to the same height, so retrying it unchanged is not
     *         expected to succeed on its own.
     * @throws TransactionEncoderException.SeedMismatchException if [seed] is not the seed [account]
     *         was derived from.
     * @throws TransactionEncoderException.AccountNotSeedDerivedException if [account] records no
     *         derivation from a seed.
     * @throws TransactionEncoderException.TPQSpendingKeyUnavailableException if a post-quantum coin
     *         of the proposal has no key the seed can sign it with.
     * @throws TransactionEncoderException.TPQSigningFailedException if signing a post-quantum coin
     *         failed.
     * @throws TransactionEncoderException.TransactionNotCreatedException if the transactions
     *         could not be created for another reason.
     */
    suspend fun createProposedTransactions(
        proposal: Proposal,
        account: Account,
        seed: FirstClassByteArray,
        ovkPolicy: OvkPolicy = OvkPolicy.Sender,
        sizeBound: TransactionSizeBound = TransactionSizeBound.CONSENSUS
    ): List<CreatedTransaction>

    /**
     * Finalizes and stores a separately proven and signed PCZT without submitting it.
     *
     * Created transactions will not be automatically resubmitted until they are
     * submitted through this API.
     */
    suspend fun createTransactionFromPczt(
        pcztWithProofs: Pczt,
        pcztWithSignatures: Pczt
    ): List<CreatedTransaction>

    /**
     * Submits [transaction] to the provided [endpoint].
     *
     * The endpoint is also remembered for automatic retry.
     */
    suspend fun submit(
        transaction: CreatedTransaction,
        endpoint: LightWalletEndpoint
    ): TransactionSubmitResult
}
