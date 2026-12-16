package org.thoughtcrime.securesms.groups

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import network.loki.messenger.libsession_util.MutableGroupInfoConfig
import network.loki.messenger.libsession_util.MutableGroupKeysConfig
import network.loki.messenger.libsession_util.MutableGroupMembersConfig
import network.loki.messenger.libsession_util.MutableUserGroupsConfig
import network.loki.messenger.libsession_util.PRIORITY_VISIBLE
import network.loki.messenger.libsession_util.pro.ProConfig
import network.loki.messenger.libsession_util.pro.ProProof
import network.loki.messenger.libsession_util.ReadableUserGroupsConfig
import network.loki.messenger.libsession_util.util.Bytes
import network.loki.messenger.libsession_util.util.GroupInfo
import network.loki.messenger.libsession_util.util.GroupMember
import network.loki.messenger.libsession_util.util.GroupMemberLimit
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import network.loki.messenger.libsession_util.util.KeyPair
import org.session.libsession.database.StorageProtocol
import org.session.libsession.messaging.groups.GroupInviteException
import org.session.libsession.messaging.groups.GroupMemberLimitException
import org.session.libsession.messaging.groups.GroupScope
import org.session.libsession.messaging.jobs.JobQueue
import org.session.libsession.messaging.sending_receiving.MessageSender
import org.session.libsession.messaging.sending_receiving.pollers.BasePoller
import org.thoughtcrime.securesms.api.snode.BatchApi
import org.thoughtcrime.securesms.api.snode.DeleteMessageApi
import org.thoughtcrime.securesms.api.snode.SnodeApi
import org.thoughtcrime.securesms.api.snode.StoreMessageApi
import org.thoughtcrime.securesms.api.swarm.SwarmApiExecutor
import org.session.libsession.utilities.ConfigUpdateNotification
import org.session.libsession.utilities.GroupConfigs
import org.session.libsession.utilities.MutableGroupConfigs
import org.session.libsession.utilities.MutableUserConfigs
import org.session.libsession.utilities.UserConfigs
import org.session.libsession.messaging.messages.Destination
import org.session.libsession.utilities.recipients.Recipient
import org.session.libsignal.utilities.AccountId
import org.thoughtcrime.securesms.database.RecipientRepository
import org.thoughtcrime.securesms.dependencies.ConfigFactory
import org.thoughtcrime.securesms.util.MockLoggingRule
import kotlin.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(minSdk = 36)
class GroupManagerV2ImplTest {

    @get:Rule
    val logRule = MockLoggingRule()

    private val groupId = AccountId("03" + "ab".repeat(32))
    private val inviter = AccountId("05" + "cd".repeat(32))

    private val joinedGroup = GroupInfo.ClosedGroupInfo(
        groupAccountId = groupId.hexString,
        adminKey = null,
        authData = Bytes(ByteArray(100) { 7 }),
        priority = PRIORITY_VISIBLE,
        invited = false,
        name = "Synthetic group",
        destroyed = false,
        joinedAtSecs = 1_700_000_000L,
        kicked = false,
    )

    private val mutableUserGroups: MutableUserGroupsConfig = mock()

    private lateinit var configFactory: ConfigFactory
    private lateinit var messageSender: MessageSender
    private lateinit var swarmApiExecutor: SwarmApiExecutor

    // What an invitation stores, and in what order.
    private val supplementalStore: StoreMessageApi = mock()
    private val storeSnodeMessageApiFactory: StoreMessageApi.Factory = mock {
        on { create(any(), any(), any()) } doReturn supplementalStore
    }
    private val batched = mutableListOf<SnodeApi<*>>()
    private val batchApiFactory: BatchApi.Factory = mock {
        on { createFromApis(any()) } doAnswer {
            batched += it.getArgument<List<SnodeApi<*>>>(0)
            mock<BatchApi>()
        }
    }
    private val jobQueue: JobQueue = mock()
    private var memberLimit = GroupMemberLimit(count = 10, limit = 50, pro = false, proUntil = null)
    private val groupMemberLimits: GroupMemberLimits = mock {
        on { statusOf(any<GroupConfigs>()) } doAnswer { memberLimit }
    }
    private val events = mutableListOf<String>()
    private var membersConfigStored = false

