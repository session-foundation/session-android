package org.thoughtcrime.securesms.home

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.session.libsession.network.SnodeClock
import org.thoughtcrime.securesms.pro.ProDataState
import org.thoughtcrime.securesms.pro.ProExpiryCTAManager
import org.thoughtcrime.securesms.reviews.InAppReviewManager
import org.thoughtcrime.securesms.util.DonationManager
import org.thoughtcrime.securesms.util.InterfoldAnnouncementManager
import javax.inject.Inject

/**
 * Decides which of the prompts Home opens on its own may open on the current visit to Home. A visit
 * starts each time Home is resumed and ends when it is paused.
 *
 * At most one of these prompts opens on a visit, so they never open over one another. Of those that
 * are due, the one highest in [Prompt]'s order takes the visit, and the others wait for a later visit.
 * Once a visit has been taken, nothing else opens on it, even a higher prompt that falls due later,
 * because it would open over the one already shown or straight after it.
 *
 * Home shows a Pro CTA only once this process has a confirmed Pro status, which can arrive after Home
 * appears. While a CTA could still become due that way, the lower prompts stay off the visit, and if
 * the confirmed status then calls for no CTA they still wait for the next visit, so that a prompt does
 * not open long after Home appeared.
 *
 * Home creates one arbiter per view model. For the arbiter's lifetime Home shows at most one of the
 * announcement and the donation CTA, which also keeps a prompt the debug menu forces from reopening on
 * every visit. Call every method from the main thread.
 */
class HomePromptArbiter @Inject constructor(
    private val proExpiryCTAManager: ProExpiryCTAManager,
    private val interfoldAnnouncementManager: InterfoldAnnouncementManager,
    private val donationManager: DonationManager,
    private val inAppReviewManager: InAppReviewManager,
    private val snodeClock: SnodeClock,
) {
    /** Lists the prompts Home opens on its own, highest priority first. */
    enum class Prompt { PRO_EXPIRY_CTA, ANNOUNCEMENT, DONATION_CTA, REVIEW }

    /** Describes a prompt Home should show now. */
    sealed interface Decision {
        data class ShowProCTA(val cta: ProExpiryCTAManager.CTA) : Decision
        data object ShowAnnouncement : Decision
        data object ShowDonationCTA : Decision
    }

    // Decisions suspend to read config off the main thread, so the lock keeps a second decision from
    // starting until the first has recorded whether it took the visit.
    private val decisionLock = Mutex()

    private var visitNumber = 0
    private var isVisitActive = false
    private var visitPrompt: Prompt? = null
    private var isVisitHeldForProCTA = false
    private var hasShownAnnouncementOrDonationCTA = false

    /**
     * Starts a new visit. [openPrompt] is the prompt that is still open from an earlier visit, if
     * any, which takes this visit as well. Call [decide] afterwards.
     */
    fun onVisitStarted(openPrompt: Prompt?) {
        visitNumber++
        isVisitActive = true
        visitPrompt = openPrompt
        isVisitHeldForProCTA = false
    }

    fun onVisitEnded() {
        isVisitActive = false
    }

    /**
     * Returns the prompt Home should show now for [subscription], and records that it has taken the
     * visit, or returns null when nothing should be shown. Call it when a visit starts and whenever
     * the Pro status changes.
     */
    suspend fun decide(subscription: ProDataState): Decision? = decisionLock.withLock {
        if (!isVisitActive || visitPrompt != null) return@withLock null
        val visit = visitNumber
        val now = snodeClock.currentTime()

        proExpiryCTAManager.dueCTA(subscription, now)?.let { cta ->
            visitPrompt = Prompt.PRO_EXPIRY_CTA
            return@withLock Decision.ShowProCTA(cta)
        }

        val proCTACouldBecomeDue = withContext(Dispatchers.IO) {
            proExpiryCTAManager.couldCTABecomeDue(subscription, now)
        }
        // The visit can end while config is read.
        if (!isVisitActive || visitNumber != visit) return@withLock null
        if (proCTACouldBecomeDue) isVisitHeldForProCTA = true
        if (isVisitHeldForProCTA || hasShownAnnouncementOrDonationCTA) return@withLock null

        when {
            interfoldAnnouncementManager.shouldShowAnnouncement() -> {
                visitPrompt = Prompt.ANNOUNCEMENT
                hasShownAnnouncementOrDonationCTA = true
                Decision.ShowAnnouncement
            }

            donationManager.shouldShowDonationCTA() -> {
                visitPrompt = Prompt.DONATION_CTA
                hasShownAnnouncementOrDonationCTA = true
                Decision.ShowDonationCTA
            }

            else -> null
        }
    }

    /**
     * Requests the store's review prompt if no other prompt has taken this visit and the review is
     * due. The review manager applies its own conditions, including its gaps after the other prompts.
     */
    suspend fun requestReviewIfDue() {
        val claimed = decisionLock.withLock {
            if (!isVisitActive || visitPrompt != null || isVisitHeldForProCTA) return@withLock false
            val visit = visitNumber
            if (!inAppReviewManager.claimRequest()) return@withLock false
            if (visitNumber == visit) visitPrompt = Prompt.REVIEW
            true
        }

        if (claimed) inAppReviewManager.requestReviewFlow()
    }
}
