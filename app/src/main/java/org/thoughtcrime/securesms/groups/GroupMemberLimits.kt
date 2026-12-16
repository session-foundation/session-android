package org.thoughtcrime.securesms.groups

import android.content.Context
import dagger.Lazy
import network.loki.messenger.R
import network.loki.messenger.libsession_util.pro.ProConfig
import network.loki.messenger.libsession_util.pro.ProProof
import network.loki.messenger.libsession_util.protocol.SessionProtocol
import network.loki.messenger.libsession_util.util.GroupMember
import network.loki.messenger.libsession_util.util.GroupMemberLimit
import org.session.libsession.network.SnodeClock
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.GroupConfigs
import org.session.libsession.utilities.Phrase
import org.session.libsession.utilities.TextSecurePreferences
import org.session.libsession.utilities.StringSubstitutionConstants.LIMIT_KEY
import org.session.libsession.utilities.withGroupConfigs
import org.session.libsession.utilities.withUserConfigs
import org.session.libsignal.utilities.AccountId
import org.thoughtcrime.securesms.pro.ProBackendConfig
import org.thoughtcrime.securesms.pro.ProStatus
import org.thoughtcrime.securesms.pro.ProStatusManager
import org.thoughtcrime.securesms.pro.db.ProDatabase
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import java.time.Instant

/**
 * Supplies libsession with what it needs to work out a group's member limit: whether Session Pro is
 * enabled, the network-adjusted clock, the revocation list and the Pro backend's key.
 */
@Singleton
class GroupMemberLimits @Inject constructor(
    private val configFactory: Lazy<ConfigFactoryProtocol>,
    private val proStatusManager: Lazy<ProStatusManager>,
    private val snodeClock: Lazy<SnodeClock>,
    private val proDatabase: ProDatabase,
    private val proBackendConfig: Provider<ProBackendConfig>,
    private val prefs: TextSecurePreferences,
) {
    val proEnabled: Boolean get() = proStatusManager.get().isPostPro()

    fun statusOf(configs: GroupConfigs): GroupMemberLimit {
        val status = configs.groupInfo.memberLimit(
            members = configs.groupMembers,
            now = snodeClock.get().currentTime(),
            revocations = proDatabase.getRevocations(),
            // The key our own proofs are verified with, which a QA build may point at a development
            // backend. libsession's built-in production key would read every such proof as invalid.
            backendPubKey = proBackendConfig.get().ed25519PubKey,
        )
        // libsession always answers as if Pro were enabled. Every use of the status, from the badge
        // to the Pro offers, goes through here, so this is the one place that applies the pre-Pro
        // limit and hides the group's Pro status while Pro is disabled.
        return if (proEnabled) status else GroupMemberLimit(
            count = status.count,
            limit = SessionProtocol.PRE_PRO_GROUP_MEMBER_LIMIT,
            pro = false,
            proUntil = null,
        )
    }

    fun statusOf(groupId: AccountId): GroupMemberLimit =
        configFactory.get().withGroupConfigs(groupId, ::statusOf)

    /**
     * Returns our own Pro proof and its rotating key when the proof may be written into a group, or
     * null when Pro is disabled or we hold no proof that is valid now.
     */
    fun ownProConfigForGroups(): ProConfig? {
        if (proStatusManager.get().currentUserProProofForAccess() == null) return null
        return configFactory.get().withUserConfigs { it.userProfile.getProConfig() }
    }

    /**
     * Returns whether we hold a proof we could write into a group, for deciding what the group
     * screens offer.
     *
     * A QA build can mock our proof as absent, which makes a plan that reads active look like one
     * whose proof is still loading. The mock changes only this decision: whatever writes a proof
     * reads the real one through [ownProConfigForGroups], so a mocked proof is never stored.
     */
    fun hasProofForGroups(): Boolean =
        proofUsableForGroups(prefs.getDebugProAccessOverride(), hasRealProof = ownProConfigForGroups() != null)

    /** Returns whether a stored admin [proof] still makes its group Pro now. */
    fun upgradesNow(proof: ProProof): Boolean =
        isCurrentUpgrade(proof, snodeClock.get().currentTime(), proDatabase::isRevoked)

    /**
     * Returns whether our plan is in its grace period, read from the access expiry and grace period
     * the Pro backend syncs into our profile. A plan status worked out from those alone, before a
     * status fetch, reads as expired from the access expiry on, so it can't tell.
     */
    val planInGracePeriod: Boolean
        get() {
            val (accessExpiry, gracePeriod) = configFactory.get().withUserConfigs {
                it.userProfile.getProAccessExpiry() to it.userProfile.getProGracePeriod()
            }
            return inProGracePeriod(
                accessExpiry = accessExpiry?.let(Instant::ofEpochSecond),
                gracePeriod = gracePeriod,
                now = snodeClock.get().currentTime(),
            )
        }

    /**
     * Returns whether our plan reads as active. An admin whose plan is active is never offered Pro to
     * raise a group's limit, even when their proof isn't usable yet.
     */
    val planActive: Boolean get() = proStatusManager.get().proDataState.value.type is ProStatus.Active

    /** Returns whether our plan has expired, which picks the renew wording of the Pro CTA. */
    val planExpired: Boolean get() = proStatusManager.get().proDataState.value.type is ProStatus.Expired

    /** How [selected] members, the creator not included, stand against a new group's limit. */
    fun newGroupState(selected: Int): NewGroupLimitState = newGroupLimitState(
        selected = selected,
        proEnabled = proEnabled,
        hasProConfig = hasProofForGroups(),
        planActive = planActive,
        preProLimit = SessionProtocol.PRE_PRO_GROUP_MEMBER_LIMIT,
        standardLimit = SessionProtocol.STANDARD_GROUP_MEMBER_LIMIT,
        proLimit = SessionProtocol.PRO_GROUP_MEMBER_LIMIT,
    )

    val standardLimit: Int get() = SessionProtocol.STANDARD_GROUP_MEMBER_LIMIT

    val proLimit: Int get() = SessionProtocol.PRO_GROUP_MEMBER_LIMIT
}

