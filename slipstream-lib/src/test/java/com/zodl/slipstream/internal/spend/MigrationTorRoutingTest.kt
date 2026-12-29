package com.zodl.slipstream.internal.spend

import cash.z.ecc.android.sdk.exception.TorUnavailableException
import cash.z.ecc.android.sdk.internal.ext.toHexReversed
import cash.z.ecc.android.sdk.internal.model.ProposalUnsafe
import cash.z.ecc.android.sdk.internal.transaction.MigrationTransactionMarks
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.TransactionSubmitResult
import cash.z.ecc.android.sdk.model.ZcashNetwork
import cash.z.ecc.android.sdk.util.WalletClientFactory
import co.electriccoin.lightwallet.client.CombinedWalletClient
import co.electriccoin.lightwallet.client.ServiceMode
import co.electriccoin.lightwallet.client.model.BlockHeightUnsafe
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import co.electriccoin.lightwallet.client.model.Response
import co.electriccoin.lightwallet.client.model.SendResponseUnsafe
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/** A migration that requires Tor is sent over Tor only, with the wallet's global Tor setting off. */
class MigrationTorRoutingTest {
    private val txId = FirstClassByteArray(byteArrayOf(1, 2, 3))
    private val raw = FirstClassByteArray(byteArrayOf(9, 9, 9))
    private val endpoint = LightWalletEndpoint("a.z.cash", 443, true)
    private val torMode = ServiceMode.Group("submit-${txId.byteArray.toHexReversed()}")
    private val success = TransactionSubmitResult.Success(txId)

    @Test
    fun aRequiredSubmissionChecksAndSendsOverTorOnly() =
        runBlocking<Unit> {
            val client = mock(CombinedWalletClient::class.java)
            `when`(client.getLatestBlockHeight(torMode))
                .thenReturn(Response.Success(BlockHeightUnsafe(MAINNET_TIP)))
            `when`(client.submitTransaction(raw.byteArray, torMode))
                .thenReturn(Response.Success(SendResponseUnsafe(0, "")))

            val result = routing(torMarks(), factoryOf(client)).submit(endpoint, raw, txId, null, ::directForbidden)

            assertEquals(success, result)
            assertEquals(
                listOf("getLatestBlockHeight", "submitTransaction", "closeGroup", "dispose"),
                mockingDetails(client).invocations.map { it.method.name.substringBefore('-') }
            )
        }

    @Test
    fun aFailedTorHeightCheckSendsNothingAndNeverGoesDirect() =
        runBlocking<Unit> {
            val client = mock(CombinedWalletClient::class.java)
            `when`(client.getLatestBlockHeight(torMode))
                .thenReturn(Response.Failure.OverTor(cause = IllegalStateException("no Tor")))

            val result = routing(torMarks(), factoryOf(client)).submit(endpoint, raw, txId, null, ::directForbidden)

            assertIs<TransactionSubmitResult.Failure>(result)
            assertTrue(mockingDetails(client).invocations.none { it.method.name.startsWith("submitTransaction") })
        }

    @Test
    fun withoutATorCapableFactoryARequiredSubmissionFails() =
        runBlocking<Unit> {
            val routing = routing(torMarks(), null)

            assertFailsWith<TorUnavailableException> {
                routing.submit(endpoint, raw, txId, null, ::directForbidden)
            }
        }

    @Test
    fun theRequirementSurvivesANewRoutingOverTheSameMarks() =
        runBlocking<Unit> {
            val marks = torMarks()
            assertFailsWith<TorUnavailableException> {
                routing(marks, null).submit(endpoint, raw, txId, null, ::directForbidden)
            }

            val client = mock(CombinedWalletClient::class.java)
            `when`(client.getLatestBlockHeight(torMode))
                .thenReturn(Response.Success(BlockHeightUnsafe(MAINNET_TIP)))
            `when`(client.submitTransaction(raw.byteArray, torMode))
                .thenReturn(Response.Success(SendResponseUnsafe(0, "")))

            val result = routing(marks, factoryOf(client)).submit(endpoint, raw, txId, null, ::directForbidden)
            assertEquals(success, result)
        }

    @Test
    fun anOrdinaryTransactionKeepsItsRouteAndMakesNoTorClient() =
        runBlocking<Unit> {
            val factory = mock(WalletClientFactory::class.java)

            val routing = routing(MigrationTransactionMarks(null, ""), factory)
            val result = routing.submit(endpoint, raw, txId, null) { success }

            assertEquals(success, result)
            verifyNoInteractions(factory)
        }

    @Test
    fun onlyARetryOfAnUnplannedTransactionRequiresTorAfterAnUnresolvedCreation() =
        runBlocking<Unit> {
            val marks = MigrationTransactionMarks(null, "")
            val proposal = proposal()
            marks.markProposal(proposal, requireTor = true)
            assertFailsWith<IllegalStateException> {
                marks.guardingCreation(proposal) { error("crash after the database write") }
            }
            val routing = routing(marks, null)

            assertEquals(success, routing.submitNew(endpoint, raw, txId, null) { success })
            routing.plannedBy { true }
            assertEquals(success, routing.submit(endpoint, raw, txId, null) { success })
            routing.plannedBy { false }
            assertFailsWith<TorUnavailableException> {
                routing.submit(endpoint, raw, txId, null, ::directForbidden)
            }
            assertTrue(marks.requiresTor(txId))
        }

    private fun proposal(): Proposal {
        val unsafe = mock(ProposalUnsafe::class.java)
        `when`(unsafe.totalFeeRequired()).thenReturn(1_000L)
        `when`(unsafe.toByteArray()).thenReturn(byteArrayOf(4, 2))
        return Proposal.fromUnsafe(unsafe)
    }

    private suspend fun torMarks(): MigrationTransactionMarks {
        val proposal = proposal()
        return MigrationTransactionMarks(null, "").apply {
            markProposal(proposal, requireTor = true)
            markTransactionsOf(proposal, listOf(txId))
        }
    }

    private suspend fun factoryOf(client: CombinedWalletClient): WalletClientFactory =
        mock(WalletClientFactory::class.java).also { `when`(it.create(endpoint)).thenReturn(client) }

    private fun routing(
        marks: MigrationTransactionMarks,
        factory: WalletClientFactory?
    ) = MigrationTorRouting(
        marks = marks,
        torWalletClientFactory = factory,
        network = ZcashNetwork.Mainnet,
        walletTip = { null },
        submittability = { _, _ -> null }
    )

    private fun directForbidden(): Nothing = fail("a submission that requires Tor must not take the ordinary route")

    private companion object {
        const val MAINNET_TIP = 3_000_000L
    }
}
