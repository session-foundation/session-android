package org.thoughtcrime.securesms.groups

import androidx.annotation.VisibleForTesting
import android.content.Context
import com.google.protobuf.ByteString
import org.session.libsession.utilities.Phrase
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import network.loki.messenger.R
import network.loki.messenger.libsession_util.ED25519
import network.loki.messenger.libsession_util.Namespace
import network.loki.messenger.libsession_util.PRIORITY_VISIBLE
import network.loki.messenger.libsession_util.allWithStatus
import network.loki.messenger.libsession_util.util.Bytes.Companion.toBytes
import network.loki.messenger.libsession_util.util.Conversation
import network.loki.messenger.libsession_util.util.ExpiryMode
import network.loki.messenger.libsession_util.util.GroupInfo
import network.loki.messenger.libsession_util.util.GroupMember
import network.loki.messenger.libsession_util.util.UserPic
import org.session.libsession.database.MessageDataProvider
import org.session.libsession.database.StorageProtocol
import org.session.libsession.database.userAuth
import org.session.libsession.messaging.groups.GroupInviteException
import org.session.libsession.messaging.groups.GroupManagerV2
import org.session.libsession.messaging.groups.GroupMemberLimitException
import org.session.libsession.messaging.groups.GroupScope
import org.session.libsession.messaging.jobs.InviteContactsJob
import org.session.libsession.messaging.jobs.JobQueue
import org.session.libsession.messaging.messages.Destination
import org.session.libsession.messaging.messages.control.GroupUpdated
import org.session.libsession.messaging.sending_receiving.MessageSender
import org.session.libsession.messaging.utilities.MessageAuthentication.buildDeleteMemberContentSignature
import org.session.libsession.messaging.utilities.MessageAuthentication.buildInfoChangeSignature
import org.session.libsession.messaging.utilities.MessageAuthentication.buildMemberChangeSignature
import org.session.libsession.messaging.utilities.UpdateMessageData
import org.session.libsession.network.SnodeClock
import org.session.libsession.snode.OwnedSwarmAuth
import org.session.libsession.snode.SnodeMessage
import org.session.libsession.utilities.Address
import org.session.libsession.utilities.MutableGroupConfigs
import org.session.libsession.utilities.StringSubstitutionConstants.GROUP_NAME_KEY
import org.session.libsession.utilities.getGroup
import org.session.libsession.utilities.recipients.Recipient
import org.session.libsession.utilities.recipients.RecipientData
import org.session.libsession.utilities.waitUntilGroupConfigsPushed
import org.session.libsession.utilities.withGroupConfigs
import org.session.libsession.utilities.withMutableGroupConfigs
import org.session.libsession.utilities.withMutableUserConfigs
import org.session.libsession.utilities.withUserConfigs
import org.session.libsignal.utilities.AccountId
import org.session.libsignal.utilities.Base64
import org.session.libsignal.utilities.Log
import org.session.protos.SessionProtos.GroupUpdateDeleteMemberContentMessage
import org.session.protos.SessionProtos.GroupUpdateInfoChangeMessage.Type
import org.session.protos.SessionProtos.GroupUpdateInfoChangeMessage.newBuilder
import org.session.protos.SessionProtos.GroupUpdateInviteResponseMessage
import org.session.protos.SessionProtos.GroupUpdateMemberChangeMessage
import org.session.protos.SessionProtos.GroupUpdateMessage
import org.session.protos.SessionProtos.GroupUpdatePromoteMessage
import org.thoughtcrime.securesms.api.snode.BatchApi
import org.thoughtcrime.securesms.api.snode.DeleteMessageApi
import org.thoughtcrime.securesms.api.snode.SnodeApi
import org.thoughtcrime.securesms.api.snode.StoreMessageApi
import org.thoughtcrime.securesms.api.snode.UnrevokeSubKeyApi
import org.thoughtcrime.securesms.api.swarm.SwarmApiExecutor
import org.thoughtcrime.securesms.api.swarm.SwarmApiRequest
import org.thoughtcrime.securesms.api.swarm.execute
import org.thoughtcrime.securesms.configs.ConfigUploader
import org.thoughtcrime.securesms.database.LokiAPIDatabase
import org.thoughtcrime.securesms.database.LokiMessageDatabase
import org.thoughtcrime.securesms.database.MmsSmsDatabase
import org.thoughtcrime.securesms.database.ReceivedMessageHashDatabase
import org.thoughtcrime.securesms.database.RecipientRepository
import org.thoughtcrime.securesms.dependencies.ConfigFactory
import org.thoughtcrime.securesms.util.SessionMetaProtocol
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds

private const val TAG = "GroupManagerV2Impl"

data class MemberInvite(val id: AccountId, val shareHistory: Boolean)

/**
 * Gives the keys to the members in [invites], and returns the supplemental to store if any of them were
 * invited with history.
 *
 * A member invited with history gets the keys this device holds from the supplemental. A new key is issued
 * when a member is invited without history, who must not be able to read what came before. Issuing a
 * supplemental does not otherwise call for a rekey of its own: once enough of them build up, libsession
 * asks for one after a poll.
 *
 * The exception is a rekey still waiting to come back from the swarm, such as the one that follows removing
 * a member. Its key is not yet one this device holds, so the supplemental leaves it out, and a member
 * re-invited with history before it comes back could not read what is sent with that key. A rekey here
 * gives that member the newest key. It has the same generation as the pending one, so if that one has
 * already reached the swarm the two collide once both are loaded, and libsession then asks for the rekey
 * that settles it.
 */
internal fun MutableGroupConfigs.issueKeysForInvites(invites: List<MemberInvite>): ByteArray? {
    val withHistory = invites.filter { it.shareHistory }.map { it.id.hexString }
    val supplemental = if (withHistory.isEmpty()) null else groupKeys.supplementFor(withHistory)
    if (invites.any { !it.shareHistory } || (supplemental != null && groupKeys.pendingConfig() != null)) {
        rekey()
    }
    return supplemental
}

