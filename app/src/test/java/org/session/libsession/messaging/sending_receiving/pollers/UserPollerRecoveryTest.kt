package org.session.libsession.messaging.sending_receiving.pollers

import org.thoughtcrime.securesms.configs.KeysBackfillGiveUp
import org.thoughtcrime.securesms.configs.PendingConfigRefetchStore
import org.thoughtcrime.securesms.util.InMemoryPreferenceStorage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.thoughtcrime.securesms.database.ReceivedMessageHashDatabase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import network.loki.messenger.libsession_util.MutableConfig
import network.loki.messenger.libsession_util.util.Bytes
import network.loki.messenger.libsession_util.util.ConfigPush
import network.loki.messenger.libsession_util.util.KeyPair
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.session.libsession.database.StorageProtocol
import org.session.libsession.network.SnodeClock
import org.session.libsession.snode.model.RetrieveMessageResponse
import org.session.libsession.snode.model.StoreMessageResponse
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.UserConfigType
import org.session.libsession.utilities.UserConfigs
import org.session.libsignal.database.LastMessageHashEpoch
import org.session.libsignal.database.LastMessageHashResets
import org.session.libsignal.database.LokiAPIDatabaseProtocol
import org.session.libsignal.utilities.AccountId
import org.session.libsignal.utilities.IdPrefix
import org.session.libsignal.utilities.Snode
import org.thoughtcrime.securesms.api.snode.AlterTtlApi
import org.thoughtcrime.securesms.api.snode.ConfigExpiryReport
import org.thoughtcrime.securesms.api.snode.RetrieveMessageApi
import org.thoughtcrime.securesms.api.snode.StoreMessageApi
import org.thoughtcrime.securesms.api.swarm.SwarmApiExecutor
import org.thoughtcrime.securesms.api.swarm.SwarmApiRequest
import org.thoughtcrime.securesms.api.swarm.SwarmSnodeSelector
import org.thoughtcrime.securesms.configs.ConfigRestoreSource
import org.thoughtcrime.securesms.configs.ExpiredConfigRecovery
import org.thoughtcrime.securesms.configs.PendingRestore
import org.thoughtcrime.securesms.preferences.PreferenceStorage
import org.thoughtcrime.securesms.util.AppVisibilityManager
import org.thoughtcrime.securesms.util.MockLoggingRule
import org.thoughtcrime.securesms.util.NetworkConnectivity
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.TestTimeSource

/**
 * Whether a poll of the user's own swarm leaves this device level with it, driven through the real [Poller]
 * with the production [ExpiredConfigRecovery] behind it.
 *
 * The restore source is stubbed with the contacts restore it would build: its user restores resolve their
 * namespaces through `UserConfigType`, and this test replaces those only at the poller. The swarm, the
 * user configs and the merge are faked; each retrieve is answered per namespace.
 */
class UserPollerRecoveryTest {
    @get:Rule
    val loggingRule = MockLoggingRule()

    private val userId = AccountId(IdPrefix.STANDARD, ByteArray(32) { 5 })

    private var report: ConfigExpiryReport = ConfigExpiryReport.Checked(emptySet())
    private val answers = mutableMapOf<Int, List<RetrieveMessageResponse.Message>>()
    private var mergeTakesIn: (Int) -> Int = { it }
    private val stores = mutableListOf<Int>()
    /** Each retrieve the poll made, as its namespace and the cursor it fetched from. */
    private val fetches = mutableListOf<Pair<Int, String?>>()
    private val cursors = Cursors()
    private val seenHashes = mockk<ReceivedMessageHashDatabase>(relaxed = true)

    private val configFactory = mockk<ConfigFactoryProtocol>(relaxed = true)
    private val swarmApiExecutor = mockk<SwarmApiExecutor>()
    private lateinit var recovery: ExpiredConfigRecovery
    private lateinit var poller: Poller

