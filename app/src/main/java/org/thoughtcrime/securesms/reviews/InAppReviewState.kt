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
     * Written by versions that requested the review prompt only after the user did one of a few
     * things in the app, while the user had not done any of them. It means that the prompt has not
     * been requested. Nothing writes it now, and it is kept so that a stored value still decodes.
     * Some of those versions also stored whether the app had been updated; that value is ignored
     * when a stored state is decoded.
     */
    @Serializable
    @SerialName("waiting")
    data object WaitingForTrigger : InAppReviewState

    /**
     * Written by versions that requested the review prompt only after the user did one of a few
     * things in the app, once the user had done one of them. It means that the prompt has not been
     * requested, and it does not let the prompt skip any of the conditions it waits for. Nothing
     * writes it now, and it is kept so that a stored value still decodes.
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
     * Indicates that the review prompt has been requested, so it is never requested again. Versions
     * that showed their own review prompt also wrote it once the user had answered that prompt, and
     * some versions wrote it when the store has no review prompt.
     */
    @Serializable
    @SerialName("dismissed_forever")
    data object DismissedForever : InAppReviewState

    companion object {
        const val DISCRIMINATOR = "type"
    }
}