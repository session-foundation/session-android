package org.thoughtcrime.securesms.preferences.prosettings.chooseplan

import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.tooling.preview.PreviewParameter
import org.session.libsession.utilities.Phrase
import network.loki.messenger.BuildConfig
import network.loki.messenger.R
import org.session.libsession.utilities.StringSubstitutionConstants.BUILD_VARIANT_KEY
import org.session.libsession.utilities.StringSubstitutionConstants.ICON_KEY
import org.session.libsession.utilities.StringSubstitutionConstants.PLATFORM_ACCOUNT_KEY
import org.session.libsession.utilities.StringSubstitutionConstants.PLATFORM_KEY
import org.session.libsession.utilities.StringSubstitutionConstants.PLATFORM_STORE_KEY
import org.session.libsession.utilities.StringSubstitutionConstants.PRO_STORES_KEY
import org.thoughtcrime.securesms.preferences.prosettings.BaseNonOriginatingProSettingsScreen
import org.thoughtcrime.securesms.preferences.prosettings.NonOriginatingLinkCellData
import org.thoughtcrime.securesms.preferences.prosettings.ProSettingsViewModel
import org.thoughtcrime.securesms.preferences.prosettings.ProSettingsViewModel.Commands.ShowOpenUrlDialog
import network.loki.messenger.libsession_util.pro.BackendRequests.PAYMENT_PROVIDER_GOOGLE_PLAY
import org.thoughtcrime.securesms.pro.ProStatus
import org.thoughtcrime.securesms.pro.buildProStoresList
import org.thoughtcrime.securesms.pro.getPlatformDisplayName
import org.thoughtcrime.securesms.pro.isStfGrant
import org.thoughtcrime.securesms.pro.providerStoreName
import org.thoughtcrime.securesms.pro.previewExpiredApple
import org.thoughtcrime.securesms.pro.ProUrls
import org.thoughtcrime.securesms.ui.components.iconExternalLink
import org.thoughtcrime.securesms.ui.theme.PreviewTheme
import org.thoughtcrime.securesms.ui.theme.SessionColorsParameterProvider
import org.thoughtcrime.securesms.ui.theme.ThemeColors

