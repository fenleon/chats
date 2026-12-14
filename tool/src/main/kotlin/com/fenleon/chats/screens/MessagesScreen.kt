package com.fenleon.chats.screens

import android.Manifest
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.fenleon.chats.ChatClient
import com.fenleon.chats.ChatsMethods
import com.fenleon.chats.MessageCheckInterval
import com.fenleon.chats.MessageCheckSetting
import com.fenleon.chats.server.MatrixRepository
import com.fenleon.chats.server.SyncHealth
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SealedLightContext
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.rememberPermissionRequestLauncher
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * The Messages panel (Settings → Messages): sync status, Manual Sync Now,
 * and the background "Sync messages every" check. Moved out of the Account
 * panel (LP3 feedback 2026-12-13); history-recovery status lives on Account
 * (LP3 feedback 2026-12-14).
 */
class MessagesViewModel : LightViewModel<Unit>() {

    val connection = MutableStateFlow<ChatsMethods.GetConnectionState.Response?>(null)
    val delivery = MutableStateFlow<MatrixRepository.DeliveryHealth?>(null)

    private var pollJob: Job? = null

    override fun onAppPause() {
        super.onAppPause()
        ChatClient.stopSync()
        stopPolling()
    }

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        ChatClient.startSync()
        viewModelScope.launch { ChatClient.setActiveRoom(null) }
        refreshStatus()
        startPolling()
    }

    override fun onScreenHide(screen: SimpleLightScreen<Unit>) {
        super.onScreenHide(screen)
        stopPolling()
    }

    /** Same long-poll status tick as the Account panel. */
    private fun startPolling() {
        if (pollJob?.isActive == true) return
        pollJob = viewModelScope.launch {
            var last = 0L
            while (true) {
                val revision = ChatClient.waitForStatusChange(last)
                if (revision != last) last = revision
                refreshStatus()
            }
        }
    }

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    fun refreshStatus() {
        viewModelScope.launch {
            connection.value = ChatClient.connectionState()
            delivery.value = ChatClient.deliveryHealth()
        }
    }

    /** "Sync messages every" (the background alert check). */
    val checkInterval = MessageCheckSetting.interval

    fun loadCheckInterval(lightContext: SealedLightContext) = MessageCheckSetting.load(lightContext)

    fun setCheckInterval(lightContext: SealedLightContext, value: MessageCheckInterval) =
        MessageCheckSetting.set(lightContext, value)
}

class MessagesScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, MessagesViewModel>(sealedActivity) {

    override val viewModelClass: Class<MessagesViewModel>
        get() = MessagesViewModel::class.java

    override fun createViewModel(): MessagesViewModel = MessagesViewModel()

    @Composable
    override fun Content() {
        val connection by viewModel.connection.collectAsState()
        val delivery by viewModel.delivery.collectAsState()
        val checkInterval by viewModel.checkInterval.collectAsState()
        val themeColors by LightThemeController.colors.collectAsState()
        // Off → on asks once for the notification grant (declared in
        // lighttool.toml); asked AFTER the choice is applied.
        val notificationPermission = rememberPermissionRequestLauncher(Manifest.permission.POST_NOTIFICATIONS)

        LaunchedEffect(Unit) { viewModel.loadCheckInterval(lightContext) }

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
                    center = LightTopBarCenter.Text("Messages"),
                )
                Box(modifier = Modifier.weight(1f)) {
                    LightScrollView(
                        modifier = Modifier.padding(top = 0.5f.gridUnitsAsDp()),
                    ) {
                        Column(modifier = Modifier.padding(vertical = 0.5f.gridUnitsAsDp())) {
                            SyncStatusRow(connection = connection, delivery = delivery)
                            // Manual Sync Now: kicks a real round now — the
                            // success stamps last-updated and bumps the
                            // revision, which refetches this screen — then
                            // opens the confirming popover.
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .lightClickable(onClick = {
                                        ChatClient.syncNow()
                                        navigateTo(screenFactory = { SyncingPanel(it) })
                                    })
                                    .padding(
                                        horizontal = 2f.gridUnitsAsDp(),
                                        vertical = 0.75f.gridUnitsAsDp(),
                                    ),
                            ) {
                                LightText(text = "Manual Sync Now", variant = LightTextVariant.Heading)
                            }
                            SettingsRow(
                                label = "Sync messages every",
                                value = checkInterval.label,
                                onClick = {
                                    navigateTo(
                                        screenFactory = { MessageCheckScreen(it, checkInterval) },
                                    ) { choice ->
                                        if (choice != null) {
                                            val enabling = checkInterval == MessageCheckInterval.Off &&
                                                choice != MessageCheckInterval.Off
                                            viewModel.setCheckInterval(lightContext, choice)
                                            if (enabling &&
                                                !lightContext.notifications.canPostNotifications()
                                            ) {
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

/** A read-only status row — the "Message sync status" label over the current
 *  status: "last updated X ago" once the round is settled, "recovering message
 *  history" while the history restore/backfill is still running, else the
 *  working word alone ("syncing", "offline"). Not clickable — Manual Sync Now
 *  is its own row below. */
@Composable
private fun SyncStatusRow(
    connection: ChatsMethods.GetConnectionState.Response?,
    delivery: MatrixRepository.DeliveryHealth?,
) {
    Column(
        modifier = Modifier.padding(horizontal = 2f.gridUnitsAsDp(), vertical = 0.75f.gridUnitsAsDp()),
    ) {
        LightText(text = "Message sync status", variant = LightTextVariant.Detail)
        val syncedSettled = connection?.let { state ->
            val backfillSettled = state.backfillRoomsTotal == 0 ||
                state.backfillRoomsDone >= state.backfillRoomsTotal
            val storeCaughtUp = state.roomsJoined > 0 &&
                state.roomsProjected >= state.roomsJoined
            state.state == "syncing" && storeCaughtUp && backfillSettled
        } == true
        val value = if (connection == null) {
            "…"
        } else {
            val state = connection
            val historyRecovering = state.restoreScanning || state.restoreHealing ||
                (state.backfillRoomsTotal > 0 &&
                    state.backfillRoomsDone < state.backfillRoomsTotal)
            when {
                historyRecovering -> "recovering message history"
                syncedSettled -> delivery?.lastSuccessfulRoundAtMs
                    ?.takeIf { it > 0 }
                    ?.let {
                        val age = SyncHealth.ago(System.currentTimeMillis() - it)
                        if (age == "just now") "last updated $age" else "last updated $age ago"
                    }
                    ?: "never synced"
                state.state == "offline" -> "offline"
                // Trixnity reports INITIAL_SYNC (mapped to "connecting") for
                // the WHOLE first sync round — say syncing once rooms landed.
                state.state == "connecting" && state.roomsTotal > 0 -> "syncing"
                state.state == "connecting" -> "connecting"
                state.state == "syncing" -> "syncing"
                else -> state.state
            }
        }
        OneLineValue(
            text = value,
            modifier = Modifier.offset(y = (-3).dp),
        )
    }
}
