package org.thoughtcrime.securesms.reviews

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.plus
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verifyBlocking
import org.session.libsession.network.SnodeClock
import org.session.libsession.utilities.TextSecurePreferences
import org.thoughtcrime.securesms.pro.ProDataState
import org.thoughtcrime.securesms.pro.ProExpiryCTAManager
import org.thoughtcrime.securesms.pro.ProStatus
import org.thoughtcrime.securesms.pro.ProStatusManager
import org.thoughtcrime.securesms.pro.previewAppleMetaData
import org.thoughtcrime.securesms.pro.subscription.ProSubscriptionDuration
import org.thoughtcrime.securesms.util.DonationManager
import org.thoughtcrime.securesms.util.InMemoryPreferenceStorage
import org.thoughtcrime.securesms.util.InterfoldAnnouncementManager
import org.thoughtcrime.securesms.util.MockLoggingRule
import org.thoughtcrime.securesms.util.State
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

@RunWith(JUnit4::class)
class InAppReviewManagerTest {
    @get:Rule
    val mockLoggingRule = MockLoggingRule()

    @Test
    fun `the review flow is requested after 10 sent messages and 7 days installed`() = runTest {
        val fixture = Fixture(sentMessages = { 10 }, installedAgo = 7.days)

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, times(1)) { requestReviewFlow() }
        assertEquals(REQUESTED, fixture.storedState)
    }

    @Test
    fun `nothing is requested after 9 sent messages`() = runTest {
        val fixture = Fixture(sentMessages = { 9 })

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, never()) { requestReviewFlow() }
        assertEquals(null, fixture.storedState)
    }

    @Test
    fun `nothing is requested within 7 days of installing`() = runTest {
        val fixture = Fixture(installedAgo = 7.days - 1.hours)

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, never()) { requestReviewFlow() }
        assertEquals(null, fixture.storedState)
    }

    @Test
    fun `nothing is requested while the donations prompt is due`() = runTest {
        val fixture = Fixture(donationManager = mockDonationManager(isDue = true))

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, never()) { requestReviewFlow() }
        assertEquals(null, fixture.storedState)
    }

    @Test
    fun `nothing is requested within a day of the donations prompt being shown`() = runTest {
        val fixture = Fixture(donationManager = mockDonationManager(wasShownWithinADay = true))

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, never()) { requestReviewFlow() }
        assertEquals(null, fixture.storedState)
    }

    @Test
    fun `nothing is requested while the Interfold announcement is due`() = runTest {
        val announcementManager = announcementManager(now = BEFORE_ANNOUNCEMENT_END)
        val fixture = Fixture(interfoldAnnouncementManager = announcementManager)

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, never()) { requestReviewFlow() }
        assertEquals(null, fixture.storedState)
    }

    @Test
    fun `nothing is requested within a day of the Interfold announcement being closed`() = runTest {
        val announcementManager = announcementManager(now = BEFORE_ANNOUNCEMENT_END)
        announcementManager.onAnnouncementDismissed()
        announcementManager.clock = { BEFORE_ANNOUNCEMENT_END + (1.days - 1.hours).inWholeMilliseconds }
        val fixture = Fixture(interfoldAnnouncementManager = announcementManager)

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, never()) { requestReviewFlow() }
        assertEquals(null, fixture.storedState)
    }

    @Test
    fun `the review flow is requested a day after the Interfold announcement was closed`() = runTest {
        val announcementManager = announcementManager(now = BEFORE_ANNOUNCEMENT_END)
        announcementManager.onAnnouncementDismissed()
        announcementManager.clock = { BEFORE_ANNOUNCEMENT_END + 1.days.inWholeMilliseconds }
        val fixture = Fixture(interfoldAnnouncementManager = announcementManager)

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, times(1)) { requestReviewFlow() }
        assertEquals(REQUESTED, fixture.storedState)
    }

    @Test
    fun `an Interfold announcement that was never shown does not hold back the review after its end time`() = runTest {
        val announcementManager = announcementManager(now = InterfoldAnnouncementManager.END_TIME_MS)
        val fixture = Fixture(interfoldAnnouncementManager = announcementManager)

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, times(1)) { requestReviewFlow() }
        assertEquals(REQUESTED, fixture.storedState)
    }

    @Test
    fun `nothing is requested while the Pro Expiring CTA is due`() = runTest {
        val fixture = Fixture(proExpiryCTAManager = proExpiryCTAManager(status = expiringIn(3.days)))

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, never()) { requestReviewFlow() }
        assertEquals(null, fixture.storedState)
    }

    @Test
    fun `nothing is requested while the Pro Expired CTA is due`() = runTest {
        val fixture = Fixture(proExpiryCTAManager = proExpiryCTAManager(status = expiredAgo(5.days)))

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, never()) { requestReviewFlow() }
        assertEquals(null, fixture.storedState)
    }

    @Test
    fun `nothing is requested while an unconfirmed Pro status could still bring a Pro CTA`() = runTest {
        val ctaManager = proExpiryCTAManager(
            status = expiringIn(3.days),
            refreshState = State.Loading,
            configSaysCTACouldFire = true,
        )
        val fixture = Fixture(proExpiryCTAManager = ctaManager)

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, never()) { requestReviewFlow() }
        assertEquals(null, fixture.storedState)
    }

    @Test
    fun `nothing is requested while an unconfirmed Pro status already calls for a Pro CTA`() = runTest {
        // Config says no CTA could fire, but the unconfirmed status would bring one once confirmed.
        val ctaManager = proExpiryCTAManager(
            status = expiredAgo(5.days),
            refreshState = State.Loading,
            configSaysCTACouldFire = false,
        )
        val fixture = Fixture(proExpiryCTAManager = ctaManager)

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, never()) { requestReviewFlow() }
        assertEquals(null, fixture.storedState)
    }

    @Test
    fun `an unconfirmed Pro status does not hold back the review once both Pro CTAs were closed`() = runTest {
        val ctaManager = proExpiryCTAManager(
            status = ProStatus.Active.FromLocalState,
            refreshState = State.Loading,
            configSaysCTACouldFire = true,
            seenBoth = true,
        )
        val fixture = Fixture(proExpiryCTAManager = ctaManager)

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, times(1)) { requestReviewFlow() }
        assertEquals(REQUESTED, fixture.storedState)
    }

    @Test
    fun `a confirmed Pro status with no Pro CTA due does not hold back the review`() = runTest {
        // Config still says a CTA could fire, but the confirmed status settles that none will.
        val ctaManager = proExpiryCTAManager(status = expiringIn(30.days), configSaysCTACouldFire = true)
        val fixture = Fixture(proExpiryCTAManager = ctaManager)

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, times(1)) { requestReviewFlow() }
        assertEquals(REQUESTED, fixture.storedState)
    }

    @Test
    fun `nothing is requested within a day of a Pro CTA being closed`() = runTest {
        val ctaManager = proExpiryCTAManager(status = expiringIn(3.days))
        ctaManager.clock = { CTA_CLOSED_AT }
        ctaManager.onExpiringCTADismissed()
        ctaManager.clock = { CTA_CLOSED_AT + (1.days - 1.hours).inWholeMilliseconds }
        val fixture = Fixture(proExpiryCTAManager = ctaManager)

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, never()) { requestReviewFlow() }
        assertEquals(null, fixture.storedState)
    }

    @Test
    fun `the review flow is requested a day after a Pro CTA was closed`() = runTest {
        val ctaManager = proExpiryCTAManager(status = expiredAgo(5.days))
        ctaManager.clock = { CTA_CLOSED_AT }
        ctaManager.onExpiredCTADismissed()
        ctaManager.clock = { CTA_CLOSED_AT + 1.days.inWholeMilliseconds }
        val fixture = Fixture(proExpiryCTAManager = ctaManager)

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, times(1)) { requestReviewFlow() }
        assertEquals(REQUESTED, fixture.storedState)
    }

    @Test
    fun `Pro CTAs do not hold back the review when Pro is off`() = runTest {
        // With Pro off no status is fetched, so the status never becomes confirmed and no CTA can open.
        val ctaManager = proExpiryCTAManager(
            status = expiringIn(3.days),
            refreshState = State.Loading,
            configSaysCTACouldFire = true,
            postPro = false,
        )
        val fixture = Fixture(proExpiryCTAManager = ctaManager)

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, times(1)) { requestReviewFlow() }
        assertEquals(REQUESTED, fixture.storedState)
    }

    @Test
    fun `the review flow is requested once the 10th message has been sent`() = runTest {
        var sentMessages = 9
        val fixture = Fixture(sentMessages = { sentMessages })

        fixture.manager.requestReviewIfDue()
        sentMessages = 10
        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, times(1)) { requestReviewFlow() }
    }

    @Test
    fun `the review flow is requested at most once`() = runTest {
        val fixture = Fixture()

        repeat(3) { fixture.manager.requestReviewIfDue() }

        verifyBlocking(fixture.storeReviewManager, times(1)) { requestReviewFlow() }
    }

    @Test
    fun `calls at the same time request the review flow once`() = runTest {
        val fixture = Fixture()

        List(3) { async { fixture.manager.requestReviewIfDue() } }.awaitAll()

        verifyBlocking(fixture.storeReviewManager, times(1)) { requestReviewFlow() }
    }

    @Test
    fun `a failed request is not retried`() = runTest {
        val storeReviewManager = mock<StoreReviewManager> {
            on { supportsReviewFlow } doReturn true
            onBlocking { requestReviewFlow() } doThrow RuntimeException("No activity")
        }
        val fixture = Fixture(storeReviewManager = storeReviewManager)

        fixture.manager.requestReviewIfDue()
        fixture.manager.requestReviewIfDue()

        verifyBlocking(storeReviewManager, times(1)) { requestReviewFlow() }
        assertEquals(REQUESTED, fixture.storedState)
    }

    @Test
    fun `nothing is requested when the store has no review flow`() = runTest {
        val fixture = Fixture(storeReviewManager = mockStoreReviewManager(supportsReviewFlow = false))

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, never()) { requestReviewFlow() }
        assertEquals(null, fixture.storedState)
    }

    @Test
    fun `a request made by an older version is not made again`() = runTest {
        val fixture = Fixture(initialState = REQUESTED)

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, never()) { requestReviewFlow() }
    }

    @Test
    fun `a request put off by an older version is never made`() = runTest {
        val fixture = Fixture(initialState = """{"type":"dismissed_until","until":0}""")

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, never()) { requestReviewFlow() }
    }

    @Test
    fun `a state stored as waiting by an older version still gets the request`() = runTest {
        for (initialState in listOf("""{"type":"waiting"}""", """{"type":"waiting","appUpdated":true}""")) {
            val fixture = Fixture(initialState = initialState)

            fixture.manager.requestReviewIfDue()

            verifyBlocking(fixture.storeReviewManager, times(1)) { requestReviewFlow() }
        }
    }

    @Test
    fun `a request queued by an older version still waits for 10 sent messages`() = runTest {
        var sentMessages = 5
        val fixture = Fixture(
            sentMessages = { sentMessages },
            initialState = """{"type":"showing"}""",
        )

        fixture.manager.requestReviewIfDue()
        verifyBlocking(fixture.storeReviewManager, never()) { requestReviewFlow() }

        sentMessages = 10
        fixture.manager.requestReviewIfDue()
        verifyBlocking(fixture.storeReviewManager, times(1)) { requestReviewFlow() }
    }

    @Test
    fun `a request queued by an older version still waits for 7 days installed`() = runTest {
        val fixture = Fixture(installedAgo = 1.days, initialState = """{"type":"showing"}""")

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, never()) { requestReviewFlow() }
    }

    @Test
    fun `a state that cannot be decoded is treated as not requested`() = runTest {
        val fixture = Fixture(initialState = """{"type":"unknown"}""")

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, times(1)) { requestReviewFlow() }
    }

    private class Fixture(
        sentMessages: () -> Int = { 10 },
        installedAgo: Duration = 30.days,
        donationManager: DonationManager = mockDonationManager(),
        // By default the announcement's clock is past its end time and it was never shown, so it does
        // not hold back the review.
        interfoldAnnouncementManager: InterfoldAnnouncementManager =
            announcementManager(now = InterfoldAnnouncementManager.END_TIME_MS),
        proExpiryCTAManager: ProExpiryCTAManager = proExpiryCTAManager(),
        val storeReviewManager: StoreReviewManager = mockStoreReviewManager(),
        initialState: String? = null,
    ) {
        var storedState: String? = initialState
            private set

        val manager = InAppReviewManager(
            context = mockContextInstalledAgo(installedAgo),
            prefs = mock {
                on { inAppReviewState } doAnswer { storedState }
                on { inAppReviewState = any() } doAnswer { storedState = it.arguments[0] as? String }
            },
            // Matches the app's Json, which ignores keys a stored state no longer has.
            json = Json {
                ignoreUnknownKeys = true
                serializersModule += ReviewsSerializerModule().provideReviewsSerializersModule()
            },
            storeReviewManager = storeReviewManager,
            sentMessageThreshold = mock {
                on { hasSentAtLeast(any()) } doAnswer { sentMessages() >= it.arguments[0] as Int }
            },
            donationManager = donationManager,
            interfoldAnnouncementManager = interfoldAnnouncementManager,
            proExpiryCTAManager = proExpiryCTAManager,
        )
    }

    private companion object {
        const val REQUESTED = """{"type":"dismissed_forever"}"""

        val BEFORE_ANNOUNCEMENT_END = InterfoldAnnouncementManager.END_TIME_MS - 10.days.inWholeMilliseconds

        const val CTA_CLOSED_AT = 1_000_000_000_000L
    }
}