    @Before
    fun setUp() {
        val config = mockk<MutableConfig>(relaxed = true)
        every { config.activeHashes() } returns listOf("contacts-1")
        val userConfigs = mockk<UserConfigs>()
        every { userConfigs.getConfig(any()) } returns config
        every { configFactory.dangerouslyAccessUserConfigs() } returns (userConfigs to {})
        every { configFactory.mergeUserConfigs(any(), any()) } answers { mergeTakesIn(secondArg<List<*>>().size) }

        val retrieves = HashMap<RetrieveMessageApi, Int>()
        val retrieveFactory = mockk<RetrieveMessageApi.Factory>()
        every { retrieveFactory.create(any(), any(), any(), any()) } answers {
            synchronized(fetches) { fetches += firstArg<Int>() to thirdArg<String?>() }
            mockk<RetrieveMessageApi>().also { synchronized(retrieves) { retrieves[it] = firstArg() } }
        }
        val storeFactory = mockk<StoreMessageApi.Factory>()
        val storedNamespace = HashMap<StoreMessageApi, Int>()
        every { storeFactory.create(any(), any(), any()) } answers {
            mockk<StoreMessageApi>().also { synchronized(storedNamespace) { storedNamespace[it] = thirdArg() } }
        }
        val alterTtlFactory = mockk<AlterTtlApi.Factory>()
        every { alterTtlFactory.create(any(), any(), any(), any()) } answers { mockk<AlterTtlApi>() }
        coEvery { swarmApiExecutor.send(any(), any()) } coAnswers {
            when (val api = secondArg<SwarmApiRequest<*>>().api) {
                is AlterTtlApi -> AlterTtlApi.Result(expiry = report)
                is StoreMessageApi -> {
                    synchronized(stores) { stores += synchronized(storedNamespace) { storedNamespace.getValue(api) } }
                    StoreMessageResponse(hash = "stored", timestamp = Instant.EPOCH)
                }
                is RetrieveMessageApi ->
                    RetrieveMessageResponse(answers[synchronized(retrieves) { retrieves.getValue(api) }].orEmpty())
                else -> error("unexpected request $api")
            }
        }

        val restoreSource = mockk<ConfigRestoreSource>()
        every { restoreSource.userConfigsToRestore(any()) } answers {
            if ("contacts-1" !in firstArg<Set<String>>()) emptyList() else listOf(
                PendingRestore(
                    label = "user config CONTACTS",
                    push = ConfigPush(listOf(Bytes("contacts-bytes".toByteArray())), 7L, emptyList()),
                    claimedHashes = setOf("contacts-1"),
                    namespace = { Namespaces.of(UserConfigType.CONTACTS) },
                )
            )
        }
        val clock = mockk<SnodeClock>()
        every { clock.currentTimeMillis() } returns 10_000_000L
        val visible = mockk<AppVisibilityManager>()
        every { visible.isAppVisible } returns MutableStateFlow(true)
        recovery = ExpiredConfigRecovery(
            restoreSource = restoreSource,
            clock = clock,
            appVisibilityManager = visible,
            swarmApiExecutor = swarmApiExecutor,
            storeMessageApiFactory = storeFactory,
            deleteMessageApiFactory = mockk(relaxed = true),
            retrieveMessageFactory = retrieveFactory,
            configFactory = configFactory,
            swarmDirectory = mockk(relaxed = true),
            keysBackfillGiveUp = KeysBackfillGiveUp(InMemoryPreferenceStorage()),
            pendingConfigRefetchStore = PendingConfigRefetchStore(InMemoryPreferenceStorage()),
        )

        val storage = mockk<StorageProtocol>(relaxed = true)
        every { storage.getUserPublicKey() } returns userId.hexString
        every { storage.getUserED25519KeyPair() } returns KeyPair(Bytes(ByteArray(32)), Bytes(ByteArray(64)))
        // Already migrated and already polled once, so the poll takes its ordinary path.
        val prefs = mockk<PreferenceStorage>()
        every { prefs.get<Boolean>(any()) } returns true
        val selector = mockk<SwarmSnodeSelector>()
        coEvery { selector.selectSnode(userId.hexString) } returns Snode("https://a", 443, Snode.KeySet("ed-a", "x-a"))
        // Never visible and never online, so the poller's own loop never starts a routine poll.
        val offline = mockk<NetworkConnectivity>()
        every { offline.networkAvailable } returns MutableStateFlow(false)
        val hidden = mockk<AppVisibilityManager>()
        every { hidden.isAppVisible } returns MutableStateFlow(false)

        poller = Poller(
            configFactory = configFactory,
            storage = storage,
            lokiApiDatabase = cursors,
            prefs = prefs,
            networkConnectivity = offline,
            snodeClock = clock,
            receivedMessageHashDatabase = seenHashes,
            processor = mockk(relaxed = true),
            messageParser = mockk(relaxed = true),
            retrieveMessageFactory = retrieveFactory,
            alterTtlApiFactory = alterTtlFactory,
            swarmApiExecutor = swarmApiExecutor,
            swarmSnodeSelector = selector,
            swarmDirectory = mockk(relaxed = true),
            snodeApiExecutor = mockk(relaxed = true),
            configTtlExtensionThrottle = ConfigTtlExtensionThrottle(TestTimeSource()),
            expiredConfigRecovery = recovery,
            appVisibilityManager = hidden,
        ).also { it.namespaces = Namespaces }
    }

    @After
    fun tearDown() {
        poller.cancel()
    }

    /** A poll that fetched no config is level, and re-stores what the swarm reports missing. */
    @Test
    fun `a user poll that fetched no config still re-stores what the swarm lost`() = runBlocking {
        report = ConfigExpiryReport.Checked(setOf("contacts-1"))

        poll()

        assertTrue(recovery.localStateIsLevelWithSwarm(userId.hexString))
        assertEquals(listOf(Namespaces.of(UserConfigType.CONTACTS)), stores)
    }

