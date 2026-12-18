package org.thoughtcrime.securesms.groups

import org.thoughtcrime.securesms.configs.KeysBackfillGiveUp
import org.thoughtcrime.securesms.configs.PendingConfigRefetchStore
import org.thoughtcrime.securesms.util.InMemoryPreferenceStorage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import network.loki.messenger.libsession_util.MutableGroupInfoConfig
import network.loki.messenger.libsession_util.MutableGroupKeysConfig
import network.loki.messenger.libsession_util.MutableGroupMembersConfig
import network.loki.messenger.libsession_util.ReadableUserGroupsConfig
import network.loki.messenger.libsession_util.util.Bytes
import network.loki.messenger.libsession_util.util.ConfigPush
import network.loki.messenger.libsession_util.util.GroupInfo
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.session.libsession.messaging.sending_receiving.ReceivedMessageProcessor
import org.session.libsession.messaging.sending_receiving.pollers.ConfigTtlExtensionThrottle
import org.session.libsession.network.SnodeClock
import org.session.libsession.network.snode.SwarmDirectory
import org.session.libsession.snode.SnodeMessage
import org.session.libsession.snode.SwarmAuth
import org.session.libsession.snode.model.RetrieveMessageResponse
import org.session.libsession.snode.model.StoreMessageResponse
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.ConfigMessage
import org.session.libsession.utilities.KeysMessageRejectedException
import org.session.libsession.utilities.MutableGroupConfigs
import org.session.libsession.utilities.UserConfigs
import org.session.libsignal.database.LastMessageHashEpoch
import org.session.libsignal.database.LastMessageHashResets
import org.session.libsignal.database.LokiAPIDatabaseProtocol
import org.session.libsignal.exceptions.NonRetryableException
import org.session.libsignal.utilities.AccountId
import org.session.libsignal.utilities.Base64
import org.session.libsignal.utilities.IdPrefix
import org.session.libsignal.utilities.Snode
import org.thoughtcrime.securesms.api.snode.AlterTtlApi
import org.thoughtcrime.securesms.api.snode.ConfigExpiryReport
import org.thoughtcrime.securesms.api.snode.DeleteMessageApi
import org.thoughtcrime.securesms.api.snode.RetrieveMessageApi
import org.thoughtcrime.securesms.api.snode.StoreMessageApi
import org.thoughtcrime.securesms.api.swarm.SwarmApiExecutor
import org.thoughtcrime.securesms.api.swarm.SwarmApiRequest
import org.thoughtcrime.securesms.api.swarm.SwarmSnodeSelector
import org.thoughtcrime.securesms.configs.ConfigRestoreSource
import org.thoughtcrime.securesms.configs.ExpiredConfigRecovery
import org.thoughtcrime.securesms.configs.RESTORED_HASH_BAR_MS
import org.thoughtcrime.securesms.util.AppVisibilityManager
import org.thoughtcrime.securesms.util.MockLoggingRule
import org.thoughtcrime.securesms.util.NetworkConnectivity
import java.net.SocketTimeoutException
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource

/**
 * Config recovery driven through a real group poll: [GroupPoller.manualPollOnce], with the production
 * [ExpiredConfigRecovery] and [ConfigRestoreSource] behind it.
 *
 * What is faked, and the shape it takes:
 * - The swarm. Each retrieve is answered per node and per namespace, and the `expire` request's result is
 *   the [ConfigExpiryReport] the response parse would produce.
 * - The group's configs, through [ConfigFactoryProtocol]. A keys merge retains the bytes of every message
 *   it loads, which is what libsession's retention does; an info merge makes the newest message's hash the
 *   active one; info and members report every message merged unless a test says otherwise.
 * - The cursor store, which records every write.
 */
class GroupPollerRecoveryTest {
    @get:Rule
    val loggingRule = MockLoggingRule()

    private val groupId = AccountId(IdPrefix.GROUP, ByteArray(32) { 9 })
    private val nodeA = node("a")
    private val nodeB = node("b")
    private val nodeC = node("c")

    // The group's config state.
    private var keysHashes = listOf("keys-1")
    private val retained = mutableMapOf("keys-1" to "keys-one".toByteArray())
    /** These are the active keys hashes whose bytes libsession's retention rules drop, so loading keeps nothing. */
    private var unretained = setOf<String>()
    /** These are the keys messages libsession rejects when they are loaded. */
    private val rejectedKeys = mutableSetOf<String>()
    /** This maps a keys message's earlier hash to the hash a node returns when the message is re-stored. */
    private val storedAs = mutableMapOf<String, String>()
    /** This records each (stored, returned) pair libsession was given for a re-stored keys message. */
    private val replacements = mutableListOf<Pair<String, String>>()
    private var keysCount = 1
    private var infoHashes = listOf("info-1")
    private var membersHashes = listOf("members-1")
    private var infoPushThrows = false
    private var mergeDropsOne = false
    /** Thrown by the merge after the keys are loaded, as a failure to merge the info messages would be. */
    private var mergeFailure: Exception? = null
    private val membersMerged = mutableListOf<String>()
    /** This is whether libsession asks for a rekey, read each time it is asked. */
    private var needsRekey: () -> Boolean = { false }
    /** This is the keys message of a rekey this device made that has not come back yet. */
    private var pendingKeys: ByteArray? = null
    private var admin = true
    private var destroyed = false
    /** Kicked, but only after the poll's own check of the group: kicked while the poll is in flight. */
    private var kickedAfterFirstLookup = false
    private var groupLookups = 0

    private var now = 10_000_000L
    private val foreground = MutableStateFlow(true)
    /** The stored backfill record, shared by every recovery this test builds. */
    private val prefs = InMemoryPreferenceStorage()

    private val groupConfigs = mockk<MutableGroupConfigs>(relaxed = true)
    private var extendsSent = 0
    private var extendFailures = 0
    private var storesFail = false
    private var storeAttempts = 0

    // The swarm.
    private var report: ConfigExpiryReport = ConfigExpiryReport.Checked(emptySet())
    private val pollAnswers = mutableMapOf<Int, suspend () -> List<RetrieveMessageResponse.Message>>()
    private val backfillAnswers = mutableMapOf<Snode, suspend () -> List<RetrieveMessageResponse.Message>>()

    // What the poll sent.
    private val stores = mutableListOf<Pair<Int, String>>()
    private val deletes = mutableListOf<Collection<String>>()
    private val cursorWrites = mutableListOf<Pair<Int, String>>()

    private val configFactory = mockk<ConfigFactoryProtocol>(relaxed = true)
    private val swarmApiExecutor = mockk<SwarmApiExecutor>()
    private val receivedMessageProcessor = mockk<ReceivedMessageProcessor>(relaxed = true)
    private val revokedMessageHandler = mockk<GroupRevokedMessageHandler>(relaxed = true)
    private lateinit var recovery: ExpiredConfigRecovery
    private lateinit var poller: GroupPoller

    @Before
    fun setUp() {
        givenConfigs()
        givenSwarm()
        recovery = recovery()
        poller = poller(recovery)
    }

    @After
    fun tearDown() {
        poller.cancel()
    }

    // --- Being level with the swarm ---

