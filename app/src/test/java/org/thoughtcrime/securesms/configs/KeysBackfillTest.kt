package org.thoughtcrime.securesms.configs

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import java.time.Instant
import network.loki.messenger.libsession_util.ReadableGroupKeysConfig
import network.loki.messenger.libsession_util.ReadableUserGroupsConfig
import network.loki.messenger.libsession_util.util.Bytes
import network.loki.messenger.libsession_util.util.GroupInfo
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.session.libsession.network.SnodeClock
import org.session.libsession.network.snode.SwarmDirectory
import org.session.libsession.snode.model.RetrieveMessageResponse
import org.session.libsession.snode.SwarmAuth
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.ConfigMessage
import org.session.libsession.utilities.GroupConfigs
import org.session.libsession.utilities.KeysMessageRejectedException
import org.session.libsession.utilities.UserConfigs
import org.session.libsignal.utilities.AccountId
import org.session.libsignal.utilities.IdPrefix
import org.session.libsignal.utilities.Snode
import org.thoughtcrime.securesms.api.snode.ConfigExpiryReport
import org.thoughtcrime.securesms.api.snode.RetrieveMessageApi
import org.thoughtcrime.securesms.api.snode.StoreMessageApi
import org.thoughtcrime.securesms.api.swarm.SwarmApiExecutor
import org.thoughtcrime.securesms.api.swarm.SwarmApiRequest
import org.thoughtcrime.securesms.util.AppVisibilityManager
import org.thoughtcrime.securesms.util.InMemoryPreferenceStorage
import org.thoughtcrime.securesms.util.MockLoggingRule
import java.net.SocketTimeoutException
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Re-loading a group's keys messages so libsession captures their bytes.
 *
 * The trigger under test is bytes-absent, not keys-related — a distinction the bytes-already-held test
 * exists to pin, because a fixture that fires the backfill unconditionally still passes the re-poll test.
 *
 * The empty-ask guard cannot decide anything here. It governs the *expiry detection* request, and this
 * path never builds one — the backfill is a namespace re-poll driven by what we hold, not by what a swarm
 * reported. These exercise the component directly.
 */
class KeysBackfillTest {
    @get:Rule
    val loggingRule = MockLoggingRule()

    private val groupId = AccountId(IdPrefix.GROUP, ByteArray(32) { 2 })
    /** The poll's own node, which the backfill asks first, and the rest of the swarm. */
    private val snode = Snode("https://a", 443, Snode.KeySet("ed-a", "x-a"))
    private val otherNode = Snode("https://b", 443, Snode.KeySet("ed-b", "x-b"))

    /** What every node holds for the keys namespace. */
    private var swarmHolds: List<RetrieveMessageResponse.Message> = emptyList()

    private var activeHashes = listOf<String>()
    private val held = mutableMapOf<String, ByteArray>()
    /** These are the active hashes whose bytes libsession's retention rules drop, so loading them keeps nothing. */
    private var unretained = setOf<String>()
    /**
     * This maps a keys message to the unretained hashes that loading it takes off the list. libsession lists
     * a hash whose generation is above the newest key this device holds, and stops listing it once a message
     * carrying a key for that generation loads.
     */
    private val releases = mutableMapOf<String, Set<String>>()
    /** These are the keys messages libsession rejects when they are loaded. */
    private val rejected = mutableSetOf<String>()

    private lateinit var configFactory: ConfigFactoryProtocol
    private lateinit var swarmApiExecutor: SwarmApiExecutor
    private lateinit var retrieveFactory: RetrieveMessageApi.Factory
    private lateinit var backfill: ExpiredConfigRecovery
    private var now = 1_000_000L
    private val foreground = MutableStateFlow(true)

    /** A member unless a test says otherwise. */
    private var admin = false
    /** A node of the swarm that does not answer, if any. */
    private var downNode: Snode? = null
    /** Groups other than [groupId] in the user's groups config; absent means left or removed. */
    private val otherGroups = mutableMapOf<String, GroupInfo.ClosedGroupInfo>()
    /** Survives [restart], as the stored record does. */
    private val prefs = InMemoryPreferenceStorage()
    private lateinit var clock: SnodeClock
    private lateinit var swarmDirectory: SwarmDirectory

    private companion object {
        const val GROUP_KEYS_NAMESPACE = 12
        val BAR_MS = RESTORED_HASH_BAR_MS
    }

