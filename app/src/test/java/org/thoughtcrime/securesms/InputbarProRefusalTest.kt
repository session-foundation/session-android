package org.thoughtcrime.securesms

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.robolectric.RobolectricTestRunner
import org.session.libsession.utilities.recipients.Recipient
import org.thoughtcrime.securesms.database.RecipientRepository
import org.thoughtcrime.securesms.pro.ProFeatureRefusal
import org.thoughtcrime.securesms.pro.ProStatusManager
import org.thoughtcrime.securesms.pro.getDefaultSubscriptionStateData

/**
 * A message over the limit that access allows, sent or counted, is explained as
 * [ProStatusManager.explainProFeatureRefusal] says. While the plan reads active without a usable proof
 * that is the toast alone: no CTA, no "Message Too Long" dialog, and the message is not sent.
 */
@RunWith(RobolectricTestRunner::class)
class InputbarProRefusalTest : BaseViewModelTest() {

    @get:Rule
    val mainRule = MainCoroutineRule()

    private class TestInputbarViewModel(
        context: Context,
        proStatusManager: ProStatusManager,
        recipientRepository: RecipientRepository,
    ) : InputbarViewModel(context, proStatusManager, recipientRepository)

    private val standardLimit = 2_000
    private val proLimit = 10_000

    private fun proStatusManager(refusal: ProFeatureRefusal): ProStatusManager = mock {
        on { currentUserHasProAccess() } doReturn false
        on { isPostPro() } doReturn true
        on { getCharacterLimit(false) } doReturn standardLimit
        on { getCharacterLimit(true) } doReturn proLimit
        on { proDataState } doReturn MutableStateFlow(getDefaultSubscriptionStateData())
        on { explainProFeatureRefusal(any()) } doReturn refusal
    }

    private fun viewModel(proStatusManager: ProStatusManager): InputbarViewModel {
        val self: Recipient = mock { on { isPro } doReturn false }
        val recipientRepository: RecipientRepository = mock {
            on { observeSelf() } doReturn flowOf(self)
            on { getSelf() } doReturn self
        }
        return TestInputbarViewModel(
            context = ApplicationProvider.getApplicationContext(),
            proStatusManager = proStatusManager,
            recipientRepository = recipientRepository,
        )
    }

    private fun InputbarViewModel.compose(length: Int) = onTextChanged("a".repeat(length))

    @Test
    fun `a message within the limit is sent without asking for an explanation`() {
        val manager = proStatusManager(ProFeatureRefusal.CHECKING_PRO_STATUS)
        val viewModel = viewModel(manager)
        viewModel.compose(standardLimit)

        assertTrue(viewModel.validateMessageLength())
        verify(manager, never()).explainProFeatureRefusal(any())
    }

    @Test
    fun `sending over the limit while the plan reads active without a proof shows no dialog or CTA`() {
        val viewModel = viewModel(proStatusManager(ProFeatureRefusal.CHECKING_PRO_STATUS))
        viewModel.compose(standardLimit + 1)

        assertFalse(viewModel.validateMessageLength())
        val dialogs = viewModel.inputBarStateDialogsState.value
        assertNull(dialogs.showSimpleDialog)
        assertNull(dialogs.sessionProCharLimitCTA)
    }

    @Test
    fun `sending over the limit when the limit explains it shows the Message Too Long dialog`() {
        val viewModel = viewModel(proStatusManager(ProFeatureRefusal.FEATURE_LIMIT))
        viewModel.compose(standardLimit + 1)

        assertFalse(viewModel.validateMessageLength())
        assertNotNull(viewModel.inputBarStateDialogsState.value.showSimpleDialog)
        assertNull(viewModel.inputBarStateDialogsState.value.sessionProCharLimitCTA)
    }

    @Test
    fun `sending over the limit without an active plan shows the Pro CTA`() {
        val viewModel = viewModel(proStatusManager(ProFeatureRefusal.OFFER_PRO))
        viewModel.compose(standardLimit + 1)

        assertFalse(viewModel.validateMessageLength())
        assertNotNull(viewModel.inputBarStateDialogsState.value.sessionProCharLimitCTA)
        assertNull(viewModel.inputBarStateDialogsState.value.showSimpleDialog)
    }

    @Test
    fun `tapping the counter while the plan reads active without a proof shows no dialog or CTA`() {
        val viewModel = viewModel(proStatusManager(ProFeatureRefusal.CHECKING_PRO_STATUS))
        viewModel.compose(standardLimit + 1)

        viewModel.onCharLimitTapped()

        val dialogs = viewModel.inputBarStateDialogsState.value
        assertNull(dialogs.showSimpleDialog)
        assertNull(dialogs.sessionProCharLimitCTA)
    }

    @Test
    fun `tapping the counter when the limit explains it shows the length dialog`() {
        val viewModel = viewModel(proStatusManager(ProFeatureRefusal.FEATURE_LIMIT))
        viewModel.compose(standardLimit + 1)

        viewModel.onCharLimitTapped()

        assertNotNull(viewModel.inputBarStateDialogsState.value.showSimpleDialog)
    }

    @Test
    fun `tapping the counter without an active plan shows the Pro CTA`() {
        val viewModel = viewModel(proStatusManager(ProFeatureRefusal.OFFER_PRO))
        viewModel.compose(standardLimit + 1)

        viewModel.onCharLimitTapped()

        assertNotNull(viewModel.inputBarStateDialogsState.value.sessionProCharLimitCTA)
    }
}
