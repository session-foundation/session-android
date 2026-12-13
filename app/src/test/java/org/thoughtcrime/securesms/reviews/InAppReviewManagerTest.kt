package org.thoughtcrime.securesms.reviews

import app.cash.turbine.test
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.plus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
import java.util.EnumSet

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(JUnit4::class)
class InAppReviewManagerTest {
    @get:Rule
    val mockLoggingRule = MockLoggingRule()

    @Test
    fun `should queue a request on each trigger`() = runTest {

        for (event in listOf(InAppReviewManager.Event.ThemeChanged,
            InAppReviewManager.Event.PathScreenVisited,
            InAppReviewManager.Event.DonateButtonClicked)) {
            val manager = createManager()

            manager.shouldRequestReview.test {
                assertFalse(awaitItem()) // Initially no request is queued

                manager.onEvent(event) // Send the event

                assertTrue(awaitItem()) // A request is queued after the event
            }
        }
    }

    @Test
    fun `every trigger counts for a state stored as updated by an older version`() = runTest {
        for (event in listOf(InAppReviewManager.Event.ThemeChanged,
            InAppReviewManager.Event.PathScreenVisited)) {
            val manager = createManager(initialState = """{"type":"waiting","appUpdated":true}""")

            manager.onEvent(event)

            assertTrue(manager.shouldRequestReview.first { it })
        }
    }

    @Test
    fun `a trigger and enough sent messages request the review flow`() = runTest {
        val storeReviewManager = mockStoreReviewManager()
        val manager = createManager(storeReviewManager = storeReviewManager)

        manager.onEvent(InAppReviewManager.Event.DonateButtonClicked)
        assertTrue(manager.shouldRequestReview.first { it })

        manager.requestReviewIfPending()

        verifyBlocking(storeReviewManager, times(1)) { requestReviewFlow() }
        manager.shouldRequestReview.first { !it } // The request is recorded as made
    }

    @Test
    fun `a trigger before enough sent messages requests nothing`() = runTest {
        val storeReviewManager = mockStoreReviewManager()
        val manager = createManager(
            hasSentEnoughMessages = false,
            storeReviewManager = storeReviewManager,
        )

        manager.onEvent(InAppReviewManager.Event.DonateButtonClicked)
        manager.onEvent(InAppReviewManager.Event.PathScreenVisited)
        manager.onEvent(InAppReviewManager.Event.ThemeChanged)
        runCurrent()

        assertFalse(manager.shouldRequestReview.value)

        manager.requestReviewIfPending()

        verifyBlocking(storeReviewManager, never()) { requestReviewFlow() }
    }

    @Test
    fun `a later trigger still counts once enough messages have been sent`() = runTest {
        var hasSentEnough = false
        val manager = createManager(hasSentEnoughMessages = { hasSentEnough })

        manager.onEvent(InAppReviewManager.Event.DonateButtonClicked)
        runCurrent()
        assertFalse(manager.shouldRequestReview.value)

        hasSentEnough = true
        manager.onEvent(InAppReviewManager.Event.DonateButtonClicked)

        assertTrue(manager.shouldRequestReview.first { it })
    }

    @Test
    fun `nothing is requested without a trigger`() = runTest {
        val storeReviewManager = mockStoreReviewManager()
        val manager = createManager(storeReviewManager = storeReviewManager)

        manager.requestReviewIfPending()

        verifyBlocking(storeReviewManager, never()) { requestReviewFlow() }
    }

    @Test
    fun `the review flow is requested at most once`() = runTest {
        val allEvents = EnumSet.allOf(InAppReviewManager.Event::class.java)
        val storeReviewManager = mockStoreReviewManager()
        val manager = createManager(storeReviewManager = storeReviewManager)

        manager.onEvent(InAppReviewManager.Event.DonateButtonClicked)
        manager.shouldRequestReview.first { it }
        manager.requestReviewIfPending()
        manager.shouldRequestReview.first { !it }

        for (triggerEvent in allEvents) {
            manager.onEvent(triggerEvent)
        }
        runCurrent()
        manager.requestReviewIfPending()

        assertFalse(manager.shouldRequestReview.value)
        verifyBlocking(storeReviewManager, times(1)) { requestReviewFlow() }
    }

