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
 * These prompts never open over one another. Of those that are due, the one highest in [Prompt]'s
 * order takes the visit, and the lower ones wait for a later visit. The Pro CTA is the exception: one
 * that falls due after another prompt took the visit opens on the same visit once that prompt has
 * closed, so a user who stays on Home is still told their Pro is ending.
 *
 * Home shows a Pro CTA only once this process has a confirmed Pro status, which can arrive after Home
 * appears. While a CTA could still become due that way, the lower prompts stay off the visit, and if
 * the confirmed status then calls for no CTA they still wait for the next visit, so that a prompt does
 * not open long after Home appeared.
 *
 * Home shows at most one of the announcement and the donation CTA each time the app is in the
 * foreground, which also keeps a prompt the debug menu forces from reopening on every visit. Home
 * creates one arbiter per view model. Call every method from the main thread.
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
    private var isPromptOpen = false
    private var isReviewOpen = false
    private var isVisitHeldForProCTA = false
    private var hasShownAnnouncementOrDonationCTAInForeground = false

    /**
     * Starts a new visit. [openPrompt] is the prompt that is still open from an earlier visit, if
     * any, which takes this visit as well. Call [decide] afterwards.
     */
    fun onVisitStarted(openPrompt: Prompt?) {
        visitNumber++
        isVisitActive = true
        visitPrompt = openPrompt
        isVisitHeldForProCTA = false
        // A prompt still open has been shown in this foreground, even if it opened in an earlier one.
        if (openPrompt == Prompt.ANNOUNCEMENT || openPrompt == Prompt.DONATION_CTA) {
            hasShownAnnouncementOrDonationCTAInForeground = true
        }
    }

    fun onVisitEnded() {
        isVisitActive = false
    }

    /**
     * Records whether any dialog on Home is open, one of these prompts or one the user opened. Call it
     * whenever that changes. Nothing opens while one is, and a dialog the user opened does not take the
     * visit. Call [decide] after it closes, so that a prompt that fell due meanwhile opens.
     */
    fun onPromptOpenChanged(isOpen: Boolean) {
        isPromptOpen = isOpen
    }

    /**
     * Ends the app's time in the foreground, so that the next one may show the announcement or the
     * donation CTA again.
     */
    fun onForegroundEnded() {
        hasShownAnnouncementOrDonationCTAInForeground = false
    }

    /**
     * Returns the prompt Home should show now for [subscription], and records that it has taken the
     * visit, or returns null when nothing should be shown. Call it when a visit starts, whenever the
     * Pro status changes and whenever a prompt closes.
     */
    suspend fun decide(subscription: ProDataState): Decision? = decisionLock.withLock {
        if (!isVisitActive || isPromptOpen || isReviewOpen) return@withLock null
        val visit = visitNumber
        val now = snodeClock.currentTime()

        proExpiryCTAManager.dueCTA(subscription, now)?.let { cta ->
            visitPrompt = Prompt.PRO_EXPIRY_CTA
            isPromptOpen = true
            return@withLock Decision.ShowProCTA(cta)
        }
        if (visitPrompt != null) return@withLock null

        val proCTACouldBecomeDue = withContext(Dispatchers.IO) {
            proExpiryCTAManager.couldCTABecomeDue(subscription, now)
        }
        // The visit can end, or a dialog open, while config is read.
        if (!isVisitActive || visitNumber != visit || isPromptOpen) return@withLock null
        if (proCTACouldBecomeDue) isVisitHeldForProCTA = true
        if (isVisitHeldForProCTA || hasShownAnnouncementOrDonationCTAInForeground) return@withLock null

        when {
            interfoldAnnouncementManager.shouldShowAnnouncement() -> {
                visitPrompt = Prompt.ANNOUNCEMENT
                isPromptOpen = true
                hasShownAnnouncementOrDonationCTAInForeground = true
                Decision.ShowAnnouncement
            }

            donationManager.shouldShowDonationCTA() -> {
                visitPrompt = Prompt.DONATION_CTA
                isPromptOpen = true
                hasShownAnnouncementOrDonationCTAInForeground = true
                Decision.ShowDonationCTA
            }

            else -> null
        }
    }

    /**
     * Requests the store's review prompt if no other prompt has taken this visit and the review is
     * due, and returns once the store's review flow has finished. The review manager applies its own
     * conditions, including its gaps after the other prompts. Returns whether the review was
     * requested; if it was, call [decide] afterwards, so that a Pro CTA that fell due meanwhile opens.
     */
    suspend fun requestReviewIfDue(): Boolean {
        val claimed = decisionLock.withLock {
            if (!isVisitActive || visitPrompt != null || isPromptOpen || isVisitHeldForProCTA) {
                return@withLock false
            }
            val visit = visitNumber
            if (!inAppReviewManager.claimRequest()) return@withLock false
            if (visitNumber == visit) visitPrompt = Prompt.REVIEW
            isReviewOpen = true
            true
        }
        if (!claimed) return false

        try {
            inAppReviewManager.requestReviewFlow()
        } finally {
            isReviewOpen = false
        }
        return true
    }
}
