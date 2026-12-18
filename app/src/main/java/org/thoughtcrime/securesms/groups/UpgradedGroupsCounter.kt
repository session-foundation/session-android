package org.thoughtcrime.securesms.groups

import network.loki.messenger.libsession_util.pro.ProProof
import network.loki.messenger.libsession_util.util.GroupInfo
import org.session.libsession.network.SnodeClock
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.withGroupConfigs
import org.session.libsession.utilities.withUserConfigs
import org.session.libsignal.utilities.AccountId
import org.session.libsignal.utilities.Log
import org.thoughtcrime.securesms.auth.LoginStateRepository
import org.thoughtcrime.securesms.pro.db.ProDatabase
import java.time.Instant
import javax.inject.Inject

/**
 * Counts the groups we are upgrading now: groups we still administer whose config holds our own
 * admin proof, while that proof is valid. An entry whose proof expired or was revoked no longer
 * raises the group's limit, so it doesn't count.
 */
class UpgradedGroupsCounter @Inject constructor(
    private val configFactory: ConfigFactoryProtocol,
    private val loginStateRepository: LoginStateRepository,
    private val snodeClock: SnodeClock,
    private val proDatabase: ProDatabase,
) {
    fun count(): Int {
        val ourId = loginStateRepository.requireLocalAccountId().hexString
        val now = snodeClock.currentTime()

        val administered = configFactory.withUserConfigs { configs ->
            configs.userGroups.all()
                .filterIsInstance<GroupInfo.ClosedGroupInfo>()
                .filter { it.hasAdminKey() && !it.destroyed && !it.kicked }
                .map { AccountId(it.groupAccountId) }
        }

        return administered.count { groupId ->
            val stored = try {
                configFactory.withGroupConfigs(groupId) { it.groupInfo.getAdminProProof(ourId)?.proof }
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't read our proof in a group", e)
                null
            }
            stored != null && isCurrentUpgrade(stored, now, proDatabase::isRevoked)
        }
    }

    private companion object {
        const val TAG = "UpgradedGroupsCounter"
    }
}

/** Returns whether a stored admin [proof] still upgrades its group at [now]. */
fun isCurrentUpgrade(proof: ProProof, now: Instant, isRevoked: (String, Instant) -> Boolean): Boolean =
    proof.expirySeconds > now.epochSecond && !isRevoked(proof.revocationTagHex, now)