/**
 * Returns whether the group screens may treat our proof as usable: we hold a real one, and the QA
 * access mock, when set, doesn't deny it.
 */
fun proofUsableForGroups(accessOverride: Boolean?, hasRealProof: Boolean): Boolean =
    accessOverride != false && hasRealProof

/**
 * Returns the limit a group created now will have: the pre-Pro limit while Pro is disabled, and
 * otherwise the Pro limit when the creator's proof goes into the group at creation.
 */
fun newGroupMemberLimit(
    proEnabled: Boolean,
    creatorHasPro: Boolean,
    preProLimit: Int,
    standardLimit: Int,
    proLimit: Int,
): Int = when {
    !proEnabled -> preProLimit
    creatorHasPro -> proLimit
    else -> standardLimit
}

/**
 * Returns how many of [ids] will count toward the group's limit once they are added, given each
 * id's current status in the group (null when the id isn't a member).
 *
 * A member marked for removal doesn't count toward the limit, so adding them back counts. A member
 * already in the group counts already and adds nothing.
 */
fun newlyCountingMembers(ids: Collection<String>, statusOf: (String) -> GroupMember.Status?): Int =
    ids.toSet().count { id ->
        when (statusOf(id)) {
            null,
            GroupMember.Status.REMOVED_UNKNOWN,
            GroupMember.Status.REMOVED,
            GroupMember.Status.REMOVED_INCLUDING_MESSAGES -> true
            else -> false
        }
    }

/**
 * Returns whether buying Pro would let us raise this group's limit: we are an admin, Pro is enabled,
 * the group isn't Pro already, and our plan doesn't read as active. A subscriber whose proof isn't
 * usable is never offered Pro, matching the other Pro limits.
 */
fun canRaiseGroupLimit(isAdmin: Boolean, proEnabled: Boolean, groupIsPro: Boolean, planActive: Boolean): Boolean =
    isAdmin && proEnabled && !groupIsPro && !planActive

/** How full a group is, which picks the colour of its member count and progress bar. */
enum class GroupCapacityLevel { NORMAL, NEARLY_FULL, FULL }

/**
 * Returns how full a group with [total] members is. The last fifth of the room before the limit is
 * "nearly full", whatever the limit, so 41 of 50, 81 of 100 and 241 of 300 all are.
 */
fun groupCapacityLevel(total: Int, limit: Int): GroupCapacityLevel = when {
    total >= limit -> GroupCapacityLevel.FULL
    total * 5 > limit * 4 -> GroupCapacityLevel.NEARLY_FULL
    else -> GroupCapacityLevel.NORMAL
}

/** What adding a selection of new members does. */
sealed interface AddMembersAction {
    /** The selection fits, so it can be added. */
    data object Add : AddMembersAction

    /** The selection goes [over] the limit, and buying Pro would let us raise it. */
    data class UpgradeToPro(val over: Int) : AddMembersAction

    /** The selection goes [over] the limit, and writing our proof into the group makes it fit. */
    data class UpgradeGroup(val over: Int) : AddMembersAction

