package org.session.libsession.utilities.recipients

import network.loki.messenger.libsession_util.PRIORITY_VISIBLE
import network.loki.messenger.libsession_util.util.ExpiryMode
import network.loki.messenger.libsession_util.util.GroupInfo
import network.loki.messenger.libsession_util.util.GroupMember
import network.loki.messenger.libsession_util.util.GroupMemberLimit
import network.loki.messenger.libsession_util.util.UserPic
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.session.libsession.messaging.open_groups.GroupMemberRole
import org.session.libsession.messaging.open_groups.OpenGroupApi
import org.session.libsession.utilities.Address
import org.session.libsession.utilities.recipients.RemoteFile.Companion.toRemoteFile
import org.session.libsignal.utilities.AccountId
import org.thoughtcrime.securesms.util.DateUtils.Companion.secondsToInstant
import java.time.Instant

/**
 * Represents different kind of data associated with different types of recipients.
 */
sealed interface RecipientData {
    val avatar: RemoteFile?
    val priority: Long
    val profileUpdatedAt: Instant?

    val proData: ProData?

    fun setProData(proData: ProData): RecipientData

    /**
     * Represents a group-like recipient, which can be a group or community.
     */
    sealed interface GroupLike : RecipientData {
        // The first member of this group, for profile picture assembly purposes.
        val firstMember: Recipient?

        // The second member of this group, for profile picture assembly purposes.
        val secondMember: Recipient?

        /**
         * Checks if the given user is an admin of this group or community.
         */
        fun hasAdmin(user: AccountId): Boolean

        /**
         * Determines if the admin crown should be shown for the given user.
         */
        fun shouldShowAdminCrown(user: AccountId): Boolean
    }

    data class Generic(
        val displayName: String = "",
        override val avatar: RemoteFile? = null,
        override val priority: Long = PRIORITY_VISIBLE,
        override val proData: ProData? = null,
        val acceptsBlindedCommunityMessageRequests: Boolean = false,
        override val profileUpdatedAt: Instant? = null,
    ) : RecipientData {
        override fun setProData(proData: ProData): Generic = copy(proData = proData)
    }

    data class BlindedContact(
        val displayName: String,
        override val avatar: RemoteFile.Encrypted?,
        override val priority: Long,
        override val proData: ProData?,
        val acceptsBlindedCommunityMessageRequests: Boolean,
        override val profileUpdatedAt: Instant?
    ) : RecipientData {
        override fun setProData(proData: ProData): BlindedContact = copy(proData = proData)
    }

    data class Community(
        val serverUrl: String,
        val serverPubKey: String,
        val room: String,
        val roomInfo: OpenGroupApi.RoomInfo?,
        override val priority: Long,
    ) : RecipientData, GroupLike {
        override val avatar: RemoteFile?
            get() = roomInfo?.details?.imageId?.let { RemoteFile.Community(
                communityServerBaseUrl = serverUrl,
                roomId = room,
                fileId = it)
            }

        val joinURL: String
            get() = serverUrl.toHttpUrl()
                .newBuilder()
                .addPathSegment(room)
                .addQueryParameter("public_key", serverPubKey)
                .build()
                .toString()

        override val firstMember: Recipient?
            get() = null

        override val secondMember: Recipient?
            get() = null

        override val profileUpdatedAt: Instant?
            get() = null

        override val proData: ProData?
            get() = null

        override fun setProData(proData: ProData): Community = this

        override fun hasAdmin(user: AccountId): Boolean {
            return roomInfo != null && (roomInfo.details.admins.contains(user.hexString) ||
                    roomInfo.details.moderators.contains(user.hexString) ||
                    roomInfo.details.hiddenAdmins.contains(user.hexString) ||
                    roomInfo.details.hiddenModerators.contains(user.hexString))
        }

        override fun shouldShowAdminCrown(user: AccountId): Boolean {
            return roomInfo != null && (roomInfo.details.admins.contains(user.hexString) ||
                    roomInfo.details.moderators.contains(user.hexString))
        }
    }

    /**
     * Yourself.
     */
    data class Self(
        val name: String,
        override val avatar: RemoteFile.Encrypted?,
        val expiryMode: ExpiryMode,
        override val priority: Long,
        override val proData: ProData?,
        override val profileUpdatedAt: Instant?
    ) : RecipientData {
        override fun setProData(proData: ProData): Self = copy(proData = proData)
    }

