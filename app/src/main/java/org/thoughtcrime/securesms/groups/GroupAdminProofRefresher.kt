package org.thoughtcrime.securesms.groups

import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import network.loki.messenger.libsession_util.pro.ProConfig
import network.loki.messenger.libsession_util.pro.ProProof
import network.loki.messenger.libsession_util.util.GroupInfo
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.withGroupConfigs
import org.session.libsession.utilities.withMutableGroupConfigs
import org.session.libsession.utilities.withUserConfigs
import org.session.libsignal.utilities.AccountId
import org.session.libsignal.utilities.Log
import org.thoughtcrime.securesms.auth.AuthAwareComponent
import org.thoughtcrime.securesms.auth.LoggedInState
import org.thoughtcrime.securesms.auth.LoginStateRepository
import org.thoughtcrime.securesms.pro.watchUserProConfig
import javax.inject.Inject
import javax.inject.Singleton
import java.time.Duration
import java.time.Instant

/**
 * Keeps our Pro proof current in the groups we administer that already hold it, so a group made Pro
 * through us stays Pro for as long as our access lasts, and takes out a lapsed one once our access
 * has ended, so that the group's members stop seeing that we had Pro.
 *
 * It never adds our proof to a group that lacks it. That happens only when an admin upgrades a group,
 * because storing the proof tells the group's members that we have Pro.
 */