    /**
     * One config namespace's fetch fails: the poll fails, the swarm is not level, and nothing is re-stored
     * although the swarm reports a hash missing. On Android a failed fetch throws before the level mark,
     * which is what this pins. A later clean poll makes the swarm level, so the failure was not sticky.
     */
    @Test
    fun `a failed config fetch leaves the swarm not level until a clean poll`() = runBlocking {
        report = ConfigExpiryReport.Checked(setOf("info-1"))
        pollAnswers[Namespaces.keys] = { throw SocketTimeoutException("timeout") }

        assertTrue(poll().isFailure)
        assertFalse(recovery.localStateIsLevelWithSwarm(groupId.hexString))
        assertEquals(emptyList(), stores)

        pollAnswers[Namespaces.keys] = { emptyList() }
        assertTrue(poll().isSuccess)
        assertTrue(recovery.localStateIsLevelWithSwarm(groupId.hexString))
        assertEquals(listOf(Namespaces.info), stores.map { it.first })
    }

    /** Every fetch fails: the poll fails, the swarm is not level, and nothing is re-stored. */
    @Test
    fun `a poll where every fetch fails is not level and re-stores nothing`() = runBlocking {
        report = ConfigExpiryReport.Checked(setOf("info-1"))
        for (namespace in Namespaces.all) pollAnswers[namespace] = { throw SocketTimeoutException("timeout") }

        assertTrue(poll().isFailure)
        assertFalse(recovery.localStateIsLevelWithSwarm(groupId.hexString))
        assertEquals(emptyList(), stores)
    }

    /**
     * A poll that fetched no config at all is level: the swarm holds nothing we lack. This is the poll a
     * group whose configs have expired makes, so it must still re-store what the swarm reports missing.
     */
    @Test
    fun `a poll that fetched no config still re-stores what the swarm lost`() = runBlocking {
        report = ConfigExpiryReport.Checked(setOf("info-1"))

        assertTrue(poll().isSuccess)

        assertEquals(listOf(Namespaces.info), stores.map { it.first })
    }

    /** A poll whose merge took in fewer messages than it fetched does not re-store. */
    @Test
    fun `a poll that took in only some of its config does not re-store`() = runBlocking {
        report = ConfigExpiryReport.Checked(setOf("info-1"))
        pollAnswers[Namespaces.info] = { listOf(message("info-2"), message("info-3")) }
        mergeDropsOne = true

        assertTrue(poll().isSuccess)

        assertFalse(recovery.localStateIsLevelWithSwarm(groupId.hexString))
        assertEquals(emptyList(), stores)
    }

    /**
     * Inside the extend cooldown the poll sends no extend, so it has no report. That reads as no information:
     * nothing is re-stored and the flag is left to the no-keys check, even though the swarm has lost a hash.
     */
    @Test
    fun `a poll inside the extend cooldown has no report and re-stores nothing`() = runBlocking {
        report = ConfigExpiryReport.Checked(setOf("info-1"))
        assertTrue(poll().isSuccess)
        assertEquals(listOf(Namespaces.info), stores.map { it.first })

        // A second hash lost, reported to a poll inside the cooldown: no extend is sent, so it never arrives.
        stores.clear()
        infoHashes = listOf("info-2")
        report = ConfigExpiryReport.Checked(setOf("info-2"))
        stepPastCooldown = false
        val result = poll()

        assertEquals(false, result.getOrThrow().groupExpired)
        assertEquals(emptyList(), stores)
        coVerify(exactly = 1) { swarmApiExecutor.send(any(), match { it.api is AlterTtlApi }) }
    }

    // --- The expired flag ---

    /** A GroupInfo hash is missing while the keys survive: GroupInfo is re-stored and the flag stays down. */
    @Test
    fun `a missing group info hash is re-stored and does not raise the expired flag`() = runBlocking {
        report = ConfigExpiryReport.Checked(setOf("info-1"))

        val result = poll()

        assertEquals(false, result.getOrThrow().groupExpired)
        assertEquals(listOf(Namespaces.info), stores.map { it.first })
    }

    /**
     * The device holds no keys hashes, so no keys question was asked, but it holds the other configs'. The
     * flag is left to the no-keys-after-merge check, whichever way that goes.
     */
    @Test
    fun `holding no keys hashes leaves the flag to the no-keys check`() = runBlocking {
        keysHashes = emptyList()
        retained.clear()

        keysCount = 0
        assertEquals(true, poll().getOrThrow().groupExpired)

        keysCount = 1
        assertEquals(false, poll().getOrThrow().groupExpired)
    }

    // --- What is and isn't put back ---

    /** A hash the device no longer considers current is not put back, though the swarm reports it missing. */
    @Test
    fun `a missing hash that is no longer current is not re-stored`() = runBlocking {
        report = ConfigExpiryReport.Checked(setOf("info-superseded"))

        assertTrue(poll().isSuccess)
        assertEquals(emptyList(), stores)

        // Reachability control: the current hash missing is re-stored by the same harness.
        report = ConfigExpiryReport.Checked(setOf("info-1"))
        assertTrue(poll().isSuccess)
        assertEquals(listOf(Namespaces.info), stores.map { it.first })
    }

    /**
     * The poll fetches a newer group info message, and its expiry check reports the old one missing. The
     * poll merges before recovery looks, so the old hash is no longer current and nothing is re-stored. The
     * newer message's hash going missing is re-stored, so the round itself runs.
     */
    @Test
    fun `a config this poll fetched a newer message for is not re-stored`() = runBlocking {
        pollAnswers[Namespaces.info] = { listOf(message("info-2")) }
        report = ConfigExpiryReport.Checked(setOf("info-1"))

        assertTrue(poll().isSuccess)

        assertEquals(emptyList(), stores)
        assertEquals(listOf("info-2"), infoHashes)

        pollAnswers.remove(Namespaces.info)
        report = ConfigExpiryReport.Checked(setOf("info-2"))
        assertTrue(poll().isSuccess)
        assertEquals(listOf(Namespaces.info), stores.map { it.first })
    }

    /**
     * A group kicked while its poll is in flight is not put back. The poll checks for a kick before it
     * starts, so this is the case the re-store's own check exists for.
     */
    @Test
    fun `a group kicked while its poll is in flight is not re-stored`() = runBlocking {
        report = ConfigExpiryReport.Checked(setOf("info-1"))
        kickedAfterFirstLookup = true

        assertTrue(poll().isSuccess)

        assertEquals(emptyList(), stores)
    }

    /** A destroyed group is not put back. The poll doesn't check for this; the re-store does. */
    @Test
    fun `a destroyed group is not re-stored`() = runBlocking {
        report = ConfigExpiryReport.Checked(setOf("info-1"))
        destroyed = true

        assertTrue(poll().isSuccess)
        assertEquals(emptyList(), stores)

        // Reachability control. A hash a guard ruled out is barred for the ordinary interval, so step past it.
        destroyed = false
        now += RESTORED_HASH_BAR_MS
        assertTrue(poll().isSuccess)
        assertEquals(listOf(Namespaces.info), stores.map { it.first })
    }

    /**
     * Every keys hash is gone from the swarm and this device holds no bytes for any of them: the group is
     * flagged expired, and nothing is re-stored. A member, so the force rekey is not in play.
     */
    @Test
    fun `every keys hash gone with no bytes held raises the flag and re-stores nothing`() = runBlocking {
        admin = false
        givenConfigs()
        retained.clear()
        report = ConfigExpiryReport.Checked(setOf("keys-1"))

        val result = poll()

        assertEquals(true, result.getOrThrow().groupExpired)
        assertEquals(emptyList(), stores)
    }

