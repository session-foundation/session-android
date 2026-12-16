package org.thoughtcrime.securesms.onboarding

import org.session.libsession.utilities.Address
import org.thoughtcrime.securesms.preferences.PreferenceKey
import org.thoughtcrime.securesms.preferences.PreferenceStorage

object OnBoardingPreferences {
    val HAS_VIEWED_SEED = PreferenceKey.boolean("has_viewed_seed")

    /**
     * The number of messages the user must have sent before the recovery password banner or the app
     * review prompt is shown. See [SentMessageThreshold].
     */
    const val SENT_MESSAGE_THRESHOLD = 5

    /**
     * The number of messages the user must have sent before the app review prompt is requested. It
     * is the largest number anything waits for, so [RECOVERY_BANNER_SENT_COUNT] stops counting there.
     */
    const val APP_REVIEW_SENT_MESSAGE_THRESHOLD = 10

    /**
     * Records that the user has sent [SENT_MESSAGE_THRESHOLD] messages, so that the database does not
     * have to be read again to find out.
     *
     * It is kept on this device rather than in the synced user config because it describes this
     * device's message history: another device can hold a different history, and an account restored
     * there never shows the banner at all.
     */
    val HAS_SENT_ENOUGH_FOR_RECOVERY_BANNER = PreferenceKey.boolean("has_sent_enough_for_recovery_banner")

    /**
     * The number of messages the user has sent from this device, counted as they are sent, until it
     * reaches [APP_REVIEW_SENT_MESSAGE_THRESHOLD]. Counting the messages in the database is not
     * enough on its own: someone who deletes their messages, or uses disappearing messages, may
     * never have enough of them in the database at the same time. It starts at 0 when the app is
     * updated, so messages sent before then are counted only from the database.
     *
     * Versions that counted only up to [SENT_MESSAGE_THRESHOLD] stopped there, or did not count at all
     * once [HAS_SENT_ENOUGH_FOR_RECOVERY_BANNER] was set. Counting carries on from the stored value,
     * so messages sent while it was stopped are counted only from the database.
     */
    val RECOVERY_BANNER_SENT_COUNT = PreferenceKey.integer("recovery_banner_sent_count", 0)

    /**
     * Counts a message the user wrote and is sending in [conversation] towards the recovery password
     * banner and the app review prompt. Call it for text and attachments only, not for reactions,
     * resends or control messages. Community messages are not counted.
     *
     * Counting carries on after the recovery password banner has been earned or the recovery
     * password has been viewed, because the app review prompt waits for more messages.
     */
    fun PreferenceStorage.countSentMessageForRecoveryBanner(conversation: Address) {
        if (conversation is Address.Community) return
        synchronized(this) {
            if (this[RECOVERY_BANNER_SENT_COUNT] >= APP_REVIEW_SENT_MESSAGE_THRESHOLD) return
            this[RECOVERY_BANNER_SENT_COUNT] = this[RECOVERY_BANNER_SENT_COUNT] + 1
        }
    }
}
