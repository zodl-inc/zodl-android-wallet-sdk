package com.zodl.slipstream.internal.spend

import cash.z.ecc.android.sdk.Synchronizer
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Drives the ticker as the engine does, one tick every 2 s, on a fake clock. Without jitter a retry is
 * sent by the first scan (every 10 s, the first one at 0 s) that is not before its due time, so the
 * expected times below are the due times rounded up to 10 s.
 */
class ResubmissionTickerTest {
    @Test
    fun a_submitted_transaction_is_retried_with_the_back_off() {
        val fixture = Fixture()
        fixture.add(1, SUBMITTED)

        fixture.runUntil(1_500)

        assertEquals(listOf(20L, 50L, 110L, 230L, 530L, 830L, 1_130L, 1_430L), fixture.sentAt(1))
    }

    @Test
    fun a_new_block_every_25_or_75_seconds_does_not_delay_the_schedule() {
        listOf(25L, 75L).forEach { blockInterval ->
            val fixture = Fixture()
            fixture.add(1, SUBMITTED)

            fixture.runUntil(900) { second ->
                if (second % blockInterval < SYNCING_AFTER_BLOCK_S) SYNCING else SYNCED
            }

            assertEquals(listOf(20L, 50L, 110L, 230L, 530L, 830L), fixture.sentAt(1), "blocks every $blockInterval s")
        }
    }

    @Test
    fun a_transaction_is_retried_while_the_wallet_never_finishes_syncing() {
        val fixture = Fixture()
        fixture.add(1, SUBMITTED)

        fixture.runUntil(120) { SYNCING }

        assertEquals(listOf(20L, 50L, 110L), fixture.sentAt(1))
    }

    @Test
    fun the_jitter_only_lengthens_a_delay_and_by_less_than_a_fifth() {
        val shortest = firstRetryDueAt(random = 0.0)
        val longest = firstRetryDueAt(random = 0.999)

        assertEquals(15_000L, shortest)
        assertTrue(longest in 17_900L until 18_000L, "was $longest")
    }

    /** The first moment at which a scan sends a transaction first seen at 0 ms, to the millisecond. */
    private fun firstRetryDueAt(random: Double): Long =
        (10_000L..20_000L).first { candidateTime ->
            val fixture = Fixture(random = random)
            fixture.add(1, SUBMITTED)
            fixture.tickAt(0)
            fixture.tickAt(candidateTime)
            fixture.sent.isNotEmpty()
        }

    @Test
    fun the_next_delay_is_measured_from_the_end_of_an_attempt() {
        val fixture = Fixture()
        fixture.add(1, SUBMITTED)
        fixture.onResubmit = { fixture.clock += 25_000 }

        fixture.tickAt(0)
        fixture.tickAt(20_000)
        assertEquals(45_000, fixture.clock)
        fixture.tickAt(74_999)
        assertEquals(1, fixture.sent.size)
        fixture.tickAt(85_000)

        assertEquals(2, fixture.sent.size)
    }

    @Test
    fun an_accepted_transaction_is_sent_only_every_300_seconds() {
        val fixture = Fixture()
        fixture.add(1, ACCEPTED)

        fixture.runUntil(1_000)

        assertEquals(listOf(300L, 600L, 900L), fixture.sentAt(1))
    }

    @Test
    fun an_acceptance_during_a_retry_ends_the_fast_schedule() {
        val fixture = Fixture()
        fixture.add(1, SUBMITTED)
        fixture.onResubmit = { if (fixture.sent.size == 2) fixture.states[1] = ACCEPTED }

        fixture.runUntil(700)

        assertEquals(listOf(20L, 50L, 350L, 650L), fixture.sentAt(1))
    }

    @Test
    fun a_never_submitted_transaction_waits_60_seconds_and_then_backs_off() {
        val fixture = Fixture()
        fixture.add(1, UNSUBMITTED)
        fixture.onResubmit = { fixture.states[1] = SUBMITTED }

        fixture.runUntil(600)

        assertEquals(listOf(60L, 90L, 150L, 270L, 570L), fixture.sentAt(1))
    }

