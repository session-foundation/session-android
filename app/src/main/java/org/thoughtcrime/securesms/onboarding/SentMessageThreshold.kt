package org.thoughtcrime.securesms.onboarding

import org.thoughtcrime.securesms.database.MmsSmsDatabase
import org.thoughtcrime.securesms.database.MmsSmsDatabaseExt.hasSentAtLeast
import org.thoughtcrime.securesms.onboarding.OnBoardingPreferences.APP_REVIEW_SENT_MESSAGE_THRESHOLD
import org.thoughtcrime.securesms.onboarding.OnBoardingPreferences.HAS_SENT_ENOUGH_FOR_RECOVERY_BANNER
import org.thoughtcrime.securesms.onboarding.OnBoardingPreferences.RECOVERY_BANNER_SENT_COUNT
import org.thoughtcrime.securesms.onboarding.OnBoardingPreferences.SENT_MESSAGE_THRESHOLD
import org.thoughtcrime.securesms.preferences.PreferenceStorage
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tells whether the user has sent enough messages from this device to show they are using the
 * account. The recovery password banner and the app review prompt both wait for it.
 */
@Singleton
class SentMessageThreshold @Inject constructor(
    private val prefStorage: PreferenceStorage,
    private val mmsSmsDatabase: MmsSmsDatabase,
) {
    /**
     * Returns whether the user has sent [SENT_MESSAGE_THRESHOLD] messages, as [hasSentAtLeast]
     * counts them. Once it is reached a local flag answers on its own. Until then it reads the
     * database, so call it off the main thread.
     */
    fun isReached(): Boolean {
        if (prefStorage[HAS_SENT_ENOUGH_FOR_RECOVERY_BANNER]) return true
        if (!hasSentAtLeast(SENT_MESSAGE_THRESHOLD)) return false

        prefStorage[HAS_SENT_ENOUGH_FOR_RECOVERY_BANNER] = true
        return true
    }

    /**
     * Returns whether the user has sent [count] messages, either by the count kept as they were sent
     * or by the messages stored in the database. It reads the database unless the kept count is
     * enough, so call it off the main thread.
     *
     * The kept count stops at [APP_REVIEW_SENT_MESSAGE_THRESHOLD], so a larger [count] is answered
     * by the database alone.
     */
    fun hasSentAtLeast(count: Int): Boolean =
        // The two counts are not added together, so that no message is counted twice.
        prefStorage[RECOVERY_BANNER_SENT_COUNT] >= count || mmsSmsDatabase.hasSentAtLeast(count)
}
