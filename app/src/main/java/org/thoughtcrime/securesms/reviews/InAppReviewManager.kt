package org.thoughtcrime.securesms.reviews

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.session.libsession.utilities.TextSecurePreferences
import org.session.libsignal.utilities.Log
import org.thoughtcrime.securesms.onboarding.OnBoardingPreferences.APP_REVIEW_SENT_MESSAGE_THRESHOLD
import org.thoughtcrime.securesms.onboarding.SentMessageThreshold
import org.thoughtcrime.securesms.pro.ProExpiryCTAManager
import org.thoughtcrime.securesms.util.DonationManager
import org.thoughtcrime.securesms.util.InterfoldAnnouncementManager
import org.thoughtcrime.securesms.util.appFirstInstallTime
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.days

@Singleton
class InAppReviewManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val prefs: TextSecurePreferences,
    private val json: Json,
    private val storeReviewManager: StoreReviewManager,
    private val sentMessageThreshold: SentMessageThreshold,
    private val donationManager: DonationManager,
    private val interfoldAnnouncementManager: InterfoldAnnouncementManager,
    private val proExpiryCTAManager: ProExpiryCTAManager,
) {
    private val claimLock = Mutex()

    /**
     * Requests the store's review prompt once the app has been installed for [MIN_INSTALL_AGE] and
     * the user has sent [APP_REVIEW_SENT_MESSAGE_THRESHOLD] messages, unless it has been requested on
     * this install before. Both conditions are meant to show that the user is using the app rather
     * than trying it out. Call it while the home screen is in front, so the prompt opens over the
     * home screen.
     *
     * The store does not say whether it showed the prompt, and it applies its own limits, so the
     * request is recorded as made as soon as it is sent and is never made again.
     */
    suspend fun requestReviewIfDue() {
        if (claimRequest()) requestReviewFlow()
    }

    /**
     * Returns whether the review prompt is due, and if it is, records it as requested. The lock
     * makes the check and the record one step, so two callers cannot both request the prompt. A
     * caller that gets true must then call [requestReviewFlow], because the request is never made
     * again.
     */
    suspend fun claimRequest(): Boolean = claimLock.withLock {
        if (!storeReviewManager.supportsReviewFlow || hasBeenRequested()) return@withLock false
        if (!isInstalledLongEnough()) return@withLock false
        if (isDonationPromptDueOrRecent()) return@withLock false
        if (isAnnouncementDueOrRecent()) return@withLock false
        if (withContext(Dispatchers.IO) { isProCTADueOrRecent() }) return@withLock false
        val hasSentEnough = withContext(Dispatchers.IO) {
            sentMessageThreshold.hasSentAtLeast(APP_REVIEW_SENT_MESSAGE_THRESHOLD)
        }
        if (!hasSentEnough) return@withLock false

        prefs.reviewState = InAppReviewState.DismissedForever
        Log.d(TAG, "Requesting the review flow")
        true
    }

    /**
     * Asks the store to show its review prompt. A failure is logged and not retried.
     */
    suspend fun requestReviewFlow() {
        try {
            storeReviewManager.requestReviewFlow()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to request the review flow", e)
        }
    }

    private fun isInstalledLongEnough(): Boolean =
        System.currentTimeMillis() - context.appFirstInstallTime() >= MIN_INSTALL_AGE.inWholeMilliseconds

    /**
     * Returns whether the donations prompt is due or was shown within the last day. The home screen
     * shows the donations prompt on its own schedule, and its first showing falls due 7 days after
     * installing, the same as this prompt. This prompt gives way to it and then waits a day after it
     * was shown, so this prompt never opens while the donations prompt is open or straight after it.
     */
    private fun isDonationPromptDueOrRecent(): Boolean =
        donationManager.shouldShowDonationCTA() ||
                donationManager.wasDonationCTAShownWithin(DONATION_PROMPT_GAP)

    /**
     * Returns whether the Interfold announcement is due or was closed within the last day. Both the
     * announcement and this prompt open over the home screen shortly after it appears, so without this
     * check they could open on the same launch. This prompt waits while the announcement is due, which
     * includes while it is open, and for a day after it was closed.
     */
    private fun isAnnouncementDueOrRecent(): Boolean =
        interfoldAnnouncementManager.shouldShowAnnouncement() ||
                interfoldAnnouncementManager.wasAnnouncementShownWithin(ANNOUNCEMENT_GAP)

    /**
     * Returns whether one of Home's Pro CTAs (the Expiring or the Expired CTA) is due, could still
     * open on this launch, or was closed within the last day. Home opens those CTAs on its own, over
     * the home screen, so this prompt waits while one is due or pending and for a day after it was
     * closed. When Pro is off no Pro CTA can open, so this does not hold the prompt back.
     */
    private fun isProCTADueOrRecent(): Boolean =
        proExpiryCTAManager.isCTADueOrRecent(PRO_CTA_GAP)

    private fun hasBeenRequested(): Boolean = when (prefs.reviewState) {
        InAppReviewState.DismissedForever, is InAppReviewState.DismissedUntil -> true
        InAppReviewState.WaitingForTrigger, InAppReviewState.ReviewRequestPending, null -> false
    }

    private var TextSecurePreferences.reviewState
        get() = inAppReviewState?.let {
            runCatching { json.decodeFromString<InAppReviewState>(it) }
                .onFailure { Log.w(TAG, "Failed to decode review state", it) }
                .getOrNull()
        }
        set(value) {
            inAppReviewState = value?.let { json.encodeToString(InAppReviewState.serializer(), it) }
        }

    companion object {
        private const val TAG = "InAppReviewManager"

        private val MIN_INSTALL_AGE = 7.days

        private val DONATION_PROMPT_GAP = 1.days

        private val ANNOUNCEMENT_GAP = 1.days

        private val PRO_CTA_GAP = 1.days
    }
}
