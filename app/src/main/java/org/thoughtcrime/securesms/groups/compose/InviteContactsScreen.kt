package org.thoughtcrime.securesms.groups.compose

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import network.loki.messenger.R
import org.session.libsession.utilities.Address.Companion.toConversableAddress
import org.thoughtcrime.securesms.groups.AddMembersAction
import org.thoughtcrime.securesms.groups.ContactItem
import org.thoughtcrime.securesms.groups.InviteMembersViewModel
import org.thoughtcrime.securesms.groups.InviteMembersViewModel.Commands.CloseFooter
import org.thoughtcrime.securesms.groups.InviteMembersViewModel.Commands.ContactItemClick
import org.thoughtcrime.securesms.groups.InviteMembersViewModel.Commands.DismissSendInviteDialog
import org.thoughtcrime.securesms.groups.InviteMembersViewModel.Commands.RemoveSearchState
import org.thoughtcrime.securesms.groups.InviteMembersViewModel.Commands.SearchFocusChange
import org.thoughtcrime.securesms.groups.InviteMembersViewModel.Commands.SearchQueryChange
import org.thoughtcrime.securesms.groups.InviteMembersViewModel.Commands.HideLargerGroupsCTA
import org.thoughtcrime.securesms.groups.InviteMembersViewModel.Commands.InviteClicked
import org.thoughtcrime.securesms.groups.InviteMembersViewModel.Commands.ToggleFooter
import org.thoughtcrime.securesms.ui.CollapsibleFooterActionData
import org.thoughtcrime.securesms.ui.CollapsibleFooterItemData
import org.thoughtcrime.securesms.ui.LargerGroupsProCTA
import org.thoughtcrime.securesms.ui.GetString
import org.thoughtcrime.securesms.ui.adaptive.getAdaptiveInfo
import org.thoughtcrime.securesms.ui.theme.LocalColors
import org.thoughtcrime.securesms.ui.theme.LocalDimensions
import org.thoughtcrime.securesms.ui.theme.LocalType
import org.thoughtcrime.securesms.ui.theme.PreviewTheme
import org.thoughtcrime.securesms.ui.theme.primaryBlue
import org.thoughtcrime.securesms.util.AvatarUIData
import org.thoughtcrime.securesms.util.AvatarUIElement

