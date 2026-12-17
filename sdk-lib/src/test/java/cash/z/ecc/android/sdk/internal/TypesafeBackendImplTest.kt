package cash.z.ecc.android.sdk.internal

import cash.z.ecc.android.sdk.exception.RustLayerException
import cash.z.ecc.android.sdk.fixture.AccountFixture
import cash.z.ecc.android.sdk.internal.jni.JNI_ACCOUNT_KEY_OVERLAP_WOULD_UPGRADE
import cash.z.ecc.android.sdk.internal.jni.SingleUseAddressGapLimitReachedException
import cash.z.ecc.android.sdk.internal.model.JniAccount
import cash.z.ecc.android.sdk.internal.model.JniAccountKeyOverlap
import cash.z.ecc.android.sdk.internal.model.JniQuantumSafeConditions
import cash.z.ecc.android.sdk.internal.model.JniUnifiedSpendingKey
import cash.z.ecc.android.sdk.model.Account
import cash.z.ecc.android.sdk.model.AccountKeyOverlap
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.QuantumSafeConditions
import cash.z.ecc.android.sdk.model.TransactionSizeBound
import cash.z.ecc.android.sdk.model.UnifiedFullViewingKey
import kotlinx.coroutines.runBlocking
import org.mockito.ArgumentMatchers
import org.mockito.ArgumentMatchers.isNull
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TypesafeBackendImplTest {
    @Test
    fun createProposedTransactions_passes_the_account_and_wipes_the_transient_seed_copy() =
        runBlocking {
            val seedBytes = ByteArray(32) { (it + 1).toByte() }
            val seed = FirstClassByteArray(seedBytes.copyOf())
            val account = AccountFixture.new()
            val proposal = Proposal.fromByteArray(fakeProposalBytes())

            var capturedSeedBytes: ByteArray? = null
            val backend = mock(Backend::class.java)
            `when`(
                backend.createProposedTransactions(
                    eq(proposal.toUnsafe()),
                    any(),
                    any(),
                    eq(false),
                    isNull()
                )
            ).thenAnswer { invocation ->
                assertContentEquals(account.accountUuid.value, invocation.getArgument<ByteArray>(1))
                val passedBytes = invocation.getArgument<ByteArray>(2)
                capturedSeedBytes = passedBytes
                assertContentEquals(seedBytes, passedBytes, "the seed must reach the backend intact")
                listOf(byteArrayOf(9))
            }

            TypesafeBackendImpl(backend).createProposedTransactions(proposal, account, seed)

            val wipedBytes = assertNotNull(capturedSeedBytes)
            assertContentEquals(ByteArray(32), wipedBytes, "the transient seed copy must be wiped after use")
            assertContentEquals(seedBytes, seed.byteArray, "the caller's seed is left as it was")
        }

    @Test
    fun a_size_bound_reaches_the_backend_in_its_encoding_and_consensus_as_null() =
        runBlocking {
            val seed = FirstClassByteArray(ByteArray(32) { 1 })
            val account = AccountFixture.new()
            val proposal = Proposal.fromByteArray(fakeProposalBytes())
            val bound = TransactionSizeBound(maxShieldedActions = 75, maxOrchardActions = 0)
            val captured = mutableListOf<LongArray?>()
            val backend = mock(Backend::class.java)
            // `any()` matches `null` too, so this one stub answers both calls.
            `when`(backend.createProposedTransactions(eq(proposal.toUnsafe()), any(), any(), eq(false), any()))
                .thenAnswer { invocation ->
                    captured += invocation.getArgument<LongArray?>(4)
                    listOf(byteArrayOf(9))
                }

            TypesafeBackendImpl(backend).createProposedTransactions(proposal, account, seed, sizeBound = bound)
            TypesafeBackendImpl(backend).createProposedTransactions(proposal, account, seed)

            assertContentEquals(longArrayOf(-1, 75, -1, 0, -1, -1, -1, -1), captured[0])
            assertNull(captured[1])
        }

    @Test
    fun findAccountSharingKeyComponents_passes_the_encoding_and_maps_the_overlap() =
        runBlocking {
            val ufvk = UnifiedFullViewingKey(OVERLAP_UFVK)
            val jniAccount =
                JniAccount(
                    accountName = "Existing",
                    accountUuid = ByteArray(OVERLAP_ACCOUNT_UUID_SIZE) { it.toByte() },
                    hdAccountIndex = -1L,
                    keySource = null,
                    seedFingerprint = null,
                    ufvk = OVERLAP_UFVK,
                    uivk = null
                )
            val backend = mock(Backend::class.java)
            `when`(backend.findAccountKeyOverlap(OVERLAP_UFVK))
                .thenReturn(JniAccountKeyOverlap(jniAccount, JNI_ACCOUNT_KEY_OVERLAP_WOULD_UPGRADE))

            val overlap = assertNotNull(TypesafeBackendImpl(backend).findAccountSharingKeyComponents(ufvk))

            assertEquals(AccountKeyOverlap.Kind.WOULD_UPGRADE, overlap.kind)
            assertEquals(Account.new(jniAccount), overlap.account)
        }

    @Test
    fun findAccountSharingKeyComponents_returns_null_when_no_account_overlaps() =
        runBlocking {
            val backend = mock(Backend::class.java)
            `when`(backend.findAccountKeyOverlap(OVERLAP_UFVK)).thenReturn(null)

            val ufvk = UnifiedFullViewingKey(OVERLAP_UFVK)
            val overlap = TypesafeBackendImpl(backend).findAccountSharingKeyComponents(ufvk)

            assertNull(overlap)
        }

    @Test
    fun setAccountName_forwards_the_uuid_bytes_and_name() =
        runBlocking<Unit> {
            val accountUuid = AccountFixture.new().accountUuid
            val backend = mock(Backend::class.java)

            TypesafeBackendImpl(backend).setAccountName(accountUuid, RENAMED_ACCOUNT_NAME)
            verify(backend).setAccountName(accountUuid.value, RENAMED_ACCOUNT_NAME)
        }

    @Test
    fun a_reached_gap_limit_is_its_own_typed_exception() =
        runBlocking {
            val accountUuid = AccountFixture.new().accountUuid
            val backend = mock(Backend::class.java)
            val cause = SingleUseAddressGapLimitReachedException("gap limit reached")
            `when`(backend.getSingleUseTransparentAddress(accountUuid.value)).thenThrow(cause)

            val exception =
                assertFailsWith<RustLayerException.SingleUseAddressGapLimitReachedException> {
                    TypesafeBackendImpl(backend).getSingleUseTransparentAddress(accountUuid)
                }

            assertSame(cause, exception.cause)
        }

    @Test
    fun the_post_quantum_address_check_is_the_backend_answer() {
        val backend = mock(Backend::class.java)
        `when`(backend.isPqTransparentAddr(PQ_ONLY_ADDRESS)).thenReturn(true)
        `when`(backend.isPqTransparentAddr(ORDINARY_ADDRESS)).thenReturn(false)

        val typesafe = TypesafeBackendImpl(backend)

        assertTrue(typesafe.isPqTransparentAddr(PQ_ONLY_ADDRESS))
        assertFalse(typesafe.isPqTransparentAddr(ORDINARY_ADDRESS))
    }

    @Test
    fun the_memo_capability_check_is_the_backend_answer() {
        val backend = mock(Backend::class.java)
        `when`(backend.canReceiveMemo(ORDINARY_ADDRESS)).thenReturn(true)
        `when`(backend.canReceiveMemo(PQ_ONLY_ADDRESS)).thenReturn(false)

        val typesafe = TypesafeBackendImpl(backend)

        assertTrue(typesafe.canReceiveMemo(ORDINARY_ADDRESS))
        assertFalse(typesafe.canReceiveMemo(PQ_ONLY_ADDRESS))
    }

    @Test
    fun quantum_safe_conditions_are_read_for_the_account_and_mapped() =
        runBlocking {
            val accountUuid = AccountFixture.new().accountUuid
            val backend = mock(Backend::class.java)
            `when`(backend.getQuantumSafeConditions(accountUuid.value))
                .thenReturn(
                    JniQuantumSafeConditions(isSeedAccount = true, isUpgradeActive = false, isNetworkSupported = true)
                )

            val conditions = TypesafeBackendImpl(backend).getQuantumSafeConditions(accountUuid)

            assertEquals(
                QuantumSafeConditions(isSeedAccount = true, isUpgradeActive = false, isNetworkSupported = true),
                conditions
            )
        }

    /**
     * A minimal, hand-encoded `cash.z.wallet.sdk.ffi.Proposal` protobuf message — see
     * `OrchardMigrationSdkImplTest.fakeProposalBytes` for the full rationale. Just field 2
     * (`feeRule`) set to `Zip317` (3), with no steps, which is enough to round-trip through
     * `Proposal.fromByteArray`.
     */
    private fun fakeProposalBytes(): ByteArray {
        val fieldNumber = 2
        val wireTypeVarint = 0
        val tag = (fieldNumber shl 3) or wireTypeVarint
        val feeRuleZip317 = 3
        return byteArrayOf(tag.toByte(), feeRuleZip317.toByte())
    }

    /**
     * `ArgumentMatchers.eq`/`.any` return `null` (they're platform-typed Java statics that only
     * register a matcher as a side effect). Kotlin inserts a not-null assertion when that `null`
     * flows into a non-null-typed Kotlin parameter, so these wrappers register the real matcher
     * and hand back a value Kotlin already knows is non-null.
     */
    private fun <T> eq(value: T): T = ArgumentMatchers.eq(value) ?: value

    private fun <T> any(): T {
        @Suppress("UNCHECKED_CAST")
        return ArgumentMatchers.any<T>() ?: (null as T)
    }

    companion object {
        private const val OVERLAP_UFVK = "uviewtest1overlapfixture"
        private const val OVERLAP_ACCOUNT_UUID_SIZE = 16
        private const val RENAMED_ACCOUNT_NAME = "Renamed account"
        private const val PQ_ONLY_ADDRESS = "tutest1pqonlyfixture"
        private const val ORDINARY_ADDRESS = "utest1ordinaryfixture"
    }
}
