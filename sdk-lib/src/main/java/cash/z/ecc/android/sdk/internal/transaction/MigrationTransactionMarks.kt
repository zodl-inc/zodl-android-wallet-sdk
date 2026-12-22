package cash.z.ecc.android.sdk.internal.transaction

import cash.z.ecc.android.sdk.internal.ext.toHexReversed
import cash.z.ecc.android.sdk.internal.jni.RustPcztTransactionId
import cash.z.ecc.android.sdk.internal.storage.preference.api.PreferenceProvider
import cash.z.ecc.android.sdk.internal.storage.preference.keys.EncryptedPreferenceKeys
import cash.z.ecc.android.sdk.internal.storage.preference.model.entry.PreferenceKey
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.Pczt
import cash.z.ecc.android.sdk.model.Proposal
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.util.UUID

/**
 * The Orchard to Ironwood migration transactions of one wallet ([namespace], as
 * [PendingSubmitPlanStore.namespaceFor] names it), which are never reported as rejected. The legacy engine
 * resubmits them until they expire; the Slipstream engine's background resubmission leaves them to the
 * migration broadcaster, which sends each of them once.
 *
 * Each mark is keyed by transaction id and persisted, so it survives serializing and reparsing a
 * [Proposal] or [Pczt] and a restart. Every migration entry point records it:
 * - a migration proposer marks its [Proposal] ([markProposal], keyed by a digest of its bytes);
 * - creating transactions from a marked proposal marks their ids ([markTransactions]);
 * - creating a PCZT from a marked proposal, or a migration PCZT, marks the id of the transaction it
 *   describes, which signing and proving never change ([markPczt]);
 * - the migration engine marks each transaction id it broadcasts.
 *
 * Every component of a wallet (the synchronizer's plan store, the migration SDK, Slipstream) uses
 * its own instance over the same preferences: the marks are read from the preferences on every
 * lookup, never cached, so a mark one of them records is seen by all. Without [preferenceProvider]
 * (tests) they are kept in memory.
 *
 * Marks are bounded. A transaction's mark is erased with its submit plan, when the plan store prunes
 * the plan (the transaction was mined or expired: [forgetTransactionKeys]). A mark nothing else
 * erases, that of a proposal ([markProposal]) or of a transaction that never reached a plan store
 * (such as the transaction of an abandoned PCZT), is erased with the wallet's namespace
 * ([eraseNamespace]) and once it is older than [MAX_MARK_AGE_SECONDS] ([pruneStale]). Each mark
 * records when it was last made, and making it again (the migration engine marks a transaction on
 * every broadcast) renews it.
 *
 * A mark may also require Tor ([markProposal] with `requireTor`). The requirement is kept apart from the
 * marks, under its own keys, is carried from a proposal to its transactions ([markTransactionsOf],
 * [markPcztOf]) and is only ever added: nothing but the cleanup described above removes it. It fails
 * closed: a requirement that cannot be persisted is thrown to the caller and still applies in this
 * process, and stored requirements that cannot be read make [requiresTor] and [proposalRequiresTor]
 * throw rather than answer false. False means the ordinary routing applies, not that Tor is forbidden.
 *
 * Creating transactions stores them before their ids can be marked, so creating from a proposal that requires Tor
 * records an intent first ([guardingCreation]). One that was never released (a crash, failure or cancellation)
 * makes [hasUnresolvedCreation] true for [MAX_CREATION_AGE_SECONDS]: until then a retry of a transaction without
 * a submit plan may be one of those, and must require Tor ([requireTor]).
 */
