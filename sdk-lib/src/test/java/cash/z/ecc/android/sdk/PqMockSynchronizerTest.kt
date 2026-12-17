package cash.z.ecc.android.sdk

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.model.Account
import cash.z.ecc.android.sdk.model.AccountBalance
import cash.z.ecc.android.sdk.model.AccountUuid
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.CreatedTransaction
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.OvkPolicy
import cash.z.ecc.android.sdk.model.Pczt
import cash.z.ecc.android.sdk.model.PqDraw
import cash.z.ecc.android.sdk.model.PqTransparentBalance
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.QuantumSafeConditions
import cash.z.ecc.android.sdk.model.TransactionPool
import cash.z.ecc.android.sdk.model.TransactionSizeBound
import cash.z.ecc.android.sdk.model.TransactionState
import cash.z.ecc.android.sdk.model.TransactionSubmitResult
import cash.z.ecc.android.sdk.model.WalletBalance
import cash.z.ecc.android.sdk.model.Zatoshi
import cash.z.ecc.android.sdk.model.ZcashNetwork
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PqMockSynchronizerTest {
    private val uuid = AccountUuid.new(ByteArray(16) { it.toByte() })
    private val account = Account(uuid, null, null, null, null, null, null)

    private fun wallet(value: Long) = WalletBalance(Zatoshi(value), Zatoshi(0), Zatoshi(0))

    private val balance =
        AccountBalance(
            sapling = wallet(0),
            orchard = wallet(300_000_000),
            ironwood = wallet(10_000_000),
            unshielded = Zatoshi(50_000_000)
        )

    private val innerBalances = MutableStateFlow<Map<AccountUuid, AccountBalance>?>(mapOf(uuid to balance))

    private val tip = BlockHeight.new(4_800_000L)
    private val networkHeight = MutableStateFlow<BlockHeight?>(tip)

    /** The real broadcaster behind the mock: it records what reaches it and attempts nothing. */
    private val innerBroadcaster =
        object : Broadcaster {
            val submitted = mutableListOf<CreatedTransaction>()
            val creations = mutableListOf<Triple<Proposal, Account, FirstClassByteArray>>()

            override suspend fun createProposedTransactions(
                proposal: Proposal,
                account: Account,
                seed: FirstClassByteArray,
                ovkPolicy: OvkPolicy,
                sizeBound: TransactionSizeBound
            ): List<CreatedTransaction> {
                creations += Triple(proposal, account, seed)
                return emptyList()
            }

            override suspend fun createTransactionFromPczt(
                pcztWithProofs: Pczt,
                pcztWithSignatures: Pczt
            ): List<CreatedTransaction> = emptyList()

            override suspend fun submit(
                transaction: CreatedTransaction,
                endpoint: LightWalletEndpoint
            ): TransactionSubmitResult {
                submitted += transaction
                return TransactionSubmitResult.NotAttempted(transaction.txId)
            }
        }

    private val inner =
        mock(Synchronizer::class.java).also {
            `when`(it.broadcaster).thenReturn(innerBroadcaster)
            `when`(it.walletBalances).thenReturn(innerBalances)
            `when`(it.allTransactions).thenReturn(flowOf(emptyList()))
            `when`(it.network).thenReturn(ZcashNetwork.Testnet)
            `when`(it.networkHeight).thenReturn(networkHeight)
        }

    /** Every network and target height the mock asked [moveFee] for, in order. */
    private val feeRequests = mutableListOf<Pair<ZcashNetwork, BlockHeight>>()

    /**
     * Stands in for `Zip317.minimumFee`, which needs the native library. Each height gets its own fee, so a test can
     * tell which height the mock priced the move at.
     */
    private val moveFee: suspend (ZcashNetwork, BlockHeight) -> Zatoshi = { network, height ->
        feeRequests += network to height
        feeAt(height)
    }

    private fun feeAt(height: BlockHeight) = Zatoshi(height.value / 100)

    /** The fee of a move built now: the fee at the block after the chain tip. */
    private val tipFee get() = feeAt(tip + 1)

    private val seed = FirstClassByteArray(ByteArray(64) { it.toByte() })

    /** The calls [inner] received to the method called [name]. */
    private fun innerCalls(name: String) = Mockito.mockingDetails(inner).invocations.filter { it.method.name == name }

    @Test
    fun the_address_is_fixed_and_not_null() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)
            assertEquals(PqMockSynchronizer.MOCK_PQ_ADDRESS, mock.getPqTransparentAddress(account))
        }

    @Test
    fun the_address_of_the_wrapped_synchronizer_wins_and_the_proposal_pays_it() =
        runTest {
            val real = "tu1pqrealaddress"
            `when`(inner.getPqTransparentAddress(account)).thenReturn(real)
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)

            assertEquals(real, mock.getPqTransparentAddress(account))
            val proposal = mock.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))
            val encoded = String(proposal.toByteArray(), Charsets.ISO_8859_1)
            assertTrue(encoded.contains("zcash:$real?"))
            assertFalse(encoded.contains(PqMockSynchronizer.MOCK_PQ_ADDRESS))
        }

    @Test
    fun without_any_address_the_migration_is_not_active() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee, pqAddress = null)

            assertNull(mock.getPqTransparentAddress(account))
            assertFailsWith<TransactionEncoderException.PqMigrationNotActiveException> {
                mock.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))
            }
        }

    @Test
    fun the_post_quantum_recipient_check_is_the_wrapped_synchronizer_answer() =
        runTest {
            val recipient = "tutest1recipient"
            `when`(inner.isPqTransparentAddress(recipient)).thenReturn(true)
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)

            assertTrue(mock.isPqTransparentAddress(recipient))
            assertEquals(listOf(recipient), innerCalls("isPqTransparentAddress").map { it.arguments.first() })
        }

    @Test
    fun the_memo_capability_check_is_the_wrapped_synchronizer_answer() =
        runTest {
            val recipient = "tutest1recipient"
            `when`(inner.canReceiveMemo(recipient)).thenReturn(false)
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)

            assertFalse(mock.canReceiveMemo(recipient))
            assertEquals(listOf(recipient), innerCalls("canReceiveMemo").map { it.arguments.first() })
        }

    @Test
    fun the_default_of_the_synchronizer_interface_lets_every_address_receive_a_memo() =
        runTest {
            val synchronizer = mock(Synchronizer::class.java, Mockito.CALLS_REAL_METHODS)

            assertTrue(synchronizer.canReceiveMemo("tutest1recipient"))
        }

    @Test
    fun the_defaults_of_the_synchronizer_interface_keep_the_post_quantum_features_off() =
        runTest {
            val synchronizer = mock(Synchronizer::class.java, Mockito.CALLS_REAL_METHODS)

            assertFalse(synchronizer.isPqTransparentAddress("tutest1recipient"))
            assertFailsWith<TransactionEncoderException.PqMigrationNotActiveException> {
                synchronizer.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))
            }
            assertFailsWith<TransactionEncoderException.PqMigrationNotActiveException> {
                synchronizer.getQuantumSafeConditions(account)
            }
            assertFailsWith<TransactionEncoderException.PqMigrationNotActiveException> {
                synchronizer.provisionPqReceivers(account, seed)
            }
            assertFailsWith<TransactionEncoderException.PqMigrationNotActiveException> {
                synchronizer.getPqMoveFee(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))
            }
        }

    @Test
    fun the_conditions_take_seed_ness_from_the_wrapped_synchronizer_and_fake_the_upgrade_only_off_mainnet() =
        runTest {
            listOf(
                Triple(ZcashNetwork.Testnet, true, QuantumSafeConditions(true, true)),
                Triple(ZcashNetwork.Testnet, false, QuantumSafeConditions(false, true)),
                Triple(ZcashNetwork.Mainnet, true, QuantumSafeConditions(true, false))
            ).forEach { (network, innerIsSeed, expected) ->
                `when`(inner.network).thenReturn(network)
                `when`(inner.getQuantumSafeConditions(account))
                    .thenReturn(QuantumSafeConditions(innerIsSeed, isUpgradeActive = false))
                val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)

                val conditions = mock.getQuantumSafeConditions(account)

                assertEquals(expected, conditions, "$network, seed account: $innerIsSeed")
                assertEquals(expected.allHold, conditions.allHold)
            }
        }

    @Test
    fun a_wrapped_synchronizer_without_conditions_reports_no_seed_account() =
        runTest {
            val withoutConditions = mock(Synchronizer::class.java, Mockito.CALLS_REAL_METHODS)
            `when`(withoutConditions.walletBalances).thenReturn(innerBalances)
            `when`(withoutConditions.allTransactions).thenReturn(flowOf(emptyList()))
            `when`(withoutConditions.network).thenReturn(ZcashNetwork.Testnet)
            val mock = PqMockSynchronizer(withoutConditions, backgroundScope, moveFee = moveFee)

            assertFalse(mock.getQuantumSafeConditions(account).isSeedAccount)
        }

    @Test
    fun cancellation_of_the_wrapped_read_is_not_swallowed() =
        runTest {
            val cancellation = CancellationException("cancelled")
            `when`(inner.getQuantumSafeConditions(account)).thenThrow(cancellation)
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)

            val thrown = assertFailsWith<CancellationException> { mock.getQuantumSafeConditions(account) }
            assertSame(cancellation, thrown)
        }

    @Test
    fun on_mainnet_the_conditions_are_the_wrapped_synchronizers() =
        runTest {
            `when`(inner.network).thenReturn(ZcashNetwork.Mainnet)
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)
            listOf(
                QuantumSafeConditions(isSeedAccount = true, isUpgradeActive = true),
                QuantumSafeConditions(isSeedAccount = true, isUpgradeActive = false)
            ).forEach { wrapped ->
                `when`(inner.getQuantumSafeConditions(account)).thenReturn(wrapped)

                val conditions = mock.getQuantumSafeConditions(account)

                assertEquals(wrapped, conditions)
                assertEquals(wrapped.allHold, conditions.allHold)
            }
        }

    @Test
    fun on_mainnet_the_address_and_the_move_come_from_the_wrapped_synchronizer() =
        runTest {
            `when`(inner.network).thenReturn(ZcashNetwork.Mainnet)
            val sources = mapOf(TransactionPool.TRANSPARENT to PqDraw.All)
            `when`(inner.getPqTransparentAddress(account)).thenReturn("tu1pqrealaddress")
            `when`(inner.getPqMoveFee(account, sources)).thenReturn(Zatoshi(12_345))
            `when`(inner.proposePqMigration(account, sources))
                .thenThrow(TransactionEncoderException.PqMigrationNotActiveException)
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)

            assertEquals("tu1pqrealaddress", mock.getPqTransparentAddress(account))
            assertEquals(Zatoshi(12_345), mock.getPqMoveFee(account, sources))
            assertFailsWith<TransactionEncoderException.PqMigrationNotActiveException> {
                mock.proposePqMigration(account, sources)
            }
            assertEquals(1, innerCalls("proposePqMigration").size)
            assertTrue(feeRequests.isEmpty())
        }

    @Test
    fun on_mainnet_there_is_no_address_while_the_wrapped_synchronizer_has_none() =
        runTest {
            `when`(inner.network).thenReturn(ZcashNetwork.Mainnet)
            `when`(inner.getPqTransparentAddress(account)).thenReturn(null)
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)

            assertNull(mock.getPqTransparentAddress(account))
        }

    @Test
    fun on_mainnet_provisioning_is_done_by_the_wrapped_synchronizer() =
        runTest {
            `when`(inner.network).thenReturn(ZcashNetwork.Mainnet)
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)

            mock.provisionPqReceivers(account, seed)

            assertEquals(1, innerCalls("provisionPqReceivers").size)
        }

    @Test
    fun on_mainnet_no_demo_transparent_balance_is_shown() =
        runTest {
            `when`(inner.network).thenReturn(ZcashNetwork.Mainnet)
            innerBalances.value = mapOf(uuid to balance.copy(unshielded = Zatoshi(0)))
            val mock =
                PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee, demoTransparent = Zatoshi(10_000_000))
            runCurrent()

            assertEquals(
                Zatoshi(0),
                mock.walletBalances.value!!
                    .getValue(uuid)
                    .unshielded
            )
        }

    @Test
    fun provisioning_succeeds_every_time_without_reaching_the_wrapped_synchronizer() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)

            mock.provisionPqReceivers(account, seed)
            mock.provisionPqReceivers(account, seed)

            assertTrue(innerCalls("provisionPqReceivers").isEmpty())
            assertEquals(PqMockSynchronizer.MOCK_PQ_ADDRESS, mock.getPqTransparentAddress(account))
        }

    @Test
    fun a_proposal_reports_what_it_draws_from_each_pool_and_the_fee() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)

            val proposal =
                mock.proposePqMigration(
                    account,
                    mapOf(
                        TransactionPool.TRANSPARENT to PqDraw.All,
                        TransactionPool.ORCHARD to PqDraw.Amount(Zatoshi(120_000_000)),
                        TransactionPool.IRONWOOD to PqDraw.All
                    )
                )

            assertEquals(Zatoshi(50_000_000), proposal.amountDrawnFrom(TransactionPool.TRANSPARENT))
            assertEquals(Zatoshi(120_000_000), proposal.amountDrawnFrom(TransactionPool.ORCHARD))
            assertEquals(Zatoshi(10_000_000), proposal.amountDrawnFrom(TransactionPool.IRONWOOD))
            assertEquals(tipFee, proposal.totalFeeRequired())
            assertEquals(listOf(ZcashNetwork.Testnet to tip + 1), feeRequests)
        }

    @Test
    fun the_fee_follows_the_chain_tip() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)
            val later = tip + 1_000

            networkHeight.value = later
            val proposal = mock.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))

            assertEquals(feeAt(later + 1), proposal.totalFeeRequired())
            assertEquals(listOf(ZcashNetwork.Testnet to later + 1), feeRequests)
        }

    @Test
    fun without_a_chain_tip_the_fee_is_priced_at_the_sapling_activation_height() =
        runTest {
            networkHeight.value = null
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)

            val proposal = mock.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))

            assertEquals(feeAt(ZcashNetwork.Testnet.saplingActivationHeight), proposal.totalFeeRequired())
            assertEquals(listOf(ZcashNetwork.Testnet to ZcashNetwork.Testnet.saplingActivationHeight), feeRequests)
        }

    @Test
    fun a_proposal_the_mock_did_not_mint_reaches_the_real_broadcaster_with_the_account_and_the_seed() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee, confirmationDelayMillis = 1_000L)
            runCurrent()
            val proposal = mock(Proposal::class.java)

            val created = mock.broadcaster.createProposedTransactions(proposal, account, seed)

            assertTrue(created.isEmpty())
            val (passedProposal, passedAccount, passedSeed) = innerBroadcaster.creations.single()
            assertSame(proposal, passedProposal)
            assertEquals(account, passedAccount)
            assertSame(seed, passedSeed)
        }

    @Test
    fun submitting_moves_the_funds_to_pending_and_then_to_spendable() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee, confirmationDelayMillis = 1_000L)
            runCurrent()
            val proposal = mock.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))
            val received = Zatoshi(50_000_000 - tipFee.value)

            val results = mock.createProposedTransactions(proposal, account, seed)
            assertIs<TransactionSubmitResult.Success>(results.first())
            runCurrent()

            val during = mock.walletBalances.value!!.getValue(uuid)
            assertEquals(Zatoshi(0), during.unshielded)
            assertEquals(PqTransparentBalance(spendable = Zatoshi(0), pending = received), during.pqTransparent)
            assertEquals(
                TransactionState.Pending,
                mock.allTransactions
                    .first()
                    .single()
                    .transactionState
            )
            assertEquals(
                received,
                mock.allTransactions
                    .first()
                    .single()
                    .pqTransparentReceived
            )

            advanceTimeBy(1_001L)
            runCurrent()

            val after = mock.walletBalances.value!!.getValue(uuid)
            assertEquals(PqTransparentBalance(spendable = received, pending = Zatoshi(0)), after.pqTransparent)
            assertEquals(
                TransactionState.Confirmed,
                mock.allTransactions
                    .first()
                    .single()
                    .transactionState
            )
        }

    @Test
    fun a_failed_submit_changes_no_balance_and_records_a_failed_move() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)
            mock.failNextSubmit = true
            val proposal = mock.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))

            val result = mock.createProposedTransactions(proposal, account, seed).first()
            assertIs<TransactionSubmitResult.Failure>(result)
            runCurrent()

            val after = mock.walletBalances.value!!.getValue(uuid)
            assertEquals(Zatoshi(50_000_000), after.unshielded)
            assertEquals(PqTransparentBalance.ZERO, after.pqTransparent)
            val failed = mock.allTransactions.first().single()
            assertEquals(result.txId, failed.txId.value)
            assertEquals(TransactionState.Expired, failed.transactionState)
            assertEquals(Zatoshi(50_000_000 - tipFee.value), failed.pqTransparentReceived)
        }

    @Test
    fun resubmitting_a_failed_transaction_replaces_its_failed_row() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee, confirmationDelayMillis = 1_000L)
            runCurrent()
            val proposal = mock.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))
            val created = mock.broadcaster.createProposedTransactions(proposal, account, seed).single()
            val endpoint = mock(LightWalletEndpoint::class.java)
            mock.failNextSubmit = true

            assertIs<TransactionSubmitResult.Failure>(mock.broadcaster.submit(created, endpoint))
            assertIs<TransactionSubmitResult.Success>(mock.broadcaster.submit(created, endpoint))
            runCurrent()

            val row = mock.allTransactions.first().single()
            assertEquals(created.txId, row.txId.value)
            assertEquals(TransactionState.Pending, row.transactionState)
        }

    @Test
    fun a_new_proposal_drops_the_failed_transaction_it_replaces() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee, confirmationDelayMillis = 1_000L)
            runCurrent()
            val abandoned = mock.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))
            val failed = mock.broadcaster.createProposedTransactions(abandoned, account, seed).single()
            val endpoint = mock(LightWalletEndpoint::class.java)
            mock.failNextSubmit = true
            assertIs<TransactionSubmitResult.Failure>(mock.broadcaster.submit(failed, endpoint))

            val fresh = mock.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))

            assertIs<TransactionSubmitResult.NotAttempted>(mock.broadcaster.submit(failed, endpoint))
            assertEquals(listOf(failed), innerBroadcaster.submitted)
            assertIs<TransactionSubmitResult.Success>(mock.createProposedTransactions(fresh, account, seed).first())
            runCurrent()
            assertEquals(
                listOf(TransactionState.Pending, TransactionState.Expired),
                mock.allTransactions.first().map { it.transactionState }
            )
        }

    @Test
    fun a_move_that_does_not_cover_the_fee_is_rejected_but_still_priced() =
        runTest {
            innerBalances.value = mapOf(uuid to balance.copy(unshielded = tipFee))
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)
            val sources = mapOf(TransactionPool.TRANSPARENT to PqDraw.All)

            assertEquals(tipFee, mock.getPqMoveFee(account, sources))
            assertFailsWith<TransactionEncoderException.PqMigrationAmountBelowFeeException> {
                mock.proposePqMigration(account, sources)
            }
        }

    @Test
    fun the_move_fee_is_the_fee_of_the_proposal_for_the_same_sources() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)
            val sources =
                mapOf(
                    TransactionPool.TRANSPARENT to PqDraw.All,
                    TransactionPool.ORCHARD to PqDraw.Amount(Zatoshi(120_000_000))
                )

            val fee = mock.getPqMoveFee(account, sources)
            val proposal = mock.proposePqMigration(account, sources)

            assertEquals(tipFee, fee)
            assertEquals(proposal.totalFeeRequired(), fee)
        }

    @Test
    fun the_move_fee_checks_the_sources_like_the_proposal() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)

            assertFailsWith<TransactionEncoderException.PqMigrationNothingSelectedException> {
                mock.getPqMoveFee(account, emptyMap())
            }
        }

    @Test
    fun pricing_a_move_keeps_the_failed_transaction() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee, confirmationDelayMillis = 1_000L)
            runCurrent()
            val proposal = mock.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))
            val failed = mock.broadcaster.createProposedTransactions(proposal, account, seed).single()
            val endpoint = mock(LightWalletEndpoint::class.java)
            mock.failNextSubmit = true
            assertIs<TransactionSubmitResult.Failure>(mock.broadcaster.submit(failed, endpoint))

            mock.getPqMoveFee(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))

            assertIs<TransactionSubmitResult.Success>(mock.broadcaster.submit(failed, endpoint))
            assertTrue(innerBroadcaster.submitted.isEmpty())
        }

    @Test
    fun the_move_fee_and_the_proposal_require_a_sync_while_the_balances_are_unknown() =
        runTest {
            innerBalances.value = null
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)
            val sources = mapOf(TransactionPool.TRANSPARENT to PqDraw.All)

            assertFailsWith<TransactionEncoderException.ProposalSyncRequiredException> {
                mock.getPqMoveFee(account, sources)
            }
            assertFailsWith<TransactionEncoderException.ProposalSyncRequiredException> {
                mock.proposePqMigration(account, sources)
            }
        }

    @Test
    fun the_broadcaster_path_creates_and_submits_a_mocked_proposal() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee, confirmationDelayMillis = 1_000L)
            runCurrent()
            val proposal = mock.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))

            val created = mock.broadcaster.createProposedTransactions(proposal, account, seed)
            val result = mock.broadcaster.submit(created.single(), mock(LightWalletEndpoint::class.java))

            assertIs<TransactionSubmitResult.Success>(result)
            assertEquals(created.single().txId, result.txId)
            runCurrent()
            assertEquals(
                Zatoshi(0),
                mock.walletBalances.value!!
                    .getValue(uuid)
                    .unshielded
            )
        }

    @Test
    fun a_failed_submit_can_be_retried_with_the_same_proposal() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)
            val proposal = mock.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))
            mock.failNextSubmit = true

            assertIs<TransactionSubmitResult.Failure>(mock.createProposedTransactions(proposal, account, seed).first())
            assertIs<TransactionSubmitResult.Success>(mock.createProposedTransactions(proposal, account, seed).first())
            runCurrent()

            assertEquals(
                listOf(TransactionState.Pending, TransactionState.Expired),
                mock.allTransactions.first().map { it.transactionState }
            )
        }

    @Test
    fun two_migrations_get_different_transaction_ids() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)
            val first = mock.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))
            val second = mock.proposePqMigration(account, mapOf(TransactionPool.ORCHARD to PqDraw.All))

            val firstId = mock.createProposedTransactions(first, account, seed).first().txId
            val secondId = mock.createProposedTransactions(second, account, seed).first().txId

            assertNotEquals(firstId, secondId)
            assertEquals(2, mock.allTransactions.first().size)
        }

    @Test
    fun transactions_of_an_account_include_the_mocked_migration() =
        runTest {
            `when`(inner.getTransactions(uuid)).thenReturn(flowOf(emptyList()))
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)
            val proposal = mock.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))
            mock.createProposedTransactions(proposal, account, seed).first()

            assertEquals(1, mock.getTransactions(uuid).first().size)
            val other = AccountUuid.new(ByteArray(16) { 9 })
            `when`(inner.getTransactions(other)).thenReturn(flowOf(emptyList()))
            assertEquals(0, mock.getTransactions(other).first().size)
        }

    @Test
    fun a_proposal_uses_the_balances_of_the_wallet_at_the_time_of_the_call() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee)
            innerBalances.value = mapOf(uuid to balance.copy(unshielded = Zatoshi(70_000_000)))

            val proposal = mock.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))

            assertEquals(Zatoshi(70_000_000), proposal.amountDrawnFrom(TransactionPool.TRANSPARENT))
        }

    @Test
    fun a_demo_transparent_balance_replaces_a_smaller_real_one() =
        runTest {
            innerBalances.value = mapOf(uuid to balance.copy(unshielded = Zatoshi(0)))
            val mock =
                PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee, demoTransparent = Zatoshi(10_000_000))
            runCurrent()

            assertEquals(
                Zatoshi(10_000_000),
                mock.walletBalances.value!!
                    .getValue(uuid)
                    .unshielded
            )
            val proposal = mock.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))
            assertEquals(Zatoshi(10_000_000), proposal.amountDrawnFrom(TransactionPool.TRANSPARENT))
        }

    @Test
    fun reset_forgets_the_faked_move_and_the_proposals() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee, confirmationDelayMillis = 1_000L)
            runCurrent()
            val proposal = mock.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))
            mock.createProposedTransactions(proposal, account, seed).first()
            runCurrent()
            mock.failNextSubmit = true

            mock.reset()
            runCurrent()

            val after = mock.walletBalances.value!!.getValue(uuid)
            assertEquals(Zatoshi(50_000_000), after.unshielded)
            assertEquals(PqTransparentBalance.ZERO, after.pqTransparent)
            assertEquals(0, mock.allTransactions.first().size)
            assertEquals(false, mock.failNextSubmit)
            val again = mock.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))
            assertIs<TransactionSubmitResult.Success>(mock.createProposedTransactions(again, account, seed).first())
        }

    @Test
    fun a_confirmation_scheduled_before_reset_is_dropped() =
        runTest {
            val mock = PqMockSynchronizer(inner, backgroundScope, moveFee = moveFee, confirmationDelayMillis = 1_000L)
            runCurrent()
            val proposal = mock.proposePqMigration(account, mapOf(TransactionPool.TRANSPARENT to PqDraw.All))
            mock.createProposedTransactions(proposal, account, seed).first()
            runCurrent()

            mock.reset()
            advanceTimeBy(1_500L)
            runCurrent()

            assertEquals(
                PqTransparentBalance.ZERO,
                mock.walletBalances.value!!
                    .getValue(uuid)
                    .pqTransparent
            )
        }
}
