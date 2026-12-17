package com.samourai.sentinel.tor

/**
 * Who is using Tor besides Tor Routing. The updater's Start Tor and check
 * (ADR 0002, option (b)) stops Tor afterward only if it started it and
 * nothing else is using it: Tor Routing is the pref, and everything else
 * that may use a running Tor with routing off registers here while it does.
 * Today that is the Community Dojos sheet (TorRouting.directoryMayUseTor),
 * the Dojo pairing sheet (DojoConfigureBottomSheet), which pairs over
 * Tor whatever the routing pref says, and the updater's own Tor sessions
 * (UpdaterTorSession), so one updater session never stops Tor under another.
 */
object TorUsers {
    class Hold internal constructor(val name: String)

    private val holds = LinkedHashSet<Hold>()

    @Synchronized
    fun acquire(name: String): Hold = Hold(name).also { holds.add(it) }

    /** Safe to call more than once. */
    @Synchronized
    fun release(hold: Hold?) {
        if (hold != null) holds.remove(hold)
    }

    @Synchronized
    fun inUse(): Boolean = holds.isNotEmpty()

    @Synchronized
    internal fun clearForTests() = holds.clear()
}
