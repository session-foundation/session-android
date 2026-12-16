package org.thoughtcrime.securesms.home.startconversation.group

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.rememberNestedScrollInteropConnection
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import network.loki.messenger.R
import org.session.libsession.utilities.Address
import org.session.libsession.utilities.Address.Companion.toConversableAddress
import org.session.libsession.utilities.Phrase
import org.session.libsession.utilities.StringSubstitutionConstants.ICON_KEY
import org.session.libsession.utilities.StringSubstitutionConstants.LIMIT_KEY
import org.thoughtcrime.securesms.groups.AddMembersAction
import org.thoughtcrime.securesms.groups.ContactItem
import org.thoughtcrime.securesms.groups.CreateGroupProNote
import org.thoughtcrime.securesms.groups.NewGroupLimitState
import org.thoughtcrime.securesms.groups.compose.GroupMemberCapacity
import org.thoughtcrime.securesms.groups.compose.multiSelectMemberList
import org.thoughtcrime.securesms.ui.BottomFadingEdgeBox
import org.thoughtcrime.securesms.ui.LargerGroupsProCTA
import org.thoughtcrime.securesms.ui.LoadingArcOr
import org.thoughtcrime.securesms.ui.ProBadge
import org.thoughtcrime.securesms.ui.ProBadgeText
import org.thoughtcrime.securesms.ui.SearchBar
import org.thoughtcrime.securesms.ui.components.AccentOutlineButton
import org.thoughtcrime.securesms.ui.components.BackAppBar
import org.thoughtcrime.securesms.ui.components.SessionOutlinedTextField
import org.thoughtcrime.securesms.ui.components.SmallCircularProgressIndicator
import org.thoughtcrime.securesms.ui.dialog.LinkAlertDialog
import org.thoughtcrime.securesms.ui.qaTag
import org.thoughtcrime.securesms.ui.theme.LocalColors
import org.thoughtcrime.securesms.ui.theme.LocalDimensions
import org.thoughtcrime.securesms.ui.theme.LocalType
import org.thoughtcrime.securesms.ui.theme.PreviewTheme
import org.thoughtcrime.securesms.ui.theme.primaryBlue
import org.thoughtcrime.securesms.util.AvatarUIData
import org.thoughtcrime.securesms.util.AvatarUIElement