    /**
     * [existingGroup] is what the user's own config already holds for this group, or null when the
     * invitation is genuinely the first one.
     */
    private fun manager(
        scope: CoroutineScope,
        existingGroup: GroupInfo.ClosedGroupInfo?,
        inviterApproved: Boolean = false,
    ): GroupManagerV2Impl {
        val readableUserGroups: ReadableUserGroupsConfig = mock {
            on { getClosedGroup(groupId.hexString) } doReturn existingGroup
        }

        val userConfigs: UserConfigs = mock {
            on { userGroups } doReturn readableUserGroups
            on { contacts } doReturn mock()
        }
        val mutableUserConfigs: MutableUserConfigs = mock { on { userGroups } doReturn mutableUserGroups }

        configFactory = mock {
            on { dangerouslyAccessUserConfigs() } doReturn (userConfigs to {})
            on { dangerouslyAccessMutableUserConfigs() } doReturn (mutableUserConfigs to {})
        }

        val inviterRecipient: Recipient = mock { on { approved } doReturn inviterApproved }
        val recipientRepository: RecipientRepository = mock {
            onBlocking { getRecipient(any()) } doReturn inviterRecipient
        }

        // Accepting an invitation waits for a first successful poll of the group.
        val groupPollerManager: GroupPollerManager = mock {
            on { watchGroupPollingState(groupId) } doReturn flowOf(
                BasePoller.PollState.Polled(Instant.fromEpochMilliseconds(0), Result.success(mock<GroupPoller.GroupPollResult>()))
            )
        }

        messageSender = mock()
        swarmApiExecutor = mock {
            onBlocking { send(any(), any()) } doReturn mock<DeleteMessageApi.SuccessResponse>()
        }

        // userAuth is an extension property, so it is satisfied through what it reads rather than
        // stubbed: without it the invitation acknowledgement cannot delete the invite message.
        val storage: StorageProtocol = mock {
            on { getUserPublicKey() } doReturn "05" + "ef".repeat(32)
            on { getUserED25519KeyPair() } doReturn KeyPair(
                Bytes(ByteArray(32) { 1 }),
                Bytes(ByteArray(64) { 2 }),
            )
        }

        return GroupManagerV2Impl(
            storage = storage,
            configFactory = configFactory,
            mmsSmsDatabase = mock(),
            lokiDatabase = mock(),
            application = mock(),
            clock = mock { on { currentTimeMillis() } doReturn NOW_MS },
            messageDataProvider = mock(),
            lokiAPIDatabase = mock(),
            receivedMessageHashDatabase = mock(),
            configUploader = mock(),
            scope = GroupScope(scope),
            groupPollerManager = groupPollerManager,
            recipientRepository = recipientRepository,
            messageSender = messageSender,
            inviteContactJobFactory = mock(),
            swarmApiExecutor = swarmApiExecutor,
            deleteMessageApiFactory = mock { on { create(any(), any()) } doReturn mock() },
            storeSnodeMessageApiFactory = storeSnodeMessageApiFactory,
            unrevokeSubKeyApiFactory = mock(),
            batchApiFactory = batchApiFactory,
            jobQueue = { jobQueue },
            groupMemberLimits = groupMemberLimits,
        ).also { it.groupKeysNamespace = { GROUP_KEYS_NAMESPACE } }
    }

    private suspend fun GroupManagerV2Impl.deliverInvitation() {
        handleInvitation(
            groupId = groupId,
            groupName = "Synthetic group",
            authData = ByteArray(100) { 9 },
            inviter = inviter,
            inviterName = "Inviter",
            inviteMessageHash = "synthetic-hash",
            inviteMessageTimestamp = INVITE_SENT_MS,
        )
    }

    /**
     * A second invitation for a group we are in changes nothing but the join time, which becomes the time
     * the invitation was signed. A kick the admin stored before re-inviting us can arrive after it, and only
     * that join time lets it be ignored.
     */
    @Test
    fun `a second invitation for a joined group records only its time as the join time`() = runTest {
        val manager = manager(
            scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
            existingGroup = joinedGroup,
        )

        manager.deliverInvitation()

        assertThat(writtenGroups()).containsExactly(joinedGroup.copy(joinedAtSecs = INVITE_SENT_MS / 1000))
        val kickBeforeReinviteMs = INVITE_SENT_MS - 60_000
        check(kickBeforeReinviteMs > joinedGroup.joinedAtSecs * 1000)
        assertThat(kickPredatesJoining(kickBeforeReinviteMs, writtenGroups().single().joinedAtSecs)).isTrue()
        assertThat(kickPredatesJoining(INVITE_SENT_MS + 1_000, writtenGroups().single().joinedAtSecs)).isFalse()
    }

