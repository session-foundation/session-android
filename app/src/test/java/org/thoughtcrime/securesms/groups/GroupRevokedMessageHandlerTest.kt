package org.thoughtcrime.securesms.groups

import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import network.loki.messenger.libsession_util.ReadableUserGroupsConfig
import network.loki.messenger.libsession_util.util.Bytes
import network.loki.messenger.libsession_util.util.GroupInfo
import network.loki.messenger.libsession_util.util.MultiEncrypt
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.session.libsession.database.StorageProtocol
import org.session.libsession.messaging.groups.GroupManagerV2
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.GroupConfigs
import org.session.libsession.utilities.UserConfigs
import org.session.libsignal.utilities.AccountId
import org.session.libsignal.utilities.IdPrefix
import org.thoughtcrime.securesms.groups.GroupRevokedMessageHandler.RevokedMessage
import org.thoughtcrime.securesms.util.MockLoggingRule

/**
 * A kick stays in the group's swarm for its full TTL, so a member who is removed and then invited back
 * fetches their old kick again after re-joining. Only a kick from the current membership may remove us.
 */
class GroupRevokedMessageHandlerTest {
    @get:Rule
    val loggingRule = MockLoggingRule()

    private val groupId = AccountId(IdPrefix.GROUP, ByteArray(32) { 1 })
    private val ourPubKey = ByteArray(32) { 2 }
    private val rawKick = byteArrayOf(9, 9, 9)

    private val joinedAtSecs = 1_800_000_000L
    private val beforeWeJoinedMs = (joinedAtSecs - 3_600) * 1000
    private val afterWeJoinedMs = (joinedAtSecs + 3_600) * 1000

    private val groupConfigs = mockk<GroupConfigs>(relaxed = true)
    private val userGroups = mockk<ReadableUserGroupsConfig>()
    private val configFactory = mockk<ConfigFactoryProtocol>(relaxed = true)
    private val storage = mockk<StorageProtocol>(relaxed = true)
    private val groupManager = mockk<GroupManagerV2>(relaxed = true)

    private val handler = GroupRevokedMessageHandler(configFactory, storage) { groupManager }

    @Before
    fun setUp() {
        every { storage.getUserPublicKey() } returns AccountId(IdPrefix.STANDARD, ourPubKey).hexString
        every { configFactory.dangerouslyAccessGroupConfigs(groupId) } returns (groupConfigs to {})
        val userConfigs = mockk<UserConfigs>()
        every { userConfigs.userGroups } returns userGroups
        every { configFactory.dangerouslyAccessUserConfigs() } returns (userConfigs to {})
        weJoinedAt(joinedAtSecs)
    }

    private fun weJoinedAt(secs: Long) {
        every { userGroups.getClosedGroup(groupId.hexString) } returns GroupInfo.ClosedGroupInfo(
            groupAccountId = groupId.hexString,
            adminKey = null,
            authData = Bytes(ByteArray(100) { 4 }),
            priority = 0L,
            invited = false,
            name = "A group",
            kicked = false,
            destroyed = false,
            joinedAtSecs = secs,
        )
    }

    private fun kickAtGeneration(generation: Int) {
        every { configFactory.decryptForUser(rawKick, MultiEncrypt.KICKED_DOMAIN, groupId) } returns
            ourPubKey + generation.toString().encodeToByteArray()
    }

    private fun ourKeys(count: Int, currentGeneration: Int) {
        every { groupConfigs.groupKeys.size() } returns count
        every { groupConfigs.groupKeys.currentGeneration() } returns currentGeneration
    }

    private fun receive(storedAtMs: Long) = runBlocking {
        handler.handleRevokeMessage(groupId, listOf(RevokedMessage(rawKick, storedAtMs)))
    }

    @Test
    fun `old kick with no keys loaded does not remove us`() {
        kickAtGeneration(3)
        ourKeys(count = 0, currentGeneration = 0)

        receive(storedAtMs = beforeWeJoinedMs)

        coVerify(exactly = 0) { groupManager.handleKicked(any()) }
    }

    @Test
    fun `old kick below our generation does not remove us`() {
        kickAtGeneration(3)
        ourKeys(count = 2, currentGeneration = 4)

        receive(storedAtMs = beforeWeJoinedMs)

        coVerify(exactly = 0) { groupManager.handleKicked(any()) }
    }

    @Test
    fun `current kick removes us`() {
        kickAtGeneration(4)
        ourKeys(count = 2, currentGeneration = 4)

        receive(storedAtMs = afterWeJoinedMs)

        coVerify(exactly = 1) { groupManager.handleKicked(groupId) }
    }

    @Test
    fun `kick stored after we joined removes us even though we never got keys`() {
        // A member who is still revoked can read kicks but not the keys.
        kickAtGeneration(4)
        ourKeys(count = 0, currentGeneration = 0)

        receive(storedAtMs = afterWeJoinedMs)

        coVerify(exactly = 1) { groupManager.handleKicked(groupId) }
    }

    @Test
    fun `kick with no keys and no join time removes us`() {
        kickAtGeneration(3)
        ourKeys(count = 0, currentGeneration = 0)
        weJoinedAt(0L)

        receive(storedAtMs = beforeWeJoinedMs)

        coVerify(exactly = 1) { groupManager.handleKicked(groupId) }
    }
}
