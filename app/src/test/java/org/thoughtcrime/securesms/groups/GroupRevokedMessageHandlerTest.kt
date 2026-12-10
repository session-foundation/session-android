package org.thoughtcrime.securesms.groups

import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import network.loki.messenger.libsession_util.ReadableUserGroupsConfig
import network.loki.messenger.libsession_util.util.Bytes
import network.loki.messenger.libsession_util.util.GroupInfo
import org.junit.Rule
import org.junit.Test
import org.session.libsession.database.StorageProtocol
import org.session.libsession.messaging.groups.GroupManagerV2
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.MutableGroupConfigs
import org.session.libsession.utilities.UserConfigs
import org.session.libsignal.utilities.AccountId
import org.session.libsignal.utilities.IdPrefix
import org.thoughtcrime.securesms.util.MockLoggingRule

/**
 * Which kicks a member acts on: one for them at a generation they hold or newer, stored on the swarm after
 * they last joined the group, or at a time that cannot be told.
 */
class GroupRevokedMessageHandlerTest {
    @get:Rule
    val loggingRule = MockLoggingRule()

    private val groupId = AccountId(IdPrefix.GROUP, ByteArray(32) { 5 })
    private val us = AccountId(IdPrefix.STANDARD, ByteArray(32) { 6 })
    private val kickData = "kicked".toByteArray()

    private var joinedAtSecs = JOINED_AT_SECS
    private val groupManager = mockk<GroupManagerV2>(relaxed = true)

    private val handler = GroupRevokedMessageHandler(
        configFactoryProtocol = mockk<ConfigFactoryProtocol>().also { factory ->
            // The kick names us, at the generation we hold.
            every { factory.decryptForUser(kickData, any(), groupId) } returns
                    us.pubKeyBytes + GENERATION.toString().toByteArray()
            val configs = mockk<MutableGroupConfigs>()
            every { configs.groupKeys.currentGeneration() } returns GENERATION
            every { factory.dangerouslyAccessGroupConfigs(groupId) } returns (configs to {})
            val userGroups = mockk<ReadableUserGroupsConfig>()
            every { userGroups.getClosedGroup(groupId.hexString) } answers { group() }
            val userConfigs = mockk<UserConfigs>()
            every { userConfigs.userGroups } returns userGroups
            every { factory.dangerouslyAccessUserConfigs() } returns (userConfigs to {})
        },
        storage = mockk<StorageProtocol>().also { every { it.getUserPublicKey() } returns us.hexString },
        groupManagerV2 = { groupManager },
    )

    @Test
    fun `a kick stored before we last joined is ignored even at a generation that would apply it`() = runTest {
        kick(swarmTimestampMs = JOINED_AT_SECS * 1000 - 1)

        coVerify(exactly = 0) { groupManager.handleKicked(any()) }
    }

    @Test
    fun `a kick stored after we joined applies`() = runTest {
        kick(swarmTimestampMs = JOINED_AT_SECS * 1000 + 1)

        coVerify(exactly = 1) { groupManager.handleKicked(groupId) }
    }

    @Test
    fun `a kick whose swarm timestamp is unknown applies`() = runTest {
        kick(swarmTimestampMs = null)

        coVerify(exactly = 1) { groupManager.handleKicked(groupId) }
    }

    @Test
    fun `a kick applies when we have no join time`() = runTest {
        joinedAtSecs = 0L

        kick(swarmTimestampMs = JOINED_AT_SECS * 1000 - 1)

        coVerify(exactly = 1) { groupManager.handleKicked(groupId) }
    }

    private suspend fun kick(swarmTimestampMs: Long?) {
        handler.handleRevokeMessage(groupId, listOf(GroupRevokedMessageHandler.RevokedMessage(kickData, swarmTimestampMs)))
    }

    private fun group() = GroupInfo.ClosedGroupInfo(
        groupAccountId = groupId.hexString,
        adminKey = null,
        authData = Bytes(ByteArray(100) { 4 }),
        priority = 0L,
        invited = false,
        name = "A group",
        kicked = false,
        destroyed = false,
        joinedAtSecs = joinedAtSecs,
    )

    private companion object {
        const val GENERATION = 3
        const val JOINED_AT_SECS = 1_700_000_000L
    }
}
