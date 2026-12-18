package org.thoughtcrime.securesms.pro

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.thoughtcrime.securesms.pro.ProRefreshWindows.LAUNCH_PURCHASE_CLAIM_MIN_INTERVAL
import org.thoughtcrime.securesms.pro.ProStatusManager.Companion.launchPurchaseClaimDue
import java.time.Duration
import java.time.Instant

/**
 * The interval that limits redemptions started for a store purchase found at launch.
 *
 * Scope: the interval decision only. Querying Play, matching the account and reading coverage from
 * config need the billing client and libsession, and are not covered here.
 */
class ProLaunchPurchaseClaimTest {

    private val now: Instant = Instant.parse("2026-12-15T00:00:00Z")

    @Test
    fun `a first claim is due`() {
        assertTrue(launchPurchaseClaimDue(lastClaimAt = null, now = now))
    }

    @Test
    fun `a claim inside the interval is not due`() {
        // This is what keeps a purchase the backend never accepts from costing a proof request per launch.
        val recent = now.minus(LAUNCH_PURCHASE_CLAIM_MIN_INTERVAL.dividedBy(2))
        assertFalse(launchPurchaseClaimDue(lastClaimAt = recent, now = now))
        assertFalse(launchPurchaseClaimDue(lastClaimAt = now, now = now))
    }

    @Test
    fun `a claim exactly the interval ago is due`() {
        assertTrue(launchPurchaseClaimDue(lastClaimAt = now.minus(LAUNCH_PURCHASE_CLAIM_MIN_INTERVAL), now = now))
    }

    @Test
    fun `a claim older than the interval is due`() {
        val old = now.minus(LAUNCH_PURCHASE_CLAIM_MIN_INTERVAL).minus(Duration.ofMinutes(1))
        assertTrue(launchPurchaseClaimDue(lastClaimAt = old, now = now))
    }

    @Test
    fun `a claim stamped in the future is due`() {
        // A clock that moved backwards must not block claims until it catches up.
        assertTrue(launchPurchaseClaimDue(lastClaimAt = now.plus(Duration.ofDays(3)), now = now))
    }
}
