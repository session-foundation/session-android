package org.thoughtcrime.securesms.groups

import network.loki.messenger.libsession_util.util.MultiEncrypt
import org.session.libsession.database.StorageProtocol
import org.session.libsession.messaging.groups.GroupManagerV2
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.withGroupConfigs
import org.session.libsession.utilities.withUserConfigs
import org.session.libsignal.utilities.AccountId
import org.session.libsignal.utilities.IdPrefix
import org.session.libsignal.utilities.Log
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Provider

class GroupRevokedMessageHandler @Inject constructor(
    private val configFactoryProtocol: ConfigFactoryProtocol,
    private val storage: StorageProtocol,
    private val groupManagerV2: Provider<GroupManagerV2>,
) {
    class RevokedMessage(val data: ByteArray, val serverTimestampMs: Long)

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

                val (keyCount, currentKeysGeneration) = configFactoryProtocol.withGroupConfigs(groupId) {
                    it.groupKeys.size() to it.groupKeys.currentGeneration()
                }

                val isForMe = sessionId.hexString == storage.getUserPublicKey()
                Log.d(TAG, "Received kicked message, for us? ${isForMe}, message key generation = $messageGeneration, our key generation = $currentKeysGeneration, keys held = $keyCount")

                if (!isForMe) return@forEach

                if (keyCount == 0) {
                    // With no keys our generation reads as 0, which every kick passes, including one
                    // from a membership that a later invitation replaced: kicks stay in the swarm for
                    // their full TTL and are fetched again after a re-join. Judge the kick by when it
                    // was stored instead. Waiting for keys would not do, because a member who is
                    // still revoked never receives any.
                    val joinedAtMs = configFactoryProtocol.withUserConfigs {
                        it.userGroups.getClosedGroup(groupId.hexString)?.joinedAtSecs
                    }?.let { TimeUnit.SECONDS.toMillis(it) } ?: 0L

                    // A zero joinedAt means we can't tell, and a kick we wrongly drop leaves the
                    // member stuck in a group they can no longer read.
                    if (joinedAtMs > 0 && message.serverTimestampMs < joinedAtMs) {
                        Log.w(TAG, "Ignoring kicked message stored before we joined the group")
                        return@forEach
                    }
                } else if (messageGeneration < currentKeysGeneration) {
                    return@forEach
                }

                groupManagerV2.get().handleKicked(groupId)
            }
        }
    }

    companion object {
        private const val TAG = "GroupRevokedMessageHandler"
    }
}