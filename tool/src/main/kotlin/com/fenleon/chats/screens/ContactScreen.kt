package com.fenleon.chats.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.fenleon.chats.ChatLabels
import com.fenleon.chats.ChatSettings
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
/**
 * The contact overlay: tapping the thread's top-bar
 * room name opens a minimal contact page — Name, the other party's
 * identifier (same size as the name, second line), and the
 * network underneath as the small subtext (WhatsApp / Instagram). No top
 * bar; the bottom bar carries only an X in the middle to dismiss. The
 * identity block sits near the screen's vertical center; the PIN / MUTE /
 * ARCHIVE toggles sit centred between the network tag and the bottom bar's
 * X.
 * Data source: the identifier is the contact's real number/username,
 * resolved by the companion from the bridge's contact API when the room
 * data doesn't carry it (WhatsApp LID heroes, Instagram usernames);
 * the room-data localpart heuristic is the fallback. The user
 * offered the LP3's phone contact panel as a design reference; revisit the
 * layout when it's shared.
 */
class ContactScreen(
    sealedActivity: SealedLightActivity,
    private val roomId: String,
    private val name: String,
    private val network: String?,
    /**
     * For rooms inside a bridged community (WhatsApp community groups): the
     * community's own name. Renders as the second Heading line when the room
     * has no identifier — the group fills the slot the id occupies for 1:1s.
     */
    private val community: String? = null,
    private val identifier: String?,
    /**
     * The contact's identifier, resolved by the companion from the room data
     * (a @whatsapp_<number> ghost, the number the bridge used as the
     * displayname before syncing the profile name) or the bridge's contact
     * API (LID-resolved numbers, Instagram usernames). Renders as the second
     * Heading line under the name; the identifier wins when it IS the number
     * (phone-ghost contacts), otherwise the companion-resolved phone.
     */
    private val phone: String? = null,
    /**
     * Mute state: the MUTE button under the network line reads
     * MUTE / UNMUTE; muting stops notifications for the room while the unread
     * badge stays. A StateFlow — the thread keeps it in sync with other
     * devices while the panel is open.
     */
    private val muted: StateFlow<Boolean> = MutableStateFlow(false),
    /** Flips the room's mute server-side; the panel mirrors the new state locally. */
    private val onToggleMute: () -> Unit = {},
    /**
     * Pin state: the PIN button reads PIN / UNPIN; pinned chats
     * sort to the top of the room list and their rows drop the latest
     * timestamp. StateFlow like [muted].
     */
    private val pinned: StateFlow<Boolean> = MutableStateFlow(false),
    /** Flips the room's pin server-side (m.favourite tag); the panel mirrors locally. */
    private val onTogglePin: () -> Unit = {},
    /**
     * Archive state: the ARCHIVE button reads ARCHIVE /
     * UNARCHIVE; archived rooms hide from the main list and go silent,
     * reachable only via search VIEW ALL. StateFlow like [muted].
     */
    private val archived: StateFlow<Boolean> = MutableStateFlow(false),
    /** Flips the room's archive server-side (Beeper inbox.done); the panel mirrors locally. */
    private val onToggleArchive: () -> Unit = {},
) : SimpleLightScreen<Unit>(sealedActivity) {

    /** One full-width toggle button in the stacked block (LP3 feedback 2026-08-28). */
    @Composable
    private fun ToggleButton(label: String, onClick: () -> Unit) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .lightClickable(onClick = onClick)
                .padding(vertical = 0.5f.gridUnitsAsDp()),
            contentAlignment = Alignment.Center,
        ) {
            LightText(text = label, variant = LightTextVariant.Button)
        }
    }

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val isMuted by muted.collectAsState()
        val isPinned by pinned.collectAsState()
        val isArchived by archived.collectAsState()
        val labelAssignments by ChatLabels.assignments.collectAsState()
        val showLabels by ChatSettings.showLabels.collectAsState()
        val label = labelAssignments[roomId]
        LaunchedEffect(Unit) {
            ChatSettings.load(lightContext)
            ChatLabels.load(lightContext)
        }

        LightTheme(colors = themeColors) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
                // Identity block, then the toggles, with three weighted
                // spacers setting the gaps independently. 21: 3: 8
                // (measured on the 1080x1240 @ 480 grid), keeping the name
                // block centering near the screen's vertical middle.
                Spacer(modifier = Modifier.weight(21f))
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                        LightText(
                            text = name,
                            variant = LightTextVariant.Heading,
                            align = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        // The id (number/username) as the second line, the same
                        // size as the name; the network tag stays small
                        // underneath. Groups with no id
                        // show the community name in this slot — except the
                        // community's own room, where the community IS the name.
                        (identifier ?: phone ?: community?.takeUnless {
                            it.equals(name, ignoreCase = true)
                        })?.takeIf { it.isNotBlank() }?.let {
                            LightText(
                                text = it,
                                variant = LightTextVariant.Heading,
                                align = TextAlign.Center,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 0.5f.gridUnitsAsDp()),
                            )
                        }
                        network?.takeIf { it.isNotBlank() }?.let {
                            LightText(
                                text = it,
                                variant = LightTextVariant.Detail,
                                // Solid white — the network line reads like the
                                // name above it, not dimmed.
                                align = TextAlign.Center,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 0.5f.gridUnitsAsDp()),
                            )
                        }
                    }
                // Gap: name block → buttons. Equal to the gap below the
                // buttons, so the toggle block sits centred between the
                // {network} tag and the X. 21: 5.5
                // (21/32 of the free space).
                Spacer(modifier = Modifier.weight(5.5f))
                // Toggle block (LP3 feedback 2026-08-28): three full-width
                // buttons stacked with a tight 0.25gu gap.
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(0.25f.gridUnitsAsDp()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    ToggleButton(if (isPinned) "UNPIN" else "PIN", onTogglePin)
                    // Custom label: below PIN, above MUTE (LP3 feedback
                    // 2026-12-13). Unlabelled → LABEL opens the picker
                    // (ADD NEW / rename live there); labelled → UNLABEL
                    // clears it here (feedback 2026-12-13: no NO LABEL row).
                    // Hidden when Labels is turned off in Settings → Features.
                    if (showLabels) {
                        ToggleButton(
                            if (label != null) "UNLABEL" else "LABEL",
                            onClick = {
                                if (label != null) {
                                    ChatLabels.assign(lightContext, roomId, null)
                                } else {
                                    navigateTo(screenFactory = { LabelPickerScreen(it, roomId) })
                                }
                            },
                        )
                    }
                    ToggleButton(if (isMuted) "UNMUTE" else "MUTE", onToggleMute)
                    ToggleButton(if (isArchived) "UNARCHIVE" else "ARCHIVE", onToggleArchive)
                }
                Spacer(modifier = Modifier.weight(5.5f))
                LightBottomBar(
                    modifier = Modifier.navigationBarsPadding(),
                    items = listOf(
                        null,
                        LightBarButton.LightIcon(
                            icon = LightIcons.CLOSE,
                            // Pop with a Unit result so the caller's navigateTo
                            // callback fires — the room list's panel stops its
                            // flag poll on dismissal (ThreadScreen pattern).
                            onClick = { goBack(Unit) },
                            contentDescription = "Close contact",
                        ),
                        null,
                    ),
                )
            }
        }
    }
}