    /** A poll whose merge took in fewer messages than it fetched is not level, and does not re-store. */
    @Test
    fun `a user poll that took in only some of its config does not re-store`() = runBlocking {
        report = ConfigExpiryReport.Checked(setOf("contacts-1"))
        answers[Namespaces.of(UserConfigType.CONTACTS)] = listOf(message("c-2"), message("c-3"), message("c-4"))
        mergeTakesIn = { it - 1 }

        poll()

        assertFalse(recovery.localStateIsLevelWithSwarm(userId.hexString))
        assertEquals(emptyList(), stores)
    }

    /** A merge that throws is not level either, and the poll itself still completes. */
    @Test
    fun `a user poll whose merge throws is not level`() = runBlocking {
        report = ConfigExpiryReport.Checked(setOf("contacts-1"))
        answers[Namespaces.of(UserConfigType.CONTACTS)] = listOf(message("c-2"))
        mergeTakesIn = { throw IllegalStateException("libsession: bad config message") }

        poll()

        assertFalse(recovery.localStateIsLevelWithSwarm(userId.hexString))
        assertEquals(emptyList(), stores)
    }

    /**
     * A poll whose merge failed withdraws the user's swarm. The next poll resets the cursors and the seen
     * hashes of the config namespaces only, so it fetches every config message again and takes them in,
     * while the chat namespace keeps its place. It is level again.
     */
    @Test
    fun `after a failed merge the next user poll fetches the config from the start and is level`() = runBlocking {
        val configNamespaces = UserConfigType.entries.map(Namespaces::of)
        answers[Namespaces.of(UserConfigType.CONTACTS)] = listOf(message("c-2"), message("c-3"))
        answers[Namespaces.messages] = listOf(message("m-1"))
        mergeTakesIn = { it - 1 }
        poll()
        assertFalse(recovery.localStateIsLevelWithSwarm(userId.hexString))
        assertEquals(emptyList(), cursors.resets)

        mergeTakesIn = { it }
        synchronized(fetches) { fetches.clear() }
        poll()

        assertEquals(listOf(configNamespaces.toSet()), cursors.resets)
        verify(exactly = 1) {
            seenHashes.removeAllByPublicKeyAndNamespaces(userId.hexString, *configNamespaces.toIntArray())
        }
        assertEquals(listOf<String?>(null), fetches.filter { it.first in configNamespaces }.map { it.second }.distinct())
        assertEquals(listOf<String?>("m-1"), fetches.filter { it.first == Namespaces.messages }.map { it.second })
        assertTrue(recovery.localStateIsLevelWithSwarm(userId.hexString))
    }

    private suspend fun poll() = withTimeout(10_000) { poller.manualPollOnce() }

    /** The user's cursors per namespace, guarded by the production [LastMessageHashResets]. */
    private class Cursors(
        rest: LokiAPIDatabaseProtocol = mockk(relaxed = true),
    ) : LokiAPIDatabaseProtocol by rest {
        private val guard = LastMessageHashResets()
        private val cursors = HashMap<Int, String>()

        /** Each reset of some of the user's namespaces, as the namespaces it reset. */
        val resets = mutableListOf<Set<Int>>()

        override fun getLastMessageHashValue(snode: Snode, publicKey: String, namespace: Int): String? =
            synchronized(cursors) { cursors[namespace] }

        override fun lastMessageHashEpoch(): LastMessageHashEpoch = guard.epoch()

        override fun setLastMessageHashValue(
            snode: Snode,
            publicKey: String,
            newValue: String,
            namespace: Int,
            since: LastMessageHashEpoch,
        ): Boolean = guard.writeUnlessResetSince(publicKey, since) {
            synchronized(cursors) { cursors[namespace] = newValue }
        }

        override fun clearLastMessageHashesInNamespaces(publicKey: String, vararg namespaces: Int) =
            guard.reset(publicKey) {
                synchronized(cursors) { namespaces.forEach(cursors::remove) }
                resets += namespaces.toSet()
            }
    }

    /**
     * Mocked rather than constructed: `Message.data` lazily decodes `dataB64` through `android.util.Base64`,
     * which is not available to a JVM unit test.
     */
    private fun message(hash: String) = mockk<RetrieveMessageResponse.Message>().also {
        every { it.hash } returns hash
        every { it.data } returns hash.toByteArray()
        every { it.timestamp } returns Instant.ofEpochMilli(1)
    }

    private object Namespaces : UserNamespaces {
        override val messages = 0
        override fun of(type: UserConfigType) = when (type) {
            UserConfigType.USER_PROFILE -> 2
            UserConfigType.CONTACTS -> 3
            UserConfigType.CONVO_INFO_VOLATILE -> 4
            UserConfigType.USER_GROUPS -> 5
        }
    }
}
