package org.thoughtcrime.securesms.pro

import androidx.annotation.VisibleForTesting
import org.session.libsession.network.SnodeClock
import org.session.libsession.utilities.TextSecurePreferences
import org.session.libsignal.utilities.Log
import org.thoughtcrime.securesms.debugmenu.DebugLogGroup
import org.thoughtcrime.securesms.preferences.PreferenceKey
import org.thoughtcrime.securesms.preferences.PreferenceStorage
import org.thoughtcrime.securesms.util.State
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration

/**
 * Decides when Home shows the Pro CTAs it opens on its own, the Expiring CTA and the Expired CTA, and
 * records when one was closed so that other prompts on Home can keep clear of them.
 *
 * Each CTA is armed ONCE PER PRO CYCLE, not once per install and not once per launch: Pro can only
 * expire once per cycle, so one warning per cycle is the whole intent. The latch is persisted
 * (`has_seen_pro_expir{ing,ed}`), written on DISMISSAL rather than on display, so a CTA shown to a
 * process that dies before the user dismisses it is shown again. [rearmForStatus] clears a latch once
 * the status shows that its cycle is over.
 *
 * Do not "correct" this to fire on every launch or every status change. Both were considered and
 * rejected: the arm-once-per-cycle model is the ruled behaviour, and it is the one the other clients
 * are being aligned TO.
 */
