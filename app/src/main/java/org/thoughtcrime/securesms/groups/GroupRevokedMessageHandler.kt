package org.thoughtcrime.securesms.groups

import network.loki.messenger.libsession_util.util.MultiEncrypt
import org.session.libsession.database.StorageProtocol
import org.session.libsession.messaging.groups.GroupManagerV2
import org.session.libsession.network.SnodeClock
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.withGroupConfigs
import org.session.libsession.utilities.withUserConfigs
import org.session.libsignal.utilities.AccountId
import org.session.libsignal.utilities.IdPrefix
import org.session.libsignal.utilities.Log
import org.thoughtcrime.securesms.api.error.UnhandledStatusCodeException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Provider

class GroupRevokedMessageHandler @Inject constructor(
    private val configFactoryProtocol: ConfigFactoryProtocol,
    private val storage: StorageProtocol,
    private val groupManagerV2: Provider<GroupManagerV2>,
    private val clock: SnodeClock,
) {
    class RevokedMessage(val data: ByteArray, val serverTimestampMs: Long)

    /**
     * Whether we can still read the group, going by the config fetch made alongside the kick.
     *
     * Removing a member revokes their access, and the swarm then refuses them every namespace except
     * the revoked one, so a member who holds no keys can still tell a real kick from an old one.
     */
    enum class GroupAccess {
        Granted,
        Revoked,

        /** No fetch was made with the kick (push), or it failed for a reason that says nothing about access. */
        Unknown;

        companion object {
            /** [errors] holds one entry per config fetch: null for a fetch that succeeded. */
            fun fromConfigFetchErrors(errors: List<Throwable?>): GroupAccess = when {
                errors.any { it != null && it.isUnauthorised() } -> Revoked
                errors.all { it == null } -> Granted
                else -> Unknown
            }

            private fun Throwable.isUnauthorised(): Boolean =
                generateSequence(this) { it.cause }
                    .any { it is UnhandledStatusCodeException && it.code == 401 }
        }
    }

    /**
     * Returns true if a kick was held for want of an answer from [access]. The caller must then fetch
     * these messages again rather than move past them.
     */
    suspend fun handleRevokeMessage(
        groupId: AccountId,
        messages: List<RevokedMessage>,
        access: GroupAccess,
    ): Boolean {
        var held = false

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
                    // their full TTL and are fetched again after a re-join. Waiting for keys would not
                    // do, because a member who is still revoked never receives any. Whether the swarm
                    // still lets us read the group answers it instead.
                    if (access != GroupAccess.Revoked) {
                        when {
                            // A kick stored before the invitation we joined on can only be from an
                            // earlier membership, so it needs no answer about access.
                            kickPredatesJoining(message.serverTimestampMs, joinedAtSecs(groupId)) ->
                                Log.w(TAG, "Ignoring kicked message stored before we joined the group")

                            access == GroupAccess.Unknown -> {
                                Log.w(TAG, "Holding kicked message until a poll can tell whether we still have access")
                                held = true
                            }

                            // The node that let us read may not have the revocation yet: an admin can
                            // store the kick before revoking, and a revocation takes time to reach every
                            // node in the swarm. Asking again only makes sense while that could still
                            // be the case.
                            clock.currentTimeMillis() - message.serverTimestampMs < REVOCATION_GRACE_MS -> {
                                Log.w(TAG, "Holding recent kicked message: the revocation may not have reached the node we polled")
                                held = true
                            }

                            else ->
                                Log.w(TAG, "Ignoring kicked message: we hold no keys but can still read the group")
                        }
                        return@forEach
                    }
                } else if (messageGeneration < currentKeysGeneration) {
                    return@forEach
                } else if (kickPredatesJoining(message.serverTimestampMs, joinedAtSecs(groupId))) {
                    // Holding keys does not settle it either. A member removed and then invited back while
                    // the rekey that followed the removal was still pending rejoins with the generation the
                    // old kick was stamped with, and would be removed again by it. Only admins can write to
                    // the revoked namespace, so the time the swarm stored the kick can be trusted.
                    Log.w(TAG, "Ignoring kicked message stored before we last joined the group")
                    return@forEach
                }

                groupManagerV2.get().handleKicked(groupId)
            }
        }

        return held
    }

    private fun joinedAtSecs(groupId: AccountId): Long? =
        configFactoryProtocol.withUserConfigs {
            it.userGroups.getClosedGroup(groupId.hexString)?.joinedAtSecs
        }

    companion object {
        private const val TAG = "GroupRevokedMessageHandler"

        private val REVOCATION_GRACE_MS = TimeUnit.MINUTES.toMillis(5)
    }
}

/**
 * Whether a kick was stored on the swarm before this device last joined the group, and so belongs to an
 * earlier membership. A join time that is missing or zero is not known, and then no kick predates it:
 * leaving a removed member in the group is worse than acting on an old kick.
 */
internal fun kickPredatesJoining(kickSwarmTimestampMs: Long, joinedAtSecs: Long?): Boolean =
    joinedAtSecs != null && joinedAtSecs > 0 && kickSwarmTimestampMs < TimeUnit.SECONDS.toMillis(joinedAtSecs)