@Composable
fun CreateGroupScreen(
    fromLegacyGroupId: String?,
    onNavigateToConversationScreen: (address: Address.Conversable) -> Unit,
    onBack: () -> Unit,
    onClose: () -> Unit,
) {
    val viewModel = hiltViewModel<CreateGroupViewModel, CreateGroupViewModel.Factory> { factory ->
        factory.create(fromLegacyGroupId)
    }

    val context = LocalContext.current

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is CreateGroupEvent.NavigateToConversation -> {
                    onNavigateToConversationScreen(event.address)
                    onClose()
                }

                is CreateGroupEvent.Error -> {
                    Toast.makeText(context, event.message, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    CreateGroup(
        groupName = viewModel.groupName.collectAsState().value,
        onGroupNameChanged = viewModel::onGroupNameChanged,
        groupNameError = viewModel.groupNameError.collectAsState().value,
        contactSearchQuery = viewModel.searchQuery.collectAsState().value,
        onContactSearchQueryChanged = viewModel::onSearchQueryChanged,
        onContactSearchQueryClear = { viewModel.onSearchQueryChanged("") },
        onContactItemClicked = viewModel::onContactItemClicked,
        showLoading = viewModel.isLoading.collectAsState().value,
        items = viewModel.contacts.collectAsState().value,
        hasContacts = viewModel.hasContacts.collectAsState().value,
        onCreateClicked = viewModel::onCreateClicked,
        onBack = onBack,
        limitState = viewModel.limitState.collectAsState().value,
    )

    viewModel.largerGroupsCTA.collectAsState().value?.let { cta ->
        LargerGroupsProCTA(
            expired = cta.expired,
            limit = cta.limit,
            onDismissRequest = viewModel::onDismissLargerGroupsCTA,
        )
    }

    // Dialogs
    val urlDialog by viewModel.urlDialog.collectAsState()
    if (urlDialog != null) {
        LinkAlertDialog(
            data = urlDialog!!,
            onDismissRequest = viewModel::onDismissUrlDialog,
            openOrJoinCommunity = viewModel::openOrJoinCommunity,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreateGroup(
    groupName: String,
    onGroupNameChanged: (String) -> Unit,
    groupNameError: String,
    contactSearchQuery: String,
    onContactSearchQueryChanged: (String) -> Unit,
    onContactSearchQueryClear: () -> Unit,
    onContactItemClicked: (address: Address) -> Unit,
    showLoading: Boolean,
    items: List<ContactItem>,
    hasContacts: Boolean?,
    onCreateClicked: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    limitState: NewGroupLimitState? = null,
) {
    val focusManager = LocalFocusManager.current

    Scaffold(
        containerColor = LocalColors.current.backgroundSecondary,
        topBar = {
            BackAppBar(
                title = stringResource(id = R.string.groupCreate),
                backgroundColor = LocalColors.current.backgroundSecondary,
                onBack = onBack,
                windowInsets = WindowInsets(0, 0, 0, 0), // Insets handled by the dialog
            )
        },
    ) { paddings ->
        Column(
            modifier = modifier.padding(paddings).consumeWindowInsets(paddings),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(modifier = Modifier.height(LocalDimensions.current.smallSpacing))

            SessionOutlinedTextField(
                text = groupName,
                onChange = onGroupNameChanged,
                placeholder = stringResource(R.string.groupNameEnter),
                textStyle = LocalType.current.base,
                modifier = Modifier.padding(horizontal = LocalDimensions.current.spacing)
                    .qaTag(R.string.AccessibilityId_groupNameEnter),
                error = groupNameError.takeIf { it.isNotBlank() },
                enabled = !showLoading,
                innerPadding = PaddingValues(LocalDimensions.current.smallSpacing),
                onContinue = focusManager::clearFocus
            )

            Spacer(modifier = Modifier.height(LocalDimensions.current.smallSpacing))

            if (limitState != null) {
                GroupMemberCapacity(
                    count = limitState.count,
                    limit = limitState.limit,
                    modifier = Modifier.padding(horizontal = LocalDimensions.current.spacing),
                )

                Spacer(modifier = Modifier.height(LocalDimensions.current.xxsSpacing))
            }

            SearchBar(
                query = contactSearchQuery,
                onValueChanged = onContactSearchQueryChanged,
                onClear = onContactSearchQueryClear,
                placeholder = stringResource(R.string.searchContacts),
                modifier = Modifier.padding(horizontal = LocalDimensions.current.spacing)
                    .qaTag(R.string.AccessibilityId_groupNameSearch),
                enabled = !showLoading
            )

            Spacer(modifier = Modifier.height(LocalDimensions.current.smallSpacing))

            BottomFadingEdgeBox(
                modifier = Modifier.weight(1f)
                    .nestedScroll(rememberNestedScrollInteropConnection()),
                fadingColor = LocalColors.current.backgroundSecondary
            ) { bottomContentPadding ->
                if(hasContacts == null){
                    SmallCircularProgressIndicator(
                        modifier = Modifier.padding(top = LocalDimensions.current.spacing)
                            .align(Alignment.TopCenter),
                    )
                }
                else if(!hasContacts && contactSearchQuery.isEmpty()){
                    Text(
                        modifier = Modifier.fillMaxWidth()
                            .padding(top = LocalDimensions.current.xsSpacing),
                        text = stringResource(R.string.contactNone),
                        textAlign = TextAlign.Center,
                        style = LocalType.current.base.copy(color = LocalColors.current.textSecondary)
                    )
                } else {
                    LazyColumn(
                        contentPadding = PaddingValues(bottom = bottomContentPadding)
                    ) {
                        multiSelectMemberList(
                            contacts = items,
                            onContactItemClicked = onContactItemClicked,
                            enabled = !showLoading
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(LocalDimensions.current.xsSpacing))

            val action = limitState?.action ?: AddMembersAction.Add
            // A creator whose proof is still loading sees the button their Pro will give them, and is
            // told on tapping it that their Pro status is being checked.
            val createsProGroup = action is AddMembersAction.ProLoading || limitState?.createAsPro == true

            val proNote = limitState?.proNote
            if (proNote != null) {
                Text(
                    text = when (proNote) {
                        CreateGroupProNote.Visibility -> stringResource(R.string.proGroupCreateDescription)
                        is CreateGroupProNote.Hint -> Phrase.from(LocalContext.current, R.string.proGroupCreateHint)
                            .put(LIMIT_KEY, proNote.limit)
                            .format()
                            .toString()
                    },
                    modifier = Modifier
                        .padding(
                            start = LocalDimensions.current.spacing,
                            end = LocalDimensions.current.spacing,
                            bottom = LocalDimensions.current.xxsSpacing,
                        )
                        .qaTag(
                            when (proNote) {
                                CreateGroupProNote.Visibility -> R.string.qa_create_pro_group_description
                                is CreateGroupProNote.Hint -> R.string.qa_create_pro_group_hint
                            }
                        ),
                    textAlign = TextAlign.Center,
                    style = LocalType.current.small,
                    color = LocalColors.current.textSecondary,
                )
            }

            AccentOutlineButton(
                onClick = onCreateClicked,
                enabled = !showLoading && action !is AddMembersAction.OverLimit,
                modifier = Modifier
                    .padding(horizontal = LocalDimensions.current.spacing)
                    .qaTag(R.string.AccessibilityId_groupCreate)
            ) {
                LoadingArcOr(
                    loading = showLoading
                ) {
                    when {
                        action is AddMembersAction.OverLimit -> Text(
                            pluralStringResource(R.plurals.groupMemberLimitOver, action.over, action.over)
                        )
                        action is AddMembersAction.UpgradeToPro -> ProBadgeText(
                            text = stringResource(R.string.upgradeTo),
                            textStyle = LocalTextStyle.current,
                        )
                        createsProGroup -> CreateProGroupLabel()
                        else -> Text(stringResource(R.string.create))
                    }
                }
            }

            Spacer(modifier = Modifier.height(LocalDimensions.current.xsSpacing))
        }

    }

}

@Preview
@Composable
private fun CreateGroupPreview(
) {
    val random = "05abcd1234abcd1234abcd1234abcd1234abcd1234abcd1234abcd1234abcd1234"
    val previewMembers = listOf(
        ContactItem(address = random.toConversableAddress(), name = "Alice", selected = false,
            showProBadge = true,
            avatarUIData = AvatarUIData(
                listOf(
                    AvatarUIElement(
                        name = "TOTO",
                        color = primaryBlue
                    )
                )
            ),
        ),
        ContactItem(address = random.toConversableAddress(), name = "Bob", selected = true,
            showProBadge = false,
            avatarUIData = AvatarUIData(
                listOf(
                    AvatarUIElement(
                        name = "TOTO",
                        color = primaryBlue
                    )
                )
            ),
        ),
    )

    PreviewTheme {
        CreateGroup(
            groupName = "",
            onGroupNameChanged = {},
            groupNameError = "",
            contactSearchQuery = "",
            onContactSearchQueryChanged = {},
            onContactSearchQueryClear = {},
            onContactItemClicked = {},
            showLoading = false,
            items = previewMembers,
            hasContacts = true,
            onCreateClicked = {},
            onBack = {},
            modifier = Modifier.background(LocalColors.current.backgroundSecondary),
        )
    }

}

@Preview
@Composable
private fun CreateEmptyGroupPreview(
) {
    val previewMembers = emptyList<ContactItem>()

    PreviewTheme {
        CreateGroup(
            groupName = "",
            onGroupNameChanged = {},
            groupNameError = "",
            contactSearchQuery = "",
            onContactSearchQueryChanged = {},
            onContactSearchQueryClear = {},
            onContactItemClicked = {},
            showLoading = false,
            items = previewMembers,
            hasContacts = false,
            onCreateClicked = {},
            onBack = {},
            modifier = Modifier.background(LocalColors.current.backgroundSecondary),
        )
    }
}

@Preview
@Composable
private fun CreateEmptyGroupPreviewWithSearch(
) {
    val previewMembers = emptyList<ContactItem>()

    PreviewTheme {
        CreateGroup(
            groupName = "",
            onGroupNameChanged = {},
            groupNameError = "",
            contactSearchQuery = "Test",
            onContactSearchQueryChanged = {},
            onContactSearchQueryClear = {},
            onContactItemClicked = {},
            showLoading = false,
            items = previewMembers,
            hasContacts = true,
            onCreateClicked = {},
            onBack = {},
            modifier = Modifier.background(LocalColors.current.backgroundSecondary),
        )
    }
}

/** "Create [PRO] Group", with the PRO badge where the string places it. */
@Composable
private fun CreateProGroupLabel() {
    val marker = "\uFFFC"
    val label = Phrase.from(LocalContext.current, R.string.proGroupCreate)
        .put(ICON_KEY, marker)
        .format()
        .toString()
    val before = label.substringBefore(marker).trimEnd()
    val after = label.substringAfter(marker, missingDelimiterValue = "").trimStart()
    val style = LocalTextStyle.current

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(style.lineHeight.value.dp * 0.2f),
    ) {
        if (before.isNotEmpty()) Text(before)
        ProBadge(
            modifier = Modifier
                .height(style.lineHeight.value.dp * 0.8f)
                .qaTag(R.string.qa_create_group_pro_badge)
        )
        if (after.isNotEmpty()) Text(after)
    }
}
