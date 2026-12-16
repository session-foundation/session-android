package org.thoughtcrime.securesms.groups

import android.content.Context
import dagger.Lazy
import network.loki.messenger.R
import network.loki.messenger.libsession_util.pro.ProConfig
import network.loki.messenger.libsession_util.protocol.SessionProtocol
import network.loki.messenger.libsession_util.util.GroupMember
import network.loki.messenger.libsession_util.util.GroupMemberLimit
import org.session.libsession.network.SnodeClock
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.GroupConfigs
import org.session.libsession.utilities.Phrase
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
     * Returns whether our plan reads as active. An admin whose plan is active is never offered Pro to
     * raise a group's limit, even when their proof isn't usable yet.
     */
    val planActive: Boolean get() = proStatusManager.get().proDataState.value.type is ProStatus.Active

    /** Returns whether our plan has expired, which picks the renew wording of the Pro CTA. */
    val planExpired: Boolean get() = proStatusManager.get().proDataState.value.type is ProStatus.Expired

    /** The member limit that libsession will give a group we create now. */
    fun newGroupLimit(creatorHasPro: Boolean): Int = newGroupMemberLimit(
        proEnabled = proEnabled,
        creatorHasPro = creatorHasPro,
        preProLimit = SessionProtocol.PRE_PRO_GROUP_MEMBER_LIMIT,
        standardLimit = SessionProtocol.STANDARD_GROUP_MEMBER_LIMIT,
        proLimit = SessionProtocol.PRO_GROUP_MEMBER_LIMIT,
    )

    val standardLimit: Int get() = SessionProtocol.STANDARD_GROUP_MEMBER_LIMIT
}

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

    /** The selection goes [over] the limit, which only has [room] left. */
    data class OverLimit(val over: Int, val room: Int) : AddMembersAction
}

/**
 * Returns what adding [selected] members that will all newly count does to a group with [status].
 */
fun addMembersAction(status: GroupMemberLimit, selected: Int, canRaise: Boolean): AddMembersAction {
    if (status.canAdd(selected)) return AddMembersAction.Add
    val over = status.count + selected - status.limit
    return if (canRaise) AddMembersAction.UpgradeToPro(over)
    else AddMembersAction.OverLimit(over = over, room = status.room)
}

/** Returns the message shown when members can't be added because of the group's [limit]. */
fun groupMemberLimitMessage(context: Context, limit: Int): String =
    Phrase.from(context, R.string.groupMemberLimitReached)
        .put(LIMIT_KEY, limit)
        .format()
        .toString()

/** The larger-groups Pro CTA to show, with the group's current [limit]. */
data class LargerGroupsCTAState(val expired: Boolean, val limit: Int)
