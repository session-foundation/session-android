package org.thoughtcrime.securesms.reviews

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator(InAppReviewState.DISCRIMINATOR)
sealed interface InAppReviewState {

    /**
     * Indicate we are waiting for the user to trigger the review request. Older versions stored
     * whether the app had been updated alongside it; that value no longer matters and is ignored
     * when a stored state is decoded.
     */
    @Serializable
    @SerialName("waiting")
    data object WaitingForTrigger : InAppReviewState

    /**
     * Indicates that a trigger has happened and the store's review prompt should be requested the
     * next time the home screen is in front.
     */
    @Serializable
    @SerialName("showing")
    data object ReviewRequestPending : InAppReviewState

    /**
     * Written by versions that showed their own review prompt, when the user put it off. Nothing
     * writes it now, and it is treated like [DismissedForever]. It is kept so that a stored value
     * still decodes, rather than being read as no state and starting over.
     */
    @Serializable
    @SerialName("dismissed_until")
    data class DismissedUntil(
        @SerialName("until")
        val untilTimestampMills: Long,
    ) : InAppReviewState

    /**
     * Indicates that the review prompt has been requested, or that we have determined that it
     * should never be requested. Versions that showed their own review prompt also wrote it once
     * the user had answered that prompt.
     */
    @Serializable
    @SerialName("dismissed_forever")
    data object DismissedForever : InAppReviewState

    companion object {
        const val DISCRIMINATOR = "type"
    }
}