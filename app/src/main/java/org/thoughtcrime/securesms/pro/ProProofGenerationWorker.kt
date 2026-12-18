package org.thoughtcrime.securesms.pro

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import network.loki.messenger.libsession_util.ED25519
import network.loki.messenger.libsession_util.MutableUserProfile
import network.loki.messenger.libsession_util.pro.ProConfig
import network.loki.messenger.libsession_util.pro.ProProof
import org.session.libsession.network.SnodeClock
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.TextSecurePreferences
import org.session.libsession.utilities.withMutableUserConfigs
import org.session.libsession.utilities.withUserConfigs
import org.session.libsignal.exceptions.NonRetryableException
import org.session.libsignal.utilities.Log
import org.thoughtcrime.securesms.api.error.UnhandledStatusCodeException
import org.thoughtcrime.securesms.api.server.ServerApiExecutor
import org.thoughtcrime.securesms.api.server.execute
import org.thoughtcrime.securesms.auth.LoginStateRepository
import org.thoughtcrime.securesms.pro.api.GenerateProProofApi
import org.thoughtcrime.securesms.pro.api.ProApiResponse
import org.thoughtcrime.securesms.pro.api.ProErrorCode
import org.thoughtcrime.securesms.pro.api.ServerApiRequest
import org.thoughtcrime.securesms.pro.db.ProDatabase
import org.thoughtcrime.securesms.util.findCause
import java.time.Duration
import java.time.Instant
import javax.inject.Provider

/**
 * A worker that generates a new [network.loki.messenger.libsession_util.pro.ProProof] and stores it
 * locally.
 *
 * Normally you don't need to interact with this worker directly:
 * [ProStatusManager.manageProofRenewalScheduling] schedules it off libsession's
 * `pro_renewal_target`, recomputed whenever the config inputs to that target change, and at once while
 * our proof is on the revocation list and wants replacing.
 */
