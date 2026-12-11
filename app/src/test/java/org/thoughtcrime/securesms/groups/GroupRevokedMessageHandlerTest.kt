package org.thoughtcrime.securesms.groups

import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import network.loki.messenger.libsession_util.ReadableUserGroupsConfig
import network.loki.messenger.libsession_util.util.Bytes
import network.loki.messenger.libsession_util.util.GroupInfo
import network.loki.messenger.libsession_util.util.MultiEncrypt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.session.libsession.database.StorageProtocol
import org.session.libsession.messaging.groups.GroupManagerV2
import org.session.libsession.network.SnodeClock
import org.session.libsession.network.model.FailureDecision
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.GroupConfigs
import org.session.libsession.utilities.UserConfigs
import org.session.libsignal.utilities.AccountId
import org.session.libsignal.utilities.IdPrefix
import org.thoughtcrime.securesms.api.error.ErrorWithFailureDecision
import org.thoughtcrime.securesms.api.error.UnhandledStatusCodeException
import org.thoughtcrime.securesms.groups.GroupRevokedMessageHandler.GroupAccess
import org.thoughtcrime.securesms.groups.GroupRevokedMessageHandler.RevokedMessage
import org.thoughtcrime.securesms.util.MockLoggingRule

/**
 * A kick stays in the group's swarm for its full TTL, so a member who is removed and then invited back
 * fetches their old kick again after re-joining. Only a kick from the current membership may remove us.
 * With no keys the generation can't tell them apart, so whether the swarm still lets us read the group
 * decides instead. With keys, a kick at our generation or newer still has to have been stored after we last
 * joined.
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
    private val nowMs = afterWeJoinedMs + 3_600_000
    private val momentsAgoMs = nowMs - 30_000

    private val groupConfigs = mockk<GroupConfigs>(relaxed = true)
    private val userGroups = mockk<ReadableUserGroupsConfig>()
    private val configFactory = mockk<ConfigFactoryProtocol>(relaxed = true)
    private val storage = mockk<StorageProtocol>(relaxed = true)
    private val groupManager = mockk<GroupManagerV2>(relaxed = true)
    private val clock = mockk<SnodeClock> { every { currentTimeMillis() } answers { nowMs } }

    private val handler = GroupRevokedMessageHandler(configFactory, storage, { groupManager }, clock)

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

    private fun receive(storedAtMs: Long, access: GroupAccess): Boolean = runBlocking {
        handler.handleRevokeMessage(groupId, listOf(RevokedMessage(rawKick, storedAtMs)), access)
    }

    @Test
    fun `old kick with no keys loaded does not remove us`() {
        kickAtGeneration(3)
        ourKeys(count = 0, currentGeneration = 0)

        val held = receive(storedAtMs = beforeWeJoinedMs, access = GroupAccess.Unknown)

        coVerify(exactly = 0) { groupManager.handleKicked(any()) }
        assertFalse(held)
    }

    @Test
    fun `old kick below our generation does not remove us`() {
        kickAtGeneration(3)
        ourKeys(count = 2, currentGeneration = 4)

        receive(storedAtMs = beforeWeJoinedMs, access = GroupAccess.Unknown)

        coVerify(exactly = 0) { groupManager.handleKicked(any()) }
    }

    @Test
    fun `current kick removes us`() {
        // With keys the generation decides, whatever the config fetch said.
        kickAtGeneration(4)
        ourKeys(count = 2, currentGeneration = 4)

        receive(storedAtMs = afterWeJoinedMs, access = GroupAccess.Granted)

        coVerify(exactly = 1) { groupManager.handleKicked(groupId) }
    }

    /**
     * A member removed and then invited back while the rekey that followed the removal was still pending
     * rejoins with the generation the old kick was stamped with.
     */
    @Test
    fun `kick at our generation stored before we last joined does not remove us, by poll or by push`() {
        kickAtGeneration(4)
        ourKeys(count = 2, currentGeneration = 4)

        receive(storedAtMs = beforeWeJoinedMs, access = GroupAccess.Granted)
        receive(storedAtMs = beforeWeJoinedMs, access = GroupAccess.Unknown)

        coVerify(exactly = 0) { groupManager.handleKicked(any()) }
    }

    @Test
    fun `kick at our generation removes us when we have no join time`() {
        kickAtGeneration(4)
        ourKeys(count = 2, currentGeneration = 4)
        weJoinedAt(0L)

        receive(storedAtMs = beforeWeJoinedMs, access = GroupAccess.Granted)

        coVerify(exactly = 1) { groupManager.handleKicked(groupId) }
    }

    @Test
    fun `kick at our generation stored after a re-invite removes us, and one from before it does not`() {
        kickAtGeneration(4)
        ourKeys(count = 2, currentGeneration = 4)
        val reinvitedAtSecs = joinedAtSecs + 86_400
        weJoinedAt(reinvitedAtSecs)

        receive(storedAtMs = (reinvitedAtSecs - 60) * 1000, access = GroupAccess.Unknown)
        coVerify(exactly = 0) { groupManager.handleKicked(any()) }

        receive(storedAtMs = (reinvitedAtSecs + 1) * 1000, access = GroupAccess.Unknown)
        coVerify(exactly = 1) { groupManager.handleKicked(groupId) }
    }

    @Test
    fun `kick removes us when we hold no keys and our access is revoked, however old it is`() {
        kickAtGeneration(3)
        ourKeys(count = 0, currentGeneration = 0)

        receive(storedAtMs = beforeWeJoinedMs, access = GroupAccess.Revoked)

        coVerify(exactly = 1) { groupManager.handleKicked(groupId) }
    }

    @Test
    fun `kick does not remove us when we hold no keys but can still read the group`() {
        kickAtGeneration(4)
        ourKeys(count = 0, currentGeneration = 0)

        val held = receive(storedAtMs = afterWeJoinedMs, access = GroupAccess.Granted)

        coVerify(exactly = 0) { groupManager.handleKicked(any()) }
        assertFalse(held)
    }

    @Test
    fun `recent kick is held when we hold no keys but can still read the group`() {
        // The node we polled may not have the revocation that came with the kick yet.
        kickAtGeneration(4)
        ourKeys(count = 0, currentGeneration = 0)

        val held = receive(storedAtMs = momentsAgoMs, access = GroupAccess.Granted)

        coVerify(exactly = 0) { groupManager.handleKicked(any()) }
        assertTrue(held)
    }

    @Test
    fun `recent kick stored before we joined is not held when we can still read the group`() {
        kickAtGeneration(3)
        ourKeys(count = 0, currentGeneration = 0)
        weJoinedAt((nowMs - 10_000) / 1000)

        val held = receive(storedAtMs = momentsAgoMs, access = GroupAccess.Granted)

        coVerify(exactly = 0) { groupManager.handleKicked(any()) }
        assertFalse(held)
    }

    @Test
    fun `kick is held when we hold no keys and can't tell whether we have access`() {
        kickAtGeneration(4)
        ourKeys(count = 0, currentGeneration = 0)

        val held = receive(storedAtMs = afterWeJoinedMs, access = GroupAccess.Unknown)

        coVerify(exactly = 0) { groupManager.handleKicked(any()) }
        assertTrue(held)
    }

    @Test
    fun `kick is held when we hold no keys, can't tell about access and have no join time`() {
        kickAtGeneration(3)
        ourKeys(count = 0, currentGeneration = 0)
        weJoinedAt(0L)

        val held = receive(storedAtMs = beforeWeJoinedMs, access = GroupAccess.Unknown)

        coVerify(exactly = 0) { groupManager.handleKicked(any()) }
        assertTrue(held)
    }

    @Test
    fun `a refused config fetch means our access is revoked, even when wrapped`() {
        val refused = ErrorWithFailureDecision(
            cause = UnhandledStatusCodeException(401, "Snode", "retrieve signature verification failed"),
            failureDecision = FailureDecision.Fail,
        )

        assertEquals(GroupAccess.Revoked, GroupAccess.fromConfigFetchErrors(listOf(refused, RuntimeException("timeout"), null)))
    }

    @Test
    fun `config fetches that all succeed mean we still have access`() {
        assertEquals(GroupAccess.Granted, GroupAccess.fromConfigFetchErrors(listOf(null, null, null)))
    }

    @Test
    fun `a config fetch that failed for another reason tells us nothing about access`() {
        assertEquals(
            GroupAccess.Unknown,
            GroupAccess.fromConfigFetchErrors(listOf(null, UnhandledStatusCodeException(500, "Snode"), null)),
        )
    }
}
