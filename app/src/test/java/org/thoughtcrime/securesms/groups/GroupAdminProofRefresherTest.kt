package org.thoughtcrime.securesms.groups

import com.google.common.truth.Truth.assertThat
import network.loki.messenger.libsession_util.MutableGroupInfoConfig
import network.loki.messenger.libsession_util.PRIORITY_VISIBLE
import network.loki.messenger.libsession_util.ReadableUserGroupsConfig
import network.loki.messenger.libsession_util.pro.ProConfig
import network.loki.messenger.libsession_util.pro.ProProof
import network.loki.messenger.libsession_util.util.Bytes
import network.loki.messenger.libsession_util.util.GroupAdminProProof
import network.loki.messenger.libsession_util.util.GroupInfo
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.MutableGroupConfigs
import org.session.libsession.utilities.UserConfigs
import org.session.libsignal.utilities.AccountId
import org.thoughtcrime.securesms.auth.LoginStateRepository

class GroupAdminProofRefresherTest {
    private val groupId = AccountId("03" + "ab".repeat(32))
    private val ourId = AccountId("05" + "ef".repeat(32))

    private fun proof(expirySeconds: Long) = ProProof(
        revocationTag = ByteArray(32) { 1 },
        rotatingPubKey = ByteArray(32) { 2 },
        expirySeconds = expirySeconds,
        signature = ByteArray(64) { 3 },
    )

    private val oldProof = proof(expirySeconds = 1_800_000_000L)
    private val renewedProof = proof(expirySeconds = 1_800_086_400L)
    private val renewed = ProConfig(proProof = renewedProof, rotatingPrivateKey = Bytes(ByteArray(64) { 4 }))

    private val info: MutableGroupInfoConfig = mock()

    private fun refresher(stored: ProProof?, isAdmin: Boolean = true, own: ProConfig? = renewed): GroupAdminProofRefresher {
        val group = GroupInfo.ClosedGroupInfo(
            groupAccountId = groupId.hexString,
            adminKey = if (isAdmin) Bytes(ByteArray(64) { 5 }) else null,
            authData = if (isAdmin) null else Bytes(ByteArray(100) { 6 }),
            priority = PRIORITY_VISIBLE,
            invited = false,
            name = "Synthetic group",
            destroyed = false,
            joinedAtSecs = 1_700_000_000L,
            kicked = false,
        )
        val userGroups: ReadableUserGroupsConfig = mock { on { getClosedGroup(groupId.hexString) } doReturn group }
        val userConfigs: UserConfigs = mock { on { this.userGroups } doReturn userGroups }

        info.stub(stored)
        val groupConfigs: MutableGroupConfigs = mock { on { groupInfo } doReturn info }
        val configFactory: ConfigFactoryProtocol = mock {
            on { dangerouslyAccessUserConfigs() } doReturn (userConfigs to {})
            on { dangerouslyAccessGroupConfigs(groupId) } doReturn (groupConfigs to {})
            on { dangerouslyAccessMutableGroupConfigs(groupId) } doReturn (groupConfigs to {})
        }
        val limits: GroupMemberLimits = mock { on { ownProConfigForGroups() } doReturn own }
        val login: LoginStateRepository = mock { on { requireLocalAccountId() } doReturn ourId }
        return GroupAdminProofRefresher(configFactory, limits, login)
    }

    private fun MutableGroupInfoConfig.stub(stored: ProProof?) {
        val entry = stored?.let { GroupAdminProProof(ourId.hexString, it, Bytes(ByteArray(64) { 7 })) }
        org.mockito.kotlin.whenever(getAdminProProof(ourId.hexString)).thenReturn(entry)
    }

    @Test
    fun `a renewed proof replaces our older one in a group that holds it`() {
        refresher(stored = oldProof).refreshGroup(groupId)

        verify(info).setAdminProProof(ourId.hexString, renewedProof, renewed.rotatingPrivateKey.data)
    }

    @Test
    fun `a group that doesn't hold our proof isn't given it`() {
        refresher(stored = null).refreshGroup(groupId)

        verify(info, never()).setAdminProProof(any(), any(), any())
    }

    @Test
    fun `a group that holds our current proof isn't written again`() {
        refresher(stored = renewedProof).refreshGroup(groupId)

        verify(info, never()).setAdminProProof(any(), any(), any())
    }

    @Test
    fun `a group we no longer administer isn't written`() {
        refresher(stored = oldProof, isAdmin = false).refreshGroup(groupId)

        verify(info, never()).setAdminProProof(any(), any(), any())
    }

    @Test
    fun `nothing is written without a proof of our own that is valid now`() {
        refresher(stored = oldProof, own = null).refreshGroup(groupId)

        verify(info, never()).setAdminProProof(any(), any(), any())
    }

    @Test
    fun `only a stored proof that differs from ours is refreshed, and only by an admin`() {
        assertThat(shouldRefreshAdminProof(isAdmin = true, stored = oldProof, own = renewedProof)).isTrue()
        assertThat(shouldRefreshAdminProof(isAdmin = true, stored = renewedProof, own = renewedProof)).isFalse()
        assertThat(shouldRefreshAdminProof(isAdmin = true, stored = null, own = renewedProof)).isFalse()
        assertThat(shouldRefreshAdminProof(isAdmin = true, stored = oldProof, own = null)).isFalse()
        assertThat(shouldRefreshAdminProof(isAdmin = false, stored = oldProof, own = renewedProof)).isFalse()
    }
}
