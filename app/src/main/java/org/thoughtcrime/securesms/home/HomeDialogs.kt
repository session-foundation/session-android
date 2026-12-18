package org.thoughtcrime.securesms.home

import android.graphics.BitmapFactory
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.session.libsession.utilities.Phrase
import kotlinx.coroutines.delay
import network.loki.messenger.R
import org.session.libsession.utilities.StringSubstitutionConstants.TIME_KEY
import org.thoughtcrime.securesms.home.HomeViewModel.Commands.GotoProSettings
import org.thoughtcrime.securesms.home.HomeViewModel.Commands.HandleUserProfileCommand
import org.thoughtcrime.securesms.home.HomeViewModel.Commands.HideDonationCTADialog
import org.thoughtcrime.securesms.home.HomeViewModel.Commands.HideExpiredCTADialog
import org.thoughtcrime.securesms.home.HomeViewModel.Commands.HideInterfoldAnnouncement
import org.thoughtcrime.securesms.home.HomeViewModel.Commands.HidePinCTADialog
import org.thoughtcrime.securesms.home.HomeViewModel.Commands.HideSimpleDialog
import org.thoughtcrime.securesms.home.HomeViewModel.Commands.HideUrlDialog
import org.thoughtcrime.securesms.home.HomeViewModel.Commands.HideUserProfileModal
import org.thoughtcrime.securesms.home.HomeViewModel.Commands.OnLinkCopied
import org.thoughtcrime.securesms.home.HomeViewModel.Commands.OnLinkOpened
import org.thoughtcrime.securesms.home.HomeViewModel.Commands.ShowUrlDialog
import org.thoughtcrime.securesms.home.startconversation.StartConversationSheet
import org.thoughtcrime.securesms.links.LinkType
import org.thoughtcrime.securesms.preferences.prosettings.ProSettingsDestination
import org.thoughtcrime.securesms.ui.dialog.AlertDialog
import org.thoughtcrime.securesms.ui.AnimatedSessionProCTA
import org.thoughtcrime.securesms.ui.CTAFeature
import org.thoughtcrime.securesms.ui.CTAImage
import org.thoughtcrime.securesms.ui.dialog.DialogButtonData
import org.thoughtcrime.securesms.ui.GetString
import org.thoughtcrime.securesms.ui.PinProCTA
import org.thoughtcrime.securesms.ui.UserProfileModal
import org.thoughtcrime.securesms.ui.components.AccentFillButtonRect
import org.thoughtcrime.securesms.ui.components.annotatedStringResource
import org.thoughtcrime.securesms.ui.dialog.BasicSessionAlertDialog
import org.thoughtcrime.securesms.ui.dialog.DialogBg
import org.thoughtcrime.securesms.ui.dialog.LinkAlertDialog
import org.thoughtcrime.securesms.ui.openUrl
import org.thoughtcrime.securesms.ui.qaTag
import org.thoughtcrime.securesms.ui.shimmerOverlay
import org.thoughtcrime.securesms.ui.theme.LocalColors
import org.thoughtcrime.securesms.ui.theme.LocalDimensions
import org.thoughtcrime.securesms.ui.theme.LocalType
import org.thoughtcrime.securesms.ui.theme.PreviewTheme
import org.thoughtcrime.securesms.ui.theme.SessionColorsParameterProvider
import org.thoughtcrime.securesms.ui.theme.SessionMaterialTheme
import org.thoughtcrime.securesms.ui.theme.ThemeColors
import org.thoughtcrime.securesms.ui.theme.blackAlpha40
import org.thoughtcrime.securesms.util.DonationManager.Companion.URL_DONATE
import org.thoughtcrime.securesms.util.InterfoldAnnouncementManager.Companion.URL_READ_MORE

