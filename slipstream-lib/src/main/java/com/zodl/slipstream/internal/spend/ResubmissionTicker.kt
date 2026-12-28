@file:Suppress("LongParameterList", "ReturnCount")

package com.zodl.slipstream.internal.spend

import cash.z.ecc.android.sdk.Synchronizer
import cash.z.ecc.android.sdk.internal.Twig
import cash.z.ecc.android.sdk.internal.transaction.SubmitDeadline
import cash.z.ecc.android.sdk.internal.transaction.isSubmitDeadlineRefusal
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.TransactionSubmitResult
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random

/** One row the resubmission scan considers. */
internal data class ResubmissionCandidate(
    val txId: ByteArray,
    val raw: ByteArray
)

/**
 * Pure twin of the resubmission scan's `WHERE` clause (`host_read.rs`'s
 * `listResubmissionCandidates` SQL, ported verbatim from the upstream
 * `SELECTION_TRX_RESUBMISSION` selection) - unmined, unexpired (relative to [chainTip]), and a
 * send (negative account balance delta). Kept as its own function so the eligibility rule is
 * unit-testable without a SQLite connection (`SDK_ADAPTER_PLAN.md` T8: "the eligibility
 * predicate is pure -> JUnit-5 it"), independently of the actual query, which applies the
 * identical condition in SQL. The SQL also leaves out every ZIP 318 migration transaction (the
 * migration broadcaster alone delivers those, over the migration's own Tor choice); that part
 * needs the wallet schema, so it is not mirrored here.
 */
internal fun isEligibleForResubmission(
    minedHeight: Long?,
    expiryHeight: Long,
    chainTip: Long,
    accountBalanceDelta: Long
): Boolean = minedHeight == null && expiryHeight > chainTip && accountBalanceDelta < 0

/**
 * `KOTLIN_ROSETTA.md` section 3.7: upstream resubmits unmined-within-expiry sends from inside the
 * processor's sync loop, which this adapter never constructs. This re-homes it on the engine's poll
 * tick (DECISIONS.md D6).
 *
 * Every transaction has its own schedule on the clock [now], so a new block, which turns the status
 * to `SYNCING` for a moment, does not delay it:
 * - submitted but not accepted: [FIRST_RETRY_MS] after it is first seen or after the host's submit
 *   ended, then after each delay of [BACK_OFF_MS], the last one repeating;
 * - never submitted: the same, but first after [UNSUBMITTED_FIRST_RETRY_MS], because the host
 *   normally submits a transaction itself right after creating it;
 * - accepted by an endpoint: every [ACCEPTED_RETRY_MS].
 *
 * A transaction past its submit limit ([isPastSubmitLimit]) is not sent, accepted or not.
 *
 * Retries are sent during a scan, a read of the candidates at most every [SCAN_INTERVAL_MS], so one
 * can be sent that much later than its schedule says. [onTick] must not run concurrently with itself;
 * [retrySoon] may be called from any thread.
 */
