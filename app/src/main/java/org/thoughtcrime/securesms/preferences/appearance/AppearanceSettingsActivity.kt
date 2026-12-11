package org.thoughtcrime.securesms.preferences.appearance

import android.content.Intent
import android.os.Bundle
import android.os.Parcelable
import android.se.omapi.Session
import android.util.SparseArray
import android.view.View
import android.widget.Switch
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.children
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.collectLatest
import network.loki.messenger.R
import network.loki.messenger.databinding.ActivityAppearanceSettingsBinding
import org.session.libsession.utilities.TextSecurePreferences.Companion.CLASSIC_DARK
import org.session.libsession.utilities.TextSecurePreferences.Companion.CLASSIC_LIGHT
import org.session.libsession.utilities.TextSecurePreferences.Companion.OCEAN_DARK
import org.session.libsession.utilities.TextSecurePreferences.Companion.OCEAN_LIGHT
import org.thoughtcrime.securesms.ScreenLockActionBarActivity
import org.thoughtcrime.securesms.ui.components.SessionSwitch
import org.thoughtcrime.securesms.ui.setThemedContent
import org.thoughtcrime.securesms.util.ThemeState

@AndroidEntryPoint
class AppearanceSettingsActivity: ScreenLockActionBarActivity(), View.OnClickListener {

    companion object {
        private const val SCROLL_PARCEL = "scroll_parcel"
    }

    val viewModel: AppearanceSettingsViewModel by viewModels()
    lateinit var binding : ActivityAppearanceSettingsBinding

    var currentTheme: ThemeState? = null

    private val accentColors by lazy {
        mapOf(
            binding.accentGreen to R.style.PrimaryGreen,
            binding.accentBlue to R.style.PrimaryBlue,
            binding.accentYellow to R.style.PrimaryYellow,
            binding.accentPink to R.style.PrimaryPink,
            binding.accentPurple to R.style.PrimaryPurple,
            binding.accentOrange to R.style.PrimaryOrange,
            binding.accentRed to R.style.PrimaryRed
        )
    }

    private val themeViews by lazy {
        listOf(
            binding.themeOptionClassicDark,
            binding.themeRadioClassicDark,
            binding.themeOptionClassicLight,
            binding.themeRadioClassicLight,
            binding.themeOptionOceanDark,
            binding.themeRadioOceanDark,
            binding.themeOptionOceanLight,
            binding.themeRadioOceanLight
        )
    }

    override fun onClick(v: View?) {
        v ?: return
        val accents = accentColors
        val themes = themeViews
        if (v in accents) {
            val entry = accents[v]
            entry?.let { viewModel.setNewAccent(it) }
        } else if (v in themes) {
            val currentBase = if (currentTheme?.theme == R.style.Classic_Dark || currentTheme?.theme == R.style.Classic_Light) R.style.Classic else R.style.Ocean
            val (mappedStyle, newBase) = when (v) {
                binding.themeOptionClassicDark, binding.themeRadioClassicDark -> CLASSIC_DARK to R.style.Classic
                binding.themeOptionClassicLight, binding.themeRadioClassicLight -> CLASSIC_LIGHT to R.style.Classic
                binding.themeOptionOceanDark, binding.themeRadioOceanDark -> OCEAN_DARK to R.style.Ocean
                binding.themeOptionOceanLight, binding.themeRadioOceanLight -> OCEAN_LIGHT to R.style.Ocean
                else -> throw NullPointerException("Invalid style for view [$v]")
            }
            viewModel.setNewStyle(mappedStyle)
            if (currentBase != newBase) {
                if (newBase == R.style.Ocean) {
                    viewModel.setNewAccent(R.style.PrimaryBlue)
                } else if (newBase == R.style.Classic) {
                    viewModel.setNewAccent(R.style.PrimaryGreen)
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val scrollParcelArray = SparseArray<Parcelable>()
        binding.scrollView.saveHierarchyState(scrollParcelArray)
        outState.putSparseParcelableArray(SCROLL_PARCEL, scrollParcelArray)
    }

    private fun updateSelectedTheme(themeStyle: Int) {
        mapOf(
            R.style.Classic_Dark to binding.themeRadioClassicDark,
            R.style.Classic_Light to binding.themeRadioClassicLight,
            R.style.Ocean_Dark to binding.themeRadioOceanDark,
            R.style.Ocean_Light to binding.themeRadioOceanLight
        ).forEach { (style, view) ->
            view.isChecked = themeStyle == style
        }
    }

    private fun updateSelectedAccent(accentStyle: Int) {
        accentColors.forEach { (view, style) ->
            view.isSelected = style == accentStyle
        }
    }

    override fun onCreate(savedInstanceState: Bundle?, ready: Boolean) {
        super.onCreate(savedInstanceState, ready)
        binding = ActivityAppearanceSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        savedInstanceState?.getSparseParcelableArray<Parcelable>(SCROLL_PARCEL)
            ?.let(binding.scrollView::restoreHierarchyState)
        supportActionBar!!.title = getString(R.string.sessionAppearance)
        with (binding) {
            // accent toggles
            accentContainer.children.forEach { view ->
                view.setOnClickListener(this@AppearanceSettingsActivity)
            }
            // theme toggles
            themeViews.forEach {
                it.setOnClickListener(this@AppearanceSettingsActivity)
            }
            // system settings toggle
            systemSettingsSwitch.setThemedContent {
                SessionSwitch(
                    checked = viewModel.uiState.collectAsState().value.followSystem,
                    onCheckedChange = viewModel::setNewFollowSystemSettings,
                    enabled = true,
                    qaTag = R.string.qa_preferences_appearance_follow_system
                )
            }
            systemSettingsSwitchHolder.setOnClickListener {
                viewModel.setNewFollowSystemSettings(!viewModel.uiState.value.followSystem)
            }
            // The switch is hidden from accessibility services, so the row stands in for it and
            // TalkBack reads the title, subtitle and on/off state as one setting. TalkBack doesn't
            // read a Switch node's child text, so the label is set explicitly, and without a state
            // description it says "checked" as well as "on".
            ViewCompat.setAccessibilityDelegate(systemSettingsSwitchHolder, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    val checked = viewModel.uiState.value.followSystem
                    info.className = Switch::class.java.name
                    info.text = "${systemSettingsSwitchTitle.text}, ${systemSettingsSwitchSubtitle.text}"
                    info.isCheckable = true
                    info.isChecked = checked
                    info.stateDescription = getString(if (checked) R.string.on else R.string.off)
                }
            })

            systemSettingsAppIcon.setOnClickListener {
                startActivity(Intent(this@AppearanceSettingsActivity, AppDisguiseSettingsActivity::class.java))
            }
        }

        lifecycleScope.launchWhenResumed {
            viewModel.uiState.collectLatest { themeState ->
                val (theme, accent) = themeState
                updateSelectedTheme(theme)
                updateSelectedAccent(accent)
                if (currentTheme != null && currentTheme != themeState) {
                    recreate()
                } else {
                    currentTheme = themeState
                }
            }
        }
    }
}
