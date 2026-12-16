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

/**
 * Keeps our Pro proof current in the groups we administer that already hold it, so a group made Pro
 * through us stays Pro for as long as our access lasts.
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
        val own = groupMemberLimits.ownProConfigForGroups() ?: return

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
     * catches a group whose configs weren't available when our proof was renewed.
     */
    fun refreshGroup(groupId: AccountId) {
        val isAdmin = configFactory.withUserConfigs { it.userGroups.getClosedGroup(groupId.hexString) }
            ?.hasAdminKey() == true
        if (!isAdmin) return

        val own = groupMemberLimits.ownProConfigForGroups() ?: return
        refresh(groupId, loginStateRepository.requireLocalAccountId(), own)
    }

    private fun refresh(groupId: AccountId, ourId: AccountId, own: ProConfig) {
        try {
            val stored = configFactory.withGroupConfigs(groupId) {
                it.groupInfo.getAdminProProof(ourId.hexString)?.proof
            }
            if (!shouldRefreshAdminProof(isAdmin = true, stored = stored, own = own.proProof)) return

            configFactory.withMutableGroupConfigs(groupId) {
                it.groupInfo.setAdminProProof(ourId.hexString, own.proProof, own.rotatingPrivateKey.data)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't refresh our Pro proof in a group", e)
        }
    }

    private companion object {
        const val TAG = "GroupAdminProofRefresher"
    }
}

/**
 * Returns whether our [own] proof should replace the [stored] one in a group: only where we are an
 * admin, a proof of ours is already stored, and it differs from the current one.
 */
fun shouldRefreshAdminProof(isAdmin: Boolean, stored: ProProof?, own: ProProof?): Boolean =
    isAdmin && stored != null && own != null && stored != own