    /**
     * The selection goes [over] the limit, and our Pro would raise it, but our plan is active while
     * our proof isn't usable yet, for instance while it is being fetched or renewed. Offering Pro to
     * someone already paying would look broken, so this says our Pro status is still being checked
     * instead.
     */
    data class ProLoading(val over: Int) : AddMembersAction

    /** The selection goes [over] the limit, which only has [room] left. */
    data class OverLimit(val over: Int, val room: Int) : AddMembersAction
}

/**
 * Returns what adding [selected] members that will all newly count does to a group with [status].
 * [upgradeLimit] is the limit the group would have if we wrote our proof into it, or null when we
 * can't. [pendingUpgradeLimit] is the limit our Pro would give the group once our proof is usable,
 * or null when that isn't what stands in the way, and [canRaise] says whether buying Pro would
 * raise the limit.
 */
fun addMembersAction(
    status: GroupMemberLimit,
    selected: Int,
    canRaise: Boolean,
    upgradeLimit: Int? = null,
    pendingUpgradeLimit: Int? = null,
): AddMembersAction {
    if (status.canAdd(selected)) return AddMembersAction.Add
    val total = status.count + selected
    val over = total - status.limit
    return when {
        upgradeLimit != null && total <= upgradeLimit -> AddMembersAction.UpgradeGroup(over)
        pendingUpgradeLimit != null && total <= pendingUpgradeLimit -> AddMembersAction.ProLoading(over)
        canRaise -> AddMembersAction.UpgradeToPro(over)
        else -> AddMembersAction.OverLimit(over = over, room = status.room)
    }
}

/**
 * Returns the limit a group would have if we wrote our proof into it, or null when we can't: we
 * must be an admin with a valid proof, and the group not Pro already.
 */
fun groupUpgradeLimit(isAdmin: Boolean, groupIsPro: Boolean, hasProConfig: Boolean, proLimit: Int): Int? =
    proLimit.takeIf { isAdmin && !groupIsPro && hasProConfig }

/** What the invite picker does with its selection once the larger-groups Pro CTA closes. */
enum class AfterLargerGroupsCTA {
    /** The selection fits, so it is invited. */
    INVITE,

    /** Our proof would make the selection fit, so the admin is asked to confirm upgrading the group. */
    CONFIRM_UPGRADE,

    /** Our plan reads active but its proof isn't usable yet, so the admin is told to wait for it. */
    CHECKING_PRO_STATUS,
}

/**
 * Returns what the invite picker does once the larger-groups Pro CTA closes, given what adding the
 * selection does now. Nothing happens when buying Pro wasn't completed, or wouldn't be enough, and
 * the picker shows its button as before.
 */
fun afterLargerGroupsCTA(action: AddMembersAction): AfterLargerGroupsCTA? = when (action) {
    AddMembersAction.Add -> AfterLargerGroupsCTA.INVITE
    is AddMembersAction.UpgradeGroup -> AfterLargerGroupsCTA.CONFIRM_UPGRADE
    is AddMembersAction.ProLoading -> AfterLargerGroupsCTA.CHECKING_PRO_STATUS
    is AddMembersAction.UpgradeToPro, is AddMembersAction.OverLimit -> null
}

/**
 * Returns the limit our Pro would give a group once our proof is usable, when that is all that
 * stands in the way: we are an admin, Pro is enabled, the group isn't Pro, and our plan reads as
 * active while we hold no proof valid now. Returns null otherwise.
 */
fun pendingGroupUpgradeLimit(
    isAdmin: Boolean,
    proEnabled: Boolean,
    groupIsPro: Boolean,
    hasProConfig: Boolean,
    planActive: Boolean,
    proLimit: Int,
): Int? = proLimit.takeIf { isAdmin && proEnabled && !groupIsPro && planActive && !hasProConfig }

/**
 * Returns whether a group being created with [totalMembers] members, the creator included, gets the
 * creator's Pro proof at creation. That happens only when the selection needs the Pro limit and the
 * creator has a proof to write.
 */
fun shouldUpgradeNewGroup(
    proEnabled: Boolean,
    hasProConfig: Boolean,
    totalMembers: Int,
    standardLimit: Int,
): Boolean = proEnabled && hasProConfig && totalMembers > standardLimit

/** Returns the message shown when members can't be added because of the group's [limit]. */
fun groupMemberLimitMessage(context: Context, limit: Int): String =
    Phrase.from(context, R.string.groupMemberLimitReached)
        .put(LIMIT_KEY, limit)
        .format()
        .toString()

/** The larger-groups Pro CTA to show, with the group's current [limit]. */
data class LargerGroupsCTAState(val expired: Boolean, val limit: Int)

