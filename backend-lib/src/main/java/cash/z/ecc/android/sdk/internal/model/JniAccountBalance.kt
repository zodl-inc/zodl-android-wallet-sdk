package cash.z.ecc.android.sdk.internal.model

import androidx.annotation.Keep
import cash.z.ecc.android.sdk.internal.jni.JNI_ACCOUNT_UUID_BYTES_SIZE

/**
 * Serves as cross layer (Kotlin, Rust) communication class.
 *
 * @param accountUuid the account UUID in ByteArray
 * @param saplingVerifiedBalance The verified account balance in the Sapling pool.
 * @param saplingChangePending The value in the account of Sapling change notes that do
 *        not yet have sufficient confirmations to be spendable.
 * @param saplingValuePending The value in the account of all remaining received Sapling
 *        notes that either do not have sufficient confirmations to be spendable, or for
 *        which witnesses cannot yet be constructed without additional scanning.
 * @param saplingLockedBalance The value in the account of Sapling notes the wallet sees
 *        as committed to be spent by a transaction proposal or PCZT.
 * @param orchardVerifiedBalance The verified account balance in the Orchard pool.
 * @param orchardChangePending The value in the account of Orchard change notes that do
 *        not yet have sufficient confirmations to be spendable.
 * @param orchardValuePending The value in the account of all remaining received Orchard
 *        notes that either do not have sufficient confirmations to be spendable, or for
 *        which witnesses cannot yet be constructed without additional scanning.
 * @param orchardLockedBalance The value in the account of Orchard notes the wallet sees
 *        as committed to be spent by a transaction proposal or PCZT.
 * @param ironwoodVerifiedBalance The verified account balance in the Ironwood pool.
 * @param ironwoodChangePending The value in the account of Ironwood change notes that do
 *        not yet have sufficient confirmations to be spendable.
 * @param ironwoodValuePending The value in the account of all remaining received Ironwood
 *        notes that either do not have sufficient confirmations to be spendable, or for
 *        which witnesses cannot yet be constructed without additional scanning.
 * @param ironwoodLockedBalance The value in the account of Ironwood notes the wallet sees
 *        as committed to be spent by a transaction proposal or PCZT.
 * @param unshieldedBalance The total account balance in the transparent pool,
 *        including unconfirmed funds, that must be shielded before use. It leaves out the
 *        funds at the account's post-quantum transparent receivers, which the two
 *        `tpq` values report.
 * @param unshieldedSpendable The part of [unshieldedBalance] that has the confirmations a
 *        payment requires, is unlocked and is mature, which a post-quantum move can spend.
 * @param tpqSpendable The value at the account's post-quantum transparent
 *        receivers that a payment can select: unlocked coins with the confirmations the
 *        policy requires of them, at a receiver whose spending key the wallet holds. Change,
 *        such as the coin a Quantum Safe move pays the account itself (its transaction spends
 *        an output of the receiving account), needs the trusted count (3); a coin received
 *        from someone else needs the untrusted count (10).
 * @param tpqPending The rest of the value at the account's post-quantum transparent
 *        receivers, which is not spendable yet.
 * @throws IllegalArgumentException if the values are inconsistent.
 */
@Keep
@Suppress("LongParameterList")
class JniAccountBalance(
    val accountUuid: ByteArray,
    val saplingVerifiedBalance: Long,
    val saplingChangePending: Long,
    val saplingValuePending: Long,
    val saplingLockedBalance: Long,
    val orchardVerifiedBalance: Long,
    val orchardChangePending: Long,
    val orchardValuePending: Long,
    val orchardLockedBalance: Long,
    val ironwoodVerifiedBalance: Long,
    val ironwoodChangePending: Long,
    val ironwoodValuePending: Long,
    val ironwoodLockedBalance: Long,
    val unshieldedBalance: Long,
    val unshieldedSpendable: Long,
    val tpqSpendable: Long,
    val tpqPending: Long,
) {
    init {
        require(accountUuid.size == JNI_ACCOUNT_UUID_BYTES_SIZE) {
            "Account UUID must be 16 bytes"
        }
        require(saplingVerifiedBalance >= MIN_INCLUSIVE) {
            "Sapling verified balance $saplingVerifiedBalance must by equal or above $MIN_INCLUSIVE"
        }
        require(saplingChangePending >= MIN_INCLUSIVE) {
            "Sapling change pending $saplingChangePending must by equal or above $MIN_INCLUSIVE"
        }
        require(saplingValuePending >= MIN_INCLUSIVE) {
            "Sapling value pending $saplingValuePending must by equal or above $MIN_INCLUSIVE"
        }
        require(saplingLockedBalance >= MIN_INCLUSIVE) {
            "Sapling locked balance $saplingLockedBalance must by equal or above $MIN_INCLUSIVE"
        }
        require(orchardVerifiedBalance >= MIN_INCLUSIVE) {
            "Orchard verified balance $orchardVerifiedBalance must by equal or above $MIN_INCLUSIVE"
        }
        require(orchardChangePending >= MIN_INCLUSIVE) {
            "Orchard change pending $orchardChangePending must by equal or above $MIN_INCLUSIVE"
        }
        require(orchardValuePending >= MIN_INCLUSIVE) {
            "Orchard value pending $orchardValuePending must by equal or above $MIN_INCLUSIVE"
        }
        require(orchardLockedBalance >= MIN_INCLUSIVE) {
            "Orchard locked balance $orchardLockedBalance must by equal or above $MIN_INCLUSIVE"
        }
        require(ironwoodVerifiedBalance >= MIN_INCLUSIVE) {
            "Ironwood verified balance $ironwoodVerifiedBalance must by equal or above $MIN_INCLUSIVE"
        }
        require(ironwoodChangePending >= MIN_INCLUSIVE) {
            "Ironwood change pending $ironwoodChangePending must by equal or above $MIN_INCLUSIVE"
        }
        require(ironwoodValuePending >= MIN_INCLUSIVE) {
            "Ironwood value pending $ironwoodValuePending must by equal or above $MIN_INCLUSIVE"
        }
        require(ironwoodLockedBalance >= MIN_INCLUSIVE) {
            "Ironwood locked balance $ironwoodLockedBalance must by equal or above $MIN_INCLUSIVE"
        }
        require(unshieldedBalance >= MIN_INCLUSIVE) {
            "Unshielded balance $unshieldedBalance must by equal or above $MIN_INCLUSIVE"
        }
        require(unshieldedSpendable >= MIN_INCLUSIVE) {
            "Unshielded spendable $unshieldedSpendable must by equal or above $MIN_INCLUSIVE"
        }
        require(unshieldedSpendable <= unshieldedBalance) {
            "Unshielded spendable $unshieldedSpendable must not exceed the unshielded balance $unshieldedBalance"
        }
        require(tpqSpendable >= MIN_INCLUSIVE) {
            "PQ transparent spendable $tpqSpendable must by equal or above $MIN_INCLUSIVE"
        }
        require(tpqPending >= MIN_INCLUSIVE) {
            "PQ transparent pending $tpqPending must by equal or above $MIN_INCLUSIVE"
        }
    }

    companion object {
        const val MIN_INCLUSIVE = 0
    }
}
