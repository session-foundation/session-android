package org.thoughtcrime.securesms.groups

import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import network.loki.messenger.libsession_util.Namespace
import org.session.libsession.messaging.sending_receiving.MessageParser
import org.session.libsession.messaging.sending_receiving.ReceivedMessageProcessor
import org.session.libsession.messaging.sending_receiving.pollers.BasePoller
import org.session.libsession.messaging.sending_receiving.pollers.ConfigTtlExtensionThrottle
import org.session.libsession.network.SnodeClock
import org.session.libsession.snode.SnodeMessage
import org.session.libsession.snode.model.RetrieveMessageResponse
import org.session.libsession.utilities.Address
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.ConfigMessage
import org.session.libsession.utilities.KeysMessageRejectedException
import org.session.libsession.utilities.getGroup
import org.session.libsession.utilities.truncatedForDisplay
import org.session.libsession.utilities.withGroupConfigs
import org.session.libsignal.database.LastMessageHashEpoch
import org.session.libsignal.database.LokiAPIDatabaseProtocol
import org.session.libsignal.exceptions.NonRetryableException
import org.session.libsignal.utilities.AccountId
import org.session.libsignal.utilities.Snode
import org.thoughtcrime.securesms.api.snode.AlterTtlApi
import org.thoughtcrime.securesms.api.snode.RetrieveMessageApi
import org.thoughtcrime.securesms.api.snode.groupExpiredAfterPoll
import org.thoughtcrime.securesms.api.swarm.SwarmApiExecutor
import org.thoughtcrime.securesms.api.swarm.SwarmApiRequest
import org.thoughtcrime.securesms.api.swarm.SwarmSnodeSelector
import org.thoughtcrime.securesms.api.swarm.execute
import org.thoughtcrime.securesms.configs.ExpiredConfigRecovery
import org.thoughtcrime.securesms.configs.KeysBackfill
import org.thoughtcrime.securesms.database.ReceivedMessageHashDatabase
import org.thoughtcrime.securesms.util.AppVisibilityManager
import org.thoughtcrime.securesms.util.NetworkConnectivity
import kotlin.coroutines.cancellation.CancellationException

