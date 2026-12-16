package org.thoughtcrime.securesms.preferences

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.canhub.cropper.CropImage
import com.canhub.cropper.CropImageView
import org.session.libsession.utilities.Phrase
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import network.loki.messenger.BuildConfig
import network.loki.messenger.R
import network.loki.messenger.libsession_util.util.UserPic
import okio.blackholeSink
import okio.buffer
import okio.source
import org.session.libsession.database.StorageProtocol
import org.session.libsession.database.userAuth
import org.session.libsession.messaging.open_groups.api.CommunityApiExecutor
import org.session.libsession.messaging.open_groups.api.CommunityApiRequest
import org.session.libsession.messaging.open_groups.api.DeleteAllInboxMessagesApi
import org.session.libsession.messaging.open_groups.api.execute
import org.session.libsession.network.model.PathStatus
import org.session.libsession.network.onion.PathManager
import org.session.libsession.utilities.StringSubstitutionConstants.VERSION_KEY
import org.session.libsession.utilities.TextSecurePreferences
import org.session.libsession.utilities.recipients.Recipient
import org.session.libsession.utilities.recipients.displayName
import org.session.libsession.utilities.withMutableUserConfigs
import org.session.libsession.utilities.withUserConfigs
import org.session.libsignal.utilities.ExternalStorageUtil.getImageDir
import org.session.libsignal.utilities.Log
import org.session.libsignal.utilities.NoExternalStorageException
import org.thoughtcrime.securesms.api.snode.DeleteAllMessageApi
import org.thoughtcrime.securesms.api.swarm.SwarmApiExecutor
import org.thoughtcrime.securesms.api.swarm.SwarmApiRequest
import org.thoughtcrime.securesms.api.swarm.execute
import org.thoughtcrime.securesms.attachments.AttachmentProcessor
import org.thoughtcrime.securesms.attachments.AvatarUploadManager
import org.thoughtcrime.securesms.conversation.v2.utilities.TextUtilities.textSizeInBytes
import org.thoughtcrime.securesms.database.RecipientRepository
import org.thoughtcrime.securesms.dependencies.ConfigFactory
import org.thoughtcrime.securesms.mms.MediaConstraints
import org.thoughtcrime.securesms.pro.ProDataState
import org.thoughtcrime.securesms.pro.ProStatus
import org.thoughtcrime.securesms.pro.ProStatusManager
import org.thoughtcrime.securesms.pro.getDefaultSubscriptionStateData
import org.thoughtcrime.securesms.reviews.InAppReviewManager
import org.thoughtcrime.securesms.ui.dialog.SimpleDialogData
import org.thoughtcrime.securesms.util.AnimatedImageUtils
import org.thoughtcrime.securesms.util.AvatarUIData
import org.thoughtcrime.securesms.util.AvatarUtils
import org.thoughtcrime.securesms.util.ClearDataUtils
import org.thoughtcrime.securesms.util.DonationManager
import org.thoughtcrime.securesms.util.DonationManager.Companion.URL_DONATE
import org.thoughtcrime.securesms.util.NetworkConnectivity
import org.thoughtcrime.securesms.util.mapToStateFlow
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Provider

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class SettingsViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val prefs: TextSecurePreferences,
    private val configFactory: ConfigFactory,
    private val connectivity: NetworkConnectivity,
    private val avatarUtils: AvatarUtils,
    private val recipientRepository: RecipientRepository,
    private val proStatusManager: ProStatusManager,
    private val clearDataUtils: ClearDataUtils,
    private val storage: StorageProtocol,
    private val inAppReviewManager: InAppReviewManager,
    private val avatarUploadManager: AvatarUploadManager,
    private val attachmentProcessor: AttachmentProcessor,
    private val donationManager: DonationManager,
    private val pathManager: PathManager,
    private val swarmApiExecutor: SwarmApiExecutor,
    private val deleteAllMessageApiFactory: DeleteAllMessageApi.Factory,
    private val communityApiExecutor: CommunityApiExecutor,
    private val deleteAllInboxMessagesApi: Provider<DeleteAllInboxMessagesApi>,
) : ViewModel() {
    private val TAG = "SettingsViewModel"

    private var tempFile: File? = null

    private val selfRecipient: StateFlow<Recipient> = recipientRepository.observeSelf()
        .mapToStateFlow(viewModelScope, recipientRepository.getSelf(), valueGetter = { it })

    private val _uiState = MutableStateFlow(UIState(
        username = "",
        accountID = selfRecipient.value.address.address,
        pathStatus = PathStatus.BUILDING,
        version = getVersionNumber(),
        recoveryHidden = prefs.getHidePassword(),
        isPostPro = proStatusManager.isPostPro(),
        proDataState = getDefaultSubscriptionStateData(),
    ))
    val uiState: StateFlow<UIState>
        get() = _uiState

    init {
        // observe current user
        viewModelScope.launch {
            selfRecipient
                .collectLatest { recipient ->
                    _uiState.update {
                        it.copy(
                            username = recipient.displayName(attachesBlindedId = false),
                        )
                    }
                }
        }

        // observe subscription status
        viewModelScope.launch {
            proStatusManager.proDataState.collect { state ->
                _uiState.update { it.copy(proDataState = state) }
            }
        }

        // set default dialog ui
        viewModelScope.launch {
            _uiState.update { it.copy(avatarDialogState = getDefaultAvatarDialogState()) }
        }

        viewModelScope.launch {
            proStatusManager.postProLaunchStatus.collect { postPro ->
                _uiState.update { it.copy(isPostPro = postPro) }
            }
        }

        viewModelScope.launch {
            prefs.watchHidePassword().collect { hidden ->
                _uiState.update { it.copy(recoveryHidden = hidden) }
            }
        }

        viewModelScope.launch {
            pathManager.status.collect { status ->
                _uiState.update { it.copy(pathStatus = status) }
            }
        }

        viewModelScope.launch {
            selfRecipient
                .map(avatarUtils::getUIDataFromRecipient)
                .distinctUntilChanged()
                .collectLatest { data ->
                    _uiState.update { it.copy(avatarData = data) }
                }
        }

        // No status refresh here on purpose. Opening the settings LIST is not a reason to ask the
        // backend: this screen renders the Pro row from cached state, and the refresh that matters
        // happens on entering the PRO settings screen, where the user is actually looking at Pro data.
        //
        // Refreshing here fetched for every user who opened settings — including one with no expiry and
        // no proof, who has nothing to refresh — and did so unconditionally, so on a fresh process it
        // also consumed the one unfloored attempt before anything that needed it could.
    }

    private fun getVersionNumber(): CharSequence {
        val gitCommitFirstSixChars = BuildConfig.GIT_HASH.take(6)
        val environment: String = if(BuildConfig.BUILD_TYPE == "release") "" else " - ${prefs.getEnvironment().label}"
        val versionDetails = " ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE} - $gitCommitFirstSixChars) $environment"
        return Phrase.from(context, R.string.updateVersion).put(VERSION_KEY, versionDetails).format()
    }

    fun hasAvatar(): Boolean = selfRecipient.value.avatar != null

    fun createTempFile(): File? {
        try {
            tempFile = File.createTempFile("avatar-capture", ".jpg", getImageDir(context))
        } catch (e: IOException) {
            Log.e("Cannot reserve a temporary avatar capture file.", e)
        } catch (e: NoExternalStorageException) {
            Log.e("Cannot reserve a temporary avatar capture file.", e)
        }

        return tempFile
    }

    fun getTempFile(): File? = tempFile

    fun onAvatarPicked(result: CropImageView.CropResult) {
        when {
            result.isSuccessful -> {
                result.uriContent?.let { uri ->
                    onAvatarPicked(uri)
                } ?: Log.e(TAG, "Cropping successful but uriContent was null")
            }

            result is CropImage.CancelledResult -> {
                Log.i(TAG, "Cropping image was cancelled by the user")
            }

            else -> {
                Log.e(TAG, "Cropping image failed")
            }
        }
    }

    fun onAvatarPicked(uri: Uri) {
        Log.i(TAG,  "Picked a new avatar: $uri")

        viewModelScope.launch {
            try {
                // Query the content resolver for the size of this image
                val contentSize = withContext(Dispatchers.IO) {
                    context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                        ?.use { cursor ->
                            if (cursor.moveToFirst()) {
                                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                                cursor.getLong(sizeIndex)
                            } else {
                                null
                            }
                        }
                        ?: context.contentResolver.openInputStream(uri)!!.source().buffer().use { it.readAll(blackholeSink()) }
                }

                if (contentSize > MediaConstraints.getPushMediaConstraints().getImageMaxSize(context).toLong()) {
                    Log.e(TAG, "Selected avatar image is too large: $contentSize bytes")
                    Toast.makeText(context, R.string.profileDisplayPictureSizeError, Toast.LENGTH_LONG).show()
                    return@launch
                }


                val bytes = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)!!.use {
                        it.readBytes()
                    }
                }

                _uiState.update {
                    it.copy(
                        avatarDialogState = AvatarDialogState.TempAvatar(
                            data = bytes,
                            isAnimated = isAnimated(bytes),
                            hasAvatar = hasAvatar()
                        )
                    )
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Error reading avatar bytes", e)
                Toast.makeText(context, R.string.profileErrorUpdate, Toast.LENGTH_LONG)
                    .show()
            }
        }
    }

    fun onAvatarDialogDismissed() {
        viewModelScope.launch {
            _uiState.update { it.copy(
                avatarDialogState = getDefaultAvatarDialogState(),
                showAvatarDialog = false
            ) } }
    }

    private fun getDefaultAvatarDialogState() = if (hasAvatar()) AvatarDialogState.UserAvatar(
        avatarUtils.getUIDataFromRecipient(selfRecipient.value)
    )
    else AvatarDialogState.NoAvatar

    private fun saveAvatar() {
        val tempAvatar = (uiState.value.avatarDialogState as? AvatarDialogState.TempAvatar)
            ?: return Toast.makeText(context, R.string.profileErrorUpdate, Toast.LENGTH_LONG).show()

        // if the selected avatar is animated but the user isn't pro, show the animated pro CTA
        val allowed = animatedAvatarAllowed(
            postPro = proStatusManager.isPostPro(),
            hasProAccess = selfRecipient.value.isPro,
            planActive = proStatusManager.proDataState.value.type is ProStatus.Active,
        )
        if (tempAvatar.isAnimated && !allowed) {
            showAnimatedProCTA()
            return
        }

        // dismiss avatar dialog
        // we don't want to do it earlier as the animated / pro case above should not close the dialog
        // to give the user a chance ti pick something else
        onAvatarDialogDismissed()

        if (!hasNetworkConnection()) {
            Log.w(TAG, "Cannot update profile picture - no network connection.")
            Toast.makeText(context, R.string.profileErrorUpdate, Toast.LENGTH_LONG).show()
            return
        }

        val onFail: () -> Unit = {
            Log.e(TAG, "Sync failed when uploading profile picture.")
            Toast.makeText(context, R.string.profileErrorUpdate, Toast.LENGTH_LONG).show()
        }

        syncProfilePicture(tempAvatar.data, onFail)
    }


    private fun removeAvatar() {
        // if the user has a temporary avatar selected, clear that and redisplay the default avatar instead
        if (uiState.value.avatarDialogState is AvatarDialogState.TempAvatar) {
            viewModelScope.launch {
                _uiState.update { it.copy(avatarDialogState = getDefaultAvatarDialogState()) }
            }
            return
        }

        // close avatar dialog when removing picture
        onAvatarDialogDismissed()

        // otherwise this action is for removing the existing avatar
        val haveNetworkConnection = connectivity.networkAvailable.value
        if (!haveNetworkConnection) {
            Log.w(TAG, "Cannot remove profile picture - no network connection.")
            Toast.makeText(context, R.string.profileDisplayPictureRemoveError, Toast.LENGTH_LONG).show()
            return
        }

        val onFail: () -> Unit = {
            Log.e(TAG, "Sync failed when removing profile picture.")
            Toast.makeText(context, R.string.profileDisplayPictureRemoveError, Toast.LENGTH_LONG).show()
        }

        val emptyProfilePicture = ByteArray(0)
        syncProfilePicture(emptyProfilePicture, onFail)
    }

    // Helper method used by updateProfilePicture and removeProfilePicture to sync it online
    private fun syncProfilePicture(profilePicture: ByteArray, onFail: () -> Unit) {
        viewModelScope.launch {
            _uiState.update { it.copy(showLoader = true) }

            try {
                if (profilePicture.isEmpty()) {
                    configFactory.withMutableUserConfigs {
                        it.userProfile.setPic(UserPic.DEFAULT)
                        it.userProfile.setAnimatedAvatar(false)
                    }

                    // update dialog state
                    _uiState.update { it.copy(avatarDialogState = AvatarDialogState.NoAvatar) }
                } else {
                    val processed = withContext(Dispatchers.Default) {
                        attachmentProcessor.processAvatar(profilePicture)
                    }?.data ?: profilePicture

                    avatarUploadManager.uploadAvatar(processed, isReupload = false)

                    // We'll have to refetch the recipient to get the new avatar
                    val selfRecipient = recipientRepository.getSelf()

                    // update dialog state
                    _uiState.update { it.copy(avatarDialogState = AvatarDialogState.UserAvatar(avatarUtils.getUIDataFromRecipient(selfRecipient))) }
                }

            } catch (e: Exception){ // If the sync failed then inform the user
                Log.d(TAG, "Error syncing avatar", e)
                onFail()
            }

            // And remove the loader animation after we've waited for the attempt to succeed or fail
            _uiState.update { it.copy(showLoader = false) }
        }
    }

    fun hasNetworkConnection(): Boolean = connectivity.networkAvailable.value

    fun isAnimated(uri: Uri): Boolean = proStatusManager.isPostPro() // block animated avatars prior to pro
            && AnimatedImageUtils.isAnimated(context, uri)

    fun isAnimated(rawImageData: ByteArray): Boolean = proStatusManager.isPostPro() // block animated avatars prior to pro
            && AnimatedImageUtils.isAnimated(rawImageData)

    private fun showAnimatedProCTA() {
        // show the right CTA based on pro state
        _uiState.update {
            it.copy(
                avatarCTAState =
                    if(it.proDataState.type is ProStatus.Active) AvatarCTAState.Pro
                    else AvatarCTAState.NonPro(
                        expired = it.proDataState.type is ProStatus.Expired
                    ))
        }
    }

    private fun hideAnimatedProCTA() {
        _uiState.update { it.copy(
            avatarCTAState = AvatarCTAState.Hidden
        ) }
    }

    fun showAvatarDialog() {
        _uiState.update { it.copy(showAvatarDialog = true) }
    }

    fun hideAvatarPickerOptions() {
        _uiState.update { it.copy(showAvatarPickerOptions = false) }

    }

    fun showUrlDialog(url: String) {
        _uiState.update { it.copy(showUrlDialog = url) }
    }

    fun showAvatarPickerOptions(showCamera: Boolean) {
        _uiState.update { it.copy(
            showAvatarPickerOptions = true,
            showAvatarPickerOptionCamera = showCamera
        ) }
    }

    private fun clearData(clearNetwork: Boolean) {
        val currentClearState = uiState.value.clearDataDialog
        val isPro = selfRecipient.value.isPro
        // show loading
        _uiState.update { it.copy(clearDataDialog = ClearDataState.Clearing) }

        // only clear locally is clearNetwork is false or we are in an error state
        viewModelScope.launch(Dispatchers.Default) {
            when{
                // we have already confirmed the deletion
                currentClearState is ClearDataState.ConfirmedClearDataState -> {
                    if(clearNetwork){
                        clearDataDeviceAndNetwork()
                    } else {
                        clearDataDeviceOnly()
                    }
                }

                // we need special confirmations for pro users
                isPro -> {
                    if(!clearNetwork || currentClearState == ClearDataState.Error){
                        _uiState.update { it.copy(clearDataDialog = ClearDataState.ConfirmedClearDataState.ConfirmDevicePro) }
                    } else {
                        _uiState.update { it.copy(clearDataDialog = ClearDataState.ConfirmedClearDataState.ConfirmNetworkPro) }
                    }
                }

                else -> {
                    when {
                        // The error state already IS the second look: the user has been told the network
                        // delete failed and is choosing to clear the device anyway, so asking again would
                        // be a third confirmation for one decision.
                        currentClearState == ClearDataState.Error -> clearDataDeviceOnly()

                        !clearNetwork -> _uiState.update {
                            it.copy(clearDataDialog = ClearDataState.ConfirmedClearDataState.ConfirmDevice)
                        }

                        else -> _uiState.update {
                            it.copy(clearDataDialog = ClearDataState.ConfirmedClearDataState.ConfirmNetwork)
                        }
                    }
                }
            }
        }
    }

    private suspend fun clearDataDeviceOnly() {
        val result = runCatching {
            clearDataUtils.clearAllDataAndRestart()
        }

        withContext(Main) {
            if (result.isSuccess) {
                _uiState.update { it.copy(clearDataDialog = ClearDataState.Hidden) }
            } else {
                Toast.makeText(context, R.string.errorUnknown, Toast.LENGTH_LONG).show()
            }
        }
    }

    private suspend fun clearDataDeviceAndNetwork() {
        val deletionResultMap: Map<String, Boolean>? = try {
            val allCommunityServers = configFactory.withUserConfigs { it.userGroups.allCommunityInfo() }
                .mapTo(hashSetOf()) {  it.community.baseUrl }

            coroutineScope {
                allCommunityServers.map { server ->
                    launch {
                        runCatching {
                            communityApiExecutor.execute(
                                CommunityApiRequest(
                                    serverBaseUrl = server,
                                    api = deleteAllInboxMessagesApi.get()
                                )
                            )
                        }.onFailure { Log.e(TAG, "Error deleting messages for $server", it) }
                    }
                }.joinAll()
            }

            val userAuth = checkNotNull(storage.userAuth)

            swarmApiExecutor.execute(
                SwarmApiRequest(
                    swarmPubKeyHex = userAuth.accountId.hexString,
                    api = deleteAllMessageApiFactory.create(userAuth)
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete network messages - offering user option to delete local data only.", e)
            null
        }

        // If one or more deletions failed then inform the user and allow them to clear the device only if they wish..
        if (deletionResultMap == null || deletionResultMap.values.any { !it } || deletionResultMap.isEmpty()) {
            withContext(Main) {
                _uiState.update { it.copy(clearDataDialog = ClearDataState.Error) }
            }
        }
        else if (deletionResultMap.values.all { it }) {
            // ..otherwise if the network data deletion was successful proceed to delete the local data as well.
            clearDataDeviceOnly()
        }
    }

    private fun setUsername(name: String){
        if(!hasNetworkConnection()){
            Log.w(TAG, "Cannot update display name - no network connection.")
            Toast.makeText(context, R.string.profileErrorUpdate, Toast.LENGTH_LONG).show()
            return
        }

        // save username
        _uiState.update { it.copy(username = name) }
        configFactory.withMutableUserConfigs {
            it.userProfile.setName(name)
        }
    }

    fun onCommand(command: Commands) {
        when (command) {
            is Commands.ShowClearDataDialog -> {
                _uiState.update { it.copy(clearDataDialog = ClearDataState.Default) }
            }

            is Commands.HideClearDataDialog -> {
                _uiState.update { it.copy(clearDataDialog = ClearDataState.Hidden) }
            }

            is Commands.ShowUrlDialog -> {
                showUrlDialog(command.url)
            }

            is Commands.HideUrlDialog -> {
                _uiState.update { it.copy(showUrlDialog = null) }
            }

            is Commands.ShowAvatarDialog -> {
                showAvatarDialog()
            }

            is Commands.ShowAvatarPickerOptions -> {
                showAvatarPickerOptions(command.showCamera)
            }

            is Commands.HideAvatarPickerOptions -> {
                hideAvatarPickerOptions()
            }

            is Commands.OnAvatarDialogDismissed -> {
                onAvatarDialogDismissed()
            }

            is Commands.ShowAnimatedProCTA -> {
                showAnimatedProCTA()
            }

            is Commands.HideAnimatedProCTA -> {
               hideAnimatedProCTA()
            }

            is Commands.SaveAvatar -> {
                saveAvatar()
            }

            is Commands.RemoveAvatar -> {
                removeAvatar()
            }

            is Commands.ClearData -> {
                clearData(command.clearNetwork)
            }

            is Commands.ShowUsernameDialog -> {
                _uiState.update {
                    it.copy(usernameDialog = UsernameDialogData(
                        currentName = it.username,
                        inputName = it.username,
                        setEnabled = false,
                        error = null
                    ))
                }
            }


            is Commands.HideUsernameDialog -> {
                _uiState.update { it.copy(usernameDialog = null) }
            }

            is Commands.SetUsername -> {
                _uiState.value.usernameDialog?.inputName?.trim()?.let {
                    setUsername(it)
                }

                // hide username dialog
                _uiState.update { it.copy(usernameDialog = null) }
            }

            is Commands.UpdateUsername -> {
                val trimmedName = command.name.trim()

                val error: String? = when {
                    trimmedName.textSizeInBytes() > 100 ->
                        context.getString(R.string.displayNameErrorDescriptionShorter)

                    else -> null
                }

                _uiState.update { it.copy(usernameDialog =
                    it.usernameDialog?.copy(
                            inputName = command.name,
                            setEnabled = trimmedName.isNotEmpty() && // can save if we have an input
                                    trimmedName != it.usernameDialog.currentName && // ... and it isn't the same as what is already saved
                                    error == null, // ... and there are no errors
                            error = error
                        )
                    )
                }
            }

            is Commands.OnDonateClicked -> {
                inAppReviewManager.onEvent(InAppReviewManager.Event.DonateButtonClicked)
                showUrlDialog(URL_DONATE)
            }

            is Commands.HideSimpleDialog -> {
                _uiState.update { it.copy(showSimpleDialog = null) }
            }

            is Commands.OnLinkOpened -> {
                // if the link was for donation, mark it as seen
                if(command.url == URL_DONATE) {
                    donationManager.onDonationSeen()
                }
            }

            is Commands.OnLinkCopied -> {
                // if the link was for donation, mark it as seen
                if(command.url == URL_DONATE) {
                    donationManager.onDonationCopied()
                }
            }
        }
    }

    sealed class AvatarDialogState() {
        object NoAvatar : AvatarDialogState()
        data class UserAvatar(val data: AvatarUIData) : AvatarDialogState()
        data class TempAvatar(
            val data: ByteArray,
            val isAnimated: Boolean,
            val hasAvatar: Boolean // true if the user has an avatar set already but is in this temp state because they are trying out a new avatar
        ) : AvatarDialogState()
    }

    sealed interface ClearDataState {
        data object Hidden: ClearDataState
        data object Default: ClearDataState
        data object Clearing: ClearDataState
        data object Error: ClearDataState

        sealed interface ConfirmedClearDataState: ClearDataState {
            data object ConfirmDevice : ConfirmedClearDataState
            data object ConfirmNetwork : ConfirmedClearDataState
            data object ConfirmNetworkPro : ConfirmedClearDataState
            data object ConfirmDevicePro : ConfirmedClearDataState
        }
    }

    data class UsernameDialogData(
        val currentName: String?, // the currently saved name
        val inputName: String?, // the name being inputted
        val setEnabled: Boolean,
        val error: String?
    )

    data class UIState(
        val username: String,
        val accountID: String,
        val pathStatus: PathStatus,
        val version: CharSequence = "",
        val showLoader: Boolean = false,
        val avatarDialogState: AvatarDialogState = AvatarDialogState.NoAvatar,
        val avatarData: AvatarUIData? = null,
        val recoveryHidden: Boolean,
        val showUrlDialog: String? = null,
        val clearDataDialog: ClearDataState = ClearDataState.Hidden,
        val showAvatarDialog: Boolean = false,
        val showAvatarPickerOptionCamera: Boolean = false,
        val showAvatarPickerOptions: Boolean = false,
        val avatarCTAState: AvatarCTAState = AvatarCTAState.Hidden,
        val usernameDialog: UsernameDialogData? = null,
        val showSimpleDialog: SimpleDialogData? = null,
        val isPostPro: Boolean,
        val proDataState: ProDataState,
    )

    sealed interface AvatarCTAState {
        data object Hidden : AvatarCTAState
        data object Pro : AvatarCTAState
        data class NonPro(val expired: Boolean) : AvatarCTAState
    }

    sealed interface Commands {
        data object ShowClearDataDialog: Commands
        data object HideClearDataDialog: Commands
        data class ShowUrlDialog(val url: String): Commands
        data object HideUrlDialog: Commands
        data object ShowAvatarDialog: Commands
        data class ShowAvatarPickerOptions(val showCamera: Boolean): Commands
        data object HideAvatarPickerOptions: Commands
        data object SaveAvatar: Commands
        data object RemoveAvatar: Commands
        data object OnAvatarDialogDismissed: Commands

        data object ShowUsernameDialog : Commands
        data object HideUsernameDialog : Commands
        data object SetUsername: Commands
        data class UpdateUsername(val name: String): Commands

        data object ShowAnimatedProCTA: Commands
        data object HideAnimatedProCTA: Commands

        data object HideSimpleDialog: Commands

        data object OnDonateClicked: Commands

        data class ClearData(val clearNetwork: Boolean): Commands

        data class OnLinkOpened(val url: String) : Commands
        data class OnLinkCopied(val url: String) : Commands
    }

    companion object {
        /**
         * Returns whether an animated display picture may be saved: before Pro launches ([postPro] false),
         * with Pro access ([hasProAccess]), or while the plan reads active ([planActive]).
         *
         * The plan's state is enough because neither the upload nor the profile's animated flag needs the
         * proof, and a peer animates the picture only once a message from us carries a valid proof. A
         * subscriber whose proof has not arrived yet is therefore not refused, and is never shown the CTA
         * that says they already have Pro.
         */
        internal fun animatedAvatarAllowed(postPro: Boolean, hasProAccess: Boolean, planActive: Boolean): Boolean =
            !postPro || hasProAccess || planActive
    }
}