    @Test
    fun `a failed request is not retried`() = runTest {
        val storeReviewManager = mock<StoreReviewManager> {
            on { supportsReviewFlow } doReturn true
            on { requestReviewFlow() } doThrow RuntimeException("No activity")
        }
        val manager = createManager(storeReviewManager = storeReviewManager)

        manager.onEvent(InAppReviewManager.Event.DonateButtonClicked)
        manager.shouldRequestReview.first { it }
        manager.requestReviewIfPending()

        manager.shouldRequestReview.first { !it }
    }

    @Test
    fun `a request put off by an older version is never made`() = runTest {
        val storeReviewManager = mockStoreReviewManager()
        val manager = createManager(
            storeReviewManager = storeReviewManager,
            initialState = """{"type":"dismissed_until","until":0}""",
        )

        manager.onEvent(InAppReviewManager.Event.DonateButtonClicked)
        runCurrent()
        manager.requestReviewIfPending()

        assertFalse(manager.shouldRequestReview.value)
        verifyBlocking(storeReviewManager, never()) { requestReviewFlow() }
    }

    @Test
    fun `a request queued by an older version waits for enough sent messages`() = runTest {
        val storeReviewManager = mockStoreReviewManager()
        var hasSentEnough = false
        val manager = createManager(
            hasSentEnoughMessages = { hasSentEnough },
            storeReviewManager = storeReviewManager,
            initialState = """{"type":"showing"}""",
        )

        manager.requestReviewIfPending()
        verifyBlocking(storeReviewManager, never()) { requestReviewFlow() }

        hasSentEnough = true
        manager.requestReviewIfPending()
        verifyBlocking(storeReviewManager, times(1)) { requestReviewFlow() }
    }

    @Test
    fun `should never request when in app flow is not supported`() = runTest {
        val allEvents = EnumSet.allOf(InAppReviewManager.Event::class.java)

        for (triggerEvent in allEvents) {
            val manager = createManager(supportInAppReviewFlow = false)
            manager.shouldRequestReview.test {
                assertFalse(awaitItem()) // Initially no request is queued

                manager.onEvent(triggerEvent) // Send the event
                expectNoEvents()
            }
        }
    }
}

/**
 * That an event survives being fired from a caller that does not stick around.
 *
 * This is the regression: a theme change emitted from a screen's own scope was lost if the user left the
 * screen immediately, because the channel was rendezvous and the send did not complete until the collector
 * received it. The prompt then never appeared — for anyone, not only a test.
 */
@RunWith(JUnit4::class)
class InAppReviewManagerEventDeliveryTest {
    @get:Rule
    val mockLoggingRule = MockLoggingRule()

    @Test
    fun `an event fired before the collector is ready is still delivered`() = runTest {
        val manager = createManager()

        // Deliberately no yield between construction and the event: the collector has not started, so this
        // is the moment a rendezvous channel had nowhere to put it. `first { it }` waits rather than
        // sampling, so a lost event fails by timing out instead of by reading a stale false.
        manager.onEvent(InAppReviewManager.Event.ThemeChanged)

        assertTrue(manager.shouldRequestReview.first { it })
    }

    @Test
    fun `onEvent needs no coroutine at the call site`() = runTest {
        // Compilation is half the assertion: onEvent must stay non-suspending, because every caller is a
        // screen and wrapping it in that screen's scope is what made the event losable.
        val manager = createManager()
        val fire: () -> Unit = { manager.onEvent(InAppReviewManager.Event.PathScreenVisited) }

        fire()

        assertTrue(manager.shouldRequestReview.first { it })
    }
}

fun TestScope.createManager(
    supportInAppReviewFlow: Boolean = true,
    hasSentEnoughMessages: Boolean = true,
    storeReviewManager: StoreReviewManager = mockStoreReviewManager(supportInAppReviewFlow),
    initialState: String? = null,
): InAppReviewManager = createManager(
    hasSentEnoughMessages = { hasSentEnoughMessages },
    storeReviewManager = storeReviewManager,
    initialState = initialState,
)

fun TestScope.createManager(
    hasSentEnoughMessages: () -> Boolean,
    storeReviewManager: StoreReviewManager = mockStoreReviewManager(),
    initialState: String? = null,
): InAppReviewManager {
    var reviewState: String? = initialState

    return InAppReviewManager(
        prefs = mock {
            on { inAppReviewState } doAnswer { reviewState }
            on { inAppReviewState = any() } doAnswer { reviewState = it.arguments[0] as? String }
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
        scope = backgroundScope,
    )
}

fun mockStoreReviewManager(supportsReviewFlow: Boolean = true): StoreReviewManager = mock {
    on { this.supportsReviewFlow } doReturn supportsReviewFlow
}