    /** One keys hash gone and another still on the swarm: not flagged, with no bytes held either. */
    @Test
    fun `a surviving keys hash keeps the flag down`() = runBlocking {
        admin = false
        givenConfigs()
        keysHashes = listOf("keys-1", "keys-2")
        retained.clear()
        report = ConfigExpiryReport.Checked(setOf("keys-1"))

        val result = poll()

        assertEquals(false, result.getOrThrow().groupExpired)
        assertEquals(emptyList(), stores)
    }

    /**
     * A supplemental's hash is missing while its generation's other messages survive. Every retained keys
     * message is re-stored, not only the missing one: a member given only part of a generation cannot
     * derive its key.
     */
    @Test
    fun `every retained keys message is re-stored when one goes missing`() = runBlocking {
        keysHashes = listOf("rekey-1", "supplemental-1", "supplemental-2")
        retained.clear()
        for (hash in keysHashes) retained[hash] = "$hash-bytes".toByteArray()
        report = ConfigExpiryReport.Checked(setOf("supplemental-1"))

        assertTrue(poll().isSuccess)

        assertEquals(
            keysHashes.map { Namespaces.keys to Base64.encodeBytes("$it-bytes".toByteArray()) }.toSet(),
            stores.toSet(),
        )
        assertEquals(3, stores.size)
    }

    // --- Members ---

    /** A member re-stores group info. */
    @Test
    fun `a member re-stores group info`() = runBlocking {
        admin = false
        givenConfigs()
        report = ConfigExpiryReport.Checked(setOf("info-1"))

        assertTrue(poll().isSuccess)

        assertEquals(listOf(Namespaces.info), stores.map { it.first })
    }

    /**
     * A member's re-store sends no delete. libsession hands a read-only config no obsolete hashes, so the
     * list is empty by construction and that part cannot fail here; what can is a delete sent anyway.
     */
    @Test
    fun `a member re-store sends no delete`() = runBlocking {
        admin = false
        givenConfigs()
        report = ConfigExpiryReport.Checked(setOf("info-1"))

        assertTrue(poll().isSuccess)

        assertEquals(1, stores.size)
        assertEquals(emptyList(), deletes)
    }

    // --- A throwing inspection ---

    /**
     * The re-store's inspection throws (`push()` does, on a config with no keys): the poll still completes,
     * its messages are handled, and the recovery backoff is untouched, so the next poll that sends the
     * extend re-stores.
     *
     * The poller's consecutive-failure count is a local of its loop and is not observable. What is: the
     * poll's result is a success, which is what that count is incremented on.
     */
    @Test
    fun `a throwing inspection does not fail the poll or consume the backoff`() = runBlocking {
        report = ConfigExpiryReport.Checked(setOf("info-1"))
        pollAnswers[Namespaces.messages] = { listOf(message("message-1")) }
        infoPushThrows = true

        assertTrue(poll().isSuccess)
        assertTrue(poller.pollState.value.lastPolledResult!!.isSuccess)
        verify(exactly = 1) { receivedMessageProcessor.startProcessing(any(), any()) }
        assertEquals(emptyList(), stores)

        // No clock advance: a consumed backoff would refuse this round.
        infoPushThrows = false
        assertTrue(poll().isSuccess)
        assertEquals(listOf(Namespaces.info), stores.map { it.first })
    }

    // --- The keys backfill ---

    /**
     * The backfill fetches from two nodes and writes no cursor. The poll's own fetches return nothing, so
     * any write would be the backfill's.
     */
    @Test
    fun `the backfill writes no cursor`() = runBlocking {
        retained.clear()
        backfillAnswers[nodeB] = { listOf(message("keys-1", "keys-one")) }

        assertTrue(poll().isSuccess)

        coVerify(exactly = 1) { swarmApiExecutor.send(any(), match { it.isBackfillFetch() && it.swarmNodeOverride == nodeA }) }
        coVerify(exactly = 1) { swarmApiExecutor.send(any(), match { it.isBackfillFetch() && it.swarmNodeOverride == nodeB }) }
        assertTrue("keys-1" in retained)
        assertEquals(emptyList(), cursorWrites)
    }

    /**
     * The backfill captures a keys message's bytes from the swarm, and a later poll that reports that
     * keys hash missing re-stores exactly those bytes.
     */
    @Test
    fun `bytes the backfill captured are re-stored when the swarm loses them`() = runBlocking {
        retained.clear()
        backfillAnswers[nodeA] = { listOf(message("keys-1", "keys-one")) }

        assertTrue(poll().isSuccess)
        assertEquals(emptyList(), stores)

        report = ConfigExpiryReport.Checked(setOf("keys-1"))
        val result = poll()

        assertEquals(listOf(Namespaces.keys to Base64.encodeBytes("keys-one".toByteArray())), stores)
        assertEquals(false, result.getOrThrow().groupExpired)
    }

    /**
     * A node that stores a re-stored keys message under a different hash has libsession follow the message
     * there, so the next check looks for the hash the swarm holds rather than re-storing the same bytes. A
     * message that comes back under its own hash changes nothing.
     */
    @Test
    fun `a re-stored keys message that comes back under a new hash is followed to it`() = runBlocking {
        keysHashes = listOf("keys-1", "keys-2")
        retained["keys-2"] = "keys-two".toByteArray()
        storedAs["keys-1"] = "keys-1b"
        report = ConfigExpiryReport.Checked(setOf("keys-1"))

        assertTrue(poll().isSuccess)

        assertEquals(2, stores.size)
        assertEquals(setOf("keys-1" to "keys-1b", "keys-2" to "keys-2"), replacements.toSet())
        assertEquals(setOf("keys-1b", "keys-2"), keysHashes.toSet())
        assertEquals("keys-one", retained["keys-1b"]?.decodeToString())
    }

    /** A store that comes back with no hash leaves the keys message's hash as it was. */
    @Test
    fun `a re-stored keys message that comes back with no hash is left as it was`() = runBlocking {
        storedAs["keys-1"] = ""
        report = ConfigExpiryReport.Checked(setOf("keys-1"))

        assertTrue(poll().isSuccess)

        assertEquals(listOf(Namespaces.keys), stores.map { it.first })
        assertEquals(emptyList(), replacements)
        assertEquals(listOf("keys-1"), keysHashes)
    }

