package org.thoughtcrime.securesms.util

import android.content.Context
import androidx.annotation.VisibleForTesting
import dagger.hilt.android.qualifiers.ApplicationContext
import org.thoughtcrime.securesms.preferences.PreferenceKey
import org.thoughtcrime.securesms.preferences.PreferenceStorage
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration

/**
 * Decides when Home shows the one-off announcement that Session is joining the Interfold
 * ecosystem.
 *
 * The announcement is shown once, and only to installs older than seven days so that a new user's
 * first days are not interrupted by news about the project. It is never shown from [END_TIME_MS]
 * onwards, so that a user who does not open the app for months is not shown news that has gone stale.
 */
@Singleton
class InterfoldAnnouncementManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val prefs: PreferenceStorage,
) {
    companion object {
        // The page the announcement's Read More button opens.
        const val URL_READ_MORE = "https://getsession.org/blog/session-is-joining-the-interfold-ecosystem"

        private val MIN_INSTALL_AGE_MS = TimeUnit.DAYS.toMillis(7)

        // The announcement is never shown at or after 2027-01-16 00:00:00 UTC.
        @VisibleForTesting
        internal const val END_TIME_MS = 1_800_057_600_000L

        private val SHOWN = PreferenceKey.boolean("interfold_announcement_shown")

        private val SHOWN_AT = PreferenceKey.long("interfold_announcement_shown_at", 0L)

        val FORCE_DEBUG = PreferenceKey.boolean("debug_force_interfold_announcement")
    }

    @VisibleForTesting
    internal var clock: () -> Long = System::currentTimeMillis

    /**
     * Returns whether Home should show the announcement now.
     */
    fun shouldShowAnnouncement(): Boolean {
        // The debug menu's force override is how QA sees the announcement, so it ignores
        // every other condition.
        if (prefs[FORCE_DEBUG]) return true
        if (prefs[SHOWN]) return false

        val now = clock()
        if (now >= END_TIME_MS) return false

        val installedAt = context.appFirstInstallTime()
        return now - installedAt > MIN_INSTALL_AGE_MS
    }

    /**
     * Records that the user has seen the announcement, so it is never shown again. Closing it by
     * any means counts, including opening its Read More link.
     */
    fun onAnnouncementDismissed() {
        prefs[SHOWN] = true
        prefs[SHOWN_AT] = clock()
    }

    /**
     * Returns whether the announcement was closed less than [duration] ago. Other prompts on the
     * home screen use it so that they do not open straight after the announcement.
     */
    fun wasAnnouncementShownWithin(duration: Duration): Boolean {
        val shownAt = prefs[SHOWN_AT]
        return shownAt > 0 && clock() - shownAt < duration.inWholeMilliseconds
    }

    /**
     * Clears the record that the announcement was shown, so the debug menu can test the rule again.
     */
    fun resetForDebug() {
        prefs.remove(SHOWN)
        prefs.remove(SHOWN_AT)
    }
}