@Suppress("TooManyFunctions")
internal class MigrationTransactionMarks(
    private val preferenceProvider: PreferenceProvider?,
    namespace: String,
    private val pcztTransactionId: suspend (ByteArray) -> ByteArray = RustPcztTransactionId::of,
    /** The current time, in seconds since the epoch: when a mark is made, and what [pruneStale] ages marks by. */
    private val nowEpochSeconds: () -> Long = { System.currentTimeMillis() / MILLIS_PER_SECOND }
) {
    private val namespacePrefix = namespace.takeIf { it.isNotBlank() }?.let { "$it:" }.orEmpty()
    private val inMemory = mutableMapOf<PreferenceKey, Map<String, Long>>()

    /**
     * Marks [proposal] as a migration: the transactions created from it are marked. With [requireTor]
     * they must also be sent over Tor; false never lifts an earlier requirement.
     */
    suspend fun markProposal(
        proposal: Proposal,
        requireTor: Boolean = false
    ) {
        // The requirement first, so that no mark is ever visible without it.
        if (requireTor) addTor(TOR_PROPOSALS, listOf(proposal.toKey()))
        add(EncryptedPreferenceKeys.PENDING_SUBMIT_MIGRATION_PROPOSALS.key, listOf(proposal.toKey()))
    }

    /** Whether [proposal], or a proposal of the same bytes, was marked with [markProposal]. */
    suspend fun isMigrationProposal(proposal: Proposal): Boolean =
        proposal.toKey() in read(EncryptedPreferenceKeys.PENDING_SUBMIT_MIGRATION_PROPOSALS.key)

    /** Marks the transactions [txIds] as migrations. */
    suspend fun markTransactions(txIds: List<FirstClassByteArray>) {
        val keys = txIds.map { it.toKey() }
        // A requirement lives as long as the mark: marking again renews both.
        addTor(TOR_TRANSACTIONS, keys.filter { isTorRequired(TOR_TRANSACTIONS, it) })
        add(EncryptedPreferenceKeys.PENDING_SUBMIT_MIGRATIONS.key, keys)
    }

    /**
     * Marks [txIds], the transactions created from [proposal], when it is a migration ([markProposal]),
     * carrying its Tor requirement to them.
     */
    suspend fun markTransactionsOf(
        proposal: Proposal,
        txIds: List<FirstClassByteArray>
    ) {
        val requireTor = proposalRequiresTor(proposal)
        if (requireTor) addTor(TOR_TRANSACTIONS, txIds.map { it.toKey() })
        if (requireTor || isMigrationProposal(proposal)) markTransactions(txIds)
    }

    /**
     * Runs [create], which stores the transactions of [proposal] and marks their ids ([markTransactionsOf]). When
     * the proposal requires Tor, an intent is persisted first (nothing is created if that fails) and released only
     * once [create] returns.
     */
    suspend fun <T> guardingCreation(
        proposal: Proposal,
        create: suspend () -> T
    ): T {
        if (!proposalRequiresTor(proposal)) return create()
        val intent = namespacePrefix + UUID.randomUUID()
        mutex.withLock { activeCreations.add(intent) }
        try {
            recordCreation(intent)
            val result = create()
            // The ids are marked, so a failure to release only leaves retries cautious until the intent expires.
            withContext(NonCancellable) {
                runCatching { removeTor(TOR_CREATIONS) { entry, _ -> entry == intent } }
            }
            return result
        } finally {
            withContext(NonCancellable) { mutex.withLock { activeCreations.remove(intent) } }
        }
    }

    /**
     * Whether a creation that requires Tor ended, in this process or an earlier one, without its transaction ids
     * being known to be marked. True also when the stored intents cannot be read.
     */
    suspend fun hasUnresolvedCreation(): Boolean =
        mutex.withLock {
            val intents =
                if (preferenceProvider == null) {
                    inMemory[TOR_CREATIONS].orEmpty()
                } else {
                    preferenceProvider.readTorMarks(TOR_CREATIONS)
                }
            val cutoff = nowEpochSeconds() - MAX_CREATION_AGE_SECONDS
            intents == null ||
                intents.any { (intent, recordedAt) ->
                    intent.startsWith(namespacePrefix) && intent !in activeCreations && recordedAt >= cutoff
                }
        }

    /** Requires Tor for the transactions [txIds], without marking them as migrations. */
    suspend fun requireTor(txIds: List<FirstClassByteArray>) {
        addTor(TOR_TRANSACTIONS, txIds.map { it.toKey() })
    }

    private suspend fun recordCreation(intent: String) {
        val added = mapOf(intent to nowEpochSeconds())
        mutex.withLock {
            if (preferenceProvider == null) {
                inMemory[TOR_CREATIONS] = inMemory[TOR_CREATIONS].orEmpty() + added
                return@withLock
            }
            val stored = checkNotNull(preferenceProvider.readTorMarks(TOR_CREATIONS)) { UNREADABLE_TOR_MARKS }
            preferenceProvider.putString(TOR_CREATIONS, PendingSubmitPlanCodec.encodeMarks(stored + added))
            check(preferenceProvider.readTorMarks(TOR_CREATIONS)?.containsKey(intent) == true) {
                "The Tor creation intent was not persisted"
            }
        }
    }

    /** Whether the transaction [txId] must be sent over Tor. Throws when that cannot be determined. */
    suspend fun requiresTor(txId: FirstClassByteArray): Boolean = isTorRequired(TOR_TRANSACTIONS, txId.toKey())

    /** Whether [proposal] was marked as requiring Tor. Throws when that cannot be determined. */
    suspend fun proposalRequiresTor(proposal: Proposal): Boolean = isTorRequired(TOR_PROPOSALS, proposal.toKey())

    /**
     * Whether the transaction [pczt] describes, by its id, must be sent over Tor, so that whatever is fetched to
     * prove it must be too. Throws when that cannot be determined.
     */
    suspend fun pcztRequiresTor(pczt: Pczt): Boolean =
        requiresTor(FirstClassByteArray(pcztTransactionId(pczt.toByteArray())))

    /** Marks the transaction [pczt] describes as a migration, by its id. */
    suspend fun markPczt(pczt: Pczt) {
        markTransactions(listOf(FirstClassByteArray(pcztTransactionId(pczt.toByteArray()))))
    }

    /**
     * Marks the transaction [pczt] describes, by its id, when [proposal], the proposal it was created from, is a
     * migration ([markProposal]), carrying its Tor requirement to the id.
     */
    suspend fun markPcztOf(
        proposal: Proposal,
        pczt: Pczt
    ) {
        if (proposalRequiresTor(proposal) || isMigrationProposal(proposal)) {
            markTransactionsOf(proposal, listOf(FirstClassByteArray(pcztTransactionId(pczt.toByteArray()))))
        }
    }

    /** Whether the transaction [txId] is marked as a migration. */
    suspend fun isMigrationTransaction(txId: FirstClassByteArray): Boolean =
        txId.toKey() in read(EncryptedPreferenceKeys.PENDING_SUBMIT_MIGRATIONS.key)

    /**
     * Whether any of [txIds] is marked as a migration, from one read of the marks. Unlike [isMigrationTransaction],
     * throws when the stored marks cannot be read in full rather than answer false.
     */
    suspend fun hasMigrationTransaction(txIds: Collection<FirstClassByteArray>): Boolean {
        val marks = readMigrationMarksInFull()
        return txIds.any { it.toKey() in marks }
    }

    /**
     * Whether this namespace has any transaction marked as a migration. Without one [hasMigrationTransaction] is false
     * for every id. Throws when the stored marks cannot be read in full, like it.
     */
    suspend fun hasAnyMigrationTransaction(): Boolean =
        readMigrationMarksInFull().keys.any { it.startsWith(namespacePrefix) }

    private suspend fun readMigrationMarksInFull(): Map<String, Long> {
        val key = EncryptedPreferenceKeys.PENDING_SUBMIT_MIGRATIONS.key
        return mutex.withLock {
            if (preferenceProvider == null) {
                inMemory[key].orEmpty()
            } else {
                checkNotNull(preferenceProvider.readTorMarks(key)) { "The stored migration marks cannot be read" }
            }
        }
    }

    /** Emits once, then whenever the stored marks may have changed (without preferences, only once). */
    fun changes(): Flow<Unit> =
        preferenceProvider?.observe(EncryptedPreferenceKeys.PENDING_SUBMIT_MIGRATIONS.key) ?: flowOf(Unit)

    /** Forgets the marks of the transactions stored under [keys] (keys as [PendingSubmitPlanStore] keeps them). */
    suspend fun forgetTransactionKeys(keys: Collection<String>) {
        val owned = keys.filter { it.startsWith(namespacePrefix) }
        if (owned.isEmpty()) return
        update(EncryptedPreferenceKeys.PENDING_SUBMIT_MIGRATIONS.key) { it - owned.toSet() }
        removeTor(TOR_TRANSACTIONS) { entry, _ -> entry in owned }
    }

    /**
     * The key a plan store keeping its plans under this namespace stores [txId] under, as
     * [forgetTransactionKeys] and [pruneStale] take it.
     */
    fun transactionKey(txId: FirstClassByteArray): String = txId.toKey()

    /**
     * Forgets this namespace's marks older than [MAX_MARK_AGE_SECONDS] that nothing else erases: every
     * proposal mark, and the mark of every transaction not among [plannedTransactionKeys] (the
     * transactions that have a submit plan, whose marks are erased with it).
     */
    suspend fun pruneStale(plannedTransactionKeys: Set<String>) {
        val cutoff = nowEpochSeconds() - MAX_MARK_AGE_SECONDS

        fun Map<String, Long>.withoutStale(isPlanned: (String) -> Boolean) =
            filter { (key, markedAt) -> !key.startsWith(namespacePrefix) || markedAt >= cutoff || isPlanned(key) }
        update(EncryptedPreferenceKeys.PENDING_SUBMIT_MIGRATIONS.key) { marks ->
            marks.withoutStale { it in plannedTransactionKeys }
        }
        update(EncryptedPreferenceKeys.PENDING_SUBMIT_MIGRATION_PROPOSALS.key) { marks -> marks.withoutStale { false } }
        removeTor(TOR_TRANSACTIONS) { entry, markedAt ->
            entry.startsWith(namespacePrefix) && markedAt < cutoff && entry !in plannedTransactionKeys
        }
        removeTor(TOR_PROPOSALS) { entry, markedAt -> entry.startsWith(namespacePrefix) && markedAt < cutoff }
        val creationCutoff = nowEpochSeconds() - MAX_CREATION_AGE_SECONDS
        removeTor(TOR_CREATIONS) { entry, recordedAt ->
            entry.startsWith(namespacePrefix) && recordedAt < creationCutoff
        }
    }

    private suspend fun isTorRequired(
        key: PreferenceKey,
        entry: String
    ): Boolean =
        mutex.withLock {
            when {
                preferenceProvider == null -> entry in inMemory[key].orEmpty()
                key to entry in unpersisted -> true
                else -> entry in checkNotNull(preferenceProvider.readTorMarks(key)) { UNREADABLE_TOR_MARKS }
            }
        }

    private suspend fun addTor(
        key: PreferenceKey,
        entries: List<String>
    ) {
        if (entries.isEmpty()) return
        val markedAt = nowEpochSeconds()
        val added = entries.associateWith { markedAt }
        mutex.withLock {
            if (preferenceProvider == null) {
                inMemory[key] = inMemory[key].orEmpty() + added
                return@withLock
            }
            // Required in this process from here on, whether or not the write below succeeds.
            val pending = entries.map { key to it }.toSet()
            unpersisted.addAll(pending)
            val stored = checkNotNull(preferenceProvider.readTorMarks(key)) { UNREADABLE_TOR_MARKS }
            preferenceProvider.putString(key, PendingSubmitPlanCodec.encodeMarks(stored + added))
            check(preferenceProvider.readTorMarks(key)?.keys?.containsAll(entries) == true) {
                "The Tor requirement was not persisted"
            }
            unpersisted.removeAll(pending)
        }
    }

    /** Removes the requirements [isRemoved] selects; unreadable stored requirements are left as they are. */
    private suspend fun removeTor(
        key: PreferenceKey,
        isRemoved: (String, Long) -> Boolean
    ) {
        mutex.withLock {
            if (preferenceProvider == null) {
                inMemory[key] = inMemory[key].orEmpty().filterNot { isRemoved(it.key, it.value) }
            } else {
                preferenceProvider.removeTorMarks(key, isRemoved)
            }
        }
    }

    private fun Proposal.toKey() =
        namespacePrefix +
            MessageDigest
                .getInstance(DIGEST_ALGORITHM)
                .digest(toByteArray())
                .joinToString("") { "%02x".format(it) }

    private fun FirstClassByteArray.toKey() = namespacePrefix + byteArray.toHexReversed()

    private suspend fun add(
        key: PreferenceKey,
        entries: List<String>
    ) {
        if (entries.isNotEmpty()) {
            val markedAt = nowEpochSeconds()
            update(key) { marks -> marks + entries.associateWith { markedAt } }
        }
    }

    private suspend fun read(key: PreferenceKey): Set<String> =
        if (preferenceProvider == null) {
            mutex.withLock { inMemory[key].orEmpty().keys }
        } else {
            preferenceProvider.readMarks(key, nowEpochSeconds()).keys
        }

    private suspend fun update(
        key: PreferenceKey,
        change: (Map<String, Long>) -> Map<String, Long>
    ) {
        mutex.withLock {
            if (preferenceProvider == null) {
                inMemory[key] = change(inMemory[key].orEmpty())
            } else {
                val stored = preferenceProvider.readMarks(key, nowEpochSeconds())
                val updated = change(stored)
                if (updated != stored) {
                    preferenceProvider.putString(key, PendingSubmitPlanCodec.encodeMarks(updated))
                }
            }
        }
    }

    companion object {
        private const val DIGEST_ALGORITHM = "SHA-256"
        private const val MILLIS_PER_SECOND = 1000L

        /**
         * How long a mark nothing else erases is kept: 30 days. A migration transaction stays
         * pending only until its expiry height, and while it is resubmitted it has a submit plan,
         * which keeps its mark; a PCZT or proposal unused for this long has long expired.
         */
        internal const val MAX_MARK_AGE_SECONDS = 30L * 24 * 60 * 60

        /**
         * How long an unreleased creation intent counts: a day, far beyond the expiry of the transactions a
         * proposal creates (40 blocks, about 50 minutes).
         */
        internal const val MAX_CREATION_AGE_SECONDS = 24L * 60 * 60

        /** The creation intents of creations still running in this process. Guarded by [mutex]. */
        private val activeCreations = mutableSetOf<String>()

        /** Serializes the read-modify-write cycles on the marks of every wallet in the process. */
        private val mutex = Mutex()

        private val TOR_TRANSACTIONS = EncryptedPreferenceKeys.PENDING_SUBMIT_TOR_TRANSACTIONS.key
        private val TOR_PROPOSALS = EncryptedPreferenceKeys.PENDING_SUBMIT_TOR_PROPOSALS.key
        private val TOR_CREATIONS = EncryptedPreferenceKeys.PENDING_SUBMIT_TOR_CREATIONS.key
        private const val UNREADABLE_TOR_MARKS = "The stored Tor requirements cannot be read"

        /**
         * Tor requirements whose write has not been confirmed, honored by every instance until the
         * process ends or their namespace is erased. Guarded by [mutex].
         */
        private val unpersisted = mutableSetOf<Pair<PreferenceKey, String>>()

        /**
         * The requirements stored under [key], or null when what is stored cannot be read in full:
         * dropping an entry would silently lift its requirement.
         */
        private suspend fun PreferenceProvider.readTorMarks(key: PreferenceKey): Map<String, Long>? {
            val stored = getString(key)
            if (stored.isNullOrBlank()) return emptyMap()
            // Every line but the version's is an entry.
            val entryCount = stored.lineSequence().count { it.isNotBlank() } - 1
            val marks = PendingSubmitPlanCodec.decodeMarks(stored, unknownTime = Long.MAX_VALUE)
            val isSupported = stored.lineSequence().first() == PendingSubmitPlanCodec.encodeMarks(emptyMap())
            return marks.takeIf { isSupported && it.size == entryCount }
        }

        /** Must hold [mutex]. */
        private suspend fun PreferenceProvider.removeTorMarks(
            key: PreferenceKey,
            isRemoved: (String, Long) -> Boolean
        ) {
            val stored = readTorMarks(key) ?: return
            val kept = stored.filterNot { isRemoved(it.key, it.value) }
            if (kept.size != stored.size) {
                putString(key, PendingSubmitPlanCodec.encodeMarks(kept))
            }
        }

        /** The marks stored under [key], each with when it was made ([unknownTime] when that was not recorded). */
        private suspend fun PreferenceProvider.readMarks(
            key: PreferenceKey,
            unknownTime: Long
        ): Map<String, Long> =
            getString(key)
                .orEmpty()
                .takeIf { it.isNotBlank() }
                ?.let { PendingSubmitPlanCodec.decodeMarks(it, unknownTime) }
                .orEmpty()

        /** Removes every mark of [namespace], leaving all other namespaces untouched. */
        internal suspend fun eraseNamespace(
            preferenceProvider: PreferenceProvider,
            namespace: String
        ) {
            require(namespace.isNotBlank()) { "Refusing to erase every namespace" }
            val prefix = "$namespace:"
            mutex.withLock {
                listOf(TOR_TRANSACTIONS, TOR_PROPOSALS, TOR_CREATIONS).forEach { key ->
                    unpersisted.removeAll { it.first == key && it.second.startsWith(prefix) }
                    preferenceProvider.removeTorMarks(key) { entry, _ -> entry.startsWith(prefix) }
                }
                listOf(
                    EncryptedPreferenceKeys.PENDING_SUBMIT_MIGRATIONS.key,
                    EncryptedPreferenceKeys.PENDING_SUBMIT_MIGRATION_PROPOSALS.key
                ).forEach { key ->
                    val stored = preferenceProvider.readMarks(key, unknownTime = 0L)
                    val kept = stored.filterKeys { !it.startsWith(prefix) }
                    if (kept != stored) {
                        preferenceProvider.putString(key, PendingSubmitPlanCodec.encodeMarks(kept))
                    }
                }
            }
        }
    }
}