    /**
     * The backfill keeps working with the force rekey replaced by a no-op, across each of its cases: it
     * captures bytes, it bars a second attempt after a failed one, it does not fire when the bytes are
     * held, and what it captures is re-stored. The rekey entry is still called by the poll, and does
     * nothing.
     */
    @Test
    fun `the backfill works with the force rekey stubbed out`() = runBlocking {
        val stubbed = spyk(recovery())
        every { stubbed.rekeyIfUnrecoverable(any(), any(), any(), any(), any()) } returns false
        poller.cancel()
        poller = poller(stubbed)

        // Captures bytes, and they are re-stored once the swarm loses them.
        retained.clear()
        backfillAnswers[nodeA] = { listOf(message("keys-1", "keys-one")) }
        assertTrue(poll().isSuccess)
        assertTrue("keys-1" in retained)
        report = ConfigExpiryReport.Checked(setOf("keys-1"))
        assertTrue(poll().isSuccess)
        assertEquals(listOf(Namespaces.keys), stores.map { it.first })

        // Bytes held: no backfill fetch at all.
        val fetchesSoFar = backfillFetches()
        report = ConfigExpiryReport.Checked(emptySet())
        assertTrue(poll().isSuccess)
        assertEquals(fetchesSoFar, backfillFetches())

        // No node has a newly active hash: every node is asked once, and the next poll does not ask again.
        // Past the bar the first attempt set, so this is a fresh attempt.
        now += RESTORED_HASH_BAR_MS
        keysHashes = listOf("keys-1", "keys-2")
        backfillAnswers.clear()
        assertTrue(poll().isSuccess)
        assertEquals(fetchesSoFar + 3, backfillFetches())
        assertTrue(poll().isSuccess)
        assertEquals(fetchesSoFar + 3, backfillFetches())

        verify(atLeast = 1) { stubbed.rekeyIfUnrecoverable(any(), any(), any(), any(), any()) }
    }

    // --- The backfill and the extend cooldown ---

    /**
     * The backfill runs only on a poll that sends the extend, so the rekey still gets its chance when the
     * backfill bar and the extend cooldown have drifted apart.
     *
     * They drift here the way a failed extend makes them: poll 1's extend fails, so it starts no cooldown,
     * but its backfill starts the bar. Poll 2's extend succeeds and starts the cooldown two minutes later. The
     * bar then lapses two minutes before the cooldown does. A backfill allowed on any poll would take the
     * attempt on the poll in between, which has no expiry check, and then be barred on the next extend poll,
     * and so on for as long as they stay apart. Every keys hash is gone, no node has the bytes, and the device
     * is an admin, so each extend poll that also gets a backfill attempt rekeys.
     */
    @Test
    fun `the backfill runs only on polls that send the extend, and the rekey still fires`() = runBlocking {
        retained.clear()
        report = ConfigExpiryReport.Checked(setOf("keys-1"))
        stepPastCooldown = false
        extendFailures = 1

        val polls = mutableListOf<Pair<Boolean, Boolean>>()
        repeat(90) {
            val extendsBefore = extendsSent
            val fetchesBefore = backfillFetchCount
            poll()
            polls += (extendsSent > extendsBefore) to (backfillFetchCount > fetchesBefore)
            advance(2.minutes)
        }

        verify(exactly = 1) { groupConfigs.rekey() }
        val fetchedWithoutExtend = polls.withIndex().filter { (_, p) -> p.second && !p.first }.map { it.index }
        assertEquals(emptyList(), fetchedWithoutExtend, "polls that fetched keys without sending the extend")
    }

    /** A fresh start has no cooldown and no bar, so the first poll sends the extend and backfills. */
    @Test
    fun `the first poll after a restart backfills`() = runBlocking {
        retained.clear()
        stepPastCooldown = false

        assertTrue(poll().isSuccess)

        assertEquals(1, extendsSent)
        assertEquals(3, backfillFetchCount)
    }

    /**
     * A failed extend still counts as sent, so its poll backfills. The next poll sends it again and has the
     * expiry check, but the backfill bar holds it off. Only the poll whose extend answered has a report, so
     * the missing hash is re-stored there and not on the poll whose extend failed.
     */
    @Test
    fun `a failed extend is sent again, and the backfill runs on one of the two polls`() = runBlocking {
        retained.clear()
        report = ConfigExpiryReport.Checked(setOf("info-1"))
        stepPastCooldown = false
        extendFailures = 1

        poll()
        assertEquals(3, backfillFetchCount, "the poll whose extend failed still sent it, so it backfills")
        assertEquals(emptyList(), stores)

        advance(2.minutes)
        assertTrue(poll().isSuccess)

        assertEquals(2, extendsSent)
        assertEquals(3, backfillFetchCount, "barred on the second poll")
        assertEquals(listOf(Namespaces.info), stores.map { it.first })
    }

    // --- Foreground only ---

    /**
     * A background poll sends the extend, for an admin with no keys bytes whose every keys hash is gone. It
     * runs detection and nothing else: the flag is raised, and nothing is fetched or rekeyed. The next
     * foreground poll that sends the extend backfills and rekeys.
     */
    @Test
    fun `a background poll neither backfills nor rekeys, and a later foreground poll does both`() = runBlocking {
        retained.clear()
        report = ConfigExpiryReport.Checked(setOf("keys-1"))
        foreground.value = false

        val inBackground = poll()

        assertEquals(true, inBackground.getOrThrow().groupExpired)
        assertEquals(1, extendsSent)
        assertEquals(0, backfillFetchCount)
        verify(exactly = 0) { groupConfigs.rekey() }

        foreground.value = true
        assertTrue(poll().isSuccess)

        assertEquals(2, extendsSent)
        assertEquals(3, backfillFetchCount)
        verify(exactly = 1) { groupConfigs.rekey() }
    }

    // --- Giving up on a keys hash ---

    /**
     * An admin with no keys bytes whose every keys hash is gone keeps backfilling past two failures, so the
     * rekey still gets this poll's failure once the expiry check says every keys hash is gone. The first two
     * extend polls' checks are inconclusive, so those polls cannot rekey.
     */
    @Test
    fun `an admin with every keys hash gone keeps backfilling, and the rekey fires`() = runBlocking {
        retained.clear()
        report = ConfigExpiryReport.Inconclusive.NoUsableSubResponse
        repeat(2) {
            assertTrue(poll().isSuccess)
            now += RESTORED_HASH_BAR_MS
        }
        assertEquals(6, backfillFetchCount)
        verify(exactly = 0) { groupConfigs.rekey() }

        report = ConfigExpiryReport.Checked(setOf("keys-1"))
        assertTrue(poll().isSuccess)

        assertEquals(9, backfillFetchCount)
        verify(exactly = 1) { groupConfigs.rekey() }
    }

    /** A member in the same state gives up after two failed backfills, and is not asked again. */
    @Test
    fun `a member with every keys hash gone gives up after two failed backfills`() = runBlocking {
        admin = false
        givenConfigs()
        retained.clear()
        report = ConfigExpiryReport.Checked(setOf("keys-1"))

        repeat(4) {
            assertTrue(poll().isSuccess)
            now += RESTORED_HASH_BAR_MS
        }

        assertEquals(6, backfillFetchCount)
    }

    /**
     * A given-up keys hash the expiry check then sees on the swarm is asked for again by the next poll that
     * sends the extend. The poll that sees it has already run its backfill.
     */
    @Test
    fun `a given-up keys hash seen on the swarm is backfilled again`() = runBlocking {
        admin = false
        givenConfigs()
        retained.clear()
        report = ConfigExpiryReport.Checked(setOf("keys-1"))
        repeat(3) {
            assertTrue(poll().isSuccess)
            now += RESTORED_HASH_BAR_MS
        }
        assertEquals(6, backfillFetchCount)

        report = ConfigExpiryReport.Checked(emptySet())
        assertTrue(poll().isSuccess)
        assertEquals(6, backfillFetchCount)

        now += RESTORED_HASH_BAR_MS
        backfillAnswers[nodeA] = { listOf(message("keys-1", "keys-one")) }
        assertTrue(poll().isSuccess)

        assertEquals(7, backfillFetchCount)
        assertTrue("keys-1" in retained)
    }