@HiltWorker
class ProProofGenerationWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val apiExecutor: ServerApiExecutor,
    private val proBackendConfig: Provider<ProBackendConfig>,
    private val generateProProofApi: GenerateProProofApi.Factory,
    private val loginStateRepository: LoginStateRepository,
    private val configFactory: ConfigFactoryProtocol,
    private val snodeClock: SnodeClock,
    private val proStatusRepository: Provider<ProStatusRepository>,
    private val prefs: TextSecurePreferences,
    private val proDatabase: ProDatabase,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        // A persisted schedule outlives the gate closing, so this is checked here rather than trusted to the scheduler
        if (!prefs.forcePostPro()) {
            Log.d(WORK_NAME, "Pro proof generation skipped because pro is not enabled")
            return Result.success()
        }

        val proMasterKey = requireNotNull(loginStateRepository.peekLoginState()?.seeded?.proMasterPrivateKey) {
            "User must be logged to generate proof"
        }

        // Whether a proof is wanted at all — proof renewal, a purchase in flight (redemption, where
        // get_pro_status is not ACTIVE yet and minting the proof is what pulls the entitlement
        // through), or an entitlement held with no proof to attach.
        //
        // Ask CONFIG, never `proStatusRepository.loadState`. WorkManager persists this worker's
        // schedule across process death and `loadState` does not, restarting at `Init` — so an
        // in-memory check reads "not active, no purchase" and returns without renewing, for exactly
        // the renewal that came due while the app was dead.
        val now = snodeClock.currentTime()
        val (renewalTarget, purchasePending, proof) = configFactory.withUserConfigs { configs ->
            Triple(
                configs.userProfile.getProRenewalTarget(now.epochSecond),
                configs.userProfile.getProPrepaid() != null,
                configs.userProfile.getProConfig()?.proProof,
            )
        }

        // A proof on the revocation list is replaced before its revocation takes effect, even though
        // libsession's renewal target, which does not consider revocation, still treats it as covering.
        val listedTag = proof?.revocationTagHex?.takeIf { replacementWanted(it, proDatabase) }

        // A proof check asked for by a refused Pro feature is made even when libsession's target says no
        // proof is due. It is dropped once a proof covers this device, so it never rotates a valid proof.
        val covered = proof?.let { it.expirySeconds > now.epochSecond } == true
        if (covered) proofCheckWanted = false
        val checkWanted = proofCheckDue(proof?.expirySeconds, now.epochSecond)

        if (renewalTarget == null && listedTag == null && !checkWanted) {
            Log.d(WORK_NAME, "No Pro proof renewal is due; nothing to generate")
            return Result.success()
        }

        // Pace acquisition. Without a floor this path is a closed loop: a successful generate writes
        // the new proof to config, ProStatusManager.manageProofRenewalScheduling re-reads the renewal
        // target off that write, and `target = proofExpiry - PRO_RENEWAL_LEAD` is permanently in the
        // past whenever a proof lives for less than the 60-minute lead — so it reschedules us
        // immediately, forever.
        //
        // Mirrors iOS `SessionProManager.reconcileProofRenewal` and Desktop `ducks/proBackendData.ts`,
        // constants included. Note it RE-ARMS rather than skipping: `target <= now` is the normal
        // "renewal due" signal, so dropping the work would break real renewals.

        // A wait on the `rate_limited` schedule holds back every proof request until it has passed,
        // whatever woke this worker, because the scheduler may have replaced the re-armed work with its
        // own.
        if (now.epochSecond < rateLimitedUntil) {
            val waitSeconds = rateLimitedUntil - now.epochSecond
            Log.d(WORK_NAME, "Proof requests are waiting on the rate-limited schedule; re-arming in ${waitSeconds}s")
            schedule(applicationContext, Duration.ofSeconds(waitSeconds))
            return Result.success()
        }

        if (covered) darkAttempt = 0
        val intervalSeconds = if (covered) {
            COVERED_INTERVAL_SECONDS
        } else {
            (DARK_STEP_SECONDS * darkAttempt).coerceAtMost(DARK_CAP_SECONDS)
        }

        val sinceLast = now.epochSecond - lastProofRequestAt
        if (sinceLast < intervalSeconds) {
            val waitSeconds = intervalSeconds - sinceLast
            Log.d(
                WORK_NAME,
                "Last proof request was ${sinceLast}s ago (interval ${intervalSeconds}s, " +
                    "covered=$covered); re-arming in ${waitSeconds}s"
            )
            schedule(applicationContext, Duration.ofSeconds(waitSeconds))
            return Result.success()
        }

        // Count the attempt before making it, so one that fails still advances the backoff.
        lastProofRequestAt = now.epochSecond
        if (!covered) darkAttempt++
        // A proof check asks for one request, whatever its answer, so a failure is not retried on its
        // behalf.
        proofCheckWanted = false

        return try {
            // Rotating key is the deterministic seed derived from the Pro master key for the current
            // time (libsession owns the rotation schedule), so every device converges on the same key
            // instead of each generating a random one. Expand the 32-byte seed to a full keypair.
            val rotatingSeed = ED25519.proRotatingSeed(proMasterKey, snodeClock.currentTime().epochSecond)
            val rotatingPrivateKey = ED25519.generate(rotatingSeed).secretKey.data

            val result = apiExecutor.execute(
                ServerApiRequest(
                    proBackendConfig = proBackendConfig.get(),
                    api = generateProProofApi.create(
                        masterPrivateKey = proMasterKey,
                        rotatingPrivateKey = rotatingPrivateKey
                    ),
                )
            )

            when (result) {
                is ProApiResponse.Success -> {
                    val response = result.data
                    // §5.2 invariant: an `ok` proof response always carries the proof.
                    val proof = requireNotNull(response.proof) { "generate-proof returned ok without a proof" }

                    val storedTag = configFactory.withMutableUserConfigs { configs ->
                        // Before the access-expiry write below: that is one of the three values
                        // `storeProof` reads to decide whether this account has ever held Pro.
                        storeProof(configs.userProfile, proof, rotatingPrivateKey) {
                            proDatabase.revocationEffectiveAt(it) != null
                        }

                        // Refresh the cached access-expiry from the advisory account_expiry that rides the
                        // proof response, so the renewal path keeps E fresh without a separate get_pro_status.
                        response.accountExpiry?.let { configs.userProfile.setProAccessExpiry(it.epochSecond) }

                        // The renewing flag and the grace period must travel with the expiry above:
                        // coverage end is derived as `E + G`, so a fresh E beside a G from an older
                        // response is wrong by the difference between them.
                        //
                        // Do not hoist these two out of the success branch. Their protection is
                        // PLACEMENT — not the parse, and not the type.
                        //
                        // Absent fields on a parsed response mean "not applicable" and arrive as grace
                        // 0 / renewing false, which are genuine values. On a transport or protocol
                        // failure the same defaults arrive having been parsed from nothing, and the C
                        // struct has no presence flag and the Kotlin type is non-nullable, so a read
                        // outside this branch cannot tell the two apart.
                        //
                        // That matters because writing `false` to a presence-only config key ERASES
                        // it: it would wipe a flag `get_pro_status` had correctly learned, on the
                        // strength of a response that said nothing about the account.
                        //
                        // The entitlement-denied path writes the same three, but only for
                        // `subscription_expired` — the one denial that returns them. See that branch.
                        configs.userProfile.setProAutoRenewing(response.accountAutoRenewing)
                        configs.userProfile.setProGracePeriod(response.accountGracePeriod)

                        configs.userProfile.getProConfig()?.proProof?.revocationTagHex
                    }

                    // An answer that left the listed proof in place, such as the same proof again, did
                    // not replace it, so it is asked for again on the schedule rather than on every wake.
                    if (listedTag != null && storedTag == listedTag) {
                        return retryOnRateLimitedSchedule("the answer did not replace our listed proof")
                    }

                    rateLimitedStep = 0
                    rateLimitedUntil = 0L

                    Log.d(WORK_NAME, "Successfully generated a new pro proof expiring at ${Instant.ofEpochSecond(proof.expirySeconds)}")
                    // No status refresh requested here, deliberately. Minting the proof does flip the
                    // account active at the backend, but the `setProAccessExpiry` write above already
                    // fires the (E, prepaid) config-change trigger, which schedules that fetch.
                    // Requesting one here as well would make the proof loop a SOURCE of status
                    // fetches, coupling the two loops.
                    Result.success()
                }

                is ProApiResponse.Failure -> {
                    val code = result.error.errorCode
                    val notEntitled = code == ProErrorCode.NOT_SUBSCRIBED ||
                        code == ProErrorCode.REVOKED ||
                        code == ProErrorCode.SUBSCRIPTION_EXPIRED
                    when {
                        // A purchase in flight overrides "not entitled": the backend may just not have
                        // ingested the payment yet, so keep polling (WorkManager backoff; the pro_prepaid
                        // 1-week gate eventually terminates it).
                        notEntitled && purchasePending -> Result.retry()

                        notEntitled -> {
                            // The backend says this device is not (or no longer) entitled. The defunct
                            // credential goes in every case — guarded, so a proof another device just
                            // landed survives. What happens to the synced access expiry (E) does NOT
                            // generalise, because the three slugs are three different answers:
                            //
                            //  * REVOKED — this PROOF is void, and that is all it says. It returns no
                            //    dates to say more with. A revocation that does not revoke payments is a
                            //    rotation, leaving the account paid and re-provable, and locally we cannot
                            //    tell that from a refund. So KEEP E: clearing it would answer a question
                            //    the backend did not answer, and E is SYNCED, so that answer would reach
                            //    every other device and erase the shared record that the user ever
                            //    subscribed. With no E and no proof the seeded display reads "never
                            //    subscribed" — a confident claim rather than an absence — and a refunded
                            //    subscriber is offered "Upgrade" where they should see "Renew".
                            //    `ProStatusManager` keeps E on the revocation-LIST path for this reason.
                            //
                            //  * SUBSCRIPTION_EXPIRED — a lapse or cancellation, and the response carries
                            //    the expiry, grace period and renewing flag so a client can persist them.
                            //    SET all three. Not the expiry alone: on a cancellation the expiry is
                            //    typically the value that did NOT change while the grace and the flag did,
                            //    so writing only the expiry leaves a stale grace claiming coverage the
                            //    backend has stopped honouring. Coverage end is derived as E + G.
                            //
                            //  * NOT_SUBSCRIBED — no account row exists, so there is genuinely nothing to
                            //    record. CLEAR E.
                            //
                            // The three-value write is gated on the slug, and that gate is doing real
                            // work: libsession only populates those fields for SUBSCRIPTION_EXPIRED and
                            // otherwise leaves them at 0/false, which are indistinguishable from genuine
                            // zeroes. Writing `false` to a presence-only key ERASES it, so an ungated
                            // write would wipe a flag `get_pro_status` had correctly learned.
                            val expiredWithDates = code == ProErrorCode.SUBSCRIPTION_EXPIRED

                            // A refused replacement is not asked for again in this process. An unexpired
                            // listed proof survives the guarded clear below, and the revocation handling
                            // in ProStatusManager clears it at the effective time.
                            if (listedTag != null) replacementRefusedTag = listedTag

                            configFactory.withMutableUserConfigs { configs ->
                                when {
                                    expiredWithDates -> {
                                        result.parsed.accountExpiry?.let {
                                            configs.userProfile.setProAccessExpiry(it.epochSecond)
                                        }
                                        configs.userProfile.setProGracePeriod(result.parsed.accountGracePeriod)
                                        configs.userProfile.setProAutoRenewing(result.parsed.accountAutoRenewing)
                                    }

                                    // REVOKED keeps whatever the backend last said; only NOT_SUBSCRIBED
                                    // clears.
                                    code == ProErrorCode.NOT_SUBSCRIBED -> {
                                        configs.userProfile.removeProAccessExpiry()
                                    }
                                }

                                val nowSeconds = snodeClock.currentTime().epochSecond
                                val existing = configs.userProfile.getProConfig()?.proProof
                                if (existing == null || existing.expirySeconds <= nowSeconds) {
                                    configs.userProfile.removeProConfig()
                                }
                            }

                            // Change the local record, then ask the server — on every one of the three,
                            // not just the ones that cleared something.
                            //
                            // IMMEDIATE, bypassing the routine freshness floor. A floored request is
                            // dropped whenever a status fetch already ran inside the floor, which is the
                            // ordinary case because launch fetches, so flooring drops exactly the fetch
                            // that matters. It matters because it is the acquire loop's TERMINATOR:
                            // libsession's renewal target fires while E is in the future with no proof, and
                            // only a status response writing a past E stops it.
                            //
                            // This does make the proof loop a source of status fetches, which the success
                            // branch above deliberately avoids. The difference is that the success branch
                            // has another trigger — its own E write fires the config-change trigger —
                            // whereas REVOKED writes nothing, so without this the terminator would have to
                            // arrive via the revocation-LIST path. That would be a dependency between two
                            // paths that neither of them states.
                            proStatusRepository.get().requestRefresh(immediate = true)

                            Log.w(
                                WORK_NAME,
                                "Pro proof denied (code=$code); " + when {
                                    expiredWithDates -> "stored the returned expiry, grace and renewing flag"
                                    code == ProErrorCode.NOT_SUBSCRIBED -> "cleared access-expiry"
                                    else -> "kept access-expiry (the proof is void, the plan may not be)"
                                } + "; fetching status immediately"
                            )
                            Result.failure()
                        }

                        code == ProErrorCode.RATE_LIMITED -> retryOnRateLimitedSchedule("rate limited")

                        // Any other failure to replace a listed proof is retried on the same schedule, as
                        // the scheduler keeps asking for a replacement while the proof stays listed.
                        listedTag != null -> retryOnRateLimitedSchedule("replacement failed (code=$code)")
                        result.error.isRetryable -> Result.retry()
                        else -> Result.failure()
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e

            Log.e(WORK_NAME, "Error generating Pro proof", e)
            // A raw transport-level 403 (not a parsed slug) likewise means "not entitled" -> stop, unless a
            // purchase is pending (payment may be un-ingested); everything else is a retryable transport error.
            val notEntitled = e is NonRetryableException ||
                e.findCause<UnhandledStatusCodeException>()?.code == 403
            when {
                notEntitled && !purchasePending -> {
                    if (listedTag != null) replacementRefusedTag = listedTag
                    Result.failure()
                }

                listedTag != null -> retryOnRateLimitedSchedule("replacement request failed")
                else -> Result.retry()
            }
        }
    }

    /**
     * Keeps the current proof and arranges for the request to be made again after the next wait in
     * [RATE_LIMITED_WAITS]. This follows a `rate_limited` refusal, or any failure to replace a proof on
     * the revocation list.
     */
    private suspend fun retryOnRateLimitedSchedule(reason: String): Result {
        val wait = rateLimitedWait(rateLimitedStep)
        rateLimitedStep++
        rateLimitedUntil = snodeClock.currentTime().epochSecond + wait.seconds
        Log.w(WORK_NAME, "Pro proof request not answered with a usable proof ($reason); keeping the current proof and asking again in $wait")
        schedule(applicationContext, wait)
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "ProProofGenerationWorker"

        /**
         * Store a freshly minted [proof] in config, and on an account's first-ever proof turn its pro
         * badge on.
         *
         * Must run before anything writes the access expiry from the same response — that is one of the
         * three values read here.
         *
         * [isListed] says whether a revocation tag is on the stored revocation list, whether or not its
         * revocation has taken effect.
         */
        internal fun storeProof(
            userProfile: MutableUserProfile,
            proof: ProProof,
            rotatingPrivateKey: ByteArray,
            isListed: (revocationTag: String) -> Boolean = { false },
        ) {
            // Upgrade guard: only replace the proof if it extends coverage (monotonic merge;
            // same-period races round to the same expiry -> byte-identical -> no-op). Avoids
            // churning a proof another device just landed.
            val current = userProfile.getProConfig()?.proProof

            // A proof on the revocation list is replaced by any proof that is not listed, even one that
            // expires sooner. The backend revokes and reissues when coverage falls, so the replacement
            // can expire before the revoked proof does, and refusing it would leave this device with
            // nothing usable once the revocation takes effect.
            val replacesListed = current != null &&
                isListed(current.revocationTagHex) &&
                !isListed(proof.revocationTagHex)

            if (current == null || proof.expirySeconds > current.expirySeconds || replacesListed) {
                // First-ever proof: enable the pro badge feature. The badge is off by default because
                // being visible as a subscriber is the user's choice, and these three absent values are
                // the only evidence the account has never had one to express. Asking "is Pro active"
                // instead would re-enable the badge at every renewal for a subscriber who had turned it
                // off, leaving them no way to make it stick.
                //
                // Mirrors iOS `SessionProManager.applyProofSuccess` and Desktop `ducks/proBackendData.ts`.
                if (current == null &&
                    userProfile.getProAccessExpiry() == null &&
                    userProfile.getProFeatures().isEmpty
                ) {
                    userProfile.setProBadge(true)
                }

                userProfile.setProConfig(ProConfig(
                    proProof = proof,
                    rotatingPrivateKey = rotatingPrivateKey))
            }
        }

        /**
         * Minimum spacing between proof requests. **Shared cross-client contract** — iOS
         * (`SessionProManager.reconcileProofRenewal`) and Desktop use exactly these values; keep them
         * in step, and say why in the commit if they ever have to diverge.
         */
        private const val COVERED_INTERVAL_SECONDS = 60L   // holding a valid proof: brisk
        private const val DARK_STEP_SECONDS = 15L          // no valid proof: 15s * attempt …
        private const val DARK_CAP_SECONDS = 900L          // … capped at 15 minutes

        /**
         * Pacing state, deliberately in-memory to match iOS and Desktop, which both hold it as an
         * ordinary field. A process restart resets it, costing at most one extra request per launch
         * — the loop this guards against was a tight re-schedule cycle within a single process.
         */
        // 0 rather than a sentinel minimum: `now - lastProofRequestAt` would overflow from Long.MIN_VALUE
        // and come out negative, throttling the very first request instead of letting it through.
        @Volatile private var lastProofRequestAt = 0L
        @Volatile private var darkAttempt = 0

        /**
         * The waits before a proof request is made again after successive `rate_limited` refusals. The
         * last wait repeats for every refusal after it, so the wait never grows past an hour.
         */
        private val RATE_LIMITED_WAITS: List<Duration> =
            listOf(60L, 60L, 300L, 600L, 3600L).map(Duration::ofSeconds)

        /** Returns the wait before the next proof request after [step] consecutive `rate_limited` refusals. */
        internal fun rateLimitedWait(step: Int): Duration =
            RATE_LIMITED_WAITS[step.coerceIn(0, RATE_LIMITED_WAITS.lastIndex)]

        /**
         * The `rate_limited` backoff state. It is held in memory, like the pacing state above, so an app
         * restart starts the waits again from the first one; a successful proof also resets it.
         */
        @Volatile private var rateLimitedStep = 0
        @Volatile private var rateLimitedUntil = 0L

        /**
         * Whether a proof check has been asked for by [requestProofCheck] and no proof request has been
         * made since. It is held in memory, like the pacing state above.
         */
        @Volatile private var proofCheckWanted = false

        /**
         * Asks for one proof request even when libsession's renewal target says none is due, as long as
         * this device holds no unexpired proof. A refused Pro feature asks for one when the plan reads
         * active and no usable proof is held. The renewal target asks for no proof once the access expiry
         * has passed, so without this a device with no proof would get none during the grace period
         * until the store renews.
         *
         * The request keeps the worker's pacing and any `rate_limited` wait, so asking again before it
         * is made adds nothing. The caller must also wake [ProStatusManager.manageProofRenewalScheduling],
         * which schedules the work.
         */
        internal fun requestProofCheck() {
            proofCheckWanted = true
        }

        /**
         * Returns whether a proof check is waiting and the proof it would replace, whose expiry is
         * [proofExpirySeconds], has expired or is absent at [nowSeconds].
         */
        internal fun proofCheckDue(proofExpirySeconds: Long?, nowSeconds: Long): Boolean =
            proofCheckWanted && (proofExpirySeconds == null || proofExpirySeconds <= nowSeconds)

        @VisibleForTesting
        internal fun clearProofCheck() {
            proofCheckWanted = false
        }

        /**
         * The revocation tag of a listed proof whose replacement the backend refused in this process. It
         * is held in memory, so a refusal stops the requests until the next launch, and the listed proof
         * is kept until its revocation takes effect.
         */
        @Volatile private var replacementRefusedTag: String? = null

        /**
         * Returns whether a replacement should be requested for our proof with [revocationTag]: the tag is
         * on the stored revocation list, whether or not its revocation has taken effect, and the backend
         * has not refused to replace it in this process.
         *
         * Only our own proof is checked by presence on the list. The backend lists a revoked proof well
         * before the revocation takes effect so that its owner can replace it first, and every verdict on
         * a proof, ours or a peer's, still waits for the effective time.
         */
        internal fun replacementWanted(revocationTag: String, proDatabase: ProDatabase): Boolean =
            revocationTag != replacementRefusedTag && proDatabase.revocationEffectiveAt(revocationTag) != null

        suspend fun schedule(
            context: Context,
            delay: Duration? = null,
            policy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE,
        ) {
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME,
                    policy,
                    OneTimeWorkRequestBuilder<ProProofGenerationWorker>()
                        .apply {
                            if (delay != null) {
                                setInitialDelay(delay)
                            }
                        }
                        .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
                        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, Duration.ofSeconds(10))
                        .build()
                )
                .await()
        }

        suspend fun cancel(context: Context) {
            WorkManager.getInstance(context)
                .cancelUniqueWork(WORK_NAME)
                .await()
        }
    }
}