package org.thoughtcrime.securesms.groups

import com.google.common.truth.Truth.assertThat
import network.loki.messenger.libsession_util.PRIORITY_VISIBLE
import network.loki.messenger.libsession_util.ReadableGroupInfoConfig
import network.loki.messenger.libsession_util.ReadableUserGroupsConfig
import network.loki.messenger.libsession_util.pro.ProProof
import network.loki.messenger.libsession_util.util.Bytes
import network.loki.messenger.libsession_util.util.GroupAdminProProof
import network.loki.messenger.libsession_util.util.GroupInfo
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.session.libsession.network.SnodeClock
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.GroupConfigs
import org.session.libsession.utilities.UserConfigs
import org.session.libsignal.utilities.AccountId
import org.thoughtcrime.securesms.auth.LoginStateRepository
import org.thoughtcrime.securesms.pro.db.ProDatabase
import java.time.Instant

class UpgradedGroupsCounterTest {
    private val ourId = AccountId("05" + "ef".repeat(32))
    private val now = Instant.ofEpochSecond(1_800_000_000L)

    private fun proof(expirySeconds: Long, tag: Byte = 1) = ProProof(
        revocationTag = ByteArray(32) { tag },
        rotatingPubKey = ByteArray(32) { 2 },
        expirySeconds = expirySeconds,
        signature = ByteArray(64) { 3 },
    )

    private val valid = proof(expirySeconds = now.epochSecond + 3600)
    private val expired = proof(expirySeconds = now.epochSecond - 1)
    private val revoked = proof(expirySeconds = now.epochSecond + 3600, tag = 9)

    private class Group(val proof: ProProof?, val admin: Boolean = true, val kicked: Boolean = false)

    private fun count(vararg groups: Group): Int {
        val ids = groups.indices.map { AccountId("03" + it.toString(16).padStart(64, '0')) }
        val infos = groups.mapIndexed { i, g ->
            GroupInfo.ClosedGroupInfo(
                groupAccountId = ids[i].hexString,
                adminKey = if (g.admin) Bytes(ByteArray(64) { 5 }) else null,
                authData = if (g.admin) null else Bytes(ByteArray(100) { 6 }),
                priority = PRIORITY_VISIBLE,
                invited = false,
                name = "Synthetic group $i",
                destroyed = false,
                joinedAtSecs = 1_700_000_000L,
                kicked = g.kicked,
            )
        }
        val userGroups: ReadableUserGroupsConfig = mock { on { all() } doReturn infos }
        val userConfigs: UserConfigs = mock { on { this.userGroups } doReturn userGroups }
        val configFactory: ConfigFactoryProtocol = mock {
            on { dangerouslyAccessUserConfigs() } doReturn (userConfigs to {})
        }
        groups.forEachIndexed { i, g ->
            val info: ReadableGroupInfoConfig = mock {
                on { getAdminProProof(ourId.hexString) } doReturn
                        g.proof?.let { GroupAdminProProof(ourId.hexString, it, Bytes(ByteArray(64) { 7 })) }
            }
            val configs: GroupConfigs = mock { on { groupInfo } doReturn info }
            org.mockito.kotlin.whenever(configFactory.dangerouslyAccessGroupConfigs(ids[i])).thenReturn(configs to {})
        }
        val login: LoginStateRepository = mock { on { requireLocalAccountId() } doReturn ourId }
        val clock: SnodeClock = mock { on { currentTime() } doReturn now }
        val proDatabase: ProDatabase = mock {
            on { isRevoked(any(), any()) } doReturn false
            on { isRevoked(revoked.revocationTagHex, now) } doReturn true
        }
        return UpgradedGroupsCounter(configFactory, login, clock, proDatabase).count()
    }

    @Test
    fun `counts the groups we administer that hold our valid proof`() {
        assertThat(count(Group(valid), Group(valid), Group(proof = null))).isEqualTo(2)
    }

    @Test
    fun `an expired or revoked proof no longer counts`() {
        assertThat(count(Group(expired), Group(revoked), Group(valid))).isEqualTo(1)
    }

    @Test
    fun `a group we no longer administer doesn't count`() {
        assertThat(count(Group(valid, admin = false), Group(valid, kicked = true))).isEqualTo(0)
    }
}