    @Before
    fun setUp() {
        configFactory = mockk(relaxed = true)
        swarmApiExecutor = mockk()
        retrieveFactory = mockk(relaxed = true)

        clock = mockk<SnodeClock>()
        every { clock.currentTimeMillis() } answers { now }

        swarmHolds = listOf(message("keys-1"))
        coEvery { swarmApiExecutor.send(any(), any()) } answers {
            if (secondArg<SwarmApiRequest<*>>().swarmNodeOverride == downNode) throw SocketTimeoutException("timeout")
            RetrieveMessageResponse(messages = swarmHolds)
        }

        // A merge retains the bytes of every keys message it loads, which is what libsession's retention
        // does. Without that, no fetch would ever be seen to capture anything. Like the real merge, it loads
        // in order and stops at the first message libsession rejects.
        every { configFactory.mergeGroupConfigMessages(groupId, any(), any(), any()) } answers {
            val keys = secondArg<List<ConfigMessage>>()
            for (message in keys) {
                if (message.hash in rejected) {
                    throw KeysMessageRejectedException(message.hash, RuntimeException("libsession: rejected"))
                }
                unretained = unretained - releases[message.hash].orEmpty()
                if (message.hash !in unretained) held[message.hash] = message.data
            }
            keys.size
        }
        val keys = mockk<ReadableGroupKeysConfig>(relaxed = true)
        every { keys.activeHashes() } answers { activeHashes }
        every { keys.activeKeyMessages() } answers { held.toMap() }
        every { keys.unretainedHashes() } answers { unretained.toList() }
        val configs = mockk<GroupConfigs>(relaxed = true)
        every { configs.groupKeys } returns keys
        every { configFactory.dangerouslyAccessGroupConfigs(groupId) } returns (configs to {})

        val userGroups = mockk<ReadableUserGroupsConfig>()
        every { userGroups.getClosedGroup(any()) } answers {
            val id = firstArg<String>()
            if (id == groupId.hexString) closedGroup(id, admin = admin) else otherGroups[id]
        }
        val userConfigs = mockk<UserConfigs>()
        every { userConfigs.userGroups } returns userGroups
        every { configFactory.dangerouslyAccessUserConfigs() } returns (userConfigs to {})

        swarmDirectory = mockk<SwarmDirectory>()
        coEvery { swarmDirectory.fetchSwarmCounted(groupId.hexString) } returns
                SwarmDirectory.FetchedSwarm(listOf(snode, otherNode), unreadable = 0)

        restart()
    }

    /** A new process: nothing in memory carries over, and the stored record does. */
    private fun restart() {
        backfill = ExpiredConfigRecovery(
            restoreSource = mockk(relaxed = true),
            clock = clock,
            appVisibilityManager = mockk<AppVisibilityManager>().also { every { it.isAppVisible } returns foreground },
            swarmApiExecutor = swarmApiExecutor,
            storeMessageApiFactory = mockk(relaxed = true),
            deleteMessageApiFactory = mockk(relaxed = true),
            retrieveMessageFactory = retrieveFactory,
            configFactory = configFactory,
            swarmDirectory = swarmDirectory,
            keysBackfillGiveUp = KeysBackfillGiveUp(prefs),
            pendingConfigRefetchStore = PendingConfigRefetchStore(prefs),
        ).also {
            // Hardcoded rather than read from libsession's native Namespace, which unit tests cannot load.
            it.keysNamespace = { GROUP_KEYS_NAMESPACE }
        }
    }

    /** A hash we hold with no bytes behind it triggers a re-poll, and the result is merged. */
    @Test
    fun `an active keys hash with no bytes triggers a re-poll`() = runTest {
        givenKeys(activeHashes = listOf("keys-1"), heldBytes = emptyMap())

        assertEquals(KeysBackfill.Captured, backfill.backfillIfNeeded(groupId, auth(), snode))

        // The poll's own node had it, so nobody else is asked.
        coVerify(exactly = 1) { swarmApiExecutor.send(any(), any()) }
        assertTrue("keys-1" in held)
        // Merged through the ordinary path — that merge is a no-op for key state and is precisely what
        // records the bytes.
        coVerify(exactly = 1) {
            configFactory.mergeGroupConfigMessages(groupId, any(), emptyList(), emptyList())
        }
    }

