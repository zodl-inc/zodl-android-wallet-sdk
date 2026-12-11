package cash.z.ecc.android.sdk.internal.jni

import androidx.annotation.Keep

/**
 * Thrown across the JNI boundary when committing an Orchard to Ironwood migration plan fails because the plan is
 * stale (`zcash_pool_migration`'s `CommitError::StalePlan`): it no longer matches the wallet's notes, the fee in
 * effect at the commit height (as across the ZIP 2009 fee reduction), or the build height. Nothing was built,
 * signed or stored. Thrown by `signNoteSplit`, `signAndStoreMigrationSchedule`, `createUnsignedNoteSplitPczt`,
 * `createUnsignedTransferPczts` and `createUnsignedPreparationPczts`.
 *
 * This is a distinct type so that `sdk-lib` can surface a typed error instead of matching message text. It is
 * constructed from native code, which is why it must be kept: the class name and the `(String)` constructor
 * signature are part of the JNI contract with `throw_if_plan_stale` in `migration.rs`, and are never referenced from
 * bytecode.
 */
@Keep
class MigrationStalePlanException(
    message: String
) : RuntimeException(message)