class GroupPoller @AssistedInject constructor(
    @Assisted private val groupId: AccountId,
    @Assisted private val pollSemaphore: Semaphore,
    private val configFactoryProtocol: ConfigFactoryProtocol,
    private val lokiApiDatabase: LokiAPIDatabaseProtocol,
    private val clock: SnodeClock,
    private val groupRevokedMessageHandler: GroupRevokedMessageHandler,
    private val receivedMessageHashDatabase: ReceivedMessageHashDatabase,
    private val messageParser: MessageParser,
    private val receivedMessageProcessor: ReceivedMessageProcessor,
    private val retrieveMessageFactory: RetrieveMessageApi.Factory,
    private val alterTtlApiApiFactory: AlterTtlApi.Factory,
    private val swarmApiExecutor: SwarmApiExecutor,
    private val swarmSnodeSelector: SwarmSnodeSelector,
    private val expiredConfigRecovery: ExpiredConfigRecovery,
    private val configTtlExtensionThrottle: ConfigTtlExtensionThrottle,
    private val groupAdminProofRefresher: GroupAdminProofRefresher,
    networkConnectivity: NetworkConnectivity,
    appVisibilityManager: AppVisibilityManager,
): BasePoller<GroupPoller.GroupPollResult>(
    networkConnectivity = networkConnectivity,
    appVisibilityManager = appVisibilityManager,
    debugLabel = "GroupPoller(${groupId.truncatedForDisplay()})"
) {
    data class GroupPollResult(
        val groupExpired: Boolean?
    )

    /**
     * libsession's namespace values. Replaceable so a test can supply them, since no JVM unit test can load
     * the native library they come from.
     */
    internal var namespaces: GroupNamespaces = GroupNamespaces.Libsession

    /**
     * The active hashes of a group's three configs, kept attributed.
     *
     * Only [all] is sent on the wire; the individual sets exist so the response can be read back
     * per-config, which is what lets the keys config alone decide whether the group is expired.
     */
    private data class GroupConfigHashes(
        val keys: Set<String>,
        val info: Set<String>,
        val members: Set<String>,
    ) {
        val all: Set<String> get() = keys + info + members
    }

    override suspend fun doPollOnce(isFirstPollSinceAppStarted: Boolean): GroupPollResult = pollSemaphore.withPermit {
        var groupExpired: Boolean? = null

        // Minted HERE, at the top of the poll, and handed to both the level mark and the rekey below.
        //
        // Minting it at either of those sites instead produces a guard that is VACUOUS while still
        // compiling and still reading correctly: a token taken at the end names the poll that just
        // finished, so the rekey compares the mark against its own poll and always agrees. It would never
        // refuse, and nothing about it would look wrong. That is the fail-OPEN direction, and the one no
        // test of the poller can catch, because the guard passes.
        //
        // Minted per poll and carried by this caller; the store additionally verifies it is still this
        // swarm's current poll, so carrying a token past its poll cannot get back in — see [PollToken].
        val pollToken = expiredConfigRecovery.beginPoll(groupId.hexString)

        // After a merge that failed, a later poll fetches the config namespaces from the start, so the
        // message that failed is offered again. The chat namespaces keep their place. Done before the cursor
        // epoch is taken, so this poll still saves its own cursors.
        val refetchingConfig = expiredConfigRecovery.refetchConfigFromStartIsDue(groupId.hexString)
        if (refetchingConfig) {
            lokiApiDatabase.clearLastMessageHashesInNamespaces(
                groupId.hexString,
                namespaces.keys,
                namespaces.info,
                namespaces.members,
            )
        }

        // Before any cursor is read, so a reset made while this poll is in flight keeps it from writing
        // its position back.
        val cursorEpoch = lokiApiDatabase.lastMessageHashEpoch()

        val result = runCatching {
            supervisorScope {
                val snode = swarmSnodeSelector.selectSnode(groupId.hexString)

                val groupAuth =
                    configFactoryProtocol.getGroupAuth(groupId) ?: return@supervisorScope
                // Keep the three sets apart rather than merging them here: the expire response is read
                // back to find out which configs the swarm has lost, and only the *keys* hashes decide
                // whether the group is expired. A flat union can't be attributed, so merge only where
                // the request payload is built.
                val configHashes = configFactoryProtocol.withGroupConfigs(groupId) {
                    GroupConfigHashes(
                        keys = it.groupKeys.activeHashes().toSet(),
                        info = it.groupInfo.activeHashes().toSet(),
                        members = it.groupMembers.activeHashes().toSet(),
                    )
                }

                val group = configFactoryProtocol.getGroup(groupId)
                if (group == null) {
                    throw NonRetryableException("Group doesn't exist")
                }

                if (group.kicked) {
                    throw NonRetryableException("Group has been kicked")
                }

                log("Start polling group($groupId) message snode = ${snode.ip}")

                val pollingTasks = mutableListOf<Pair<String, Deferred<*>>>()

                val receiveRevokeMessage = async {
                    swarmApiExecutor.execute(
                        SwarmApiRequest(
                            swarmNodeOverride = snode,
                            swarmPubKeyHex = groupId.hexString,
                            api = retrieveMessageFactory.create(
                                lastHash = lokiApiDatabase.getLastMessageHashValue(
                                    snode,
                                    groupId.hexString,
                                    namespaces.revokedMessages
                                ).orEmpty(),
                                auth = groupAuth,
                                namespace = namespaces.revokedMessages,
                                maxSize = null,
                            )
                        )
                    ).messages
                }

                // Any member can extend, not just an admin: the request authenticates with
                // `groupAuth`, and the storage server explicitly supports a member doing this. Gating
                // it on an admin key meant a group whose admins went quiet lost its configs at 30
                // days while active members polled it daily.
                //
                // The response also doubles as our only signal that a config has been swept from the
                // swarm, so keep hold of it. It's read after the merge below, because putting a
                // config back before merging what we just fetched is how a long-offline device
                // overwrites newer state with older.
                //
                // The throttle sends it at most once an hour per swarm. A poll it skips has no response,
                // which reads as no report: detection and recovery act on this swarm only when it sends.
                //
                // Whether this poll sends it is known as soon as the throttle decides, which is what the
                // keys backfill below waits for. Sent, not succeeded: a failed extend doesn't
                // start the cooldown and is sent again next poll.
                val extendSent = CompletableDeferred<Boolean>()
                val extendTask: Deferred<AlterTtlApi.Result?>? =
                    if (configHashes.all.isNotEmpty()) {
                        async {
                            var response: AlterTtlApi.Result? = null
                            val sent = configTtlExtensionThrottle.extendIfDue(groupId.hexString) {
                                extendSent.complete(true)
                                response = swarmApiExecutor.execute(
                                    SwarmApiRequest(
                                        swarmNodeOverride = snode,
                                        swarmPubKeyHex = groupId.hexString,
                                        api = alterTtlApiApiFactory.create(
                                            messageHashes = configHashes.all,
                                            auth = groupAuth,
                                            alterType = AlterTtlApi.AlterType.Extend,
                                            newExpiry = clock.currentTimeMillis() + SnodeMessage.CONFIG_TTL,
                                        )
                                    )
                                )
                            }
                            extendSent.complete(sent)
                            response
                        }.also {
                            pollingTasks += "extending group config TTL" to it
                            // However the task ends, the backfill must not wait on it forever.
                            it.invokeOnCompletion { extendSent.complete(false) }
                        }
                    } else {
                        extendSent.complete(false)
                        null
                    }

                val groupMessageRetrieval = async {
                    val lastHash = lokiApiDatabase.getLastMessageHashValue(
                        snode,
                        groupId.hexString,
                        namespaces.messages
                    ).orEmpty()


                    swarmApiExecutor.execute(
                        SwarmApiRequest(
                            swarmNodeOverride = snode,
                            swarmPubKeyHex = groupId.hexString,
                            api = retrieveMessageFactory.create(
                                lastHash = lastHash,
                                auth = groupAuth,
                                namespace = namespaces.messages,
                                maxSize = null,
                            )
                        )
                    )
                }

                val groupConfigRetrieval = listOf(
                    namespaces.keys,
                    namespaces.info,
                    namespaces.members
                ).map { ns ->
                    async {
                        swarmApiExecutor.execute(
                            SwarmApiRequest(
                                swarmPubKeyHex = groupId.hexString,
                                swarmNodeOverride = snode,
                                api = retrieveMessageFactory.create(
                                    lastHash = lokiApiDatabase.getLastMessageHashValue(
                                        snode,
                                        groupId.hexString,
                                        ns
                                    ).orEmpty(),
                                    auth = groupAuth,
                                    namespace = ns,
                                    maxSize = null,
                                )
                            )
                        ).messages
                    }
                }

                // The retrieval of the all group messages can be done concurrently,
                // however, in order for the messages to be able to be decrypted, the config messages
                // must be processed first.
                pollingTasks += "polling and handling group config keys and messages" to async {
                    val result = runCatching {
                        val (keysMessage, infoMessage, membersMessage) = groupConfigRetrieval.awaitAll()
                        val tookEverythingIn =
                            handleGroupConfigMessages(keysMessage, infoMessage, membersMessage)
                        saveLastMessageHash(snode, keysMessage, namespaces.keys, cursorEpoch)
                        saveLastMessageHash(snode, infoMessage, namespaces.info, cursorEpoch)
                        saveLastMessageHash(snode, membersMessage, namespaces.members, cursorEpoch)

                        val noKeysAfterMerge = configFactoryProtocol.withGroupConfigs(groupId) {
                            it.groupKeys.size() == 0
                        }

                        val regularMessages = groupMessageRetrieval.await()
                        handleMessages(regularMessages.messages)

                        regularMessages.messages.maxByOrNull { it.timestamp }?.let { newest ->
                            lokiApiDatabase.setLastMessageHashValue(
                                snode = snode,
                                publicKey = groupId.hexString,
                                newValue = newest.hash,
                                namespace = namespaces.messages,
                                since = cursorEpoch,
                            )
                        }

                        // Proactive, and deliberately NOT inside the detection block below. The two ask
                        // opposite questions — detection fires when the swarm has LOST a hash, backfill
                        // when WE lack bytes for one the swarm still HAS — so a backfill hung off
                        // detection would run only once its own window had already closed.
                        //
                        // It stores nothing: it restores the input the recovery path below needs, rather
                        // than doing that path's job a second time.
                        //
                        // WHY IT SITS HERE, after the merge and after the last-hash writes above:
                        //
                        //  - the poll's own merge has already run, so this cannot perturb the
                        //    merged-versus-given accounting that decides `tookEverythingIn` — and that
                        //    value gates recovery, so skewing it would silently disable the thing this
                        //    exists to feed
                        //  - a group whose keys arrived in THIS poll is therefore already counted, and
                        //    stops qualifying without a fetch
                        //
                        // It does NOT sit here for last-hash safety. That is structural: the backfill calls
                        // the retrieve layer directly and never calls setLastMessageHashValue, so it cannot
                        // move the cursor from any position. Do not weaken that into a positional argument.
                        // Only on a poll that sends the extend. The force rekey needs this poll's backfill to
                        // have failed and this poll's expiry check to say the keys are gone, and only a poll
                        // that sends the extend has an expiry check. A backfill run on any other poll starts
                        // its bar without a check to pair with, and can keep taking the attempt the next
                        // extend poll needed, so the rekey never gets one.
                        val backfill = if (!extendSent.await()) KeysBackfill.NotAttempted else runCatching {
                            expiredConfigRecovery.backfillIfNeeded(groupId, groupAuth, snode)
                        }
                            .onFailure { e ->
                                if (e is CancellationException) throw e
                                // A backfill is an optimisation on top of the poll; it must never be the
                                // reason the poll fails.
                                logE("Keys backfill failed", e)
                            }
                            // A throw is not an attempt: nothing was established about the swarm.
                            .getOrDefault(KeysBackfill.NotAttempted)

                        // Once an hour, with the extend, our Pro proof is brought up to date in a group
                        // that holds an older one. It runs after the merge so the proof is written over
                        // the group's current info rather than ahead of it.
                        if (extendSent.await()) groupAdminProofRefresher.refreshGroup(groupId)

                        // Left until last: the configs above have been taken in, which is what makes it
                        // safe to put back anything the swarm has lost, and nothing else should wait
                        // on the expire response. Its failure is already reported via pollingTasks.
                        val expiryReport = extendTask?.let { task ->
                            runCatching { task.await() }.getOrNull()?.expiry
                        }
                        expiredConfigRecovery.onKeysHashesChecked(groupId, expiryReport, configHashes.keys)

                        // Reached whether or not there was anything to merge, and it must stay that
                        // way — a group whose configs have expired returns nothing, so gating this on
                        // having merged something would make recovery unreachable for exactly the
                        // groups that need it.
                        //
                        // It is *not* reached when any of the three namespaces failed: awaitAll()
                        // rethrows the first failure, so a partial answer never counts as level. Nor
                        // when the merge threw, since handleGroupConfigMessages lets that propagate to
                        // the outer runCatching. A keys message libsession rejects is skipped rather
                        // than thrown, so it does not stop the poll here.
                        //
                        // `tookEverythingIn` covers the case neither of those catches: a merge that
                        // skips a message it can't parse and returns normally. No error, nothing to
                        // catch, and the swarm still holds config we haven't incorporated.
                        expiredConfigRecovery.recordConfigMerge(
                            swarmPubKeyHex = groupId.hexString,
                            pollToken = pollToken,
                            tookEverythingIn = tookEverythingIn,
                            refetchedFromStart = refetchingConfig,
                            mergedConfigMessagesForDiagnosticsOnly = keysMessage.isNotEmpty() ||
                                    infoMessage.isNotEmpty() ||
                                    membersMessage.isNotEmpty(),
                        )

                        // The keys hashes alone decide this, and only when the check actually had an
                        // answer. "Expired" means the keys are gone AND this device cannot put them back,
                        // so whether it can is part of the rule rather than something applied to its answer.
                        groupExpired = groupExpiredAfterPoll(
                            noKeysAfterMerge = noKeysAfterMerge,
                            report = expiryReport,
                            keysHashes = configHashes.keys,
                            canRepairKeys = {
                                expiredConfigRecovery.canRepairGroupKeys(groupId, configHashes.keys)
                            },
                            runRecoveryRound = { report ->
                                expiredConfigRecovery.onGroupConfigsChecked(
                                    groupId = groupId,
                                    auth = groupAuth,
                                    report = report,
                                )
                            },
                        )

                        // The force rekey decides everything about whether it may fire, from what this poll
                        // established: the backfill's outcome, the expiry check, and the state as it now
                        // stands. It returns at once unless the backfill failed across the whole swarm.
                        expiredConfigRecovery.rekeyIfUnrecoverable(
                            groupId = groupId,
                            backfill = backfill,
                            report = expiryReport,
                            keysHashes = configHashes.keys,
                            pollToken = pollToken,
                        )

                        // After the forced rekey, so that a rekey it made is pending and is not made twice.
                        // Like it, this needs the level mark that recordConfigMerge set for this poll.
                        expiredConfigRecovery.rekeyIfAsked(groupId = groupId, pollToken = pollToken)

                    }

                    // Revoke message must be handled regardless, and at the end
                    val revokedMessages = receiveRevokeMessage.await()
                    val kickHeld = handleRevoked(revokedMessages, groupAccess(groupConfigRetrieval))
                    if (!kickHeld) {
                        saveLastMessageHash(snode, revokedMessages, namespaces.revokedMessages, cursorEpoch)
                    }

                    // Propagate any prior exceptions
                    result.getOrThrow()
                }

                // Wait for all tasks to complete, gather any exceptions happened during polling
                val errors = pollingTasks.mapNotNull { (name, task) ->
                    runCatching { task.await() }
                        .exceptionOrNull()
                        ?.takeIf { it !is CancellationException }
                        ?.let { RuntimeException("Error $name", it) }
                }

                // If there were any errors, throw the first one and add the rest as "suppressed" exceptions
                if (errors.isNotEmpty()) {
                    throw errors.first().apply {
                        for (index in 1 until errors.size) {
                            addSuppressed(errors[index])
                        }
                    }
                }
            }
        }

        log("Group($groupId) polling completed, success = ${result.isSuccess}")

        result.getOrThrow()

        GroupPollResult(
            groupExpired = groupExpired
        )
    }

    private fun RetrieveMessageResponse.Message.toConfigMessage(): ConfigMessage {
        return ConfigMessage(hash, data, timestamp.toEpochMilli())
    }

    private fun saveLastMessageHash(
        snode: Snode,
        messages: List<RetrieveMessageResponse.Message>,
        namespace: Int,
        since: LastMessageHashEpoch,
    ) {
        if (messages.isNotEmpty()) {
            lokiApiDatabase.setLastMessageHashValue(
                snode = snode,
                publicKey = groupId.hexString,
                newValue = messages.last().hash,
                namespace = namespace,
                since = since,
            )
        }
    }

    private suspend fun handleRevoked(
        messages: List<RetrieveMessageResponse.Message>,
        access: GroupRevokedMessageHandler.GroupAccess,
    ): Boolean = groupRevokedMessageHandler.handleRevokeMessage(
        groupId,
        messages.map { GroupRevokedMessageHandler.RevokedMessage(it.data, it.timestamp.toEpochMilli()) },
        access,
    )

    private suspend fun groupAccess(configFetches: List<Deferred<*>>): GroupRevokedMessageHandler.GroupAccess =
        GroupRevokedMessageHandler.GroupAccess.fromConfigFetchErrors(configFetches.map { fetch ->
            try {
                fetch.await()
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e
            }
        })

    /**
     * A keys message libsession rejects is skipped, and the rest of the poll's config is merged as usual,
     * so the poll goes on to save its cursors. Any member can store a message to the keys namespace, and
     * libsession rejects one on its bytes alone, so failing the poll over it would fetch and fail on the same
     * message every poll until it expired. Any other failure of the merge still fails the poll.
     *
     * @return whether every message handed to the merge was either taken in or rejected. See
     *  [mergeGroupConfigs].
     */
    private fun handleGroupConfigMessages(
        keysResponse: List<RetrieveMessageResponse.Message>,
        infoResponse: List<RetrieveMessageResponse.Message>,
        membersResponse: List<RetrieveMessageResponse.Message>
    ): Boolean {
        val count = mergeGroupConfigs(
            keys = keysResponse.map { it.toConfigMessage() },
            info = infoResponse.map { it.toConfigMessage() },
            members = membersResponse.map { it.toConfigMessage() },
        ) { keys, info, members, onKeysMessageRejected ->
            log("Handling group config messages(" +
                        "info = ${info.size}, " +
                        "keys = ${keys.size}, " +
                        "members = ${members.size})"
            )
            configFactoryProtocol.mergeGroupConfigMessages(groupId, keys, info, members) { rejected ->
                logE("Skipping keys message ${rejected.hash}, which libsession rejected", rejected)
                onKeysMessageRejected(rejected)
            }
        }

        if (!count.tookEverythingIn) {
            logE("Only merged ${count.merged} of ${count.given} group config messages")
        }

        return count.tookEverythingIn
    }

    private fun handleMessages(messages: List<RetrieveMessageResponse.Message>) {
        if (messages.isEmpty()) {
            return
        }

        val start = System.currentTimeMillis()
        val threadAddress = Address.Group(groupId)

        receivedMessageProcessor.startProcessing("GroupPoller($groupId)") { ctx ->
            for (message in messages) {
                if (receivedMessageHashDatabase.checkOrUpdateDuplicateState(
                        swarmPublicKey = groupId.hexString,
                        namespace = namespaces.messages,
                        hash = message.hash
                    )) {
                    log("Skipping duplicated group message ${message.hash}")
                    continue
                }

                try {
                    val result = messageParser.parseGroupMessage(
                        data = message.data,
                        serverHash = message.hash,
                        groupId = groupId,
                        currentUserId = ctx.currentUserId,
                        currentUserEd25519PrivKey = ctx.currentUserEd25519KeyPair.secretKey.data,
                        serverTimestampMs = message.timestamp.toEpochMilli(),
                        serverExpiryMs = message.expirationMs,
                    )

                    receivedMessageProcessor.processSwarmMessage(
                        threadAddress = threadAddress,
                        message = result.message,
                        proto = result.proto,
                        context = ctx,
                        pro = result.pro,
                    )
                } catch (e: Exception) {
                    logE("Error handling group message", e)
                }
            }
        }

        log("Handled ${messages.size} group messages in ${System.currentTimeMillis() - start}ms")
    }

    @AssistedFactory
    interface Factory {
        fun create(groupId: AccountId, pollSemaphore: Semaphore): GroupPoller
    }
}