    /**
     * Bytes already held means no fetch is issued at all.
     *
     * The one most easily built vacuously: a fixture that fires the backfill regardless still satisfies the re-poll test,
     * so this asserts the *absence* of the request rather than the presence of a result. The reachability
     * control below is what stops "no fetch" being produced equally by the component never running.
     */
    @Test
    fun `bytes already held issues no fetch at all`() = runTest {
        givenKeys(activeHashes = listOf("keys-1"), heldBytes = mapOf("keys-1" to bytes()))

        assertEquals(KeysBackfill.NotAttempted, backfill.backfillIfNeeded(groupId, auth(), snode))

        coVerify(exactly = 0) { swarmApiExecutor.send(any(), any()) }

        // Reachability control: the same instance, through the same fixture, must still fetch when a hash
        // genuinely lacks bytes — otherwise "no fetch" proves nothing about the trigger.
        givenKeys(activeHashes = listOf("keys-1", "keys-2"), heldBytes = mapOf("keys-1" to bytes()))
        swarmHolds = listOf(message("keys-2"))
        assertEquals(KeysBackfill.Captured, backfill.backfillIfNeeded(groupId, auth(), snode))
        coVerify(exactly = 1) { swarmApiExecutor.send(any(), any()) }
    }

    /**
     * In the background the backfill asks nothing, and leaves the attempt for the foreground: the next
     * foreground call is not barred.
     */
    @Test
    fun `no backfill in the background, and the attempt is left for the foreground`() = runTest {
        givenKeys(activeHashes = listOf("keys-1"), heldBytes = emptyMap())
        swarmHolds = emptyList()
        foreground.value = false

        assertEquals(KeysBackfill.NotAttempted, backfill.backfillIfNeeded(groupId, auth(), snode))
        coVerify(exactly = 0) { swarmApiExecutor.send(any(), any()) }

        foreground.value = true
        assertEquals(KeysBackfill.Failed, backfill.backfillIfNeeded(groupId, auth(), snode))
        coVerify(exactly = 2) { swarmApiExecutor.send(any(), any()) }
    }

    /**
     * No node of the swarm holds the message and every node answered: the attempt fails, and it is
     * recorded, so the next attempt waits out the bar. Giving up altogether is pinned below.
     */
    @Test
    fun `a recorded attempt stops a second re-poll within the bar`() = runTest {
        givenKeys(activeHashes = listOf("keys-1"), heldBytes = emptyMap())
        // The swarm no longer holds it, so the condition cannot self-clear.
        swarmHolds = emptyList()

        assertEquals(KeysBackfill.Failed, backfill.backfillIfNeeded(groupId, auth(), snode))
        assertEquals(KeysBackfill.NotAttempted, backfill.backfillIfNeeded(groupId, auth(), snode))
        assertEquals(KeysBackfill.NotAttempted, backfill.backfillIfNeeded(groupId, auth(), snode))

        // One request per node of the swarm, once.
        coVerify(exactly = 2) { swarmApiExecutor.send(any(), any()) }

        // ...and the bar is a bar, not a permanent block: past it, one more attempt is allowed.
        now += 61 * 60 * 1000L
        assertEquals(KeysBackfill.Failed, backfill.backfillIfNeeded(groupId, auth(), snode))
        coVerify(exactly = 4) { swarmApiExecutor.send(any(), any()) }
    }

    // --- Giving up ---

    /**
     * Two failed backfills a bar apart give the hash up: no later backfill asks for it, in this process or
     * after a restart. A hash that newly lacks bytes is still asked for.
     */
    @Test
    fun `a hash two failed backfills a bar apart is given up, across a restart`() = runTest {
        givenKeys(activeHashes = listOf("keys-1"), heldBytes = emptyMap())
        swarmHolds = emptyList()

        assertEquals(KeysBackfill.Failed, attempt())
        now += BAR_MS
        assertEquals(KeysBackfill.Failed, attempt())
        coVerify(exactly = 4) { swarmApiExecutor.send(any(), any()) }

        now += BAR_MS
        assertEquals(KeysBackfill.NotAttempted, attempt())
        restart()
        assertEquals(KeysBackfill.NotAttempted, attempt())
        coVerify(exactly = 4) { swarmApiExecutor.send(any(), any()) }

        // Reachability control: a second hash without bytes is asked for, and only that one is wanted.
        givenKeys(activeHashes = listOf("keys-1", "keys-2"), heldBytes = emptyMap())
        swarmHolds = listOf(message("keys-2"))
        assertEquals(KeysBackfill.Captured, attempt())
        coVerify(exactly = 5) { swarmApiExecutor.send(any(), any()) }
    }

