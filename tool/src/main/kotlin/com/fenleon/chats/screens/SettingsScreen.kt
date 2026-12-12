package com.fenleon.chats.screens

import com.fenleon.chats.ChatsMethods
import android.Manifest
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.first
import com.fenleon.chats.ChatClient
import com.fenleon.chats.ChatSettings
import com.fenleon.chats.MessageAlertStore
import com.fenleon.chats.MessageCheckSetting
import com.fenleon.chats.MessageCheckInterval
import com.fenleon.chats.scheduleMessageCheck
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SealedLightContext
import com.thelightphone.sdk.rememberPermissionRequestLauncher
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Tool settings: the account panel (login setup + verification) lives behind
 * the Account row, and toggles control the "seen" marker + data-saver media
 * downloads. The status-heavy content — account state, sync progress,
 * encryption — moved to [AccountScreen].
 */
class SettingsViewModel : LightViewModel<Unit>() {

    val account = MutableStateFlow<ChatsMethods.GetAccountState.Response?>(null)
    val connection = MutableStateFlow<ChatsMethods.GetConnectionState.Response?>(null)

    override fun onAppPause() {
        super.onAppPause()
        ChatClient.stopSync()
    }

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        // Open-only sync driver (see ChatListScreen): resume re-fires this.
        ChatClient.startSync()
        // No thread is on screen here; let the companion notify again.
        viewModelScope.launch { ChatClient.setActiveRoom(null) }
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            account.value = ChatClient.accountState()
            connection.value = ChatClient.connectionState()
        }
    }

    /** "Check for messages every" (the background alert check). Process-wide:
     *  a screen rebuild must not repaint a stale value. */
    val checkInterval = MessageCheckSetting.interval

    fun loadCheckInterval(lightContext: SealedLightContext) = MessageCheckSetting.load(lightContext)

    fun setCheckInterval(lightContext: SealedLightContext, value: MessageCheckInterval) =
        MessageCheckSetting.set(lightContext, value)

    /** Persists a tool toggle (the screen supplies its DataStore). */
    fun setSetting(lightContext: SealedLightContext, flow: MutableStateFlow<Boolean>, value: Boolean) {
        viewModelScope.launch {
            ChatSettings.set(lightContext, flow, value)
        }
    }
}

class SettingsScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, SettingsViewModel>(sealedActivity) {

    override val viewModelClass: Class<SettingsViewModel>
        get() = SettingsViewModel::class.java

    override fun createViewModel(): SettingsViewModel = SettingsViewModel()

