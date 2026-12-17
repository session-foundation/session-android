package org.thoughtcrime.securesms.home

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verifyBlocking
import org.mockito.verification.VerificationMode
import org.session.libsession.network.SnodeClock
import org.session.libsession.utilities.TextSecurePreferences
import org.thoughtcrime.securesms.home.HomePromptArbiter.Decision
import org.thoughtcrime.securesms.home.HomePromptArbiter.Prompt
import org.thoughtcrime.securesms.pro.ProDataState
import org.thoughtcrime.securesms.pro.ProExpiryCTAManager
import org.thoughtcrime.securesms.pro.ProStatus
import org.thoughtcrime.securesms.pro.ProStatusManager
import org.thoughtcrime.securesms.pro.previewAppleMetaData
import org.thoughtcrime.securesms.pro.subscription.ProSubscriptionDuration
import org.thoughtcrime.securesms.reviews.InAppReviewManager
import org.thoughtcrime.securesms.util.DonationManager
import org.thoughtcrime.securesms.util.InMemoryPreferenceStorage
import org.thoughtcrime.securesms.util.InterfoldAnnouncementManager
import org.thoughtcrime.securesms.util.MockLoggingRule
import org.thoughtcrime.securesms.util.State
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

@RunWith(JUnit4::class)
class HomePromptArbiterTest {
    @get:Rule
    val mockLoggingRule = MockLoggingRule()

    @Test
    fun `the Pro CTA takes the visit before the announcement, which shows on the next visit`() = runTest {
        val fixture = Fixture(status = expiringIn(3.days), announcementDue = true)

        assertEquals(Decision.ShowProCTA(EXPIRING_CTA), fixture.startVisit())
        assertNull(fixture.decide())

        fixture.ctaManager.onExpiringCTADismissed()
        assertNull(fixture.decide())

        assertEquals(Decision.ShowAnnouncement, fixture.startVisit())
    }

    @Test
    fun `the Pro CTA takes the visit before the donation CTA, which shows on the next visit`() = runTest {
        val fixture = Fixture(status = expiredAgo(5.days), donationDue = true)

        assertEquals(Decision.ShowProCTA(ProExpiryCTAManager.CTA.Expired), fixture.startVisit())
        assertNull(fixture.decide())

        fixture.ctaManager.onExpiredCTADismissed()
        assertNull(fixture.decide())

        assertEquals(Decision.ShowDonationCTA, fixture.startVisit())
    }

    @Test
    fun `the announcement takes the visit before the donation CTA, which waits for a later launch`() = runTest {
        val fixture = Fixture(announcementDue = true, donationDue = true)

        assertEquals(Decision.ShowAnnouncement, fixture.startVisit())
        assertNull(fixture.decide())

        fixture.announcementDue = false
        assertNull(fixture.startVisit())

        val nextLaunch = fixture.nextLaunch()
        assertEquals(Decision.ShowDonationCTA, nextLaunch.startVisit())
    }

    @Test
    fun `the review is not requested on a visit the Pro CTA took`() = runTest {
        val fixture = Fixture(status = expiringIn(3.days), reviewDue = true)

        assertEquals(Decision.ShowProCTA(EXPIRING_CTA), fixture.startVisit())
        fixture.arbiter.requestReviewIfDue()

        fixture.verifyReviewRequested(never())
    }

    @Test
    fun `the review is not requested on a visit the announcement took`() = runTest {
        val fixture = Fixture(announcementDue = true, reviewDue = true)

        assertEquals(Decision.ShowAnnouncement, fixture.startVisit())
        fixture.arbiter.requestReviewIfDue()

        fixture.verifyReviewRequested(never())
    }

    @Test
    fun `the review is not requested on a visit the donation CTA took`() = runTest {
        val fixture = Fixture(donationDue = true, reviewDue = true)

        assertEquals(Decision.ShowDonationCTA, fixture.startVisit())
        fixture.arbiter.requestReviewIfDue()

        fixture.verifyReviewRequested(never())
    }

    @Test
    fun `the review is requested on a visit no other prompt took`() = runTest {
        val fixture = Fixture(reviewDue = true)

        assertNull(fixture.startVisit())
        fixture.arbiter.requestReviewIfDue()

        fixture.verifyReviewRequested(times(1))
    }