    /**
     * Two failures inside one bar count once, as when a restart lets the second attempt in early. The hash
     * is given up only after a failure a bar on from the first.
     */
    @Test
    fun `two failures inside one bar count once`() = runTest {
        givenKeys(activeHashes = listOf("keys-1"), heldBytes = emptyMap())
        swarmHolds = emptyList()

        assertEquals(KeysBackfill.Failed, attempt())
        now += 5 * 60 * 1000L
        restart()
        assertEquals(KeysBackfill.Failed, attempt())

        now += BAR_MS
        assertEquals(KeysBackfill.Failed, attempt(), "not given up after two failures five minutes apart")
        now += BAR_MS
        assertEquals(KeysBackfill.NotAttempted, attempt())
    }

    /** An inconclusive attempt doesn't count towards giving up. */
    @Test
    fun `an inconclusive backfill does not count towards giving up`() = runTest {
        givenKeys(activeHashes = listOf("keys-1"), heldBytes = emptyMap())
        swarmHolds = emptyList()

        assertEquals(KeysBackfill.Failed, attempt())
        now += BAR_MS
        downNode = otherNode
        assertEquals(KeysBackfill.Inconclusive, attempt())

        now += BAR_MS
        downNode = null
        assertEquals(KeysBackfill.Failed, attempt(), "not given up after one failure and one inconclusive")
        now += BAR_MS
        assertEquals(KeysBackfill.NotAttempted, attempt())
    }

    /**
     * An admin holding no keys bytes at all keeps backfilling after two failures, on the ordinary bar, since
     * the force rekey needs this poll's failure. Once it holds bytes for a newer generation, the old hash's
     * failures give it up.
     */
    @Test
    fun `an admin holding no keys bytes keeps backfilling until it holds some`() = runTest {
        admin = true
        givenKeys(activeHashes = listOf("keys-1"), heldBytes = emptyMap())
        swarmHolds = emptyList()

        repeat(3) {
            assertEquals(KeysBackfill.Failed, attempt())
            assertEquals(KeysBackfill.NotAttempted, attempt(), "the bar still holds")
            now += BAR_MS
        }

        givenKeys(activeHashes = listOf("keys-1", "keys-2"), heldBytes = mapOf("keys-2" to bytes()))
        assertEquals(KeysBackfill.NotAttempted, attempt())
        coVerify(exactly = 6) { swarmApiExecutor.send(any(), any()) }
    }

    /**
     * A hash whose bytes libsession dropped under its retention rules is not fetched, since loading it drops
     * the bytes again, and is never recorded as a failure. The swarm holds it, so with a fetch every attempt
     * would be another wasted read.
     */
    @Test
    fun `a hash whose bytes libsession dropped is neither fetched nor recorded`() = runTest {
        givenKeys(activeHashes = listOf("keys-old", "keys-1"), heldBytes = mapOf("keys-1" to bytes()))
        unretained = setOf("keys-old")
        swarmHolds = listOf(message("keys-old"), message("keys-1"))

        repeat(3) {
            assertEquals(KeysBackfill.NotAttempted, attempt())
            now += BAR_MS
        }

        coVerify(exactly = 0) { swarmApiExecutor.send(any(), any()) }
        assertEquals(emptySet(), KeysBackfillGiveUp(prefs).givenUp(groupId.hexString))
    }

