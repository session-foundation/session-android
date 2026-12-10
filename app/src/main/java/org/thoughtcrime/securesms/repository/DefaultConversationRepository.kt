package org.thoughtcrime.securesms.repository

import androidx.collection.MutableIntList
import androidx.collection.mutableIntListOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import network.loki.messenger.libsession_util.util.ExpiryMode
import network.loki.messenger.libsession_util.util.GroupInfo
import org.session.libsession.database.MessageDataProvider
import org.session.libsession.database.userAuth
import org.session.libsession.messaging.groups.GroupManagerV2
import org.session.libsession.messaging.messages.MarkAsDeletedMessage
import org.session.libsession.messaging.messages.control.MessageRequestResponse
import org.session.libsession.messaging.messages.control.UnsendRequest
import org.session.libsession.messaging.messages.signal.OutgoingTextMessage
import org.session.libsession.messaging.messages.visible.OpenGroupInvitation
import org.session.libsession.messaging.messages.visible.VisibleMessage
import org.session.libsession.messaging.open_groups.api.BanUserApi
import org.session.libsession.messaging.open_groups.api.CommunityApiExecutor
import org.session.libsession.messaging.open_groups.api.CommunityApiRequest
import org.session.libsession.messaging.open_groups.api.DeleteUserMessagesApi
import org.session.libsession.messaging.open_groups.api.UnbanUserApi
import org.session.libsession.messaging.open_groups.api.execute
import org.session.libsession.messaging.sending_receiving.MessageSender
import org.session.libsession.network.SnodeClock
import org.session.libsession.snode.OwnedSwarmAuth
import org.session.libsession.utilities.Address
import org.session.libsession.utilities.Address.Companion.toAddress
import org.session.libsession.utilities.TextSecurePreferences
import org.session.libsession.utilities.UserConfigType
import org.session.libsession.utilities.isGroupV2
import org.session.libsession.utilities.isLegacyGroup
import org.session.libsession.utilities.isStandard
import org.session.libsession.utilities.recipients.Recipient
import org.session.libsession.utilities.recipients.RecipientData
import org.session.libsession.utilities.upsertContact
import org.session.libsession.utilities.userConfigsChanged
import org.session.libsession.utilities.withMutableUserConfigs
import org.session.libsession.utilities.withUserConfigs
import org.session.libsignal.utilities.AccountId
import org.session.libsignal.utilities.Log
import org.thoughtcrime.securesms.api.swarm.SwarmApiExecutor
import org.thoughtcrime.securesms.api.swarm.SwarmApiRequest
import org.thoughtcrime.securesms.api.swarm.execute
import org.thoughtcrime.securesms.auth.LoginStateRepository
import org.thoughtcrime.securesms.database.CommunityDatabase
import org.thoughtcrime.securesms.database.DraftDatabase
import org.thoughtcrime.securesms.database.LokiMessageDatabase
import org.thoughtcrime.securesms.database.MmsDatabase
import org.thoughtcrime.securesms.database.MmsSmsDatabase
import org.thoughtcrime.securesms.database.RecipientRepository
import org.thoughtcrime.securesms.database.RecipientSettingsDatabase
import org.thoughtcrime.securesms.database.SmsDatabase
import org.thoughtcrime.securesms.database.Storage
import org.thoughtcrime.securesms.database.ThreadDatabase
import org.thoughtcrime.securesms.database.getOrCreateThreadIdFor
import org.thoughtcrime.securesms.database.getThreads
import org.thoughtcrime.securesms.database.model.MessageId
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.database.model.ThreadRecord
import org.thoughtcrime.securesms.dependencies.ConfigFactory
import org.thoughtcrime.securesms.onboarding.OnBoardingPreferences.countSentMessageForRecoveryBanner
import org.thoughtcrime.securesms.preferences.PreferenceStorage
import org.thoughtcrime.securesms.pro.ProStatusManager
import org.thoughtcrime.securesms.util.castAwayType
import org.thoughtcrime.securesms.util.get
import java.util.EnumSet
import javax.inject.Inject
import javax.inject.Singleton
import org.session.libsession.messaging.open_groups.api.DeleteMessageApi as DeleteCommunityMessageApi
import org.thoughtcrime.securesms.api.snode.DeleteMessageApi as DeleteSnodeMessageApi

