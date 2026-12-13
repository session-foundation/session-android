package org.thoughtcrime.securesms.configs

import org.thoughtcrime.securesms.util.InMemoryPreferenceStorage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import org.session.libsession.utilities.UserConfigs
import org.session.libsession.utilities.ConfigFactoryProtocol
import io.mockk.verify
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import network.loki.messenger.libsession_util.util.Bytes
import network.loki.messenger.libsession_util.util.ConfigPush
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.session.libsession.network.SnodeClock
import org.session.libsession.snode.SwarmAuth
import org.session.libsession.snode.model.StoreMessageResponse
import org.session.libsignal.utilities.AccountId
import org.session.libsignal.utilities.IdPrefix
import org.thoughtcrime.securesms.api.error.UnhandledStatusCodeException
import org.thoughtcrime.securesms.api.snode.ConfigExpiryReport
import org.thoughtcrime.securesms.api.snode.DeleteMessageApi
import org.thoughtcrime.securesms.api.snode.SnodeExpiryState
import org.thoughtcrime.securesms.api.snode.detectMissingConfigHashes
import org.thoughtcrime.securesms.api.snode.StoreMessageApi
import org.thoughtcrime.securesms.api.swarm.SwarmApiExecutor
import org.thoughtcrime.securesms.api.swarm.SwarmApiRequest
import org.thoughtcrime.securesms.util.AppVisibilityManager
import org.thoughtcrime.securesms.util.MockLoggingRule
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The session-scoped guards around the recovery action: being level with the swarm, and the retry bar and
 * backoff.
 *
 * The other cases live where the logic they exercise does: reading the expire response in
 * [org.thoughtcrime.securesms.api.snode.ConfigExpiryDetectionTest], and the per-config eligibility rules
 * in [ConfigRestoreSourceTest].
 */
class ExpiredConfigRecoveryTest {
    @get:Rule
    val loggingRule = MockLoggingRule()

    private val h2 = "hash-two"
    private val userId = AccountId(IdPrefix.STANDARD, ByteArray(32) { 1 })
    private val groupId = AccountId(IdPrefix.GROUP, ByteArray(32) { 2 })

    private lateinit var restoreSource: ConfigRestoreSource
    private lateinit var appVisibilityManager: AppVisibilityManager
    private lateinit var swarmApiExecutor: SwarmApiExecutor
    private lateinit var deleteMessageApiFactory: DeleteMessageApi.Factory
    private lateinit var recovery: ExpiredConfigRecovery

    /** Store requests issued, so [assertRecoveryStillReachable] can assert an *increase*. */
    private val storeCalls = AtomicInteger(0)

    /** Mutable so a test can background the app and then restore it for the positive control. */
    private val appVisible = MutableStateFlow(true)

    /** Controllable so the retry backoff can be advanced past. */
    private var now = 0L
    private lateinit var clock: SnodeClock

    @Before
    fun setUp() {
        restoreSource = mockk()
        appVisibilityManager = mockk()
        swarmApiExecutor = mockk()
        deleteMessageApiFactory = mockk(relaxed = true)

        storeCalls.set(0)
        appVisible.value = true
        now = 0L
        clock = mockk<SnodeClock>()
        every { clock.currentTimeMillis() } answers { now }
        every { appVisibilityManager.isAppVisible } returns appVisible
        coEvery { swarmApiExecutor.send(any(), any()) } answers {
            when (secondArg<SwarmApiRequest<*>>().api) {
                is DeleteMessageApi -> DeleteMessageApi.SuccessResponse(1, 1)
                else -> {
                    storeCalls.incrementAndGet()
                    StoreMessageResponse(hash = h2, timestamp = Instant.EPOCH)
                }
            }
        }

        givenRestorable(claimedHashes = setOf(h2), messageCount = 1)

        recovery = newRecovery()
    }

    /** What a restart keeps: only the preferences, shared by every recovery this builds. */
    private val prefs = InMemoryPreferenceStorage()

    private fun newRecovery(configFactory: ConfigFactoryProtocol = mockk(relaxed = true)) = ExpiredConfigRecovery(
        restoreSource = restoreSource,
        clock = clock,
        appVisibilityManager = appVisibilityManager,
        swarmApiExecutor = swarmApiExecutor,
        storeMessageApiFactory = mockk<StoreMessageApi.Factory>(relaxed = true),
        deleteMessageApiFactory = deleteMessageApiFactory,
        retrieveMessageFactory = mockk(relaxed = true),
        configFactory = configFactory,
        swarmDirectory = mockk(relaxed = true),
        keysBackfillGiveUp = KeysBackfillGiveUp(InMemoryPreferenceStorage()),
        pendingConfigRefetchStore = PendingConfigRefetchStore(prefs),
    )