    /**
     * A keys hash whose bytes libsession dropped under its retention rules is never fetched, though the swarm
     * holds it and every check sees it there. Loading it would drop the bytes again in the same call, and
     * the check seeing it would forget any record of giving up, so each extend poll would read the keys
     * namespace from every node for nothing.
     */
    @Test
    fun `a keys hash whose bytes libsession dropped is not fetched`() = runBlocking {
        admin = false
        givenConfigs()
        keysHashes = listOf("keys-old", "keys-1")
        unretained = setOf("keys-old")
        for (node in listOf(nodeA, nodeB, nodeC)) {
            backfillAnswers[node] = { listOf(message("keys-old"), message("keys-1", "keys-one")) }
        }

        repeat(3) {
            assertTrue(poll().isSuccess)
            now += RESTORED_HASH_BAR_MS
        }

        assertEquals(0, backfillFetchCount)
    }

    /**
     * A keys message libsession rejects, in every node's answer, does not stop the rest of an answer
     * loading, and does not leave the nodes looking unanswered. Any member can store such a message. An
     * admin with every keys hash gone and no bytes held therefore still gets a failed backfill, and the rekey
     * fires.
     */
    @Test
    fun `a rejected keys message on every node does not stop the rekey`() = runBlocking {
        retained.clear()
        rejectedKeys += "junk"
        for (node in listOf(nodeA, nodeB, nodeC)) backfillAnswers[node] = { listOf(message("junk")) }
        report = ConfigExpiryReport.Checked(setOf("keys-1"))

        assertTrue(poll().isSuccess)

        assertEquals(3, backfillFetchCount)
        verify(exactly = 1) { groupConfigs.rekey() }
    }

    /** A member still captures the bytes that follow a rejected keys message in a node's answer. */
    @Test
    fun `a member captures the keys bytes after a rejected message`() = runBlocking {
        admin = false
        givenConfigs()
        retained.clear()
        rejectedKeys += "junk"
        backfillAnswers[nodeA] = { listOf(message("junk"), message("keys-1", "keys-one")) }

        assertTrue(poll().isSuccess)

        assertEquals(1, backfillFetchCount)
        assertTrue("keys-1" in retained)
    }

    // --- A keys message libsession rejects, in the poll's own answer ---

    /**
     * A keys message libsession rejects does not stop the rest of the poll's config merging. The whole answer
     * goes to the merge in one call, which loads the keys before merging info and members, and the messages
     * either side of the rejected one load.
     */
    @Test
    fun `a rejected keys message in a poll does not stop the rest of its config merging`() = runBlocking {
        rejectedKeys += "junk"
        pollAnswers[Namespaces.keys] = { listOf(message("keys-2"), message("junk"), message("keys-3")) }
        pollAnswers[Namespaces.info] = { listOf(message("info-2")) }
        pollAnswers[Namespaces.members] = { listOf(message("members-2")) }

        assertTrue(poll().isSuccess)

        verify(exactly = 1) {
            configFactory.mergeGroupConfigMessages(
                groupId,
                match { keys -> keys.map { it.hash } == listOf("keys-2", "junk", "keys-3") },
                match { info -> info.map { it.hash } == listOf("info-2") },
                match { members -> members.map { it.hash } == listOf("members-2") },
                any(),
            )
        }
        assertTrue("keys-2" in retained)
        assertTrue("keys-3" in retained)
        assertFalse("junk" in retained)
        assertEquals(listOf("info-2"), infoHashes)
        assertEquals(listOf("members-2"), membersMerged)
    }

    /**
     * A poll whose keys include one libsession rejects saves every cursor it would otherwise save, so the
     * rejected message is not fetched again, and the poll's ordinary messages are handled. The rejected
     * message is the last keys message here, so the keys cursor moves past it.
     */
    @Test
    fun `a rejected keys message in a poll still saves every cursor and handles the messages`() = runBlocking {
        rejectedKeys += "junk"
        pollAnswers[Namespaces.keys] = { listOf(message("keys-2"), message("junk")) }
        pollAnswers[Namespaces.info] = { listOf(message("info-2")) }
        pollAnswers[Namespaces.members] = { listOf(message("members-2")) }
        pollAnswers[Namespaces.messages] = { listOf(message("message-1")) }

        assertTrue(poll().isSuccess)

        assertEquals(
            mapOf(
                Namespaces.keys to "junk",
                Namespaces.info to "info-2",
                Namespaces.members to "members-2",
                Namespaces.messages to "message-1",
            ),
            synchronized(cursorWrites) { cursorWrites.toMap() },
        )
        verify(exactly = 1) { receivedMessageProcessor.startProcessing<Unit>(any(), any()) }
    }

    /**
     * A rejected keys message is not an incomplete merge. The swarm is level after the poll, and what it has
     * lost is re-stored.
     */
    @Test
    fun `a rejected keys message in a poll leaves the swarm level and recovery running`() = runBlocking {
        report = ConfigExpiryReport.Checked(setOf("info-1"))
        rejectedKeys += "junk"
        pollAnswers[Namespaces.keys] = { listOf(message("junk")) }

        assertTrue(poll().isSuccess)

        assertTrue(recovery.localStateIsLevelWithSwarm(groupId.hexString))
        assertEquals(listOf(Namespaces.info), stores.map { it.first })
    }

    /**
     * Any other failure of the merge still fails the poll: no config cursor is saved, the swarm is not level,
     * and nothing is re-stored.
     */
    @Test
    fun `a merge failure other than a rejected keys message still fails the poll`() = runBlocking {
        report = ConfigExpiryReport.Checked(setOf("info-1"))
        mergeFailure = IllegalStateException("libsession: could not merge")
        pollAnswers[Namespaces.keys] = { listOf(message("keys-2")) }
        pollAnswers[Namespaces.info] = { listOf(message("info-2")) }

        assertTrue(poll().isFailure)

        assertFalse(recovery.localStateIsLevelWithSwarm(groupId.hexString))
        assertEquals(emptyList(), stores)
        assertEquals(emptyList(), synchronized(cursorWrites) { cursorWrites.toList() })
    }

    // --- A rekey libsession asks for ---

    /**
     * An admin that libsession asks to rekey does so at the end of the poll, after the poll's members merge,
     * so the new key goes to the members the poll brought.
     */
    @Test
    fun `an admin asked to rekey does so after the poll's members merge`() = runBlocking {
        needsRekey = { true }
        pollAnswers[Namespaces.members] = { listOf(message("members-2")) }

        assertTrue(poll().isSuccess)

        verifyOrder {
            configFactory.mergeGroupConfigMessages(
                groupId,
                any(),
                any(),
                match { members -> members.map { it.hash } == listOf("members-2") },
                any(),
            )
            groupConfigs.rekey()
        }
        verify(exactly = 1) { groupConfigs.rekey() }
    }