@Composable
fun HomeDialogs(
    dialogsState: HomeViewModel.DialogsState,
    sendCommand: (HomeViewModel.Commands) -> Unit
) {
    SessionMaterialTheme {
        //  Simple dialogs
        if (dialogsState.showSimpleDialog != null) {
            val buttons = mutableListOf<DialogButtonData>()
            if(dialogsState.showSimpleDialog.positiveText != null) {
                buttons.add(
                    DialogButtonData(
                        text = GetString(dialogsState.showSimpleDialog.positiveText),
                        color = if (dialogsState.showSimpleDialog.positiveStyleDanger) LocalColors.current.danger
                        else LocalColors.current.text,
                        qaTag = dialogsState.showSimpleDialog.positiveQaTag,
                        onClick = dialogsState.showSimpleDialog.onPositive
                    )
                )
            }
            if(dialogsState.showSimpleDialog.negativeText != null){
                buttons.add(
                    DialogButtonData(
                        text = GetString(dialogsState.showSimpleDialog.negativeText),
                        qaTag = dialogsState.showSimpleDialog.negativeQaTag,
                        onClick = dialogsState.showSimpleDialog.onNegative
                    )
                )
            }

            AlertDialog(
                onDismissRequest = {
                    // hide dialog
                    sendCommand(HideSimpleDialog)
                },
                title = annotatedStringResource(dialogsState.showSimpleDialog.title),
                text = annotatedStringResource(dialogsState.showSimpleDialog.message),
                showCloseButton = dialogsState.showSimpleDialog.showXIcon,
                buttons = buttons
            )
        }

        // pin CTA
        if(dialogsState.pinCTA != null){
            PinProCTA(
                overTheLimit = dialogsState.pinCTA.overTheLimit,
                proSubscription = dialogsState.pinCTA.proSubscription,
                onDismissRequest = {
                    sendCommand(HidePinCTADialog)
                }
            )
        }

        if(dialogsState.userProfileModal != null){
            UserProfileModal(
                data = dialogsState.userProfileModal,
                onDismissRequest = {
                    sendCommand(HideUserProfileModal)
                },
                sendCommand = {
                    sendCommand(HandleUserProfileCommand(it))
                },
            )
        }

        if(dialogsState.showStartConversationSheet != null){
            StartConversationSheet(
                accountId = dialogsState.showStartConversationSheet.accountId,
                onDismissRequest = {
                    sendCommand(HomeViewModel.Commands.HideStartConversationSheet)
                }
            )
        }

        // we need a delay before displaying this.
        // Setting the delay in the VM does not account for render and it seems to appear immediately
        var showExpiring by retain { mutableStateOf(false) }
        LaunchedEffect(dialogsState.proExpiringCTA) {
            showExpiring = false
            if (dialogsState.proExpiringCTA != null) {
                delay(1500)
                showExpiring = true
            }
        }

        if(showExpiring && dialogsState.proExpiringCTA != null){
            val context = LocalContext.current
            AnimatedSessionProCTA(
                heroImageBg = R.drawable.cta_hero_generic_bg,
                heroImageAnimatedFg = R.drawable.cta_hero_generic_fg,
                title = stringResource(R.string.proExpiringSoon),
                badgeAtStart = true,
                text = Phrase.from(context,R.string.proExpiringSoonDescription)
                    .put(TIME_KEY, dialogsState.proExpiringCTA.expiry)
                    .format()
                    .toString(),
                features = listOf(
                    CTAFeature.Icon(stringResource(R.string.proFeatureListLongerMessages)),
                    CTAFeature.Icon(stringResource(R.string.proFeatureListPinnedConversations)),
                    CTAFeature.Icon(stringResource(R.string.proFeatureListAnimatedDisplayPicture)),
                ),
                positiveButtonText = stringResource(R.string.update),
                negativeButtonText = stringResource(R.string.close),
                onUpgrade = {
                    sendCommand(HomeViewModel.Commands.HideExpiringCTADialog)
                    sendCommand(HomeViewModel.Commands.GotoProSettings(ProSettingsDestination.ChoosePlan))
                },
                onCancel = {
                    sendCommand(HomeViewModel.Commands.HideExpiringCTADialog)
                }
            )
        }

        // we need a delay before displaying this.
        // Setting the delay in the VM does not account for render and it seems to appear immediately
        var showExpired by retain { mutableStateOf(false) }
        LaunchedEffect(dialogsState.proExpiredCTA) {
            showExpired = false
            if (dialogsState.proExpiredCTA) {
                delay(1500)
                showExpired = true
            }
        }

        if (showExpired && dialogsState.proExpiredCTA) {
            val context = LocalContext.current
            AnimatedSessionProCTA(
                heroImageBg = R.drawable.cta_hero_generic_bg,
                heroImageAnimatedFg = R.drawable.cta_hero_generic_fg,
                title = stringResource(R.string.proExpired),
                badgeAtStart = true,
                disabled = true,
                text = Phrase.from(context,R.string.proExpiredDescription)
                    .format()
                    .toString(),
                features = listOf(
                    CTAFeature.Icon(stringResource(R.string.proFeatureListLongerMessages)),
                    CTAFeature.Icon(stringResource(R.string.proFeatureListPinnedConversations)),
                    CTAFeature.Icon(stringResource(R.string.proFeatureListAnimatedDisplayPicture)),
                ),
                positiveButtonText = stringResource(R.string.renew),
                negativeButtonText = stringResource(R.string.cancel),
                onUpgrade = {
                    sendCommand(HideExpiredCTADialog)
                    sendCommand(GotoProSettings(ProSettingsDestination.ChoosePlan))
                },
                onCancel = {
                    sendCommand(HideExpiredCTADialog)
                }
            )
        }

        // we need a delay before displaying this.
        // Setting the delay in the VM does not account for render and it seems to appear immediately
        var showDonation by retain { mutableStateOf(false) }
        LaunchedEffect(dialogsState.donationCTA) {
            showDonation = false
            if (dialogsState.donationCTA) {
                delay(1500)
                showDonation = true
            }
        }

        if (showDonation && dialogsState.donationCTA) {
            DonationDialog(
                sendCommand = sendCommand
            )
        }

        // The announcement waits for the same delay as the donation CTA, for the same reason.
        var showAnnouncement by retain { mutableStateOf(false) }
        LaunchedEffect(dialogsState.interfoldAnnouncement) {
            showAnnouncement = false
            if (dialogsState.interfoldAnnouncement) {
                delay(1500)
                showAnnouncement = true
            }
        }

        if (showAnnouncement && dialogsState.interfoldAnnouncement) {
            InterfoldAnnouncementDialog(
                sendCommand = sendCommand
            )
        }

        if(dialogsState.urlDialog != null){
            LinkAlertDialog(
                data = dialogsState.urlDialog,
                onLinkOpened = { sendCommand(OnLinkOpened(dialogsState.urlDialog.url)) },
                onLinkCopied = { sendCommand(OnLinkCopied(dialogsState.urlDialog.url)) },
                onDismissRequest = { sendCommand(HideUrlDialog) },
                openOrJoinCommunity = { sendCommand(HomeViewModel.Commands.OpenOrJoinCommunity(it))}
            )
        }
    }
}

