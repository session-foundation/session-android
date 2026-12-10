package org.thoughtcrime.securesms.onboarding

import org.session.libsession.utilities.Address
import org.thoughtcrime.securesms.preferences.PreferenceKey
import org.thoughtcrime.securesms.preferences.PreferenceStorage

object OnBoardingPreferences {
    val HAS_VIEWED_SEED = PreferenceKey.boolean("has_viewed_seed")

    /**
     * Records that the user has sent enough messages for the recovery password banner to be shown. It
     * is set once so that the messages are not counted again.
     *
     * It is kept on this device rather than in the synced user config because it describes this
     * device's message history: another device can hold a different history, and an account restored
     * there never shows the banner at all.
     */
    val HAS_SENT_ENOUGH_FOR_RECOVERY_BANNER = PreferenceKey.boolean("has_sent_enough_for_recovery_banner")

    /**
     * The number of messages the user has sent from this device, counted as they are sent, until
     * [HAS_SENT_ENOUGH_FOR_RECOVERY_BANNER] is set. Counting the messages in the database is not
     * enough on its own: someone who deletes their messages, or uses disappearing messages, may
     * never have enough of them in the database at the same time. It starts at 0 when the app is
     * updated, so messages sent before then are counted only from the database.
     */
    val RECOVERY_BANNER_SENT_COUNT = PreferenceKey.integer("recovery_banner_sent_count", 0)

    /**
     * Counts a message the user wrote and is sending in [conversation] towards the recovery password
     * banner. Call it for text and attachments only, not for reactions, resends or control messages.
     * Community messages are not counted.
     */
    fun PreferenceStorage.countSentMessageForRecoveryBanner(conversation: Address) {
        if (conversation is Address.Community) return
        synchronized(this) {
            if (this[HAS_VIEWED_SEED] || this[HAS_SENT_ENOUGH_FOR_RECOVERY_BANNER]) return
            this[RECOVERY_BANNER_SENT_COUNT] = this[RECOVERY_BANNER_SENT_COUNT] + 1
        }
    }
}