internal class ResubmissionTicker(
    private val findCandidates: suspend (chainTip: Long) -> List<ResubmissionCandidate>,
    private val resubmit: suspend (ResubmissionCandidate) -> Unit,
    private val notifyTxChange: suspend () -> Unit,
    /** What is known about a candidate's submissions. Production: [SubmitPlanStore.submissionState]. */
    private val submissionState: (ResubmissionCandidate) -> SubmissionState,
    /**
     * Milliseconds of a monotonic clock that counts sleep, the same one as [SubmissionState.lastEndedAt].
     * Production: `SystemClock.elapsedRealtime`.
     */
    private val now: () -> Long,
    /** A random number from 0 (inclusive) to 1 (exclusive), for the jitter of a delay. */
    private val random: () -> Double = { Random.nextDouble() },
    /**
     * Whether a candidate is rejected (every endpoint answered explicitly, none accepted it and every
     * refusal was for good), so it is not resubmitted. Production: [SubmitPlanStore.rejectionFor].
     */
    private val isRejected: (ResubmissionCandidate) -> Boolean = { false },
    /**
     * Called with every candidate, about every [HOUSEKEEPING_INTERVAL_MS], so that the rejections of
     * transactions that are no longer candidates (mined or expired) are forgotten, with their shared
     * migration marks. Production: [SubmitPlanStore.retainTransactions].
     */
    private val retainRejections: suspend (List<ResubmissionCandidate>) -> Unit = {},
    /**
     * Called right before the candidates that [retainRejections] gets are read, so that it forgets only
     * what was known before the scan: a transaction created while it runs is not a candidate yet, and
     * keeps its marks. Production: [SubmitPlanStore.beginRetentionScan].
     */
    private val beforeScan: () -> Unit = {},
    /**
     * Whether a candidate must not be sent any more because of its submit deadline. It still counts as a candidate
     * for [retainRejections]. Production: [SubmitPlanStore.isPastSubmitLimit].
     */
    private val isPastSubmitLimit: suspend (ResubmissionCandidate) -> Boolean = { false }
) {
    private val schedules = mutableMapOf<FirstClassByteArray, Schedule>()
    private val retrySoonRequested = AtomicBoolean(false)
    private var lastScanAt: Long? = null
    private var lastHousekeepingAt = now()

    /**
     * Makes every transaction no endpoint accepted yet due at the next scan, but not sooner than
     * [FIRST_RETRY_MS] after its last attempt. One that was never submitted and has had no attempt keeps
     * its first delay, because the host may be about to submit it.
     */
    fun retrySoon() {
        retrySoonRequested.set(true)
    }

    suspend fun onTick(
        status: Synchronizer.Status,
        chainTip: Long
    ) {
        if (status != Synchronizer.Status.SYNCING && status != Synchronizer.Status.SYNCED) return
        if (chainTip <= 0) return
        val scanAt = now()
        if (lastScanAt?.let { scanAt - it < SCAN_INTERVAL_MS } == true) return
        lastScanAt = scanAt

        val candidates = scan(chainTip, scanAt)
        schedules.keys.retainAll(candidates.mapTo(mutableSetOf()) { it.key() })
        val pending = candidates.filterNot(isRejected)
        pending.forEach(::updateSchedule)
        if (retrySoonRequested.getAndSet(false)) bringForward()

        val resent = pending.count { resubmitIfDue(it) }
        if (resent > 0) notifyTxChange()
    }

    private suspend fun scan(
        chainTip: Long,
        scanAt: Long
    ): List<ResubmissionCandidate> {
        if (scanAt - lastHousekeepingAt < HOUSEKEEPING_INTERVAL_MS) return findCandidates(chainTip)
        lastHousekeepingAt = scanAt
        beforeScan()
        return findCandidates(chainTip).also { retainRejections(it) }
    }

    /**
     * Starts the schedule of a new candidate, and starts it again when the host's submit of it ended or
     * an endpoint accepted it since the last scan.
     */
    private fun updateSchedule(candidate: ResubmissionCandidate) {
        val state = submissionState(candidate)
        val phase = state.phase()
        val known = schedules[candidate.key()]
        val hostSubmitEnded = state.lastEndedAt != known?.lastHostSubmitEndedAt
        val restarts =
            known == null ||
                hostSubmitEnded ||
                (phase != known.phase && (phase == Phase.ACCEPTED || known.attempts == 0))
        if (restarts) {
            val from = state.lastEndedAt.takeIf { hostSubmitEnded } ?: now()
            schedules[candidate.key()] =
                Schedule(
                    phase = phase,
                    nextAt = from + jittered(phase.firstDelayMs),
                    lastAttemptAt = state.lastEndedAt,
                    lastHostSubmitEndedAt = state.lastEndedAt
                )
        } else {
            known.phase = phase
        }
    }

    private fun bringForward() {
        schedules.values
            .filter { it.phase != Phase.ACCEPTED && (it.phase != Phase.UNSUBMITTED || it.lastAttemptAt != null) }
            .forEach { schedule ->
                val earliest = schedule.lastAttemptAt?.let { it + FIRST_RETRY_MS } ?: now()
                schedule.nextAt = minOf(schedule.nextAt, earliest)
            }
    }

    /**
     * The attempt is recorded before it starts, so that one that throws or is cancelled still waits for
     * its next delay. The submission state is read again here because an earlier resubmission of the same
     * scan can take long enough for the host to start its own submit.
     */
    private suspend fun resubmitIfDue(candidate: ResubmissionCandidate): Boolean {
        val schedule = schedules.getValue(candidate.key())
        if (schedule.nextAt > now() || submissionState(candidate).isInFlight || isRejected(candidate)) return false
        if (isPastSubmitLimit(candidate)) return false
        schedule.attempts++
        schedule.recordAttempt()
        resubmit(candidate)
        schedule.phase = submissionState(candidate).phase()
        schedule.recordAttempt()
        return true
    }

    private fun Schedule.recordAttempt() {
        val attemptAt = now()
        val delay =
            if (phase == Phase.ACCEPTED) ACCEPTED_RETRY_MS else BACK_OFF_MS[minOf(attempts, BACK_OFF_MS.size) - 1]
        lastAttemptAt = attemptAt
        nextAt = attemptAt + jittered(delay)
    }

    /** [delayMs] lengthened by up to [MAX_JITTER]; never shortened, so that the delays stay minimums. */
    private fun jittered(delayMs: Long): Long = delayMs + (delayMs * MAX_JITTER * random()).toLong()

    private fun ResubmissionCandidate.key() = FirstClassByteArray(txId)

    private fun SubmissionState.phase(): Phase =
        when {
            isAccepted -> Phase.ACCEPTED
            isSubmitted -> Phase.SUBMITTED
            else -> Phase.UNSUBMITTED
        }

    private enum class Phase(
        val firstDelayMs: Long
    ) {
        UNSUBMITTED(UNSUBMITTED_FIRST_RETRY_MS),
        SUBMITTED(FIRST_RETRY_MS),
        ACCEPTED(ACCEPTED_RETRY_MS)
    }

    private class Schedule(
        var phase: Phase,
        var nextAt: Long,
        /** When the last attempt, the host's or a retry, ended; when it started, for one that did not end. */
        var lastAttemptAt: Long?,
        val lastHostSubmitEndedAt: Long?
    ) {
        var attempts = 0
    }

    companion object {
        const val SCAN_INTERVAL_MS = 10_000L
        const val HOUSEKEEPING_INTERVAL_MS = 300_000L
        const val FIRST_RETRY_MS = 15_000L
        const val UNSUBMITTED_FIRST_RETRY_MS = 60_000L
        const val ACCEPTED_RETRY_MS = 300_000L

        /** The delay after each retry of a transaction no endpoint accepted; the last one repeats. */
        val BACK_OFF_MS = listOf(30_000L, 60_000L, 120_000L, 300_000L)

        /** The longest jitter, as a part of the delay. */
        const val MAX_JITTER = 0.2
    }
}