    @Test
    fun `nothing lower takes the visit while a Pro CTA could still become due`() = runTest {
        val fixture = Fixture(
            status = expiringIn(3.days),
            refreshState = State.Loading,
            configSaysCTACouldFire = true,
            announcementDue = true,
            donationDue = true,
            reviewDue = true,
        )

        assertNull(fixture.startVisit())
        fixture.arbiter.requestReviewIfDue()

        fixture.verifyReviewRequested(never())
    }

    @Test
    fun `an unconfirmed status does not hold the visit when both CTAs were closed this cycle`() = runTest {
        val fixture = Fixture(
            status = ProStatus.Active.FromLocalState,
            refreshState = State.Loading,
            configSaysCTACouldFire = true,
            hasSeenExpiring = true,
            hasSeenExpired = true,
            announcementDue = true,
        )

        assertEquals(Decision.ShowAnnouncement, fixture.startVisit())
    }

    @Test
    fun `an unconfirmed status still holds the visit while one CTA it could bring is not closed`() = runTest {
        val fixture = Fixture(
            status = ProStatus.Active.FromLocalState,
            refreshState = State.Loading,
            configSaysCTACouldFire = true,
            hasSeenExpiring = true,
            announcementDue = true,
            reviewDue = true,
        )

        assertNull(fixture.startVisit())
        fixture.arbiter.requestReviewIfDue()

        fixture.verifyReviewRequested(never())
    }

    @Test
    fun `a Pro CTA confirmed later on the visit takes it`() = runTest {
        val fixture = Fixture(
            status = expiringIn(3.days),
            refreshState = State.Loading,
            configSaysCTACouldFire = true,
            announcementDue = true,
        )

        assertNull(fixture.startVisit())

        fixture.refreshState = State.Success(Unit)
        assertEquals(Decision.ShowProCTA(EXPIRING_CTA), fixture.decide())
    }

    @Test
    fun `when the confirmed status brings no Pro CTA the announcement waits for the next visit`() = runTest {
        val fixture = Fixture(
            status = expiringIn(3.days),
            refreshState = State.Loading,
            configSaysCTACouldFire = true,
            announcementDue = true,
        )

        assertNull(fixture.startVisit())

        fixture.status = expiringIn(30.days)
        fixture.refreshState = State.Success(Unit)
        assertNull(fixture.decide())

        assertEquals(Decision.ShowAnnouncement, fixture.startVisit())
    }

    @Test
    fun `a Pro CTA that falls due while the announcement is open waits until it has closed`() = runTest {
        val fixture = Fixture(status = expiringIn(30.days), announcementDue = true)

        assertEquals(Decision.ShowAnnouncement, fixture.startVisit())

        fixture.status = expiringIn(3.days)
        assertNull(fixture.decide())

        // Home was paused and resumed with the announcement still open.
        assertNull(fixture.startVisit(openPrompt = Prompt.ANNOUNCEMENT))

        assertEquals(Decision.ShowProCTA(EXPIRING_CTA), fixture.startVisit())
    }

    @Test
    fun `a Pro CTA that falls due after the review was requested waits for the next visit`() = runTest {
        val fixture = Fixture(status = expiringIn(30.days), reviewDue = true)

        assertNull(fixture.startVisit())
        fixture.arbiter.requestReviewIfDue()
        fixture.verifyReviewRequested(times(1))

        fixture.status = expiringIn(3.days)
        assertNull(fixture.decide())

        assertEquals(Decision.ShowProCTA(EXPIRING_CTA), fixture.startVisit())
    }

    @Test
    fun `nothing is shown while Home is not visible`() = runTest {
        val fixture = Fixture(status = expiringIn(3.days), announcementDue = true, reviewDue = true)

        assertNull(fixture.decide())

        fixture.arbiter.onVisitStarted(openPrompt = null)
        fixture.arbiter.onVisitEnded()
        assertNull(fixture.decide())
        fixture.arbiter.requestReviewIfDue()

        fixture.verifyReviewRequested(never())
    }

    @Test
    fun `with Pro off the announcement shows as before`() = runTest {
        // With Pro off no status is fetched, so the status stays unconfirmed, and neither it nor
        // config holds the other prompts back.
        val fixture = Fixture(
            status = expiringIn(3.days),
            refreshState = State.Loading,
            configSaysCTACouldFire = true,
            postPro = false,
            announcementDue = true,
        )

        assertEquals(Decision.ShowAnnouncement, fixture.startVisit())
    }