    @Test
    fun `a first invitation is written to the user's groups`() = runTest {
        val manager = manager(
            scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
            existingGroup = null,
        )

        manager.deliverInvitation()

        val written = argumentCaptor<GroupInfo>()
        verify(mutableUserGroups).set(written.capture())
        val group = written.firstValue as GroupInfo.ClosedGroupInfo
        assertThat(group.groupAccountId).isEqualTo(groupId.hexString)
        assertThat(group.invited).isTrue()
    }

    @Test
    fun `a second invitation is still answered, so the admin can stop showing us as invited`() = runTest {
        val manager = manager(
            scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
            existingGroup = joinedGroup,
        )

        manager.deliverInvitation()

        // The invite response goes out: it is sent once on approval with its failure
        // swallowed, so a re-invite is the admin's only way to recover a lost one.
        verify(messageSender).sendNonDurably(any(), any<Destination.ClosedGroup>(), eq(false), eq(false))
        // The invitation is dropped from our swarm, as approving one does.
        verify(swarmApiExecutor).send(any(), any())
    }

    @Test
    fun `an admin member answers a second invitation without sending a response`() = runTest {
        val manager = manager(
            scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
            existingGroup = joinedGroup.copy(adminKey = Bytes(ByteArray(64) { 3 })),
        )

        manager.deliverInvitation()

        // An admin's membership is not established by an invite response - they write it themselves.
        verify(messageSender, never()).sendNonDurably(any(), any<Destination>(), any(), any())
        verify(swarmApiExecutor).send(any(), any())
    }

    /**
     * A member who was kicked is invited again by someone they have approved, so the invitation is accepted
     * at once and the group is polled from its first write. That write and the approval's both carry the
     * time the invite was signed, not the time this device handled it.
     */
    @Test
    fun `a re-invite accepted at once is written with the time the invite was signed`() = runTest {
        val manager = manager(
            scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
            existingGroup = joinedGroup.copy(kicked = true),
            inviterApproved = true,
        )

        // Approval goes on to wait for the first poll, which these mocks do not provide; the group's
        // writes before that are checked.
        runCatching { manager.deliverInvitation() }

        val written = writtenGroups()
        assertThat(written).hasSize(2)
        assertThat(written.map { it.invited }).containsExactly(false, false)
        assertThat(written.map { it.joinedAtSecs }).containsExactly(INVITE_SENT_MS / 1000, INVITE_SENT_MS / 1000)
    }

    /** An invite that waits for the user to approve it is written with the time it was signed too. */
    @Test
    fun `an invite awaiting approval is written with the time it was signed`() = runTest {
        val manager = manager(
            scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
            existingGroup = joinedGroup.copy(kicked = true),
        )

        manager.deliverInvitation()

        val written = writtenGroups().single()
        assertThat(written.invited).isTrue()
        assertThat(written.joinedAtSecs).isEqualTo(INVITE_SENT_MS / 1000)
    }

    /**
     * An admin re-invites a member and then kicks them again before the member's device has handled the
     * invite. That kick was stored after the invite was signed, so it applies once the invite is handled.
     */
    @Test
    fun `a kick stored after the invite was signed but before it was handled applies`() = runTest {
        val manager = manager(
            scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
            existingGroup = joinedGroup.copy(kicked = true),
            inviterApproved = true,
        )
        val kickStoredMs = INVITE_SENT_MS + 60_000
        check(kickStoredMs < NOW_MS)

        runCatching { manager.deliverInvitation() }

        for (group in writtenGroups()) {
            assertThat(kickPredatesJoining(kickStoredMs, group.joinedAtSecs)).isFalse()
        }
    }

    @Test
    fun `an invitation records when it was sent as our join time`() = runTest {
        val manager = manager(
            scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
            existingGroup = null,
        )

        manager.deliverInvitation()

        val written = argumentCaptor<GroupInfo>()
        verify(mutableUserGroups).set(written.capture())
        assertThat((written.firstValue as GroupInfo.ClosedGroupInfo).joinedAtSecs)
            .isEqualTo(INVITE_SENT_MS / 1000)
    }

