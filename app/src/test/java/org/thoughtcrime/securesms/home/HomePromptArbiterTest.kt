package org.thoughtcrime.securesms.home

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verifyBlocking
import org.mockito.verification.VerificationMode
import org.session.libsession.network.SnodeClock
import org.session.libsession.utilities.TextSecurePreferences
import org.thoughtcrime.securesms.home.HomePromptArbiter.Decision
import org.thoughtcrime.securesms.home.HomeViewModel.DialogsState
import org.thoughtcrime.securesms.home.HomeViewModel.PinProCTA
import org.thoughtcrime.securesms.home.HomeViewModel.StartConversationSheetData
import org.thoughtcrime.securesms.home.HomePromptArbiter.Prompt
import org.thoughtcrime.securesms.links.LinkType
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
        fixture.closePrompt()
        assertNull(fixture.decide())

        assertEquals(Decision.ShowAnnouncement, fixture.startVisit())
    }

    @Test
    fun `the Pro CTA takes the visit before the donation CTA, which shows on the next visit`() = runTest {
        val fixture = Fixture(status = expiredAgo(5.days), donationDue = true)

        assertEquals(Decision.ShowProCTA(ProExpiryCTAManager.CTA.Expired), fixture.startVisit())
        assertNull(fixture.decide())

        fixture.ctaManager.onExpiredCTADismissed()
        fixture.closePrompt()
        assertNull(fixture.decide())

        assertEquals(Decision.ShowDonationCTA, fixture.startVisit())
    }

    @Test
    fun `the announcement takes the visit before the donation CTA, which waits for the next foreground`() = runTest {
        val fixture = Fixture(announcementDue = true, donationDue = true)

        assertEquals(Decision.ShowAnnouncement, fixture.startVisit())
        assertNull(fixture.decide())

        fixture.announcementDue = false
        fixture.closePrompt()
        assertNull(fixture.decide())
        assertNull(fixture.startVisit())

        fixture.arbiter.onForegroundEnded()
        assertEquals(Decision.ShowDonationCTA, fixture.startVisit())
    }

    @Test
    fun `an announcement still open on returning to the foreground counts for that foreground`() = runTest {
        val fixture = Fixture(announcementDue = true, donationDue = true)

        assertEquals(Decision.ShowAnnouncement, fixture.startVisit())

        fixture.arbiter.onForegroundEnded()
        assertNull(fixture.startVisit(openPrompt = Prompt.ANNOUNCEMENT))

        fixture.announcementDue = false
        fixture.closePrompt()
        assertNull(fixture.startVisit())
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
    fun `a Pro CTA that falls due while the announcement is open shows on the same visit once it closes`() = runTest {
        val fixture = Fixture(status = expiringIn(30.days), announcementDue = true)

        assertEquals(Decision.ShowAnnouncement, fixture.startVisit())

        fixture.status = expiringIn(3.days)
        assertNull(fixture.decide())

        fixture.closePrompt()
        assertEquals(Decision.ShowProCTA(EXPIRING_CTA), fixture.decide())
    }

    @Test
    fun `a Pro CTA that falls due while the donation CTA is open shows once it closes on a later visit`() = runTest {
        val fixture = Fixture(status = expiringIn(30.days), donationDue = true)

        assertEquals(Decision.ShowDonationCTA, fixture.startVisit())

        fixture.status = expiringIn(3.days)
        assertNull(fixture.decide())

        // Home was paused and resumed with the donation CTA still open.
        assertNull(fixture.startVisit(openPrompt = Prompt.DONATION_CTA))

        fixture.closePrompt()
        assertEquals(Decision.ShowProCTA(EXPIRING_CTA), fixture.decide())
    }

    @Test
    fun `a Pro CTA does not open over a link dialog and shows once it closes`() = runTest {
        val fixture = Fixture(status = expiringIn(3.days))

        fixture.showDialogs(DialogsState(urlDialog = LINK_DIALOG))
        assertNull(fixture.startVisit())

        fixture.showDialogs(DialogsState())
        assertEquals(Decision.ShowProCTA(EXPIRING_CTA), fixture.decide())
    }

    @Test
    fun `a Pro CTA held while the start conversation sheet is open shows once it closes`() = runTest {
        val fixture = Fixture(status = expiringIn(3.days))

        fixture.showDialogs(DialogsState(showStartConversationSheet = START_CONVERSATION_SHEET))
        assertNull(fixture.startVisit())

        fixture.showDialogs(DialogsState())
        assertEquals(Decision.ShowProCTA(EXPIRING_CTA), fixture.decide())
    }

    @Test
    fun `a dialog the user opened holds the announcement back without taking the visit`() = runTest {
        val fixture = Fixture(announcementDue = true)

        fixture.showDialogs(DialogsState(showStartConversationSheet = START_CONVERSATION_SHEET))
        assertNull(fixture.startVisit())

        fixture.showDialogs(DialogsState())
        assertEquals(Decision.ShowAnnouncement, fixture.decide())
    }

    @Test
    fun `the lower prompts still wait for the next visit once the prompt that took the visit closes`() = runTest {
        val fixture = Fixture(status = expiringIn(3.days), donationDue = true)

        assertEquals(Decision.ShowProCTA(EXPIRING_CTA), fixture.startVisit())

        fixture.ctaManager.onExpiringCTADismissed()
        fixture.closePrompt()
        assertNull(fixture.decide())

        assertEquals(Decision.ShowDonationCTA, fixture.startVisit())
    }

    @Test
    fun `a Pro CTA that falls due while the review flow runs shows once the flow has finished`() = runTest {
        val fixture = Fixture(status = expiringIn(30.days), reviewDue = true)
        val reviewFlowFinished = CompletableDeferred<Unit>()
        fixture.reviewFlowFinished = reviewFlowFinished

        assertNull(fixture.startVisit())
        val review = launch { assertTrue(fixture.arbiter.requestReviewIfDue()) }
        runCurrent()
        fixture.verifyReviewRequested(times(1))

        fixture.status = expiringIn(3.days)
        assertNull(fixture.decide())

        reviewFlowFinished.complete(Unit)
        review.join()
        assertEquals(Decision.ShowProCTA(EXPIRING_CTA), fixture.decide())
    }

    @Test
    fun `the review is not requested while a link dialog is open`() = runTest {
        val fixture = Fixture(reviewDue = true)

        fixture.showDialogs(DialogsState(urlDialog = LINK_DIALOG))
        assertNull(fixture.startVisit())

        assertFalse(fixture.arbiter.requestReviewIfDue())
        fixture.verifyReviewRequested(never())
    }

    @Test
    fun `the review is not requested while a dialog the user opened is open`() = runTest {
        val fixture = Fixture(reviewDue = true)

        fixture.showDialogs(
            DialogsState(pinCTA = PinProCTA(overTheLimit = true, proSubscription = ProStatus.NeverSubscribed))
        )
        assertNull(fixture.startVisit())

        assertFalse(fixture.arbiter.requestReviewIfDue())
        fixture.verifyReviewRequested(never())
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

        /** While set and not complete, the store's review flow is still running. */
        var reviewFlowFinished: CompletableDeferred<Unit>? = null

        val reviewManager = mock<InAppReviewManager> {
            onBlocking { claimRequest() } doAnswer { reviewDue }
            onBlocking { requestReviewFlow() } doSuspendableAnswer { reviewFlowFinished?.await() ?: Unit }
        }

        val arbiter = HomePromptArbiter(
            proExpiryCTAManager = ctaManager,
            interfoldAnnouncementManager = announcementManager,
            donationManager = donationManager,
            inAppReviewManager = reviewManager,
            snodeClock = snodeClock,
        )

        suspend fun startVisit(openPrompt: Prompt? = null): Decision? {
            arbiter.onVisitEnded()
            arbiter.onVisitStarted(openPrompt)
            return arbiter.decide(subscription())
        }

        suspend fun decide(): Decision? = arbiter.decide(subscription())

        /** Closes whichever of Home's prompts is open, as Home reports it. */
        fun closePrompt() {
            showDialogs(DialogsState())
        }

        /** Reports Home's dialogs to the arbiter as Home does. */
        fun showDialogs(dialogs: DialogsState) {
            arbiter.onPromptOpenChanged(dialogs.isAnyDialogOpen())
        }

        fun verifyReviewRequested(mode: VerificationMode) {
            verifyBlocking(reviewManager, mode) { requestReviewFlow() }
        }

        fun subscription() = ProDataState(type = status, showProBadge = false, refreshState = refreshState)
    }

    private companion object {
        /** The network time the Pro CTA windows are measured against in these tests. */
        val PRO_NOW: Instant = Instant.parse("2026-12-15T00:00:00Z")

        val EXPIRING_CTA = ProExpiryCTAManager.CTA.Expiring(PRO_NOW.plusMillis(3.days.inWholeMilliseconds))

        val LINK_DIALOG = LinkType.GenericLink("https://example.org")

        val START_CONVERSATION_SHEET = StartConversationSheetData(accountId = "05" + "0".repeat(64))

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