    /**
     * A keys message the backfill brings in can be the one that makes libsession ask. The same poll rekeys,
     * since it asks only once the backfill has run.
     */
    @Test
    fun `a rekey that a backfilled keys message asks for is made by the same poll`() = runBlocking {
        retained.clear()
        backfillAnswers[nodeA] = { listOf(message("keys-1", "keys-one")) }
        needsRekey = { "keys-1" in retained }

        assertTrue(poll().isSuccess)

        assertTrue(backfillFetches() > 0)
        verify(exactly = 1) { groupConfigs.rekey() }
    }

    /**
     * A poll that did not take in everything it fetched is not level, so it does not rekey however much
     * libsession asks.
     */
    @Test
    fun `a poll that is not level does not rekey when asked`() = runBlocking {
        needsRekey = { true }
        mergeDropsOne = true
        pollAnswers[Namespaces.members] = { listOf(message("members-2")) }

        assertTrue(poll().isSuccess)

        assertFalse(recovery.localStateIsLevelWithSwarm(groupId.hexString))
        verify(exactly = 0) { groupConfigs.rekey() }
    }

    /** A member is not asked by libsession, and does not rekey even if it were. */
    @Test
    fun `a member does not rekey when asked`() = runBlocking {
        admin = false
        needsRekey = { true }

        assertTrue(poll().isSuccess)

        verify(exactly = 0) { groupConfigs.rekey() }
    }

    /** Once a rekey is pending, later polls do not make another while libsession still asks. */
    @Test
    fun `a pending rekey is not made again by the next poll`() = runBlocking {
        needsRekey = { true }

        assertTrue(poll().isSuccess)
        assertTrue(poll().isSuccess)

        verify(exactly = 1) { groupConfigs.rekey() }
    }

    // --- Fetching the config again after a failed merge ---

    /**
     * A poll whose merge failed withdraws the swarm. The next poll resets the cursors of the keys, info and
     * members namespaces, and of no other, so it fetches the config from the start and no chat message twice.
     * It takes everything in and is level again, so the rekey libsession asks for is made.
     */
    @Test
    fun `after a failed merge the next poll fetches the config from the start and is level`() = runBlocking {
        pollAnswers[Namespaces.members] = { listOf(message("members-2")) }
        mergeDropsOne = true
        assertTrue(poll().isSuccess)
        assertFalse(recovery.localStateIsLevelWithSwarm(groupId.hexString))
        assertEquals(emptyList<Set<Int>>(), cursors.resets)

        mergeDropsOne = false
        needsRekey = { true }
        synchronized(retrieves) { retrieves.clear() }
        assertTrue(poll().isSuccess)

        assertEquals(listOf(setOf(Namespaces.keys, Namespaces.info, Namespaces.members)), cursors.resets)
        val keysCursors = synchronized(retrieves) {
            retrieves.values.filter { it.first == Namespaces.keys }.mapTo(mutableSetOf()) { it.second }
        }
        assertEquals(setOf<String?>(""), keysCursors)
        assertTrue(recovery.localStateIsLevelWithSwarm(groupId.hexString))
        verify(exactly = 1) { groupConfigs.rekey() }
    }

    /**
     * A fetch from the start whose merge fails again is retried only after a wait. A poll in that wait is an
     * ordinary one: it fetches nothing new and comes back empty, and the swarm stays withdrawn, as it does
     * while time passes with no poll. The next poll after the wait fetches from the start again and, taking
     * everything in, is level.
     */
    @Test
    fun `a failed fetch from the start is retried after a wait, and nothing else makes the swarm level`() =
        runBlocking {
            pollAnswers[Namespaces.members] = { listOf(message("members-2")) }
            mergeDropsOne = true
            assertTrue(poll().isSuccess)
            assertTrue(poll().isSuccess)
            assertEquals(1, cursors.resets.size)

            mergeDropsOne = false
            pollAnswers[Namespaces.members] = { emptyList() }
            assertTrue(poll().isSuccess)
            assertEquals(1, cursors.resets.size)
            assertFalse(recovery.localStateIsLevelWithSwarm(groupId.hexString))

            now += 1.minutes.inWholeMilliseconds - 1
            assertFalse(recovery.localStateIsLevelWithSwarm(groupId.hexString))
            assertTrue(poll().isSuccess)
            assertEquals(1, cursors.resets.size)
            assertFalse(recovery.localStateIsLevelWithSwarm(groupId.hexString))

            now += 1
            assertTrue(poll().isSuccess)
            assertEquals(2, cursors.resets.size)
            assertTrue(recovery.localStateIsLevelWithSwarm(groupId.hexString))
        }

    /**
     * A restart leaves the cursors past the message that failed. The pending re-fetch is kept in preferences,
     * so the first poll after the restart still fetches the config from the start, and only then is level.
     */
    @Test
    fun `after a restart the next poll still fetches the config from the start`() = runBlocking {
        pollAnswers[Namespaces.members] = { listOf(message("members-2")) }
        mergeDropsOne = true
        assertTrue(poll().isSuccess)
        assertEquals(emptyList<Set<Int>>(), cursors.resets)

        recovery = recovery()
        poller = poller(recovery)
        mergeDropsOne = false
        assertTrue(poll().isSuccess)

        assertEquals(listOf(setOf(Namespaces.keys, Namespaces.info, Namespaces.members)), cursors.resets)
        assertTrue(recovery.localStateIsLevelWithSwarm(groupId.hexString))
    }

    // --- Kicks ---

    /**
     * A kick the poll fetches reaches the handler with the time the swarm stored it, which the handler
     * compares with when we last joined.
     */
    @Test
    fun `a kick fetched by the poll reaches the handler with its swarm timestamp`() = runBlocking {
        pollAnswers[Namespaces.revokedMessages] = { listOf(message("kick-1")) }

        assertTrue(poll().isSuccess)

        coVerify(exactly = 1) {
            revokedMessageHandler.handleRevokeMessage(groupId, match { it.single().serverTimestampMs == 1L }, any())
        }
    }

    // --- No timer held by a clock that moved backwards ---

    /** A hash re-stored and barred is re-stored again once the clock has moved back past the bar. */
    @Test
    fun `the re-store bar does not hold when the clock moves backwards`() = runBlocking {
        report = ConfigExpiryReport.Checked(setOf("info-1"))
        assertTrue(poll().isSuccess)
        assertEquals(1, stores.size)

        now -= 2.hours.inWholeMilliseconds
        assertTrue(poll().isSuccess)

        assertEquals(2, stores.size)
    }

    /** A round that failed backs off, and a clock moved back doesn't extend that. */
    @Test
    fun `the recovery backoff does not hold when the clock moves backwards`() = runBlocking {
        report = ConfigExpiryReport.Checked(setOf("info-1"))
        storesFail = true
        assertTrue(poll().isSuccess)
        val attempts = storeAttempts
        assertTrue(attempts > 0)

        now -= 2.hours.inWholeMilliseconds
        assertTrue(poll().isSuccess)

        assertTrue(storeAttempts > attempts, "the next poll tried the store again")
    }

    /** A failed backfill is barred, and a clock moved back doesn't extend that. */
    @Test
    fun `the backfill bar does not hold when the clock moves backwards`() = runBlocking {
        retained.clear()
        assertTrue(poll().isSuccess)
        assertEquals(3, backfillFetchCount)

        now -= 2.hours.inWholeMilliseconds
        assertTrue(poll().isSuccess)

        assertEquals(6, backfillFetchCount)
    }

