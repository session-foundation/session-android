package org.thoughtcrime.securesms.pro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.session.libsession.network.SnodeClock
import org.session.libsession.utilities.TextSecurePreferences
import org.thoughtcrime.securesms.pro.subscription.ProSubscriptionDuration
import org.thoughtcrime.securesms.util.InMemoryPreferenceStorage
import org.thoughtcrime.securesms.util.MockLoggingRule
import org.thoughtcrime.securesms.util.State
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

@RunWith(JUnit4::class)
class ProExpiryCTAManagerTest {
    @get:Rule
    val mockLoggingRule = MockLoggingRule()

    @Test
    fun `an auto-renewing plan clears both latches`() {
        val fixture = Fixture(seenExpiring = true, seenExpired = true)

        fixture.manager.rearmForStatus(autoRenewing())

        assertEquals(false to false, fixture.latches())
    }

    @Test
    fun `an Expiring plan clears only the Expired latch`() {
        val fixture = Fixture(seenExpiring = true, seenExpired = true)

        fixture.manager.rearmForStatus(expiringIn(3.days))

        assertEquals(true to false, fixture.latches())
    }

    @Test
    fun `a closed Expiring CTA is not shown again while the same plan is Expiring`() {
        val fixture = Fixture()
        val status = expiringIn(3.days)
        assertEquals(ProExpiryCTAManager.CTA.Expiring(PRO_NOW.plusMillis(3.days.inWholeMilliseconds)), fixture.dueCTA(status))
        fixture.manager.onExpiringCTADismissed()

        // Home passes every status it receives through rearmForStatus, so it runs more than once.
        repeat(2) { fixture.manager.rearmForStatus(status) }

        assertNull(fixture.dueCTA(status))
    }

    @Test
    fun `an Active status from local state clears only the Expired latch`() {
        val fixture = Fixture(seenExpiring = true, seenExpired = true)

        fixture.manager.rearmForStatus(ProStatus.Active.FromLocalState)

        assertEquals(true to false, fixture.latches())
    }

    @Test
    fun `an Expired status clears only the Expiring latch`() {
        val fixture = Fixture(seenExpiring = true, seenExpired = true)

        fixture.manager.rearmForStatus(expiredAgo(5.days))

        assertEquals(false to true, fixture.latches())
    }

    @Test
    fun `a non-renewing plan bought after an expiry gets the Expiring CTA again`() {
        val fixture = Fixture(seenExpiring = true)

        fixture.manager.rearmForStatus(expiredAgo(5.days))
        fixture.manager.onExpiredCTADismissed()
        val renewed = expiringIn(3.days)
        fixture.manager.rearmForStatus(renewed)

        assertEquals(ProExpiryCTAManager.CTA.Expiring(PRO_NOW.plusMillis(3.days.inWholeMilliseconds)), fixture.dueCTA(renewed))
        assertEquals(false to false, fixture.latches())
    }

    @Test
    fun `never subscribed clears nothing`() {
        val fixture = Fixture(seenExpiring = true, seenExpired = true)

        fixture.manager.rearmForStatus(ProStatus.NeverSubscribed)

        assertEquals(true to true, fixture.latches())
    }

    private class Fixture(
        var seenExpiring: Boolean = false,
        var seenExpired: Boolean = false,
    ) {
        private val prefs = mock<TextSecurePreferences> {
            on { hasSeenProExpiring() } doAnswer { seenExpiring }
            on { setHasSeenProExpiring() } doAnswer { seenExpiring = true; Unit }
            on { clearHasSeenProExpiring() } doAnswer { seenExpiring = false; Unit }
            on { hasSeenProExpired() } doAnswer { seenExpired }
            on { setHasSeenProExpired() } doAnswer { seenExpired = true; Unit }
            on { clearHasSeenProExpired() } doAnswer { seenExpired = false; Unit }
        }

        private val snodeClock = mock<SnodeClock> {
            on { currentTime() } doReturn PRO_NOW
        }

        val manager = ProExpiryCTAManager(mock(), prefs, InMemoryPreferenceStorage(), snodeClock)

        fun latches() = seenExpiring to seenExpired

        fun dueCTA(status: ProStatus) = manager.dueCTA(
            ProDataState(type = status, showProBadge = false, refreshState = State.Success(Unit)),
            PRO_NOW,
        )
    }

    private companion object {
        val PRO_NOW: Instant = Instant.parse("2026-12-15T00:00:00Z")

        fun autoRenewing(): ProStatus = ProStatus.Active.AutoRenewing(
            renewingAt = PRO_NOW.plusMillis(20.days.inWholeMilliseconds),
            duration = ProSubscriptionDuration.ONE_MONTH.period,
            providerData = previewAppleMetaData,
            quickRefundExpiry = null,
            refundInProgress = false,
            inGracePeriod = false,
        )

        fun expiringIn(duration: Duration): ProStatus = ProStatus.Active.Expiring(
            renewingAt = PRO_NOW.plusMillis(duration.inWholeMilliseconds),
            duration = ProSubscriptionDuration.ONE_MONTH.period,
            providerData = previewAppleMetaData,
            quickRefundExpiry = null,
            refundInProgress = false,
        )

        fun expiredAgo(duration: Duration): ProStatus = ProStatus.Expired.WithPlan(
            expiredAt = PRO_NOW.minusMillis(duration.inWholeMilliseconds),
            gracePeriod = java.time.Duration.ZERO,
            providerData = previewAppleMetaData,
        )
    }
}