@Singleton
class DefaultConversationRepository @Inject constructor(
    private val messageDataProvider: MessageDataProvider,
    private val threadDb: ThreadDatabase,
    private val communityDatabase: CommunityDatabase,
    private val draftDb: DraftDatabase,
    private val smsDb: SmsDatabase,
    private val mmsDb: MmsDatabase,
    private val mmsSmsDb: MmsSmsDatabase,
    private val storage: Storage,
    private val lokiMessageDb: LokiMessageDatabase,
    private val configFactory: ConfigFactory,
    private val groupManager: GroupManagerV2,
    private val clock: SnodeClock,
    private val recipientDatabase: RecipientSettingsDatabase,
    private val recipientRepository: RecipientRepository,
    private val messageSender: MessageSender,
    private val loginStateRepository: LoginStateRepository,
    private val proStatusManager: ProStatusManager,
    private val swarmApiExecutor: SwarmApiExecutor,
    private val communityApiExecutor: CommunityApiExecutor,
    private val deleteSwarmMessageApiFactory: DeleteSnodeMessageApi.Factory,
    private val deleteCommunityMessageApiFactory: DeleteCommunityMessageApi.Factory,
    private val banUserApiFactory: BanUserApi.Factory,
    private val unbanUserApiFactory: UnbanUserApi.Factory,
    private val deleteUserMessageApiFactory: DeleteUserMessagesApi.Factory,
    private val json: Json,
    private val prefStorage: PreferenceStorage,
) : ConversationRepository {

    // HomeViewModel starts collecting this (through observeConversationList) on the main thread as
    // the home screen opens. The first emission can initialise the user configs, which waits for
    // the database to finish opening, so none of this may run on the collector's thread.
    override val conversationListAddressesFlow get() = loginStateRepository.flowWithLoggedInState {
        configFactory
            .userConfigsChanged(
                EnumSet.of(
                UserConfigType.CONTACTS,
                UserConfigType.USER_PROFILE,
                UserConfigType.USER_GROUPS
            ))
            .castAwayType()
            .onStart {
                emit(Unit)
            }
            .map { getConversationListAddresses() }
    }.flowOn(Dispatchers.Default)

    private fun getConversationListAddresses() = buildSet {
        val myAddress = loginStateRepository.getLocalNumber()?.toAddress() as? Address.Standard
            ?: return@buildSet

        // Always have NTS - we should only "hide" them on home screen - the convo should never be deleted
        add(myAddress)

        configFactory.withUserConfigs { configs ->
            // Contacts
            for (contact in configs.contacts.all()) {
                if (contact.priority >= 0 && (!contact.blocked || contact.approved)) {
                    add(Address.Standard(AccountId(contact.id)))
                }
            }

            // Blinded Contacts
            for (blindedContact in configs.contacts.allBlinded()) {
                if (blindedContact.priority >= 0) {
                    add(
                        Address.CommunityBlindedId(
                        serverUrl = blindedContact.communityServer,
                        blindedId = Address.Blinded(AccountId(blindedContact.id))
                    ))
                }
            }

            // Groups
            for (group in configs.userGroups.all()) {
                when (group) {
                    is GroupInfo.ClosedGroupInfo -> {
                        add(Address.Group(AccountId(group.groupAccountId)))
                    }

                    is GroupInfo.LegacyGroupInfo -> {
                        add(Address.LegacyGroup(group.accountId))
                    }

                    is GroupInfo.CommunityGroupInfo -> {
                        add(
                            Address.Community(
                            serverUrl = group.community.baseUrl,
                            room = group.community.room
                        ))
                    }
                }
            }
        }
    }


    @OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
    override fun observeConversationList(): Flow<List<ThreadRecord>> {
        return conversationListAddressesFlow
            .flatMapLatest { allAddresses ->
                merge(
                    configFactory.configUpdateNotifications,
                    recipientDatabase.changeNotification.filter { it in allAddresses },
                    communityDatabase.changeNotification.filter { it in allAddresses },
                    threadDb.changeNotification,
                    mmsSmsDb.messageChangesFlow,
                    // If pro status pref changes, the convo is likely needing changes too
                    TextSecurePreferences.Companion.events.filter {
                        it == TextSecurePreferences.Companion.SET_FORCE_OTHER_USERS_PRO ||
                                it == TextSecurePreferences.Companion.SET_FORCE_CURRENT_USER_PRO ||
                                it == TextSecurePreferences.Companion.SET_FORCE_POST_PRO
                    }
                ).debounce(500)
                    .onStart { emit(allAddresses) }
                    .map { allAddresses }
            }
            .map { addresses ->
                withContext(Dispatchers.Default) {
                    threadDb.getThreads(addresses).populateUnreadStatus()
                }
            }
    }

    override fun getConversationList(): List<ThreadRecord> {
        return threadDb.getThreads(getConversationListAddresses()).populateUnreadStatus()
    }

    override fun getConversation(address: Address.Conversable): ThreadRecord? {
        return threadDb.getThreads(listOf(address)).populateUnreadStatus().firstOrNull()
    }

    /**
     *
     */
    private fun List<ThreadRecord>.populateUnreadStatus(): List<ThreadRecord> {
        var recordIndicesWithUnreadStatus: MutableIntList? = null

        configFactory.withUserConfigs { configs ->
            forEachIndexed { index, record ->
                if (configs.convoInfoVolatile.get(record.recipient.address as Address.Conversable)?.unread == true) {
                    if (recordIndicesWithUnreadStatus == null) {
                        recordIndicesWithUnreadStatus = mutableIntListOf(index)
                    } else {
                        recordIndicesWithUnreadStatus.add(index)
                    }
                }
            }
        }

        // No record has unread status, no need to change anything
        if (recordIndicesWithUnreadStatus == null) {
            return this
        }

        // Some record have unread status, make a copy of the list and copy of those items
        val copied = this.toMutableList()
        recordIndicesWithUnreadStatus.forEach { index ->
            copied[index] = copied[index].copy(isUnread = true)
        }
        return copied
    }

    override fun saveDraft(threadId: Long, text: String) {
        if (text.isEmpty()) return
        val drafts = DraftDatabase.Drafts()
        drafts.add(DraftDatabase.Draft(DraftDatabase.Draft.TEXT, text))
        draftDb.insertDrafts(threadId, drafts)
    }

    override fun getDraft(threadId: Long): String? {
        val drafts = draftDb.getDrafts(threadId)
        return drafts.find { it.type == DraftDatabase.Draft.TEXT }?.value
    }

    override fun clearDrafts(threadId: Long) {
        draftDb.clearDrafts(threadId)
    }

    override fun inviteContactsToCommunity(
        communityRecipient: Recipient,
        contacts: Collection<Address.Conversable>
    ) {
        val community = communityRecipient.data as? RecipientData.Community
        val info = community?.roomInfo ?: return
        for (contact in contacts) {
            val message = VisibleMessage()
            message.sentTimestamp = clock.currentTimeMillis()
            val openGroupInvitation = OpenGroupInvitation().apply {
                name = info.details.name
                url = community.joinURL
            }
            message.openGroupInvitation = openGroupInvitation
            proStatusManager.addProFeatures(message)
            val contactThreadId = threadDb.getOrCreateThreadIdFor(contact)
            val expirationConfig = recipientRepository.getRecipientSync(contact).expiryMode
            val expireStartedAt = if (expirationConfig is ExpiryMode.AfterSend) message.sentTimestamp!! else 0
            val outgoingTextMessage = OutgoingTextMessage.Companion.fromOpenGroupInvitation(
                json,
                openGroupInvitation,
                contact,
                message.sentTimestamp!!,
                expirationConfig.expiryMillis,
                expireStartedAt,
                proFeatures = message.proFeatures
            )!!

            prefStorage.countSentMessageForRecoveryBanner(contact)
            message.id = MessageId(
                smsDb.insertMessageOutbox(
                    contactThreadId,
                    outgoingTextMessage,
                    false,
                    message.sentTimestamp!!
                ),
                false
            )

            messageSender.send(message, contact)
        }
    }

    override fun isGroupReadOnly(recipient: Recipient): Boolean {
        // We only care about group v2 recipient
        if (!recipient.isGroupV2Recipient) {
            return false
        }

        val groupId = recipient.address.toString()
        return configFactory.withUserConfigs { configs ->
            configs.userGroups.getClosedGroup(groupId)?.let { it.kicked || it.destroyed } == true
        }
    }

    override fun getLastSentMessageID(threadId: Long): Flow<MessageId?> {
        return (threadDb.changeNotification.filter { it.id == threadId } as Flow<*>)
            .onStart { emit(Unit) }
            .map {
                withContext(Dispatchers.Default) {
                    mmsSmsDb.getLastSentMessageID(threadId)
                }
            }
    }

    // This assumes that recipient.isContactRecipient is true
    override fun setBlocked(recipient: Address, blocked: Boolean) {
        if (recipient.isStandard) {
            storage.setBlocked(listOf(recipient), blocked)
        }
    }

    /**
     * This will delete these messages from the db
     * Not to be confused with 'marking messages as deleted'
     */
    override fun deleteMessages(messages: Set<MessageRecord>) {
        // split the messages into mms and sms
        val (mms, sms) = messages.partition { it.isMms }

        if(mms.isNotEmpty()){
            messageDataProvider.deleteMessages(mms.map { it.id }, isSms = false)
        }

        if(sms.isNotEmpty()){
            messageDataProvider.deleteMessages(sms.map { it.id }, isSms = true)
        }
    }

    /**
     * This will mark the messages as deleted.
     * They won't be removed from the db but instead will appear as a special type
     * of message that says something like "This message was deleted"
     */
    override fun markAsDeletedLocally(messages: Set<MessageRecord>, displayedMessage: String) {
        // split the messages into mms and sms
        val (mms, sms) = messages.partition { it.isMms }

        if(mms.isNotEmpty()){
            messageDataProvider.markMessagesAsDeleted(
                mms.map {
                    MarkAsDeletedMessage(
                        messageId = it.messageId,
                        isOutgoing = it.isOutgoing
                    )
                },
                displayedMessage = displayedMessage
            )

            // delete reactions
            storage.deleteReactions(messageIds = mms.map { it.id }, mms = true)
        }

        if(sms.isNotEmpty()){
            messageDataProvider.markMessagesAsDeleted(
                sms.map {
                    MarkAsDeletedMessage(
                        messageId = it.messageId,
                        isOutgoing = it.isOutgoing
                    )
                },
                displayedMessage = displayedMessage
            )

            // delete reactions
            storage.deleteReactions(messageIds = sms.map { it.id }, mms = false)
        }
    }

    override fun deleteAllLocalMessagesInThreadFromSenderOfMessage(messageRecord: MessageRecord) {
        val threadId = messageRecord.threadId
        val senderId = messageRecord.recipient.address.address
        val messageRecordsToRemoveFromLocalStorage = mmsSmsDb.getAllMessageRecordsFromSenderInThread(threadId, senderId)
        for (message in messageRecordsToRemoveFromLocalStorage) {
            messageDataProvider.deleteMessage(messageId = message.messageId)
        }
    }

    override suspend fun deleteCommunityMessagesRemotely(
        community: Address.Community,
        messages: Set<MessageRecord>
    ) {
        messages.forEach { message ->
            lokiMessageDb.getServerID(message.messageId)?.let { messageServerID ->
                communityApiExecutor.execute(
                    CommunityApiRequest(
                        serverBaseUrl = community.serverUrl,
                        api = deleteCommunityMessageApiFactory.create(
                            room = community.room,
                            messageId = messageServerID
                        )
                    )
                )
            }
        }
    }

    override suspend fun delete1on1MessagesRemotely(
        recipient: Address,
        messages: Set<MessageRecord>
    ) {
        // delete the messages remotely
        val userAuth = requireNotNull(storage.userAuth) {
            "User auth is required to delete messages remotely"
        }
        val userAddress = userAuth.accountId.toAddress()

        messages.forEach { message ->
            deleteFromOwnSwarm(userAuth, message)

            // send an UnsendRequest to user's swarm
            buildUnsendRequest(message).let { unsendRequest ->
                messageSender.send(unsendRequest, userAddress)
            }

            // send an UnsendRequest to recipient's swarm
            buildUnsendRequest(message).let { unsendRequest ->
                messageSender.send(unsendRequest, recipient)
            }
        }
    }

    override suspend fun deleteLegacyGroupMessagesRemotely(
        recipient: Address,
        messages: Set<MessageRecord>
    ) {
        if (recipient.isLegacyGroup) {
            messages.forEach { message ->
                // send an UnsendRequest to group's swarm
                buildUnsendRequest(message).let { unsendRequest ->
                    messageSender.send(unsendRequest, recipient)
                }
            }
        }
    }

    override suspend fun deleteGroupV2MessagesRemotely(
        recipient: Address,
        messages: Set<MessageRecord>
    ) {
        require(recipient.isGroupV2) { "Recipient is not a group v2 recipient" }

        val groupId = AccountId(recipient.address)
        val hashes = messages.mapNotNullTo(mutableSetOf()) { msg ->
            messageDataProvider.getServerHashForMessage(msg.messageId)
        }

        groupManager.requestMessageDeletion(groupId, hashes)
    }

    override suspend fun deleteNoteToSelfMessagesRemotely(
        recipient: Address,
        messages: Set<MessageRecord>
    ) {
        // delete the messages remotely
        val userAuth = requireNotNull(storage.userAuth) {
            "User auth is required to delete messages remotely"
        }
        val userAddress = userAuth.accountId.toAddress()

        messages.forEach { message ->
            deleteFromOwnSwarm(userAuth, message)

            // send an UnsendRequest to user's swarm
            buildUnsendRequest(message).let { unsendRequest ->
                messageSender.send(unsendRequest, userAddress)
            }
        }
    }

    private suspend fun deleteFromOwnSwarm(userAuth: OwnedSwarmAuth, message: MessageRecord) {
        val serverHash = messageDataProvider.getServerHashForMessage(message.messageId) ?: return

        try {
            swarmApiExecutor.execute(
                SwarmApiRequest(
                    swarmPubKeyHex = userAuth.accountId.hexString,
                    api = deleteSwarmMessageApiFactory.create(
                        messageHashes = listOf(serverHash),
                        swarmAuth = userAuth
                    )
                )
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e

            // The UnsendRequests are what remove the message for the recipient and our other
            // devices. This only clears our own swarm's copy early, which expires anyway, so its
            // failure must not stop them being sent.
            Log.w(TAG, "Failed to delete message from own swarm", e)
        }
    }

    private fun buildUnsendRequest(message: MessageRecord): UnsendRequest {
        return UnsendRequest(
            author = message.takeUnless { it.isOutgoing }
                ?.run { individualRecipient.address.address }
                ?: loginStateRepository.requireLocalNumber(),
            timestamp = message.timestamp
        )
    }

    override suspend fun banUser(community: Address.Community, userId: AccountId): Result<Unit> = runCatching {
        communityApiExecutor.execute(
            CommunityApiRequest(
                serverBaseUrl = community.serverUrl,
                api = banUserApiFactory.create(
                    userToBan = userId.hexString,
                    room = community.room
                )
            )
        )
    }

    override suspend fun unbanUser(community: Address.Community, userId: AccountId): Result<Unit> = runCatching {
        communityApiExecutor.execute(
            CommunityApiRequest(
                serverBaseUrl = community.serverUrl,
                api = unbanUserApiFactory.create(
                    userToBan = userId.hexString,
                    room = community.room
                )
            )
        )
    }

    override suspend fun banAndDeleteAll(community: Address.Community, userId: AccountId) = runCatching {
        communityApiExecutor.execute(
            CommunityApiRequest(
                serverBaseUrl = community.serverUrl,
                api = banUserApiFactory.create(
                    userToBan = userId.hexString,
                    room = community.room
                )
            )
        )

        communityApiExecutor.execute(
            CommunityApiRequest(
                serverBaseUrl = community.serverUrl,
                api = deleteUserMessageApiFactory.create(
                    userToDelete = userId.hexString,
                    room = community.room
                )
            )
        )
    }

    override suspend fun deleteMessageRequest(thread: ThreadRecord): Result<Unit> {
        val address = thread.recipient.address as? Address.Conversable ?: return Result.success(Unit)

        return declineMessageRequest(
            address
        )
    }

    override suspend fun clearAllMessageRequests() = runCatching {

        configFactory.withMutableUserConfigs { configs ->
            // Go through all contacts
            configs.contacts.all()
                .asSequence()
                .filter { !it.approved }
                .forEach {
                    configs.contacts.erase(it.id)
                }


            // Go through all invited groups
            configs.userGroups.allClosedGroupInfo()
                .asSequence()
                .filter { it.invited }
                .forEach { g ->
                    configs.userGroups.eraseClosedGroup(g.groupAccountId)
                }
        }
    }

    override suspend fun clearAllMessages(threadId: Long, groupId: AccountId?): Int {
        return withContext(Dispatchers.Default) {
            // delete data locally
            val deletedHashes = storage.clearAllMessages(threadId)
            Log.i("", "Cleared messages with hashes: $deletedHashes")

            // if required, also sync groupV2 data
            if (groupId != null) {
                groupManager.clearAllMessagesForEveryone(groupId, deletedHashes)
            }

            deletedHashes.size
        }
    }

    override suspend fun acceptMessageRequest(recipient: Address.Conversable) = runCatching {
        when (recipient) {
            is Address.Standard -> {
                configFactory.withMutableUserConfigs { configs ->
                    configs.contacts.upsertContact(recipient) {
                        approved = true
                    }
                }

                withContext(Dispatchers.Default) {
                    messageSender.send(
                        message = MessageRequestResponse(true)
                            .also(proStatusManager::addProFeatures),
                        address = recipient
                    )

                    // add a control message for our user
                    storage.insertMessageRequestResponseFromYou(
                        threadDb.getOrCreateThreadIdFor(
                            recipient
                        )
                    )
                }
            }

            is Address.Group -> {
                groupManager.respondToInvitation(
                    recipient.accountId,
                    approved = true
                )
            }

            is Address.Community,
            is Address.CommunityBlindedId,
            is Address.LegacyGroup -> {
                // These addresses are not supported for message requests
            }
        }

        Unit
    }

    override suspend fun declineMessageRequest(recipient: Address.Conversable): Result<Unit> = runCatching {
        when (recipient) {
            is Address.Standard -> {
                configFactory.removeContactOrBlindedContact(recipient)
            }

            is Address.Group -> {
                groupManager.respondToInvitation(
                    recipient.accountId,
                    approved = false
                )
            }

            is Address.Community,
            is Address.CommunityBlindedId,
            is Address.LegacyGroup -> {
                // These addresses are not supported for message requests
            }
        }
    }

    override fun hasReceived(threadId: Long): Boolean {
        val cursor = mmsSmsDb.getConversation(threadId, true)
        mmsSmsDb.readerFor(cursor).use { reader ->
            while (reader.next != null) {
                if (!reader.current.isOutgoing) { return true }
            }
        }
        return false
    }

    // Only call this with a closed group thread ID
    override fun getInvitingAdmin(threadId: Long): Address? {
        return lokiMessageDb.groupInviteReferrer(threadId)?.let(Address.Companion::fromSerialized)
    }

    companion object {
        private const val TAG = "ConversationRepository"
    }
}