    /**
     * A hash libsession lists because its generation is above the newest key this device holds leaves the
     * list once an ordinary poll loads that key. The poll's cursor is past the message by then, so the
     * backfill is the only way its bytes come back, and it only asks for them if each attempt reads the list
     * again.
     */
    @Test
    fun `a hash that leaves the unretained list once its key loads is fetched by the next backfill`() = runTest {
        givenKeys(activeHashes = listOf("keys-1", "supplemental-2"), heldBytes = mapOf("keys-1" to bytes()))
        unretained = setOf("supplemental-2")
        releases["keys-2"] = setOf("supplemental-2")
        swarmHolds = listOf(message("keys-1"), message("supplemental-2"), message("keys-2"))

        repeat(2) {
            assertEquals(KeysBackfill.NotAttempted, attempt())
            now += BAR_MS
        }
        coVerify(exactly = 0) { swarmApiExecutor.send(any(), any()) }
        assertEquals(emptySet(), KeysBackfillGiveUp(prefs).givenUp(groupId.hexString))

        // An ordinary poll loads the rekey that gives this device the supplemental's generation.
        activeHashes = activeHashes + "keys-2"
        configFactory.mergeGroupConfigMessages(
            groupId,
            listOf(ConfigMessage("keys-2", bytes(), now)),
            emptyList(),
            emptyList(),
        )

        assertEquals(KeysBackfill.Captured, attempt())
        assertTrue("supplemental-2" in held)
        verify(exactly = 1) { retrieveFactory.create(GROUP_KEYS_NAMESPACE, any(), "", null) }
        // The bytes are taken in through the factory's merge, which saves the group's dump when they change it.
        verify {
            configFactory.mergeGroupConfigMessages(
                groupId,
                match { keys -> keys.map { it.hash } == listOf("supplemental-2") },
                emptyList(),
                emptyList(),
            )
        }
    }

    /**
     * An admin holding no keys bytes keeps backfilling when an older generation's bytes were dropped under
     * retention. It still holds none, so the force rekey still needs this poll's failure.
     */
    @Test
    fun `an admin holding no keys bytes keeps backfilling though an older generation's bytes were dropped`() =
        runTest {
            admin = true
            givenKeys(activeHashes = listOf("keys-old", "keys-1"), heldBytes = emptyMap())
            unretained = setOf("keys-old")
            swarmHolds = emptyList()

            repeat(3) {
                assertEquals(KeysBackfill.Failed, attempt())
                now += BAR_MS
            }
        }

    /**
     * A keys message libsession rejects is skipped, and the messages after it in the same answer still load.
     * Any member can store such a message, so it must not hide the real ones.
     */
    @Test
    fun `a rejected keys message does not stop the rest of the answer loading`() = runTest {
        givenKeys(activeHashes = listOf("keys-1"), heldBytes = emptyMap())
        rejected += "junk"
        swarmHolds = listOf(message("junk"), message("keys-1"))

        assertEquals(KeysBackfill.Captured, attempt())
        assertTrue("keys-1" in held)
    }

    /**
     * A node whose answer holds only a rejected message did answer, so a swarm with nothing else is a failed
     * backfill rather than an inconclusive one, and the force rekey can act on it.
     */
    @Test
    fun `a node answering with only a rejected keys message counts as answered`() = runTest {
        admin = true
        givenKeys(activeHashes = listOf("keys-1"), heldBytes = emptyMap())
        rejected += "junk"
        swarmHolds = listOf(message("junk"))

        assertEquals(KeysBackfill.Failed, attempt())
        coVerify(exactly = 2) { swarmApiExecutor.send(any(), any()) }
    }

    /** A given-up hash that leaves libsession's active set is forgotten, so it would be asked for again. */
    @Test
    fun `a given-up hash that leaves the active set is forgotten`() = runTest {
        val giveUp = givenUpOnKeysOne()

        givenKeys(activeHashes = listOf("keys-2"), heldBytes = mapOf("keys-2" to bytes()))
        assertEquals(KeysBackfill.NotAttempted, attempt())
        assertEquals(emptySet(), giveUp.givenUp(groupId.hexString))

        givenKeys(activeHashes = listOf("keys-1"), heldBytes = emptyMap())
        now += BAR_MS
        assertEquals(KeysBackfill.Failed, attempt())
    }

    /** A given-up hash the expiry check saw on the swarm is forgotten, so the next backfill asks for it. */
    @Test
    fun `a given-up hash seen on the swarm is forgotten`() = runTest {
        val giveUp = givenUpOnKeysOne()

        // Seen on the swarm, though another keys hash is missing and an inconclusive check says nothing.
        backfill.onKeysHashesChecked(groupId, ConfigExpiryReport.Inconclusive.NoUsableSubResponse, setOf("keys-1"))
        assertEquals(setOf("keys-1"), giveUp.givenUp(groupId.hexString))
        backfill.onKeysHashesChecked(groupId, ConfigExpiryReport.Checked(setOf("keys-0")), setOf("keys-0", "keys-1"))
        assertEquals(emptySet(), giveUp.givenUp(groupId.hexString))

        now += BAR_MS
        swarmHolds = listOf(message("keys-1"))
        assertEquals(KeysBackfill.Captured, attempt())
    }