    @Test
    fun a_transaction_in_flight_is_skipped_and_retried_15_seconds_after_its_submit_ended() {
        val fixture = Fixture()
        fixture.add(1, SUBMITTED.copy(isInFlight = true))

        fixture.runUntil(90)
        assertEquals(emptyList(), fixture.sentAt(1))
        fixture.states[1] = SUBMITTED.copy(lastEndedAt = 85_000)
        fixture.runUntil(150)

        assertEquals(listOf(100L, 130L), fixture.sentAt(1))
    }

    @Test
    fun a_host_submit_that_ended_between_two_scans_moves_the_retry() {
        val fixture = Fixture()
        fixture.add(1, SUBMITTED)

        fixture.runUntil(18)
        fixture.states[1] = SUBMITTED.copy(lastEndedAt = 18_000)
        fixture.runUntil(60)

        assertEquals(listOf(40L), fixture.sentAt(1))
    }

    @Test
    fun a_submit_that_starts_during_the_same_scan_is_not_doubled() {
        val fixture = Fixture()
        fixture.add(1, SUBMITTED)
        fixture.add(2, SUBMITTED)
        fixture.onResubmit = { fixture.states[2] = SUBMITTED.copy(isInFlight = true) }

        fixture.runUntil(20)

        assertEquals(listOf(20L), fixture.sentAt(1))
        assertEquals(emptyList(), fixture.sentAt(2))
    }

    @Test
    fun a_disconnected_wallet_neither_sends_nor_loses_the_schedule() {
        val fixture = Fixture()
        fixture.add(1, SUBMITTED)

        fixture.runUntil(100) { second -> if (second in 12..80) DISCONNECTED else SYNCED }

        assertEquals(listOf(82L), fixture.sentAt(1).take(1))
        assertEquals(listOf(0L, 10L, 82L, 92L), fixture.scans)
    }

    @Test
    fun nothing_is_read_without_a_chain_tip() {
        val fixture = Fixture()

        fixture.tickAt(0, chainTip = 0)

        assertEquals(emptyList(), fixture.scans)
    }

    @Test
    fun the_candidates_are_read_at_most_every_10_seconds() {
        val fixture = Fixture()

        fixture.runUntil(38)

        assertEquals(listOf(0L, 10L, 20L, 30L), fixture.scans)
    }

    @Test
    fun a_retry_asked_for_soon_is_sent_by_the_next_scan_but_not_for_an_accepted_transaction() {
        val fixture = Fixture()
        fixture.add(1, SUBMITTED)
        fixture.add(2, ACCEPTED)
        fixture.runUntil(140)
        assertEquals(listOf(20L, 50L, 110L), fixture.sentAt(1))

        fixture.ticker.retrySoon()
        fixture.runUntil(200)

        assertEquals(listOf(20L, 50L, 110L, 150L), fixture.sentAt(1))
        assertEquals(emptyList(), fixture.sentAt(2))
    }

    @Test
    fun a_retry_asked_for_soon_waits_15_seconds_after_the_last_attempt() {
        val fixture = Fixture()
        fixture.add(1, SUBMITTED)
        fixture.runUntil(110)

        fixture.ticker.retrySoon()
        fixture.tickAt(124_999)
        assertEquals(3, fixture.sent.size)
        fixture.tickAt(135_000)

        assertEquals(4, fixture.sent.size)
    }

    @Test
    fun a_retry_asked_for_soon_before_the_first_scan_does_not_shorten_the_wait_of_a_never_submitted_transaction() {
        val fixture = Fixture()
        fixture.add(1, UNSUBMITTED)

        fixture.ticker.retrySoon()
        fixture.runUntil(80)

        assertEquals(listOf(60L), fixture.sentAt(1))
    }

    @Test
    fun a_retry_asked_for_soon_during_the_wait_of_a_never_submitted_transaction_does_not_shorten_it() {
        val fixture = Fixture()
        fixture.add(1, UNSUBMITTED)
        fixture.runUntil(20)

        fixture.ticker.retrySoon()
        fixture.runUntil(80)

        assertEquals(listOf(60L), fixture.sentAt(1))
    }

