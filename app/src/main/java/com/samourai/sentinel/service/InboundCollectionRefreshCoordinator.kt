package com.samourai.sentinel.service

import com.samourai.sentinel.data.repository.CollectionTxSyncResult
import com.samourai.sentinel.data.repository.SyncFailureKind
import com.samourai.sentinel.data.repository.syncFailureKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Process-lived, collection-scoped refreshes triggered by inbound payments.
 *
 * One worker exists per affected collection. While that worker is active,
 * further hints collapse into one Boolean request. Retry delays belong to
 * that collection alone and cannot delay another collection's refresh.
 */
internal class InboundCollectionRefreshCoordinator(
    private val scope: CoroutineScope,
    private val awaitReady: suspend () -> Boolean,
    private val refresh: suspend (String) -> CollectionTxSyncResult,
    private val retryDelaysMs: List<Long> = listOf(10_000L, 30_000L),
) {
    init {
        require(retryDelaysMs.all { it >= 0L }) {
            "Retry delays cannot be negative"
        }
    }

    enum class Phase {
        QUEUED,
        SYNCING,
        SYNCED,
        FAILED,
    }

    data class State(
        val phase: Phase,
        val failure: SyncFailureKind? = null,
        val retryScheduled: Boolean = false,
        /**
         * Per collection, advanced on every published update. Phase
         * alone cannot tell two SYNCED completions apart when QUEUED
         * and SYNCING were conflated away before a collector ran.
         */
        val sequence: Long = 0,
    )

    private class Entry {
        var requested = false
        var running = false
        var retryIndex = 0
    }

    private val lock = Any()
    private val entries = mutableMapOf<String, Entry>()
    private val mutableStates = MutableStateFlow<Map<String, State>>(emptyMap())

    /**
     * Latest state by exact collection id. No address, transaction, or
     * endpoint data is exposed. Receive/Send use QUEUED and SYNCING as
     * invalidation boundaries and only SYNCED as successful completion.
     */
    val states: StateFlow<Map<String, State>> = mutableStates.asStateFlow()

    /** Requests the authoritative collection refresh used by Home. */
    fun request(collectionIds: Collection<String>) {
        val ids = collectionIds
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
        if (ids.isEmpty()) return

        ids.forEach { id ->
            synchronized(lock) {
                val entry = entries.getOrPut(id) { Entry() }
                entry.requested = true
                if (mutableStates.value[id]?.phase != Phase.SYNCING) {
                    publishLocked(id, State(Phase.QUEUED))
                }
                if (!entry.running) {
                    entry.running = true
                    entry.retryIndex = 0
                    // Register state and the running flag before allowing an
                    // immediate dispatcher to execute the worker.
                    scope.launch(start = CoroutineStart.LAZY) {
                        runCollection(id, entry)
                    }.start()
                }
            }
        }
    }

    private suspend fun runCollection(id: String, entry: Entry) {
        var retryFromTimer = false
        try {
            while (currentCoroutineContext().isActive) {
                val shouldRun = synchronized(lock) {
                    if (!entry.requested) {
                        entry.running = false
                        entry.retryIndex = 0
                        false
                    } else {
                        entry.requested = false
                        if (!retryFromTimer) entry.retryIndex = 0
                        publishLocked(id, State(Phase.SYNCING))
                        true
                    }
                }
                if (!shouldRun) return
                retryFromTimer = false

                val result = attempt(id)
                if (result == null) {
                    // The key was cleared mid-fetch. The session already
                    // holds the pending refresh. Do not burn retries.
                    synchronized(lock) {
                        entry.requested = false
                        entry.retryIndex = 0
                        publishLocked(id, State(Phase.FAILED, retryScheduled = false))
                    }
                    return
                }
                if (result is CollectionTxSyncResult.Fetched ||
                    result is CollectionTxSyncResult.ProvenEmpty
                ) {
                    synchronized(lock) {
                        entry.retryIndex = 0
                        publishLocked(id, State(Phase.SYNCED))
                    }
                    continue
                }

                val failure =
                    (result as CollectionTxSyncResult.Indeterminate).kind
                val nextDelay = synchronized(lock) {
                    if (entry.requested) {
                        // A fresh hint starts a fresh bounded retry budget.
                        entry.retryIndex = 0
                        publishLocked(id, State(Phase.QUEUED))
                        null
                    } else if (entry.retryIndex < retryDelaysMs.size) {
                        val delayMs = retryDelaysMs[entry.retryIndex]
                        entry.retryIndex += 1
                        publishLocked(
                            id,
                            State(
                                phase = Phase.FAILED,
                                failure = failure,
                                retryScheduled = true,
                            ),
                        )
                        delayMs
                    } else {
                        entry.retryIndex = 0
                        publishLocked(
                            id,
                            State(
                                phase = Phase.FAILED,
                                failure = failure,
                            ),
                        )
                        null
                    }
                }

                if (nextDelay == null) {
                    if (synchronized(lock) { entry.requested }) continue
                    // The next loop releases the idle worker unless another
                    // hint arrived before it reacquired the lock.
                    continue
                }

                Timber.w(
                    "Inbound refresh retry: collection=%s kind=%s delay=%d",
                    id,
                    failure,
                    nextDelay,
                )
                delay(nextDelay)

                // Timeout-driven retry. An inbound hint received during the
                // wait is already marked requested and is handled by the same
                // next iteration without creating another worker.
                synchronized(lock) {
                    if (!entry.requested) {
                        entry.requested = true
                        retryFromTimer = true
                    }
                }
            }
        } finally {
            synchronized(lock) {
                entry.running = false
                entry.requested = false
                entry.retryIndex = 0
            }
        }
    }

    private suspend fun attempt(id: String): CollectionTxSyncResult? {
        return try {
            if (!awaitReady()) {
                CollectionTxSyncResult.Indeterminate(SyncFailureKind.TRANSPORT)
            } else {
                refresh(id)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: com.samourai.sentinel.core.access.PayloadLockedException) {
            com.samourai.sentinel.core.access.AccessFactory.getInstance(null)
                .payloadSession.noteRefreshPending()
            null
        } catch (e: Exception) {
            // Do not retain or log endpoint-bearing transport messages.
            CollectionTxSyncResult.Indeterminate(syncFailureKind(e))
        }
    }

    private fun publishLocked(id: String, state: State) {
        val sequence = (mutableStates.value[id]?.sequence ?: 0L) + 1L
        mutableStates.value = mutableStates.value + (id to state.copy(sequence = sequence))
    }
}