    /** A record for a group that was left, kicked or destroyed is dropped; one for a polled group stays. */
    @Test
    fun `records for groups no longer polled are dropped`() = runTest {
        val store = KeysBackfillGiveUp(prefs)
        val (left, kicked, destroyed, polled) = (3..6).map { AccountId(IdPrefix.GROUP, ByteArray(32) { _ -> it.toByte() }) }
        otherGroups[kicked.hexString] = closedGroup(kicked.hexString, kicked = true)
        otherGroups[destroyed.hexString] = closedGroup(destroyed.hexString, destroyed = true)
        otherGroups[polled.hexString] = closedGroup(polled.hexString)
        for (group in listOf(left, kicked, destroyed, polled)) {
            store.recordFailed(group.hexString, setOf("h"), now, BAR_MS)
            store.recordFailed(group.hexString, setOf("h"), now + BAR_MS, BAR_MS)
        }

        givenKeys(activeHashes = listOf("keys-1"), heldBytes = mapOf("keys-1" to bytes()))
        assertEquals(KeysBackfill.NotAttempted, attempt())

        for (group in listOf(left, kicked, destroyed)) assertEquals(emptySet(), store.givenUp(group.hexString))
        assertEquals(setOf("h"), store.givenUp(polled.hexString))
    }

    private fun closedGroup(id: String, admin: Boolean = false, kicked: Boolean = false, destroyed: Boolean = false) =
        GroupInfo.ClosedGroupInfo(
            groupAccountId = id,
            adminKey = if (admin) Bytes(ByteArray(64) { 7 }) else null,
            authData = if (admin) null else Bytes(ByteArray(100) { 4 }),
            priority = 0L,
            invited = false,
            name = "A group",
            kicked = kicked,
            destroyed = destroyed,
            joinedAtSecs = 0L,
        )

    /** A member's two failures on keys-1, a bar apart, and the bar past again. */
    private suspend fun givenUpOnKeysOne(): KeysBackfillGiveUp {
        givenKeys(activeHashes = listOf("keys-1"), heldBytes = emptyMap())
        swarmHolds = emptyList()
        assertEquals(KeysBackfill.Failed, attempt())
        now += BAR_MS
        assertEquals(KeysBackfill.Failed, attempt())
        now += BAR_MS
        assertEquals(KeysBackfill.NotAttempted, attempt())
        return KeysBackfillGiveUp(prefs).also { assertEquals(setOf("keys-1"), it.givenUp(groupId.hexString)) }
    }

    private suspend fun attempt() = backfill.backfillIfNeeded(groupId, auth(), snode)

    /**
     * The backfill FEEDS recovery, it does not duplicate it.
     *
     * It restores the input a re-store needs and stores nothing itself. A backfill that also re-stored would
     * be the keys re-store built a second time, with two implementations of one rule to keep in step.
     */
    @Test
    fun `the backfill stores nothing of its own`() = runTest {
        givenKeys(activeHashes = listOf("keys-1"), heldBytes = emptyMap())

        backfill.backfillIfNeeded(groupId, auth(), snode)

        // Asserted on the API TYPE, not on a count: the backfill issues exactly one request and it is a
        // retrieve. A count alone would pass for an implementation that stored instead of fetching.
        coVerify(exactly = 0) { swarmApiExecutor.send(any(), match { it.api is StoreMessageApi }) }
        coVerify(exactly = 1) { swarmApiExecutor.send(any(), match { it.api is RetrieveMessageApi }) }
    }

    private fun givenKeys(activeHashes: List<String>, heldBytes: Map<String, ByteArray>) {
        this.activeHashes = activeHashes
        unretained = emptySet()
        held.clear()
        held.putAll(heldBytes)
    }

    /**
     * Mocked rather than constructed: `Message.data` lazily decodes `dataB64` through
     * `android.util.Base64`, which is not available to a JVM unit test — a real instance fails on access
     * with "Method decode not mocked", nowhere near the assertion.
     */
    private fun message(hash: String) = mockk<RetrieveMessageResponse.Message>().also {
        every { it.hash } returns hash
        every { it.data } returns "keys-message-bytes".toByteArray()
        every { it.timestamp } returns Instant.EPOCH
    }

    private fun bytes() = "keys-bytes".toByteArray()

    private fun auth(): SwarmAuth = mockk<SwarmAuth>(relaxed = true).also {
        every { it.accountId } returns groupId
    }
}
