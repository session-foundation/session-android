package org.session.libsession.messaging.sending_receiving.pollers

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.session.libsession.messaging.open_groups.OpenGroupApi
import org.session.libsession.messaging.open_groups.api.CommunityApi
import org.session.libsession.messaging.open_groups.api.CommunityApiExecutor
import org.session.libsession.messaging.open_groups.api.CommunityApiRequest
import org.session.libsession.messaging.open_groups.api.GetRoomDetailsApi
import org.session.libsession.messaging.open_groups.api.PollRoomApi
import org.session.libsession.utilities.Address
import org.session.libsignal.utilities.Log
import org.thoughtcrime.securesms.NoOpLogger
import org.thoughtcrime.securesms.api.ApiExecutorContext
import org.thoughtcrime.securesms.api.error.UnhandledStatusCodeException
import org.thoughtcrime.securesms.api.server.ServerApiResponse
import org.thoughtcrime.securesms.database.CommunityDatabase
import org.thoughtcrime.securesms.util.AppVisibilityManager
import org.thoughtcrime.securesms.util.NetworkConnectivity
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Whether one room's info poll asks for the room's details only when it is safe and necessary to.
 *
 * The details request is unsigned, so the server cannot refuse it for a banned account. Only the signed
 * poll applies a ban, so the details request must follow a successful poll and must not be sent at all
 * when the poll is refused.
 *
 * Driven through [OpenGroupPoller.pollRoomInfo], the function the poller calls for each room. The poll
 * loop itself is not: it reads its rooms from libsession's native library through `BaseCommunityInfo`,
 * which no JVM unit test can load.
 */
class OpenGroupPollerRoomInfoTest {

    private val server = "https://open.example.test"
    private val serverKey = "ab".repeat(32)
    private val room = "lobby"
    private val address = Address.Community(serverUrl = server, room = room)

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val pollApi: PollRoomApi = mock()
    private val detailsApi: GetRoomDetailsApi = mock()

    private val pollRoomInfoFactory: PollRoomApi.Factory = mock {
        on { create(any(), any()) } doReturn pollApi
    }
    private val getRoomDetailsFactory: GetRoomDetailsApi.Factory = mock {
        on { create(any()) } doReturn detailsApi
    }

    private val communityDatabase: CommunityDatabase = mock()

    private lateinit var poller: OpenGroupPoller

    @Before
    fun setUp() {
        Log.initialize(NoOpLogger)
    }

    @After
    fun tearDown() {
        if (::poller.isInitialized) poller.cancel()
    }

    @Test
    fun `a refused poll asks for no details and writes nothing`() = runTest {
        val executor = FakeCommunityApiExecutor { api ->
            if (api is PollRoomApi) throw UnhandledStatusCodeException(code = 403, origin = server)
            roomDetails(name = "Lobby")
        }
        poller = createPoller(executor)

        assertFailsWith<UnhandledStatusCodeException> {
            poller.pollRoomInfo(address, serverKey, infoUpdates = 0, haveRoomDetails = false)
        }

        // Positive control: the poll was sent, so the details request is absent because the poll was
        // refused rather than because nothing ran.
        assertEquals(listOf<CommunityApi<*>>(pollApi), executor.sent)
        verify(getRoomDetailsFactory, never()).create(any())
        verify(communityDatabase, never()).patchRoomInfo(any(), any())
    }

    @Test
    fun `a room with no stored name whose poll carries none is asked for its details after the poll`() = runTest {
        val executor = FakeCommunityApiExecutor { api ->
            if (api is PollRoomApi) pollResponse(name = null) else roomDetails(name = "Lobby")
        }
        poller = createPoller(executor)

        poller.pollRoomInfo(address, serverKey, infoUpdates = 0, haveRoomDetails = false)

        assertEquals(listOf<CommunityApi<*>>(pollApi, detailsApi), executor.sent)
        assertEquals("Lobby", writtenRoomInfo().details.name)
    }