    @Test
    fun `with Pro off the donation CTA shows as before`() = runTest {
        val fixture = Fixture(
            status = expiringIn(3.days),
            refreshState = State.Loading,
            configSaysCTACouldFire = true,
            postPro = false,
            donationDue = true,
        )

        assertEquals(Decision.ShowDonationCTA, fixture.startVisit())
    }

    @Test
    fun `with Pro off the review is requested as before`() = runTest {
        val fixture = Fixture(
            status = expiringIn(3.days),
            refreshState = State.Loading,
            configSaysCTACouldFire = true,
            postPro = false,
            reviewDue = true,
        )

        assertNull(fixture.startVisit())
        fixture.arbiter.requestReviewIfDue()

        fixture.verifyReviewRequested(times(1))
    }

    private class Fixture(
        var status: ProStatus = ProStatus.NeverSubscribed,
        var refreshState: State<Unit> = State.Success(Unit),
        var configSaysCTACouldFire: Boolean = false,
        var postPro: Boolean = true,
        var announcementDue: Boolean = false,
        var donationDue: Boolean = false,
        var reviewDue: Boolean = false,
        private var hasSeenExpiring: Boolean = false,
        private var hasSeenExpired: Boolean = false,
    ) {
        private val proStatusManager = mock<ProStatusManager> {
            on { isPostPro() } doAnswer { postPro }
            on { homeCTAsConfigCouldFire() } doAnswer {
                if (configSaysCTACouldFire) ProExpiryCTAManager.Kind.entries.toSet() else emptySet()
            }
        }

        private val prefs = mock<TextSecurePreferences> {
            on { hasSeenProExpiring() } doAnswer { hasSeenExpiring }
            on { setHasSeenProExpiring() } doAnswer { hasSeenExpiring = true; Unit }
            on { hasSeenProExpired() } doAnswer { hasSeenExpired }
            on { setHasSeenProExpired() } doAnswer { hasSeenExpired = true; Unit }
        }

        private val snodeClock = mock<SnodeClock> {
            on { currentTime() } doReturn PRO_NOW
        }

        val ctaManager = ProExpiryCTAManager(proStatusManager, prefs, InMemoryPreferenceStorage(), snodeClock)

        private val announcementManager = mock<InterfoldAnnouncementManager> {
            on { shouldShowAnnouncement() } doAnswer { announcementDue }
        }

        private val donationManager = mock<DonationManager> {
            on { shouldShowDonationCTA() } doAnswer { donationDue }
        }

        val reviewManager = mock<InAppReviewManager> {
            onBlocking { claimRequest() } doAnswer { reviewDue }
        }

        val arbiter = newArbiter()

        private fun newArbiter() = HomePromptArbiter(
            proExpiryCTAManager = ctaManager,
            interfoldAnnouncementManager = announcementManager,
            donationManager = donationManager,
            inAppReviewManager = reviewManager,
            snodeClock = snodeClock,
        )

        /** Returns an arbiter for a new launch, with the same stored state as this one. */
        fun nextLaunch(): Launch = Launch(newArbiter())

        suspend fun startVisit(openPrompt: Prompt? = null): Decision? = Launch(arbiter).startVisit(openPrompt)

        suspend fun decide(): Decision? = arbiter.decide(subscription())

        fun verifyReviewRequested(mode: VerificationMode) {
            verifyBlocking(reviewManager, mode) { requestReviewFlow() }
        }

        fun subscription() = ProDataState(type = status, showProBadge = false, refreshState = refreshState)

        inner class Launch(private val arbiter: HomePromptArbiter) {
            suspend fun startVisit(openPrompt: Prompt? = null): Decision? {
                arbiter.onVisitEnded()
                arbiter.onVisitStarted(openPrompt)
                return arbiter.decide(subscription())
            }
        }
    }

    private companion object {
        /** The network time the Pro CTA windows are measured against in these tests. */
        val PRO_NOW: Instant = Instant.parse("2026-12-15T00:00:00Z")

        val EXPIRING_CTA = ProExpiryCTAManager.CTA.Expiring(PRO_NOW.plusMillis(3.days.inWholeMilliseconds))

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