@Singleton
class ProExpiryCTAManager @Inject constructor(
    private val proStatusManager: ProStatusManager,
    private val prefs: TextSecurePreferences,
    private val prefStorage: PreferenceStorage,
    private val snodeClock: SnodeClock,
) {
    sealed interface CTA {
        data class Expiring(val validUntil: Instant) : CTA
        data object Expired : CTA
    }

    /** Names the two CTAs without the details a due one carries. */
    enum class Kind { EXPIRING, EXPIRED }

    /**
     * The device clock that times the gap after a CTA was closed. The gap is measured on the same
     * clock as the gaps after the other prompts on Home.
     */
    @VisibleForTesting
    internal var clock: () -> Long = System::currentTimeMillis

    /**
     * Returns the CTA Home should show for [subscription] at [now], or null when neither is due.
     *
     * [now] must come from [SnodeClock]. Both comparisons are against instants the backend supplied,
     * so device-clock skew moves the boundary rather than the subscription. The two CTAs also skew in
     * opposite directions (a fast clock warns of expiry early and stops warning of expiration early),
     * so a wrong reading here is not uniformly wrong.
     */
    fun dueCTA(subscription: ProDataState, now: Instant): CTA? {
        // Both CTAs need a SUCCESSFUL get_pro_status request in THIS process (the round-trip completed
        // and the backend answered, even if with "expired" or "not pro"), never stale data from a
        // failed or in-flight fetch. On a cold launch the status is inferred from the local proof, and
        // nothing writes to config at renewal, so a single-device account that renewed while the app
        // was closed reads as expiring until get_pro_status says otherwise. On foreground the cached
        // status can be pre-renewal, and a network failure must not surface a false "expired".
        // Consistent with the iOS fix, which gates both variants above the switch.
        if (subscription.refreshState !is State.Success) return null

        return ctaForStatus(subscription.type, now)
    }

    /**
     * Returns the CTA that [status] calls for at [now], whether or not the status has been confirmed in
     * this process, or null when neither is due or the due one has already been seen this cycle.
     */
    private fun ctaForStatus(status: ProStatus, now: Instant): CTA? {
        return when (val type = status) {
            is ProStatus.Active.Expiring -> {
                if (prefs.hasSeenProExpiring()) return null
                val validUntil = type.renewingAt
                val due = validUntil.isBefore(now.plus(ProRefreshWindows.EXPIRING_CTA))
                Log.d(DebugLogGroup.PRO_DATA.label, "Pro active but not auto renewing (expiring). Valid until: $validUntil - Expiring CTA due? $due")
                if (due) CTA.Expiring(validUntil) else null
            }

            // WithPlan, because the window below is measured from a date only a response carries. An
            // expired status derived from local state has no coverage-end instant, and there is no
            // safe stand-in: a sentinel puts the window in the past, which suppresses the CTA without
            // any sign that a date was missing.
            is ProStatus.Expired.WithPlan -> {
                if (prefs.hasSeenProExpired()) return null
                // Anchored at coverage end, not at the payment date: the backend only reports EXPIRED
                // once coverage has ended, so measuring from the payment date shortens this window by
                // exactly the grace period and empties it entirely when grace is 30 days or more.
                val coverageEnded = type.coverageEndedAt
                val due = now.isBefore(coverageEnded.plus(ProRefreshWindows.EXPIRED_CTA))
                Log.d(DebugLogGroup.PRO_DATA.label, "Pro expired. Coverage ended: $coverageEnded - Expired CTA due? $due")
                if (due) CTA.Expired else null
            }

            else -> null
        }
    }

    /**
     * Clears the latch of each CTA that [status] shows belongs to a cycle that is over, so that the CTA
     * can be shown again in the next cycle. Home calls it on every status it receives.
     *
     * An auto-renewing plan ends both cycles. A plan that is active but not known to renew (Expiring,
     * or active from local state) has outlived any earlier expiry, so only the Expired latch is
     * cleared: the Expiring CTA closed for this plan must not come back while the same plan runs. An
     * expired plan has ended the cycle the Expiring CTA warned about, so only the Expiring latch is
     * cleared, which lets a later non-renewing plan be warned before it ends.
     */
    fun rearmForStatus(status: ProStatus) {
        when (status) {
            is ProStatus.Active.AutoRenewing -> {
                if (prefs.hasSeenProExpiring()) prefs.clearHasSeenProExpiring()
                if (prefs.hasSeenProExpired()) prefs.clearHasSeenProExpired()
            }

            is ProStatus.Active.Expiring, ProStatus.Active.FromLocalState -> {
                if (prefs.hasSeenProExpired()) prefs.clearHasSeenProExpired()
            }

            is ProStatus.Expired -> {
                if (prefs.hasSeenProExpiring()) prefs.clearHasSeenProExpiring()
            }

            ProStatus.NeverSubscribed -> {}
        }
    }

    /**
     * Records that the user closed the Expiring CTA, so it is not shown again this cycle.
     */
    fun onExpiringCTADismissed() {
        prefs.setHasSeenProExpiring()
        prefStorage[CLOSED_AT] = clock()
    }

    /**
     * Records that the user closed the Expired CTA, so it is not shown again this cycle.
     */
    fun onExpiredCTADismissed() {
        prefs.setHasSeenProExpired()
        prefStorage[CLOSED_AT] = clock()
    }

    /**
     * Returns whether Home has a Pro CTA due, could still open one in this process, or closed one less
     * than [duration] ago. Other prompts on Home use it so that they do not open with a Pro CTA or
     * straight after one. It may read config under its lock, so call it off the main thread.
     *
     * Home waits for a confirmed status before it shows a CTA, and that confirmation can arrive after
     * another prompt has checked. So while the status is unconfirmed, a CTA counts as possible whenever
     * [couldCTABecomeDue] says so.
     */
    fun isCTADueOrRecent(duration: Duration): Boolean {
        if (wasCTAClosedWithin(duration)) return true

        val subscription = proStatusManager.proDataState.value
        val now = snodeClock.currentTime()
        return dueCTA(subscription, now) != null || couldCTABecomeDue(subscription, now)
    }

    /**
     * Returns whether a CTA that is not due now could still become due in this process, once the
     * status in [subscription] is confirmed. That is the case while Pro is on, the status is
     * unconfirmed, and either the unconfirmed status already calls for a CTA at [now] or config says a
     * CTA could fire, by the startup gate's test, that has not been closed this cycle. When Pro is off
     * no status is fetched, so this is always false. It may read config under its lock, so call it off
     * the main thread.
     */
    fun couldCTABecomeDue(subscription: ProDataState, now: Instant): Boolean {
        if (!proStatusManager.isPostPro() || subscription.refreshState is State.Success) return false
        if (ctaForStatus(subscription.type, now) != null) return true
        return proStatusManager.homeCTAsConfigCouldFire().any { !hasSeen(it) }
    }

    private fun hasSeen(kind: Kind): Boolean = when (kind) {
        Kind.EXPIRING -> prefs.hasSeenProExpiring()
        Kind.EXPIRED -> prefs.hasSeenProExpired()
    }

    private fun wasCTAClosedWithin(duration: Duration): Boolean {
        val closedAt = prefStorage[CLOSED_AT]
        return closedAt > 0 && clock() - closedAt < duration.inWholeMilliseconds
    }

    companion object {
        private val CLOSED_AT = PreferenceKey.long("pro_expiry_cta_closed_at", 0L)
    }
}
