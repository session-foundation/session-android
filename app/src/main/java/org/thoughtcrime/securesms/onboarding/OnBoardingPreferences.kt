package org.thoughtcrime.securesms.onboarding

import org.thoughtcrime.securesms.preferences.PreferenceKey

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
}