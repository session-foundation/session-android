package org.thoughtcrime.securesms.util

import android.content.Context
import androidx.annotation.VisibleForTesting
import dagger.hilt.android.qualifiers.ApplicationContext
import org.session.libsession.utilities.TextSecurePreferences
import org.thoughtcrime.securesms.debugmenu.DebugMenuViewModel.Companion.SEEN_1
import org.thoughtcrime.securesms.debugmenu.DebugMenuViewModel.Companion.TRUE
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration

@Singleton
class DonationManager @Inject constructor(
    @param:ApplicationContext val context: Context,
    val prefs: TextSecurePreferences
){
    companion object {
        const val URL_DONATE = "https://getsession.org/donate"
    }

    // increment in days between showing the donation CTA, matching the list index to the number of views of the CTA
    private val donationCTADisplayIncrements = listOf(7, 3, 7, 21)

    private val maxDonationCTAViews = donationCTADisplayIncrements.size

    // While false, the schedule below never shows the CTA; donating from Settings is unaffected.
    // Nothing stored is cleared or written while it is off, so setting it back to true resumes the
    // schedule where it paused.
    @VisibleForTesting
    internal var automaticDonationCTAEnabled = false

    fun shouldShowDonationCTA(): Boolean{
        if(!automaticDonationCTAEnabled && !isForcedFromDebugMenu()) return false

        val hasDonated = getHasDonated() || getHasCopiedLink()
        val seenAmount = getSeenCTAAmount()

        // return early if the user has already donated/copied the donation url
        // or if they have reached the max views
        if(hasDonated || seenAmount >= maxDonationCTAViews)
            return false

        if(isForcedFromDebugMenu()) return true

        // display the CTA is the last is later than the increment for the current views
        // the comparison point is either the last time the CTA was seen,
        // or if it was never seen we check the app's install date
        val comparisonDate = if(seenAmount > 0)
            prefs.lastSeenDonationCTA()
        else
            context.appFirstInstallTime()

        val elapsed = System.currentTimeMillis() - comparisonDate
        val required = TimeUnit.DAYS.toMillis(donationCTADisplayIncrements[seenAmount].toLong())

        return elapsed >= required

    }

    /**
     * Returns whether the donation CTA was last shown less than [duration] ago. Other prompts on the
     * home screen use it so that they do not open straight after the CTA.
     */
    fun wasDonationCTAShownWithin(duration: Duration): Boolean {
        val lastSeen = prefs.lastSeenDonationCTA()
        return lastSeen > 0 && System.currentTimeMillis() - lastSeen < duration.inWholeMilliseconds
    }

    fun onDonationCTAViewed(){
        // increment seen amount
        prefs.setSeenDonationCTAAmount(prefs.seenDonationCTAAmount() + 1)
        // set seen time
        prefs.setLastSeenDonationCTA(System.currentTimeMillis())
    }

    fun onDonationSeen(){
        prefs.setHasDonated(true)
    }

    fun onDonationCopied(){
        prefs.setHasCopiedDonationURL(true)
    }

    private fun getHasDonated(): Boolean{
        val debug = prefs.hasDonatedDebug()
        return if(debug != null){
            when(debug){
                TRUE -> true
                else -> false
            }
        } else prefs.hasDonated()
    }

    private fun getHasCopiedLink(): Boolean{
        val debug = prefs.hasCopiedDonationURLDebug()
        return if(debug != null){
            when(debug){
                TRUE -> true
                else -> false
            }
        } else prefs.hasCopiedDonationURL()
    }

    private fun getSeenCTAAmount(): Int{
        val debug = prefs.seenDonationCTAAmountDebug()
        return if(debug != null){
            debug.toInt()
        } else prefs.seenDonationCTAAmount()
    }

    // The debug menu's force override is how QA sees the CTA, so it bypasses
    // automaticDonationCTAEnabled and the schedule. A user who has donated, or has seen it the
    // maximum number of times, is still not shown it.
    private fun isForcedFromDebugMenu(): Boolean =
        prefs.forceDonationCTADebug() == TRUE
}