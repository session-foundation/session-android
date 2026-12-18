package org.thoughtcrime.securesms.pro

import android.content.Context
import android.app.Application
import android.widget.Toast
import androidx.collection.ArraySet
import androidx.collection.arraySetOf
import androidx.work.ExistingWorkPolicy
import dagger.Lazy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import network.loki.messenger.BuildConfig
import network.loki.messenger.R
import network.loki.messenger.libsession_util.ED25519
import network.loki.messenger.libsession_util.ReadableUserProfile
import network.loki.messenger.libsession_util.pro.BackendRequests
import network.loki.messenger.libsession_util.pro.BackendRequests.PAYMENT_PROVIDER_APP_STORE
import network.loki.messenger.libsession_util.pro.BackendRequests.PAYMENT_PROVIDER_GOOGLE_PLAY
import network.loki.messenger.libsession_util.pro.ProConfig
import network.loki.messenger.libsession_util.pro.ProProof
import network.loki.messenger.libsession_util.pro.ProResponseStatus
import network.loki.messenger.libsession_util.protocol.ProFeature
import network.loki.messenger.libsession_util.protocol.ProMessageFeature
import network.loki.messenger.libsession_util.protocol.ProProfileFeature
import network.loki.messenger.libsession_util.util.Conversation
import network.loki.messenger.libsession_util.protocol.SessionProtocol
import network.loki.messenger.libsession_util.util.asSequence
import org.session.libsession.messaging.messages.Message
import org.session.libsession.messaging.messages.visible.VisibleMessage
import org.session.libsession.network.SnodeClock
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.TextSecurePreferences
import org.session.libsession.utilities.UserConfigType
import org.session.libsession.utilities.recipients.Recipient
import org.session.libsession.utilities.userConfigsChanged
import org.session.libsession.utilities.withMutableUserConfigs
import org.session.libsession.utilities.withUserConfigs
import org.session.libsignal.utilities.Log
import org.session.libsignal.utilities.toHexString
import org.thoughtcrime.securesms.api.server.ServerApiExecutor
import org.thoughtcrime.securesms.api.server.execute
import org.thoughtcrime.securesms.auth.AuthAwareComponent
import org.thoughtcrime.securesms.auth.LoggedInState
import org.thoughtcrime.securesms.auth.LoginStateRepository
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.debugmenu.DebugLogGroup
import org.thoughtcrime.securesms.debugmenu.DebugMenuViewModel
import org.thoughtcrime.securesms.dependencies.ManagerScope
import org.thoughtcrime.securesms.pro.api.ProApiError
import org.thoughtcrime.securesms.pro.api.ProApiResponse
import org.thoughtcrime.securesms.pro.api.ServerApiRequest
import org.thoughtcrime.securesms.pro.db.ProDatabase
import org.thoughtcrime.securesms.pro.subscription.ProSubscriptionDuration
import org.thoughtcrime.securesms.pro.subscription.SubscriptionManager
import org.thoughtcrime.securesms.util.AppVisibilityManager
import org.thoughtcrime.securesms.util.State
import org.thoughtcrime.securesms.util.castAwayType
import java.time.Duration
import java.time.Instant
import java.util.EnumSet
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class ProStatusManager @Inject constructor(
    private val application: Application,
    private val prefs: TextSecurePreferences,
    @param:ManagerScope private val scope: CoroutineScope,
    private val serverApiExecutor: ServerApiExecutor,
    private val backendConfig: Provider<ProBackendConfig>,
    private val loginState: LoginStateRepository,
    private val proDatabase: ProDatabase,
    private val snodeClock: SnodeClock,
    private val proStatusRepository: Lazy<ProStatusRepository>,
    private val configFactory: Lazy<ConfigFactoryProtocol>,
    private val appVisibilityManager: AppVisibilityManager,
) : AuthAwareComponent {

    val proDataState: StateFlow<ProDataState> = loginState.flowWithLoggedInState {
        combine(
            configFactory.get().userConfigsChanged(onlyConfigTypes = arraySetOf(UserConfigType.USER_PROFILE))
                .castAwayType()
                .onStart { emit(Unit) }
                .map {
                    configFactory.get().withUserConfigs { configs ->
                        ProfileProConfig(
                            showProBadge = configs.userProfile.getProFeatures().contains(ProProfileFeature.PRO_BADGE),
                            autoRenewing = configs.userProfile.getProAutoRenewing(),
                            refundRequested = configs.userProfile.getRefundRequested() != null,
                            accessExpiry = configs.userProfile.getProAccessExpiry()?.let(Instant::ofEpochSecond),
                            gracePeriod = configs.userProfile.getProGracePeriod(),
                        )
                    }
                }
                .distinctUntilChanged(),
            proStatusRepository.get().loadState,
            // The fixture and its overrides are collected as ONE flow: `combine` is only overloaded to
            // five typed flows, and these answer one question ("what state do we want mocked").
            (TextSecurePreferences.events.filter {
                it == TextSecurePreferences.DEBUG_SUBSCRIPTION_STATUS ||
                    it == TextSecurePreferences.DEBUG_PRO_ACCESS_EXPIRY ||
                    it == TextSecurePreferences.DEBUG_PRO_REFUND_IN_PROGRESS ||
                    it == TextSecurePreferences.DEBUG_PRO_ORIGINATING_PROVIDER ||
                    it == TextSecurePreferences.DEBUG_PRO_AUTO_RENEWING ||
                    it == TextSecurePreferences.DEBUG_WITHIN_QUICK_REFUND
            } as Flow<*>)
                .onStart { emit(Unit) }
                .map {
                    DebugProOverrides(
                        subscription = prefs.getDebugSubscriptionType(),
                        accessExpiry = prefs.getDebugProAccessExpiry(),
                        refundInProgress = prefs.getDebugRefundInProgressOverride(),
                        originatingProvider = prefs.getDebugOriginatingProvider(),
                        autoRenewing = prefs.getDebugAutoRenewingOverride(),
                        withinQuickRefund = prefs.getDebugQuickRefundWindowOverride()
                    )
                },
            (TextSecurePreferences.events.filter { it == TextSecurePreferences.DEBUG_PRO_PLAN_STATUS } as Flow<*>)
                .onStart { emit(Unit) }
                .map { prefs.getDebugProPlanStatus() },
            (TextSecurePreferences.events.filter { it == TextSecurePreferences.SET_FORCE_CURRENT_USER_PRO } as Flow<*>)
                .onStart { emit(Unit) }
                .map { prefs.forceCurrentUserAsPro() },
        ){ profileProConfig, proStatusState,
           debugOverrides, debugProPlanStatus, forceCurrentUserAsPro ->
            val showProBadgePreference = profileProConfig.showProBadge
            val debugSubscription = debugOverrides.subscription
            val debugAccessExpiry = debugOverrides.accessExpiry
            val debugRefundInProgress = debugOverrides.refundInProgress
            val debugOriginatingProvider = debugOverrides.originatingProvider
            val debugAutoRenewing = debugOverrides.autoRenewing
            val debugWithinQuickRefund = debugOverrides.withinQuickRefund
            val proDataRefreshState = when(debugProPlanStatus){
                DebugMenuViewModel.DebugProPlanStatus.LOADING -> State.Loading
                DebugMenuViewModel.DebugProPlanStatus.ERROR -> State.Error(Exception())
                // QA override, debug/QA builds only. Asserts a confirmed fetch that has not happened, so
                // it DEFEATS every consumer gating on one — see the enum's KDoc. It sits here, alongside
                // the other overrides, rather than being folded into the real calculation below: the
                // `when` on `proStatusState` stays exhaustive and keeps refusing to call `Init` or a
                // persisted `Loaded` a success.
                DebugMenuViewModel.DebugProPlanStatus.SUCCESS -> State.Success(Unit)
                else -> {
                    // `Success` means THIS PROCESS has had a fetch confirmed by the backend, nothing
                    // weaker: consumers gate on it to avoid acting on stale data, `HomeViewModel`'s
                    // Expired CTA above all.
                    //
                    // Exhaustive on purpose — do not add an `else`. It would sweep up two states that
                    // are not successes: `Init`, where nothing has been asked yet, and a `Loaded`
                    // restored from WorkManager's PERSISTED work state, i.e. a fetch from an EARLIER
                    // process. The second is the dangerous one — a renewal landing while the app is
                    // closed leaves a stale cache reading as confirmed, and the CTA fires off it.
                    when(proStatusState){
                        is ProStatusRepository.LoadState.Loading -> {
                            if(proStatusState.waitingForNetwork) State.Error(Exception())
                            else State.Loading
                        }
                        is ProStatusRepository.LoadState.Error -> State.Error(Exception())
                        is ProStatusRepository.LoadState.Loaded -> {
                            if (proStatusState.confirmedInThisProcess) State.Success(Unit)
                            else State.Loading
                        }
                        ProStatusRepository.LoadState.Init -> State.Loading
                    }
                }
            }

            // Keyed on the DISPLAY mock being set, NOT on the access force-grant.
            //
            // These were one flag, so mocking a status necessarily also granted access, and the state
            // "`get_pro_status` says Active while no usable proof exists" — the truncation case — could
            // not be set up at all. iOS and Desktop can express it from their mocks; Android could not,
            // which made an edge case reachable on two clients out of three.
            //
            // `forceCurrentUserAsPro` now means what it says: grant ACCESS. It is read by the ACCESS
            // path (`RecipientRepository.resolveProStatus`'s debug override and
            // [currentUserHasProAccess]) and deliberately has no say in DISPLAY.
            if(debugSubscription == null){
                Log.d(DebugLogGroup.PRO_DATA.label, "ProStatusManager: Getting REAL Pro data state")
                val nowMs = snodeClock.currentTimeMillis()

                // Refund-requested is now a synced config flag (set by whichever device — e.g. iOS —
                // initiated the refund), not a get_pro_status field; read it for cross-device display.
                // QA override wins when set, else the synced flag, judged against the latest payment.
                val refundInProgress = debugRefundInProgress ?: refundRequestedFor(
                    flagSet = profileProConfig.refundRequested,
                    latestPaymentProvider = proStatusState.lastUpdated?.first?.latestPayment?.paymentProvider,
                )
                ProDataState(
                    type = proStatusState.lastUpdated?.let { (response, confirmedAt) ->
                        withConfigCoverageEnd(
                            status = response.toProStatus(nowMs, application, refundInProgress, confirmedAt),
                            accessExpiry = profileProConfig.accessExpiry,
                            gracePeriod = profileProConfig.gracePeriod,
                            now = Instant.ofEpochMilli(nowMs),
                        )
                    } ?: if (isPostPro()) seedDisplayStatusFromConfig() else ProStatus.NeverSubscribed,
                    showProBadge = showProBadgePreference,
                    refreshState = proDataRefreshState,
                    autoRenewing = profileProConfig.autoRenewing,
                    refundRequested = refundInProgress,
                )
            }// debug data
            else {
                Log.d(DebugLogGroup.PRO_DATA.label, "ProStatusManager: Getting DEBUG Pro data state")
                // Non-null by the branch condition. The old `?: AUTO_GOOGLE` default existed because the
                // branch was keyed on the force flag, so it could be entered with no status chosen; now
                // that it is keyed on the status itself there is nothing to default to.
                val subscriptionState = debugSubscription

                // SnodeClock, not Instant.now(), because every consumer of these instants reads
                // SnodeClock: the expiry label renders from `clock.currentTime()`
                // (ProSettingsViewModel) and `isWithinQuickRefundWindow` documents the same
                // requirement. Building a fixture off the device clock and rendering it against the
                // snode clock leaves the offset between them in the result — which is how a "30 days"
                // fixture rendered "31 days". Read ONCE so every instant in one recomputation shares
                // an origin; 15 separate reads could straddle a clock update mid-fixture.
                val now = snodeClock.currentTime()

                val debugType = when(subscriptionState){
                    DebugMenuViewModel.DebugSubscriptionStatus.AUTO_GOOGLE -> ProStatus.Active.AutoRenewing(
                        renewingAt = now + Duration.ofDays(14),
                        duration = ProSubscriptionDuration.THREE_MONTHS.period,
                        providerData = providerMetadata(PAYMENT_PROVIDER_GOOGLE_PLAY, application),
                        quickRefundExpiry = now + Duration.ofDays(7),
                        refundInProgress = false,
                        inGracePeriod = false
                    )

                    DebugMenuViewModel.DebugSubscriptionStatus.AUTO_APPLE_REFUNDING -> ProStatus.Active.AutoRenewing(
                        renewingAt = now + Duration.ofDays(14),
                        duration = ProSubscriptionDuration.THREE_MONTHS.period,
                        providerData = providerMetadata(PAYMENT_PROVIDER_APP_STORE, application),
                        quickRefundExpiry = now + Duration.ofDays(7),
                        refundInProgress = true,
                        inGracePeriod = false
                    )

                    // 2 days is deliberate and load-bearing: it is INSIDE the 7-day window that
                    // gates the expiring CTA (`HomeViewModel`, `validUntil.isBefore(now.plus(7, DAYS))`),
                    // which is what makes this the fixture you pick to eyeball that CTA. The
                    // `_LATER` variant below is the deliberate opposite. Moving this outside 7 days
                    // would make the two behaviourally identical and leave no way to trigger the CTA
                    // by hand.
                    DebugMenuViewModel.DebugSubscriptionStatus.EXPIRING_GOOGLE -> ProStatus.Active.Expiring(
                        renewingAt = now + Duration.ofDays(2),
                        duration = ProSubscriptionDuration.TWELVE_MONTHS.period,
                        providerData = providerMetadata(PAYMENT_PROVIDER_GOOGLE_PLAY, application),
                        quickRefundExpiry = now + Duration.ofDays(7),
                        refundInProgress = false
                    )

                    DebugMenuViewModel.DebugSubscriptionStatus.EXPIRING_GOOGLE_LATER -> ProStatus.Active.Expiring(
                        renewingAt = now + Duration.ofDays(EXPIRING_LATER_DAYS),
                        duration = ProSubscriptionDuration.TWELVE_MONTHS.period,
                        providerData = providerMetadata(PAYMENT_PROVIDER_GOOGLE_PLAY, application),
                        quickRefundExpiry = now + Duration.ofDays(7),
                        refundInProgress = false
                    )

                    DebugMenuViewModel.DebugSubscriptionStatus.AUTO_APPLE -> ProStatus.Active.AutoRenewing(
                        renewingAt = now + Duration.ofDays(14),
                        duration = ProSubscriptionDuration.ONE_MONTH.period,
                        providerData = providerMetadata(PAYMENT_PROVIDER_APP_STORE, application),
                        quickRefundExpiry = now + Duration.ofDays(7),
                        refundInProgress = false,
                        inGracePeriod = false
                    )

                    DebugMenuViewModel.DebugSubscriptionStatus.EXPIRING_APPLE -> ProStatus.Active.Expiring(
                        renewingAt = now + Duration.ofDays(2),
                        duration = ProSubscriptionDuration.ONE_MONTH.period,
                        providerData = providerMetadata(PAYMENT_PROVIDER_APP_STORE, application),
                        quickRefundExpiry = now + Duration.ofDays(7),
                        refundInProgress = false
                    )

                    DebugMenuViewModel.DebugSubscriptionStatus.EXPIRED -> ProStatus.Expired.WithPlan(
                        expiredAt = now - Duration.ofDays(14),
                        // Zero grace: these fixtures mean "coverage ended N days ago".
                        gracePeriod = Duration.ZERO,
                        providerData = providerMetadata(PAYMENT_PROVIDER_GOOGLE_PLAY, application)
                    )
                    DebugMenuViewModel.DebugSubscriptionStatus.EXPIRED_EARLIER -> ProStatus.Expired.WithPlan(
                        expiredAt = now - Duration.ofDays(60),
                        // Zero grace: these fixtures mean "coverage ended N days ago".
                        gracePeriod = Duration.ZERO,
                        providerData = providerMetadata(PAYMENT_PROVIDER_GOOGLE_PLAY, application)
                    )
                    DebugMenuViewModel.DebugSubscriptionStatus.EXPIRED_APPLE -> ProStatus.Expired.WithPlan(
                        expiredAt = now - Duration.ofDays(14),
                        // Zero grace: these fixtures mean "coverage ended N days ago".
                        gracePeriod = Duration.ZERO,
                        providerData = providerMetadata(PAYMENT_PROVIDER_APP_STORE, application)
                    )
                }.withMockedExpiry(debugAccessExpiry)
                    .withMockedRefundInProgress(debugRefundInProgress)
                    .withMockedOriginatingProvider(debugOriginatingProvider, application)
                    .withMockedAutoRenewing(debugAutoRenewing)
                    .withMockedQuickRefundWindow(debugWithinQuickRefund, now)

                ProDataState(
                    type = debugType,
                    refreshState = proDataRefreshState,
                    showProBadge = showProBadgePreference,
                    // A fixture stands in for config too, so its own variant says whether it renews.
                    autoRenewing = debugType is ProStatus.Active.AutoRenewing,
                    refundRequested = (debugType as? ProStatus.Active.WithPlan)?.refundInProgress == true,
                )
            }
        }
    }.stateIn(scope, SharingStarted.Eagerly,
        initialValue = getDefaultSubscriptionStateData()
    )

    /**
     * Replaces the fixed offset a debug fixture carries with an explicitly requested instant, leaving
     * everything else about the fixture (plan length, provider, grace/refund flags) alone.
     *
     * This is what lets one fixture serve any expiry window, so a test that only cares *when* access
     * ends doesn't need a new fixture — see `QaLaunchConfig.EXTRA_PRO_ACCESS_EXPIRY`. Null means "use
     * the fixture's own offset", which is the default and the debug menu's behaviour.
     *
     * [ProStatus.NeverSubscribed] is returned untouched deliberately: it has no expiry to override,
     * and inventing one would turn "never subscribed" into a subscription.
     */
    private fun ProStatus.withMockedExpiry(expiry: Instant?): ProStatus = when {
        expiry == null -> this
        this is ProStatus.Active.AutoRenewing -> copy(renewingAt = expiry)
        this is ProStatus.Active.Expiring -> copy(renewingAt = expiry)
        this is ProStatus.Expired.WithPlan -> copy(expiredAt = expiry)
        else -> this
    }

    /**
     * The debug Pro overrides, collected as one value because `combine` is only overloaded to five typed
     * flows and these all answer the same question: what state do we want mocked.
     */
    /** The user-profile config values that [proDataState] shows, read together under one lock. */
    private data class ProfileProConfig(
        val showProBadge: Boolean,
        val autoRenewing: Boolean,
        val refundRequested: Boolean,
        val accessExpiry: Instant?,
        val gracePeriod: Duration,
    )

    private data class DebugProOverrides(
        val subscription: DebugMenuViewModel.DebugSubscriptionStatus?,
        val accessExpiry: Instant?,
        val refundInProgress: Boolean?,
        val originatingProvider: String?,
        val autoRenewing: Boolean?,
        val withinQuickRefund: Boolean?,
    )

    /**
     * Forces the store's quick-refund window open or closed by moving the fixture's `quickRefundExpiry`,
     * which is the **only** representation of it — `isWithinQuickRefundWindow` compares that date against
     * network time, and every reader goes through it.
     *
     * Deliberately not a second boolean carried alongside the date. It used to be: `ensureRefundState`
     * read a debug flag directly and only when the legacy `forceCurrentUserAsPro` was set, so the flag was
     * inert for any fixture granting access the modern way, and "is the window open" had two sources that
     * could disagree.
     *
     * Tri-state: null leaves the fixture's own window alone, which every fixture sets open. A plain
     * boolean defaulting to false would have closed it for every existing test.
     */
    private fun ProStatus.withMockedQuickRefundWindow(open: Boolean?, now: Instant): ProStatus = when {
        open == null -> this

        this is ProStatus.Active.AutoRenewing ->
            copy(quickRefundExpiry = if (open) now + Duration.ofDays(7) else null)

        this is ProStatus.Active.Expiring ->
            copy(quickRefundExpiry = if (open) now + Duration.ofDays(7) else null)

        else -> this
    }

    /**
     * Forces whether a debug fixture renews itself, converting between the two active shapes and keeping
     * the dates and provider as they were. Null keeps the fixture's own shape.
     *
     * A conversion rather than a flag because the distinction is a type here: `Expiring` runs to its end
     * date, `AutoRenewing` renews and is what gates the Cancel Pro Access action. Doing it this way keeps
     * the lever orthogonal - the `AUTO_*` fixtures reach a renewing plan too, but each bundles a provider
     * and duration with it, so they cannot answer "this plan, but renewing".
     *
     * `inGracePeriod` is false on conversion: an overdue renewal is a separate state, reached by pairing
     * this with an access expiry in the past.
     */
    private fun ProStatus.withMockedAutoRenewing(autoRenewing: Boolean?): ProStatus = when {
        autoRenewing == null -> this

        autoRenewing && this is ProStatus.Active.Expiring -> ProStatus.Active.AutoRenewing(
            renewingAt = renewingAt,
            duration = duration,
            providerData = providerData,
            quickRefundExpiry = quickRefundExpiry,
            refundInProgress = refundInProgress,
            inGracePeriod = false
        )

        !autoRenewing && this is ProStatus.Active.AutoRenewing -> ProStatus.Active.Expiring(
            renewingAt = renewingAt,
            duration = duration,
            providerData = providerData,
            quickRefundExpiry = quickRefundExpiry,
            refundInProgress = refundInProgress
        )

        else -> this
    }

    /**
     * Replaces the payment provider a debug fixture carries, which is what decides whether the plan reads
     * as bought on this platform or elsewhere (`PaymentProviderMetadata.isFromAnotherPlatform`). Null
     * keeps the fixture's own provider.
     *
     * Only [ProStatus.Active.WithPlan] and [ProStatus.Expired.WithPlan] carry provider data; anything
     * else has no purchase to attribute.
     */
    private fun ProStatus.withMockedOriginatingProvider(
        providerSlug: String?,
        context: Context
    ): ProStatus = when {
        providerSlug == null -> this
        this is ProStatus.Active.AutoRenewing -> copy(providerData = providerMetadata(providerSlug, context))
        this is ProStatus.Active.Expiring -> copy(providerData = providerMetadata(providerSlug, context))
        this is ProStatus.Expired.WithPlan -> copy(providerData = providerMetadata(providerSlug, context))
        else -> this
    }

    /**
     * Forces the refund-pending flag on a debug fixture, leaving the rest of it alone, so refunding
     * composes with any fixture rather than only `AUTO_APPLE_REFUNDING`. Null keeps the fixture's flag.
     *
     * Only [ProStatus.Active.WithPlan] carries the flag; anything else has no refund to be pending.
     */
    private fun ProStatus.withMockedRefundInProgress(refunding: Boolean?): ProStatus = when {
        refunding == null -> this
        this is ProStatus.Active.AutoRenewing -> copy(refundInProgress = refunding)
        this is ProStatus.Active.Expiring -> copy(refundInProgress = refunding)
        else -> this
    }

    private val _postProLaunchStatus = MutableStateFlow(isPostPro())
    val postProLaunchStatus: StateFlow<Boolean> = _postProLaunchStatus

    init {
        scope.launch {
            prefs.watchPostProStatus().collect {
                _postProLaunchStatus.update { isPostPro() }
            }
        }
    }

    // Pre-launch only the revocation list still polls, because other people's proofs are checked against it.
    // Everything else is about our own Pro and may not run. Those workers are cancelled rather than left to
    // lapse because they persist across process restarts, and a proof worker scheduled before the gate closed
    // would otherwise still mint one.
    override suspend fun doWhileLoggedIn(loggedInState: LoggedInState): Unit = postProLaunchStatus.collectLatest { postLaunch ->
        if (!postLaunch) {
            RevocationListPollingWorker.schedule(application)
            FetchProStatusWorker.cancel(application)
            ProProofGenerationWorker.cancel(application)
            return@collectLatest
        }

        supervisorScope { launchProTasks() }
    }

    private fun CoroutineScope.launchProTasks() {
        launch {
            // QA only. The pending poll is a WorkManager job carrying a delay rather than a stored
            // instant, so there is nothing to backdate; cancelling it is the equivalent, because
            // `schedule` enqueues with no delay and its KEEP policy would otherwise preserve a job
            // that is up to 48h from running.
            //
            // Cancelled here rather than where the flag is set, immediately before the scheduling it
            // affects: the two orderings are not equivalent, and doing it the other way round would
            // cancel the poll it was meant to force.
            //
            // The scheduler below is untouched and still decides when to poll.
            if (BuildConfig.ALLOW_QA_LAUNCH_CONFIG && prefs.forceProRevocationRefresh()) {
                Log.w(
                    DebugLogGroup.PRO_SUBSCRIPTION.label,
                    "Forcing a Pro revocation poll: discarding any scheduled one"
                )
                RevocationListPollingWorker.cancel(application)
            }

            RevocationListPollingWorker.schedule(application)
        }

        launch { manageOtherPeoplePro() }
        launch { manageProStatusRefreshScheduling() }
        launch { manageProofRenewalScheduling() }
        launch { manageCurrentProProofRevocation() }
    }

    override fun onLoggedOut() {
        scope.launch {
            RevocationListPollingWorker.cancel(application)
        }
    }

    private suspend fun manageOtherPeoplePro() {
        merge(
            configFactory.get().userConfigsChanged(EnumSet.of(UserConfigType.CONVO_INFO_VOLATILE)),
            proDatabase.revocationChangeNotification,
        ).onStart { emit(Unit) }
            .collect {
                // Go through all convo's pro proof and remove the ones that are revoked
                val revokedConversations = configFactory.get()
                    .withUserConfigs { it.convoInfoVolatile.all() }
                    .asSequence()
                    .filterIsInstance<Conversation.WithProProofInfo>()
                    .filter { convo ->
                        convo.proProofInfo?.revocationTag?.let { proDatabase.isRevoked(it.data.toHexString(), snodeClock.currentTime()) } == true
                    }
                    .onEach { convo ->
                        convo.proProofInfo = null
                    }
                    .toList()

                if (revokedConversations.isNotEmpty()) {
                    Log.d(
                        DebugLogGroup.PRO_DATA.label,
                        "Clearing Pro proof info for ${revokedConversations.size} conversations due to revocation"
                    )

                    configFactory.get()
                        .withMutableUserConfigs { configs ->
                            for (convo in revokedConversations) {
                                configs.convoInfoVolatile.set(convo)
                            }
                        }
                }
            }
    }

    @OptIn(FlowPreview::class)
    private suspend fun manageProStatusRefreshScheduling() {
        merge(
            configFactory.get()
                .userConfigsChanged(EnumSet.of(UserConfigType.USER_PROFILE))
                .map {
                    configFactory.get().withUserConfigs { configs ->
                        // Watch both the access expiry (E) and the prepaid marker (I): a
                        // synced prepaid from another device's purchase must kick the
                        // redemption poll here too, so any device can pull the entitlement
                        // through even if the purchasing device goes offline before redeeming.
                        configs.userProfile.getProAccessExpiry() to
                            configs.userProfile.getProPrepaid()
                    }
                }
                .dropFirstProjection()
                .map { "ProAccessExpiry/prepaid in config changes" },

            proStatusRepository.get().loadState
                .mapNotNull { state ->
                    state.lastUpdated?.first?.let { status ->
                        status.expiry?.let { renewalDue ->
                            // Renewal falls due at `expiry`, grace ends at `expiry + gracePeriod`.
                            renewalDue to renewalDue.plus(status.gracePeriod)
                        }
                    }
                }
                .distinctUntilChanged()
                .transformLatest { (renewalDue, coverageEnd) ->
                    // Two wakes: the renewal date (did the charge land?) and coverage end (did grace
                    // run out?). The second is not redundant, because the proof loop only covers it
                    // when `E` MOVES — a successful renewal advances `E` and fires the config-change
                    // trigger, a failed one leaves `E` alone and fires nothing. The failed branch is
                    // the one the grace warning exists for.
                    //
                    // `transformLatest` cancels this body when `E` moves, so a wake armed against a
                    // superseded expiry cannot outlive it and there are no handles to track.
                    if (snodeClock.delayUntil(renewalDue.plus(WAKE_SLACK))) {
                        emit("$WAKE_SLACK after the renewal fell due")
                    }

                    // Guarded on the two instants coinciding rather than on grace being zero: the same
                    // condition today, but it survives a change to how the instants are derived.
                    //
                    // If this wake looks like it never fired on a QA backend, it fired and the FETCH
                    // was dropped — see [ProStatusRepository.MIN_UPDATE_INTERVAL_SECONDS], which owns
                    // that interaction. Do not make this wake `immediate` to work around it.
                    if (coverageEnd != renewalDue && snodeClock.delayUntil(coverageEnd.plus(WAKE_SLACK))) {
                        emit("$WAKE_SLACK after coverage ended")
                    }
                },

            // No trigger keyed to PROOF expiry, deliberately: proof timing drives proof renewal
            // (see manageProofRenewalScheduling) and nothing else. A status fetch on the proof's clock
            // couples the two loops, so a proof renewing early or late drags the status fetch with it.

            // Evaluated when the app becomes visible, not only when this collector starts. The
            // expiring CTA arms seven days before the access expiry, while the wakes that survive
            // backgrounding fire AT the expiry and at coverage end — after that window has opened. A
            // subscriber who enters it while the app is merely backgrounded would otherwise not be
            // warned until the process next started cold.
            //
            // The same gate, at a second moment: no new predicate and no second trigger. Its persisted
            // 24h interval is what keeps this cheap — an evaluation inside that interval declines
            // before it reads config — so this cannot become a fetch on every foreground.
            //
            // `isAppVisible` is a StateFlow, so collection emits the current value and the launch
            // evaluation is the same code path as every later one.
            appVisibilityManager.isAppVisible
                .filter { it }
                .flatMapLatest { startupGate() }
        ).debounce(500.milliseconds)
            .collect { refreshReason ->
                Log.d(
                    DebugLogGroup.PRO_SUBSCRIPTION.label,
                    "Scheduling ProStatus fetch due to: $refreshReason"
                )

                // Background triggers respect the freshness floor. `immediate` is for the two
                // paths where the user is waiting: the post-purchase poll and manual/recover.
                proStatusRepository.get().requestRefresh()
            }
    }

    /**
     * Trigger #1 — the startup fetch, gated.
     *
     * An ungated cold-start fetch has no consumer for most users: entitlement runs off the proof, the
     * settings screen refreshes when opened, and account-expiry awareness is the wake. The only real
     * consumer is the home CTAs, so the gate asks whether one could plausibly fire, from synced config
     * alone. Never-subscribed and comfortably-paid-up accounts make no request at all.
     *
     * Two independent brakes: the CTA-worthiness test, and a persisted 24h minimum. The interval needs
     * its own key — a routine refresh must not consume the gate's budget, and a startup fetch from
     * twenty hours ago must not satisfy the 60s floor.
     */
    /** The four config values [startupFetchReason] turns on, read together under one lock. */
    private data class StartupGateInputs(
        val renewalDue: Instant?,
        val autoRenewing: Boolean,
        val grace: Duration,
        val hasProof: Boolean,
    )

    private fun startupGate(): Flow<String> = flow {
        val now = snodeClock.currentTime()

        val lastStartupFetch = proDatabase.getProStatusLastStartupFetchAttemptAt()
        if (lastStartupFetch != null && lastStartupFetch.plus(ProRefreshWindows.STARTUP_MIN_INTERVAL).isAfter(now)) {
            Log.d(DebugLogGroup.PRO_SUBSCRIPTION.label, "Startup gate: fetched within the last ${ProRefreshWindows.STARTUP_MIN_INTERVAL}, skipping")
            return@flow
        }

        val reason = startupFetchReasonFromConfig(now)
        if (reason == null) {
            Log.d(DebugLogGroup.PRO_SUBSCRIPTION.label, "Startup gate: no CTA could fire, skipping the startup fetch")
            return@flow
        }

        // Stamped on ATTEMPT, matching the floor's key: a fetch that fails still costs the backend,
        // and stamping on success would retry hardest exactly when the server is least able to take it.
        proDatabase.setProStatusLastStartupFetchAttemptAt(now)
        emit("App starting up — $reason")
    }

    // All four are read under ONE config lock — the gate's inputs are cheap individually but the lock is
    // not, so this deliberately does not read the proof in a second pass.
    private fun readStartupGateInputs(): StartupGateInputs =
        configFactory.get().withUserConfigs { configs ->
            StartupGateInputs(
                renewalDue = configs.userProfile.getProAccessExpiry()?.let(Instant::ofEpochSecond),
                autoRenewing = configs.userProfile.getProAutoRenewing(),
                grace = configs.userProfile.getProGracePeriod(),
                hasProof = configs.userProfile.getProConfig()?.proProof != null,
            )
        }

    private fun startupFetchReasonFromConfig(now: Instant): String? {
        val inputs = readStartupGateInputs()
        return startupFetchReason(
            renewalDue = inputs.renewalDue,
            autoRenewing = inputs.autoRenewing,
            grace = inputs.grace,
            now = now,
            hasProof = inputs.hasProof,
        )
    }

    /**
     * Returns the Home Pro CTAs that synced config says could fire once the status is confirmed, by
     * the same test the startup gate uses to decide whether a cold start needs a fetch. It takes the
     * config lock, so call it off the main thread.
     */
    fun homeCTAsConfigCouldFire(): Set<ProExpiryCTAManager.Kind> {
        val inputs = readStartupGateInputs()
        return homeCTAsFromConfig(
            renewalDue = inputs.renewalDue,
            autoRenewing = inputs.autoRenewing,
            grace = inputs.grace,
            now = snodeClock.currentTime(),
            hasProof = inputs.hasProof,
        )
    }

    /**
     * Drives proof acquisition and renewal off libsession's `pro_renewal_target`.
     *
     * The inputs to `pro_renewal_target` are the stored proof, the access expiry (E) and the prepaid
     * marker (I), and all three live in the user profile, so a change to any of them re-evaluates the
     * target. The proof worker's own config writes re-enter here and schedule the next attempt, and a
     * `null` target cancels the work outright.
     *
     * A config change is not the only moment the answer can change, because the target also depends on
     * the time. A proof that expires while `E` stays put (a store retrying a failed charge) changes the
     * answer from "nothing to do" to "now" with no config write, and the loop would stay dormant for the
     * rest of the process. So the target is also re-evaluated when the app comes to the foreground and
     * after every status fetch settles. Those are extra wakes, not the driver: without any status fetch
     * the config changes still keep the loop going.
     *
     * Work is replaced only when the inputs differ from those last scheduled for. When they have not
     * changed, the existing schedule already answers them, so a wake keeps any work that is waiting or
     * running and only enqueues work when none is. Replacing it would cancel a proof request in flight
     * on every foreground.
     *
     * While our proof's revocation tag is on the stored revocation list, a replacement is due now, whatever
     * libsession's target says, because that target does not consider revocation and treats a listed but
     * unexpired proof as covering. The old proof is kept until the replacement lands. So the stored list
     * is one of the inputs, and a poll that changes it is another wake; this only reads the stored list,
     * so the backend is contacted only when our tag is listed.
     *
     * A proof check asked for through [requestProofCheck] is also due now while this device holds no
     * unexpired proof, whatever libsession's target says, and asking for one is another wake.
     */
    @OptIn(FlowPreview::class)
    private suspend fun manageProofRenewalScheduling() {
        val configInputsChanged = configFactory.get()
            .userConfigsChanged(EnumSet.of(UserConfigType.USER_PROFILE))
            .castAwayType()
            .onStart { emit(Unit) }
            // Only the three inputs to pro_renewal_target, so an unrelated profile edit (name, avatar)
            // does not re-evaluate the same answer.
            .map { readProofRenewalInputs() }
            .distinctUntilChanged()

        val revocationListChanged = proDatabase.revocationChangeNotification

        val statusFetchSettled = proStatusRepository.get().loadState
            .filter { it is ProStatusRepository.LoadState.Loaded || it is ProStatusRepository.LoadState.Error }

        var scheduledFor: ProofRenewalInputs? = null

        merge(
            configInputsChanged.castAwayType(),
            revocationListChanged.castAwayType(),
            appVisibilityManager.isAppVisible.filter { it }.castAwayType(),
            statusFetchSettled.castAwayType(),
            proofCheckRequests,
        )
            .debounce(500.milliseconds)
            .collectLatest {
                val nowSeconds = snodeClock.currentTime().epochSecond
                val (configInputs, renewalTarget) = configFactory.get().withUserConfigs { configs ->
                    readProofRenewalInputs(configs.userProfile) to
                        configs.userProfile.getProRenewalTarget(nowSeconds)
                }
                val inputs = configInputs.withReplacementWanted().copy(
                    proofCheckDue = ProProofGenerationWorker.proofCheckDue(configInputs.proofExpirySeconds, nowSeconds),
                )
                val target = if (inputs.replacementWanted || inputs.proofCheckDue) nowSeconds else renewalTarget

                if (target == null) {
                    Log.d(DebugLogGroup.PRO_SUBSCRIPTION.label, "No Pro proof renewal needed; cancelling any scheduled work")
                    ProProofGenerationWorker.cancel(application)
                    scheduledFor = null
                    return@collectLatest
                }

                val inputsChanged = inputs != scheduledFor

                val delay = Duration.ofSeconds((target - nowSeconds).coerceAtLeast(0L))
                Log.d(DebugLogGroup.PRO_SUBSCRIPTION.label, "Pro proof renewal due in $delay; scheduling (inputs changed: $inputsChanged)")
                ProProofGenerationWorker.schedule(
                    context = application,
                    delay = delay.takeIf { !it.isZero },
                    policy = if (inputsChanged) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                )
                // The inputs are recorded only after the schedule call returns. `collectLatest` can cancel
                // this block part way, and a record made before the call would make the next wake keep
                // work that was never replaced.
                scheduledFor = inputs
            }
    }

    /**
     * The three inputs to `pro_renewal_target`, whether our proof is on the revocation list and wants
     * replacing, and whether a proof check is due.
     */
    private data class ProofRenewalInputs(
        val proofExpirySeconds: Long?,
        val accessExpirySeconds: Long?,
        val prepaidSeconds: Long?,
        val proofRevocationTag: String?,
        val replacementWanted: Boolean = false,
        val proofCheckDue: Boolean = false,
    )

    private val proofCheckRequests = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * Asks for one proof request now, even when libsession says none is due, while this device holds no
     * unexpired proof. The request keeps the proof worker's pacing and any `rate_limited` wait, so
     * calling this repeatedly adds no requests.
     */
    fun requestProofCheck() {
        ProProofGenerationWorker.requestProofCheck()
        proofCheckRequests.tryEmit(Unit)
    }

    /**
     * Returns how to explain a Pro feature that was refused, and shows the "checking your Pro status"
     * toast when that is the answer. [hasProAccess] is whether this device has Pro access, read when
     * the feature was refused.
     *
     * Every gate on a Pro feature reads ACCESS and refuses without a usable proof, while the plan can
     * read active before the proof arrives: just after a purchase, after a lapse while the app was
     * closed, while a proof request is failing, or for a device with no proof during the grace period.
     * In that state the Pro CTA would sell the subscriber a plan they hold, and a silent refusal looks
     * broken. The toast says that the check is under way, and this also asks for a proof request so
     * that the check really happens, because nothing else asks for a proof during the grace period.
     *
     * The caller keeps whatever the user had composed or chosen, so that the feature can be used again
     * once the proof arrives.
     */
    fun explainProFeatureRefusal(hasProAccess: Boolean): ProFeatureRefusal {
        val refusal = proFeatureRefusal(
            postPro = isPostPro(),
            hasProAccess = hasProAccess,
            planActive = proDataState.value.type is ProStatus.Active,
        )

        if (refusal == ProFeatureRefusal.CHECKING_PRO_STATUS) {
            Log.d(DebugLogGroup.PRO_SUBSCRIPTION.label, "Pro feature refused while the plan reads active without a usable proof; asking for a proof")
            scope.launch(Dispatchers.Main) {
                Toast.makeText(application, R.string.checkingProStatusContinue, Toast.LENGTH_LONG).show()
            }
            requestProofCheck()
        }

        return refusal
    }

    private fun readProofRenewalInputs(): ProofRenewalInputs =
        configFactory.get().withUserConfigs { readProofRenewalInputs(it.userProfile) }.withReplacementWanted()

    private fun readProofRenewalInputs(userProfile: ReadableUserProfile): ProofRenewalInputs {
        val proof = userProfile.getProConfig()?.proProof
        return ProofRenewalInputs(
            proofExpirySeconds = proof?.expirySeconds,
            accessExpirySeconds = userProfile.getProAccessExpiry(),
            prepaidSeconds = userProfile.getProPrepaid(),
            proofRevocationTag = proof?.revocationTagHex,
        )
    }

    // The revocation list is read outside the config lock, which is why this is a separate step.
    private fun ProofRenewalInputs.withReplacementWanted(): ProofRenewalInputs = copy(
        replacementWanted = proofRevocationTag != null &&
            ProProofGenerationWorker.replacementWanted(proofRevocationTag, proDatabase),
    )

    /**
     * Clears our proof once its revocation takes effect, unless it has been replaced by then.
     *
     * Our tag is matched by its presence on the stored list. The backend lists a revoked proof well
     * before the revocation takes effect, and [manageProofRenewalScheduling] asks for a replacement as
     * soon as it is listed, keeping the old proof meanwhile. This waits for the effective time and
     * clears the proof then if it is still ours, which is the case when the backend refused the
     * replacement or the request has not succeeded yet. A replacement that lands first changes the tag,
     * which cancels the wait. The wait is needed because nothing else emits at the effective time. It
     * lasts only while the process runs, and a launch after the effective time re-evaluates from the
     * stored list.
     */
    private suspend fun manageCurrentProProofRevocation() {
        combine(
            configFactory.get()
                .watchUserProConfig()
                .mapNotNull { it?.proProof?.revocationTagHex },

            proDatabase.revocationChangeNotification
                .onStart { emit(Unit) },

            { proofRevocationTag, _ ->
                proDatabase.revocationEffectiveAt(proofRevocationTag)?.let { proofRevocationTag to it }
            }
        )
            .collectLatest { listed ->
                // An unlisted proof cancels any wait for one that was listed.
                val (revokedHash, effectiveAt) = listed ?: return@collectLatest

                // The wait is re-measured against the network clock after each delay, so a delay that
                // ends early by that clock does not skip the clear.
                while (true) {
                    val wait = Duration.between(snodeClock.currentTime(), effectiveAt)
                    if (wait <= Duration.ZERO) break
                    Log.d(
                        DebugLogGroup.PRO_SUBSCRIPTION.label,
                        "Current Pro proof is listed for revocation; clearing it in $wait unless it is replaced"
                    )
                    delay(wait.toMillis().coerceAtLeast(1_000L))
                }

                val cleared = configFactory.get().withMutableUserConfigs { configs ->
                    if (configs.userProfile.getProConfig()?.proProof?.revocationTagHex == revokedHash) {
                        Log.w(
                            DebugLogGroup.PRO_SUBSCRIPTION.label,
                            "Current Pro proof has been revoked, clearing Pro config"
                        )
                        configs.userProfile.removeProConfig()
                        true
                    } else {
                        false
                    }
                }

                // Ask the server what the state is now. Clearing the proof leaves the account
                // asserting a future access expiry with nothing behind it, and nothing else corrects
                // that: the config-change trigger watches `E` and the prepaid marker, and this path
                // touches neither, so the stale expiry stands until some unrelated trigger fires.
                //
                // `E` is not cleared locally. A revocation says this proof is void, not what the
                // subscription is now — the account may be fine and re-provable, or genuinely gone,
                // and only the server knows which.
                //
                // `immediate`, bypassing the routine freshness floor, even though nobody is waiting on a
                // screen. A floored request is dropped whenever a status fetch already ran inside the
                // floor, which is the ordinary case because launch fetches — so the one fetch that has to
                // happen here is the one most likely to be skipped.
                //
                // What it costs to skip it: after a refund `E` is still the OLD, FUTURE expiry, so the
                // seeded display reads Active and a refunded subscriber is shown a live plan. Only the
                // response corrects that — the backend keeps the row and reports `expired` with a real
                // PAST expiry, which is mirrored back into `E`.
                //
                // That past `E` is also what STOPS the proof-acquisition loop: libsession's
                // `pro_renewal_target` only acquires while the access expiry is in the future. Floored,
                // the terminator is the thing being dropped.
                //
                // Requested outside the mutation block, and gated on the clear having happened: this
                // collector can fire for a hash that is no longer the stored proof, and a refresh
                // triggered by someone else's revocation has no reason behind it.
                if (cleared) {
                    proStatusRepository.get().requestRefresh(immediate = true)
                }
            }
    }

    /**
     * ACCESS: the Pro proof this device may currently act on, or `null` if there is none.
     *
     * This is the single place that answers "what may this device do", so that a second opinion about
     * our own Pro-ness cannot drift from this one. It validates on EVERY call rather than caching:
     *
     *  - expiry, against the network clock rather than the device clock, and
     *  - the cached revocation list, honouring each entry's effective timestamp.
     *
     * Do NOT answer this from `proDataState` / `get_pro_status`. That is DISPLAY ("what state is the
     * plan in"), it is not revocation-filtered, and a cached `Active` response can outlive a revocation
     * we have already been told about. The two are meant to disagree: a still-valid proof under an
     * expired status keeps the features, which is the deliberate overhang.
     */
    fun currentUserProProofForAccess(): ProProof? {
        // A proof synced from another device is still no entitlement pre-launch
        if (!isPostPro()) return null

        val proof = configFactory.get()
            .withUserConfigs { it.userProfile.getProConfig() }
            ?.proProof
            ?: return null

        val now = snodeClock.currentTime()
        if (proof.expirySeconds <= now.epochSecond) return null
        if (proDatabase.isRevoked(proof.revocationTagHex, now)) return null

        return proof
    }

    /**
     * DISPLAY derived from synced config, for when no `get_pro_status` response has ever been persisted.
     * A response wins wherever one exists.
     *
     * The access expiry is consulted before the proof because it answers the question DISPLAY asks. `E` is
     * backend-derived plan state that arrived by config sync, so its presence is evidence the ACCOUNT has
     * a plan; the proof is evidence about THIS DEVICE's credential. A device restored from a config that
     * carried `E` before the proof has a plan to describe, and consulting the proof first would describe
     * it as never having subscribed.
     *
     * The ordering is also the only one that can express a valid proof under a past coverage end,
     * `E + G`: the display says expired while access is still granted until the proof lapses. A
     * proof-first check would short-circuit to active and make that state unrepresentable.
     *
     * Status only. The variants returned here carry no dates, because `E`, `G` and the provider metadata
     * that a rendered date must agree with are settled together by a response.
     *
     * The proof branch tests expiry alone. Revocation governs access rather than the state of the plan, so
     * a revoked proof still describes a subscription that exists.
     */
    private fun seedDisplayStatusFromConfig(): ProStatus {
        val (coverageEnd, proofExpirySeconds) = configFactory.get().withUserConfigs { configs ->
            // `E` and `G` are read under one lock because coverage is only meaningful as their sum.
            configs.userProfile.getProAccessExpiry()?.let { accessExpiry ->
                Instant.ofEpochSecond(accessExpiry).plus(configs.userProfile.getProGracePeriod())
            } to configs.userProfile.getProConfig()?.proProof?.expirySeconds
        }

        return seededDisplayStatus(
            coverageEnd = coverageEnd,
            proofExpiry = proofExpirySeconds?.let(Instant::ofEpochSecond),
            now = snodeClock.currentTime(),
        )
    }

    /**
     * ACCESS as a boolean, for ENFORCEMENT sites that grant or refuse rather than draw.
     *
     * Call this UNMEMOIZED at the moment of the decision — the send path, the compose limit, the pinned
     * conversation gate. Rendering does not use this: a render site subscribes to an observed value
     * recomputed at the existing change sites (config change, revocation update, proof expiry), because
     * some of them redraw per keystroke and this takes the config lock.
     *
     * Honours the QA overrides deliberately. Without them, rendering (which resolves through
     * `RecipientRepository`, where the override lives) and enforcement would disagree under a fixture:
     * the composer would offer the Pro limit and sending would then refuse it.
     *
     * The proof mock is TRI-STATE and is checked first, because `none` and "no override" are different
     * answers whenever a real proof exists — which it can on a QA backend that mints them. `false` must
     * deny such a proof; absent must let it through. A boolean cannot say both.
     *
     * Note an override grants ACCESS but conjures no PROOF, so a mocked-Pro client still attaches nothing
     * when it sends. That is the truncation state and it is correct rather than a gap here.
     */
    fun currentUserHasProAccess(): Boolean =
        prefs.getDebugProAccessOverride()
            ?: (prefs.forceCurrentUserAsPro() || currentUserProProofForAccess() != null)

    /**
     * Logic to determine if we should animate the avatar for a user or freeze it on the first frame
     */
    fun freezeFrameForUser(recipient: Recipient): Boolean{
        return if(!isPostPro() || recipient.isCommunityRecipient) false else !recipient.isPro
    }

    /**
     * Returns the max length that a visible message can have based on its Pro status
     */
    fun getIncomingMessageMaxLength(message: VisibleMessage): Int {
        // if the debug is set, return that
        // Pre-launch nothing is restricted for lacking Pro, so the Pro limit applies to every sender
        if (prefs.forceIncomingMessagesAsPro() || !isPostPro()) return MAX_CHARACTER_PRO

        if (message.proFeatures.contains(ProMessageFeature.HIGHER_CHARACTER_LIMIT)) {
            return MAX_CHARACTER_PRO
        }

        return MAX_CHARACTER_REGULAR
    }

    fun isPostPro(): Boolean {
        return prefs.forcePostPro()
    }

    fun getCharacterLimit(isPro: Boolean): Int {
        return if (isPro) MAX_CHARACTER_PRO else MAX_CHARACTER_REGULAR
    }

    fun getPinnedConversationLimit(isPro: Boolean): Int {
        if(!isPostPro()) return Int.MAX_VALUE // allow infinite pins while not in post Pro

        return if (isPro) Int.MAX_VALUE else MAX_PIN_REGULAR
    }

    /**
     * Returns null when one more conversation may be pinned while [totalPins] are pinned, or else how to
     * explain the refusal, as [explainProFeatureRefusal] does.
     *
     * Every screen that pins a conversation calls this, so that the limit reads ACCESS through one
     * function at the moment of the decision. A second route to "am I Pro" is how one screen ends up
     * honouring a revocation while another does not.
     */
    fun pinRefusal(totalPins: Int): ProFeatureRefusal? {
        val hasProAccess = currentUserHasProAccess()
        if (totalPins < getPinnedConversationLimit(hasProAccess)) return null
        return explainProFeatureRefusal(hasProAccess)
    }

    /**
     * This will get the list of Pro features from an incoming message
     */
    fun getMessageProFeatures(message: MessageRecord): Set<ProFeature> {
        // use debug values if any
        if(prefs.forceIncomingMessagesAsPro()){
            return prefs.getDebugMessageFeatures()
        }

        return message.proFeatures
    }

    /**
     * Adds Pro features, if any, to an outgoing visible message.
     *
     * Gated on the proof rather than on the plan's state, and on the same accessor that decides what
     * [MessageSender] attaches. A declared feature is only honoured by a recipient that can verify the
     * proof carried with it, so declaring from any other source lets a message claim a feature it does
     * not carry the credential for — and a lapsed plan whose proof is still valid is exactly when those
     * two answers differ.
     */
    fun addProFeatures(message: Message) {
        if (currentUserProProofForAccess() == null) {
            return
        }

        val proFeatures = ArraySet<ProFeature>()

        configFactory.get().withUserConfigs { configs ->
            proFeatures += configs.userProfile.getProFeatures().asSequence()
        }

        if (message is VisibleMessage) {
            // Let libsession own the count -> feature policy: we count codepoints natively and
            // hand it the count; it returns the message feature bitset (e.g. higher char limit).
            val text = message.text.orEmpty()
            SessionProtocol.proFeaturesForMessage(text.codePointCount(0, text.length))
                .toProMessageFeatures(proFeatures)
        }

        message.proFeatures = proFeatures
    }

    /**
     * Called once a purchase has gone through the store. Redemption is now implicit: the store notifies
     * the backend out-of-band and any master-signed request binds the account's unbound payments, so
     * there is no "add payment" call anymore. We record a synced "purchase in flight" marker — so this
     * device and the user's other devices know to poll — and schedule the proof worker, which retries
     * generate_pro_proof with backoff until the backend has the payment and issues a proof (or the
     * 1-week pro_prepaid gate expires). Setting the marker is a no-op inside libsession if already Pro,
     * and it auto-clears once the entitlement lands.
     */
    suspend fun onPurchaseInFlight() {
        if (!isPostPro()) return

        startRedemption()
        pollProStatusAfterPurchase()
    }

    /**
     * Called at launch with a store purchase that the store holds for this account. It starts
     * redemption when config shows nothing covering the account, which is the state a purchase is left
     * in when it completed while the app was not listening for it (a pending payment resolving later,
     * or the process ending while the store sheet was in front).
     *
     * This starts the same redemption as [onPurchaseInFlight] without the post-purchase status poll,
     * because nobody is waiting on a screen. It is limited by
     * [ProRefreshWindows.LAUNCH_PURCHASE_CLAIM_MIN_INTERVAL], persisted across processes and stamped when
     * redemption starts, because a purchase the backend never accepts would otherwise start another
     * round of proof requests on every launch.
     */
    suspend fun onStorePurchaseFoundAtLaunch() {
        if (!isPostPro()) return

        val now = snodeClock.currentTime()
        val (covered, purchaseInFlight) = configFactory.get().withUserConfigs { configs ->
            val profile = configs.userProfile
            val proofValid = profile.getProConfig()?.proProof?.let { it.expirySeconds > now.epochSecond } == true
            val coverageEnd = profile.getProAccessExpiry()?.let {
                Instant.ofEpochSecond(it).plus(profile.getProGracePeriod())
            }
            (proofValid || (coverageEnd != null && now.isBefore(coverageEnd))) to
                (profile.getProPrepaid() != null)
        }

        // A marker that is already set means redemption is already running, from this device or another.
        if (covered || purchaseInFlight) return

        if (!launchPurchaseClaimDue(lastClaimAt = proDatabase.getLaunchPurchaseClaimAt(), now = now)) {
            Log.d(DebugLogGroup.PRO_SUBSCRIPTION.label, "Unclaimed store purchase found at launch, but a claim ran recently")
            return
        }

        proDatabase.setLaunchPurchaseClaimAt(now)
        Log.d(DebugLogGroup.PRO_SUBSCRIPTION.label, "Unclaimed store purchase found at launch; starting redemption")
        startRedemption()
    }

    private suspend fun startRedemption() {
        val nowSeconds = snodeClock.currentTime().epochSecond
        configFactory.get().withMutableUserConfigs { configs ->
            configs.userProfile.setProPrepaid(nowSeconds)
        }
        Log.d(DebugLogGroup.PRO_SUBSCRIPTION.label, "Purchase in flight; set pro_prepaid, scheduling proof redemption")
        ProProofGenerationWorker.schedule(application)
    }

    /**
     * After a purchase, chase the ACCOUNT expiry (get_pro_status) — not the proof. The store took the
     * payment but the backend only learns of it out-of-band (an async store notification), so a single
     * refresh right after the purchase usually fires before the backend knows and reads a stale
     * "expired" — and nothing else re-fetches (the proof is still valid so the renewal loop is dormant,
     * and pro_prepaid is suppressed while a proof is held). We deliberately do NOT rotate the proof
     * early (that would leak the subscription change via the rotating seed); we only re-fetch the
     * display-only status, on a bounded poll, until the account flips to active.
     */
    private fun pollProStatusAfterPurchase() {
        scope.launch {
            val repo = proStatusRepository.get()
            // We're done when the ACCOUNT expiry advances past this pre-purchase value — that's the field
            // that moves once the backend redeems the new payment.
            val baselineExpiry = repo.loadState.value.lastUpdated?.first?.expiry
            // Keep firing until it's been ~2 minutes since the FIRST request: an onion-routed fetch can
            // take a while (or time out around 30s), so a short window would only manage one attempt.
            val stopFiringAfter = snodeClock.currentTime().plusMillis(PURCHASE_POLL_WINDOW_MS)
            // Backstop in case a fetch never settles (it should always resolve to Loaded/Error) so we
            // never leave this polling indefinitely.
            withTimeoutOrNull(PURCHASE_POLL_MAX_MS) {
                while (true) {
                    // Fire immediately (over onion routing the request often reaches the backend after
                    // the store's async notification already did).
                    val before = repo.loadState.value.lastUpdated?.second
                    repo.requestRefresh(immediate = true)
                    // Pace off COMPLETION, not request-start: requestRefresh enqueues with REPLACE, so
                    // re-firing while a slow request is in flight would just cancel and restart it forever.
                    // Wait for THIS fetch to settle — a newer Loaded, or an Error (failure/timeout).
                    val settled = repo.loadState.first { st ->
                        (st is ProStatusRepository.LoadState.Loaded && st.lastUpdated.second != before) ||
                            st is ProStatusRepository.LoadState.Error
                    }
                    val newExpiry = (settled as? ProStatusRepository.LoadState.Loaded)
                        ?.lastUpdated?.first?.expiry
                    if (newExpiry != null && (baselineExpiry == null || newExpiry.isAfter(baselineExpiry))) {
                        break
                    }
                    // Failure/timeout, or a response whose account expiry hasn't advanced yet: wait 5s and
                    // retry, as long as we're still within the ~2-minute window.
                    if (!snodeClock.currentTime().isBefore(stopFiringAfter)) break
                    delay(PURCHASE_POLL_INTERVAL_MS)
                }
            }
        }
    }

    companion object {

        /**
         * Emits only GENUINE changes: distinct values, with the FIRST PROJECTION dropped.
         *
         * A relaunching subscriber loads its access expiry from a dump on every launch. Treating that
         * first projection as a change would fetch on every cold launch and defeat the startup gate.
         *
         * (That sentence is deliberately identical on iOS — `isFirstProjection`,
         * `SessionProManager.swift:550-563` — and on Desktop. The shared concept is FIRST PROJECTION;
         * each client spells it to fit its language, and this one is an operator because there is a Flow
         * to decorate.)
         *
         * The mechanics, since the sentence above does not give them: `distinctUntilChanged` is
         * per-collection and has no baseline for its first emission, so it always passes. Without the
         * drop, the access-expiry/prepaid trigger schedules a fetch one second after the startup gate has
         * just declined and regardless of what the gate decided, so a never-subscribed account calls
         * `get_pro_status` on every start — exactly the traffic the gate exists to remove, invisible to it
         * because it is a different trigger.
         *
         * LIFETIME: this guard is scoped to the account session, not the process. The collector runs
         * under [doWhileLoggedIn], which `AuthAwareComponentsHandler` drives with `collectLatest`, so a
         * new `LoggedInState` tears it down and rebuilds it and the drop starts again.
         *
         * An account load therefore re-arms it, which makes the projection that follows a restore
         * structurally the dropped one. This guard cannot be what discovers a restored subscriber, and
         * removing the drop is not the way to make it one — that reinstates a fetch on every cold launch.
         * Discovering a restored subscriber is a question about whether config is news, which position
         * cannot answer.
         *
         * The lifetime is not the same on every client, so it is not safe to assume from the shared name:
         * iOS's equivalent flag is per-process (`SessionProManager.swift:550-563`) and is already set by
         * the time a restore lands, which is why a restore fetches there.
         */
        internal fun <T> Flow<T>.dropFirstProjection(): Flow<T> = distinctUntilChanged().drop(1)
        /**
         * How long after a wake instant to fetch. The backend judges against its own clock, so a wake
         * landing exactly on the boundary can read the pre-crossing state.
         */
        private val WAKE_SLACK: Duration = Duration.ofSeconds(30)

        /**
         * Returns whether a refund counts as requested, given the synced flag and the provider of the
         * latest payment, from the live or stored status response (null when none is known).
         *
         * Only Apple's refund sheet sets the flag, and it is cleared when a new subscription starts on
         * iOS, so a flag beside a later payment from another provider is left over from an App Store plan
         * and says nothing about the current one. It counts only while the latest payment is the App
         * Store's. With no payment known yet there is nothing to judge it by, so it is honoured.
         */
        internal fun refundRequestedFor(flagSet: Boolean, latestPaymentProvider: String?): Boolean =
            flagSet && (latestPaymentProvider == null || latestPaymentProvider == PAYMENT_PROVIDER_APP_STORE)

        /**
         * Returns [status], from a stored status response, judged against the coverage end in config,
         * [accessExpiry] plus [gracePeriod] (`E + G`), at [now]: an active plan past it shows as expired,
         * and an expired one before it shows as active.
         *
         * A stored response is a snapshot: one that said active keeps saying so after coverage has ended,
         * and one that said expired keeps saying so after a renewal on another device, if no fetch has
         * landed since, offline for example. Config is written by every response on any device, so its
         * coverage end is at least as new as the stored response's, and judging the snapshot against it
         * shows what the backend would, as the config-only status does.
         *
         * The expired plan takes both dates from config, which keeps them a pair from one response;
         * pairing the stored response's expiry with config's grace could mix two responses. The active
         * plan carries no plan detail, as the expired response's detail is not the renewed plan's. With
         * no access expiry in config there is nothing newer to judge by, so [status] is returned as is.
         */
        internal fun withConfigCoverageEnd(
            status: ProStatus,
            accessExpiry: Instant?,
            gracePeriod: Duration,
            now: Instant,
        ): ProStatus {
            if (accessExpiry == null) return status
            val covered = now.isBefore(accessExpiry.plus(gracePeriod))

            return when {
                status is ProStatus.Active.WithPlan && !covered -> ProStatus.Expired.WithPlan(
                    expiredAt = accessExpiry,
                    gracePeriod = gracePeriod,
                    providerData = status.providerData,
                )

                status is ProStatus.Expired && covered -> ProStatus.Active.FromLocalState

                else -> status
            }
        }

        /**
         * Returns the plan state implied by synced config alone, for display before any status response
         * has been persisted. It is pure over plain values so that it can be tested without a clock or
         * config.
         *
         * [coverageEnd] is the access expiry plus the grace period, `E + G`. `E` is the payment-due date,
         * and the backend keeps reporting the plan as active until `E + G` while the store retries the
         * charge, so this follows the backend: an auto-renewing subscriber inside the grace period is
         * active here, as a status response for the same instant would say.
         *
         * The coverage end is consulted before the proof because the two answer different questions.
         * `E` is backend-derived plan state that arrived by config sync, so its presence is evidence the
         * ACCOUNT has a plan, while the proof is evidence about THIS DEVICE's credential. A device whose
         * config carried `E` before the proof has a plan to describe.
         *
         * The ordering is also what makes a valid proof under a past coverage end expressible: the display
         * says expired while access is still granted until the proof lapses. Consulting the proof first
         * would collapse that state into active.
         *
         * The second rung compares the proof's expiry directly, rather than calling
         * [currentUserProProofForAccess] or [currentUserHasProAccess]. Both of those are revocation-aware
         * and one of them is mockable, and neither property belongs here: revocation withdraws what this
         * device may do, while a revoked credential says nothing about whether the account is still
         * paying. Routing this rung through an access function would also let an access mock change what
         * the menu row says, which would make the two values separate in name only.
         *
         * Both rungs compare against the one [now] passed in. Reading a clock per branch can straddle
         * them, pairing the coverage end at one instant with the proof at another, which is a combination
         * no account is in.
         */
        internal fun seededDisplayStatus(
            coverageEnd: Instant?,
            proofExpiry: Instant?,
            now: Instant,
        ): ProStatus = when {
            coverageEnd != null ->
                if (now.isBefore(coverageEnd)) ProStatus.Active.FromLocalState
                else ProStatus.Expired.FromLocalState

            proofExpiry != null ->
                if (now.isBefore(proofExpiry)) ProStatus.Active.FromLocalState
                else ProStatus.Expired.FromLocalState

            else -> ProStatus.NeverSubscribed
        }

        /**
         * Returns whether a store purchase found at launch may start redemption, given when one last did.
         *
         * A claim stamped in the future is treated as due, because a clock that has moved backwards would
         * otherwise block every claim until it caught up.
         */
        internal fun launchPurchaseClaimDue(lastClaimAt: Instant?, now: Instant): Boolean =
            lastClaimAt == null ||
                now.isBefore(lastClaimAt) ||
                !now.isBefore(lastClaimAt.plus(ProRefreshWindows.LAUNCH_PURCHASE_CLAIM_MIN_INTERVAL))

        /**
         * Whether a cold start should fetch `get_pro_status`, and why — or null to stay off the
         * network. Pure over plain values so it can be tested without a clock, a database or config.
         *
         * [renewalDue] is the access expiry as sent — the payment-due date, with coverage running a
         * further [grace] past it (see `toProStatus`).
         *
         * | config state                                       | action                            |
         * |----------------------------------------------------|-----------------------------------|
         * | `auto_renewing && now < renewalDue`                 | no fetch — comfortably active     |
         * | `auto_renewing && now >= renewalDue`                | fetch — the renewal is overdue    |
         * | `!auto_renewing && renewalDue` in the CTA window    | fetch — the Expiring CTA may fire |
         * | `!auto_renewing && now >= renewalDue`               | confirm before the Expired CTA    |
         * | no `renewalDue`, but a proof                        | fetch — entitled, horizon unknown |
         * | no `renewalDue`, no proof                           | no fetch — never subscribed       |
         *
         * No row tests `renewalDue + grace <= now`: a cold start does not need to know when coverage
         * ends, and testing it would double-count grace against the payment date the rows turn on.
         *
         * [hasProof] is deliberately not defaulted. It is the difference between a real subscriber who
         * cannot be warned and an account we correctly leave alone, and the failure mode of forgetting it
         * is a fetch that silently never happens — so every caller states it.
         */
        internal fun startupFetchReason(
            renewalDue: Instant?,
            autoRenewing: Boolean,
            grace: Duration,
            now: Instant,
            hasProof: Boolean,
        ): String? {
            if (renewalDue == null) {
                // A proof is entitlement; the access expiry is only the payment horizon, and the two can
                // come apart — a config that merged one without the other, or pruned history. In that
                // state the client positively knows it is Pro while knowing nothing about when that ends,
                // so it is not the never-subscribed case this gate exists to protect and declining would
                // leave a real subscriber unwarnable. Matches iOS's `expirySeconds > 0 || hasProof`.
                //
                // Both absent stays declined, which is the minted-but-undiscovered grant (no proof, no
                // expiry): nothing local says the account is Pro, so there is nothing to warn about yet.
                return if (hasProof) {
                    "a proof but no access expiry; entitled with no known horizon"
                } else {
                    null
                }
            }

            val overdue = !now.isBefore(renewalDue)

            return when {
                autoRenewing && !overdue -> null

                // Past the payment date while auto-renewing: the charge is either still retrying or
                // it failed and coverage has since ended. Both want a fetch — to raise the grace
                // warning, or to confirm before the Expired CTA.
                //
                // The bound is measured from COVERAGE end, which is the only place [grace] does any
                // work here. Anchored at the payment date instead, an account still inside a multi-day
                // grace reads as long-dead; unbounded, an account whose renewing flag was never
                // cleared fetches on every cold start forever.
                autoRenewing ->
                    if (renewalDue.plus(grace).plus(ProRefreshWindows.EXPIRED_CTA).isAfter(now)) {
                        "auto-renewing and past the payment date; grace or a failed renewal"
                    } else {
                        null
                    }

                !overdue ->
                    if (renewalDue.isBefore(now.plus(ProRefreshWindows.EXPIRING_CTA))) {
                        "not auto-renewing and expiring within ${ProRefreshWindows.EXPIRING_CTA}"
                    } else {
                        // Comfortably active and not renewing — a prepaid or long non-renewing
                        // subscription. No CTA can fire, so nothing to fetch for.
                        null
                    }

                // Past the renewal date and not auto-renewing. Confirm with the backend before
                // showing the Expired CTA: config can read expired while a renewal landed on another
                // device and hasn't synced. Bounded by the CTA's own window — once the CTA can no
                // longer fire there is nothing for the fetch to serve.
                renewalDue.plus(ProRefreshWindows.EXPIRED_CTA).isAfter(now) ->
                    "not auto-renewing and expired within ${ProRefreshWindows.EXPIRED_CTA}; confirming before the Expired CTA"

                else -> null
            }
        }

        /**
         * Returns which of Home's Pro CTAs could follow from the config state that [startupFetchReason]
         * judges, or an empty set when it would not fetch for it.
         *
         * Config tells the two CTAs apart only for a plan that does not auto-renew and has a known
         * payment date: before that date only the Expiring CTA can follow, and from it only the Expired
         * CTA. With no payment date, or while the plan auto-renews past its payment date (in grace, or
         * after a failed renewal), the confirmed status could call for either.
         */
        internal fun homeCTAsFromConfig(
            renewalDue: Instant?,
            autoRenewing: Boolean,
            grace: Duration,
            now: Instant,
            hasProof: Boolean,
        ): Set<ProExpiryCTAManager.Kind> {
            if (startupFetchReason(renewalDue, autoRenewing, grace, now, hasProof) == null) return emptySet()
            if (renewalDue == null || autoRenewing) return ProExpiryCTAManager.Kind.entries.toSet()
            return if (now.isBefore(renewalDue)) {
                setOf(ProExpiryCTAManager.Kind.EXPIRING)
            } else {
                setOf(ProExpiryCTAManager.Kind.EXPIRED)
            }
        }

        // Bounded post-purchase get_pro_status poll (the backend learns of the payment out-of-band via
        // an async store notification): after each fetch settles, wait 5s and retry until it's been ~2
        // minutes since the first request, so slow/timing-out onion requests still get a few attempts.
        private const val PURCHASE_POLL_INTERVAL_MS = 5_000L
        private const val PURCHASE_POLL_WINDOW_MS = 120_000L
        // Hard backstop (> the window) so a fetch that never settles can't poll forever.
        private const val PURCHASE_POLL_MAX_MS = 150_000L

        // Single-sourced from libsession (see SessionProtocol) rather than hard-coded here.
        //
        // Lazy, and it has to stay that way: SessionProtocol is a LibSessionUtilCApi object, so merely
        // reading one of its constants runs System.loadLibrary("session_util"). Doing that from this
        // companion's initialiser meant ProStatusManager could not be class-initialised anywhere the
        // native library is absent — which is every JVM unit test — so Mockito could not instrument it
        // and every test constructing a ConversationViewModel failed with NoClassDefFoundError.
        // Deferring to first read keeps the constants single-sourced without dragging the native
        // library into class initialisation.
        val MAX_CHARACTER_PRO by lazy { SessionProtocol.PRO_HIGHER_CHARACTER_LIMIT } // max message codepoints for pro users
        private val MAX_CHARACTER_REGULAR by lazy { SessionProtocol.STANDARD_CHARACTER_LIMIT } // max message codepoints for non-pro users
        const val MAX_PIN_REGULAR = 5 // max pinned conversation for non pro users


        /**
         * Remaining access for the `EXPIRING_GOOGLE_LATER` debug fixture, in days. **An Appium spec
         * pins this value** — it is what `sessionProBackendStatus=active` selects — so don't change it
         * casually. Prefer overriding the instant per-test with `sessionProAccessExpiry` over editing
         * this.
         *
         * The label reads "30 days" **only because `DateUtils.getExpiryString` rounds up.** The fixture
         * sets `renewingAt = now + 30d` when `proDataState` recomputes, but the label is rendered from a
         * *later* `now`, so the true remaining is normally slightly under 30. That ceiling is
         * load-bearing: make it floor for unrelated reasons and the label silently becomes "29 days".
         *
         * ## Both sides read `SnodeClock`, and that is what makes the ceiling safe
         *
         * The fixture builds `renewingAt` from `snodeClock.currentTime()` and the label renders from
         * `clock.currentTime()` — the same clock — so the offset between snode and device time cancels
         * and only elapsed time remains, which the ceiling absorbs. **Don't "tidy" the fixture back to
         * `Instant.now()`:** that is the version this had, and it left the snode-vs-device offset in
         * the result. A snode clock running *behind* the device then made remaining exceed 30d and the
         * ceiling rendered **"31 days"** — a one-day flake that reads as a test bug.
         *
         * The comment here used to assert this cancellation as already true while the code did the
         * opposite. It is true now because both sides were changed to agree, not because it was ever
         * self-evident — so if you change either side, check the other.
         */
        private const val EXPIRING_LATER_DAYS = 30L
    }
}