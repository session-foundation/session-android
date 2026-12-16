package org.thoughtcrime.securesms.groups.compose

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import network.loki.messenger.R
import org.session.libsession.utilities.Phrase
import org.session.libsession.utilities.StringSubstitutionConstants.LIMIT_KEY
import org.thoughtcrime.securesms.ui.GetString
import org.thoughtcrime.securesms.ui.components.annotatedStringResource
import org.thoughtcrime.securesms.ui.dialog.AlertDialog
import org.thoughtcrime.securesms.ui.dialog.DialogButtonData
import org.thoughtcrime.securesms.ui.theme.LocalColors

/**
 * Asks an admin to confirm upgrading a group with their Pro, which shows every member that they have
 * Pro. [limit] is the limit the group will have.
 */
@Composable
fun UpgradeGroupConfirmation(
    limit: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = annotatedStringResource(R.string.proGroupUpgrade),
        text = annotatedStringResource(
            Phrase.from(LocalContext.current, R.string.proGroupUpgradeDescription)
                .put(LIMIT_KEY, limit)
                .format()
        ),
        buttons = listOf(
            DialogButtonData(
                text = GetString(stringResource(R.string.upgrade)),
                qaTag = stringResource(R.string.qa_upgrade_group_confirm_button),
                color = LocalColors.current.accentText,
                onClick = onConfirm,
            ),
            DialogButtonData(
                text = GetString(stringResource(R.string.cancel)),
                onClick = onDismiss,
            ),
        ),
    )
}

/**
 * Asks an admin to confirm removing their Pro from a group. [limit] is the limit the group returns to
 * unless another admin's proof keeps it Pro.
 */
@Composable
fun RemoveGroupProConfirmation(
    limit: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = annotatedStringResource(R.string.proGroupRemove),
        text = annotatedStringResource(
            Phrase.from(LocalContext.current, R.string.proGroupRemoveDescription)
                .put(LIMIT_KEY, limit)
                .format()
        ),
        buttons = listOf(
            DialogButtonData(
                text = GetString(stringResource(R.string.remove)),
                qaTag = stringResource(R.string.qa_remove_group_pro_confirm_button),
                color = LocalColors.current.danger,
                onClick = onConfirm,
            ),
            DialogButtonData(
                text = GetString(stringResource(R.string.cancel)),
                onClick = onDismiss,
            ),
        ),
    )
}
