package cash.z.ecc.android.sdk.internal.transaction

import cash.z.ecc.android.sdk.exception.TransactionEncoderException
import cash.z.ecc.android.sdk.internal.Twig
import cash.z.ecc.android.sdk.internal.ext.fromHexReversed
import cash.z.ecc.android.sdk.internal.ext.toHexReversed
import cash.z.ecc.android.sdk.internal.storage.preference.api.PreferenceProvider
import cash.z.ecc.android.sdk.internal.storage.preference.keys.EncryptedPreferenceKeys
import cash.z.ecc.android.sdk.internal.storage.preference.model.entry.PreferenceKey
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * The time after which a transaction must not be sent any more, judged by the wall clock [now].
 *
 * No attempt starts later than [NO_START_BEFORE_DEADLINE] before [at], and one still running is cut off
 * [CUT_OFF_BEFORE_DEADLINE] before it. The 2 minutes between them cover the slowest attempt (an OHTTP channel times
 * out after 75 s, Tor connects twice for 20 s each). The last 3 minutes leave several 25 s blocks for the transaction
 * to be mined.
 */
internal class SubmitDeadline(
    private val at: Instant,
    private val now: () -> Instant
) {
    /** Whether it is too late to start an attempt. */
    val isPastLimit: Boolean
        get() = now() >= at - NO_START_BEFORE_DEADLINE

    /** How long a running attempt may still take; not positive once it must have ended. */
    val untilCutOff: Duration
        get() = at - CUT_OFF_BEFORE_DEADLINE - now()

    companion object {
        val NO_START_BEFORE_DEADLINE = 5.minutes
        val CUT_OFF_BEFORE_DEADLINE = 3.minutes
    }
}

/**
 * The submit deadlines of the transactions of one wallet ([namespace], as [PendingSubmitPlanStore.namespaceFor] names
 * it), persisted by transaction id so that they hold after a restart. Both engines use it over the same preferences.
 * Without [preferenceProvider] (tests) the deadlines are kept in memory.
 *
 * The native code stores a transaction before its id is known here, so a creation with a deadline persists a marker
 * first ([guardingCreation]). A marker that was never removed (the process was killed, or the creation was cancelled)
 * gives its deadline to every resubmission candidate no submit plan knows ([deadlineOfCandidate]), for
 * [MAX_AGE_AFTER_DEADLINE].
 *
 * It fails closed: a write that does not reach the disk is thrown, a stored deadline that cannot be decoded counts as
 * long past, and when the stored text cannot be read at all the lookups throw.
 */