    /** A rekey starts its cooldown, and a clock moved back doesn't extend that. */
    @Test
    fun `the rekey cooldown does not hold when the clock moves backwards`() = runBlocking {
        retained.clear()
        report = ConfigExpiryReport.Checked(setOf("keys-1"))
        assertTrue(poll().isSuccess)
        verify(exactly = 1) { groupConfigs.rekey() }

        now -= 48.hours.inWholeMilliseconds
        assertTrue(poll().isSuccess)

        verify(exactly = 2) { groupConfigs.rekey() }
    }

    // --- Harness ---

    /** Moves the recovery clock and the extend throttle's clock on together. */
    private fun advance(by: Duration) {
        now += by.inWholeMilliseconds
        throttleTime += by
    }

    private suspend fun poll(): Result<GroupPoller.GroupPollResult> {
        if (stepPastCooldown) throttleTime += ConfigTtlExtensionThrottle.COOLDOWN + 1.minutes
        return runCatching { withTimeout(10_000) { poller.manualPollOnce() } }
    }

    /**
     * The cursor store, recording every write, guarded by the production [LastMessageHashResets]. The poll's
     * own keys fetch carries a cursor, so it is told apart from the backfill's, which never does.
     */
    private inner class Cursors(
        rest: LokiAPIDatabaseProtocol = mockk(relaxed = true),
    ) : LokiAPIDatabaseProtocol by rest {
        private val guard = LastMessageHashResets()

        /** Each reset of some of this group's namespaces, as the namespaces it reset. */
        val resets = mutableListOf<Set<Int>>()

        override fun getLastMessageHashValue(snode: Snode, publicKey: String, namespace: Int): String? =
            if (publicKey == groupId.hexString && namespace == Namespaces.keys && resets.isEmpty()) "keys-cursor"
            else null

        override fun clearLastMessageHashesInNamespaces(publicKey: String, vararg namespaces: Int) =
            guard.reset(publicKey) { if (publicKey == groupId.hexString) resets += namespaces.toSet() }

        override fun lastMessageHashEpoch(): LastMessageHashEpoch = guard.epoch()

        override fun setLastMessageHashValue(
            snode: Snode,
            publicKey: String,
            newValue: String,
            namespace: Int,
            since: LastMessageHashEpoch,
        ): Boolean = guard.writeUnlessResetSince(publicKey, since) {
            synchronized(cursorWrites) { cursorWrites += namespace to newValue }
        }
    }

    private fun backfillFetches(): Int = backfillFetchCount

    private var backfillFetchCount = 0

    private fun SwarmApiRequest<*>.isBackfillFetch(): Boolean =
        (api as? RetrieveMessageApi)?.let { retrieves[it] }?.let { (namespace, lastHash) ->
            namespace == Namespaces.keys && lastHash == ""
        } == true

    private val retrieves = HashMap<RetrieveMessageApi, Pair<Int, String?>>()

    private fun givenConfigs() {
        val keys = mockk<MutableGroupKeysConfig>(relaxed = true)
        every { keys.activeHashes() } answers { keysHashes }
        every { keys.activeKeyMessages() } answers { retained.toMap() }
        every { keys.unretainedHashes() } answers { unretained.toList() }
        every { keys.size() } answers { keysCount }
        every { keys.needsRekey() } answers { needsRekey() }
        every { keys.pendingConfig() } answers { pendingKeys }
        // The fake does what libsession does: the returned hash takes the stored one's place, with the bytes.
        every { keys.replaceMessageHash(any(), any()) } answers {
            val stored = firstArg<String>()
            val returned = secondArg<String>()
            synchronized(replacements) { replacements += stored to returned }
            if (returned.isEmpty() || returned == stored || stored !in keysHashes) return@answers false
            keysHashes = keysHashes.map { if (it == stored) returned else it }.distinct()
            retained.remove(stored)?.let { retained[returned] = it }
            true
        }
        val info = mockk<MutableGroupInfoConfig>(relaxed = true)
        every { info.activeHashes() } answers { infoHashes }
        every { info.needsPush() } returns false
        every { info.push() } answers {
            if (infoPushThrows) throw IllegalStateException("libsession: no keys")
            ConfigPush(listOf(Bytes("info-bytes".toByteArray())), 7L, emptyList())
        }
        val members = mockk<MutableGroupMembersConfig>(relaxed = true)
        every { members.activeHashes() } answers { membersHashes }
        every { members.needsPush() } returns false
        every { members.push() } returns ConfigPush(listOf(Bytes("members-bytes".toByteArray())), 7L, emptyList())
        val configs = groupConfigs
        every { configs.rekey() } answers { pendingKeys = "pending-rekey".toByteArray() }
        every { configs.groupKeys } returns keys
        every { configs.groupInfo } returns info
        every { configs.groupMembers } returns members
        every { configFactory.dangerouslyAccessGroupConfigs(groupId) } returns (configs to {})
        every { configFactory.dangerouslyAccessMutableGroupConfigs(groupId) } returns (configs to {})
        every { configFactory.getGroupAuth(groupId) } returns mockk<SwarmAuth>(relaxed = true).also {
            every { it.accountId } returns groupId
        }
        every { configFactory.mergeGroupConfigMessages(groupId, any(), any(), any(), any()) } answers {
            val keysIn = secondArg<List<ConfigMessage>>()
            val onKeysMessageRejected = arg<((KeysMessageRejectedException) -> Unit)?>(4)
            // It loads in order, as the real merge does. A message libsession rejects stops the merge, unless
            // the caller asked for it to be skipped.
            var rejected = 0
            for (message in keysIn) {
                if (message.hash in rejectedKeys) {
                    val e = KeysMessageRejectedException(message.hash, RuntimeException("libsession: rejected"))
                    if (onKeysMessageRejected == null) throw e
                    onKeysMessageRejected(e)
                    rejected++
                    continue
                }
                if (message.hash !in unretained) retained[message.hash] = message.data
            }
            mergeFailure?.let { throw it }
            // A newer info message supersedes the current one, so its hash becomes the active one.
            thirdArg<List<ConfigMessage>>().lastOrNull()?.let { infoHashes = listOf(it.hash) }
            synchronized(membersMerged) { membersMerged += arg<List<ConfigMessage>>(3).map { it.hash } }
            val given = keysIn.size + thirdArg<List<ConfigMessage>>().size + arg<List<ConfigMessage>>(3).size
            val takenIn = given - rejected
            if (mergeDropsOne) takenIn - 1 else takenIn
        }

        val userGroups = mockk<ReadableUserGroupsConfig>()
        every { userGroups.getClosedGroup(groupId.hexString) } answers {
            val kicked = kickedAfterFirstLookup && synchronized(this@GroupPollerRecoveryTest) { groupLookups++ } > 0
            GroupInfo.ClosedGroupInfo(
                groupAccountId = groupId.hexString,
                adminKey = if (admin) Bytes(ByteArray(64) { 7 }) else null,
                authData = if (admin) null else Bytes(ByteArray(100) { 4 }),
                priority = 0L,
                invited = false,
                name = "A group",
                kicked = kicked,
                destroyed = destroyed,
                joinedAtSecs = 0L,
            )
        }
        val userConfigs = mockk<UserConfigs>()
        every { userConfigs.userGroups } returns userGroups
        every { configFactory.dangerouslyAccessUserConfigs() } returns (userConfigs to {})
    }