private fun mockContextInstalledAgo(installedAgo: Duration): Context {
    val packageManager = mock<PackageManager> {
        on { getPackageInfo(any<String>(), any<Int>()) } doReturn PackageInfo().apply {
            firstInstallTime = System.currentTimeMillis() - installedAgo.inWholeMilliseconds
        }
    }
    return mock {
        on { this.packageManager } doReturn packageManager
        on { packageName } doReturn "network.loki.messenger"
    }
}

/**
 * Returns an announcement manager whose clock reads [now], on an install 30 days older than [now]. The
 * announcement keeps its own clock, so these times do not need to match the device clock the review
 * prompt reads.
 */
private fun announcementManager(now: Long): InterfoldAnnouncementManager {
    val packageManager = mock<PackageManager> {
        on { getPackageInfo(any<String>(), any<Int>()) } doReturn PackageInfo().apply {
            firstInstallTime = now - 30.days.inWholeMilliseconds
        }
    }
    val context = mock<Context> {
        on { this.packageManager } doReturn packageManager
        on { packageName } doReturn "network.loki.messenger"
    }
    return InterfoldAnnouncementManager(context, InMemoryPreferenceStorage()).apply { clock = { now } }
}

private fun mockDonationManager(
    isDue: Boolean = false,
    wasShownWithinADay: Boolean = false,
): DonationManager = mock {
    on { shouldShowDonationCTA() } doReturn isDue
    on { wasDonationCTAShownWithin(1.days) } doReturn wasShownWithinADay
}

