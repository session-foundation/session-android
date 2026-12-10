package org.thoughtcrime.securesms.configs

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import network.loki.messenger.libsession_util.MutableGroupKeysConfig
import network.loki.messenger.libsession_util.Namespace
import network.loki.messenger.libsession_util.util.ConfigPush
import org.session.libsession.database.StorageProtocol
import org.session.libsession.database.userAuth
import org.session.libsession.network.SnodeClock
import org.session.libsession.network.model.PathStatus
import org.session.libsession.network.onion.PathManager
import org.session.libsession.network.snode.SwarmDirectory
import org.session.libsession.snode.OwnedSwarmAuth
import org.session.libsession.snode.SnodeMessage
import org.session.libsession.snode.SwarmAuth
import org.session.libsession.snode.model.StoreMessageResponse
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.ConfigPushResult
import org.session.libsession.utilities.ConfigUpdateNotification
import org.session.libsession.utilities.MutableGroupConfigs
import org.session.libsession.utilities.UserConfigType
import org.session.libsession.utilities.getGroup
import org.session.libsession.utilities.userConfigsChanged
import org.session.libsession.utilities.withMutableGroupConfigs
import org.session.libsession.utilities.withMutableUserConfigs
import org.session.libsession.utilities.withUserConfigs
import org.session.libsignal.utilities.AccountId
import org.session.libsignal.utilities.Base64
import org.session.libsignal.utilities.Log
import org.session.libsignal.utilities.Snode
import org.session.libsignal.utilities.retryWithUniformInterval
import org.thoughtcrime.securesms.api.snode.DeleteMessageApi
import org.thoughtcrime.securesms.api.snode.SnodeApiExecutor
import org.thoughtcrime.securesms.api.snode.SnodeApiRequest
import org.thoughtcrime.securesms.api.snode.StoreMessageApi
import org.thoughtcrime.securesms.api.snode.execute
import org.thoughtcrime.securesms.auth.AuthAwareComponent
import org.thoughtcrime.securesms.auth.LoggedInState
import org.thoughtcrime.securesms.util.NetworkConnectivity
import javax.inject.Inject

private const val TAG = "ConfigUploader"

/**
 * This class is responsible for sending the local config changes to the swarm.
 *
 * Note: This class is listening ONLY to the config system changes. If you change any local database
 * data, this class will not be aware of it. You'll need to update the config system
 * for this class to pick up these changes.
 *
 * @see ConfigToDatabaseSync For syncing the config changes to the local database.
 *
 * It does so by listening for changes in the config factory.
 */