@Composable
fun InviteContactsScreen(
    viewModel: InviteMembersViewModel,
    onDoneClicked: (shareHistory: Boolean) -> Unit,
    onBack: () -> Unit,
    banner: @Composable () -> Unit = {},
    forCommunity: Boolean = false,
) {
    InviteContacts(
        contacts = viewModel.contacts.collectAsState().value,
        uiState = viewModel.uiState.collectAsState().value,
        searchQuery = viewModel.searchQuery.collectAsState().value,
        hasContacts = viewModel.hasContacts.collectAsState().value,
        onDoneClicked = onDoneClicked,
        onBack = onBack,
        banner = banner,
        sendCommand = viewModel::sendCommand,
        forCommunity = forCommunity
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InviteContacts(
    contacts: List<ContactItem>,
    uiState: InviteMembersViewModel.UiState,
    searchQuery: String,
    hasContacts: Boolean,
    onDoneClicked: (shareHistory: Boolean) -> Unit,
    onBack: () -> Unit,
    banner: @Composable () -> Unit = {},
    sendCommand: (command: InviteMembersViewModel.Commands) -> Unit,
    forCommunity: Boolean = false
) {

    val searchFocused = uiState.isSearchFocused
    val isLandscape = getAdaptiveInfo().isLandscape

    val resources = LocalResources.current
    val addAction = uiState.addAction
    val trayItems = listOf(
        CollapsibleFooterItemData(
            label = GetString(resources.getString(R.string.membersInvite)),
            buttonLabel = GetString(
                when (addAction) {
                    AddMembersAction.Add -> resources.getString(R.string.membersInviteTitle)
                    is AddMembersAction.UpgradeToPro,
                    is AddMembersAction.UpgradeGroup,
                    is AddMembersAction.ProLoading -> resources.getString(R.string.upgradeTo)
                    is AddMembersAction.OverLimit -> resources.getQuantityString(
                        R.plurals.groupMemberLimitOver, addAction.over, addAction.over
                    )
                }
            ),
            isDanger = false,
            enabled = addAction !is AddMembersAction.OverLimit,
            // UI tests find the button by one id, whatever its label says.
            buttonQaSuffix = "invite",
            showProBadge = addAction is AddMembersAction.UpgradeToPro ||
                    addAction is AddMembersAction.UpgradeGroup ||
                    addAction is AddMembersAction.ProLoading,
            onClick = {
                if (forCommunity) onDoneClicked(false) // Community does not need the dialog
                else sendCommand(InviteClicked)
            }
        )
    )

    val handleBack: () -> Unit = {
        when {
            searchFocused -> sendCommand(RemoveSearchState(false))
            else -> onBack()
        }
    }

    val header: @Composable (Modifier) -> Unit = { modifier ->
        MembersSearchHeader(
            searchFocused = searchFocused,
            searchQuery = searchQuery,
            onQueryChange = { sendCommand(SearchQueryChange(it)) },
            onClear = { sendCommand(SearchQueryChange("")) },
            onFocusChanged = { sendCommand(SearchFocusChange(it)) },
            modifier = modifier
        )
    }


    // Intercept system back
    BackHandler(enabled = true) { handleBack() }

    BaseManageGroupScreen(
        title = stringResource(id = R.string.membersInvite),
        onBack = handleBack,
        enableCollapsingTopBarInLandscape = true,
        collapseTopBar = searchFocused,
        bottomBar = {
            CollapsibleFooterBottomBar(
                footer = CollapsibleFooterActionData(
                    title = uiState.footer.footerActionTitle,
                    collapsed = uiState.footer.collapsed,
                    visible = uiState.footer.visible,
                    items = trayItems
                ),
                onToggle = { sendCommand(ToggleFooter) },
                onClose = { sendCommand(CloseFooter) }
            )
        }
    ) { paddingValues ->

        Column(
            modifier = Modifier
                .padding(paddingValues)
                .consumeWindowInsets(paddingValues),
        ) {

            uiState.memberCount?.takeIf { !searchFocused }?.let {
                GroupMemberCapacity(
                    count = it.count,
                    limit = it.limit,
                    modifier = Modifier.padding(
                        start = LocalDimensions.current.smallSpacing,
                        end = LocalDimensions.current.smallSpacing,
                        bottom = LocalDimensions.current.smallSpacing,
                    ),
                )
            }

            if (!isLandscape && hasContacts) {
                header(Modifier)
            }

            val scrollState = rememberLazyListState()

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                if (!hasContacts && searchQuery.isEmpty()) {
                    Text(
                        text = stringResource(id = R.string.membersInviteNoContacts),
                        modifier = Modifier
                            .align(Alignment.TopCenter),
                        textAlign = TextAlign.Center,
                        style = LocalType.current.base.copy(color = LocalColors.current.textSecondary)
                    )
                } else {
                    LazyColumn(
                        state = scrollState,
                        contentPadding = PaddingValues(bottom = LocalDimensions.current.spacing),
                    ) {
                        if (isLandscape && hasContacts) {
                            stickyHeader { header(Modifier) }
                        }

                        multiSelectMemberList(
                            contacts = contacts,
                            onContactItemClicked = { address -> sendCommand(ContactItemClick(address)) },
                        )
                    }
                }
            }
        }
    }

    uiState.upgradeGroupConfirmation?.let { limit ->
        UpgradeGroupConfirmation(
            limit = limit,
            onConfirm = { sendCommand(InviteMembersViewModel.Commands.ConfirmUpgradeGroup) },
            onDismiss = { sendCommand(InviteMembersViewModel.Commands.DismissUpgradeGroup) },
        )
    }

    uiState.largerGroupsCTA?.let { cta ->
        LargerGroupsProCTA(
            expired = cta.expired,
            limit = cta.limit,
            onDismissRequest = { sendCommand(HideLargerGroupsCTA) }
        )
    }

    if (uiState.inviteContactsDialog.visible) {
        InviteMembersDialog(
            state = uiState.inviteContactsDialog,
            onInviteClicked = onDoneClicked,
            onDismiss = {sendCommand(DismissSendInviteDialog) }
        )
    }
}

@Preview
@Composable
private fun PreviewSelectContacts() {
    val random = "05abcd1234abcd1234abcd1234abcd1234abcd1234abcd1234abcd1234abcd1234"
    val contacts = List(20) {
        ContactItem(
            address = random.toConversableAddress(),
            name = "User $it",
            selected = it % 3 == 0,
            showProBadge = true,
            avatarUIData = AvatarUIData(
                listOf(
                    AvatarUIElement(
                        name = "TOTO",
                        color = primaryBlue
                    )
                )
            ),
        )
    }

    PreviewTheme {
        InviteContacts(
            contacts = contacts,
            onDoneClicked = {},
            onBack = {},
            banner = {},
            sendCommand = {},
            uiState = InviteMembersViewModel.UiState(
                footer = InviteMembersViewModel.CollapsibleFooterState(
                    collapsed = false,
                    visible = true,
                    footerActionTitle = GetString("1 Contact Selected")
                )
            ),
            searchQuery = "",
            hasContacts = true
        )
    }
}

@Preview
@Composable
private fun PreviewSelectEmptyContacts() {
    val contacts = emptyList<ContactItem>()

    PreviewTheme {
        InviteContacts(
            contacts = contacts,
            onDoneClicked = {},
            onBack = {},
            banner = {},
            sendCommand = {},
            uiState = InviteMembersViewModel.UiState(
                footer = InviteMembersViewModel.CollapsibleFooterState(
                    collapsed = true,
                    visible = false,
                    footerActionTitle = GetString("")
                )
            ),
            searchQuery = "Test",
            hasContacts = false
        )
    }
}

@Preview
@Composable
private fun PreviewSelectEmptyContactsWithSearch() {
    val contacts = emptyList<ContactItem>()

    PreviewTheme {
        InviteContacts(
            contacts = contacts,
            onDoneClicked = {},
            onBack = {},
            banner = {},
            sendCommand = {},
            uiState = InviteMembersViewModel.UiState(
                footer = InviteMembersViewModel.CollapsibleFooterState(
                    collapsed = true,
                    visible = false,
                    footerActionTitle = GetString("")
                )
            ),
            searchQuery = "",
            hasContacts = false
        )
    }
}

