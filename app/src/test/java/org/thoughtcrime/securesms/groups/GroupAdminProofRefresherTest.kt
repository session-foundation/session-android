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
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.MutableGroupConfigs
import org.session.libsession.utilities.UserConfigs
import org.session.libsignal.utilities.AccountId
import org.thoughtcrime.securesms.auth.LoginStateRepository
import java.time.Duration
import java.time.Instant

class GroupAdminProofRefresherTest {
    private val groupId = AccountId("03" + "ab".repeat(32))
    private val ourId = AccountId("05" + "ef".repeat(32))

    private fun proof(expirySeconds: Long) = ProProof(
        revocationTag = ByteArray(32) { 1 },
        rotatingPubKey = ByteArray(32) { 2 },
        expirySeconds = expirySeconds,
        signature = ByteArray(64) { 3 },
    )

    private val now = 1_799_000_000L
    private val oldProof = proof(expirySeconds = 1_800_000_000L)
    private val renewedProof = proof(expirySeconds = 1_800_086_400L)
    private val lapsedProof = proof(expirySeconds = 1_798_000_000L)
    private val renewed = ProConfig(proProof = renewedProof, rotatingPrivateKey = Bytes(ByteArray(64) { 4 }))

    private val info: MutableGroupInfoConfig = mock()