@Composable
fun DonationDialog(
    sendCommand: (HomeViewModel.Commands) -> Unit
) {
    val context = LocalContext.current

    HeroImageDialog(
        heroImage = R.drawable.cta_hero_donation,
        title = Phrase.from(context, R.string.ongoingAppeal).format(),
        text = Phrase.from(context, R.string.ongoingAppealDescription).format(),
        onDismissRequest = { sendCommand(HideDonationCTADialog) },
        showCloseIcon = true,
    ) {
        AccentFillButtonRect(
            modifier = Modifier
                .qaTag(R.string.qa_cta_button_positive)
                .shimmerOverlay(),
            text = stringResource(R.string.readMoreCapital),
            onClick = {
                context.openUrl(URL_DONATE)
                sendCommand(HomeViewModel.Commands.OnDonationLinkClicked)
            }
        )
    }
}

@Composable
fun InterfoldAnnouncementDialog(
    sendCommand: (HomeViewModel.Commands) -> Unit
) {
    HeroImageDialog(
        heroImage = R.drawable.cta_hero_interfold,
        title = stringResource(R.string.announcementInterfoldTitle),
        text = stringResource(R.string.announcementInterfoldDescription),
        onDismissRequest = { sendCommand(HideInterfoldAnnouncement) },
        showCloseIcon = true,
        compactWhenTight = true,
        heroStripInLandscape = true,
    ) {
        AccentFillButtonRect(
            modifier = Modifier
                .weight(1f)
                .qaTag(R.string.qa_cta_button_positive)
                .shimmerOverlay(),
            text = stringResource(R.string.readMoreCapital),
            onClick = {
                sendCommand(HideInterfoldAnnouncement)
                sendCommand(ShowUrlDialog(LinkType.GenericLink(URL_READ_MORE)))
            }
        )
    }
}

