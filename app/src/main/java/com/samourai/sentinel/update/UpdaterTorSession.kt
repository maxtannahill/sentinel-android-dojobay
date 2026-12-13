package com.samourai.sentinel.update

import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.ui.dojo.CommunityDojoTorWait

/** The Tor operations the updater uses, behind an interface for tests. */
interface UpdaterTor {
    fun state(): EnumTorState
    fun isReady(): Boolean
    /** Tor Routing (prefs.enableTor). The updater never writes it. */
    fun routingEnabled(): Boolean
    /** Something other than the updater is using Tor (see TorUsers). */
    fun otherUsers(): Boolean
    fun start()
    fun stop()
}

/**
 * Start Tor and check, option (b) in ADR 0002 (13 Dec 2026): start Tor once
 * for the check, leave Tor Routing untouched, and afterwards stop Tor only
 * if the updater started it and nothing else is using it. Waits with the
 * Community Dojos limits (30 s to start, 120 s to be ready).
 */
class UpdaterTorSession(
    private val tor: UpdaterTor,
    private val hiddenStartupDeferred: () -> Boolean,
    private val clock: () -> Long,
    private val sleep: suspend (Long) -> Unit,
) {
    enum class Outcome { READY, HIDDEN, TOR_FAILED }

    var startedByUpdater = false
        private set

    suspend fun acquire(): Outcome {
        if (hiddenStartupDeferred()) return Outcome.HIDDEN
        if (tor.isReady()) return Outcome.READY
        val begin = clock()
        if (tor.state() == EnumTorState.OFF) {
            tor.start()
            startedByUpdater = true
        }
        var sawStart = false
        while (true) {
            if (tor.isReady()) return Outcome.READY
            val st = tor.state()
            sawStart = CommunityDojoTorWait.sawStart(st, sawStart)
            if (CommunityDojoTorWait.onState(st, sawStart) == CommunityDojoTorWait.Action.FAIL) return Outcome.TOR_FAILED
            val elapsed = clock() - begin
            if (elapsed >= CommunityDojoTorWait.START_GRACE_MS &&
                CommunityDojoTorWait.failsAfterGrace(sawStart, false, false)
            ) return Outcome.TOR_FAILED
            if (elapsed >= CommunityDojoTorWait.READY_LIMIT_MS) return Outcome.TOR_FAILED
            sleep(POLL_MS)
        }
    }

    /** Always call when the check ends, fails, times out or is cancelled. */
    fun release() {
        if (!startedByUpdater) return
        startedByUpdater = false
        if (tor.routingEnabled() || tor.otherUsers()) return
        if (tor.state() == EnumTorState.OFF || tor.state() == EnumTorState.STOPPING) return
        tor.stop()
    }

    companion object {
        const val POLL_MS = 250L
    }
}
