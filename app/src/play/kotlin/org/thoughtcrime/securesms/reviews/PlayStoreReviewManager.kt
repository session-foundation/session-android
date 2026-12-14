package org.thoughtcrime.securesms.reviews

import com.google.android.play.core.ktx.launchReview
import com.google.android.play.core.ktx.requestReview
import com.google.android.play.core.review.ReviewManager
import org.thoughtcrime.securesms.util.CurrentActivityObserver
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PlayStoreReviewManager @Inject constructor(
    private val manager: ReviewManager,
    private val currentActivityObserver: CurrentActivityObserver,
) : StoreReviewManager {

    override val supportsReviewFlow: Boolean
        get() = true

    override suspend fun requestReviewFlow() {
        val activity = requireNotNull(currentActivityObserver.currentActivity.value) {
            "Cannot request review flow without a current activity."
        }

        val info = manager.requestReview()
        manager.launchReview(activity, info)
    }
}