    @Test
    fun `accepting an invitation keeps its sent time as our join time`() = runTest {
        val manager = manager(
            scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
            existingGroup = joinedGroup.copy(kicked = true),
            inviterApproved = true,
        )

        manager.deliverInvitation()

        val written = argumentCaptor<GroupInfo>()
        verify(mutableUserGroups, times(2)).set(written.capture())
        val accepted = written.lastValue as GroupInfo.ClosedGroupInfo
        assertThat(accepted.invited).isFalse()
        assertThat(accepted.joinedAtSecs).isEqualTo(INVITE_SENT_MS / 1000)
    }

    private fun writtenGroups(): List<GroupInfo.ClosedGroupInfo> {
        val written = argumentCaptor<GroupInfo>()
        verify(mutableUserGroups, atLeastOnce()).set(written.capture())
        return written.allValues.map { it as GroupInfo.ClosedGroupInfo }
    }

    /**
     * An admin invites a member with history. The uploader stores the members config a while after the
     * invite changes it, and the batch carrying the supplemental goes only after that, so another admin
     * device that finds the supplemental finds the member too.
     */
    @Test
    fun `an invite with history stores the members config before the supplemental`() = runTest {
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val manager = manager(scope = scope, existingGroup = administeredGroup)
        givenGroupConfigs(scope, uploaderStoresMembers = true)

        manager.reinviteMembers(groupId, listOf(MemberInvite(newMember, shareHistory = true)))

        assertThat(batched.first()).isSameInstanceAs(supplementalStore)
        assertThat(events).containsExactly(MEMBERS_STORED, BATCH_SENT).inOrder()
    }

    /** If the members config is never stored, the invite fails and the supplemental is not sent. */
    @Test
    fun `an invite with history whose members config is not stored sends no supplemental`() = runTest {
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val manager = manager(scope = scope, existingGroup = administeredGroup)
        givenGroupConfigs(scope, uploaderStoresMembers = false)

        val failure = runCatching {
            manager.reinviteMembers(groupId, listOf(MemberInvite(newMember, shareHistory = true)))
        }.exceptionOrNull()

        assertThat(failure).isInstanceOf(GroupInviteException::class.java)
        assertThat(events).isEmpty()
    }

    /** Inviting someone new to a full group is refused before anything is written or sent. */
    @Test
    fun `an invite past the member limit adds nobody`() = runTest {
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val manager = manager(scope = scope, existingGroup = administeredGroup)
        memberLimit = GroupMemberLimit(count = 50, limit = 50, pro = false, proUntil = null)
        val members: MutableGroupMembersConfig = mock()
        val groupConfigs: MutableGroupConfigs = mock {
            on { groupMembers } doReturn members
            on { groupInfo } doReturn mock()
            on { groupKeys } doReturn mock()
        }
        whenever(configFactory.dangerouslyAccessMutableGroupConfigs(groupId)).thenReturn(groupConfigs to {})

        val failure = runCatching {
            manager.inviteMembers(groupId, listOf(newMember), shareHistory = true, isReinvite = false)
        }.exceptionOrNull()

        assertThat(failure).isInstanceOf(GroupMemberLimitException::class.java)
        assertThat((failure as GroupMemberLimitException).limit).isEqualTo(50)
        verify(members, never()).set(any())
        verify(members, never()).getOrConstruct(any())
        assertThat(batched).isEmpty()
    }

    /** A member already in a full group adds nothing to it, so re-inviting them goes ahead. */
    @Test
    fun `re-inviting a member of a full group is not refused`() = runTest {
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val manager = manager(scope = scope, existingGroup = administeredGroup)
        memberLimit = GroupMemberLimit(count = 50, limit = 50, pro = false, proUntil = null)
        givenGroupConfigs(scope, uploaderStoresMembers = true)

        manager.reinviteMembers(groupId, listOf(MemberInvite(newMember, shareHistory = true)))

        assertThat(batched.first()).isSameInstanceAs(supplementalStore)
    }

    private val ownProConfig = ProConfig(
        proProof = ProProof(
            revocationTag = ByteArray(32) { 1 },
            rotatingPubKey = ByteArray(32) { 2 },
            expirySeconds = 1_800_000_000L,
            signature = ByteArray(64) { 3 },
        ),
        rotatingPrivateKey = Bytes(ByteArray(64) { 4 }),
    )

    private val ourAccountId = "05" + "ef".repeat(32)

