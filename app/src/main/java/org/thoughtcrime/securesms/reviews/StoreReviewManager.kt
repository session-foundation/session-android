package org.thoughtcrime.securesms.reviews

/**
 * Interface for managing review flows using a particular app store's API.
 */
interface StoreReviewManager {
    val supportsReviewFlow: Boolean

    /**
     * Asks the store to show its review prompt. The store decides whether to show it and does not
     * say whether it did.
     */
    suspend fun requestReviewFlow()
}
