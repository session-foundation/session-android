package org.thoughtcrime.securesms.configs

import kotlinx.serialization.Serializable
import org.thoughtcrime.securesms.preferences.PreferenceKey
import org.thoughtcrime.securesms.preferences.PreferenceStorage
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The keys hashes the backfill has stopped asking the swarm for, per group swarm, and the failed attempts
 * that lead there.
 *
 * libsession keeps the previous key generation, and its keys message hashes, until a later generation
 * arrives more than 60 days after the newest. After a forced rekey the old generation's hashes stay active
 * with no bytes anywhere, so without this every member would read the whole swarm for them every hour for as
 * long as that generation is kept. A hash is given up once two failed backfills, at least one backfill bar
 * apart, have left it without bytes.
 *
 * Persisted, so a restart doesn't start the count again: the backfill bar is in memory, so the first poll
 * after every restart would otherwise ask again.
 *
 * This only stops fetching. Nothing here may be read as evidence that a hash is gone: the force rekey acts
 * on a failed backfill from the poll it is in, never on this record. A persisted negative is safe here only
 * because nothing acts on it.
 */
@Singleton
class KeysBackfillGiveUp @Inject constructor(
    private val prefs: PreferenceStorage,
) {
    /** Every read-modify-write of the stored map holds this, since group polls run concurrently. */
    private val lock = Any()

    fun givenUp(swarmPubKeyHex: String): Set<String> =
        read()[swarmPubKeyHex].orEmpty().filterValues { it.givenUp }.keys

    /**
     * Records a failed backfill: every node answered and none returned [hashes].
     *
     * The first failure starts the count. A later one gives the hash up only once at least [barMs] has
     * passed since the first, so two failures inside one bar, as a restart can produce, count once. A clock
     * that has moved back before the first failure starts the count again rather than giving up: giving up
     * is the side that stops a repair, so it waits for a failure it can place.
     */
    fun recordFailed(swarmPubKeyHex: String, hashes: Set<String>, nowMs: Long, barMs: Long) = update(swarmPubKeyHex) {
        for (hash in hashes) {
            val existing = it[hash]
            it[hash] = when {
                existing == null -> FailedKeysHash(firstFailedAt = nowMs)
                existing.givenUp -> existing
                nowMs < existing.firstFailedAt -> FailedKeysHash(firstFailedAt = nowMs)
                nowMs - existing.firstFailedAt >= barMs -> existing.copy(givenUp = true)
                else -> existing
            }
        }
    }

    /** Drops [hashes] from [swarmPubKeyHex]'s record, given up or not. */
    fun forget(swarmPubKeyHex: String, hashes: Set<String>) = update(swarmPubKeyHex) {
        it.keys.removeAll(hashes)
    }

    /** Keeps only [hashes] in [swarmPubKeyHex]'s record. */
    fun retainOnly(swarmPubKeyHex: String, hashes: Set<String>) = update(swarmPubKeyHex) {
        it.keys.retainAll(hashes)
    }

    /** Drops every swarm [keep] rejects. */
    fun retainSwarms(keep: (swarmPubKeyHex: String) -> Boolean) = synchronized(lock) {
        val stored = read()
        val kept = stored.filterKeys(keep)
        if (kept.size != stored.size) write(kept)
    }

    private fun update(swarmPubKeyHex: String, change: (MutableMap<String, FailedKeysHash>) -> Unit) =
        synchronized(lock) {
            val stored = read()
            val before = stored[swarmPubKeyHex].orEmpty()
            val after = before.toMutableMap().also(change)
            if (after == before) return@synchronized

            write(if (after.isEmpty()) stored - swarmPubKeyHex else stored + (swarmPubKeyHex to after))
        }

    private fun read(): Map<String, Map<String, FailedKeysHash>> = prefs[KEY].orEmpty()

    private fun write(value: Map<String, Map<String, FailedKeysHash>>) {
        if (value.isEmpty()) prefs.remove(KEY) else prefs[KEY] = value
    }

    @Serializable
    data class FailedKeysHash(val firstFailedAt: Long, val givenUp: Boolean = false)

    private companion object {
        val KEY = PreferenceKey.json<Map<String, Map<String, FailedKeysHash>>>("config_recovery_keys_backfill_failures")
    }
}