    @Test
    fun a_retry_asked_for_soon_after_a_restart_is_sent_at_once_for_a_submitted_transaction() {
        val fixture = Fixture()
        fixture.add(1, SUBMITTED)

        fixture.ticker.retrySoon()
        fixture.runUntil(10)

        assertEquals(listOf(0L), fixture.sentAt(1))
    }

    /** A retry that is cancelled before an endpoint answered, as when the app goes to the background. */
    @Test
    fun a_retry_asked_for_soon_is_brought_forward_for_an_unsubmitted_transaction_with_an_attempt() {
        val fixture = Fixture()
        fixture.add(1, UNSUBMITTED)
        fixture.runUntil(58)
        fixture.onResubmit = { throw CancellationException("cancelled") }
        assertFailsWith<CancellationException> { fixture.tickAt(60_000) }
        fixture.onResubmit = {}

        fixture.ticker.retrySoon()
        fixture.runUntil(80)

        assertEquals(listOf(60L, 80L), fixture.sentAt(1))
    }

    @Test
    fun a_retry_asked_for_while_disconnected_is_kept() {
        val fixture = Fixture()
        fixture.add(1, SUBMITTED)
        fixture.runUntil(118)

        fixture.ticker.retrySoon()
        fixture.runUntil(150) { DISCONNECTED }
        assertEquals(3, fixture.sent.size)
        fixture.runUntil(152)

        assertEquals(152L, fixture.sentAt(1).last())
    }

    @Test
    fun a_rejected_candidate_is_never_sent_and_every_candidate_is_retained() {
        val fixture = Fixture()
        fixture.add(1, SUBMITTED)
        fixture.add(2, SUBMITTED)
        fixture.rejected += 1

        fixture.runUntil(300)

        assertEquals(emptyList(), fixture.sentAt(1))
        assertTrue(fixture.sentAt(2).isNotEmpty())
        assertEquals(listOf(listOf(1, 2)), fixture.retained)
    }

    @Test
    fun a_candidate_past_its_submit_limit_is_never_sent_accepted_or_not_and_is_still_retained() {
        val fixture = Fixture()
        fixture.add(1, SUBMITTED)
        fixture.add(2, ACCEPTED)
        fixture.pastSubmitLimit += listOf(1, 2)

        fixture.runUntil(650)

        assertEquals(0, fixture.sent.size)
        assertEquals(0, fixture.notifications)
        assertEquals(listOf(listOf(1, 2), listOf(1, 2)), fixture.retained)
    }

    @Test
    fun a_candidate_that_reaches_its_submit_limit_stops_and_the_others_go_on() {
        val fixture = Fixture()
        fixture.add(1, SUBMITTED)
        fixture.add(2, SUBMITTED)

        fixture.runUntil(60)
        fixture.pastSubmitLimit += 1
        fixture.runUntil(300)

        assertEquals(listOf(20L, 50L), fixture.sentAt(1))
        assertEquals(listOf(20L, 50L, 110L, 230L), fixture.sentAt(2))
    }

    @Test
    fun housekeeping_runs_every_300_seconds_around_the_read_of_the_same_scan() {
        val fixture = Fixture()

        fixture.runUntil(610)

        assertEquals(listOf("begin 300", "scan 300", "retain 300"), fixture.events.filter { it.endsWith(" 300") })
        assertEquals(listOf("begin 600", "scan 600", "retain 600"), fixture.events.filter { it.endsWith(" 600") })
        assertEquals(4, fixture.events.count { !it.startsWith("scan") })
    }

    @Test
    fun the_schedule_of_a_transaction_that_is_no_longer_a_candidate_is_forgotten() {
        val fixture = Fixture()
        fixture.add(1, SUBMITTED)
        fixture.runUntil(110)
        fixture.states.remove(1)
        fixture.runUntil(300)
        assertEquals(listOf(20L, 50L, 110L), fixture.sentAt(1))

        fixture.add(1, SUBMITTED)
        fixture.runUntil(360)

        assertEquals(listOf(330L, 360L), fixture.sentAt(1).drop(3))
    }

