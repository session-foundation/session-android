package org.thoughtcrime.securesms.pro

import org.junit.Assert.assertEquals
import org.junit.Test
import org.thoughtcrime.securesms.pro.ProStatusManager.Companion.seededDisplayStatus
import java.time.Duration
import java.time.Instant

/**
 * The plan state implied by synced config alone, as a pure function of (coverage end, proof expiry, now).
 * Coverage end is the access expiry plus the grace period, `E + G`; the caller adds them.
 *
 * Scope: the ordering and the four outcomes. Reading config and choosing to seed at all are the caller's.
 *
 * The ordering is the point of these tests. It is the same on iOS and Desktop, so a change here is a
 * cross-client divergence rather than an Android preference, and the case that pins it is a valid proof
 * under a past coverage end: proof-first collapses that into active and the state stops being
 * expressible.
 */
class ProSeededDisplayStatusTest {

    private val now: Instant = Instant.parse("2026-08-17T00:00:00Z")

    private fun inDays(days: Long): Instant = now.plus(Duration.ofDays(days))
    private fun daysAgo(days: Long): Instant = now.minus(Duration.ofDays(days))

    // --- coverage end decides whenever an access expiry is present ------------------------------

    @Test
    fun `a future coverage end is active`() {
        assertEquals(
            ProStatus.Active.FromLocalState,
            seededDisplayStatus(coverageEnd = inDays(30), proofExpiry = null, now = now)
        )
    }

    @Test
    fun `a past coverage end is expired`() {
        assertEquals(
            ProStatus.Expired.FromLocalState,
            seededDisplayStatus(coverageEnd = daysAgo(1), proofExpiry = null, now = now)
        )
    }

    @Test
    fun `a coverage end with no proof is not never-subscribed`() {
        // The restored-device case: config carried the plan before the credential. Answering
        // NeverSubscribed here is what put "Upgrade Session" in front of a paying subscriber.
        val seeded = seededDisplayStatus(coverageEnd = inDays(30), proofExpiry = null, now = now)
        assertEquals(ProStatus.Active.FromLocalState, seeded)
    }

    // --- the overhang, which only this ordering can express -------------------------------------

    @Test
    fun `a valid proof under a past coverage end displays as expired`() {
        // Display expired while access continues until the proof lapses. Consulting the proof first
        // would answer active and the state would be unrepresentable.
        assertEquals(
            ProStatus.Expired.FromLocalState,
            seededDisplayStatus(coverageEnd = daysAgo(1), proofExpiry = inDays(7), now = now)
        )
    }

    @Test
    fun `a future coverage end wins over an expired proof`() {
        // The mirror: the plan is paid up while this device's credential has lapsed between renewals.
        assertEquals(
            ProStatus.Active.FromLocalState,
            seededDisplayStatus(coverageEnd = inDays(30), proofExpiry = daysAgo(1), now = now)
        )
    }

    // --- grace -----------------------------------------------------------------------------------

    @Test
    fun `inside grace, past the payment date but before coverage end, is active`() {
        // An auto-renewing subscriber whose payment is being retried. The backend reports active until
        // E + G, so a seeded status that compared against E alone would show them expired while served.
        val paymentDue = daysAgo(2)
        val coverageEnd = paymentDue.plus(Duration.ofDays(16))
        assertEquals(
            ProStatus.Active.FromLocalState,
            seededDisplayStatus(coverageEnd = coverageEnd, proofExpiry = null, now = now)
        )
    }

    // --- the proof is the fallback --------------------------------------------------------------

    @Test
    fun `a valid proof with no access expiry is active`() {
        assertEquals(
            ProStatus.Active.FromLocalState,
            seededDisplayStatus(coverageEnd = null, proofExpiry = inDays(7), now = now)
        )
    }

    @Test
    fun `an expired proof with no access expiry is expired, not never-subscribed`() {
        // A lapsed credential still evidences a subscription that existed. NeverSubscribed asserts the
        // account never had one, which is a different and stronger claim than the local state supports.
        assertEquals(
            ProStatus.Expired.FromLocalState,
            seededDisplayStatus(coverageEnd = null, proofExpiry = daysAgo(1), now = now)
        )
    }

    // --- neither -------------------------------------------------------------------------------

    @Test
    fun `no access expiry and no proof is never subscribed`() {
        assertEquals(
            ProStatus.NeverSubscribed,
            seededDisplayStatus(coverageEnd = null, proofExpiry = null, now = now)
        )
    }

    @Test
    fun `the boundary is exclusive on both branches`() {
        // An expiry exactly at now is past, not future — the same comparison on both branches so they
        // cannot disagree about the instant they share.
        assertEquals(
            ProStatus.Expired.FromLocalState,
            seededDisplayStatus(coverageEnd = now, proofExpiry = null, now = now)
        )
        assertEquals(
            ProStatus.Expired.FromLocalState,
            seededDisplayStatus(coverageEnd = null, proofExpiry = now, now = now)
        )
    }
}
