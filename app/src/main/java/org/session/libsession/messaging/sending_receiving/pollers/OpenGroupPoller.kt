package org.session.libsession.messaging.sending_receiving.pollers

import androidx.annotation.VisibleForTesting
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.session.libsession.database.MessageDataProvider
import org.session.libsession.database.StorageProtocol
import org.session.libsession.messaging.jobs.JobQueue
import org.session.libsession.messaging.jobs.TrimThreadJob
import org.session.libsession.messaging.open_groups.OpenGroupApi
import org.session.libsession.messaging.open_groups.OpenGroupApi.Capability
import org.session.libsession.messaging.open_groups.OpenGroupApi.DirectMessage
import org.session.libsession.messaging.open_groups.api.CommunityApiExecutor
import org.session.libsession.messaging.open_groups.api.CommunityApiRequest
import org.session.libsession.messaging.open_groups.api.GetCapsApi
import org.session.libsession.messaging.open_groups.api.GetDirectMessagesApi
import org.session.libsession.messaging.open_groups.api.GetRoomDetailsApi
import org.session.libsession.messaging.open_groups.api.GetRoomMessagesApi
import org.session.libsession.messaging.open_groups.api.PollRoomApi
import org.session.libsession.messaging.open_groups.api.execute
import org.session.libsession.messaging.sending_receiving.ReceivedMessageProcessor
import org.session.libsession.utilities.Address
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.withUserConfigs
import org.thoughtcrime.securesms.database.CommunityDatabase
import org.thoughtcrime.securesms.util.AppVisibilityManager
import org.thoughtcrime.securesms.util.NetworkConnectivity
import javax.inject.Provider

/**
 * A [OpenGroupPoller] is responsible for polling all communities on a particular server.
 *
 * Once this class is created, it will start polling when the app becomes visible (and stop whe
 * the app becomes invisible), it will also respond to manual poll requests regardless of the app visibility.
 *
 * To stop polling, you can cancel the [CoroutineScope] that was passed to the constructor.
 */
