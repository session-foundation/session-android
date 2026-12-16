package org.thoughtcrime.securesms.reviews

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.session.libsession.utilities.TextSecurePreferences
import org.session.libsignal.utilities.Log
import org.thoughtcrime.securesms.onboarding.SentMessageThreshold
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class InAppReviewManager @Inject constructor(
    private val prefs: TextSecurePreferences,
    private val json: Json,
    private val storeReviewManager: StoreReviewManager,
    private val sentMessageThreshold: SentMessageThreshold,
) {
    private val claimLock = Mutex()

    /**
     * Requests the store's review prompt if the user has sent enough messages to be using the app
     * rather than trying it out, unless it has been requested on this install before. Call it while
     * the home screen is in front, so the prompt opens over the home screen.
     *
     * The store does not say whether it showed the prompt, and it applies its own limits, so the
     * request is recorded as made as soon as it is sent and is never made again.
     */
    suspend fun requestReviewIfDue() {
        if (!claimRequest()) return

        try {
            storeReviewManager.requestReviewFlow()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to request the review flow", e)
        }
    }

    /**
     * Returns whether the review prompt is due, and if it is, records it as requested. The lock
     * makes the check and the record one step, so two callers cannot both request the prompt.
     */
    private suspend fun claimRequest(): Boolean = claimLock.withLock {
        if (!storeReviewManager.supportsReviewFlow || hasBeenRequested()) return@withLock false
        if (!withContext(Dispatchers.IO) { sentMessageThreshold.isReached() }) return@withLock false

        prefs.reviewState = InAppReviewState.DismissedForever
        Log.d(TAG, "Requesting the review flow")
        true
    }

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
    }
}