    @Composable
    override fun Content() {
        val account by viewModel.account.collectAsState()
        val connection by viewModel.connection.collectAsState()
        val downloadOverMobile by ChatSettings.downloadOverMobile.collectAsState()
        val themeColors by LightThemeController.colors.collectAsState()
        val checkInterval by viewModel.checkInterval.collectAsState()
        // Off → on asks once for the notification grant (declared in
        // lighttool.toml; Android drops the post without it). Asked AFTER the
        // choice is applied — an activity start in the picker's tap path ate
        // the first press.
        val notificationPermission = rememberPermissionRequestLauncher(Manifest.permission.POST_NOTIFICATIONS)

        // Load the persisted toggle once (idempotent) before rendering it.
        LaunchedEffect(Unit) {
            ChatSettings.load(lightContext)
            viewModel.loadCheckInterval(lightContext)
        }

        LightTheme(colors = themeColors) {
            Box(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(LightThemeTokens.colors.background),
                ) {
                LightTopBar(
                    leftButton = LightBarButton.LightIcon(
                        icon = LightIcons.BACK,
                        onClick = { goBack() },
                        contentDescription = "Back to chats",
                    ),
                    center = LightTopBarCenter.Text("Settings"),
                )
                Box(modifier = Modifier.weight(1f)) {
                    LightScrollView {
                        Column(modifier = Modifier.padding(vertical = 0.5f.gridUnitsAsDp())) {
                            SettingsRow(
                                label = "Account",
                                // Main text: the @username once signed in, "Sign
                                // In" otherwise (feedback 2026-08-19).
                                value = account?.let {
                                    if (it.loggedIn == true) it.userId ?: "Signed in"
                                    else "Sign In"
                                } ?: "…",
                                onClick = { navigateTo(screenFactory = { AccountScreen(it) }) },
                            )
                            // Features panel: the display toggles (reactions,
                            // seen status, room-list timestamps, markdown)
                            // moved there (feedback 2026-09-22).
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .lightClickable(onClick = {
                                        navigateTo(screenFactory = { FeaturesScreen(it) })
                                    })
                                    .padding(horizontal = 2f.gridUnitsAsDp(), vertical = 0.75f.gridUnitsAsDp()),
                            ) {
                                LightText(text = "Features", variant = LightTextVariant.Heading)
                            }
                            ToggleRow(
                                checked = !downloadOverMobile,
                                title = "Data Saver Mode",
                                subtitle = "Only use Wifi for downloading media",
                                onToggle = {
                                    viewModel.setSetting(lightContext, ChatSettings.downloadOverMobile, !downloadOverMobile)
                                },
                            )
                            // Message alerts' background check: a selection
                            // panel (Networks grammar), not a cycling row.
                            SettingsRow(
                                label = "Check for messages every",
                                value = checkInterval.label,
                                onClick = {
                                    navigateTo(
                                        screenFactory = { MessageCheckScreen(it, checkInterval) },
                                    ) { choice ->
                                        if (choice != null) {
                                            val enabling = checkInterval == MessageCheckInterval.Off &&
                                                choice != MessageCheckInterval.Off
                                            viewModel.setCheckInterval(lightContext, choice)
                                            if (enabling && !lightContext.notifications.canPostNotifications()) {
                                                notificationPermission?.launch()
                                            }
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
                LightBottomBar(
                    modifier = Modifier.navigationBarsPadding(),
                    items = listOf(null, null, null),
                )
                }
            }
        }
    }
}

/**
 * "Check for messages every" picker — the Networks panel's grammar: every row
 * full color at Heading, the active one underlined, the choice pops back.
 */
class MessageCheckScreen(
    sealedActivity: SealedLightActivity,
    private val selected: MessageCheckInterval,
) : SimpleLightScreen<MessageCheckInterval>(sealedActivity) {

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()

        LightTheme(colors = themeColors) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
                LightTopBar(
                    leftButton = LightBarButton.LightIcon(
                        icon = LightIcons.BACK,
                        onClick = { goBack() },
                        contentDescription = "Back to settings",
                    ),
                    center = LightTopBarCenter.Text("Check for messages"),
                )
                LightScrollView {
                    MessageCheckInterval.entries.forEach { interval ->
                        LightText(
                            text = interval.label,
                            variant = LightTextVariant.Heading,
                            underline = interval == selected,
                            modifier = Modifier
                                .fillMaxWidth()
                                // Return the choice only: starting the
                                // permission activity here swallowed the tap
                                // (the setting needed a second press).
                                .lightClickable { goBack(interval) }
                                .padding(horizontal = 2f.gridUnitsAsDp(), vertical = 1.2f.gridUnitsAsDp()),
                        )
                    }
                }
            }
        }
    }
}

/** A plain settings row that opens something (the Account panel). Value-row
 *  anatomy (DESIGN.md §6): the label is the Copy-sized top text, the value the
 *  Heading-sized main text; flush-left (no icon gutter, unlike toggle rows). */
@Composable
internal fun SettingsRow(
    label: String,
    value: String?,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick)
            .padding(horizontal = 2f.gridUnitsAsDp(), vertical = 0.75f.gridUnitsAsDp()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column {
            LightText(
                text = label,
                // Value-row top-text label — Detail-sized, as small as the
                // subtexts (DESIGN.md §6, feedback 2026-08-19).
                variant = LightTextVariant.Detail,
            )
            if (value != null) {
                LightText(
                    text = value,
                    // Value-row main text — Heading. Pulled up into the label's
                    // descender space so the two sit almost touching (the emulator
                    // letterboxes ~0.66×, so the ink gap renders ~1.5× on the
                    // LP3).
                    variant = LightTextVariant.Heading,
                    modifier = Modifier.offset(y = (-3).dp),
                )
            }
        }
    }
}

/** A toggle row (the show-read-status switch); shared with [FeaturesScreen]. */
@Composable
internal fun ToggleRow(
    checked: Boolean,
    title: String,
    subtitle: String? = null,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable(onClick = onToggle)
            .padding(horizontal = 2f.gridUnitsAsDp(), vertical = 0.75f.gridUnitsAsDp()),
        // The toggle sits immediately left of its action label, the row
        // top-aligned so it lines up with the main label — not centered
        // between the label and the caption (same as Audiobooks Settings).
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier.size(36.dp),
            contentAlignment = Alignment.Center,
        ) {
            LightIcon(
                icon = if (checked) LightIcons.TOGGLE_STATE_ON else LightIcons.TOGGLE_STATE_OFF,
                // 2 gu ≈ the native LP3 switch pill (59×23 px ink; was 1.5 gu
                // and read too small — feedback 2026-08-19).
                size = 2f,
                contentDescription = title,
            )
        }
        Spacer(Modifier.width(12.dp))
        Column {
            LightText(
                text = title,
                // Settings-row primary label — Heading per DESIGN.md.
                variant = LightTextVariant.Heading,
            )
            // Settings sub-caption — Detail (20 sp) per DESIGN.md §6-7; full
            // color like the labels, sitting almost touching the title.
            if (subtitle != null) {
                LightText(
                    text = subtitle,
                    variant = LightTextVariant.Detail,
                )
            }
        }
    }
}
