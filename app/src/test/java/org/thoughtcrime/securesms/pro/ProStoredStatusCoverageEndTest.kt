package org.thoughtcrime.securesms.pro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.thoughtcrime.securesms.pro.ProStatusManager.Companion.withConfigCoverageEnd
import org.thoughtcrime.securesms.pro.subscription.ProSubscriptionDuration
import java.time.Duration
import java.time.Instant

/**
 * A stored status response judged against the coverage end in config, `E + G`, so that an active
 * snapshot past coverage end shows expired, and an expired one before it shows active, as the
 * config-only status does.
 */
class ProStoredStatusCoverageEndTest {

    private val now: Instant = Instant.parse("2026-12-15T00:00:00Z")
    private val grace: Duration = Duration.ofDays(3)

    private fun active(renewingAt: Instant) = ProStatus.Active.AutoRenewing(
        renewingAt = renewingAt,
        duration = ProSubscriptionDuration.ONE_MONTH.period,
        providerData = previewAppleMetaData,
        quickRefundExpiry = null,
        refundInProgress = false,
        inGracePeriod = false,
    )

    @Test
    fun `an active response inside coverage stays active`() {
        val status = active(now.plus(Duration.ofDays(10)))

        assertSame(
            status,
            withConfigCoverageEnd(status, accessExpiry = now.plus(Duration.ofDays(10)), gracePeriod = grace, now = now)
        )
    }

    @Test
    fun `an active response inside the grace period stays active`() {
        val status = active(now.minus(Duration.ofDays(1)))

        assertSame(
            status,
            withConfigCoverageEnd(status, accessExpiry = now.minus(Duration.ofDays(1)), gracePeriod = grace, now = now)
        )
    }

    @Test
    fun `an active response past the coverage end in config shows expired with config's dates`() {
        val accessExpiry = now.minus(Duration.ofDays(5))

        assertEquals(
            ProStatus.Expired.WithPlan(
                expiredAt = accessExpiry,
                gracePeriod = grace,
                providerData = previewAppleMetaData,
            ),
            withConfigCoverageEnd(active(accessExpiry), accessExpiry = accessExpiry, gracePeriod = grace, now = now)
        )
    }

    @Test
    fun `coverage ends exactly at E plus G`() {
        val accessExpiry = now.minus(grace)

        assertEquals(
            ProStatus.Expired.WithPlan(expiredAt = accessExpiry, gracePeriod = grace, providerData = previewAppleMetaData),
            withConfigCoverageEnd(active(accessExpiry), accessExpiry = accessExpiry, gracePeriod = grace, now = now)
        )
    }

    @Test
    fun `a renewal in config since the stored response keeps it active`() {
        // The stored response's own date has passed, but another device has since written a later one.
        val status = active(now.minus(Duration.ofDays(20)))

        assertSame(
            status,
            withConfigCoverageEnd(status, accessExpiry = now.plus(Duration.ofDays(10)), gracePeriod = grace, now = now)
        )
    }

    @Test
    fun `without an access expiry in config the response stands`() {
        val status = active(now.minus(Duration.ofDays(20)))

        assertSame(status, withConfigCoverageEnd(status, accessExpiry = null, gracePeriod = grace, now = now))
    }

    @Test
    fun `statuses that agree with config's coverage end are left alone`() {
        val past = now.minus(Duration.ofDays(20))

        listOf(ProStatus.NeverSubscribed, ProStatus.Active.FromLocalState, previewExpiredApple).forEach { status ->
            assertSame(status, withConfigCoverageEnd(status, accessExpiry = past, gracePeriod = grace, now = now))
        }
    }

    @Test
    fun `an expired response with a later coverage end in config shows active`() {
        assertEquals(
            ProStatus.Active.FromLocalState,
            withConfigCoverageEnd(previewExpiredApple, accessExpiry = now.plus(Duration.ofDays(10)), gracePeriod = grace, now = now)
        )
    }

    @Test
    fun `an expired response inside config's grace period shows active`() {
        assertEquals(
            ProStatus.Active.FromLocalState,
            withConfigCoverageEnd(
                ProStatus.Expired.FromLocalState,
                accessExpiry = now.minus(Duration.ofDays(1)),
                gracePeriod = grace,
                now = now,
            )
        )
    }

    @Test
    fun `an expired response at config's coverage end stays expired`() {
        assertSame(
            previewExpiredApple,
            withConfigCoverageEnd(previewExpiredApple, accessExpiry = now.minus(grace), gracePeriod = grace, now = now)
        )
    }

    @Test
    fun `an expired response without an access expiry in config stands`() {
        assertSame(previewExpiredApple, withConfigCoverageEnd(previewExpiredApple, accessExpiry = null, gracePeriod = grace, now = now))
    }
}
