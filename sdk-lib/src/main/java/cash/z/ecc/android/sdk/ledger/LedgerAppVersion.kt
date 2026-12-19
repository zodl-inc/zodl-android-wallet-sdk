package cash.z.ecc.android.sdk.ledger

/**
 * The version of the Zcash app running on a Ledger device.
 *
 * @param major The major version.
 * @param minor The minor version.
 * @param patch The patch version.
 * @param supportsPczt Whether this SDK signs with this version: Zcash app 3.12.0 or later, the first
 *        that accepts the NU8 consensus branch. Pairing refuses an older app with
 *        [cash.z.ecc.android.sdk.exception.LedgerException.AppTooOld].
 * @param supportsAccountExtension Whether this version can show an output that pays another account
 *        of the same device as that account (Zcash app 3.10.0 or later); see [LedgerSiblingAccount].
 * @param supportsUserAddressExtension Whether this version can show the whole unified address the
 *        user entered for a payment (Zcash app 3.11.0 or later). An older app shows only the
 *        receiver being paid; a wallet can suggest updating the app when this is false.
 */
@ConsistentCopyVisibility
data class LedgerAppVersion internal constructor(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val supportsPczt: Boolean,
    val supportsAccountExtension: Boolean = false,
    val supportsUserAddressExtension: Boolean = false
)