/**
 * How many of a poll's config messages the merge was given, how many it took in, and how many keys
 * messages libsession rejected outright.
 */
internal class ConfigMergeCount(val given: Int, val merged: Int, val rejected: Int = 0) {
    /**
     * Whether the poll may mark this device level with the swarm. A clean return from the merge is not
     * evidence of that: a message that fails to parse or verify is skipped and the rest merged, so the
     * count has to be compared.
     *
     * A rejected keys message is accounted for rather than missed. libsession never makes it an active hash,
     * so it cannot mislead detection, and loading it again would fail the same way.
     */
    val tookEverythingIn: Boolean get() = merged + rejected == given
}

/**
 * Merges a poll's messages from the group's three config namespaces with [merge], which returns how many it
 * took in and reports each keys message libsession rejects to the callback it is given. Nothing fetched
 * means nothing to merge, and the swarm holds nothing we lack.
 *
 * Reached only when all three namespaces answered: a failed fetch throws before this.
 */
internal inline fun mergeGroupConfigs(
    keys: List<ConfigMessage>,
    info: List<ConfigMessage>,
    members: List<ConfigMessage>,
    merge: (
        keys: List<ConfigMessage>,
        info: List<ConfigMessage>,
        members: List<ConfigMessage>,
        onKeysMessageRejected: (KeysMessageRejectedException) -> Unit,
    ) -> Int,
): ConfigMergeCount {
    val given = keys.size + info.size + members.size
    if (given == 0) return ConfigMergeCount(given = 0, merged = 0)

    var rejected = 0
    val merged = merge(keys, info, members) { rejected++ }
    return ConfigMergeCount(given = given, merged = merged, rejected = rejected)
}

/** The group namespaces a poll reads, as libsession defines them. */
internal interface GroupNamespaces {
    val keys: Int
    val info: Int
    val members: Int
    val messages: Int
    val revokedMessages: Int

    object Libsession : GroupNamespaces {
        override val keys get() = Namespace.GROUP_KEYS()
        override val info get() = Namespace.GROUP_INFO()
        override val members get() = Namespace.GROUP_MEMBERS()
        override val messages get() = Namespace.GROUP_MESSAGES()
        override val revokedMessages get() = Namespace.REVOKED_GROUP_MESSAGES()
    }
}