@Suppress("TooManyFunctions")
internal class SubmitDeadlines(
    private val preferenceProvider: PreferenceProvider?,
    namespace: String,
    private val now: () -> Instant = { Clock.System.now() }
) {
    private val namespacePrefix = namespace.takeIf { it.isNotBlank() }?.let { "$it:" }.orEmpty()
    private val inMemory = mutableMapOf<PreferenceKey, Map<String, String>>()

    /** The keys recorded since [beginRetentionScan], which [retain] keeps. */
    private val recordedSinceScan: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Runs [create], which stores new transactions, and persists [deadline] for the transactions [txIds] reads from
     * its result before returning it. Nothing is created when the marker cannot be persisted. The marker is kept when
     * the transactions may have been stored without their ids being recorded.
     */
    @Suppress("TooGenericExceptionCaught", "ThrowsCount")
    suspend fun <T> guardingCreation(
        deadline: Instant?,
        txIds: (T) -> List<FirstClassByteArray>,
        create: suspend () -> T
    ): T {
        if (deadline == null) return create()
        val marker = namespacePrefix + UUID.randomUUID()
        mutex.withLock { activeCreations.add(marker) }
        try {
            update(CREATIONS) { it + (marker to encodeMarker(recordedAt = now(), deadline = deadline)) }
            val created =
                try {
                    create()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: TransactionEncoderException.TransactionNotFoundException) {
                    throw e
                } catch (e: Exception) {
                    removeMarker(marker)
                    throw e
                }
            withContext(NonCancellable) {
                record(txIds(created), deadline)
                removeMarker(marker)
            }
            return created
        } finally {
            withContext(NonCancellable) { mutex.withLock { activeCreations.remove(marker) } }
        }
    }

    /** The deadline of [txId], or `null` when it has none. */
    suspend fun deadlineOf(txId: FirstClassByteArray): SubmitDeadline? =
        mutex.withLock { read(TRANSACTIONS)[txId.toKey()]?.let { SubmitDeadline(decode(it), now) } }

    /**
     * [deadlineOf] for a resubmission candidate. One without a deadline that is not [isRecorded] in the plan store may
     * have been stored by a creation that never recorded it, so it gets the earliest deadline of the markers left.
     * That is persisted, because sending it records it in the plan store. A creation still running records its own
     * transactions, so its deadline only applies until then.
     */
    suspend fun deadlineOfCandidate(
        txId: FirstClassByteArray,
        isRecorded: Boolean
    ): SubmitDeadline? =
        mutex.withLock {
            val own = read(TRANSACTIONS)[txId.toKey()]?.let(::decode)
            val markers =
                if (own != null || isRecorded) {
                    emptyMap()
                } else {
                    read(CREATIONS).filterKeys { it.startsWith(namespacePrefix) }.mapValues { decodeMarker(it.value) }
                }
            markers.filterKeys { it !in activeCreations }.values.minOrNull()?.let { deadline ->
                updateLocked(TRANSACTIONS) { it + (txId.toKey() to encode(deadline)) }
            }
            (own ?: markers.values.minOrNull())?.let { SubmitDeadline(it, now) }
        }

    /** Whether the candidate [txId] must not be sent now, also when that cannot be determined. */
    @Suppress("TooGenericExceptionCaught")
    suspend fun isCandidateBlocked(
        txId: FirstClassByteArray,
        isRecorded: suspend () -> Boolean
    ): Boolean =
        try {
            deadlineOfCandidate(txId, isRecorded())?.isPastLimit == true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Twig.warn(e) { "Unable to read a submit deadline; the transaction is not resubmitted now" }
            true
        }

    /**
     * Call right before the resubmission candidates are read for [retain], so that a transaction created meanwhile,
     * which is not among them, keeps its deadline.
     */
    fun beginRetentionScan() = recordedSinceScan.clear()

    /**
     * Forgets the deadlines and the markers older than [MAX_AGE_AFTER_DEADLINE], but keeps the deadline of a
     * transaction that is still a candidate for resubmission ([isCandidate]). Not being a candidate is not enough to
     * forget a deadline, because the transaction can become one again, for example after a reorg. A deadline that
     * cannot be decoded has no known age, so it is kept. A failure forgets nothing more and is only logged.
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun retain(isCandidate: suspend (FirstClassByteArray) -> Boolean) {
        try {
            val cutoff = now() - MAX_AGE_AFTER_DEADLINE
            val stored = mutex.withLock { read(TRANSACTIONS) }
            val stale =
                stored
                    .filterKeys { it.startsWith(namespacePrefix) && it !in recordedSinceScan }
                    .filterValues { value -> decodeOrNull(value)?.let { it < cutoff } == true }
                    .keys
                    .filter { key -> key.toTxIdOrNull()?.let { !isCandidate(it) } == true }
            update(TRANSACTIONS) { it - stale.toSet() }
            update(CREATIONS) { markers ->
                markers.filterNot { (marker, value) ->
                    marker.startsWith(namespacePrefix) && marker !in activeCreations && lastRelevantAt(value) < cutoff
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Twig.warn(e) { "Unable to forget old submit deadlines" }
        }
    }

    /** Persists [deadline] for [txIds]. An earlier one, or one that cannot be decoded, stays. */
    private suspend fun record(
        txIds: List<FirstClassByteArray>,
        deadline: Instant
    ) {
        val keys = txIds.map { it.toKey() }
        recordedSinceScan.addAll(keys)
        update(TRANSACTIONS) { stored ->
            stored + keys.associateWith { key -> encode(minOf(deadline, stored[key]?.let(::decode) ?: deadline)) }
        }
    }

    /** A marker that stays only makes the resubmission more cautious, so a failure is ignored. */
    private suspend fun removeMarker(marker: String) {
        withContext(NonCancellable) {
            runCatching { update(CREATIONS) { it - marker } }
                .onFailure { Twig.warn(it) { "Unable to remove a submit deadline marker" } }
        }
    }

    private suspend fun update(
        key: PreferenceKey,
        change: (Map<String, String>) -> Map<String, String>
    ) = mutex.withLock { updateLocked(key, change) }

    /** Must hold [mutex]. */
    private suspend fun updateLocked(
        key: PreferenceKey,
        change: (Map<String, String>) -> Map<String, String>
    ) {
        val stored = read(key)
        val updated = change(stored)
        when {
            preferenceProvider == null -> inMemory[key] = updated
            updated != stored -> preferenceProvider.putString(key, encodeEntries(updated))
        }
    }

    /** Must hold [mutex]. */
    private suspend fun read(key: PreferenceKey): Map<String, String> =
        if (preferenceProvider == null) inMemory[key].orEmpty() else preferenceProvider.readEntries(key)

    private fun FirstClassByteArray.toKey() = namespacePrefix + byteArray.toHexReversed()

    private fun String.toTxIdOrNull(): FirstClassByteArray? =
        runCatching { FirstClassByteArray(removePrefix(namespacePrefix).fromHexReversed()) }.getOrNull()

    companion object {
        /**
         * How long a deadline is kept after it has passed, and a marker after its deadline and its creation: far
         * beyond the expiry of the transactions they stand for.
         */
        internal val MAX_AGE_AFTER_DEADLINE = 24.hours

        private val TRANSACTIONS = EncryptedPreferenceKeys.SUBMIT_DEADLINES.key
        private val CREATIONS = EncryptedPreferenceKeys.SUBMIT_DEADLINE_CREATIONS.key
        private const val VERSION_LINE = "version=1"
        private const val KEY_VALUE_SEPARATOR = "="
        private const val FIELD_SEPARATOR = ","
        private const val MARKER_FIELD_COUNT = 2

        /** Serializes the read-modify-write cycles of every wallet in the process. */
        private val mutex = Mutex()

        /** The markers of the creations still running in this process. Guarded by [mutex]. */
        private val activeCreations = mutableSetOf<String>()

        /** Removes every deadline and marker of [namespace], leaving all other namespaces untouched. */
        internal suspend fun eraseNamespace(
            preferenceProvider: PreferenceProvider,
            namespace: String
        ) {
            require(namespace.isNotBlank()) { "Refusing to erase every namespace" }
            mutex.withLock {
                listOf(TRANSACTIONS, CREATIONS).forEach { key ->
                    val stored = preferenceProvider.readEntries(key)
                    val kept = stored.filterKeys { !it.startsWith("$namespace:") }
                    if (kept.size != stored.size) preferenceProvider.putString(key, encodeEntries(kept))
                }
            }
        }

        private fun encode(deadline: Instant): String = deadline.toEpochMilliseconds().toString()

        private fun decode(value: String): Instant = decodeOrNull(value) ?: Instant.DISTANT_PAST

        private fun decodeOrNull(value: String): Instant? =
            value.toLongOrNull()?.let(Instant::fromEpochMilliseconds)

        private fun encodeMarker(
            recordedAt: Instant,
            deadline: Instant
        ): String = encode(recordedAt) + FIELD_SEPARATOR + encode(deadline)

        private fun decodeMarker(value: String): Instant =
            value.split(FIELD_SEPARATOR).takeIf { it.size == MARKER_FIELD_COUNT }?.let { decode(it.last()) }
                ?: Instant.DISTANT_PAST

        /** The later of a marker's creation and its deadline; a marker without a readable creation time is kept. */
        private fun lastRelevantAt(value: String): Instant {
            val recordedAt = value.substringBefore(FIELD_SEPARATOR).toLongOrNull() ?: return Instant.DISTANT_FUTURE
            return maxOf(Instant.fromEpochMilliseconds(recordedAt), decodeMarker(value))
        }

        private fun encodeEntries(entries: Map<String, String>): String =
            (listOf(VERSION_LINE) + entries.toSortedMap().map { (key, value) -> key + KEY_VALUE_SEPARATOR + value })
                .joinToString("\n")

        /** The values stay text, so that one that cannot be decoded blocks its transaction and is never dropped. */
        private suspend fun PreferenceProvider.readEntries(key: PreferenceKey): Map<String, String> {
            val lines = getString(key).orEmpty().lines().filter { it.isNotBlank() }
            check(lines.isEmpty() || lines.first() == VERSION_LINE) { UNREADABLE }
            return lines.drop(1).associate { line ->
                check(line.indexOf(KEY_VALUE_SEPARATOR) > 0) { UNREADABLE }
                line.substringBefore(KEY_VALUE_SEPARATOR) to line.substringAfter(KEY_VALUE_SEPARATOR)
            }
        }

        private const val UNREADABLE = "The stored submit deadlines cannot be read"
    }
}
