package org.thoughtcrime.securesms.reviews

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.plus
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verifyBlocking
import org.thoughtcrime.securesms.util.MockLoggingRule

@RunWith(JUnit4::class)
class InAppReviewManagerTest {
    @get:Rule
    val mockLoggingRule = MockLoggingRule()

    @Test
    fun `the review flow is requested once enough messages have been sent`() = runTest {
        val fixture = Fixture()

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, times(1)) { requestReviewFlow() }
        assertEquals(REQUESTED, fixture.storedState)
    }

    @Test
    fun `nothing is requested before enough messages have been sent`() = runTest {
        val fixture = Fixture(hasSentEnoughMessages = { false })

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, never()) { requestReviewFlow() }
        assertEquals(null, fixture.storedState)
    }

    @Test
    fun `the review flow is requested once enough messages have been sent later`() = runTest {
        var hasSentEnough = false
        val fixture = Fixture(hasSentEnoughMessages = { hasSentEnough })

        fixture.manager.requestReviewIfDue()
        hasSentEnough = true
        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, times(1)) { requestReviewFlow() }
    }

    @Test
    fun `the review flow is requested at most once`() = runTest {
        val fixture = Fixture()

        repeat(3) { fixture.manager.requestReviewIfDue() }

        verifyBlocking(fixture.storeReviewManager, times(1)) { requestReviewFlow() }
    }

    @Test
    fun `calls at the same time request the review flow once`() = runTest {
        val fixture = Fixture()

        List(3) { async { fixture.manager.requestReviewIfDue() } }.awaitAll()

        verifyBlocking(fixture.storeReviewManager, times(1)) { requestReviewFlow() }
    }

    @Test
    fun `a failed request is not retried`() = runTest {
        val storeReviewManager = mock<StoreReviewManager> {
            on { supportsReviewFlow } doReturn true
            onBlocking { requestReviewFlow() } doThrow RuntimeException("No activity")
        }
        val fixture = Fixture(storeReviewManager = storeReviewManager)

        fixture.manager.requestReviewIfDue()
        fixture.manager.requestReviewIfDue()

        verifyBlocking(storeReviewManager, times(1)) { requestReviewFlow() }
        assertEquals(REQUESTED, fixture.storedState)
    }

    @Test
    fun `nothing is requested when the store has no review flow`() = runTest {
        val fixture = Fixture(storeReviewManager = mockStoreReviewManager(supportsReviewFlow = false))

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, never()) { requestReviewFlow() }
        assertEquals(null, fixture.storedState)
    }

    @Test
    fun `a request made by an older version is not made again`() = runTest {
        val fixture = Fixture(initialState = REQUESTED)

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, never()) { requestReviewFlow() }
    }

    @Test
    fun `a request put off by an older version is never made`() = runTest {
        val fixture = Fixture(initialState = """{"type":"dismissed_until","until":0}""")

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, never()) { requestReviewFlow() }
    }

    @Test
    fun `a state stored as waiting by an older version still gets the request`() = runTest {
        for (initialState in listOf("""{"type":"waiting"}""", """{"type":"waiting","appUpdated":true}""")) {
            val fixture = Fixture(initialState = initialState)

            fixture.manager.requestReviewIfDue()

            verifyBlocking(fixture.storeReviewManager, times(1)) { requestReviewFlow() }
        }
    }

    @Test
    fun `a request queued by an older version still waits for enough sent messages`() = runTest {
        var hasSentEnough = false
        val fixture = Fixture(
            hasSentEnoughMessages = { hasSentEnough },
            initialState = """{"type":"showing"}""",
        )

        fixture.manager.requestReviewIfDue()
        verifyBlocking(fixture.storeReviewManager, never()) { requestReviewFlow() }

        hasSentEnough = true
        fixture.manager.requestReviewIfDue()
        verifyBlocking(fixture.storeReviewManager, times(1)) { requestReviewFlow() }
    }

    @Test
    fun `a state that cannot be decoded is treated as not requested`() = runTest {
        val fixture = Fixture(initialState = """{"type":"unknown"}""")

        fixture.manager.requestReviewIfDue()

        verifyBlocking(fixture.storeReviewManager, times(1)) { requestReviewFlow() }
    }

    private class Fixture(
        hasSentEnoughMessages: () -> Boolean = { true },
        val storeReviewManager: StoreReviewManager = mockStoreReviewManager(),
        initialState: String? = null,
    ) {
        var storedState: String? = initialState
            private set

        val manager = InAppReviewManager(
            prefs = mock {
                on { inAppReviewState } doAnswer { storedState }
                on { inAppReviewState = any() } doAnswer { storedState = it.arguments[0] as? String }
            },
            // Matches the app's Json, which ignores keys a stored state no longer has.
            json = Json {
                ignoreUnknownKeys = true
                serializersModule += ReviewsSerializerModule().provideReviewsSerializersModule()
            },
            storeReviewManager = storeReviewManager,
            sentMessageThreshold = mock {
                on { isReached() } doAnswer { hasSentEnoughMessages() }
            },
        )
    }

    private companion object {
        const val REQUESTED = """{"type":"dismissed_forever"}"""
    }
}

fun mockStoreReviewManager(supportsReviewFlow: Boolean = true): StoreReviewManager = mock {
    on { this.supportsReviewFlow } doReturn supportsReviewFlow
}
