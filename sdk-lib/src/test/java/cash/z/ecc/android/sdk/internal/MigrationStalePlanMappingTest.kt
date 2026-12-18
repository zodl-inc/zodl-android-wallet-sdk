package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.MigrationPlanStaleException
import cash.z.ecc.android.sdk.internal.jni.MigrationStalePlanException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Pins the mapping of the native stale-plan failure of a migration commit onto the public
 * [MigrationPlanStaleException], that its message still names `StalePlan` for callers matching on it, and that every
 * other failure passes through unchanged.
 */
class MigrationStalePlanMappingTest {
    @Test
    fun a_native_stale_plan_becomes_the_public_exception() {
        val native = MigrationStalePlanException("Error committing migration schedule: StalePlan")

        val thrown =
            assertFailsWith<MigrationPlanStaleException> {
                rethrowingStalePlan<Unit> { throw native }
            }

        assertSame(native, thrown.cause)
        assertTrue(thrown.message.orEmpty().contains("StalePlan"))
    }

    @Test
    fun any_other_failure_is_rethrown_unchanged() {
        val other = RuntimeException("Error committing migration: NoMigrationInProgress")

        val thrown =
            assertFailsWith<RuntimeException> {
                rethrowingStalePlan<Unit> { throw other }
            }

        assertSame(other, thrown)
    }

    @Test
    fun a_successful_call_returns_its_value() {
        assertEquals(42, rethrowingStalePlan { 42 })
    }
}