    @Test
    fun an_attempt_that_is_cancelled_or_throws_waits_for_its_next_delay() {
        listOf(CancellationException("cancelled"), IllegalStateException("failed")).forEach { failure ->
            val fixture = Fixture()
            fixture.add(1, SUBMITTED)
            fixture.onResubmit = { throw failure }

            fixture.tickAt(0)
            assertFailsWith(failure::class) { fixture.tickAt(20_000) }
            fixture.runUntil(48)
            assertEquals(1, fixture.sent.size)
            assertFailsWith(failure::class) { fixture.tickAt(50_000) }
            fixture.runUntil(108)

            assertEquals(listOf(20L, 50L), fixture.sentAt(1))
            assertEquals(0, fixture.notifications)
        }
    }

    @Test
    fun the_change_is_notified_once_per_scan_and_only_when_something_was_sent() {
        val fixture = Fixture()
        fixture.add(1, SUBMITTED)
        fixture.add(2, SUBMITTED)

        fixture.runUntil(18)
        assertEquals(0, fixture.notifications)
        fixture.runUntil(40)

        assertEquals(2, fixture.sent.size)
        assertEquals(1, fixture.notifications)
    }

    /** The candidates are the transactions in [states], by the one byte of their id. */
    private class Fixture(
        random: Double = 0.0
    ) {
        var clock = 0L
        val states = linkedMapOf<Int, SubmissionState>()
        val rejected = mutableSetOf<Int>()
        val pastSubmitLimit = mutableSetOf<Int>()
        val sent = mutableListOf<Pair<Int, Long>>()
        val retained = mutableListOf<List<Int>>()
        val events = mutableListOf<String>()
        var notifications = 0
        var onResubmit: () -> Unit = {}
        private var nextTickAt = 0L

        /** The seconds at which the candidates were read. */
        val scans get() = events.filter { it.startsWith("scan ") }.map { it.substringAfter(" ").toLong() }

        val ticker =
            ResubmissionTicker(
                findCandidates = {
                    record("scan")
                    states.keys.map { id -> ResubmissionCandidate(byteArrayOf(id.toByte()), byteArrayOf(9)) }
                },
                resubmit = {
                    sent += it.id() to clock
                    onResubmit()
                },
                notifyTxChange = { notifications++ },
                submissionState = { states.getValue(it.id()) },
                now = { clock },
                random = { random },
                isRejected = { it.id() in rejected },
                retainRejections = { candidates ->
                    record("retain")
                    retained += candidates.map { it.id() }
                },
                beforeScan = { record("begin") },
                isPastSubmitLimit = { it.id() in pastSubmitLimit }
            )

        fun add(
            id: Int,
            state: SubmissionState
        ) {
            states[id] = state
        }

        fun tickAt(
            millis: Long,
            status: Synchronizer.Status = SYNCED,
            chainTip: Long = 100
        ) {
            clock = millis
            nextTickAt = millis + TICK_MS
            runBlocking { ticker.onTick(status, chainTip) }
        }

        /** Ticks every 2 s from the last tick up to and including [seconds]. */
        fun runUntil(
            seconds: Long,
            status: (second: Long) -> Synchronizer.Status = { SYNCED }
        ) {
            while (nextTickAt <= seconds * MILLIS) tickAt(nextTickAt, status(nextTickAt / MILLIS))
        }

        /** The seconds at which transaction [id] was sent. */
        fun sentAt(id: Int): List<Long> = sent.filter { it.first == id }.map { it.second / MILLIS }

        private fun record(event: String) {
            events += "$event ${clock / MILLIS}"
        }

        private fun ResubmissionCandidate.id() = txId.single().toInt()
    }

    private companion object {
        const val TICK_MS = 2_000L
        const val MILLIS = 1_000L

        /** How long the status stays SYNCING after a new block. */
        const val SYNCING_AFTER_BLOCK_S = 6L

        val SYNCED = Synchronizer.Status.SYNCED
        val SYNCING = Synchronizer.Status.SYNCING
        val DISCONNECTED = Synchronizer.Status.DISCONNECTED

        val UNSUBMITTED =
            SubmissionState(isSubmitted = false, isAccepted = false, isInFlight = false, lastEndedAt = null)
        val SUBMITTED = UNSUBMITTED.copy(isSubmitted = true)
        val ACCEPTED = SUBMITTED.copy(isAccepted = true)
    }
}
