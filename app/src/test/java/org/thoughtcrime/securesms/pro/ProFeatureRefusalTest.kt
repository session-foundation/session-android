package org.thoughtcrime.securesms.pro

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import network.loki.messenger.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowToast
import org.session.libsession.utilities.TextSecurePreferences
import org.thoughtcrime.securesms.MainCoroutineRule
import org.thoughtcrime.securesms.auth.LoginStateRepository
import org.thoughtcrime.securesms.util.State

/**
 * A Pro feature refused while the plan reads active but no usable proof exists is explained with the
 * "checking your Pro status" toast and asks for a proof, never with the Pro CTA. Every other refusal
 * keeps its CTA or its limit message.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ProFeatureRefusalTest {

    @get:Rule
    val mainRule = MainCoroutineRule()

    private val application: Application = ApplicationProvider.getApplicationContext()

    @Before
    @After
    fun resetProofCheck() {
        ProProofGenerationWorker.clearProofCheck()
        ShadowToast.reset()
    }

    private fun manager(planActive: Boolean, hasProAccess: Boolean, postPro: Boolean = true): ProStatusManager {
        val prefs: TextSecurePreferences = mock {
            on { forcePostPro() } doReturn postPro
            on { watchPostProStatus() } doReturn MutableStateFlow(postPro)
            on { getDebugProAccessOverride() } doReturn hasProAccess
        }
        val state = ProDataState(
            type = if (planActive) ProStatus.Active.FromLocalState else ProStatus.Expired.FromLocalState,
            showProBadge = false,
            refreshState = State.Success(Unit),
        )
        val loginState: LoginStateRepository = mock {
            on { flowWithLoggedInState<ProDataState>(any()) } doReturn flowOf(state)
        }

        return ProStatusManager(
            application = application,
            prefs = prefs,
            scope = CoroutineScope(UnconfinedTestDispatcher()),
            serverApiExecutor = mock(),
            backendConfig = mock(),
            loginState = loginState,
            proDatabase = mock(),
            snodeClock = mock(),
            proStatusRepository = mock(),
            configFactory = mock(),
            appVisibilityManager = mock(),
        )
    }

    private fun checkingToastShown(): Boolean =
        ShadowToast.showedToast(application.getString(R.string.checkingProStatusContinue))

    private fun proofCheckWanted(): Boolean =
        ProProofGenerationWorker.proofCheckDue(proofExpirySeconds = null, nowSeconds = 0L)

    @Test
    fun `before Pro launches a refusal is explained by the feature's limit`() {
        for (hasProAccess in listOf(false, true)) {
            for (planActive in listOf(false, true)) {
                assertEquals(
                    ProFeatureRefusal.FEATURE_LIMIT,
                    proFeatureRefusal(postPro = false, hasProAccess = hasProAccess, planActive = planActive),
                )
            }
        }
    }

    @Test
    fun `a plan that reads active without Pro access gets the checking toast`() {
        assertEquals(
            ProFeatureRefusal.CHECKING_PRO_STATUS,
            proFeatureRefusal(postPro = true, hasProAccess = false, planActive = true),
        )
    }

    @Test
    fun `a plan that reads active with Pro access is refused by the feature's limit`() {
        assertEquals(
            ProFeatureRefusal.FEATURE_LIMIT,
            proFeatureRefusal(postPro = true, hasProAccess = true, planActive = true),
        )
    }

    @Test
    fun `a plan that does not read active is offered Pro, with or without access`() {
        for (hasProAccess in listOf(false, true)) {
            assertEquals(
                ProFeatureRefusal.OFFER_PRO,
                proFeatureRefusal(postPro = true, hasProAccess = hasProAccess, planActive = false),
            )
        }
    }

    @Test
    fun `the checking answer shows the toast and asks for a proof`() {
        val refusal = manager(planActive = true, hasProAccess = false)
            .explainProFeatureRefusal(hasProAccess = false)

        assertEquals(ProFeatureRefusal.CHECKING_PRO_STATUS, refusal)
        assertTrue(checkingToastShown())
        assertTrue(proofCheckWanted())
    }

    @Test
    fun `the Pro offer shows no toast and asks for no proof`() {
        val refusal = manager(planActive = false, hasProAccess = false)
            .explainProFeatureRefusal(hasProAccess = false)

        assertEquals(ProFeatureRefusal.OFFER_PRO, refusal)
        assertFalse(checkingToastShown())
        assertFalse(proofCheckWanted())
    }

    @Test
    fun `a pin under the limit is allowed`() {
        val manager = manager(planActive = true, hasProAccess = false)

        assertNull(manager.pinRefusal(totalPins = ProStatusManager.MAX_PIN_REGULAR - 1))
        assertFalse(checkingToastShown())
    }

    @Test
    fun `a pin over the limit with the plan active and no proof gets the checking toast`() {
        val manager = manager(planActive = true, hasProAccess = false)

        assertEquals(
            ProFeatureRefusal.CHECKING_PRO_STATUS,
            manager.pinRefusal(totalPins = ProStatusManager.MAX_PIN_REGULAR),
        )
        assertTrue(checkingToastShown())
        assertTrue(proofCheckWanted())
    }

    @Test
    fun `a pin over the limit without an active plan is offered Pro`() {
        val manager = manager(planActive = false, hasProAccess = false)

        assertEquals(ProFeatureRefusal.OFFER_PRO, manager.pinRefusal(totalPins = ProStatusManager.MAX_PIN_REGULAR))
        assertFalse(checkingToastShown())
    }

    @Test
    fun `a pin with Pro access has no limit`() {
        val manager = manager(planActive = true, hasProAccess = true)

        assertNull(manager.pinRefusal(totalPins = ProStatusManager.MAX_PIN_REGULAR + 10))
    }

    @Test
    fun `before Pro launches a pin has no limit`() {
        val manager = manager(planActive = false, hasProAccess = false, postPro = false)

        assertNull(manager.pinRefusal(totalPins = ProStatusManager.MAX_PIN_REGULAR + 10))
    }

    @Test
    fun `a proof check is due only while no unexpired proof is held`() {
        val now = 1_000_000L
        assertFalse(ProProofGenerationWorker.proofCheckDue(proofExpirySeconds = null, nowSeconds = now))

        ProProofGenerationWorker.requestProofCheck()

        assertTrue(ProProofGenerationWorker.proofCheckDue(proofExpirySeconds = null, nowSeconds = now))
        assertTrue(ProProofGenerationWorker.proofCheckDue(proofExpirySeconds = now, nowSeconds = now))
        assertFalse(ProProofGenerationWorker.proofCheckDue(proofExpirySeconds = now + 1, nowSeconds = now))
    }
}