    @Test
    fun `a missing hash on a merged swarm is put back`() = runTest {
        markLevel(userId.hexString)

        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))

        assertStoreCount(1)
    }

    @Test
    fun `recovery must not run before any successful poll of the swarm`() = runTest {
        // No successful poll at all — which is a different thing from "polled but merged nothing", which
        // the test below covers. Detection still happened; we just must not act on it, because re-storing
        // while the swarm holds config we haven't taken in can put back state that has since been
        // deliberately changed.
        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))

        assertStoreCount(0)
        assertRecoveryStillReachable()
    }

    @Test
    fun `a successful poll of a different swarm does not unlock this one`() = runTest {
        markLevel(AccountId(IdPrefix.GROUP, ByteArray(32) { 9 }).hexString)

        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))

        assertStoreCount(0)
        assertRecoveryStillReachable()
    }

    /**
     * A successful poll that returned no config messages must still permit recovery, and this
     * is the most consequential assertion in the file.
     *
     * The intuitive reading of the guard is "wait until a merge has happened". That reading makes the
     * whole feature a no-op for precisely the devices it was built for: a device whose configs have
     * expired gets nothing back when it polls, so there is nothing to merge, so it would never recover —
     * while every device whose configs were fine would. And it fails *silently*: detection runs, the
     * guard declines, nothing happens, no error is raised, and a suite that hands the recovery a merge
     * in its setup stays green throughout.
     *
     * Asserting that recovery is skipped here would be encoding that bug, not testing for it.
     */
    @Test
    fun `a successful poll that merged nothing still permits recovery`() = runTest {
        markLevel(userId.hexString, merged = false)

        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))

        assertStoreCount(1)
    }

    /**
     * Not applicable on this client by construction, so this documents the hazard rather than testing
     * it. Read the reason before treating it as coverage.
     *
     * The hazard is a client where a failed poll and an empty poll arrive as the *same value* (an empty
     * array), so that keying off "result is empty" silently treats "nothing answered" as "we're level".
     * There, only a test like this one discriminates; the merged-nothing test passes under the wrong
     * implementation.
     *
     * That trap cannot occur here, and the reason is structural rather than tested: a failed retrieve
     * throws (`AutoRetryApiExecutor` rethrows once retries are exhausted; `AbstractSnodeApi` throws on
     * any non-2xx), so failure is an *exception* and empty is an *empty list* — different types, and the
     * poller never reaches [ExpiredConfigRecovery.markLocalStateLevelWithSwarm] on the failing path. This
     * client also polls a single snode per request, so there is no aggregate-of-many-snodes step in
     * which failures could be flattened into emptiness at all.
     *
     * So the assertion below exercises no code the no-successful-poll test doesn't already cover, and
     * counting it as coverage would inflate it.
     * The thing that actually protects this property is the type distinction above; keep it that way.
     */
    @Test
    fun `a poll that answered nothing must not permit recovery`() = runTest {
        // Deliberately no markLocalStateLevelWithSwarm call: that is what a failed poll looks like here,
        // because the poller throws before reaching it.
        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))

        assertStoreCount(0)
        assertRecoveryStillReachable()
    }

    /**
     * A swarm withdrawn by an incomplete merge is not recovered.
     *
     * This is the store's reaction to the withdrawal. Whether a poll's merge withdraws it is decided by
     * mergeGroupConfigs, and that decision is tested in [org.thoughtcrime.securesms.groups.GroupConfigMergeTest].
     *
     * The tolerance itself is correct: a config message that won't parse or verify is skipped and the
     * rest are merged. What's wrong is reading that silence as "everything landed" — 2-of-3 merging is
     * indistinguishable from 3-of-3 unless the count is compared.
     */
    @Test
    fun `a swarm withdrawn by an incomplete merge is not recovered`() = runTest {
        // Level first, so that the refusal below is the withdrawal's doing and not a swarm never marked.
        markLevel(userId.hexString)
        recovery.recordConfigMerge(
            swarmPubKeyHex = userId.hexString,
            pollToken = recovery.beginPoll(userId.hexString),
            tookEverythingIn = false,
            refetchedFromStart = false,
            mergedConfigMessagesForDiagnosticsOnly = true,
        )

        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))

        assertStoreCount(0)
        assertRecoveryStillReachable()
    }

    /**
     * The part that matters most and the one a per-poll check misses: the withdrawal has to outlast a clean
     * poll that did not fetch the config from the start. Like the test above, this pins the store's
     * reaction; the merge decision that triggers the withdrawal is tested in GroupConfigMergeTest.
     *
     * A message we couldn't merge is never offered again — the dedup table marks a hash as seen before
     * the merge is attempted, and the poller's `lastHash` advances on a successful *fetch* — so the very
     * next poll comes back completely clean while local state is still missing what that message
     * carried. A guard that only looks at the current poll therefore self-heals into the wrong answer
     * one poll later, which is worse than failing outright because nothing ever looks wrong again.
     */
    @Test
    fun `a later clean poll must not undo an earlier incomplete merge`() = runTest {
        recovery.recordConfigMerge(
            swarmPubKeyHex = userId.hexString,
            pollToken = recovery.beginPoll(userId.hexString),
            tookEverythingIn = false,
            refetchedFromStart = false,
            mergedConfigMessagesForDiagnosticsOnly = true,
        )

        // The next poll fetches nothing at all and looks perfectly healthy.
        markLevel(userId.hexString, merged = false)
        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))

        assertStoreCount(0)
        assertRecoveryStillReachable()
    }

    /**
     * After a failed merge the next poll fetches the config from the start. Each such fetch that fails
     * again doubles the wait before the next, up to a cap, and the retries do not stop at the cap.
     */
    @Test
    fun `fetches from the start that keep failing wait a doubling delay, capped`() {
        val swarm = userId.hexString
        fun failedMerge(refetchedFromStart: Boolean) = recovery.recordConfigMerge(
            swarmPubKeyHex = swarm,
            pollToken = recovery.beginPoll(swarm),
            tookEverythingIn = false,
            refetchedFromStart = refetchedFromStart,
            mergedConfigMessagesForDiagnosticsOnly = true,
        )

        assertFalse(recovery.refetchConfigFromStartIsDue(swarm))
        failedMerge(refetchedFromStart = false)
        assertTrue(recovery.refetchConfigFromStartIsDue(swarm))

        val waits = generateSequence(1.minutes.inWholeMilliseconds) { minOf(it * 2, 60.minutes.inWholeMilliseconds) }
        for (wait in waits.take(9)) {
            failedMerge(refetchedFromStart = true)
            now += wait - 1
            assertFalse(recovery.refetchConfigFromStartIsDue(swarm))
            now += 1
            assertTrue(recovery.refetchConfigFromStartIsDue(swarm))
        }
    }

    /** A fetch from the start that takes everything in ends the re-fetching and makes the swarm level. */
    @Test
    fun `a fetch from the start that takes everything in makes the swarm level`() {
        val swarm = userId.hexString
        recovery.markMergeIncompleteForSwarm(swarm)

        recovery.recordConfigMerge(
            swarmPubKeyHex = swarm,
            pollToken = recovery.beginPoll(swarm),
            tookEverythingIn = true,
            refetchedFromStart = true,
            mergedConfigMessagesForDiagnosticsOnly = true,
        )

        assertTrue(recovery.localStateIsLevelWithSwarm(swarm))
        assertFalse(recovery.refetchConfigFromStartIsDue(swarm))
    }

    /**
     * A restart leaves the cursors past the message that failed, so it must not forget the withdrawal. After
     * one, an ordinary clean poll still does not make the swarm level, the re-fetch is due at once, and the
     * count of failed re-fetches carries on: one more failure waits twice the first wait.
     */
    @Test
    fun `a restart keeps the swarm withdrawn and its re-fetch due`() {
        val swarm = userId.hexString
        fun ExpiredConfigRecovery.merge(tookEverythingIn: Boolean, refetchedFromStart: Boolean) = recordConfigMerge(
            swarmPubKeyHex = swarm,
            pollToken = beginPoll(swarm),
            tookEverythingIn = tookEverythingIn,
            refetchedFromStart = refetchedFromStart,
            mergedConfigMessagesForDiagnosticsOnly = true,
        )
        recovery.merge(tookEverythingIn = false, refetchedFromStart = false)
        recovery.merge(tookEverythingIn = false, refetchedFromStart = true)

        val restarted = newRecovery()
        restarted.merge(tookEverythingIn = true, refetchedFromStart = false)
        assertFalse(restarted.localStateIsLevelWithSwarm(swarm))
        assertTrue(restarted.refetchConfigFromStartIsDue(swarm))

        restarted.merge(tookEverythingIn = false, refetchedFromStart = true)
        now += 2.minutes.inWholeMilliseconds - 1
        assertFalse(restarted.refetchConfigFromStartIsDue(swarm))
        now += 1
        assertTrue(restarted.refetchConfigFromStartIsDue(swarm))

        restarted.merge(tookEverythingIn = true, refetchedFromStart = true)
        assertTrue(restarted.localStateIsLevelWithSwarm(swarm))
        assertFalse(newRecovery().refetchConfigFromStartIsDue(swarm))
    }

    /** A group this device no longer holds keeps no pending re-fetch past a restart; the user's swarm does. */
    @Test
    fun `a pending re-fetch for a group no longer held is dropped after a restart`() {
        recovery.markMergeIncompleteForSwarm(groupId.hexString)
        recovery.markMergeIncompleteForSwarm(userId.hexString)

        val userConfigs = mockk<UserConfigs>(relaxed = true)
        every { userConfigs.userGroups.getClosedGroup(any()) } returns null
        val noGroups = mockk<ConfigFactoryProtocol>(relaxed = true)
        every { noGroups.dangerouslyAccessUserConfigs() } returns (userConfigs to {})
        val restarted = newRecovery(configFactory = noGroups)

        assertFalse(restarted.refetchConfigFromStartIsDue(groupId.hexString))
        assertTrue(restarted.refetchConfigFromStartIsDue(userId.hexString))
        assertEquals(setOf(userId.hexString), PendingConfigRefetchStore(prefs).load().keys)
    }

    /**
     * And a swarm withdrawn this way doesn't take unrelated swarms down with it.
     */
    @Test
    fun `withdrawing one swarm leaves others recoverable`() = runTest {
        recovery.markMergeIncompleteForSwarm(
            AccountId(IdPrefix.GROUP, ByteArray(32) { 9 }).hexString
        )
        markLevel(userId.hexString)

        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))

        assertStoreCount(1)
    }


    /**
     * ...but the retrying is rate-limited, or releasing the claims would reintroduce the storm.
     *
     * Deliberately a backoff and not a cap on attempts. A cap would exclude a device whose stores keep
     * failing for the rest of the session — which is the same population the feature exists to repair, so
     * a transient network failure would cost a device its recovery entirely. See the next test.
     */
    @Test
    fun `retries after failure are rate-limited, not counted`() = runTest {
        coEvery { swarmApiExecutor.send(any(), any()) } throws RuntimeException("store rejected")
        markLevel(userId.hexString)

        repeat(10) {
            recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))
        }

        // One round's worth, however many polls report it missing inside the backoff window.
        assertStoreCount(ATTEMPTS_PER_STORE)
    }

    /**
     * A store that failed transiently MUST be retried; only a store that succeeded bars the
     * hash for the session.
     *
     * Read as a pair with the put-back-once test, which alone passes on a barred-on-attempt
     * implementation. Barring on attempt buys none of the anti-storm
     * property and silently excludes any device whose one attempt hit a blip — on a feature that exists
     * for devices something has already gone wrong for.
     */
    @Test
    fun `a transiently failed store is retried once the backoff elapses`() = runTest {
        coEvery { swarmApiExecutor.send(any(), any()) } throws RuntimeException("transient")
        markLevel(userId.hexString)

        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))
        assertStoreCount(ATTEMPTS_PER_STORE)

        // The blip passes, and so does the backoff window.
        coEvery { swarmApiExecutor.send(any(), any()) } answers {
            storeCalls.incrementAndGet()
            StoreMessageResponse(hash = h2, timestamp = Instant.EPOCH)
        }
        now += 61_000L

        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))

        assertStoreCount(ATTEMPTS_PER_STORE + 1)
    }

    /**
     * A round needing more than the server's sub-request limit must be chunked, and all of it
     * must land.
     *
     * The server rejects an oversized batch *whole* rather than truncating it, and it surfaces as a request
     * failure rather than a size error — so it reads as a network problem and gets retried into the same
     * wall. One config can split into ~66 parts (`MAX_MULTIPART_SIZE / MAX_MESSAGE_SIZE`), each its own
     * store, so a single large config is already three times over.
     *
     * And it is the worst instance of this feature's recurring trap — a limit that excludes the very
     * population the repair exists for: **the accounts with the largest configs have the most to lose and
     * are exactly the ones whose recovery would be rejected wholesale.**
     *
     * Asserts the boundary, not eventual success — the fixture is 25 parts plus a delete, so it
     * genuinely crosses 20, and the assertion is on the observed chunk sizes. A test that only checked
     * "everything eventually stored" would pass on an implementation that got lucky with a small fixture.
     */
    @Test
    fun `a round exceeding the batch limit is chunked and all of it lands`() = runTest {
        val parts = (1..25).map { "P$it" }
        every { restoreSource.userConfigsToRestore(any()) } returns listOf(
            PendingRestore(
                label = "user config CONTACTS",
                push = ConfigPush(
                    messages = parts.map { Bytes(it.toByteArray()) },
                    seqNo = 7L,
                    obsoleteHashes = listOf("old-1"),
                ),
                claimedHashes = parts.toSet(),
                namespace = { CONTACTS_NAMESPACE },
            )
        )

        // Measure peak concurrency, which is what the batch window actually sees. The mock SUSPENDS, so a
        // chunk's requests are genuinely in flight together and the peak is the chunk size; a synchronous
        // mock would complete each call before the next began and report a peak of 1 whatever the
        // implementation did.
        var inFlight = 0
        var peakInFlight = 0
        coEvery { swarmApiExecutor.send(any(), any()) } coAnswers {
            inFlight++
            peakInFlight = maxOf(peakInFlight, inFlight)
            delay(1)
            inFlight--
            when (secondArg<SwarmApiRequest<*>>().api) {
                // Must keep setUp's delete branch: returning a store response for a delete throws a cast
                // error, which the retry wrapper then repeats — inflating the count by 4 and looking like
                // a chunking bug rather than a fixture one.
                is DeleteMessageApi -> DeleteMessageApi.SuccessResponse(1, 1)
                else -> {
                    storeCalls.incrementAndGet()
                    StoreMessageResponse(hash = h2, timestamp = Instant.EPOCH)
                }
            }
        }

        markLevel(userId.hexString)
        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf("P1")))

        // All 25 stores plus the delete went out...
        coVerify(exactly = 26) { swarmApiExecutor.send(any(), any()) }
        // ...in chunks that never exceeded the limit...
        assertTrue(peakInFlight <= 20, "a chunk exceeded the limit: peak was $peakInFlight")
        // ...and the peak proves a chunk was genuinely observed. Without this the assertion above passes
        // on a fully sequential implementation, which would report a peak of 1 and prove nothing about
        // the boundary — the degenerate case this test exists to rule out.
        assertTrue(peakInFlight > 1, "no chunk was observed at all: peak was $peakInFlight")
    }

    /**
     * The bar on a successfully re-stored hash must be time-bounded, not session-scoped.
     *
     * The bar exists to stop a hash reported missing again before its store has reached every node from
     * costing a second store. "Never again this session" is unbounded in time, and a session can
     * outlive the 30-day config TTL (a backgrounded mobile client, or desktop, which runs for weeks by
     * design). In that window a hash we successfully put back can expire a *second* time, and a
     * session-scoped bar blocks the recovery that should put it back — excluding long-lived sessions, which
     * is exactly where configs expire.
     *
     * Driven by advancing the clock, never by rebuilding the recovery instance. A fresh instance
     * clears in-memory state, so a restart-driven version of this test passes on the session-scoped
     * implementation too — it would be measuring construction rather than expiry. A session-scoped
     * implementation passes the other retry tests and fails only this.
     */
    @Test
    fun `a successfully re-stored hash is barred for a bounded time, not the session`() = runTest {
        markLevel(userId.hexString)

        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))
        assertStoreCount(1)

        // Still barred a few minutes later — the anti-storm property has to survive a burst of polls.
        now += 5.minutes.inWholeMilliseconds
        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))
        assertStoreCount(1)

        // Past the bar, the same hash reported missing again is a genuine second expiry: re-store it.
        now += 1.hours.inWholeMilliseconds
        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))

        assertStoreCount(2)
    }

    /**
     * "stored" must mean every *sub-response's own* code was 2xx, not merely that the outer call
     * returned. A batch returns 200 while its sub-requests carry their own codes, so a client that discards
     * the response bars every hash for the session having written nothing — and the bar's bookkeeping looks
     * perfectly correct while the semantics are wrong.
     *
     * Here each message is its own `execute()`, and a sub-request whose own status is non-2xx throws, as the
     * [UnhandledStatusCodeException] `SnodeApiErrorManager` produces for a status it doesn't handle. So a
     * multipart config with one bad part stays retryable in full. This test drives that: part 2 of 3 fails.
     */
    @Test
    fun `one failed part of a multipart store leaves the whole config retryable`() = runTest {
        givenRestorable(claimedHashes = setOf("P1", "P2", "P3"), messageCount = 3)
        // One part stores, the rest fail permanently — including through the retry wrapper, which is what
        // makes this a genuine partial store rather than a transient blip that retries into success. Keyed
        // on a count of successes rather than of calls, so it doesn't depend on which part runs first.
        var stored = 0
        coEvery { swarmApiExecutor.send(any(), any()) } answers {
            if (stored >= 1) throw UnhandledStatusCodeException(code = 500, origin = "Snode https://a")
            stored++
            storeCalls.incrementAndGet()
            StoreMessageResponse(hash = h2, timestamp = Instant.EPOCH)
        }
        markLevel(userId.hexString)

        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf("P2")))

        // The round failed, so nothing is barred — including the parts that did store.
        coEvery { swarmApiExecutor.send(any(), any()) } answers {
            storeCalls.incrementAndGet()
            StoreMessageResponse(hash = h2, timestamp = Instant.EPOCH)
        }
        now += 61_000L
        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf("P2")))

        // All three parts re-stored on the retry, not just the one that failed.
        verify(exactly = 2) { restoreSource.userConfigsToRestore(any()) }
    }

    /**
     * The wait doubles per consecutive failed round. A flat-rate implementation passes the
     * retried-once-the-backoff-elapses test and fails only this.
     */
    @Test
    fun `the second wait is 120s, not 60`() = runTest {
        coEvery { swarmApiExecutor.send(any(), any()) } throws RuntimeException("still failing")
        markLevel(userId.hexString)

        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))
        assertStoreCount(ATTEMPTS_PER_STORE)

        // 61s clears the first 60s window: a second round runs and also fails.
        now += 61_000L
        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))
        assertStoreCount(2 * ATTEMPTS_PER_STORE)

        // Another 61s is NOT enough now — the window has doubled to 120s.
        now += 61_000L
        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))
        assertStoreCount(2 * ATTEMPTS_PER_STORE)

        // ...but 121s from the second failure is.
        now += 61_000L
        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))
        assertStoreCount(3 * ATTEMPTS_PER_STORE)
    }

    /**
     * Retry never stops. The ceiling bounds the *interval*, never the number of attempts: a cap on
     * attempts is the population-exclusion shape this feature has already produced twice, and it would
     * exclude exactly the swarms most in need of repair.
     */
    @Test
    fun `retrying never stops, however long the session fails`() = runTest {
        coEvery { swarmApiExecutor.send(any(), any()) } throws RuntimeException("permanently failing")
        markLevel(userId.hexString)

        // Twenty hours of a persistently failing swarm, stepping past each (growing) window.
        // Counted via the gather rather than via storeCalls, which only counts stores that SUCCEED — a
        // detail that made the first version of this test read 0 rounds against a working implementation.
        repeat(40) {
            now += 31.minutes.inWholeMilliseconds
            recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))
        }

        // Every single step past the ceiling produced a round — nothing ever gave up.
        verify(exactly = 40) { restoreSource.userConfigsToRestore(any()) }
    }

    /**
     * A hash reported missing again, by a concurrent poll or before its store has reached every node, must
     * cost one store, not one per report.
     *
     * This test does not advance the clock, so it cannot tell a session-scoped bar from a
     * time-bounded one — both pass it. Hence "while the bar holds" in the name rather than a bare "once":
     * the unqualified claim would be a property no assertion here checks. The barred-for-a-bounded-time
     * test is the only one that separates them.
     */
    @Test
    fun `a hash reported missing again is put back once while the bar holds`() = runTest {
        markLevel(userId.hexString)

        repeat(3) {
            recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))
        }

        assertStoreCount(1)
    }

    /**
     * One missing part re-stores the whole config. There's no way to do otherwise: the active
     * hashes come back as an unordered set, so a part hash can't be mapped to its index in the message
     * list `push()` returns. Re-storing the present parts is harmless anyway — they're byte-identical,
     * so it's a no-op TTL refresh.
     */
    @Test
    fun `one missing part of a multipart config re-stores all of them`() = runTest {
        givenRestorable(claimedHashes = setOf("P1", "P2", "P3"), messageCount = 3)
        markLevel(userId.hexString)

        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf("P2")))

        assertStoreCount(3)
    }

    /**
     * One part of a multipart config is gone from the swarm: detection names that part, and the round
     * re-stores the whole config. It is not recovered until every part has landed, so a round where one
     * part fails leaves all of them retryable, and only a round where all land bars them.
     */
    @Test
    fun `a multipart config missing one part is not recovered until every part has landed`() = runTest {
        val report = detectMissingConfigHashes(
            requestedHashes = listOf("P1", "P2", "P3"),
            extendRequested = true,
            swarm = mapOf("snodeA" to SnodeExpiryState(updated = listOf("P1", "P3"), unchanged = emptyMap())),
        )
        assertEquals(ConfigExpiryReport.Checked(setOf("P2")), report)
        givenRestorable(claimedHashes = setOf("P1", "P2", "P3"), messageCount = 3)
        var stored = 0
        coEvery { swarmApiExecutor.send(any(), any()) } answers {
            if (stored >= 2) throw UnhandledStatusCodeException(code = 500, origin = "Snode https://a")
            stored++
            storeCalls.incrementAndGet()
            StoreMessageResponse(hash = h2, timestamp = Instant.EPOCH)
        }
        markLevel(userId.hexString)

        recovery.onUserConfigsChecked(userAuth(), report)

        // One part failed, so the config wasn't recovered: the next round, past the backoff, sends all three.
        coEvery { swarmApiExecutor.send(any(), any()) } answers {
            storeCalls.incrementAndGet()
            StoreMessageResponse(hash = h2, timestamp = Instant.EPOCH)
        }
        now += 61_000L
        val beforeRetry = storeCallCount()
        recovery.onUserConfigsChecked(userAuth(), report)
        assertEquals(beforeRetry + 3, storeCallCount())

        // Every part landed, so it is recovered: the same report sends nothing more.
        recovery.onUserConfigsChecked(userAuth(), report)
        assertEquals(beforeRetry + 3, storeCallCount())
    }

    /**
     * And every part is then claimed, so a later poll naming a *different* part changes nothing.
     */
    @Test
    fun `every part of a re-stored multipart config is claimed, not just the missing one`() = runTest {
        givenRestorable(claimedHashes = setOf("P1", "P2", "P3"), messageCount = 3)
        markLevel(userId.hexString)

        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf("P2")))
        assertStoreCount(3)

        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf("P1")))
        assertStoreCount(3)
    }

    /**
     * `push()` drains libsession's obsolete-hash set and clears it unconditionally, even for a
     * clean config. So a recovery path that takes the list and throws it away loses those hashes
     * permanently and leaves the superseded messages on the swarm forever. The delete has to be issued
     * exactly as a normal push would.
     */
    @Test
    fun `obsolete hashes returned by a re-store are deleted`() = runTest {
        givenRestorable(claimedHashes = setOf(h2), messageCount = 1, obsoleteHashes = listOf("old-1"))
        markLevel(userId.hexString)

        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))

        coVerify(exactly = 1) { deleteMessageApiFactory.create(any(), listOf("old-1")) }
    }

    /**
     * A failed store must not take its config's obsolete hashes with it.
     *
     * `push()` has already cleared them, so deleting them without storing the replacement removes the
     * swarm's older copy without adding the new one — and a device restoring from seed in that window gets
     * *nothing* rather than stale state. Skipping the delete leaks them instead, which is close to free:
     * obsolete hashes are never TTL-extended, so by the time our refreshed current hash has expired an
     * un-refreshed older one is long gone.
     */
    @Test
    fun `a failed store does not delete its config's obsolete hashes`() = runTest {
        givenRestorable(claimedHashes = setOf(h2), messageCount = 1, obsoleteHashes = listOf("old-1"))
        coEvery { swarmApiExecutor.send(any(), any()) } throws RuntimeException("store rejected")
        markLevel(userId.hexString)

        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))

        coVerify(exactly = 0) { deleteMessageApiFactory.create(any(), any()) }

        // Reachability control: the same fixture DOES delete once the store succeeds, so the absence above
        // is the store failing rather than the delete path never being wired.
        coEvery { swarmApiExecutor.send(any(), any()) } answers {
            when (secondArg<SwarmApiRequest<*>>().api) {
                is DeleteMessageApi -> DeleteMessageApi.SuccessResponse(1, 1)
                else -> {
                    storeCalls.incrementAndGet()
                    StoreMessageResponse(hash = h2, timestamp = Instant.EPOCH)
                }
            }
        }
        now += 2.hours.inWholeMilliseconds
        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))

        coVerify(exactly = 1) { deleteMessageApiFactory.create(any(), listOf("old-1")) }
    }

    /**
     * The negative counterpart of deleting obsolete hashes: with nothing obsolete there is no delete at all. The natural bug
     * is issuing an empty delete.
     *
     * An absence assertion, so it carries a reachability control — the `assertStoreCount(1)` below, which a
     * dead harness could not satisfy. This is the
     * normal case for a member re-store, where libsession never hands back the hashes — an empty list
     * is the expected result, not a sign anything failed.
     */
    @Test
    fun `no obsolete hashes means no delete request`() = runTest {
        markLevel(userId.hexString)

        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))

        assertStoreCount(1)
        coVerify(exactly = 0) { deleteMessageApiFactory.create(any(), any()) }
    }

    /** Every cause, so that a cause added later cannot quietly become one that authorises a store. */
    @Test
    fun `an inconclusive report triggers nothing, whatever made it inconclusive`() = runTest {
        markLevel(userId.hexString)

        listOf(
            ConfigExpiryReport.Inconclusive.ExtendNotRequested,
            ConfigExpiryReport.Inconclusive.NothingAsked,
            ConfigExpiryReport.Inconclusive.NoUsableSubResponse,
            ConfigExpiryReport.Inconclusive.ResponseUnreadable,
        ).forEach { recovery.onUserConfigsChecked(userAuth(), it) }

        assertStoreCount(0)
        assertRecoveryStillReachable()
    }

    @Test
    fun `a report with nothing missing triggers nothing`() = runTest {
        markLevel(userId.hexString)

        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(emptySet()))

        assertStoreCount(0)
        assertRecoveryStillReachable()
    }

    @Test
    fun `recovery waits for the foreground`() = runTest {
        appVisible.value = false
        markLevel(userId.hexString)

        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))

        assertStoreCount(0)

        // Restore the foreground before the control: with the app backgrounded for the whole test, the
        // control could not produce a store either, and a control that can't succeed proves nothing.
        appVisible.value = true
        assertRecoveryStillReachable()
    }

    /**
     * A throwing inspection must not escape, and this is the load-bearing half.
     *
     * The handoff sits at the very end of `Poller.poll()` with nothing above it to catch, and `gather` runs
     * libsession code — `push()` throws when a config has no encryption keys. So an escaping exception
     * doesn't merely mis-handle a hash: it fails the entire poll, every poll that has a detection, because
     * the condition doesn't clear. No messages processed, no configs merged, failure counter climbing.
     *
     * A best-effort repair feature must never be able to break the thing it rides on — recovery's whole
     * premise is that polling continues, so this removes its own precondition and takes everything else
     * polling does with it. And the failure signature is that every recovery test still passes, which is
     * why this needs its own test rather than being inferred from the others.
     *
     * The inspection is the only part that runs library code that can throw, and it is also the part that
     * *looks* like a pure read — which is why it doesn't get wrapped.
     */
    @Test
    fun `a throwing inspection does not escape, bar anything, or consume the backoff`() = runTest {
        every { restoreSource.userConfigsToRestore(any()) } throws
                IllegalStateException("Cannot push data without an encryption key!")
        markLevel(userId.hexString)

        // Must not throw — if this escapes, the caller is the poll itself.
        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))

        // Nothing barred and no backoff consumed: an inspection that threw reached no verdict, so the
        // hash stays retryable and the next round tries again without waiting.
        every { restoreSource.userConfigsToRestore(any()) } returns listOf(
            PendingRestore(
                label = "user config CONTACTS",
                push = ConfigPush(
                    messages = listOf(Bytes("config-data".toByteArray())),
                    seqNo = 7L,
                    obsoleteHashes = emptyList(),
                ),
                claimedHashes = setOf(h2),
                namespace = { CONTACTS_NAMESPACE },
            )
        )
        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))

        assertStoreCount(1)
    }

    /**
     * A hash a guard ruled out is barred like a success, not treated as a retryable failure.
     *
     * Folding guard-rejections into "failure" costs no requests, which is why it doesn't look like a
     * problem — but the gather re-runs on every poll that has a detection, taking the config write lock and
     * re-logging the same rejection every hour for the rest of the session. Only a store that *failed* is
     * retryable.
     */
    @Test
    fun `a hash ruled out by a guard is not re-inspected on a later poll`() = runTest {
        every { restoreSource.userConfigsToRestore(any()) } returns emptyList()
        markLevel(userId.hexString)

        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))
        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))
        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))

        // Gathered once and then left alone, however many polls keep reporting it missing.
        verify(exactly = 1) { restoreSource.userConfigsToRestore(any()) }
    }

    /**
     * The one must-not test that cannot use [assertRecoveryStillReachable], because its premise *is*
     * the death mode: "nothing was eligible" and "the harness returned nothing" are the same observation.
     * A reachability control here would be asserting that an empty gather produces a store.
     *
     * So it proves the path was reached a different way — by asserting the guards were all passed and the
     * gather actually ran. That is the assertion a dead harness cannot satisfy.
     */
    @Test
    fun `nothing eligible means no requests`() = runTest {
        every { restoreSource.userConfigsToRestore(any()) } returns emptyList()
        markLevel(userId.hexString)

        recovery.onUserConfigsChecked(userAuth(), ConfigExpiryReport.Checked(setOf(h2)))

        verify(exactly = 1) { restoreSource.userConfigsToRestore(setOf(h2)) }
        assertStoreCount(0)
    }

    /**
     * A group already flagged expired must have the flag cleared by the re-store itself.
     *
     * The reactive path cannot do this. It clears the flag when a keys message is *handled*, and the device
     * that re-stored the bytes already holds that hash, so it may never handle it again — leaving a banner up
     * permanently over keys that are back on the swarm. So a successful keys re-store emits directly.
     */
    @Test
    fun `a successful keys re-store announces itself so the flag can be cleared`() = runTest {
        givenGroupKeysRestorable()
        markLevel(groupId.hexString)

        val verdict = recovery.onGroupConfigsChecked(groupId, authFor(groupId.hexString), keysMissing)

        assertEquals(true, verdict, "a landed keys re-store must report REPAIRED, so the flag clears")
        assertEquals(listOf(groupId), recovery.keysRestored.replayCache)
    }

    /**
     * The third state, and the one whose absence caused the defect: no keys re-store was attempted at all.
     *
     * Recovery declines for reasons that say nothing about whether the group is beyond reach — backgrounded,
     * backing off, not level with the swarm. The verdict must be null so the caller leaves the flag exactly
     * as it was. Answering false here would clear the banner on the strength of a repair that never ran.
     */
    @Test
    fun `no keys re-store attempted reports no verdict, not success`() = runTest {
        every { restoreSource.groupConfigsToRestore(groupId, any()) } returns emptyList()
        markLevel(groupId.hexString)

        val verdict = recovery.onGroupConfigsChecked(groupId, authFor(groupId.hexString), keysMissing)

        assertEquals(null, verdict)
        assertEquals(emptyList(), recovery.keysRestored.replayCache)
    }

    /**
     * A keys re-store that FAILED must not announce anything, so the flag stays up.
     *
     * It asserts the VERDICT as well as the silence, and the verdict is the half that matters. The silence
     * alone cannot see a second site enforcing the same rule differently: let detection answer `false`
     * while the bytes are held, and the flag is cleared elsewhere *before* the round runs — so "the flag
     * stands" is already untrue while this test still passes. A test that watches only the signal it owns
     * has no way to notice that.
     *
     * What the silence alone does pin is that a wholly failed round is quiet. It does NOT pin per-restore
     * emission over per-round — every store fails here, so a round-level signal stays silent too. The mixed
     * round below separates those.
     */
    @Test
    fun `a failed keys re-store announces nothing, so the flag stands`() = runTest {
        givenGroupKeysRestorable()
        coEvery { swarmApiExecutor.send(any(), any()) } throws RuntimeException("store failed")
        markLevel(groupId.hexString)

        val verdict = recovery.onGroupConfigsChecked(groupId, authFor(groupId.hexString), keysMissing)

        assertEquals(false, verdict, "a failed keys re-store must report FAILED, so the flag is raised")
        assertEquals(emptyList(), recovery.keysRestored.replayCache)
    }

    /**
     * A restore that is not the keys config must not clear the banner however well it goes — the flag is the
     * keys config's alone, and info or members landing says nothing about whether the keys are back.
     */
    @Test
    fun `a successful non-keys restore announces nothing`() = runTest {
        every { restoreSource.groupConfigsToRestore(groupId, any()) } returns listOf(
            PendingRestore(
                label = "group info for $groupId",
                push = ConfigPush(listOf(Bytes("info".toByteArray())), 7L, emptyList()),
                claimedHashes = setOf("info-1"),
                namespace = { GROUP_INFO_NAMESPACE },
            )
        )
        markLevel(groupId.hexString)

        recovery.onGroupConfigsChecked(
            groupId,
            authFor(groupId.hexString),
            ConfigExpiryReport.Checked(setOf("info-1")),
        )

        assertStoreCount(1)
        assertEquals(emptyList(), recovery.keysRestored.replayCache)
    }

    /**
     * The case that actually distinguishes per-restore emission from per-round: info lands, keys does not.
     *
     * The failed-keys-re-store test does not pin this. It fails every store, so `outcomes.any { it }` is
     * false and a round-level implementation stays silent too. Emitting per round survives that test, the
     * successful-keys-re-store test and the non-keys control; this is the test that fails.
     *
     * Getting it wrong would clear the banner on a group whose keys never made it back, on the strength of
     * its *info* config having stored.
     */
    @Test
    fun `a round where info lands and keys fails announces nothing`() = runTest {
        // A factory that hands back a distinguishable api per namespace, so the keys store can be failed
        // precisely rather than by call ordering — which is concurrent within a chunk and would make this
        // test depend on which store happened to run first.
        val keysApis = mutableSetOf<StoreMessageApi>()
        val factory = mockk<StoreMessageApi.Factory>()
        every { factory.create(any(), any(), any()) } answers {
            mockk<StoreMessageApi>(relaxed = true).also {
                if (thirdArg<Int>() == GROUP_KEYS_NAMESPACE) keysApis += it
            }
        }
        recovery = ExpiredConfigRecovery(
            restoreSource = restoreSource,
            clock = clock,
            appVisibilityManager = appVisibilityManager,
            swarmApiExecutor = swarmApiExecutor,
            storeMessageApiFactory = factory,
            deleteMessageApiFactory = deleteMessageApiFactory,
            retrieveMessageFactory = mockk(relaxed = true),
            configFactory = mockk(relaxed = true),
            swarmDirectory = mockk(relaxed = true),
            keysBackfillGiveUp = KeysBackfillGiveUp(InMemoryPreferenceStorage()),
            pendingConfigRefetchStore = PendingConfigRefetchStore(InMemoryPreferenceStorage()),
        )
        coEvery { swarmApiExecutor.send(any(), any()) } answers {
            val request = secondArg<SwarmApiRequest<*>>()
            if (request.api in keysApis) throw RuntimeException("keys store 500")
            storeCalls.incrementAndGet()
            StoreMessageResponse(hash = h2, timestamp = Instant.EPOCH)
        }

        every { restoreSource.groupConfigsToRestore(groupId, any()) } returns listOf(
            PendingRestore(
                label = "group info for $groupId",
                push = ConfigPush(listOf(Bytes("info".toByteArray())), 7L, emptyList()),
                claimedHashes = setOf("info-1"),
                namespace = { GROUP_INFO_NAMESPACE },
            ),
            PendingRestore(
                label = "group keys for $groupId",
                push = ConfigPush(listOf(Bytes("keys-bytes".toByteArray())), 0L, emptyList()),
                claimedHashes = setOf("keys-1"),
                isGroupKeys = true,
                namespace = { GROUP_KEYS_NAMESPACE },
            ),
        )
        markLevel(groupId.hexString)

        recovery.onGroupConfigsChecked(
            groupId,
            authFor(groupId.hexString),
            ConfigExpiryReport.Checked(setOf("info-1", "keys-1")),
        )

        // Info stored, so the round is not a failure — and the banner must still stand.
        assertEquals(emptyList(), recovery.keysRestored.replayCache)
    }

    private val keysMissing = ConfigExpiryReport.Checked(setOf("keys-1"))

    private fun givenGroupKeysRestorable() {
        every { restoreSource.groupConfigsToRestore(groupId, any()) } returns listOf(
            PendingRestore(
                label = "group keys for $groupId",
                push = ConfigPush(listOf(Bytes("keys-bytes".toByteArray())), 0L, emptyList()),
                claimedHashes = setOf("keys-1"),
                isGroupKeys = true,
                namespace = { GROUP_KEYS_NAMESPACE },
            )
        )
    }

    private fun givenRestorable(
        claimedHashes: Set<String>,
        messageCount: Int,
        obsoleteHashes: List<String> = emptyList(),
    ) {
        every { restoreSource.userConfigsToRestore(any()) } returns listOf(
            PendingRestore(
                label = "user config CONTACTS",
                push = ConfigPush(
                    messages = List(messageCount) { Bytes("config-data-$it".toByteArray()) },
                    seqNo = 7L,
                    obsoleteHashes = obsoleteHashes,
                ),
                claimedHashes = claimedHashes,
                namespace = { CONTACTS_NAMESPACE },
            )
        )
    }

    /**
     * Counts `store` requests. Deletes go through the same executor, so they're excluded by the API
     * each request was built from rather than by counting calls.
     */
    private suspend fun assertStoreCount(expected: Int) {
        coVerify(exactly = expected) {
            swarmApiExecutor.send(any(), match { it.api is StoreMessageApi })
        }
    }

    /**
     * A poll of [swarmPubKeyHex] that completed and took everything in.
     *
     * Every call mints its own token, which is right for this file: these tests exercise the re-store
     * path, and that asks only whether a level mark is present at all. The poll-scoped reading of the same
     * field — whether the mark belongs to the poll asking — is the rekey's, and is pinned in
     * [ForceRekeyTest]. Do not add token juggling here to cover it; it would test the wrong caller.
     */
    private fun markLevel(swarmPubKeyHex: String, merged: Boolean = true) =
        recovery.markLocalStateLevelWithSwarm(
            swarmPubKeyHex = swarmPubKeyHex,
            pollToken = recovery.beginPoll(swarmPubKeyHex),
            mergedConfigMessagesForDiagnosticsOnly = merged,
        )

    /**
     * Positive control for a must-not test, and the reason every one of them calls it.
     *
     * A negative assertion cannot establish anything about its own harness: "no store happened" is
     * produced equally by the guard correctly declining and by the path never running at all. Killing a
     * stub in a way that dies *quietly* — returning an empty list, which is a perfectly legitimate
     * "nothing was eligible" — made all nine must-not tests here pass green while executing none of the
     * code they name. A death that *throws* doesn't show this, which is why it has to be a quiet one.
     *
     * So each must-not test finishes by proving a store is still reachable through the same harness and
     * the same instance. A different swarm and a different hash are used so this can't perturb whatever
     * the test just asserted.
     */
    private suspend fun assertRecoveryStillReachable() {
        val controlSwarm = AccountId(IdPrefix.STANDARD, ByteArray(32) { 7 }).hexString
        val before = storeCallCount()

        markLevel(controlSwarm)
        recovery.onUserConfigsChecked(
            authFor(controlSwarm),
            ConfigExpiryReport.Checked(setOf("control-hash")),
        )

        assertTrue(
            storeCallCount() > before,
            "Harness is dead: a fully satisfied guard produced no store, so the assertion above " +
                    "proves nothing about the guard under test.",
        )
    }

    private fun storeCallCount(): Int = storeCalls.get()

    private fun authFor(swarmPubKeyHex: String): SwarmAuth = mockk<SwarmAuth>().also {
        every { it.accountId } returns AccountId(swarmPubKeyHex)
    }

    private fun userAuth(): SwarmAuth = mockk<SwarmAuth>().also {
        every { it.accountId } returns userId
    }

    private companion object {
        /** Hardcoded rather than read from libsession's native `Namespace`, which unit tests can't load. */
        const val CONTACTS_NAMESPACE = 3
        const val GROUP_KEYS_NAMESPACE = 12
        const val GROUP_INFO_NAMESPACE = 13

        /**
         * Requests one *failing* store produces: `retryWithUniformInterval` wraps each store with three
         * retries, so a failed recovery round costs four requests per message rather than one. Worth
         * naming — it's the multiplier on the round cap, so the real storm bound is
         * `MAX_RECOVERY_ROUNDS_PER_SWARM × this × messages-per-config`.
         */
        const val ATTEMPTS_PER_STORE = 4
    }
}