    private fun refresher(
        stored: ProProof?,
        isAdmin: Boolean = true,
        own: ProConfig? = renewed,
        planActive: Boolean = false,
        planInGracePeriod: Boolean = false,
        revoked: Boolean = false,
    ): GroupAdminProofRefresher {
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
        val limits: GroupMemberLimits = mock {
            on { ownProConfigForGroups() } doReturn own
            on { this.planActive } doReturn planActive
            on { this.planInGracePeriod } doReturn planInGracePeriod
            on { upgradesNow(any()) } doAnswer { !revoked && it.getArgument<ProProof>(0).expirySeconds > now }
        }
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
    fun `our expired entry is erased when we have no proof and our plan doesn't read active`() {
        refresher(stored = lapsedProof, own = null).refreshGroup(groupId)

        verify(info).eraseAdminProProof(ourId.hexString)
    }

    @Test
    fun `our revoked entry is erased when we have no proof and our plan doesn't read active`() {
        refresher(stored = oldProof, own = null, revoked = true).refreshGroup(groupId)

        verify(info).eraseAdminProProof(ourId.hexString)
    }

    @Test
    fun `our lapsed entry is kept while our plan reads active, for the renewed proof to replace`() {
        refresher(stored = lapsedProof, own = null, planActive = true).refreshGroup(groupId)

        verify(info, never()).eraseAdminProProof(any())
        verify(info, never()).setAdminProProof(any(), any(), any())
    }

    @Test
    fun `our expired entry is kept while our plan is in its grace period`() {
        refresher(stored = lapsedProof, own = null, planInGracePeriod = true).refreshGroup(groupId)

        verify(info, never()).eraseAdminProProof(any())
        verify(info, never()).setAdminProProof(any(), any(), any())
    }

    @Test
    fun `our expired entry is erased once the grace period is over`() {
        refresher(stored = lapsedProof, own = null, planInGracePeriod = false).refreshGroup(groupId)

        verify(info).eraseAdminProProof(ourId.hexString)
    }

    @Test
    fun `the grace period runs from the access expiry for the grace period's length`() {
        val accessExpiry = Instant.ofEpochSecond(now)
        val grace = Duration.ofDays(3)

        assertThat(inProGracePeriod(accessExpiry, grace, accessExpiry.minusSeconds(1))).isFalse()
        assertThat(inProGracePeriod(accessExpiry, grace, accessExpiry)).isTrue()
        assertThat(inProGracePeriod(accessExpiry, grace, accessExpiry.plus(grace).minusSeconds(1))).isTrue()
        assertThat(inProGracePeriod(accessExpiry, grace, accessExpiry.plus(grace))).isFalse()
        assertThat(inProGracePeriod(accessExpiry, Duration.ZERO, accessExpiry)).isFalse()
        assertThat(inProGracePeriod(null, grace, accessExpiry)).isFalse()
    }

    @Test
    fun `our lapsed entry is replaced, not erased, when we hold a renewed proof`() {
        refresher(stored = lapsedProof).refreshGroup(groupId)

        verify(info).setAdminProProof(ourId.hexString, renewedProof, renewed.rotatingPrivateKey.data)
        verify(info, never()).eraseAdminProProof(any())
    }

    @Test
    fun `a lapsed entry in a group we no longer administer is left alone`() {
        refresher(stored = lapsedProof, own = null, isAdmin = false).refreshGroup(groupId)

        verify(info, never()).eraseAdminProProof(any())
        verify(info, never()).setAdminProProof(any(), any(), any())
    }

    @Test
    fun `upgrading a group writes our proof into it`() {
        assertThat(refresher(stored = null).upgradeGroup(groupId)).isTrue()

        verify(info).setAdminProProof(ourId.hexString, renewedProof, renewed.rotatingPrivateKey.data)
    }

    @Test
    fun `a group can't be upgraded without a proof of our own that is valid now`() {
        assertThat(refresher(stored = null, own = null).upgradeGroup(groupId)).isFalse()

        verify(info, never()).setAdminProProof(any(), any(), any())
    }

    @Test
    fun `our entry is updated only where it is stored, and only by an admin`() {
        fun stored(proof: ProProof, valid: Boolean = true) = StoredAdminProof(proof, valid)
        fun update(isAdmin: Boolean = true, stored: StoredAdminProof?, own: ProProof?, planActive: Boolean = false) =
            ownStoredProofUpdate(isAdmin, stored, own, planActive, planInGracePeriod = false)

        assertThat(update(stored = stored(oldProof), own = renewedProof)).isEqualTo(OwnStoredProofUpdate.WRITE)
        assertThat(update(stored = stored(renewedProof), own = renewedProof)).isNull()
        assertThat(update(stored = null, own = renewedProof)).isNull()
        assertThat(update(stored = stored(oldProof), own = null)).isNull()
        assertThat(update(isAdmin = false, stored = stored(oldProof), own = renewedProof)).isNull()
        assertThat(update(isAdmin = false, stored = stored(lapsedProof, valid = false), own = null)).isNull()
    }

    @Test
    fun `a valid entry is never replaced by a proof that expires no later`() {
        assertThat(ownStoredProofUpdate(true, StoredAdminProof(renewedProof, valid = true), oldProof, false, false)).isNull()
    }

    @Test
    fun `a lapsed entry is replaced by our proof, or erased only while our plan doesn't read active`() {
        val lapsed = StoredAdminProof(lapsedProof, valid = false)

        fun update(own: ProProof?, planActive: Boolean, planInGracePeriod: Boolean = false) =
            ownStoredProofUpdate(true, lapsed, own, planActive, planInGracePeriod)

        assertThat(update(renewedProof, planActive = false)).isEqualTo(OwnStoredProofUpdate.WRITE)
        assertThat(update(renewedProof, planActive = true)).isEqualTo(OwnStoredProofUpdate.WRITE)
        assertThat(update(own = null, planActive = false)).isEqualTo(OwnStoredProofUpdate.ERASE)
        assertThat(update(own = null, planActive = true)).isNull()
        assertThat(update(own = null, planActive = false, planInGracePeriod = true)).isNull()
    }

    @Test
    fun `removing Pro erases our own proof from a group we administer`() {
        val refresher = refresher(stored = oldProof)
        org.mockito.kotlin.whenever(info.eraseAdminProProof(ourId.hexString)).thenReturn(true)

        assertThat(refresher.removeOwnProof(groupId)).isTrue()
        verify(info).eraseAdminProProof(ourId.hexString)
    }

    @Test
    fun `removing Pro erases nothing in a group we no longer administer`() {
        assertThat(refresher(stored = oldProof, isAdmin = false).removeOwnProof(groupId)).isFalse()

        verify(info, never()).eraseAdminProProof(any())
    }

    @Test
    fun `a group holds our proof only while an entry of ours is stored`() {
        assertThat(refresher(stored = oldProof).holdsOwnProof(groupId)).isTrue()
        assertThat(refresher(stored = null).holdsOwnProof(groupId)).isFalse()
    }
}