@Singleton
class GroupAdminProofRefresher @Inject constructor(
    private val configFactory: ConfigFactoryProtocol,
    private val groupMemberLimits: GroupMemberLimits,
    private val loginStateRepository: LoginStateRepository,
) : AuthAwareComponent {

    override suspend fun doWhileLoggedIn(loggedInState: LoggedInState) {
        configFactory.watchUserProConfig()
            .map { it?.proProof }
            .distinctUntilChanged()
            .collect { refreshAll(loggedInState.accountId) }
    }

    private fun refreshAll(ourId: AccountId) {
        val own = groupMemberLimits.ownProConfigForGroups()

        val administered = configFactory.withUserConfigs { configs ->
            configs.userGroups.all()
                .filterIsInstance<GroupInfo.ClosedGroupInfo>()
                .filter { it.hasAdminKey() && !it.destroyed && !it.kicked }
                .map { AccountId(it.groupAccountId) }
        }

        for (groupId in administered) {
            refresh(groupId, ourId, own)
        }
    }

    /**
     * Brings our proof up to date in [groupId], for a group whose configs we just kept alive. This
     * catches a group whose configs weren't available when our proof was renewed, and a proof of ours
     * that has lapsed since, which no config change announces.
     */
    fun refreshGroup(groupId: AccountId) {
        val isAdmin = configFactory.withUserConfigs { it.userGroups.getClosedGroup(groupId.hexString) }
            ?.hasAdminKey() == true
        if (!isAdmin) return

        refresh(groupId, loginStateRepository.requireLocalAccountId(), groupMemberLimits.ownProConfigForGroups())
    }

    /**
     * Writes our proof into [groupId] on an admin's explicit request, which tells every member that
     * we have Pro.
     *
     * @return whether the proof was written.
     */
    fun upgradeGroup(groupId: AccountId): Boolean {
        val own = groupMemberLimits.ownProConfigForGroups() ?: return false
        val ourId = loginStateRepository.requireLocalAccountId().hexString
        return try {
            configFactory.withMutableGroupConfigs(groupId) {
                it.groupInfo.setAdminProProof(ourId, own.proProof, own.rotatingPrivateKey.data)
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't upgrade a group", e)
            false
        }
    }

    /** Returns whether [groupId] stores a proof of ours, valid or not. */
    fun holdsOwnProof(groupId: AccountId): Boolean {
        val ourId = loginStateRepository.requireLocalAccountId().hexString
        return try {
            configFactory.withGroupConfigs(groupId) { it.groupInfo.getAdminProProof(ourId) != null }
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't read our Pro proof in a group", e)
            false
        }
    }

    /**
     * Erases our proof from [groupId], so its members no longer see that we have Pro. The change is
     * pushed like any other info change; no rekey is needed. The group stays Pro if another admin's
     * proof is stored, and its members are never removed, even if it is now over its limit.
     *
     * Only an admin can write the group's info, so this does nothing in a group we don't administer.
     *
     * @return whether a proof of ours was stored and has been erased.
     */
    fun removeOwnProof(groupId: AccountId): Boolean {
        val isAdmin = configFactory.withUserConfigs { it.userGroups.getClosedGroup(groupId.hexString) }
            ?.hasAdminKey() == true
        if (!isAdmin) return false

        val ourId = loginStateRepository.requireLocalAccountId().hexString
        return try {
            configFactory.withMutableGroupConfigs(groupId) { it.groupInfo.eraseAdminProProof(ourId) }
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't remove our Pro proof from a group", e)
            false
        }
    }

    private fun refresh(groupId: AccountId, ourId: AccountId, own: ProConfig?) {
        try {
            val stored = configFactory.withGroupConfigs(groupId) {
                it.groupInfo.getAdminProProof(ourId.hexString)?.proof
            }
            val update = ownStoredProofUpdate(
                isAdmin = true,
                stored = stored?.let { StoredAdminProof(it, valid = groupMemberLimits.upgradesNow(it)) },
                own = own?.proProof,
                planActive = groupMemberLimits.planActive,
                planInGracePeriod = groupMemberLimits.planInGracePeriod,
            )

            when (update) {
                OwnStoredProofUpdate.WRITE -> if (own != null) {
                    configFactory.withMutableGroupConfigs(groupId) {
                        it.groupInfo.setAdminProProof(ourId.hexString, own.proProof, own.rotatingPrivateKey.data)
                    }
                }

                OwnStoredProofUpdate.ERASE -> configFactory.withMutableGroupConfigs(groupId) {
                    it.groupInfo.eraseAdminProProof(ourId.hexString)
                }

                null -> Unit
            }
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't refresh our Pro proof in a group", e)
        }
    }

    private companion object {
        const val TAG = "GroupAdminProofRefresher"
    }
}

/** Our admin proof as stored in a group, and whether it still makes the group Pro now. */
data class StoredAdminProof(val proof: ProProof, val valid: Boolean)

/** What to do with our own proof entry in a group. */
enum class OwnStoredProofUpdate {
    /** Our current proof replaces the stored one. */
    WRITE,

    /** The stored proof is taken out. */
    ERASE,
}

/**
 * Returns whether a plan whose payment fell due at [accessExpiry] is still covered at [now]: the
 * backend keeps Pro on for a further [gracePeriod] while a renewal is retried.
 */
fun inProGracePeriod(accessExpiry: Instant?, gracePeriod: Duration, now: Instant): Boolean =
    accessExpiry != null && !now.isBefore(accessExpiry) && now.isBefore(accessExpiry.plus(gracePeriod))

/**
 * Returns what to do with our [stored] proof entry in a group, given our [own] proof that is valid
 * now, if any. Only a group that already holds an entry of ours is touched, and only while we are an
 * admin, since storing a proof tells every member that we have Pro.
 *
 * Our proof is written when the stored one no longer makes the group Pro, or when ours expires later,
 * after a renewal. A valid entry isn't replaced by one that expires no later: another of our devices
 * may hold a newer proof than this one has synced, and writing ours would undo it.
 *
 * A lapsed entry, expired or revoked, is erased when we have no proof to put in its place, because it
 * no longer makes the group Pro but still tells every member that we had Pro. While our [planActive]
 * reads as active, or is [planInGracePeriod], a renewed proof may still come and the refresh that
 * follows it writes it here, so the entry is kept for it. Pro stays on through the grace period, and
 * so does the group's upgrade.
 */
fun ownStoredProofUpdate(
    isAdmin: Boolean,
    stored: StoredAdminProof?,
    own: ProProof?,
    planActive: Boolean,
    planInGracePeriod: Boolean,
): OwnStoredProofUpdate? = when {
    !isAdmin || stored == null -> null
    own != null && (!stored.valid || own.expirySeconds > stored.proof.expirySeconds) -> OwnStoredProofUpdate.WRITE
    !stored.valid && own == null && !planActive && !planInGracePeriod -> OwnStoredProofUpdate.ERASE
    else -> null
}
