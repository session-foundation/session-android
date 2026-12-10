package org.thoughtcrime.securesms.groups

import network.loki.messenger.libsession_util.util.MultiEncrypt
import org.session.libsession.database.StorageProtocol
import org.session.libsession.messaging.groups.GroupManagerV2
import org.session.libsession.messaging.sending_receiving.notifications.PushNotificationMetadata
import org.session.libsession.snode.model.RetrieveMessageResponse
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.getGroup
import org.session.libsession.utilities.withGroupConfigs
import org.session.libsignal.utilities.AccountId
import org.session.libsignal.utilities.IdPrefix
import org.session.libsignal.utilities.Log
import javax.inject.Inject
import javax.inject.Provider

class GroupRevokedMessageHandler @Inject constructor(
    private val configFactoryProtocol: ConfigFactoryProtocol,
    private val storage: StorageProtocol,
    private val groupManagerV2: Provider<GroupManagerV2>,
) {
    /** A message from the group's revoked namespace, with the time the swarm stored it if known. */
    class RevokedMessage(val data: ByteArray, val swarmTimestampMs: Long?) {
        companion object {
            /**
             * A message a poll fetched. Reading its timestamp throws when the swarm sent none; an unknown
             * time is kept as null, which still lets a kick apply.
             */
            fun fromPoll(message: RetrieveMessageResponse.Message) = RevokedMessage(
                data = message.data,
                swarmTimestampMs = runCatching { message.timestamp.toEpochMilli() }.getOrNull(),
            )

            /** A message delivered by push, with the time the swarm stored it from the push's metadata. */
            fun fromPush(data: ByteArray, metadata: PushNotificationMetadata) =
                RevokedMessage(data = data, swarmTimestampMs = metadata.timestampMs)
        }
    }

    suspend fun handleRevokeMessage(
        groupId: AccountId,
        messages: List<RevokedMessage>,
    ) {
        messages.forEach { message ->
            val decoded = configFactoryProtocol.decryptForUser(
                message.data,
                MultiEncrypt.KICKED_DOMAIN,
                groupId,
            )

            if (decoded != null) {
                // The message should be in the format of "<sessionIdPubKeyBinary><messageGenerationASCII>",
                // where the pub key is 32 bytes, so we need to have at least 33 bytes of data
                if (decoded.size < 33) {
                    Log.w(TAG, "Received an invalid kicked message, expecting at least 33 bytes, got ${decoded.size}")
                    return@forEach
                }

                val sessionId = AccountId(IdPrefix.STANDARD, decoded.copyOfRange(0, 32)) // copyOfRange: [start,end)
                val messageGeneration = decoded.copyOfRange(32, decoded.size).decodeToString().toIntOrNull()
                if (messageGeneration == null) {
                    Log.w(TAG, "Received an invalid kicked message: missing message generation")
                    return@forEach
                }

                val currentKeysGeneration = configFactoryProtocol.withGroupConfigs(groupId) {
                    it.groupKeys.currentGeneration()
                }

                val isForMe = sessionId.hexString == storage.getUserPublicKey()
                Log.d(TAG, "Received kicked message, for us? ${isForMe}, message key generation = $messageGeneration, our key generation = $currentKeysGeneration")

                if (isForMe && messageGeneration >= currentKeysGeneration) {
                    val joinedAtSecs = configFactoryProtocol.getGroup(groupId)?.joinedAtSecs
                    if (kickPredatesJoining(message.swarmTimestampMs, joinedAtSecs)) {
                        Log.d(TAG, "Ignoring a kicked message stored before we last joined the group")
                        return@forEach
                    }
                    groupManagerV2.get().handleKicked(groupId)
                }
            }
        }
    }

    companion object {
        private const val TAG = "GroupRevokedMessageHandler"
    }
}

/**
 * Whether a kick was stored on the swarm before this device last joined the group, and so belongs to an
 * earlier membership.
 *
 * The generation check alone does not settle this. A member removed and then re-invited by an admin whose
 * rekey was still pending rejoins holding the generation the old kick was stamped with, and would be removed
 * again by it. Only admins can write to the revoked namespace, so the time the swarm stored the kick can be
 * trusted. A kick sent after joining still applies, and so does any kick when either time is unknown:
 * leaving a removed member in the group is worse than acting on an old kick.
 */
internal fun kickPredatesJoining(kickSwarmTimestampMs: Long?, joinedAtSecs: Long?): Boolean =
    kickSwarmTimestampMs != null && kickSwarmTimestampMs > 0 &&
            joinedAtSecs != null && joinedAtSecs > 0 &&
            kickSwarmTimestampMs < joinedAtSecs * 1000
