package org.thoughtcrime.securesms.pro

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.thoughtcrime.securesms.pro.db.ProDatabase
import java.time.Instant

/**
 * [ProDatabase.isRevokedAt], the verdict a received message's proof gets from the revocation list at the
 * message's sent time.
 */
class ProRevokedAtSentTimeTest {

    private val effectiveTs = 1_800_000_000L
    private val effective: Instant = Instant.ofEpochSecond(effectiveTs)

    @Test
    fun `an unlisted tag is never revoked`() {
        assertFalse(ProDatabase.isRevokedAt(effectiveTs = null, at = effective.plusSeconds(86_400)))
    }

    @Test
    fun `a message sent before the effective time keeps its proof`() {
        assertFalse(ProDatabase.isRevokedAt(effectiveTs, effective.minusSeconds(1)))
    }

    @Test
    fun `a message sent in the millisecond before the effective second keeps its proof`() {
        assertFalse(ProDatabase.isRevokedAt(effectiveTs, effective.minusMillis(1)))
    }

    @Test
    fun `a message sent at the effective time is revoked`() {
        assertTrue(ProDatabase.isRevokedAt(effectiveTs, effective))
    }

    @Test
    fun `a message sent part-way through the effective second is revoked`() {
        assertTrue(ProDatabase.isRevokedAt(effectiveTs, effective.plusMillis(999)))
    }

    @Test
    fun `a message sent after the effective time is revoked`() {
        assertTrue(ProDatabase.isRevokedAt(effectiveTs, effective.plusSeconds(3_600)))
    }
}