/**
 * Shows a dialog with a full-width hero image above a centred title, body text and a row of
 * buttons. The donation CTA and one-off announcements on Home share it.
 *
 * With [compactWhenTight], the dialog measures its content and, when the full-size layout is
 * taller than the space the dialog is given, switches to a compact layout so that it fits without
 * scrolling on small screens. It only scrolls when even the most compact layout is too tall, for
 * example with a large font scale or in landscape.
 *
 * With [heroStripInLandscape], when the screen is wider than it is tall, the hero image is shown
 * as a strip of [HERO_STRIP_HEIGHT] cropped to its bottom edge, so that more of the text fits in
 * the little height a landscape screen has.
 */
@Composable
private fun HeroImageDialog(
    @DrawableRes heroImage: Int,
    title: CharSequence,
    text: CharSequence,
    onDismissRequest: () -> Unit,
    showCloseIcon: Boolean,
    compactWhenTight: Boolean = false,
    heroStripInLandscape: Boolean = false,
    buttons: @Composable RowScope.() -> Unit,
) {
    val configuration = LocalConfiguration.current
    val heroHeight = if (heroStripInLandscape && configuration.screenWidthDp > configuration.screenHeightDp) {
        HERO_STRIP_HEIGHT
    } else {
        null
    }

    BasicSessionAlertDialog(
        onDismissRequest = onDismissRequest,
        content = {
            DialogBg {
                Box(Modifier.fillMaxWidth()) {
                    if (compactWhenTight) {
                        FittedHeroDialogContent(
                            heroImage = heroImage,
                            heroHeight = heroHeight,
                            title = title,
                            text = text,
                            buttons = buttons
                        )
                    } else {
                        HeroDialogContent(
                            heroImage = heroImage,
                            heroAspectRatio = null,
                            heroHeight = heroHeight,
                            title = title,
                            text = text,
                            sizes = HeroDialogSizes.full(),
                            scrollable = true,
                            buttons = buttons
                        )
                    }

                    if (showCloseIcon) {
                        IconButton(
                            onClick = onDismissRequest,
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(LocalDimensions.current.xxsSpacing)
                                .background(
                                    color = blackAlpha40,
                                    shape = CircleShape,
                                ).size(34.dp),
                        ) {
                            Icon(
                                painter = painterResource(id = R.drawable.ic_x),
                                tint = Color.White,
                                contentDescription = stringResource(R.string.close)
                            )
                        }
                    }
                }
            }
        }
    )
}

/**
 * Holds the height of the hero image when [HeroImageDialog] shows it as a strip. It is about the
 * band of the image that stays visible when the full-size dialog is scrolled to the bottom in
 * landscape on a typical phone, which is enough to show the image's dots.
 */
private val HERO_STRIP_HEIGHT = 90.dp

/**
 * Lays out [HeroDialogContent] with the first of [HeroDialogSizes.fromFullToSmallest] whose
 * unscrolled height fits the height the dialog is given, or with the smallest one, scrolling, if
 * none fits.
 */
