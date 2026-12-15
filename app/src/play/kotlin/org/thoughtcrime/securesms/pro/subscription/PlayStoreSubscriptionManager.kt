package org.thoughtcrime.securesms.pro.subscription

import android.app.Application
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetailsResult
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.queryProductDetails
import com.android.billingclient.api.queryPurchasesAsync
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import network.loki.messenger.libsession_util.pro.BackendRequests.PAYMENT_PROVIDER_GOOGLE_PLAY
import org.session.libsession.utilities.TextSecurePreferences
import org.session.libsignal.utilities.Log
import org.thoughtcrime.securesms.auth.LoginStateRepository
import org.thoughtcrime.securesms.debugmenu.DebugLogGroup
import org.thoughtcrime.securesms.dependencies.ManagerScope
import org.thoughtcrime.securesms.pro.PlayStoreAccountId
import org.thoughtcrime.securesms.pro.ProStatusManager
import org.thoughtcrime.securesms.util.CurrentActivityObserver
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The Google Play Store implementation of our subscription manager
 */
@Singleton
class PlayStoreSubscriptionManager @Inject constructor(
    private val application: Application,
    private val currentActivityObserver: CurrentActivityObserver,
    private val prefs: TextSecurePreferences,
    private val loginStateRepository: LoginStateRepository,
    proStatusManager: ProStatusManager,
    @param:ManagerScope scope: CoroutineScope,
) : SubscriptionManager(proStatusManager, scope) {
    override val id = "google_play_store"
    override val name = "Google Play Store"
    override val description = ""
    override val iconRes = null

    // specifically test the google play billing
    private val _playBillingAvailable = MutableStateFlow(false)

    private val launchClaimStarted = AtomicBoolean(false)

    // generic billing support method. Uses the property above and also checks the debug pref
    override val supportsBilling: StateFlow<Boolean> = combine(
        _playBillingAvailable,
        (TextSecurePreferences.events.filter { it == TextSecurePreferences.DEBUG_FORCE_NO_BILLING } as Flow<*>)
            .onStart { emit(Unit) }
            .map { prefs.getDebugForceNoBilling() },
        ){ available, forceNoBilling ->
            !forceNoBilling && available
        }
        .stateIn(scope, SharingStarted.Eagerly, false)

    private val billingClient by lazy {
        BillingClient.newBuilder(application)
            .setListener { result, purchases ->
                // Order IDs are not logged: they identify a payment in the store's records.
                Log.d(DebugLogGroup.PRO_SUBSCRIPTION.label, "Billing callback. Result: $result, Purchases: ${purchases?.size}")

                if (result.responseCode == BillingClient.BillingResponseCode.OK && purchases != null) {
                    // Every way out of this branch tells the plan screen something, because the screen
                    // shows a spinner from launching the purchase until it hears back.
                    val purchase = purchases.firstOrNull()
                    if (purchase == null) {
                        emitPurchaseEvent(PurchaseEvent.Cancelled)
                        return@setListener
                    }

                    // No key means we're logged out (e.g. a pending purchase resolving after a
                    // logout) — there's nobody to attribute the purchase to, so drop it rather
                    // than throwing from this Play SDK callback thread.
                    val expected = obfuscatedProId()
                    if (expected == null) {
                        Log.w(TAG, "Ignoring purchase: no logged-in Pro master key to attribute it to")
                        emitPurchaseEvent(PurchaseEvent.Failed.GenericError())
                        return@setListener
                    }

                    if (purchase.accountIdentifiers?.obfuscatedAccountId != expected) {
                        Log.w(TAG, "Ignoring purchase: Belongs to different accountID (with this same playstore account)")
                        emitPurchaseEvent(PurchaseEvent.Failed.OtherAccount(PAYMENT_PROVIDER_GOOGLE_PLAY))
                        return@setListener
                    }

                    // Only a PURCHASED (not PENDING) purchase means Google accepted payment; a pending
                    // purchase (e.g. cash / parental approval) isn't redeemable yet, so don't mark it
                    // in-flight — we'll get another callback when it resolves to PURCHASED.
                    if (purchase.purchaseState != Purchase.PurchaseState.PURCHASED) {
                        Log.d(DebugLogGroup.PRO_SUBSCRIPTION.label, "Ignoring purchase not in PURCHASED state: ${purchase.purchaseState}")
                        if (purchase.purchaseState == Purchase.PurchaseState.PENDING) {
                            emitPurchaseEvent(PurchaseEvent.Pending)
                        } else {
                            emitPurchaseEvent(PurchaseEvent.Cancelled)
                        }
                        return@setListener
                    }

                    Log.d(DebugLogGroup.PRO_SUBSCRIPTION.label,
                        "Billing callback. We have a purchase. Acknowledged? ${purchase.isAcknowledged}")

                    onPurchaseSuccessful(
                        orderId = purchase.orderId ?: "",
                        paymentId = purchase.purchaseToken
                    )
                } else {
                    Log.w(DebugLogGroup.PRO_SUBSCRIPTION.label, "Purchase failed or cancelled: $result")
                    emitPurchaseEvent(PurchaseEvent.Cancelled)
                }
            }
            .enableAutoServiceReconnection()
            .enablePendingPurchases(
                PendingPurchasesParams.newBuilder()
                    .enableOneTimeProducts()
                    .enablePrepaidPlans()
                    .build()
            )
            .build()
    }

    override val availablePlans: List<ProSubscriptionDuration> =
        ProSubscriptionDuration.entries.toList()

    override suspend fun purchasePlan(subscriptionDuration: ProSubscriptionDuration): Result<Unit> {
        try {
            val activity = checkNotNull(currentActivityObserver.currentActivity.value) {
                "No current activity available to launch the billing flow"
            }

            val result = getProductDetails()

            check(result?.billingResult?.responseCode == BillingClient.BillingResponseCode.OK) {
                "Failed to query product details. Reason: ${result?.billingResult}"
            }

            val productDetails = checkNotNull(result.productDetailsList?.firstOrNull()) {
                "Unable to get the product: product for given id is null"
            }

            val planId = subscriptionDuration.id

            val offerDetails = checkNotNull(productDetails.subscriptionOfferDetails
                ?.firstOrNull { it.basePlanId == planId }) {
                    "Unable to find a plan with id $planId"
                }

            // Check for existing subscription
            val existingPurchase = getExistingSubscription()

            val obfuscatedAccountId = checkNotNull(obfuscatedProId()) {
                "User must be logged in to purchase Pro"
            }

            val billingFlowParamsBuilder = BillingFlowParams.newBuilder()
                .setObfuscatedAccountId(obfuscatedAccountId)
                .setProductDetailsParamsList(
                    listOf(
                        BillingFlowParams.ProductDetailsParams.newBuilder()
                            .setProductDetails(productDetails)
                            .setOfferToken(offerDetails.offerToken)
                            .build()
                    )
                )

            // If user has an existing subscription, configure upgrade/downgrade
            if (existingPurchase != null) {
                Log.d(DebugLogGroup.PRO_SUBSCRIPTION.label, "Found existing subscription, configuring upgrade/downgrade with WITHOUT_PRORATION")

                billingFlowParamsBuilder.setSubscriptionUpdateParams(
                    BillingFlowParams.SubscriptionUpdateParams.newBuilder()
                        .setOldPurchaseToken(existingPurchase.purchaseToken)
                        // WITHOUT_PRORATION ensures new plan only bills when existing plan expires/renews
                        // This applies whether the subscription is auto-renewing or canceled
                        .setSubscriptionReplacementMode(
                            BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.WITHOUT_PRORATION
                        )
                        .build()
                )
            }

            val billingResult = billingClient.launchBillingFlow(
                activity,
                billingFlowParamsBuilder.build()
            )

            check(billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                "Unable to launch the billing flow. Reason: ${billingResult.debugMessage}"
            }

            return Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(DebugLogGroup.PRO_SUBSCRIPTION.label, "Error purchase plan", e)

            // pass the purchase error information to subscribers
            _purchaseEvents.emit(PurchaseEvent.Failed.GenericError())

            return Result.failure(e)
        }
    }

    /**
     * The account tag we bind purchases to, or null if there's no logged-in Pro master key.
     *
     * Nullable rather than throwing: this is called from the BillingClient purchases-updated
     * listener, so a pending purchase resolving after a logout would otherwise throw from a Play
     * SDK callback thread.
     */
    private fun obfuscatedProId(): String? {
        val proMasterPrivateKey =
            loginStateRepository.peekLoginState()?.seeded?.proMasterPrivateKey ?: return null

        return PlayStoreAccountId.fromProMasterPrivateKey(proMasterPrivateKey)
    }

    private suspend fun getProductDetails(): ProductDetailsResult? {
        if(!billingClient.isReady || !_playBillingAvailable.value) return null

        return billingClient.queryProductDetails(
            QueryProductDetailsParams.newBuilder()
                .setProductList(
                    listOf(
                        QueryProductDetailsParams.Product.newBuilder()
                            .setProductId("session_pro")
                            .setProductType(BillingClient.ProductType.SUBS)
                            .build()
                    )
                )
                .build()
        )
    }

    override fun onPostAppStarted() {
        super.onPostAppStarted()

        if (!hasPlayServices() || !hasPlayStore()) {
            _playBillingAvailable.update { false }
            Log.w(DebugLogGroup.PRO_SUBSCRIPTION.label, "Play Billing unavailable (GMS/Play Store missing).")
            return
        }

        billingClient.startConnection(object : BillingClientStateListener {
            override fun onBillingServiceDisconnected() {

                _playBillingAvailable.update { false }
            }

            override fun onBillingSetupFinished(result: BillingResult) {
                Log.d(DebugLogGroup.PRO_SUBSCRIPTION.label, "onBillingSetupFinished with $result")
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    _playBillingAvailable.update { true }
                    claimPurchaseMissedWhileClosed()
                } else {
                    _playBillingAvailable.update { false }
                    runCatching { billingClient.endConnection() }
                }
            }
        })
    }

    /**
     * Looks for a subscription that Play holds for this account and hands it to redemption, once per
     * process. The purchases listener only hears about a purchase while this process is alive, so one
     * that completes after the process has gone, such as a pending payment that resolves hours later,
     * would otherwise never be claimed.
     *
     * The query asks Play's local cache, not our backend. [ProStatusManager.onStorePurchaseFoundAtLaunch]
     * decides whether the purchase needs claiming and limits how often a claim reaches the backend.
     */
    private fun claimPurchaseMissedWhileClosed() {
        if (!launchClaimStarted.compareAndSet(false, true)) return

        scope.launch {
            try {
                if (getExistingSubscription() != null) {
                    proStatusManager.onStorePurchaseFoundAtLaunch()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(DebugLogGroup.PRO_SUBSCRIPTION.label, "Error looking for a purchase made while closed", e)
            }
        }
    }

    private fun hasPlayServices(): Boolean {
        val gms = GoogleApiAvailability.getInstance()
        return gms.isGooglePlayServicesAvailable(application) == ConnectionResult.SUCCESS
    }

    private fun hasPlayStore(): Boolean {
        return try {
            val ai = application.packageManager.getApplicationInfo("com.android.vending", 0)
            ai.enabled
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Returns the subscriptions that the signed-in Google account holds for this Session account, in
     * any purchase state.
     *
     * The backend binds a Play purchase to the Session account named in its `obfuscatedAccountId`, so a
     * subscription the same Google account bought for a different Session account is not this
     * account's. Treating it as this account's would let a purchase here replace that account's
     * subscription, and would offer to manage a plan this account does not have.
     */
    private suspend fun getOwnSubscriptions(): List<Purchase> {
        if(!billingClient.isReady || !_playBillingAvailable.value) return emptyList()

        val accountId = obfuscatedProId() ?: return emptyList()

        return try {
            val params = QueryPurchasesParams.newBuilder()
                .setProductType(BillingClient.ProductType.SUBS)
                .build()

            billingClient.queryPurchasesAsync(params).purchasesList.filter {
                it.accountIdentifiers?.obfuscatedAccountId == accountId
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(DebugLogGroup.PRO_SUBSCRIPTION.label, "Error querying existing subscription", e)
            emptyList()
        }
    }

    /** Returns this Session account's active subscription, or null if there is none. */
    private suspend fun getExistingSubscription(): Purchase? =
        getOwnSubscriptions().firstOrNull { it.purchaseState == Purchase.PurchaseState.PURCHASED }

    override suspend fun hasPendingPurchase(): Boolean =
        getOwnSubscriptions().any { it.purchaseState == Purchase.PurchaseState.PENDING }

    override suspend fun hasValidSubscription(): Boolean {
        // if in debug mode, always return true
        return if(prefs.forceCurrentUserAsPro()) true
        else getExistingSubscription() != null
    }

    @Throws(Exception::class)
    override suspend fun getSubscriptionPrices(): List<SubscriptionManager.SubscriptionPricing> {
        val result = getProductDetails()
        check(result?.billingResult?.responseCode == BillingClient.BillingResponseCode.OK) {
            "Failed to query product details. Reason: ${result?.billingResult}"
        }

        val productDetails = result.productDetailsList?.firstOrNull()
            ?: run {
                Log.w(DebugLogGroup.PRO_SUBSCRIPTION.label, "No ProductDetails returned for product id session_pro")
                return emptyList()
            }

        val offersByBasePlan = productDetails.subscriptionOfferDetails
            ?.associateBy { it.basePlanId }
            .orEmpty()

        // For each duration we support, find the matching offer by basePlanId
        return availablePlans.mapNotNull { duration ->
            val offer = offersByBasePlan[duration.id]
            if (offer == null) {
                Log.w(DebugLogGroup.PRO_SUBSCRIPTION.label, "No offer found for basePlanId=${duration.id}")
                return@mapNotNull null
            }

            val phases = offer.pricingPhases.pricingPhaseList

            val pricing = phases.firstOrNull {
                it.recurrenceMode == com.android.billingclient.api.ProductDetails.RecurrenceMode.INFINITE_RECURRING
            } ?:return@mapNotNull null  // skip if not found

            SubscriptionManager.SubscriptionPricing(
                subscriptionDuration = duration,
                priceAmountMicros = pricing.priceAmountMicros,
                priceCurrencyCode = pricing.priceCurrencyCode,
                billingPeriodIso = pricing.billingPeriod,  // e.g., P1M, P3M, P1Y
                formattedTotal = pricing.formattedPrice    // Play-formatted localized total
            )
        }
    }

    companion object {
        private const val TAG = "PlayStoreSubscriptionManager"
    }
}