@Singleton
class GroupManagerV2Impl @Inject constructor(
    private val storage: StorageProtocol,
    private val configFactory: ConfigFactory,
    private val mmsSmsDatabase: MmsSmsDatabase,
    private val lokiDatabase: LokiMessageDatabase,
    @param:ApplicationContext val application: Context,
    private val clock: SnodeClock,
    private val messageDataProvider: MessageDataProvider,
    private val lokiAPIDatabase: LokiAPIDatabase,
    private val receivedMessageHashDatabase: ReceivedMessageHashDatabase,
    private val configUploader: ConfigUploader,
    private val scope: GroupScope,
    private val groupPollerManager: GroupPollerManager,
    private val recipientRepository: RecipientRepository,
    private val messageSender: MessageSender,
    private val inviteContactJobFactory: InviteContactsJob.Factory,
    private val swarmApiExecutor: SwarmApiExecutor,
    private val deleteMessageApiFactory: DeleteMessageApi.Factory,
    private val storeSnodeMessageApiFactory: StoreMessageApi.Factory,
    private val unrevokeSubKeyApiFactory: UnrevokeSubKeyApi.Factory,
    private val batchApiFactory: BatchApi.Factory,
    private val jobQueue: Provider<JobQueue>,
    private val groupMemberLimits: GroupMemberLimits,
) : GroupManagerV2 {
    private val dispatcher = Dispatchers.Default

    /**
     * The group keys namespace, read when it is needed and replaceable in tests, because libsession's
     * [Namespace] is a native class that a JVM unit test cannot load.
     */
    internal var groupKeysNamespace: () -> Int = { Namespace.GROUP_KEYS() }

    /**
     * Require admin access to a group, and return the admin key.
     *
     * @throws IllegalArgumentException if the group does not exist or no admin key is found.
     */
    private fun requireAdminAccess(group: AccountId): ByteArray {
        return checkNotNull(
            configFactory.getGroup(group)
                ?.adminKey
                ?.data
                ?.takeIf { it.isNotEmpty() }
        ) { "Only admin is allowed to invite members" }
    }

    // Comparator to sort group members, ensuring a consistent order.
    // This is more for the benefit of testing rather than correctness.
    private val groupMemberComparator: GroupMemberComparator get() =
        GroupMemberComparator(AccountId(requireNotNull(storage.getUserPublicKey()) { "User not logged in"}))

    override suspend fun createGroup(
        groupName: String,
        groupDescription: String,
        members: Set<AccountId>
    ): Recipient = withContext(dispatcher) {
        val ourAccountId =
            requireNotNull(storage.getUserPublicKey()) { "Our account ID is not available" }

        val groupCreationTimestamp = clock.currentTimeMillis()

        // Create a group in the user groups config
        val group = configFactory.withUserConfigs { configs ->
            configs.userGroups.createGroup()
                .copy(
                    name = groupName,
                    joinedAtSecs = TimeUnit.MILLISECONDS.toSeconds(groupCreationTimestamp)
                )
        }

        val adminKey = checkNotNull(group.adminKey?.data) { "Admin key is null for new group creation." }
        val groupId = AccountId(group.groupAccountId)

        val memberAsRecipients = members.mapNotNull {
            recipientRepository.getRecipient(Address.fromSerialized(it.hexString))
        }

        try {
            val newGroupConfigs = configFactory.createGroupConfigs(groupId, adminKey)

            // Update group's information
            newGroupConfigs.groupInfo.setName(groupName)
            newGroupConfigs.groupInfo.setDescription(groupDescription)

            // Add ourselves as admin first: libsession counts a proof only for a current admin.
            val (ourName, ourPic) = configFactory.withUserConfigs { configs ->
                configs.userProfile.getName().orEmpty() to configs.userProfile.getPic()
            }

            newGroupConfigs.groupMembers.set(
                newGroupConfigs.groupMembers.getOrConstruct(ourAccountId).apply {
                    setName(ourName)
                    setProfilePic(ourPic)
                    setPromotionAccepted()
                }
            )

            writeCreatorProofIfNeeded(newGroupConfigs, ourAccountId, totalMembers = members.size + 1)

            // Add members
            for (member in memberAsRecipients) {
                newGroupConfigs.groupMembers.set(
                    newGroupConfigs.groupMembers.getOrConstruct(member.address.toString()).apply {
                        // Must use the contact's original name because we are setting this info
                        // for other gorup members to see.
                        setName((member.data as? RecipientData.Contact)?.name.orEmpty())
                        setProfilePic(member.avatar?.toUserPic() ?: UserPic.DEFAULT)
                    }
                )
            }

            val limit = groupMemberLimits.statusOf(newGroupConfigs)
            if (limit.count > limit.limit) {
                throw GroupMemberLimitException(limit = limit.limit)
            }

            // Manually re-key to prevent issue with linked admin devices
            newGroupConfigs.rekey()

            // Make sure the initial group configs are pushed
            configUploader.pushGroupConfigsChangesIfNeeded(adminKey = adminKey, groupId = groupId, groupConfigAccess = { access ->
                access(newGroupConfigs)
            })

            // Now we can save it to our factory for further access
            configFactory.saveGroupConfigs(groupId, newGroupConfigs)

            // Once the group configs are created successfully, we add it to our config
            configFactory.withMutableUserConfigs { configs ->
                configs.userGroups.set(group)

                configs.convoInfoVolatile.set(
                    Conversation.ClosedGroup(
                        groupId.hexString,
                        groupCreationTimestamp,
                        false
                    )
                )
            }

            // Make sure a thread exists at this point as we will need it for successfully sending
            // control messages. Normally the thread will be created automatically but it's done
            // in the background. We have no way to know about the state of that async background process
            // hence we will need to create it manually here.
            check(storage.getOrCreateThreadIdFor(Address.fromSerialized(groupId.hexString)) != -1L) {
                "Failed to create a thread for the group"
            }

            val recipient = recipientRepository.getRecipient(Address.fromSerialized(groupId.hexString))

            // Invite members
            jobQueue.get().add(
                inviteContactJobFactory.create(
                    groupSessionId = groupId.hexString,
                    memberSessionIds = members.map { it.hexString }.toTypedArray(),
                    false
                )
            )

            // Also send a group update message
            sendGroupUpdateForAddingMembers(groupId, adminKey, members)

            recipient
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create group", e)

            throw e
        }
    }

    /**
     * Writes our proof into a group being created when its [totalMembers], ourselves included, need
     * the Pro limit. Choosing that many is the explicit request to create the group as Pro. We must
     * already be an admin of [configs], and no other member should be added yet.
     *
     * @return whether the proof was written.
     */
    @VisibleForTesting
    internal fun writeCreatorProofIfNeeded(configs: MutableGroupConfigs, ourAccountId: String, totalMembers: Int): Boolean {
        val ownProConfig = groupMemberLimits.ownProConfigForGroups()
        if (ownProConfig == null || !shouldUpgradeNewGroup(
                proEnabled = groupMemberLimits.proEnabled,
                hasProConfig = true,
                totalMembers = totalMembers,
                standardLimit = groupMemberLimits.standardLimit,
            )
        ) {
            return false
        }

        configs.groupInfo.setAdminProProof(
            adminSessionId = ourAccountId,
            proof = ownProConfig.proProof,
            rotatingPrivateKey = ownProConfig.rotatingPrivateKey.data,
        )
        return true
    }

    override suspend fun inviteMembers(
        group: AccountId,
        newMembers: List<AccountId>,
        shareHistory: Boolean,
        isReinvite: Boolean
    ): Unit = inviteMembersInternal(
        group = group,
        memberInvites = newMembers.map { MemberInvite(it, shareHistory) },
        isReinvite = isReinvite
    )

    override suspend fun reinviteMembers(
        group: AccountId,
        invites: List<MemberInvite>
    ): Unit = inviteMembersInternal(
        group = group,
        memberInvites = invites,
        isReinvite = true
    )

    private suspend fun inviteMembersInternal(
        group: AccountId,
        memberInvites: List<MemberInvite>,
        isReinvite: Boolean
    ): Unit = scope.launchAndWait(group, if (isReinvite) "Reinvite members" else "Invite members") {
        val adminKey = requireAdminAccess(group)
        val groupAuth = OwnedSwarmAuth.ofClosedGroup(group, adminKey)

        val batchApis = mutableListOf<SnodeApi<*>>()
        var supplemental: ByteArray? = null

        val subAccountTokens = configFactory.withMutableGroupConfigs(group) { configs ->
            val existingMembers = memberInvites.associate { invite ->
                invite.id.hexString to configs.groupMembers.get(invite.id.hexString)
            }
            val newlyCounting = newlyCountingMembers(existingMembers.keys) { hex ->
                existingMembers[hex]?.let(configs.groupMembers::status)
            }
            val limit = groupMemberLimits.statusOf(configs)
            if (!limit.canAdd(newlyCounting)) {
                throw GroupMemberLimitException(limit = limit.limit)
            }

            for ((id, shareHistory) in memberInvites) {
                val hex = id.hexString

                val existing = existingMembers[hex]
                val existingStatus = existing?.let(configs.groupMembers::status)

                val toSet = existing
                    ?.also { member ->
                        if (existingStatus == GroupMember.Status.INVITE_FAILED || existingStatus == GroupMember.Status.INVITE_SENT) {
                            member.setSupplement(shareHistory)
                        }
                    }
                    ?: configs.groupMembers.getOrConstruct(hex).also { member ->
                        val contact = configFactory.withUserConfigs { it.contacts.get(hex) }
                        member.setName(contact?.name.orEmpty())
                        member.setProfilePic(contact?.profilePicture ?: UserPic.DEFAULT)
                        member.setSupplement(shareHistory)
                    }

                // Someone who has already accepted must not be dragged back to "invited": this runs
                // for a re-invite too, and the member state we hold is the newer truth. InviteContactsJob
                // writes the send result over this a moment later, and skips the same members for the
                // same reason.
                val alreadyInGroup = existing != null && existingStatus != null &&
                        (existingStatus == GroupMember.Status.INVITE_ACCEPTED ||
                                existing.isAdminOrBeingPromoted(existingStatus))
                if (!alreadyInGroup) {
                    toSet.setInvited()
                }
                configs.groupMembers.set(toSet)
            }

            supplemental = configs.issueKeysForInvites(memberInvites)

            memberInvites.map { configs.groupKeys.getSubAccountToken(it.id.hexString) }
        }

        // Call un-revocate API on new members, in case they have been removed before
        batchApis += unrevokeSubKeyApiFactory.create(
            auth = groupAuth,
            subAccountTokens = subAccountTokens
        )

        // Call the API
        try {
            supplemental?.let { data ->
                // Another admin device that polls the supplemental may rekey once it has merged it, and the
                // rekey goes to the members it can see. The members config naming the new members is
                // stored first, so a device that finds the supplemental on the swarm finds them too.
                check(configFactory.waitUntilGroupConfigsPushed(group)) {
                    "The members config was not stored before the supplemental"
                }
                batchApis.add(
                    0,
                    storeSnodeMessageApiFactory.create(
                        namespace = groupKeysNamespace(),
                        message = SnodeMessage(
                            recipient = group.hexString,
                            data = Base64.encodeBytes(data),
                            ttl = SnodeMessage.CONFIG_TTL,
                            timestamp = clock.currentTimeMillis(),
                        ),
                        auth = groupAuth,
                    ),
                )
            }

            val response = swarmApiExecutor.execute(SwarmApiRequest(
                swarmPubKeyHex = group.hexString,
                api = batchApiFactory.createFromApis(batchApis)
            ))

            // Make sure every request is successful
            response.requireAllRequestsSuccessful("Failed to invite members")

            // Wait for the group configs to be pushed
            configFactory.waitUntilGroupConfigsPushed(group)
        } catch (e: Exception) {
            // Update every member's status to "invite failed" and return group name
            val groupName = configFactory.withMutableGroupConfigs(group) { configs ->
                for ((id, _) in memberInvites) {
                    configs.groupMembers.get(id.hexString)?.apply {
                        setInviteFailed()
                        configs.groupMembers.set(this)
                    }
                }
                configs.groupInfo.getName().orEmpty()
            }

            Log.w(TAG, "Failed to invite members to group $group", e)

            throw GroupInviteException(
                isPromotion = false,
                inviteeAccountIds = memberInvites.map { it.id.hexString },
                groupName = groupName,
                underlying = e,
                isReinvite = isReinvite
            )
        } finally {
            // Send a group update message to the group telling members someone has been invited
            if (!isReinvite) {
                sendGroupUpdateForAddingMembers(
                    group,
                    adminKey,
                    memberInvites.map { it.id },
                    shareHistory = memberInvites.any { it.shareHistory }) // This is the same for all members/contact invited
            }
        }

        // Send the invitation message to the new members
        jobQueue.get().add(
            inviteContactJobFactory.create(
                groupSessionId = group.hexString,
                memberSessionIds = memberInvites.map { it.id.hexString }.toTypedArray(),
                isReinvite = isReinvite
            )
        )
    }

    /**
     * Send a group update message to the group telling members someone has been invited.
     */
    private fun sendGroupUpdateForAddingMembers(
        group: AccountId,
        adminKey: ByteArray,
        newMembers: Collection<AccountId>,
        shareHistory : Boolean = false
    ) {
        val timestamp = clock.currentTimeMillis()
        val signature = ED25519.sign(
            message = buildMemberChangeSignature(GroupUpdateMemberChangeMessage.Type.ADDED, timestamp),
            ed25519PrivateKey = adminKey
        )

        val updatedMessage = GroupUpdated(
            GroupUpdateMessage.newBuilder()
                .setMemberChangeMessage(
                    GroupUpdateMemberChangeMessage.newBuilder()
                        .addAllMemberSessionIds(newMembers.sortedWith(groupMemberComparator).map { it.hexString })
                        .setType(GroupUpdateMemberChangeMessage.Type.ADDED)
                        .setAdminSignature(ByteString.copyFrom(signature))
                        .setHistoryShared(shareHistory)
                )
                .build()
        ).apply { this.sentTimestamp = timestamp }

        messageSender.send(updatedMessage, Address.fromSerialized(group.hexString))
        storage.insertGroupInfoChange(updatedMessage, group)
    }

    override suspend fun removeMembers(
        groupAccountId: AccountId,
        removedMembers: List<AccountId>,
        removeMessages: Boolean
    ) {
        val adminKey = requireAdminAccess(groupAccountId)

        // Update the config to mark this member as "removed"
        flagMembersForRemoval(
            group = groupAccountId,
            groupAdminKey = adminKey,
            members = removedMembers,
            alsoRemoveMembersMessage = removeMessages,
        )

        val timestamp = clock.currentTimeMillis()
        val signature = ED25519.sign(
            message = buildMemberChangeSignature(
                GroupUpdateMemberChangeMessage.Type.REMOVED,
                timestamp
            ),
            ed25519PrivateKey = adminKey
        )

        val updateMessage = GroupUpdateMessage.newBuilder()
            .setMemberChangeMessage(
                GroupUpdateMemberChangeMessage.newBuilder()
                    .addAllMemberSessionIds(removedMembers.sortedWith(groupMemberComparator).map { it.hexString })
                    .setType(GroupUpdateMemberChangeMessage.Type.REMOVED)
                    .setAdminSignature(ByteString.copyFrom(signature))
            )
            .build()
        val message = GroupUpdated(
            updateMessage
        ).apply { sentTimestamp = timestamp }

        messageSender.send(message, Address.fromSerialized(groupAccountId.hexString))
        storage.insertGroupInfoChange(message, groupAccountId)
    }

    override suspend fun removeMemberMessages(
        groupAccountId: AccountId,
        members: List<AccountId>
    ): Unit = scope.launchAndWait(groupAccountId, "Remove member messages") {
        val messagesToDelete = mutableListOf<String>()

        val threadId = storage.getThreadId(Address.fromSerialized(groupAccountId.hexString))
        if (threadId != null) {
            for (member in members) {
                for (msg in mmsSmsDatabase.getUserMessages(threadId, member.hexString)) {
                    val serverHash = lokiDatabase.getMessageServerHash(msg.messageId)
                    if (serverHash != null) {
                        messagesToDelete.add(serverHash)
                    }
                }

                storage.deleteMessagesByUser(threadId, member.hexString)
            }
        }

        if (messagesToDelete.isEmpty()) {
            return@launchAndWait
        }

        val groupAdminAuth = configFactory.getGroup(groupAccountId)?.adminKey?.data?.let {
            OwnedSwarmAuth.ofClosedGroup(groupAccountId, it)
        } ?: return@launchAndWait

        swarmApiExecutor.execute(
            SwarmApiRequest(
                swarmPubKeyHex = groupAccountId.hexString,
                api = deleteMessageApiFactory.create(
                    messageHashes = messagesToDelete,
                    swarmAuth = groupAdminAuth
                )
            )
        )
    }

    override suspend fun clearAllMessagesForEveryone(groupAccountId: AccountId, deletedHashes: List<String?>) {
        // only admins can perform these tasks
        val groupAdminAuth = configFactory.getGroup(groupAccountId)?.adminKey?.data?.let {
            OwnedSwarmAuth.ofClosedGroup(groupAccountId, it)
        } ?: return

        // change the delete_before
        configFactory.withMutableGroupConfigs(groupAccountId) { configs ->
            configs.groupInfo.setDeleteBefore(clock.currentTimeSeconds())
        }

        // remove messages from swarm sessionClient.deleteMessage
        val cleanedHashes: List<String> = deletedHashes.filter { !it.isNullOrEmpty() }.filterNotNull()
        if (cleanedHashes.isNotEmpty()) {
            swarmApiExecutor.execute(
                SwarmApiRequest(
                    swarmPubKeyHex = groupAccountId.hexString,
                    api = deleteMessageApiFactory.create(
                        messageHashes = cleanedHashes,
                        swarmAuth = groupAdminAuth
                    )
                )
            )
        }
    }

    override suspend fun handleMemberLeftMessage(memberId: AccountId, group: AccountId) = scope.launchAndWait(group, "Handle member left message") {
        val closedGroup = configFactory.getGroup(group) ?: return@launchAndWait
        val groupAdminKey = closedGroup.adminKey?.data

        if (groupAdminKey != null) {
            flagMembersForRemoval(
                group = group,
                groupAdminKey = groupAdminKey,
                members = listOf(memberId),
                alsoRemoveMembersMessage = false,
            )
        }
    }

    override suspend fun leaveGroup(groupId: AccountId, deleteGroup : Boolean) {
        // Insert the control message immediately so we can see the leaving message
        storage.insertGroupInfoLeaving(groupId)

        // The group leaving work could start or wait depend on the network condition
        GroupLeavingWorker.schedule(context = application, groupId, deleteGroup)
    }

    override suspend fun promoteMember(
        group: AccountId,
        members: List<AccountId>,
        isRepromote: Boolean
    ): Unit = scope.launchAndWait(group, "Promote member") {
        supervisorScope {
            val adminKey = requireAdminAccess(group)
            val groupName = configFactory.withMutableGroupConfigs(group) { configs ->
                // Update the group member's promotion status
                members.asSequence()
                    .mapNotNull { configs.groupMembers.get(it.hexString) }
                    .onEach(GroupMember::setPromotionSent)
                    .forEach(configs.groupMembers::set)

                configs.groupInfo.getName()
            }

            // Ensure this push is complete before promotion messages go out
            withTimeoutOrNull(10.seconds) {
                configFactory.waitUntilGroupConfigsPushed(group)
            }

            // Build a group update message to the group telling members someone has been promoted
            val timestamp = clock.currentTimeMillis()
            val signature = ED25519.sign(
                message = buildMemberChangeSignature(
                    GroupUpdateMemberChangeMessage.Type.PROMOTED,
                    timestamp
                ),
                ed25519PrivateKey = adminKey
            )

            val message = GroupUpdated(
                GroupUpdateMessage.newBuilder()
                    .setMemberChangeMessage(
                        GroupUpdateMemberChangeMessage.newBuilder()
                            .addAllMemberSessionIds(
                                members.sortedWith(groupMemberComparator).map { it.hexString })
                            .setType(GroupUpdateMemberChangeMessage.Type.PROMOTED)
                            .setAdminSignature(ByteString.copyFrom(signature))
                    )
                    .build()
            ).apply {
                sentTimestamp = timestamp
            }

            if (!isRepromote) {
                // Insert the message locally immediately so we can see the incoming change
                // The same message will be sent later to the group
                storage.insertGroupInfoChange(message, group)
            }

            // Send out the promote message to the members concurrently
            val promotionDeferred = members.associateWith { member ->
                async {
                    // The promotion message shouldn't be persisted to avoid being retried automatically
                    messageSender.sendNonDurably(
                        message = GroupUpdated(
                            GroupUpdateMessage.newBuilder()
                                .setPromoteMessage(
                                    GroupUpdatePromoteMessage.newBuilder()
                                        .setGroupIdentitySeed(ByteString.copyFrom(adminKey).substring(0, 32))
                                        .setName(groupName)
                                )
                                .build()
                        ),
                        address = Address.fromSerialized(member.hexString),
                        isSyncMessage = false,
                    )
                }
            }

            // Wait and gather all the promote message sending result into a result map
            val promotedByMemberIDs = promotionDeferred
                .mapValues { (_, deferred) ->
                    runCatching { deferred.await() }
                }

            // Update each member's status
            configFactory.withMutableGroupConfigs(group) { configs ->
                promotedByMemberIDs.asSequence()
                    .mapNotNull { (member, result) ->
                        configs.groupMembers.get(member.hexString)?.apply {
                            if (result.isFailure) {
                                setPromotionFailed()
                            }
                        }
                    }
                    .forEach(configs.groupMembers::set)
            }

            if (!isRepromote) {
                messageSender.sendAndAwait(message, Address.fromSerialized(group.hexString))
            }

            val failedMembers = promotedByMemberIDs
                .filterValues { it.isFailure }
                .keys
                .map { it.hexString }

            if (failedMembers.isNotEmpty()) {
                val cause = promotedByMemberIDs.values
                    .firstOrNull { it.isFailure }?.exceptionOrNull()
                    ?: RuntimeException("Failed to promote ${failedMembers.size} member(s)")

                throw GroupInviteException(
                    isPromotion = true,
                    inviteeAccountIds = failedMembers,
                    groupName = groupName ?: "",
                    isReinvite = isRepromote,
                    underlying = cause
                )
            }
        }
    }

    /**
     * Mark this member as "removed" in the group config.
     *
     * [RemoveGroupMemberHandler] should be able to pick up the config changes and remove the member from the group.
     */
    private fun flagMembersForRemoval(
        group: AccountId,
        groupAdminKey: ByteArray, // Not used ATM required here for verification purpose
        members: List<AccountId>,
        alsoRemoveMembersMessage: Boolean,
    ) {
        configFactory.withMutableGroupConfigs(group) { configs ->
            for (member in members) {
                val memberConfig = configs.groupMembers.get(member.hexString)
                if (memberConfig != null) {
                    configs.groupMembers.set(memberConfig.apply {
                        setRemoved(alsoRemoveMembersMessage)
                    })
                }
            }
        }
    }

    override suspend fun respondToInvitation(groupId: AccountId, approved: Boolean): Unit? =
        scope.launchAndWait(groupId, "Respond to invitation") {
            val group = requireNotNull(
                configFactory.withUserConfigs { it.userGroups.getClosedGroup(groupId.hexString) }
            ) { "User groups config is not available" }

            val threadId =
                checkNotNull(storage.getThreadId(Address.fromSerialized(groupId.hexString))) {
                    "No thread has been created for the group"
                }

            val groupInviteMessageHash = lokiDatabase.groupInviteMessageHash(threadId)

            // Whether approved or not, delete the invite
            lokiDatabase.deleteGroupInviteReferrer(threadId)

            storage.clearMessages(threadId)

            if (approved) {
                approveGroupInvite(group, groupInviteMessageHash)
            } else {
                configFactory.withMutableUserConfigs {
                    it.userGroups.eraseClosedGroup(groupId.hexString)
                    it.convoInfoVolatile.eraseClosedGroup(groupId.hexString)
                }

                if (groupInviteMessageHash != null) {
                    val auth = requireNotNull(storage.userAuth)

                    swarmApiExecutor.execute(
                        SwarmApiRequest(
                            swarmPubKeyHex = auth.accountId.hexString,
                            api = deleteMessageApiFactory.create(
                                messageHashes = listOf(groupInviteMessageHash),
                                swarmAuth = auth
                            )
                        )
                    )
                }
            }
        }

    /**
     * Tells the inviting admin we are in the group, and drops the invitation from our swarm.
     *
     * Split out of [approveGroupInvite] for the case where we are already a member: the parts of
     * approval that write our membership must not run again, but the parts the admin depends on
     * must.
     */
    private suspend fun acknowledgeInvitation(
        group: GroupInfo.ClosedGroupInfo,
        inviteMessageHash: String?
    ) {
        if (group.adminKey == null) {
            val inviteResponse = GroupUpdateInviteResponseMessage.newBuilder()
                .setIsApproved(true)
            val responseData = GroupUpdateMessage.newBuilder()
                .setInviteResponse(inviteResponse)

            runCatching {
                messageSender.sendNonDurably(
                    GroupUpdated(responseData.build()),
                    Destination.ClosedGroup(group.groupAccountId),
                    isSyncMessage = false
                )
            }
        }

        deleteInviteMessage(inviteMessageHash)
    }

    private suspend fun deleteInviteMessage(inviteMessageHash: String?) {
        if (inviteMessageHash == null) return

        val auth = requireNotNull(storage.userAuth)
        swarmApiExecutor.execute(
            SwarmApiRequest(
                swarmPubKeyHex = auth.accountId.hexString,
                api = deleteMessageApiFactory.create(
                    messageHashes = listOf(inviteMessageHash),
                    swarmAuth = auth
                )
            )
        )
    }

    private suspend fun approveGroupInvite(
        group: GroupInfo.ClosedGroupInfo,
        inviteMessageHash: String?
    ) {
        val key = requireNotNull(storage.getUserPublicKey()) {
            "Our account ID is not available"
        }

        // Clear the invited flag of the group in the config. joinedAtSecs keeps the invitation's
        // time when there is one; see handleInvitation.
        configFactory.withMutableUserConfigs { configs ->
            configs.userGroups.set(group.copy(
                invited = false,
                joinedAtSecs = group.joinedAtSecs.takeIf { it > 0 }
                    ?: TimeUnit.MILLISECONDS.toSeconds(clock.currentTimeMillis())
            ))
        }

        // We need to wait until we have the first data polled from the poller, otherwise
        // we won't have the necessary configs to send invite response/or do anything else.
        // We can't hang on here forever if things don't work out, bail out if it's the case.
        requireNotNull(withTimeoutOrNull(20_000L) {
            // We must tell the poller to poll once, as we could have received this invitation
            // in the background where the poller isn't running
            val groupId = AccountId(group.groupAccountId)
            groupPollerManager.pollOnce(groupId)

            groupPollerManager.watchGroupPollingState(groupId)
                .filter { it.lastPolledResult?.isSuccess == true }
                .first()
        }) {
            "Timeout waiting for first group polling to complete"
        }

        val adminKey = group.adminKey?.data
        if (adminKey == null) {
            // Send an invite response to the group if we are invited as a regular member
            val inviteResponse = GroupUpdateInviteResponseMessage.newBuilder()
                .setIsApproved(true)
            val responseData = GroupUpdateMessage.newBuilder()
                .setInviteResponse(inviteResponse)
            val responseMessage = GroupUpdated(responseData.build())
            // this will fail the first couple of times :)
            runCatching {
                messageSender.sendNonDurably(
                    responseMessage,
                    Destination.ClosedGroup(group.groupAccountId),
                    isSyncMessage = false
                )
            }
        } else {
            // If we are invited as admin, we can just update the group info ourselves
            configFactory.withMutableGroupConfigs(AccountId(group.groupAccountId)) { configs ->
                configs.groupKeys.loadAdminKey(adminKey)

                configs.groupMembers.get(key)?.let { member ->
                    configs.groupMembers.set(member.apply {
                        setPromotionAccepted()
                    })
                }

                Unit
            }
        }

        // Delete the invite once we have approved
        deleteInviteMessage(inviteMessageHash)
    }

    override suspend fun handleInvitation(
        groupId: AccountId,
        groupName: String,
        authData: ByteArray,
        inviter: AccountId,
        inviterName: String?,
        inviteMessageHash: String,
        inviteMessageTimestamp: Long,
    ): Unit = scope.launchAndWait(groupId, "Handle invitation") {
        handleInvitation(
            groupId = groupId,
            groupName = groupName,
            authDataOrAdminSeed = authData,
            fromPromotion = false,
            inviter = inviter,
            inviterName = inviterName,
            inviteMessageTimestamp = inviteMessageTimestamp,
            inviteMessageHash = inviteMessageHash,
        )
    }

    override suspend fun handlePromotion(
        groupId: AccountId,
        groupName: String,
        adminKeySeed: ByteArray,
        promoter: AccountId,
        promoterName: String?,
        promoteMessageHash: String,
        promoteMessageTimestamp: Long,
    ): Unit = scope.launchAndWait(groupId, "Handle promotion") {
        val userAuth = requireNotNull(storage.userAuth) { "No current user available" }
        val group = configFactory.getGroup(groupId)

        if (group == null) {
            // If we haven't got the group in the config, it could mean that we haven't
            // processed the invitation, or the invitation message is lost. We'll need to
            // go through the invitation process again.
            handleInvitation(
                groupId = groupId,
                groupName = groupName,
                authDataOrAdminSeed = adminKeySeed,
                fromPromotion = true,
                inviter = promoter,
                inviterName = promoterName,
                inviteMessageTimestamp = promoteMessageTimestamp,
                inviteMessageHash = promoteMessageHash
            )
        } else {
            // If we have the group in the config, we can just update the admin key
            val adminKey = GroupInfo.ClosedGroupInfo.adminKeyFromSeed(adminKeySeed)

            configFactory.withMutableUserConfigs {
                it.userGroups.set(group.copy(adminKey = adminKey.toBytes()))
            }

            // Update our promote state
            configFactory.withMutableGroupConfigs(
                groupId = groupId
            ) { configs ->
                configs.groupKeys.loadAdminKey(adminKey)

                configs.groupMembers.get(userAuth.accountId.hexString)?.let { member ->
                    member.setPromotionAccepted()
                    configs.groupMembers.set(member)
                }
            }

            // Remove lastHash so we can receive all the messages in the past
            lokiAPIDatabase.clearLastMessageHashes(groupId.hexString)
        }

        // Delete the promotion message remotely
        swarmApiExecutor.execute(
            SwarmApiRequest(
                swarmPubKeyHex = userAuth.accountId.hexString,
                api = deleteMessageApiFactory.create(
                    messageHashes = listOf(promoteMessageHash),
                    swarmAuth = userAuth
                )
            )
        )
    }

    /**
     * Handle an invitation to a group.
     *
     * @param groupId the group ID
     * @param groupName the group name
     * @param authDataOrAdminSeed the auth data or admin key. If this is an invitation, this is the auth data, if this is a promotion, this is the admin key.
     * @param fromPromotion true if this is a promotion, false if this is an invitation
     * @param inviter the invite message sender
     * @return The newly created group info if the invitation is processed, null otherwise.
     */
    private suspend fun handleInvitation(
        groupId: AccountId,
        groupName: String,
        authDataOrAdminSeed: ByteArray,
        fromPromotion: Boolean,
        inviter: AccountId,
        inviterName: String?,
        inviteMessageTimestamp: Long,
        inviteMessageHash: String,
    ) {
        val existing = configFactory.getGroup(groupId)
        if (existing != null && !existing.invited && !existing.kicked && !existing.destroyed) {
            // Rebuilding ClosedGroupInfo for a group we are already in would put us back to
            // "invited". Kicked or destroyed deliberately fall through:
            // a fresh invitation is how we get back in, and that does need the rebuild.
            //
            // The invitation still has to be answered, though. Our invite response is sent once and
            // its failure is swallowed, and the admin marks us accepted only on receiving it, so an
            // admin whose copy was lost sees us as invited forever and re-inviting is the only
            // repair they have. Answering without rebuilding keeps both halves.
            //
            // The invite's time is still recorded as the join time. An admin that re-invites us may have
            // removed us first, and that kick can arrive after the re-invite, by poll or by push. Only a
            // join time from this invite lets it be told apart from a kick sent after the re-invite.
            Log.d(TAG, "Already in this group - answering the invitation without rebuilding it")
            val rejoined = existing.copy(joinedAtSecs = TimeUnit.MILLISECONDS.toSeconds(inviteMessageTimestamp))
            configFactory.withMutableUserConfigs { it.userGroups.set(rejoined) }
            acknowledgeInvitation(rejoined, inviteMessageHash)
            return
        }

        val address = Address.fromSerialized(groupId.hexString)
        val inviterRecipient = recipientRepository.getRecipient(Address.fromSerialized(inviter.hexString))

        val shouldAutoApprove = inviterRecipient.approved
        val closedGroupInfo = GroupInfo.ClosedGroupInfo(
            groupAccountId = groupId.hexString,
            adminKey = authDataOrAdminSeed.takeIf { fromPromotion }?.let { GroupInfo.ClosedGroupInfo.adminKeyFromSeed(it) }?.toBytes(),
            authData = authDataOrAdminSeed.takeIf { !fromPromotion }?.toBytes(),
            priority = PRIORITY_VISIBLE,
            invited = !shouldAutoApprove,
            name = groupName,
            destroyed = false,
            // The time the invitation was sent, not when we accept it, as on the other clients. For an
            // invite that is the time its admin signature covers; a promotion is not signed that way, and its
            // sent time is used. Only the invitation separates a kick from an earlier membership (stored
            // before it) from one made while it was still pending (stored after). A group approved at once is
            // polled from this write, so the time is written here rather than only on approval.
            joinedAtSecs = TimeUnit.MILLISECONDS.toSeconds(inviteMessageTimestamp),
            kicked = false,
        )

        configFactory.withMutableUserConfigs {
            it.userGroups.set(closedGroupInfo)
        }

        val groupThreadId = storage.getOrCreateThreadIdFor(address)

        if (shouldAutoApprove) {
            approveGroupInvite(closedGroupInfo, inviteMessageHash)
        } else {
            lokiDatabase.addGroupInviteReferrer(groupThreadId, inviter.hexString, inviteMessageHash)
            storage.insertGroupInviteControlMessage(
                sentTimestamp = inviteMessageTimestamp,
                senderPublicKey = inviter.hexString,
                senderName = inviterName,
                closedGroup = groupId,
                groupName = groupName
            )
        }
    }

    override suspend fun handleInviteResponse(
        groupId: AccountId,
        sender: AccountId,
        approved: Boolean
    ): Unit = scope.launchAndWait(groupId, "Handle invite response") {
        if (!approved) {
            // We should only see approved coming through
            return@launchAndWait
        }

        val adminKey = configFactory.getGroup(groupId)?.adminKey
        if (adminKey == null || adminKey.data.isEmpty()) {
            return@launchAndWait // We don't have the admin key, we can't process the invite response
        }

        configFactory.withMutableGroupConfigs(groupId) { configs ->
            val member = configs.groupMembers.get(sender.hexString)
            if (member != null) {
                configs.groupMembers.set(member.apply {
                    setInviteAccepted()
                })
            } else {
                Log.e(TAG, "User wasn't in the group membership to add!")
            }
        }
    }

    override suspend fun handleKicked(groupId: AccountId): Unit = scope.launchAndWait(groupId, "Handle kicked") {
        Log.d(TAG, "We were kicked from the group, delete and stop polling")

        val userId = requireNotNull(storage.getUserPublicKey()) { "No current user available" }
        val group = configFactory.getGroup(groupId) ?: return@launchAndWait

        // Retrieve the group name one last time from the group info,
        // as we are going to clear the keys, we won't have the chance to
        // read the group name anymore.
        val groupName = configFactory.withGroupConfigs(groupId) { configs ->
            configs.groupInfo.getName()
        } ?: group.name

        configFactory.withMutableUserConfigs {
            it.userGroups.set(
                group.copy(
                    kicked = true,
                    name = groupName
                )
            )
        }

        // Clear all messages in the group
        val threadId = storage.getThreadId(Address.fromSerialized(groupId.hexString))
        if (threadId != null) {
            storage.clearMessages(threadId)
        }

        // Clear all polling states
        lokiAPIDatabase.clearLastMessageHashes(groupId.hexString)
        receivedMessageHashDatabase.removeAllByPublicKey(groupId.hexString)
        SessionMetaProtocol.clearReceivedMessages()

        configFactory.deleteGroupConfigs(groupId)
    }

    override suspend fun setName(groupId: AccountId, newName: String): Unit =
        scope.launchAndWait(groupId, "Set group name") {
            val adminKey = requireAdminAccess(groupId)

            val nameChanged = configFactory.withMutableGroupConfigs(groupId) { configs ->
                if (configs.groupInfo.getName() != newName) {
                    configs.groupInfo.setName(newName)
                    true
                } else {
                    false
                }
            }

            if (!nameChanged) {
                return@launchAndWait
            }

            val timestamp = clock.currentTimeMillis()
            val signature = ED25519.sign(
                message = buildInfoChangeSignature(Type.NAME, timestamp),
                ed25519PrivateKey = adminKey
            )

            val message = GroupUpdated(
                GroupUpdateMessage.newBuilder()
                    .setInfoChangeMessage(
                        newBuilder()
                            .setUpdatedName(newName)
                            .setType(Type.NAME)
                            .setAdminSignature(ByteString.copyFrom(signature))
                    )
                    .build()
            ).apply {
                sentTimestamp = timestamp
            }

            storage.insertGroupInfoChange(message, groupId)
            messageSender.sendAndAwait(message, Address.fromSerialized(groupId.hexString))
        }

    override suspend fun setDescription(groupId: AccountId, newDescription: String): Unit =
        scope.launchAndWait(groupId, "Set group description") {
            requireAdminAccess(groupId)

            configFactory.withMutableGroupConfigs(groupId) { configs ->
                if (configs.groupInfo.getDescription() != newDescription) {
                    configs.groupInfo.setDescription(newDescription)
                }
            }
        }

    override suspend fun requestMessageDeletion(
        groupId: AccountId,
        messageHashes: Set<String>
    ): Unit = scope.launchAndWait(groupId, "Request message deletion") {
        // To delete messages from a group, there are a few considerations:
        // 1. Messages are stored on every member's device, we need a way to ask them to delete their stored messages
        // 2. Messages are also stored on the group swarm, only the group admin can delete them
        // So we will send a group message to ask members to delete the messages,
        // meanwhile, if we are admin we can just delete those messages from the group swarm, and otherwise
        // the admins can pick up the group message and delete the messages on our behalf.

        val group = requireNotNull(configFactory.getGroup(groupId)) {
            "Group doesn't exist"
        }
        val userPubKey = requireNotNull(storage.getUserPublicKey()) { "No current user available" }

        // Check if we can actually delete these messages
        check(
            group.hasAdminKey() ||
                    storage.ensureMessageHashesAreSender(
                        messageHashes,
                        userPubKey,
                        groupId.hexString
                    )
        ) {
            "Cannot delete messages that are not sent by us"
        }

        // If we are admin, we can delete the messages from the group swarm
        group.adminKey?.data?.let { adminKey ->
            swarmApiExecutor.execute(
                SwarmApiRequest(
                    swarmPubKeyHex = groupId.hexString,
                    api = deleteMessageApiFactory.create(
                        messageHashes = messageHashes,
                        swarmAuth = OwnedSwarmAuth.ofClosedGroup(groupId, adminKey)
                    )
                )
            )
        }

        // Construct a message to ask members to delete the messages, sign if we are admin, then send
        val timestamp = clock.currentTimeMillis()
        val signature = group.adminKey?.data?.let { key ->
            ED25519.sign(
                message = buildDeleteMemberContentSignature(
                    memberIds = emptyList(),
                    messageHashes,
                    timestamp
                ),
                ed25519PrivateKey = key
            )
        }
        val message = GroupUpdated(
            GroupUpdateMessage.newBuilder()
                .setDeleteMemberContent(
                    GroupUpdateDeleteMemberContentMessage.newBuilder()
                        .addAllMessageHashes(messageHashes)
                        .let {
                            if (signature != null) it.setAdminSignature(
                                ByteString.copyFrom(
                                    signature
                                )
                            )
                            else it
                        }
                )
                .build()
        ).apply {
            sentTimestamp = timestamp
        }

        messageSender.sendAndAwait(message, Address.fromSerialized(groupId.hexString))
    }

    override suspend fun handleDeleteMemberContent(
        groupId: AccountId,
        deleteMemberContent: GroupUpdateDeleteMemberContentMessage,
        timestamp: Long,
        sender: AccountId,
        senderIsVerifiedAdmin: Boolean,
    ): Unit = scope.launchAndWait(groupId, "Handle delete member content") {
        val threadId =
            requireNotNull(storage.getThreadId(Address.fromSerialized(groupId.hexString))) {
                "No thread ID found for the group"
            }

        val hashes = deleteMemberContent.messageHashesList
        val memberIds = deleteMemberContent.memberSessionIdsList

        if (hashes.isNotEmpty()) {
            // If the sender is a verified admin, or the sender is the actual sender of the messages,
            // we can mark them as deleted locally.
            if (senderIsVerifiedAdmin ||
                storage.ensureMessageHashesAreSender(
                    hashes.toSet(),
                    sender.hexString,
                    groupId.hexString
                )) {
                // We'll delete everything the admin says
                messageDataProvider.markMessagesAsDeleted(
                    threadId = threadId,
                    serverHashes = hashes,
                    displayedMessage = application.getString(
                        R.string.deleteMessageDeletedGlobally
                    )
                )
            }
        }

        // To be able to delete a user's messages, the sender must be a verified admin
        if (memberIds.isNotEmpty() && senderIsVerifiedAdmin) {
            for (member in memberIds) {
                messageDataProvider.markUserMessagesAsDeleted(threadId, timestamp, member, application.getString(
                    R.string.deleteMessageDeletedGlobally
                ))
            }
        }

        // Delete from swarm if we are admin
        val adminKey = configFactory.getGroup(groupId)?.adminKey?.data
        if (adminKey != null) {

            // If hashes are given, these are the messages to delete. To be able to delete these
            // messages from the swarm, the deletion request must be sent by an admin, or the messages
            // belong to the requester.
            if (hashes.isNotEmpty() && (
                        senderIsVerifiedAdmin || storage.ensureMessageHashesAreSender(
                            hashes = hashes.toSet(),
                            sender = sender.hexString,
                            closedGroupId = groupId.hexString))
            ) {
                swarmApiExecutor.execute(
                    SwarmApiRequest(
                        swarmPubKeyHex = groupId.hexString,
                        api = deleteMessageApiFactory.create(
                            messageHashes = hashes,
                            swarmAuth = OwnedSwarmAuth.ofClosedGroup(groupId, adminKey)
                        )
                    )
                )
            }

            // If memberIds are given, all messages belong to these members will be deleted on the
            // swarm. These requests must be sent by an admin.
            if (memberIds.isNotEmpty() && senderIsVerifiedAdmin) {
                val userMessageHashes = memberIds.flatMap { memberId ->
                    messageDataProvider.getUserMessageHashes(threadId, memberId)
                }

                if (userMessageHashes.isNotEmpty()) {
                    swarmApiExecutor.execute(
                        SwarmApiRequest(
                            swarmPubKeyHex = groupId.hexString,
                            api = deleteMessageApiFactory.create(
                                messageHashes = userMessageHashes,
                                swarmAuth = OwnedSwarmAuth.ofClosedGroup(groupId, adminKey)
                            )
                        )
                    )
                }
            }
        }
    }

    override fun handleGroupInfoChange(message: GroupUpdated, groupId: AccountId) {
        if (message.inner.hasInfoChangeMessage() && message.inner.infoChangeMessage.hasUpdatedExpiration()) {
            // If we receive a disappearing message update, we need to remove the existing timer control message
            storage.deleteGroupInfoMessages(
                groupId,
                UpdateMessageData.Kind.GroupExpirationUpdated::class.java
            )
        }

        storage.insertGroupInfoChange(message, groupId)
    }

    override fun onBlocked(groupAccountId: AccountId) {
        scope.launch(groupAccountId, "On blocked") {
            try {
                respondToInvitation(groupAccountId, false)
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to unapprove invitation for group", e)
            }

            // Remove this group from config regardless
            configFactory.removeGroup(groupAccountId)
        }
    }

    override fun setExpirationTimer(
        groupId: AccountId,
        mode: ExpiryMode
    ) {
        val adminKey = requireAdminAccess(groupId)

        // Construct a message to notify the group members about the expiration timer change
        val timestamp = clock.currentTimeMillis()
        val signature = ED25519.sign(
            message = buildInfoChangeSignature(Type.DISAPPEARING_MESSAGES, timestamp),
            ed25519PrivateKey = adminKey
        )

        val message = GroupUpdated(
            GroupUpdateMessage.newBuilder()
                .setInfoChangeMessage(
                    newBuilder()
                        .setType(Type.DISAPPEARING_MESSAGES)
                        .setUpdatedExpiration(mode.expirySeconds.toInt())
                        .setAdminSignature(ByteString.copyFrom(signature))

                )
                .build()
        ).apply {
            sentTimestamp = timestamp
        }

        messageSender.send(message, Address.fromSerialized(groupId.hexString))

        storage.deleteGroupInfoMessages(groupId, UpdateMessageData.Kind.GroupExpirationUpdated::class.java)
        storage.insertGroupInfoChange(message, groupId)
    }

    override fun getLeaveGroupConfirmationDialogData(groupId: AccountId, name: String): GroupManagerV2.ConfirmDialogData? {
        val groupData = configFactory.getGroup(groupId) ?: return null

        val title = R.string.groupLeave
        var message: CharSequence = Phrase.from(application, R.string.groupLeaveDescription)
            .put(GROUP_NAME_KEY, name)
            .format()
        var positiveButton = R.string.leave
        var negativeButton = R.string.cancel
        val positiveQaTag = R.string.qa_conversation_settings_dialog_leave_group_confirm
        val negativeQaTag = R.string.qa_conversation_settings_dialog_leave_group_cancel
        var showCloseButton = false

        if (!groupData.shouldPoll) {
            return getDeleteGroupConfirmationDialogData(groupId, name)
        }
        // if an admin tries to leave while being the only admin in the group
        if (isCurrentUserLastAdmin(groupId)) {
            message = Phrase.from(application, R.string.groupOnlyAdminLeave)
                .put(GROUP_NAME_KEY, name)
                .format()

            positiveButton = R.string.addAdminSingular
            negativeButton = R.string.groupDelete
            showCloseButton = true
        }

        return GroupManagerV2.ConfirmDialogData(
            title = application.getString(title),
            message = message,
            positiveText = positiveButton,
            negativeText = negativeButton,
            positiveQaTag = positiveQaTag,
            negativeQaTag = negativeQaTag,
            showCloseButton = showCloseButton
        )
    }

    override fun getDeleteGroupConfirmationDialogData(
        groupId: AccountId,
        name: String
    ): GroupManagerV2.ConfirmDialogData? {
        val groupData = configFactory.getGroup(groupId) ?: return null

        val title = R.string.groupDelete
        var message: CharSequence = ""
        val positiveButton = R.string.delete
        val positiveQaTag = R.string.qa_conversation_settings_dialog_delete_group_confirm
        val negativeQaTag = R.string.qa_conversation_settings_dialog_delete_group_cancel

        val isAdmin = groupData.hasAdminKey()

        // safety guard. You can't delete as a non admin that can poll this group
        if(!isAdmin && groupData.shouldPoll) {
            return getLeaveGroupConfirmationDialogData(groupId, name)
        }

        if (!groupData.shouldPoll) {
            message = Phrase.from(application, R.string.groupDeleteDescriptionMember)
                .put(GROUP_NAME_KEY, name)
                .format()
        } else if (groupData.hasAdminKey()) {
            message = Phrase.from(application, R.string.groupDeleteDescription)
                .put(GROUP_NAME_KEY, name)
                .format()
        }

        return GroupManagerV2.ConfirmDialogData(
            title = application.getString(title),
            message = message,
            positiveText = positiveButton,
            negativeText = R.string.cancel,
            positiveQaTag = positiveQaTag,
            negativeQaTag = negativeQaTag,
        )
    }

    private fun adminMembers(groupId: AccountId): Sequence<GroupMember> =
        configFactory.withGroupConfigs(groupId) {
            it.groupMembers.allWithStatus()
                .filter { (member, status) ->
                    status == GroupMember.Status.PROMOTION_ACCEPTED && !member.isRemoved(status)
                }
                .map { (member, _) -> member }
        }

    override fun isCurrentUserLastAdmin(groupId: AccountId): Boolean {
        val currentUserId = checkNotNull(storage.getUserPublicKey()) { "User public key is null" }

        var adminCount = 0
        var amAdmin = false

        for (member in adminMembers(groupId)) {
            adminCount++

            if (!amAdmin && member.accountId() == currentUserId) {
                amAdmin = true
            }
        }

        return amAdmin && adminCount == 1
    }

    private fun BatchApi.Response.requireAllRequestsSuccessful(errorMessage: String) {
        val firstError = this.responses.firstOrNull { it.code != 200 }
        require(firstError == null) { "$errorMessage: ${firstError!!.body}" }
    }
}