class ConfigUploader @Inject constructor(
    private val configFactory: ConfigFactoryProtocol,
    private val storageProtocol: StorageProtocol,
    private val clock: SnodeClock,
    private val networkConnectivity: NetworkConnectivity,
    private val swarmDirectory: SwarmDirectory,
    private val pathManager: PathManager,
    private val snodeApiExecutor: SnodeApiExecutor,
    private val storeMessageApiFactory: StoreMessageApi.Factory,
    private val deleteMessageApiFactory: DeleteMessageApi.Factory,
) : AuthAwareComponent {
    /**
     * A flow that only emits when
     * 1. There's internet connection AND,
     * 2. The onion path is available
     *
     * The value pushed doesn't matter as nothing is emitted when the conditions are not met.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun pathBecomesAvailable(): Flow<*> = networkConnectivity.networkAvailable
        .flatMapLatest { hasNetwork ->
            if (hasNetwork) {
                pathManager.status.filter { it == PathStatus.READY }
            } else {
                emptyFlow()
            }
        }

    @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
    override suspend fun doWhileLoggedIn(loggedInState: LoggedInState) {
        supervisorScope {
            launch {
                // For any of these events, we need to push the user configs:
                // - The onion path has just become available to use
                // - The user configs have been modified
                // Also, these events are only relevant when there's a logged in user

                merge(
                    pathBecomesAvailable(),
                    configFactory.userConfigsChanged()
                        .filter { !it.fromMerge }
                        .debounce(1000L)
                ).collect {
                    try {
                        retryWithUniformInterval {
                            pushUserConfigChangesIfNeeded()
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e

                        Log.e(TAG, "Failed to push user configs", e)
                    }
                }
            }

            launch {
                groupsToPush().collect { groupId ->
                    try {
                        retryWithUniformInterval {
                            pushGroupConfigsChangesIfNeeded(groupId)
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e

                        Log.e(TAG, "Failed to push group configs", e)
                    }
                }
            }
        }
    }

    /**
     * The groups whose configs should be pushed, each as it becomes due.
     *
     * Each group's changes are debounced on their own. A change to one group must not hold back or drop
     * the push of another that changed just before it: a rekey or a member change waits on that push.
     */
    /** The namespace group keys messages are stored in. Tests on the JVM set it, as it is read from libsession. */
    internal var groupKeysNamespace: () -> Int = { Namespace.GROUP_KEYS() }

    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun groupsToPush(): Flow<AccountId> = merge(
        // When the onion request path changes, we need to examine all the groups
        // and push the pending configs for them
        pathBecomesAvailable().flatMapLatest {
            configFactory.withUserConfigs { configs -> configs.userGroups.allClosedGroupInfo() }
                .asSequence()
                .filter { !it.destroyed && !it.kicked }
                .map { AccountId(it.groupAccountId) }
                .asFlow()
        },

        // Or, when a group config is updated, we need to push the changes for that group
        configFactory.configUpdateNotifications
            .filterIsInstance<ConfigUpdateNotification.GroupConfigsUpdated>()
            .map { it.groupId }
            .debouncePerGroup(GROUP_PUSH_DEBOUNCE_MS)
    )

    private suspend fun pushGroupConfigsChangesIfNeeded(groupId: AccountId) {
        // Only admin can push group configs
        val adminKey = configFactory.getGroup(groupId)?.adminKey
        if (adminKey == null) {
            Log.i(TAG, "Skipping group config push without admin key")
            return
        }

        pushGroupConfigsChangesIfNeeded(adminKey.data, groupId) { groupConfigAccess ->
            configFactory.withMutableGroupConfigs(groupId) {
                groupConfigAccess(it)
            }
        }
    }

    /**
     * Gather the group configs data and tries to push to the swarm. Generally, any change to existing
     * configs will be batched and pushed automatically, namely operations done with
     * [ConfigFactoryProtocol.withMutableGroupConfigs], you shouldn't need to call this method.
     * This method is only useful when you are about to create a new group where you want a
     * finer control over how the configs are pushed/persisted.
     *
     * Note: this method doesn't help you with persisting the config changes to the local database,
     * it's merely a helper to push the changes to the swarm.
     *
     */
    suspend fun pushGroupConfigsChangesIfNeeded(
        adminKey: ByteArray,
        groupId: AccountId,
        groupConfigAccess: ((MutableGroupConfigs) -> Unit) -> Unit
    ) = coroutineScope {
        var membersPush: ConfigPush? = null
        var infoPush: ConfigPush? = null
        var keysPush: ByteArray? = null


        // Gather data to push
        groupConfigAccess { configs ->
            if (configs.groupMembers.needsPush()) {
                membersPush = runCatching { configs.groupMembers.push() }
                    .onFailure { Log.w(TAG, "Error generating group members config push", it) }
                    .getOrNull()
            }

            if (configs.groupInfo.needsPush()) {
                infoPush = runCatching { configs.groupInfo.push() }
                    .onFailure { Log.w(TAG, "Error generating group info config push", it) }
                    .getOrNull()
            }

            keysPush = configs.groupKeys.pendingConfig()
        }

        // Nothing to push?
        if (membersPush == null && infoPush == null && keysPush == null) {
            return@coroutineScope
        }

        Log.d(TAG, "Pushing group configs")

        val snode = swarmDirectory.getSingleTargetSnode(groupId.hexString)
        val auth = OwnedSwarmAuth.ofClosedGroup(groupId, adminKey)

        // Keys push is different: it doesn't have the delete call so we don't call pushConfig.
        // Keys must be pushed first because the other configs depend on it.
        val keysPushResult = keysPush?.let { push ->
            snodeApiExecutor.execute(
                SnodeApiRequest(
                    snode = snode,
                    api = storeMessageApiFactory.create(
                        namespace = groupKeysNamespace(),
                        message = SnodeMessage(
                            auth.accountId.hexString,
                            Base64.encodeBytes(push),
                            SnodeMessage.CONFIG_TTL,
                            clock.currentTimeMillis(),
                        ),
                        auth = auth
                    )
                )
            ).let(::listOf).toConfigPushResult()
        }

        // Spawn the config pushing concurrently
        val membersConfigHashTask = membersPush?.let { push ->
            async {
                push to pushConfig(
                    auth,
                    snode,
                    push,
                    Namespace.GROUP_MEMBERS()
                )
            }
        }

        val infoConfigHashTask = infoPush?.let { push ->
            async {
                push to pushConfig(auth, snode, push, Namespace.GROUP_INFO())
            }
        }

        // Wait for all other config push to come back
        val memberPushResult = membersConfigHashTask?.await()
        val infoPushResult = infoConfigHashTask?.await()

        // Confirm the push
        val storedKeys = keysPush
        groupConfigAccess { configs ->
            memberPushResult?.let { (push, result) -> configs.groupMembers.confirmPushed(push.seqNo, result.hashes.toTypedArray()) }
            infoPushResult?.let { (push, result) -> configs.groupInfo.confirmPushed(push.seqNo, result.hashes.toTypedArray()) }
            if (storedKeys != null && keysPushResult != null) {
                configs.groupKeys.loadStoredKeysMessage(
                    stored = storedKeys,
                    hashes = keysPushResult.hashes,
                    timestampMs = keysPushResult.timestamp.toEpochMilli(),
                )
            }
        }

        Log.i(
            TAG,
            "Pushed group configs, " +
                    "info = ${infoPush != null}, " +
                    "members = ${membersPush != null}, " +
                    "keys = ${keysPush != null}"
        )
    }

    private suspend fun pushConfig(
        auth: SwarmAuth,
        snode: Snode,
        push: ConfigPush,
        namespace: Int
    ): ConfigPushResult {
        // Use a coroutineScope to push all messages concurrently, and if one of them fails the whole
        // process will be cancelled. This is the requirement of pushing config: all messages have
        // to be sent successfully for us to consider this process as success
        val responses = coroutineScope {
            val timestamp = clock.currentTimeMillis()

            Log.d(TAG, "Pushing ${push.messages.size} config messages")

            push.messages
                .map { message ->
                    async {
                        snodeApiExecutor.execute(
                            SnodeApiRequest(
                                snode = snode,
                                api = storeMessageApiFactory.create(
                                    namespace = namespace,
                                    message = SnodeMessage(
                                        auth.accountId.hexString,
                                        Base64.encodeBytes(message.data),
                                        SnodeMessage.CONFIG_TTL,
                                        timestamp,
                                    ),
                                    auth = auth
                                )
                            )
                        )
                    }
                }
                .awaitAll()
        }

        if (push.obsoleteHashes.isNotEmpty()) {
            snodeApiExecutor.execute(
                SnodeApiRequest(
                    snode = snode,
                    api = deleteMessageApiFactory.create(
                        swarmAuth = auth,
                        messageHashes = push.obsoleteHashes
                    )
                )
            )
        }

        return responses.toConfigPushResult()
    }

    private suspend fun pushUserConfigChangesIfNeeded() = coroutineScope {
        val userAuth = requireNotNull(storageProtocol.userAuth) {
            "Current user not available"
        }

        // Gather all the user configs that need to be pushed
        val pushes = configFactory.withMutableUserConfigs { configs ->
            UserConfigType.entries
                .mapNotNull { type ->
                    val config = configs.getConfig(type)
                    if (!config.needsPush()) {
                        return@mapNotNull null
                    }

                    val configPush = runCatching { config.push() }
                        .onFailure { Log.w(TAG, "Error generating $type config", it) }
                        .getOrNull()
                        ?: return@mapNotNull null

                    type to configPush
                }
        }

        if (pushes.isEmpty()) {
            return@coroutineScope
        }

        Log.d(TAG, "Pushing ${pushes.size} user configs")

        val snode = swarmDirectory.getSingleTargetSnode(userAuth.accountId.hexString)

        val pushTasks = pushes.map { (configType, configPush) ->
            async {
                Triple(configType, configPush, pushConfig(
                    userAuth,
                    snode,
                    configPush,
                    configType.namespace
                ))
            }
        }

        val pushResults =
            pushTasks.awaitAll().associate { (configType, push, result) -> configType to (push to result) }

        Log.d(TAG, "Pushed ${pushResults.size} user configs")

        configFactory.confirmUserConfigsPushed(
            contacts = pushResults[UserConfigType.CONTACTS],
            userGroups = pushResults[UserConfigType.USER_GROUPS],
            convoInfoVolatile = pushResults[UserConfigType.CONVO_INFO_VOLATILE],
            userProfile = pushResults[UserConfigType.USER_PROFILE]
        )
    }

    private fun List<StoreMessageResponse>.toConfigPushResult(): ConfigPushResult {
        return ConfigPushResult(
            hashes = map { it.hash },
            timestamp = first().timestamp
        )
    }
}

