package org.thoughtcrime.securesms.recoverypassword

import androidx.compose.ui.graphics.Color
import network.loki.messenger.R
import org.junit.Test
import org.thoughtcrime.securesms.ui.GetString
import org.thoughtcrime.securesms.ui.dialog.DialogButtonData
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Tests the button layout of the two Hide Recovery Password dialogs, which decides where a quick
 * second tap on the first dialog's Continue lands once the final dialog has replaced it.
 */
class HideRecoveryPasswordDialogsTest {

    private val danger = Color.Red
    private var continueCount = 0
    private var hideCount = 0

    private val firstDialog = hideRecoveryPasswordButtons(danger) { continueCount++ }
    private val finalDialog = hideRecoveryPasswordConfirmationButtons(danger) { hideCount++ }

    private fun List<DialogButtonData>.indexOf(resId: Int) = indexOfFirst { it.text == GetString(resId) }

    @Test
    fun `final dialog puts Cancel where the first dialog has Continue`() {
        val continueIndex = firstDialog.indexOf(R.string.theContinue)

        assertEquals(continueIndex, finalDialog.indexOf(android.R.string.cancel))
        assertEquals(1 - continueIndex, finalDialog.indexOf(R.string.yes))
    }

    @Test
    fun `a second tap in Continue's position cancels instead of hiding`() {
        val continueIndex = firstDialog.indexOf(R.string.theContinue)

        firstDialog[continueIndex].onClick()
        finalDialog[continueIndex].onClick()

        assertEquals(1, continueCount)
        assertEquals(0, hideCount)
        assertTrue(finalDialog[continueIndex].dismissOnClick)
    }

    @Test
    fun `Yes hides the password and dismisses the dialog`() {
        val yes = finalDialog[finalDialog.indexOf(R.string.yes)]

        yes.onClick()

        assertEquals(1, hideCount)
        assertTrue(yes.dismissOnClick)
        assertEquals(danger, yes.color)
    }
}
