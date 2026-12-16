package org.thoughtcrime.securesms.groups

import android.content.Context
import android.widget.Toast
import androidx.lifecycle.viewModelScope
import org.session.libsession.utilities.Phrase
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import network.loki.messenger.R
import org.session.libsession.utilities.Address
import org.session.libsession.utilities.StringSubstitutionConstants.COUNT_KEY
import org.session.libsession.utilities.StringSubstitutionConstants.NAME_KEY
import org.session.libsession.utilities.StringSubstitutionConstants.OTHER_NAME_KEY
import org.session.libsession.utilities.recipients.RecipientData
import org.thoughtcrime.securesms.database.RecipientRepository
import org.thoughtcrime.securesms.dependencies.ConfigFactory
import org.thoughtcrime.securesms.pro.ProStatusManager
import org.thoughtcrime.securesms.pro.watchUserProConfig
import org.thoughtcrime.securesms.ui.GetString
import org.thoughtcrime.securesms.util.AvatarUtils

@HiltViewModel(assistedFactory = InviteMembersViewModel.Factory::class)
class InviteMembersViewModel @AssistedInject constructor(
    @Assisted private val groupAddress: Address.Group?,
    @Assisted private val excludingAccountIDs: Set<Address.Conversable>,
    @param:ApplicationContext private val context: Context,
    configFactory: ConfigFactory,
    avatarUtils: AvatarUtils,
    proStatusManager: ProStatusManager,
    recipientRepository: RecipientRepository,
    private val groupMemberLimits: GroupMemberLimits,
    private val groupAdminProofRefresher: GroupAdminProofRefresher,
) : SelectContactsViewModel(
    configFactory = configFactory,
    excludingAccountIDs = excludingAccountIDs,
    contactFiltering = SelectContactsViewModel.Factory.defaultFiltering,
    avatarUtils = avatarUtils,
    proStatusManager = proStatusManager,
    recipientRepository = recipientRepository,
    context = context
) {

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState

    private val footerCollapsed = MutableStateFlow(false)
    private val showInviteContactsDialog = MutableStateFlow(false)

    // Only inviting to a group has a member limit.
    private val group: StateFlow<RecipientData.Group?> = (groupAddress
        ?.let { address -> recipientRepository.observeRecipient(address).map { it.data as? RecipientData.Group } }
        ?: flowOf(null))
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // Whether we hold a proof we could write into the group, read off the main thread whenever the
    // group or our Pro config changes, so a proof that was still loading is picked up when it lands.
    private val hasProConfig: StateFlow<Boolean> = combine(group, configFactory.watchUserProConfig()) { group, _ ->
        group?.isAdmin == true && groupMemberLimits.hasProofForGroups()
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    init {
        viewModelScope.launch {
            combine(selectedContacts, footerCollapsed) { selected, isCollapsed ->
                buildFooterState(selected, isCollapsed)
            }.collect { footer ->
                _uiState.update { it.copy(footer = footer) }
            }
        }

        viewModelScope.launch {
            combine(selectedContacts, group, hasProConfig) { selected, group, _ ->
                limitState(selected.size, group)
            }.collect { (capacity, action) ->
                _uiState.update { it.copy(memberCount = capacity, addAction = action) }
            }
        }

        viewModelScope.launch {
            combine(selectedContacts, showInviteContactsDialog) { selected, showDialog ->
                buildInviteContactsDialogState(showDialog, selected)
            }.collect { state ->
                _uiState.update { it.copy(inviteContactsDialog = state) }
            }
        }
    }

    private fun buildFooterState(
        selected: Set<SelectedContact>,
        isCollapsed: Boolean
    ): CollapsibleFooterState {
        val count = selected.size
        val visible = count > 0
        val title = if (count == 0) GetString("")
        else GetString(
            context.resources.getQuantityString(R.plurals.contactSelected, count, count)
        )

        return CollapsibleFooterState(
            visible = visible,
            collapsed = if (!visible) false else isCollapsed,
            footerActionTitle = title
        )
    }

    private fun buildInviteContactsDialogState(
        visible: Boolean,
        selected: Set<SelectedContact>,
    ): InviteContactsDialogState {
        val count = selected.size
        val sortedMembers = selected.sortedBy { it.address }
        val firstMember = sortedMembers.firstOrNull()

        val body: CharSequence = when (count) {
            1 -> {
                if (firstMember != null && firstMember.name.isNotEmpty()) {
                    Phrase.from(context, R.string.membersInviteShareDescription)
                        .put(NAME_KEY, firstMember?.name)
                        .format()
                } else {
                    context.getString(R.string.shareGroupMessageHistory)
                }
            }
            2 -> {
                val secondMember = sortedMembers.elementAtOrNull(1)?.name
                Phrase.from(context, R.string.membersInviteShareDescriptionTwo)
                    .put(NAME_KEY, firstMember?.name)
                    .put(OTHER_NAME_KEY, secondMember)
                    .format()
            }

            0 -> ""
            else -> Phrase.from(context, R.string.membersInviteShareDescriptionMultiple)
                .put(NAME_KEY, firstMember?.name)
                .put(COUNT_KEY, count - 1)
                .format()
        }

        val inviteText =
            context.resources.getQuantityString(R.plurals.membersInviteSend, count, count)

        return InviteContactsDialogState(
            visible = visible,
            inviteContactsBody = body,
            inviteText = inviteText
        )
    }

    fun toggleFooter() {
        footerCollapsed.update { !it }
    }

    // The upgrade goes first, so the invite that follows fits the group's new limit.
    private fun confirmUpgradeGroup() {
        _uiState.update { it.copy(upgradeGroupConfirmation = null) }
        val groupId = groupAddress?.accountId ?: return
        viewModelScope.launch {
            val upgraded = withContext(Dispatchers.Default) { groupAdminProofRefresher.upgradeGroup(groupId) }
            if (upgraded) {
                toggleInviteContactsDialog(true)
            } else {
                Toast.makeText(context, R.string.errorUnknown, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Runs when the larger-groups Pro CTA closes, which may be after buying Pro from it. The selection
     * is still held, so with a proof we can now write the group is upgraded, after the usual
     * confirmation, and then invited; while the new plan's proof isn't usable yet, the admin is told
     * so and can try again once it is.
     */
    private fun continueAfterLargerGroupsCTA() {
        viewModelScope.launch {
            // Read again rather than from the state flow, which may not have caught up with a
            // purchase made a moment ago.
            val hasProof = withContext(Dispatchers.Default) {
                group.value?.isAdmin == true && groupMemberLimits.hasProofForGroups()
            }
            val (_, action) = limitState(selectedContacts.value.size, group.value, hasProof)
            when (afterLargerGroupsCTA(action)) {
                AfterLargerGroupsCTA.INVITE -> toggleInviteContactsDialog(true)
                AfterLargerGroupsCTA.CONFIRM_UPGRADE -> _uiState.update {
                    it.copy(upgradeGroupConfirmation = groupMemberLimits.proLimit)
                }
                AfterLargerGroupsCTA.CHECKING_PRO_STATUS -> Toast.makeText(
                    context,
                    R.string.checkingProStatusContinue,
                    Toast.LENGTH_SHORT
                ).show()
                null -> Unit
            }
        }
    }

    private fun limitState(
        selected: Int,
        group: RecipientData.Group?,
        hasProConfig: Boolean = this.hasProConfig.value,
    ): Pair<GroupMemberCount?, AddMembersAction> {
        val status = group?.memberLimit ?: return null to AddMembersAction.Add
        val canRaise = canRaiseGroupLimit(
            isAdmin = group.isAdmin,
            proEnabled = groupMemberLimits.proEnabled,
            groupIsPro = status.pro,
            planActive = groupMemberLimits.planActive,
        )
        val upgradeLimit = groupUpgradeLimit(
            isAdmin = group.isAdmin,
            groupIsPro = status.pro,
            hasProConfig = hasProConfig,
            proLimit = groupMemberLimits.proLimit,
        )
        val pendingUpgradeLimit = pendingGroupUpgradeLimit(
            isAdmin = group.isAdmin,
            proEnabled = groupMemberLimits.proEnabled,
            groupIsPro = status.pro,
            hasProConfig = hasProConfig,
            planActive = groupMemberLimits.planActive,
            proLimit = groupMemberLimits.proLimit,
        )
        return GroupMemberCount(count = status.count + selected, limit = status.limit) to
                addMembersAction(status, selected, canRaise, upgradeLimit, pendingUpgradeLimit)
    }

    private fun onInviteClicked() {
        // Worked out again rather than read from the UI state, which an account ID entered just
        // now hasn't reached yet.
        val (memberCount, action) = limitState(selectedContacts.value.size, group.value)
        val limit = memberCount?.limit ?: 0

        when (action) {
            AddMembersAction.Add -> toggleInviteContactsDialog(true)

            is AddMembersAction.UpgradeGroup -> _uiState.update {
                it.copy(upgradeGroupConfirmation = groupMemberLimits.proLimit)
            }

            is AddMembersAction.UpgradeToPro -> _uiState.update {
                it.copy(largerGroupsCTA = LargerGroupsCTAState(expired = groupMemberLimits.planExpired, limit = limit))
            }

            is AddMembersAction.ProLoading -> Toast.makeText(
                context,
                R.string.checkingProStatusContinue,
                Toast.LENGTH_SHORT
            ).show()

            // The picker's button is disabled over the limit, so only an account ID entered on its
            // own screen, which has no such button, gets here.
            is AddMembersAction.OverLimit -> Toast.makeText(
                context,
                groupMemberLimitMessage(context, limit),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    fun onSearchFocusChanged(isFocused: Boolean) {
        _uiState.update { it.copy(isSearchFocused = isFocused) }
    }

    fun toggleInviteContactsDialog(visible: Boolean) {
        showInviteContactsDialog.value = visible
    }

    fun removeSearchState(clearSelection: Boolean) {
        onSearchFocusChanged(false)
        onSearchQueryChanged("")

        if (clearSelection) {
            clearSelection()
        }
    }

    fun sendCommand(command: Commands) {
        when (command) {
            is Commands.ToggleFooter -> toggleFooter()

            is Commands.CloseFooter,
            Commands.ClearSelection -> clearSelection()

            is Commands.ContactItemClick -> onContactItemClicked(command.address)

            is Commands.HandleAccountId -> {
                setManuallySelectedAddress(command.address)
                onInviteClicked()
            }

            is Commands.InviteClicked -> onInviteClicked()

            is Commands.HideLargerGroupsCTA -> {
                _uiState.update { it.copy(largerGroupsCTA = null) }
                continueAfterLargerGroupsCTA()
            }

            is Commands.DismissUpgradeGroup -> _uiState.update { it.copy(upgradeGroupConfirmation = null) }

            is Commands.ConfirmUpgradeGroup -> confirmUpgradeGroup()

            is Commands.DismissSendInviteDialog -> toggleInviteContactsDialog(false)

            is Commands.ShowSendInviteDialog -> toggleInviteContactsDialog(true)

            is Commands.SearchFocusChange -> onSearchFocusChanged(command.focus)

            is Commands.SearchQueryChange -> onSearchQueryChanged(command.query)

            is Commands.RemoveSearchState -> removeSearchState(command.clearSelection)
        }
    }

    sealed interface Commands {
        data object ToggleFooter : Commands

        data object CloseFooter : Commands

        data object ShowSendInviteDialog : Commands

        data object DismissSendInviteDialog : Commands

        data object ClearSelection : Commands

        /** The invite button was tapped, which may be refused because of the member limit. */
        data object InviteClicked : Commands

        data object HideLargerGroupsCTA : Commands

        data object ConfirmUpgradeGroup : Commands

        data object DismissUpgradeGroup : Commands

        data class HandleAccountId(val address : Address.Conversable) : Commands

        data class ContactItemClick(val address: Address.Conversable) : Commands

        data class SearchFocusChange(val focus: Boolean) : Commands

        data class SearchQueryChange(val query: String) : Commands

        data class RemoveSearchState(val clearSelection: Boolean) : Commands
    }


    data class UiState(
        val isSearchFocused: Boolean = false,
        val ongoingAction: String? = null,

        val inviteContactsDialog: InviteContactsDialogState = InviteContactsDialogState(),
        val footer: CollapsibleFooterState = CollapsibleFooterState(),

        /** The group's size with the selection added, and its limit, when inviting to a group. */
        val memberCount: GroupMemberCount? = null,
        val addAction: AddMembersAction = AddMembersAction.Add,
        val largerGroupsCTA: LargerGroupsCTAState? = null,
        /** The limit the group will have, while the admin is asked to confirm upgrading it. */
        val upgradeGroupConfirmation: Int? = null,
    )

    data class GroupMemberCount(val count: Int, val limit: Int)

    data class InviteContactsDialogState(
        val visible: Boolean = false,
        val inviteContactsBody: CharSequence = "",
        val inviteText: String = "",
    )

    data class CollapsibleFooterState(
        val visible: Boolean = false,
        val collapsed: Boolean = false,
        val footerActionTitle: GetString = GetString("")
    )

    @AssistedFactory
    interface Factory {
        fun create(
            groupAddress: Address.Group? = null,
            excludingAccountIDs: Set<Address.Conversable> = emptySet(),
        ): InviteMembersViewModel
    }
}