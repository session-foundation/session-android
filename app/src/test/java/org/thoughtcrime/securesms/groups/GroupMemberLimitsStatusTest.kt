package org.thoughtcrime.securesms.groups

import com.google.common.truth.Truth.assertThat
import network.loki.messenger.libsession_util.ReadableGroupInfoConfig
import network.loki.messenger.libsession_util.ReadableGroupMembersConfig
import network.loki.messenger.libsession_util.util.GroupMemberLimit
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.session.libsession.network.SnodeClock
import org.session.libsession.utilities.GroupConfigs
import org.thoughtcrime.securesms.pro.ProBackendConfig
import org.thoughtcrime.securesms.pro.ProStatusManager
import org.thoughtcrime.securesms.pro.db.ProDatabase
import java.time.Instant

class GroupMemberLimitsStatusTest {
    private val now = Instant.ofEpochSecond(1_800_000_000)

    // Not the compiled-in production key, as a QA build pointed at a development backend would have.
    private val devBackend = ProBackendConfig(url = "https://pro-dev.invalid", ed25519PubKeyHex = "ab".repeat(32))

    private val members: ReadableGroupMembersConfig = mock()

    private fun configsAnswering(status: GroupMemberLimit): Pair<GroupConfigs, ReadableGroupInfoConfig> {
        val info: ReadableGroupInfoConfig = mock {
            on { memberLimit(any(), any(), any(), any()) } doReturn status
        }
        val configs: GroupConfigs = mock {
            on { groupInfo } doReturn info
            on { groupMembers } doReturn members
        }
        return configs to info
    }

    private fun limits() = GroupMemberLimits(
        configFactory = { mock() },
        proStatusManager = { mock<ProStatusManager> { on { isPostPro() } doReturn true } },
        snodeClock = { mock<SnodeClock> { on { currentTime() } doReturn now } },
        proDatabase = mock<ProDatabase> { on { getRevocations() } doReturn emptyList() },
        proBackendConfig = { devBackend },
        prefs = mock(),
    )

    @Test
    fun `the member limit is worked out with the configured Pro backend key, not libsession's default`() {
        val (configs, info) = configsAnswering(GroupMemberLimit(count = 3, limit = 300, pro = true, proUntil = null))

        limits().statusOf(configs)

        val key = argumentCaptor<ByteArray>()
        verify(info).memberLimit(eq(members), eq(now), eq(emptyList()), key.capture())
        assertThat(key.firstValue).isEqualTo(ByteArray(32) { 0xab.toByte() })
    }
}
