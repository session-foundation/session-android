package org.thoughtcrime.securesms.reviews

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.session.libsession.utilities.TextSecurePreferences
import org.session.libsignal.utilities.Log
import org.thoughtcrime.securesms.dependencies.ManagerScope
import org.thoughtcrime.securesms.onboarding.SentMessageThreshold
import java.util.EnumSet
import javax.inject.Inject
import javax.inject.Singleton

@OptIn(DelicateCoroutinesApi::class)
@Singleton
class InAppReviewManager @Inject constructor(
    private val prefs: TextSecurePreferences,
    private val json: Json,
    private val storeReviewManager: StoreReviewManager,
    private val sentMessageThreshold: SentMessageThreshold,
    @param:ManagerScope private val scope: CoroutineScope,
) {
    private val stateChangeNotification = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val eventsChannel: SendChannel<Event>

    /**
     * Whether a trigger has queued a request for the store's review prompt that has not been made yet.
     */
    val shouldRequestReview: StateFlow<Boolean> = stateChangeNotification
        .onStart { emit(Unit) }
        .map { prefs.reviewState == InAppReviewState.ReviewRequestPending }
        .stateIn(scope, SharingStarted.Eagerly, false)

    init {
        // UNLIMITED, not the default rendezvous. On a rendezvous channel `send` does not complete when
        // it is called — it suspends until this collector receives — so an event emitted from a screen's
        // scope is lost if that screen goes away in between. Buffering makes the handoff finish at the
        // call, which is what lets [onEvent] be non-suspending.
        val channel = Channel<Event>(capacity = Channel.UNLIMITED)
        eventsChannel = channel

        scope.launch {
            val startState = prefs.reviewState ?: if (storeReviewManager.supportsReviewFlow) {
                InAppReviewState.WaitingForTrigger
            } else {
                InAppReviewState.DismissedForever
            }

            channel.consumeAsFlow()
                .scan(startState) { state, event ->
                    Log.d(TAG, "Received event: $event, current state: $state")
                    when {
                        // Once the request has been made, or we have determined that we should not
                        // make it, no amount of events will change that.
                        state == InAppReviewState.DismissedForever || state is InAppReviewState.DismissedUntil -> state

                        state == InAppReviewState.ReviewRequestPending && event == Event.ReviewRequested -> {
                            InAppReviewState.DismissedForever
                        }

                        // A trigger only counts once the user has sent enough messages to be using the
                        // app rather than trying it out. One that comes earlier is ignored, and a later
                        // trigger can still queue the request.
                        state == InAppReviewState.WaitingForTrigger &&
                                event in TRIGGERS &&
                                hasSentEnoughMessages() -> {
                            InAppReviewState.ReviewRequestPending
                        }

                        else -> state
                    }
                }
                .distinctUntilChanged()
                .collectLatest {
                    prefs.reviewState = it
                    Log.d(TAG, "New review state is: $it")
                }
        }
    }

    private suspend fun hasSentEnoughMessages(): Boolean =
        withContext(Dispatchers.IO) { sentMessageThreshold.isReached() }

    /**
     * Requests the store's review prompt if a trigger has queued a request. Call it while the home
     * screen is in front, so the prompt does not open in the middle of the action that triggered it.
     *
     * The store does not say whether it showed the prompt, and it applies its own limits, so the
     * request is recorded as made as soon as it is sent. The sent message count is checked again here
     * because a request queued by an older version of the app did not wait for it.
     */
    suspend fun requestReviewIfPending() {
        if (prefs.reviewState != InAppReviewState.ReviewRequestPending) return
        if (!hasSentEnoughMessages()) return

        onEvent(Event.ReviewRequested)

        try {
            storeReviewManager.requestReviewFlow()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to request the review flow", e)
        }
    }

    /**
     * Record something the user did that might earn a review prompt.
     *
     * Deliberately NOT suspending, and deliberately not requiring a coroutine at the call site. Every
     * caller is a screen, and a screen's scope dies when the user leaves it — which is exactly when these
     * events happen. Changing the theme and pressing back immediately used to lose the event entirely,
     * because the emission had to outlive the screen that triggered it.
     *
     * The channel is UNLIMITED, so this hands off and returns rather than waiting for the collector.
     */
    fun onEvent(event: Event) {
        val result = eventsChannel.trySend(event)

        // Unreachable on an unlimited channel short of the manager being closed, but silence here would
        // look exactly like the bug this replaced: a trigger that simply never arrives.
        if (result.isFailure) {
            Log.w(TAG, "Dropped review event $event: ${result.exceptionOrNull()}")
        }
    }

    enum class Event {
        PathScreenVisited,
        DonateButtonClicked,
        ThemeChanged,
        ReviewRequested,
    }

    private var TextSecurePreferences.reviewState
        get() = prefs.inAppReviewState?.let {
            runCatching { json.decodeFromString<InAppReviewState>(it) }
                .onFailure { Log.w(TAG, "Failed to decode review state", it) }
                .getOrNull()
        }
        set(value) {
            prefs.inAppReviewState =
                value?.let { json.encodeToString(InAppReviewState.serializer(), it) }
            stateChangeNotification.tryEmit(Unit)
        }


    companion object {
        private const val TAG = "InAppReviewManager"

        private val TRIGGERS: Set<Event> =
            EnumSet.of(Event.PathScreenVisited, Event.DonateButtonClicked, Event.ThemeChanged)
    }
}