/**
 * Loads the keys message the uploader stored, under each hash the swarm returned for it.
 *
 * This is the message that was stored, which need not be the one pending now. A rekey made while the store
 * was in flight, such as an invite's while an earlier rekey is pending, replaces the pending message. Loading
 * that one instead would record it under a hash it was never stored at, and it would never be stored, so the
 * admin would encrypt with a key no member is given. Loaded this way, the newer rekey stays pending and is
 * pushed after this confirmation, which reports a change to the group.
 */
internal fun MutableGroupKeysConfig.loadStoredKeysMessage(stored: ByteArray, hashes: List<String>, timestampMs: Long) {
    for (hash in hashes) {
        loadKey(stored, hash, timestampMs)
    }
}

/**
 * Emits each group a while after its last change, waiting [timeoutMs] from each change to that group.
 *
 * This is a debounce kept per group. A plain debounce over the whole stream emits only the last group of
 * a burst, so a group that changed just before another would not be emitted until it changed again.
 */
internal fun Flow<AccountId>.debouncePerGroup(timeoutMs: Long): Flow<AccountId> = channelFlow {
    val waiting = HashMap<AccountId, Job>()
    collect { groupId ->
        waiting[groupId]?.cancel()
        waiting[groupId] = launch {
            delay(timeoutMs)
            send(groupId)
        }
    }
}

private const val GROUP_PUSH_DEBOUNCE_MS = 1000L