    /** A new group's configs, built by a creator whose own proof is [ownProConfig]. */
    private fun givenNewGroup(ownProConfig: ProConfig?): MutableGroupConfigs {
        groupMemberLimits.stub {
            on { proEnabled } doReturn true
            on { standardLimit } doReturn 50
            on { ownProConfigForGroups() } doReturn ownProConfig
        }
        return mock { on { groupInfo } doReturn mock() }
    }

    /** Fifty members and the creator are one more than a group without Pro can have. */
    @Test
    fun `a Pro creator choosing past the standard limit writes their proof into the new group`() = runTest {
        val manager = manager(scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)), existingGroup = null)
        val configs = givenNewGroup(ownProConfig)

        assertThat(manager.writeCreatorProofIfNeeded(configs, ourAccountId, totalMembers = 51)).isTrue()
        verify(configs.groupInfo).setAdminProProof(ourAccountId, ownProConfig.proProof, ownProConfig.rotatingPrivateKey.data)
    }

    @Test
    fun `a creator without a proof creates the group without one`() = runTest {
        val manager = manager(scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)), existingGroup = null)
        val configs = givenNewGroup(ownProConfig = null)

        assertThat(manager.writeCreatorProofIfNeeded(configs, ourAccountId, totalMembers = 51)).isFalse()
        verify(configs.groupInfo, never()).setAdminProProof(any(), any(), any())
    }

    @Test
    fun `a group within the standard limit is created without the creator's proof`() = runTest {
        val manager = manager(scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)), existingGroup = null)
        val configs = givenNewGroup(ownProConfig)

        assertThat(manager.writeCreatorProofIfNeeded(configs, ourAccountId, totalMembers = 50)).isFalse()
        verify(configs.groupInfo, never()).setAdminProProof(any(), any(), any())
    }

    private val administeredGroup get() = joinedGroup.copy(adminKey = Bytes(ByteArray(64) { 3 }))

    private val newMember = AccountId("05" + "12".repeat(32))

    /**
     * The group's configs, and the uploader as the invite sees it: when [uploaderStoresMembers], a second
     * after each change the members config is stored and the change reported.
     */
    private fun givenGroupConfigs(scope: CoroutineScope, uploaderStoresMembers: Boolean) {
        // A member the configs already hold as having accepted, so the invite writes nothing to them through
        // libsession's native member, which a unit test cannot load. A failed invite looks them up again to
        // mark them failed, and finds nothing, for the same reason.
        val member = mock<GroupMember>()
        val members: MutableGroupMembersConfig = mock {
            on { get(newMember.hexString) } doReturnConsecutively listOf(member, null)
            on { status(member) } doReturn GroupMember.Status.INVITE_ACCEPTED
            on { needsPush() } doAnswer { !membersConfigStored }
        }
        val info: MutableGroupInfoConfig = mock { on { needsPush() } doReturn false }
        val keys: MutableGroupKeysConfig = mock {
            on { supplementFor(any()) } doReturn "supplemental".toByteArray()
            on { getSubAccountToken(any(), any(), any()) } doReturn ByteArray(36)
        }
        val groupConfigs: MutableGroupConfigs = mock {
            on { groupMembers } doReturn members
            on { groupInfo } doReturn info
            on { groupKeys } doReturn keys
        }
        val notifications = MutableSharedFlow<ConfigUpdateNotification>(extraBufferCapacity = 16)
        whenever(configFactory.configUpdateNotifications).thenReturn(notifications)
        whenever(configFactory.dangerouslyAccessGroupConfigs(groupId)).thenReturn(groupConfigs to {})
        whenever(configFactory.dangerouslyAccessMutableGroupConfigs(groupId)).thenReturn(groupConfigs to {
            if (uploaderStoresMembers) {
                scope.launch {
                    delay(1_000)
                    membersConfigStored = true
                    events += MEMBERS_STORED
                    notifications.emit(ConfigUpdateNotification.GroupConfigsUpdated(groupId, fromMerge = false))
                }
            }
        })
        swarmApiExecutor.stub {
            onBlocking { send(any(), any()) } doAnswer {
                events += BATCH_SENT
                BatchApi.Response(emptyList())
            }
        }
    }

    private companion object {
        /** Hardcoded rather than read from libsession's native namespace, which unit tests cannot load. */
        const val GROUP_KEYS_NAMESPACE = 12
        const val NOW_MS = 1_700_001_000_000L
        const val INVITE_SENT_MS = 1_700_000_500_000L
        const val MEMBERS_STORED = "members config stored"
        const val BATCH_SENT = "batch with the supplemental sent"
    }
}
