package org.thoughtcrime.securesms.configs

import org.thoughtcrime.securesms.preferences.PreferenceKey
import org.thoughtcrime.securesms.preferences.PreferenceStorage
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The swarms waiting for a poll to fetch their config messages again from the start, each with the number of
 * such fetches that have failed so far.
 *
 * Persisted, because a restart does not move the cursors back: they stay past the config message that failed
 * to merge, so without this the first clean poll after a restart would mark the swarm level without it.
 */
@Singleton
class PendingConfigRefetchStore @Inject constructor(
    private val prefs: PreferenceStorage,
) {
    /** Every read-modify-write of the stored map holds this, since polls of different swarms run concurrently. */
    private val lock = Any()

    fun load(): Map<String, Int> = prefs[KEY].orEmpty()

    fun save(swarmPubKeyHex: String, failedRefetches: Int) = update { it[swarmPubKeyHex] = failedRefetches }

    fun remove(swarmPubKeyHex: String) = update { it.remove(swarmPubKeyHex) }

    /** Drops every swarm [keep] rejects. */
    fun retainSwarms(keep: (swarmPubKeyHex: String) -> Boolean) = update { it.keys.retainAll(keep) }

    private fun update(change: (MutableMap<String, Int>) -> Unit) = synchronized(lock) {
        val stored = load()
        val after = stored.toMutableMap().also(change)
        if (after == stored) return@synchronized

        if (after.isEmpty()) prefs.remove(KEY) else prefs[KEY] = after
    }

    private companion object {
        val KEY = PreferenceKey.json<Map<String, Int>>("config_recovery_pending_refetches")
    }
}