@Composable
private fun FittedHeroDialogContent(
    @DrawableRes heroImage: Int,
    heroHeight: Dp?,
    title: CharSequence,
    text: CharSequence,
    buttons: @Composable RowScope.() -> Unit,
) {
    val context = LocalContext.current
    val candidates = HeroDialogSizes.fromFullToSmallest()

    // The hero image is loaded asynchronously and has no height until it has loaded, so the
    // measurement would wrongly fit without it. Fixing its aspect ratio up front gives it its
    // final height from the first measurement.
    val heroAspectRatio = remember(heroImage) {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeResource(context.resources, heroImage, options)
        if (options.outWidth > 0 && options.outHeight > 0) {
            options.outWidth.toFloat() / options.outHeight
        } else {
            null
        }
    }

    SubcomposeLayout(Modifier.fillMaxWidth()) { constraints ->
        val unboundedHeight = constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity)

        val chosen = firstThatFits(candidates.indices.toList(), constraints.maxHeight) { index ->
            subcompose(index) {
                HeroDialogContent(
                    heroImage = heroImage,
                    heroAspectRatio = heroAspectRatio,
                    heroHeight = heroHeight,
                    title = title,
                    text = text,
                    sizes = candidates[index],
                    scrollable = false,
                    buttons = buttons
                )
            }.maxOfOrNull { it.measure(unboundedHeight).height } ?: 0
        }

        val placeables = subcompose(FITTED_CONTENT_SLOT) {
            HeroDialogContent(
                heroImage = heroImage,
                heroAspectRatio = heroAspectRatio,
                heroHeight = heroHeight,
                title = title,
                text = text,
                sizes = candidates[chosen],
                scrollable = true,
                buttons = buttons
            )
        }.map { it.measure(constraints) }

        layout(
            width = placeables.maxOfOrNull { it.width } ?: constraints.minWidth,
            height = placeables.maxOfOrNull { it.height } ?: constraints.minHeight
        ) {
            placeables.forEach { it.place(0, 0) }
        }
    }
}

private const val FITTED_CONTENT_SLOT = "fitted"

/**
 * Returns the first of [candidates] whose height, as returned by [measure], is at most
 * [availableHeight], or the last candidate if none fits. Candidates after the first fitting one
 * are not measured.
 */
internal fun <T> firstThatFits(candidates: List<T>, availableHeight: Int, measure: (T) -> Int): T {
    require(candidates.isNotEmpty())
    return candidates.firstOrNull { measure(it) <= availableHeight } ?: candidates.last()
}

/** Holds the text styles and vertical spacing of one layout of [HeroImageDialog]. */
private class HeroDialogSizes(
    val titleStyle: TextStyle,
    val bodyStyle: TextStyle,
    val verticalPadding: Dp,
    val titleToBody: Dp,
    // A null gap keeps the paragraphs in one text, separated by the text's own blank line.
    val paragraphGap: Dp?,
    val bodyToButtons: Dp,
) {
    companion object {
        @Composable
        fun full() = HeroDialogSizes(
            titleStyle = LocalType.current.h5,
            bodyStyle = LocalType.current.base,
            verticalPadding = LocalDimensions.current.smallSpacing,
            titleToBody = LocalDimensions.current.contentSpacing,
            paragraphGap = null,
            bodyToButtons = LocalDimensions.current.contentSpacing,
        )

        /**
         * Returns the layouts to try in order: the full size; then a title about 75% of its full
         * size with each vertical space one spacing step smaller; then the same with the body
         * text one size smaller.
         */
        @Composable
        fun fromFullToSmallest(): List<HeroDialogSizes> {
            val compact = HeroDialogSizes(
                titleStyle = LocalType.current.h7,
                bodyStyle = LocalType.current.base,
                verticalPadding = LocalDimensions.current.xsSpacing,
                titleToBody = LocalDimensions.current.smallSpacing,
                paragraphGap = LocalDimensions.current.xsSpacing,
                bodyToButtons = LocalDimensions.current.smallSpacing,
            )
            return listOf(
                full(),
                compact,
                compact.withBodyStyle(LocalType.current.small),
            )
        }
    }

    fun withBodyStyle(style: TextStyle) = HeroDialogSizes(
        titleStyle = titleStyle,
        bodyStyle = style,
        verticalPadding = verticalPadding,
        titleToBody = titleToBody,
        paragraphGap = paragraphGap,
        bodyToButtons = bodyToButtons,
    )
}