    private val retrieveFactory = mockk<RetrieveMessageApi.Factory>()
    private val storeFactory = mockk<StoreMessageApi.Factory>()
    private val stored = HashMap<StoreMessageApi, Pair<Int, String>>()
    private val deleteFactory = mockk<DeleteMessageApi.Factory>()
    private val deleted = HashMap<DeleteMessageApi, Collection<String>>()
    private val alterTtlFactory = mockk<AlterTtlApi.Factory>()
    private val swarmDirectory = mockk<SwarmDirectory>()
    private val cursors = Cursors()

    /** Every poll steps past the extend cooldown, so each one gets a report unless a test says otherwise. */
    private val throttleTime = TestTimeSource()
    private var stepPastCooldown = true

    private fun givenSwarm() {
        every { retrieveFactory.create(any(), any(), any(), any()) } answers {
            mockk<RetrieveMessageApi>().also {
                synchronized(retrieves) { retrieves[it] = firstArg<Int>() to thirdArg<String?>() }
            }
        }
        every { storeFactory.create(any(), any(), any()) } answers {
            mockk<StoreMessageApi>().also {
                synchronized(stored) { stored[it] = thirdArg<Int>() to firstArg<SnodeMessage>().data }
            }
        }
        every { deleteFactory.create(any(), any()) } answers {
            mockk<DeleteMessageApi>().also { synchronized(deleted) { deleted[it] = secondArg() } }
        }
        every { alterTtlFactory.create(any(), any(), any(), any()) } answers { mockk<AlterTtlApi>() }
        coEvery { swarmApiExecutor.send(any(), any()) } coAnswers {
            val request = secondArg<SwarmApiRequest<*>>()
            when (val api = request.api) {
                is AlterTtlApi -> {
                    synchronized(this@GroupPollerRecoveryTest) {
                        extendsSent++
                        if (extendFailures > 0) {
                            extendFailures--
                            throw SocketTimeoutException("timeout")
                        }
                    }
                    AlterTtlApi.Result(expiry = report)
                }
                is StoreMessageApi -> {
                    synchronized(this@GroupPollerRecoveryTest) { storeAttempts++ }
                    // Not retryable, so a failing store fails at once rather than after the retry wrapper's
                    // real-time delays.
                    if (storesFail) throw NonRetryableException("store 500")
                    val (namespace, data) = synchronized(stored) { stored.getValue(api) }
                    synchronized(stores) { stores += namespace to data }
                    // A keys message comes back under the hash it was stored under before, unless a test says
                    // otherwise.
                    val keysHash = retained.entries.firstOrNull { Base64.encodeBytes(it.value) == data }?.key
                    val hash = if (namespace == Namespaces.keys && keysHash != null) {
                        storedAs[keysHash] ?: keysHash
                    } else {
                        "stored"
                    }
                    StoreMessageResponse(hash = hash, timestamp = Instant.EPOCH)
                }
                is DeleteMessageApi -> {
                    synchronized(deletes) { deletes += synchronized(deleted) { deleted.getValue(api) } }
                    DeleteMessageApi.SuccessResponse(1, 1)
                }
                is RetrieveMessageApi -> {
                    val (namespace, lastHash) = synchronized(retrieves) { retrieves.getValue(api) }
                    val messages = if (namespace == Namespaces.keys && lastHash == "") {
                        synchronized(this) { backfillFetchCount++ }
                        (backfillAnswers[request.swarmNodeOverride!!] ?: { emptyList() })()
                    } else {
                        (pollAnswers[namespace] ?: { emptyList() })()
                    }
                    RetrieveMessageResponse(messages)
                }
                else -> error("unexpected request $api")
            }
        }

        coEvery { swarmDirectory.fetchSwarmCounted(groupId.hexString) } returns
                SwarmDirectory.FetchedSwarm(listOf(nodeA, nodeB, nodeC), unreadable = 0)
    }

    private fun recovery(): ExpiredConfigRecovery {
        val clock = mockk<SnodeClock>()
        every { clock.currentTimeMillis() } answers { now }
        val visible = mockk<AppVisibilityManager>()
        every { visible.isAppVisible } returns foreground
        return ExpiredConfigRecovery(
            restoreSource = ConfigRestoreSource(configFactory).also { it.groupNamespaces = Namespaces },
            clock = clock,
            appVisibilityManager = visible,
            swarmApiExecutor = swarmApiExecutor,
            storeMessageApiFactory = storeFactory,
            deleteMessageApiFactory = deleteFactory,
            retrieveMessageFactory = retrieveFactory,
            configFactory = configFactory,
            swarmDirectory = swarmDirectory,
            keysBackfillGiveUp = KeysBackfillGiveUp(prefs),
            pendingConfigRefetchStore = PendingConfigRefetchStore(prefs),
        ).also { it.keysNamespace = { Namespaces.keys } }
    }

    private fun poller(recovery: ExpiredConfigRecovery): GroupPoller {
        val selector = mockk<SwarmSnodeSelector>()
        coEvery { selector.selectSnode(groupId.hexString) } returns nodeA
        // Never visible and never online, so the poller's own loop never starts a routine poll.
        val offline = mockk<NetworkConnectivity>()
        every { offline.networkAvailable } returns MutableStateFlow(false)
        val hidden = mockk<AppVisibilityManager>()
        every { hidden.isAppVisible } returns MutableStateFlow(false)
        return GroupPoller(
            groupId = groupId,
            pollSemaphore = Semaphore(1),
            configFactoryProtocol = configFactory,
            lokiApiDatabase = cursors,
            clock = mockk(relaxed = true),
            groupRevokedMessageHandler = revokedMessageHandler,
            receivedMessageHashDatabase = mockk(relaxed = true),
            messageParser = mockk(relaxed = true),
            receivedMessageProcessor = receivedMessageProcessor,
            retrieveMessageFactory = retrieveFactory,
            alterTtlApiApiFactory = alterTtlFactory,
            swarmApiExecutor = swarmApiExecutor,
            swarmSnodeSelector = selector,
            groupAdminProofRefresher = mockk(relaxed = true),
            configTtlExtensionThrottle = ConfigTtlExtensionThrottle(throttleTime),
            expiredConfigRecovery = recovery,
            networkConnectivity = offline,
            appVisibilityManager = hidden,
        ).also { it.namespaces = Namespaces }
    }

    private fun node(name: String) = Snode("https://$name", 443, Snode.KeySet("ed-$name", "x-$name"))

    /**
     * Mocked rather than constructed: `Message.data` lazily decodes `dataB64` through `android.util.Base64`,
     * which is not available to a JVM unit test.
     */
    private fun message(hash: String, data: String = hash) = mockk<RetrieveMessageResponse.Message>().also {
        every { it.hash } returns hash
        every { it.data } returns data.toByteArray()
        every { it.timestamp } returns Instant.ofEpochMilli(1)
    }

    private object Namespaces : GroupNamespaces {
        override val keys = 12
        override val info = 13
        override val members = 14
        override val messages = 11
        override val revokedMessages = 16
        val all = listOf(keys, info, members, messages, revokedMessages)
    }
}