class OpenGroupPoller @AssistedInject constructor(
    private val storage: StorageProtocol,
    private val configFactory: ConfigFactoryProtocol,
    private val trimThreadJobFactory: TrimThreadJob.Factory,
    private val communityDatabase: CommunityDatabase,
    private val receivedMessageProcessor: ReceivedMessageProcessor,
    private val communityApiExecutor: CommunityApiExecutor,
    private val getRoomMessagesFactory: GetRoomMessagesApi.Factory,
    private val getDirectMessageFactory: GetDirectMessagesApi.Factory,
    private val pollRoomInfoFactory: PollRoomApi.Factory,
    private val getRoomDetailsFactory: GetRoomDetailsApi.Factory,
    private val messageDataProvider: MessageDataProvider,
    private val getCapsApi: Provider<GetCapsApi>,
    networkConnectivity: NetworkConnectivity,
    appVisibilityManager: AppVisibilityManager,
    private val json: Json,
    private val jobQueue: Provider<JobQueue>,
    @Assisted private val server: String,
    @Assisted private val pollerSemaphore: Semaphore,
): BasePoller<Unit>(
    networkConnectivity = networkConnectivity,
    appVisibilityManager = appVisibilityManager,
    debugLabel = "OpenGroupPoller($server)"
) {
    override val successfulPollIntervalSeconds: Int
        get() = 4

    override val maxRetryIntervalSeconds: Int
        get() = 30

    private fun handleRoomPollInfo(
        address: Address.Community,
        pollInfoJsonText: String,
    ) {
        communityDatabase.patchRoomInfo(address, pollInfoJsonText)
    }


    /**
     * Polls the open groups on the server once.
     *
     * @return A list of rooms that were polled.
     */
    override suspend fun doPollOnce(isFirstPollSinceAppStarted: Boolean): Unit = pollerSemaphore.withPermit {
        val allCommunities = configFactory.withUserConfigs { it.userGroups.allCommunityInfo() }

        val rooms = allCommunities
            .mapNotNull { c -> c.community.takeIf { it.baseUrl == server }?.room }

        val serverKey = allCommunities.firstOrNull {
            it.community.baseUrl == server
        }?.community?.pubKeyHex

        if (rooms.isEmpty() || serverKey.isNullOrBlank()) {
            return
        }

        supervisorScope {
            var caps = storage.getServerCapabilities(server)
            if (caps == null) {
                val fetched = communityApiExecutor.execute(
                    CommunityApiRequest(
                        serverBaseUrl = server,
                        serverPubKey = serverKey,
                        api = getCapsApi.get(),
                    )
                )
                storage.setServerCapabilities(server, fetched.capabilities)
                caps = fetched.capabilities
            }

            val allTasks = mutableListOf<Pair<String, Deferred<Unit>>>()

            for (room in rooms) {
                val address = Address.Community(serverUrl = server, room = room)
                val latestRoomPollInfo = communityDatabase.getRoomInfo(address)
                val infoUpdates = latestRoomPollInfo?.details?.infoUpdates ?: 0
                val lastMessageServerId = storage.getLastMessageServerID(room, server)

                // Poll room info.
                //
                // While we have no details for this room, ask for the room outright instead of polling it.
                // `pollInfo/{infoUpdates}` returns the details ONLY if the room's counter differs from the
                // number we send, and with nothing cached we send 0 — so a room whose metadata has not been
                // edited since it was created (its counter is still 0, even if it was created WITH a name)
                // answers "no change" and never tells us its name. The poll then writes a row without
                // details, we keep sending 0, and the conversation shows the raw room token for ever.
                //
                // That is reachable whenever a client holds a community it did not join itself: joining
                // fetches the room explicitly (see OpenGroupManager.add), but a community arriving by
                // config sync from another device never goes through that path.
                //
                // Keyed on there being no usable NAME, rather than on the row or the details object being
                // absent — neither of those can express this. `patchRoomInfo` is an unconditional
                // INSERT OR REPLACE, so a row exists after the first poll whether details came back or not;
                // and `RoomInfo.details` is non-nullable with an empty default, so a response carrying no
                // details deserialises to a present-but-blank object rather than to null. A row check would
                // fire once and then go quiet, and a `details == null` check would never fire at all.
                //
                // Asking "do we have a name" is also what the caller actually needs: the conversation title
                // is `roomInfo?.details?.name ?: room`, so a blank name is exactly the state that shows the
                // raw token. This repairs devices already holding a nameless row, and stops for good once a
                // name arrives.
                val haveRoomDetails = latestRoomPollInfo != null &&
                    latestRoomPollInfo.details.name.isNotBlank()

                allTasks += "polling room info" to async {
                    pollRoomInfo(
                        address = address,
                        serverKey = serverKey,
                        infoUpdates = infoUpdates,
                        haveRoomDetails = haveRoomDetails,
                    )
                }

                // Poll room messages
                allTasks += "polling room messages" to async {
                    val messages = communityApiExecutor.execute(
                        CommunityApiRequest(
                            serverBaseUrl = server,
                            serverPubKey = serverKey,
                            api = getRoomMessagesFactory.create(
                                room = room,
                                sinceSeqNo = lastMessageServerId,
                            )
                        )
                    )

                    handleMessages(roomToken = room, messages = messages)
                }
            }

            // Handling direct messages only if blinded capability is supported
            if (caps.contains(Capability.BLIND.name.lowercase())) {
                // We'll only poll our index if we are accepting community requests
                if (storage.isCheckingCommunityRequests()) {
                    // Poll inbox messages
                    allTasks += "polling inbox messages" to async {
                        val inboxMessages = communityApiExecutor.execute(
                            CommunityApiRequest(
                                serverBaseUrl = server,
                                serverPubKey = serverKey,
                                api = getDirectMessageFactory.create(
                                    inboxOrOutbox = true,
                                    sinceLastId = storage.getLastInboxMessageId(server),
                                )
                            )
                        )

                        handleInboxMessages(messages = inboxMessages)
                    }
                }

                // Poll outbox messages regardless because these are messages we sent
                allTasks += "polling outbox messages" to async {
                    val outboxMessages = communityApiExecutor.execute(
                        CommunityApiRequest(
                            serverBaseUrl = server,
                            serverPubKey = serverKey,
                            api = getDirectMessageFactory.create(
                                inboxOrOutbox = false,
                                sinceLastId = storage.getLastOutboxMessageId(server),
                            )
                        )
                    )

                    handleOutboxMessages(messages = outboxMessages)
                }
            }

            /**
             * Await on all tasks and gather the first exception with the rest errors suppressed.
             */
            val accumulatedError = allTasks
                .fold(null) { acc: Throwable?, (taskName, deferred) ->
                    val err = runCatching { deferred.await() }
                        .onFailure { if (it is CancellationException) throw it }
                        .exceptionOrNull()
                        ?.let { RuntimeException("Error $taskName", it) }

                    if (err != null) {
                        acc?.apply { addSuppressed(err) } ?: err
                    } else {
                        acc
                    }
                }

            if (accumulatedError != null) {
                throw accumulatedError
            }
        }
    }


    /**
     * Polls one room's info and stores the result, asking for the room's details as well when no name is
     * known for it.
     */
    @VisibleForTesting
    internal suspend fun pollRoomInfo(
        address: Address.Community,
        serverKey: String,
        infoUpdates: Int,
        haveRoomDetails: Boolean,
    ) {
        // The signed poll must run before the details request below, because it is the request that applies
        // a ban. The server requires read permission for it, so an account banned from the room gets a 403,
        // this function throws before anything else is requested or written, and the conversation title
        // keeps showing the room token. An account that may not read the room has no legitimate way to
        // learn its name.
        val polledRoomInfo = communityApiExecutor.execute(
            CommunityApiRequest(
                serverBaseUrl = server,
                serverPubKey = serverKey,
                api = pollRoomInfoFactory.create(
                    room = address.room,
                    infoUpdates = infoUpdates
                )
            )
        )

        // The details request is unsigned, so the server cannot identify the account asking and cannot
        // refuse the request because of a ban. That is why it may only be sent after the signed poll above
        // has succeeded.
        //
        // A poll response without a `details` key is the ordinary reply when the room's metadata
        // has not changed, so a missing name here does not mean the room has none.
        val polledName = (polledRoomInfo["details"] as? JsonObject)
            ?.get("name")
            ?.jsonPrimitive
            ?.contentOrNull

        val needsRoomDetails = !haveRoomDetails && polledName.isNullOrBlank()

        val roomInfoJson = if (needsRoomDetails) {
            json.encodeToString(
                OpenGroupApi.RoomInfo(
                    communityApiExecutor.execute(
                        CommunityApiRequest(
                            serverBaseUrl = server,
                            serverPubKey = serverKey,
                            api = getRoomDetailsFactory.create(address.room)
                        )
                    )
                )
            )
        } else {
            json.encodeToString(polledRoomInfo)
        }

        handleRoomPollInfo(
            address = address,
            pollInfoJsonText = roomInfoJson
        )
    }

    private fun handleMessages(
        roomToken: String,
        messages: List<OpenGroupApi.Message>
    ) {
        val (deletions, additions) = messages.partition { it.deleted }

        val threadAddress = Address.Community(serverUrl = server, room = roomToken)
        // check thread still exists
        val threadId = storage.getThreadId(threadAddress) ?: return

        if (additions.isNotEmpty()) {
            receivedMessageProcessor.startProcessing("CommunityPoller(${threadAddress.debugString})") { ctx ->
                for (msg in additions.sortedBy { it.seqno }) {
                    try {
                        // Set the last message server ID to each message as we process them, so that if processing fails halfway through,
                        // we don't re-process messages we've already handled.
                        storage.setLastMessageServerID(roomToken, server, msg.seqno)

                        receivedMessageProcessor.processCommunityMessage(
                            context = ctx,
                            threadAddress = threadAddress,
                            message = msg,
                        )
                    } catch (e: Exception) {
                        logE(
                            "Error processing open group message ${msg.id} in ${threadAddress.debugString}",
                            e
                        )
                    }
                }
            }

            jobQueue.get().add(trimThreadJobFactory.create(threadId))
        }

        if (deletions.isNotEmpty()) {
            try {
                val (smsMessages, mmsMessages) = messageDataProvider.getMessageIDs(deletions.map { it.id }, threadId)

                // Delete the SMS messages
                if (smsMessages.isNotEmpty()) {
                    messageDataProvider.deleteMessages(smsMessages, true)
                }

                // Delete the MMS messages
                if (mmsMessages.isNotEmpty()) {
                    messageDataProvider.deleteMessages(mmsMessages, false)
                }
            } catch (e: Exception) {
                logE("Error deleting open group messages", e)
            } finally {
                storage.setLastMessageServerID(roomToken, server, deletions.maxOf { it.seqno })
            }
        }
    }

    /**
     * Handle messages that are sent to us directly.
     */
    private fun handleInboxMessages(
        messages: List<DirectMessage>
    ) {
        if (messages.isEmpty()) return
        val sorted = messages.sortedBy { it.postedAt }

        val serverPubKeyHex = storage.getOpenGroupPublicKey(server)
            ?: run {
                log("No community server public key cannot process inbox messages")
                return
            }

        receivedMessageProcessor.startProcessing("CommunityInbox") { ctx ->
            for (apiMessage in sorted) {
                try {
                    storage.setLastInboxMessageId(server, sorted.last().id)

                    receivedMessageProcessor.processCommunityInboxMessage(
                        context = ctx,
                        message = apiMessage,
                        communityServerUrl = server,
                        communityServerPubKeyHex = serverPubKeyHex,
                    )

                } catch (e: Exception) {
                    logE("Error processing inbox message", e)
                }
            }
        }
    }

    /**
     * Handle messages that we have sent out to others.
     */
    private fun handleOutboxMessages(
        messages: List<DirectMessage>
    ) {
        if (messages.isEmpty()) return
        val sorted = messages.sortedBy { it.postedAt }

        val serverPubKeyHex = storage.getOpenGroupPublicKey(server)
            ?: run {
                logE("No community server public key cannot process inbox messages")
                return
            }

        receivedMessageProcessor.startProcessing("CommunityOutbox") { ctx ->
            for (apiMessage in sorted) {
                try {
                    storage.setLastOutboxMessageId(server, sorted.last().id)

                    receivedMessageProcessor.processCommunityOutboxMessage(
                        context = ctx,
                        msg = apiMessage,
                        communityServerUrl = server,
                        communityServerPubKeyHex = serverPubKeyHex,
                    )

                } catch (e: Exception) {
                    logE("Error processing outbox message", e)
                }
            }
        }
    }

    @AssistedFactory
    interface Factory {
        fun create(
            server: String,
            pollerSemaphore: Semaphore
        ): OpenGroupPoller
    }
}