@Composable
private fun HeroDialogContent(
    @DrawableRes heroImage: Int,
    heroAspectRatio: Float?,
    // A non-null height shows the image as a strip of that height, cropped to its bottom edge.
    heroHeight: Dp?,
    title: CharSequence,
    text: CharSequence,
    sizes: HeroDialogSizes,
    scrollable: Boolean,
    buttons: @Composable RowScope.() -> Unit,
) {
    val titleColor: Color = LocalColors.current.text

    Column(
        modifier = Modifier.fillMaxWidth()
            .then(if (scrollable) Modifier.verticalScroll(rememberScrollState()) else Modifier)
    ) {
        if (heroHeight != null) {
            CTAImage(
                modifier = Modifier.background(LocalColors.current.backgroundSecondary)
                    .height(heroHeight),
                heroImage = heroImage,
                contentScale = ContentScale.Crop,
                alignment = Alignment.BottomCenter
            )
        } else {
            CTAImage(
                modifier = Modifier.background(LocalColors.current.backgroundSecondary)
                    .then(if (heroAspectRatio != null) Modifier.aspectRatio(heroAspectRatio) else Modifier),
                heroImage = heroImage
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = LocalDimensions.current.smallSpacing,
                    vertical = sizes.verticalPadding
                )
        ) {
            Text(
                modifier = Modifier
                    .qaTag(R.string.qa_pro_badge_text)
                    .align(Alignment.CenterHorizontally),
                text = annotatedStringResource(title),
                textAlign = TextAlign.Center,
                style = sizes.titleStyle.copy(color = titleColor),
            )

            Spacer(Modifier.height(sizes.titleToBody))

            HeroDialogBody(
                modifier = Modifier
                    .qaTag(R.string.qa_cta_body)
                    .align(Alignment.CenterHorizontally),
                text = annotatedStringResource(text),
                style = sizes.bodyStyle.copy(color = LocalColors.current.textSecondary),
                paragraphGap = sizes.paragraphGap
            )

            Spacer(Modifier.height(sizes.bodyToButtons))

            Row(
                Modifier.height(IntrinsicSize.Min)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(
                    LocalDimensions.current.xsSpacing,
                    Alignment.CenterHorizontally
                ),
                content = buttons
            )
        }
    }
}

/**
 * Shows [text] as one text, or, when [paragraphGap] is set, as one text per paragraph (split at
 * blank lines) separated by that gap, which can be smaller than a blank line.
 */
@Composable
private fun HeroDialogBody(
    text: AnnotatedString,
    style: TextStyle,
    paragraphGap: Dp?,
    modifier: Modifier = Modifier,
) {
    if (paragraphGap == null) {
        Text(
            modifier = modifier,
            text = text,
            textAlign = TextAlign.Center,
            style = style
        )
        return
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(paragraphGap),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        text.paragraphs().forEach { paragraph ->
            Text(
                text = paragraph,
                textAlign = TextAlign.Center,
                style = style
            )
        }
    }
}

private fun AnnotatedString.paragraphs(): List<AnnotatedString> {
    val separator = "\n\n"
    val paragraphs = mutableListOf<AnnotatedString>()
    var start = 0
    while (true) {
        val end = text.indexOf(separator, start)
        if (end < 0) {
            paragraphs += subSequence(start, length)
            return paragraphs
        }
        paragraphs += subSequence(start, end)
        start = end + separator.length
    }
}

@Preview
@Composable
fun PreviewDonationDialog(
    @PreviewParameter(SessionColorsParameterProvider::class) colors: ThemeColors
) {
    PreviewTheme(colors) {
        Column(
            modifier = Modifier.fillMaxSize()
        ) {
            DonationDialog {}
        }
    }
}

@Preview
@Composable
fun PreviewInterfoldAnnouncementDialog(
    @PreviewParameter(SessionColorsParameterProvider::class) colors: ThemeColors
) {
    PreviewTheme(colors) {
        Column(
            modifier = Modifier.fillMaxSize()
        ) {
            InterfoldAnnouncementDialog {}
        }
    }
}
