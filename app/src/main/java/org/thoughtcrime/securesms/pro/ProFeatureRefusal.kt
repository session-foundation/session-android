package org.thoughtcrime.securesms.pro

/**
 * How the app explains a Pro feature that it refused. [ProStatusManager.explainProFeatureRefusal] picks
 * one, and each gate maps it to its own dialogs.
 */
enum class ProFeatureRefusal {
    /**
     * The refusal does not come from a missing Pro plan, so the feature's own limit explains it. This is
     * the answer before Pro launches, and for an account with Pro access that is over even the Pro limit.
     */
    FEATURE_LIMIT,

    /**
     * The plan reads active but this device holds no usable proof, so the user is told that their Pro
     * status is being checked. The Pro CTA must not be shown, because it would sell the plan they hold.
     */
    CHECKING_PRO_STATUS,

    /** The plan does not read active, so the Pro CTA is shown. */
    OFFER_PRO,
}

/**
 * Returns how to explain a refused Pro feature, given whether Pro has launched ([postPro]), whether this
 * device has Pro access ([hasProAccess]) and whether the plan reads active ([planActive]).
 *
 * Access decides whether the feature is allowed, and the plan's state decides how a refusal is
 * explained. The two disagree while a subscriber's proof has not arrived, and that state is the only one
 * that gets [ProFeatureRefusal.CHECKING_PRO_STATUS].
 */
internal fun proFeatureRefusal(postPro: Boolean, hasProAccess: Boolean, planActive: Boolean): ProFeatureRefusal =
    when {
        !postPro -> ProFeatureRefusal.FEATURE_LIMIT
        planActive && hasProAccess -> ProFeatureRefusal.FEATURE_LIMIT
        planActive -> ProFeatureRefusal.CHECKING_PRO_STATUS
        else -> ProFeatureRefusal.OFFER_PRO
    }