    @Test
    fun `a room with a stored name is not asked for its details when the poll carries none`() = runTest {
        val executor = FakeCommunityApiExecutor { api ->
            if (api is PollRoomApi) pollResponse(name = null) else roomDetails(name = "Lobby")
        }
        poller = createPoller(executor)

        poller.pollRoomInfo(address, serverKey, infoUpdates = 4, haveRoomDetails = true)

        assertEquals(listOf<CommunityApi<*>>(pollApi), executor.sent)
        verify(pollRoomInfoFactory).create(room, 4)
        assertEquals(7, writtenRoomInfo().activeUsers)
    }

    @Test
    fun `a poll that carries a name is written without asking for details`() = runTest {
        val executor = FakeCommunityApiExecutor { api ->
            if (api is PollRoomApi) pollResponse(name = "Renamed lobby") else roomDetails(name = "Lobby")
        }
        poller = createPoller(executor)

        poller.pollRoomInfo(address, serverKey, infoUpdates = 0, haveRoomDetails = false)

        assertEquals(listOf<CommunityApi<*>>(pollApi), executor.sent)
        verify(getRoomDetailsFactory, never()).create(any())
        assertEquals("Renamed lobby", writtenRoomInfo().details.name)
    }

    /**
     * Returns the room info that was written for [address], decoded, and fails unless exactly one write
     * happened.
     */
    private fun writtenRoomInfo(): OpenGroupApi.RoomInfo {
        val captor = argumentCaptor<String>()
        verify(communityDatabase).patchRoomInfo(eq(address), captor.capture())
        return json.decodeFromString(captor.singleValue)
    }

    /**
     * Builds a poll response for the room. A null [name] leaves out the `details` key, which is how the
     * server answers when the room's metadata has not changed.
     */
    private fun pollResponse(name: String?): JsonObject = buildJsonObject {
        put("token", room)
        put("active_users", 7)
        put("read", true)
        if (name != null) {
            putJsonObject("details") {
                put("token", room)
                put("name", name)
            }
        }
    }

    private fun roomDetails(name: String) = OpenGroupApi.RoomInfoDetails(token = room, name = name)

    private fun createPoller(executor: CommunityApiExecutor): OpenGroupPoller {
        // The app is reported as not visible and offline so that the poller's own loop never starts a
        // routine poll while a test is calling it directly.
        val appVisibilityManager: AppVisibilityManager = mock {
            on { isAppVisible } doReturn MutableStateFlow(false)
        }
        val networkConnectivity: NetworkConnectivity = mock {
            on { networkAvailable } doReturn MutableStateFlow(false)
        }

        return OpenGroupPoller(
            storage = mock(),
            configFactory = mock(),
            trimThreadJobFactory = mock(),
            communityDatabase = communityDatabase,
            receivedMessageProcessor = mock(),
            communityApiExecutor = executor,
            getRoomMessagesFactory = mock(),
            getDirectMessageFactory = mock(),
            pollRoomInfoFactory = pollRoomInfoFactory,
            getRoomDetailsFactory = getRoomDetailsFactory,
            messageDataProvider = mock(),
            getCapsApi = mock(),
            networkConnectivity = networkConnectivity,
            appVisibilityManager = appVisibilityManager,
            json = json,
            jobQueue = mock(),
            server = server,
            pollerSemaphore = Semaphore(1),
        )
    }

    /**
     * A [CommunityApiExecutor] that records each API it is asked to send, in order, and answers it with
     * [respond].
     */
    private class FakeCommunityApiExecutor(
        private val respond: (CommunityApi<*>) -> Any,
    ) : CommunityApiExecutor {
        val sent = mutableListOf<CommunityApi<*>>()

        override suspend fun send(ctx: ApiExecutorContext, req: CommunityApiRequest<*>): ServerApiResponse {
            sent += req.api
            return respond(req.api)
        }
    }
}