    /**
     * A recipient that was saved in your contact config.
     */
    data class Contact(
        private val configData: network.loki.messenger.libsession_util.util.Contact,
        override val proData: ProData?,
    ) : RecipientData {
        val name: String get() = configData.name
        val nickname: String? get() = configData.nickname.takeIf { it.isNotBlank() }
        val approved: Boolean get() = configData.approved
        val approvedMe: Boolean get() = configData.approvedMe
        val blocked: Boolean get() = configData.blocked
        val createdAt: Instant get() = Instant.ofEpochSecond(configData.createdEpochSeconds)
        override val priority: Long get() = configData.priority
        override val profileUpdatedAt: Instant? get() = configData.profileUpdatedEpochSeconds
            .secondsToInstant()

        val expiryMode: ExpiryMode get() = configData.expiryMode

        override val avatar: RemoteFile?
            get() = configData.profilePicture.toRemoteFile()

        val displayName: String
            get() = nickname?.takeIf { it.isNotBlank() } ?: name

        override fun setProData(proData: ProData): Contact = copy(proData = proData)
    }

    data class GroupMemberInfo(
        val address: Address.Standard,
        val name: String,
        val profilePic: UserPic?,
        val isAdmin: Boolean
    ) {
        constructor(member: GroupMember) : this(
            name = member.name,
            profilePic = member.profilePic(),
            address = Address.Standard(AccountId(member.accountId())),
            isAdmin = member.admin
        )
    }


    /**
     * Full group data that includes additional information that may not be present in the config.
     */
    data class Group(
        val name: String,
        private val groupInfo: GroupInfo.ClosedGroupInfo,
        override val avatar: RemoteFile.Encrypted?,
        val expiryMode: ExpiryMode,
        val members: List<GroupMemberInfo>,
        val description: String?,
        override val firstMember: Recipient?, // Used primarily to assemble the profile picture for the group.
        override val secondMember: Recipient?, // Used primarily to assemble the profile picture for the group.
        /**
         * The group's size, member limit and Pro status as libsession works them out, or null if
         * they couldn't be read.
         */
        val memberLimit: GroupMemberLimit? = null,
    ) : RecipientData, GroupLike {
        val approved: Boolean get() = !groupInfo.invited
        override val priority: Long get() = groupInfo.priority
        val isAdmin: Boolean get() = groupInfo.hasAdminKey()
        val kicked: Boolean get() = groupInfo.kicked
        val destroyed: Boolean get() = groupInfo.destroyed
        val shouldPoll: Boolean get() = groupInfo.shouldPoll
        override val proData: ProData? get() = null //todo LARGE GROUP hiding group pro status until we enable large groups
        val joinedAt: Instant get() = Instant.ofEpochSecond(groupInfo.joinedAtSecs)

        override val profileUpdatedAt: Instant?
            get() = null

        override fun hasAdmin(user: AccountId): Boolean {
            return members.any { it.address.accountId == user && it.isAdmin }
        }

        override fun shouldShowAdminCrown(user: AccountId): Boolean {
            return hasAdmin(user)
        }

        //todo LARGE GROUP hiding group pro status until we enable large groups
        override fun setProData(proData: ProData): Group = this //copy(proData = proData)
    }

    data class LegacyGroup(
        val name: String,
        override val priority: Long,
        val members: Map<AccountId, GroupMemberRole>,
        val isCurrentUserAdmin: Boolean,
        override val firstMember: Recipient, // Used primarily to assemble the profile picture for the group.
        override val secondMember: Recipient?, // Used primarily to assemble the profile picture for the group.
    ) : RecipientData, GroupLike {
        override val avatar: RemoteFile?
            get() = null

        override fun hasAdmin(user: AccountId): Boolean {
            return members[user]?.canModerate == true
        }

        override fun shouldShowAdminCrown(user: AccountId): Boolean {
            return members[user]?.shouldShowAdminCrown == true
        }

        override val profileUpdatedAt: Instant?
            get() = null

        override val proData: ProData?
            get() = null

        override fun setProData(proData: ProData): LegacyGroup = this
    }


    data class ProData(
        val showProBadge: Boolean,
    )
}