fun mockStoreReviewManager(supportsReviewFlow: Boolean = true): StoreReviewManager = mock {
    on { this.supportsReviewFlow } doReturn supportsReviewFlow
}

/** The network time the Pro CTA windows are measured against in these tests. */
private val PRO_NOW: Instant = Instant.parse("2026-12-15T00:00:00Z")

private fun expiringIn(duration: Duration): ProStatus = ProStatus.Active.Expiring(
    renewingAt = PRO_NOW.plusMillis(duration.inWholeMilliseconds),
    duration = ProSubscriptionDuration.ONE_MONTH.period,
    providerData = previewAppleMetaData,
    quickRefundExpiry = null,
    refundInProgress = false,
)

private fun expiredAgo(duration: Duration): ProStatus = ProStatus.Expired.WithPlan(
    expiredAt = PRO_NOW.minusMillis(duration.inWholeMilliseconds),
    gracePeriod = java.time.Duration.ZERO,
    providerData = previewAppleMetaData,
)

/**
 * Returns a Pro CTA manager over [status]. By default Pro is on, the status is confirmed in this
 * process, config says no CTA could fire and no CTA has been seen, so only [status] decides whether a
 * CTA is due. The default status shows no CTA.
 */
private fun proExpiryCTAManager(
    status: ProStatus = ProStatus.NeverSubscribed,
    refreshState: State<Unit> = State.Success(Unit),
    configSaysCTACouldFire: Boolean = false,
    postPro: Boolean = true,
    seenBoth: Boolean = false,
): ProExpiryCTAManager {
    val proStatusManager = mock<ProStatusManager> {
        on { proDataState } doReturn MutableStateFlow(
            ProDataState(type = status, showProBadge = false, refreshState = refreshState)
        )
        on { isPostPro() } doReturn postPro
        on { homeCTAsConfigCouldFire() } doReturn
                if (configSaysCTACouldFire) ProExpiryCTAManager.Kind.entries.toSet() else emptySet()
    }
    var hasSeenExpiring = seenBoth
    var hasSeenExpired = seenBoth
    val prefs = mock<TextSecurePreferences> {
        on { hasSeenProExpiring() } doAnswer { hasSeenExpiring }
        on { setHasSeenProExpiring() } doAnswer { hasSeenExpiring = true; Unit }
        on { hasSeenProExpired() } doAnswer { hasSeenExpired }
        on { setHasSeenProExpired() } doAnswer { hasSeenExpired = true; Unit }
    }
    val snodeClock = mock<SnodeClock> {
        on { currentTime() } doReturn PRO_NOW
    }
    return ProExpiryCTAManager(proStatusManager, prefs, InMemoryPreferenceStorage(), snodeClock)
}
