package cash.z.ecc.android.sdk.model

import cash.z.ecc.android.sdk.internal.model.JniAccountBalance

data class AccountBalance(
    val sapling: WalletBalance,
    val orchard: WalletBalance,
    val ironwood: WalletBalance,
    val unshielded: Zatoshi,
    /**
     * Funds held at the account's own PQ transparent receivers, read from the coins the wallet DB stores for them. Kept
     * apart from [unshielded], which leaves them out, so each coin counts once and none triggers a shielding prompt;
     * zero before NU8.
     *
     * The figures are librustzcash's (`AccountBalance::pq_balance`): a coin that no in-flight proposal locks is
     * [PqTransparentBalance.spendable] once the wallet holds the spending key of its receiver. The balance is read with
     * the default confirmations policy, which counts transparent coins from zero confirmations, so an unconfirmed coin
     * counts as spendable too, while a proposal selects it only once it has the confirmations the proposal's policy
     * asks for. A locked coin, and a coin at a receiver whose key is not registered (see
     * `Synchronizer.provisionPqReceivers`), is [PqTransparentBalance.pending].
     */
    val pqTransparent: PqTransparentBalance = PqTransparentBalance.ZERO
) {
    companion object {
        fun new(jni: JniAccountBalance): AccountBalance =
            AccountBalance(
                sapling =
                    WalletBalance(
                        available = Zatoshi(jni.saplingVerifiedBalance),
                        changePending = Zatoshi(jni.saplingChangePending),
                        valuePending = Zatoshi(jni.saplingValuePending),
                        locked = Zatoshi(jni.saplingLockedBalance)
                    ),
                orchard =
                    WalletBalance(
                        available = Zatoshi(jni.orchardVerifiedBalance),
                        changePending = Zatoshi(jni.orchardChangePending),
                        valuePending = Zatoshi(jni.orchardValuePending),
                        locked = Zatoshi(jni.orchardLockedBalance)
                    ),
                ironwood =
                    WalletBalance(
                        available = Zatoshi(jni.ironwoodVerifiedBalance),
                        changePending = Zatoshi(jni.ironwoodChangePending),
                        valuePending = Zatoshi(jni.ironwoodValuePending),
                        locked = Zatoshi(jni.ironwoodLockedBalance)
                    ),
                unshielded = Zatoshi(jni.unshieldedBalance),
                pqTransparent =
                    PqTransparentBalance(
                        spendable = Zatoshi(jni.pqTransparentSpendable),
                        pending = Zatoshi(jni.pqTransparentPending)
                    )
            )
    }
}