@OptIn(ExperimentalMaterial3Api::class, ExperimentalSharedTransitionApi::class)
@Composable
fun ChoosePlanNoBilling(
    subscription: ProStatus,
    sendCommand: (ProSettingsViewModel.Commands) -> Unit,
    onBack: () -> Unit,
){
    val context = LocalContext.current

    val proStores = buildProStoresList(context)

    // The provider whose website renews the plan. A grant from the Session Technology Foundation has
    // no website to renew it on, so its expired screen offers only the two ways that remain.
    val renewalProvider = (subscription as? ProStatus.Expired.WithPlan)?.providerData
        ?.takeUnless { it.isStfGrant() }

    val headerTitle = when(subscription) {
        is ProStatus.Expired -> Phrase.from(context.getText(R.string.proAccessRenewStart))
            .format()

        is ProStatus.NeverSubscribed -> Phrase.from(context.getText(R.string.proUpgradeAccess))
            .format()

        else -> ""
    }

    val contentTitle = when(subscription) {
        is ProStatus.Expired -> Phrase.from(context.getText(R.string.renewingPro))
            .format().toString()

        is ProStatus.NeverSubscribed-> Phrase.from(context.getText(R.string.proUpgradingTo))
            .format().toString()

        else -> ""
    }

    val contentDescription: CharSequence = when(subscription) {
        is ProStatus.Expired -> Phrase.from(context.getText(R.string.proRenewingNoAccessBilling))
            .put(PRO_STORES_KEY, proStores)
            .put(BUILD_VARIANT_KEY, when (BuildConfig.FLAVOR) {
                "fdroid" -> "F-Droid Store"
                "huawei" -> "Huawei App Gallery"
                else -> "APK"
            })
            .put(ICON_KEY, iconExternalLink)
            .format()

        is ProStatus.NeverSubscribed -> Phrase.from(context.getText(R.string.proUpgradeNoAccessBilling))
            .put(PRO_STORES_KEY, proStores)
            .put(BUILD_VARIANT_KEY, when (BuildConfig.FLAVOR) {
                "fdroid" -> "F-Droid Store"
                "huawei" -> "Huawei App Gallery"
                else -> "APK"
            })
            .put(ICON_KEY, iconExternalLink)
            .format()

        else -> ""
    }
    
    val cellsInfo = when(subscription) {
        is ProStatus.Expired -> stringResource(
            if (renewalProvider != null) R.string.proOptionsRenewalSubtitle
            else R.string.proOptionsTwoRenewalSubtitle
        )
        is ProStatus.NeverSubscribed -> stringResource(R.string.proUpgradeOptionsTwo)
        else -> ""
    }

    val cell1Text: CharSequence = when(subscription) {
        is ProStatus.Expired -> Phrase.from(context.getText(R.string.proRenewDesktopLinked))
            .put(PRO_STORES_KEY, proStores)
            .format()

        is ProStatus.NeverSubscribed -> Phrase.from(context.getText(R.string.proUpgradeDesktopLinked))
            .put(PRO_STORES_KEY, proStores)
            .format()

        else -> ""
    }

    val cell2Text: CharSequence = when(subscription) {
        is ProStatus.Expired -> Phrase.from(context.getText(R.string.proNewInstallationDescription))
            .put(PLATFORM_STORE_KEY, providerStoreName(PAYMENT_PROVIDER_GOOGLE_PLAY, context))
            .format()

        is ProStatus.NeverSubscribed -> Phrase.from(context.getText(R.string.proNewInstallationUpgrade))
            .put(PLATFORM_STORE_KEY, providerStoreName(PAYMENT_PROVIDER_GOOGLE_PLAY, context))
            .format()

        else -> ""
    }

    val cells: List<NonOriginatingLinkCellData> = buildList {
        // cell 1
        add(
            NonOriginatingLinkCellData(
                title = stringResource(R.string.onLinkedDevice),
                info = cell1Text,
                iconRes = R.drawable.ic_link
            )
        )

        // cell 2
        add(
            NonOriginatingLinkCellData(
                title = stringResource(R.string.proNewInstallation),
                info = cell2Text,
                iconRes = R.drawable.ic_smartphone,
                qaTag = R.string.qa_pro_link_cell_device,
                titleQaTag = R.string.qa_pro_link_cell_device_title,
                descriptionQaTag = R.string.qa_pro_link_cell_device_description,
            )
        )

        // optional cell 3
        if(renewalProvider != null) {
            add(
                NonOriginatingLinkCellData(
                    title = Phrase.from(context.getText(R.string.onPlatformStoreWebsite))
                        .put(PLATFORM_STORE_KEY, renewalProvider.getPlatformDisplayName())
                        .format(),
                    info = Phrase.from(context.getText(R.string.proAccessRenewPlatformWebsite))
                        .put(PLATFORM_KEY, renewalProvider.getPlatformDisplayName())
                        .put(PLATFORM_ACCOUNT_KEY, renewalProvider.platformAccount)
                        .format(),
                    iconRes = R.drawable.ic_globe,
                qaTag = R.string.qa_pro_link_cell_website,
                titleQaTag = R.string.qa_pro_link_cell_website_title,
                descriptionQaTag = R.string.qa_pro_link_cell_website_description,
                )
            )
        }
    }


    BaseNonOriginatingProSettingsScreen(
        screenQaTag = R.string.qa_pro_screen_choose_plan_no_billing,
        disabled = false,
        onBack = onBack,
        headerTitle = headerTitle,
        buttonText = if(renewalProvider != null) Phrase.from(context.getText(R.string.openPlatformWebsite))
            .put(PLATFORM_KEY, renewalProvider.getPlatformDisplayName())
            .format().toString()
        else null,
        dangerButton = false,
        onButtonClick = {
            if(renewalProvider != null) {
                sendCommand(ShowOpenUrlDialog(renewalProvider.updateSubscriptionUrl))
            }
        },
        contentTitle = contentTitle,
        contentDescription = contentDescription,
        contentClick = {
            sendCommand(ShowOpenUrlDialog(ProUrls.ROADMAP))
        },
        linkCellsInfo = cellsInfo,
        linkCells = cells
    )
}


@Preview
@Composable
private fun PreviewNonOrigExpiredUpdatePlan(
    @PreviewParameter(SessionColorsParameterProvider::class) colors: ThemeColors
) {
    PreviewTheme(colors) {
        val context = LocalContext.current
        ChoosePlanNoBilling (
            subscription = previewExpiredApple,
            sendCommand = {},
            onBack = {},
        )
    }
}

@Preview
@Composable
private fun PreviewNoBiilingBrandNewPlan(
    @PreviewParameter(SessionColorsParameterProvider::class) colors: ThemeColors
) {
    PreviewTheme(colors) {
        val context = LocalContext.current
        ChoosePlanNoBilling (
            subscription = ProStatus.NeverSubscribed,
            sendCommand = {},
            onBack = {},
        )
    }
}