/**
 * Resubmits [txId] to every endpoint of its submit plan in turn (just [defaultEndpoint] when it has
 * none), until one accepts it, recording each endpoint's answer in [planStore] as `sdk-lib`'s
 * `SubmitPlanExecutor` does: a transaction submitted to several endpoints can only become rejected
 * once every one of them answered explicitly, so each must be asked again. A submission that throws
 * is recorded as unanswered and the next endpoint is tried; a cancellation is rethrown. [submit] gets the
 * transaction's submit deadline, and once that is near no endpoint is tried any more.
 */
@Suppress("TooGenericExceptionCaught")
internal suspend fun resubmitToPlanEndpoints(
    planStore: SubmitPlanStore,
    txId: FirstClassByteArray,
    defaultEndpoint: LightWalletEndpoint,
    submit: suspend (LightWalletEndpoint, SubmitDeadline?) -> TransactionSubmitResult
) {
    val submitDeadline = planStore.submitDeadlines.deadlineOfCandidate(txId, planStore.isRecorded(txId))
    for (endpoint in planStore.endpointsFor(txId).ifEmpty { listOf(defaultEndpoint) }) {
        planStore.recordSubmitStarted(txId, endpoint)
        val result =
            try {
                submit(endpoint, submitDeadline)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Twig.warn(e) { "Resubmission to one endpoint failed; it stays unanswered" }
                TransactionSubmitResult.NotAttempted(txId)
            }
        planStore.recordAnswer(txId, endpoint, result)
        if (result is TransactionSubmitResult.Success || result.isSubmitDeadlineRefusal()) break
    }
}