/** How the members chosen for a new group stand against the limit it will have. */
data class NewGroupLimitState(
    /** The members chosen plus the creator. */
    val count: Int,
    val limit: Int,
    /** Whether the creator's proof goes into the group, which gives it the Pro limit. */
    val createAsPro: Boolean,
    val action: AddMembersAction,
    /** The line above the create button, if any. */
    val proNote: CreateGroupProNote? = null,
)

/** The line Create Group shows above its button for a creator with Pro. */
sealed interface CreateGroupProNote {
    /** The group is created as Pro, so members will see that the creator has Pro. */
    data object Visibility : CreateGroupProNote

    /** The selection fits [limit], the standard limit, and choosing more would create a Pro group. */
    data class Hint(val limit: Int) : CreateGroupProNote
}

/**
 * Returns how [selected] members, the creator not included, stand against the limit of a group
 * created now. The creator's own Pro raises the limit when the selection needs it; otherwise a
 * creator whose proof is still loading is told that their Pro status is being checked, and a
 * creator who could buy Pro is offered it.
 */
fun newGroupLimitState(
    selected: Int,
    proEnabled: Boolean,
    hasProConfig: Boolean,
    planActive: Boolean,
    preProLimit: Int,
    standardLimit: Int,
    proLimit: Int,
): NewGroupLimitState {
    val total = selected + 1
    val asPro = shouldUpgradeNewGroup(proEnabled, hasProConfig, total, standardLimit)
    val limit = newGroupMemberLimit(proEnabled, asPro, preProLimit, standardLimit, proLimit)
    val creatorOnly = GroupMemberLimit(count = 1, limit = limit, pro = asPro, proUntil = null)
    val canRaise = canRaiseGroupLimit(isAdmin = true, proEnabled = proEnabled, groupIsPro = asPro, planActive = planActive)
    val pendingUpgradeLimit = pendingGroupUpgradeLimit(
        isAdmin = true,
        proEnabled = proEnabled,
        groupIsPro = asPro,
        hasProConfig = hasProConfig,
        planActive = planActive,
        proLimit = proLimit,
    )
    val action = addMembersAction(creatorOnly, selected, canRaise, pendingUpgradeLimit = pendingUpgradeLimit)
    // A creator whose plan is active but whose proof is still loading counts as a Pro creator: past
    // the standard limit they see the Pro button, so below it they get the hint too.
    val proCreator = proEnabled && (hasProConfig || planActive)
    val proNote = when {
        action is AddMembersAction.OverLimit -> null
        asPro || action is AddMembersAction.ProLoading -> CreateGroupProNote.Visibility
        proCreator && action == AddMembersAction.Add -> CreateGroupProNote.Hint(standardLimit)
        else -> null
    }
    return NewGroupLimitState(
        count = total,
        limit = limit,
        createAsPro = asPro,
        action = action,
        proNote = proNote,
    )
}

/** What the Pro row in a group's settings shows, if anything. */
enum class GroupProRow {
    HIDDEN,

    /** "Upgrade Group", for an admin with a proof valid now. */
    UPGRADE,

    /**
     * "Upgrade Group", for an admin whose plan is active but whose proof isn't usable yet. Tapping it
     * says that our Pro status is being checked, rather than offering Pro to someone already
     * paying.
     */
    UPGRADE_LOADING,

    /** "Upgrade Group", offering Pro to an admin without an active plan. */
    OFFER_PRO,

    /** "Remove Pro", for an admin whose own proof is stored in a Pro group. */
    REMOVE_PRO,

    /** Tells a member that a group admin with Pro can raise the limit. */
    ASK_ADMIN,
}

/**
 * Returns what the Pro row in a group's settings shows. Nothing shows while Pro is disabled.
 *
 * In a Pro group, an admin whose own proof is stored can remove it. In a group that isn't Pro, every
 * admin can upgrade it, and any other member is pointed to the admins once the group is
 * [nearlyFull].
 */
fun groupProRow(
    proEnabled: Boolean,
    groupIsPro: Boolean,
    isAdmin: Boolean,
    ownProofStored: Boolean,
    hasProConfig: Boolean,
    planActive: Boolean,
    nearlyFull: Boolean,
): GroupProRow = when {
    !proEnabled -> GroupProRow.HIDDEN
    groupIsPro -> if (isAdmin && ownProofStored) GroupProRow.REMOVE_PRO else GroupProRow.HIDDEN
    isAdmin && hasProConfig -> GroupProRow.UPGRADE
    isAdmin && planActive -> GroupProRow.UPGRADE_LOADING
    isAdmin -> GroupProRow.OFFER_PRO
    nearlyFull -> GroupProRow.ASK_ADMIN
    else -> GroupProRow.HIDDEN
}
