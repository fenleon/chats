package com.fenleon.chats.screens

import com.fenleon.chats.ChatsMethods
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fenleon.chats.ChatClient
import com.fenleon.chats.ChatSettings
import com.fenleon.chats.ContextMenuAction
import com.fenleon.chats.R
import com.fenleon.chats.resolveContextMenuActions
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.delay
import androidx.compose.runtime.collectAsState

/** Media rows (photo/video/voice note) carry no copyable text — the body is
 *  a "[Photo]"/"[Video]"/duration marker, so the COPY row drops for them
 *  (LP3 feedback 2026-09-25). */
private val MEDIA_CONTENT_TYPES = setOf("image", "video", "audio")

/** What the context window is showing for the long-pressed message. */
private enum class ContextLevel {
    /** The stacked action rows (received: LIKE/REACT; own: EDIT/UNSEND). */
    Actions,

    /** The emoji grid the REACT row opens. */
    Reactions,
}

/**
 * The reaction keys, in the LP3 emoji panel's exact layout (3 rows x 8,
 * captured from the Phone tool's emoji panel): row 1 faces, row 2
 * hands, row 3 symbols. The string is the Matrix reaction key — it must stay
 * byte-identical everywhere (send + unsend + the served tag match).
 */
private val REACTION_ROWS = listOf(
    listOf("😅", "😊", "🙄", "😍", "😜", "😂", "😭", "😎"),
    listOf("👏", "👍", "👎", "🤞", "✌️", "👌", "👋", "🙏"),
    listOf("✨", "🔥", "❤️", "💔", "🏆", "🎯", "👑", "👀"),
)

/**
 * The context window: a black panel over the bottom
 * half of the screen for the long-pressed message — the Phone tool's overlay
 * panel presentation (measured from the LP3, 1080x1240 @ 480 dpi). Top level
 * stacks the action rows; REACT / EDIT REACTION open the 3x8 emoji grid; a
 * tap sets that reaction. Every completing action dismisses the panel. The
 * wide thin chevron at the very bottom center dismisses (any level).
 * Row order (feedback 2026-09-09): own messages EDIT / COPY / UNSEND — no
 * reply to self; other messages LIKE / REPLY / REACT (or EDIT REACTION /
 * REMOVE REACTION) / COPY — LIKE only while the reader has no reaction of
 * their own (feedback 2026-09-12). One own reaction at a time (replace
 * semantics).
 * Each row only shows while the message still allows it
 * ([ChatsMethods.GetMessages.Message.canEdit] / `canUnsend`, the
 * bridge's capability gate).
 * Raw black/white + fixed sizes are deliberate: this replicates a system
 * overlay panel (see the workspace's shared `tools/volume-panel/` replica),
 * not themed app UI. The panel covers the bottom bar while open — the Phone
 * tool's does the same.
 */
@Composable
fun ContextWindowOverlay(
    message: ChatsMethods.GetMessages.Message?,
    ownReaction: String?,
    onLike: () -> Unit,
    onReact: (String) -> Unit,
    onRemoveReaction: () -> Unit,
    onEdit: () -> Unit,
    onUnsend: () -> Unit,
    onDiscard: () -> Unit,
    onReply: () -> Unit,
    onCopy: () -> Unit,
    onDismiss: () -> Unit,
    canReply: Boolean = true,
    modifier: Modifier = Modifier,
) {
    if (message == null) return
    // Reactions off (Features panel): LIKE/REACT/EDIT REACTION/REMOVE
    // REACTION rows drop (feedback 2026-09-22).
    val reactionsOn by ChatSettings.showReactions.collectAsState()
    // Declared after the null check: closing the panel drops this slot, so a
    // reopened window always starts at the action rows.
    var level by remember { mutableStateOf(ContextLevel.Actions) }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .fillMaxHeight(0.5f)
            .background(Color.Black)
            // The panel is an overlay over the thread list, and Compose
            // dispatches pointer events to everything under the finger — a
            // background alone consumes nothing, so taps in the panel's empty
            // regions fell through to rows beneath (a voice-note play button
            // under LIKE). Swallow every event in
            // the panel's area; the action rows and the chevron are children
            // and see each pass first, so they keep working.
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false).consume()
                    while (true) {
                        val event = awaitPointerEvent()
                        event.changes.forEach { it.consume() }
                        if (event.changes.none { it.pressed }) break
                    }
                }
            },
    ) {
        when (level) {
            // The action rows read like bottom-bar
            // text buttons — the [LightTextVariant.Button] label, centered in
            // the row, rows sharing the panel height (centered vertically),
            // instead of the left-aligned Heading list rows.
            ContextLevel.Actions -> {
                // Media rows carry a "[Photo]"/"[Video]" marker in the body,
                // the real text in the caption (the row renders it under the
                // media) — copy the caption then, the body otherwise.
                val copyText = message.caption
                    ?.takeIf { message.body.startsWith("[") && message.body.endsWith("]") }
                    ?: message.body
                val actions = resolveContextMenuActions(
                    messageId = message.id,
                    isMine = message.isMine,
                    contentType = message.contentType,
                    copyText = copyText,
                    canEdit = message.canEdit,
                    canUnsend = message.canUnsend,
                    reactionsOn = reactionsOn,
                    ownReaction = ownReaction,
                    canReply = canReply,
                )
                val rows: List<Pair<String, () -> Unit>> = actions.map { action ->
                    action.label to when (action) {
                        ContextMenuAction.EDIT -> { { onEdit(); onDismiss() } }
                        ContextMenuAction.COPY -> { { ChatClient.copyToClipboard(copyText); onCopy(); onDismiss() } }
                        ContextMenuAction.UNSEND -> { { onUnsend(); onDismiss() } }
                        ContextMenuAction.DISCARD -> { { onDiscard(); onDismiss() } }
                        ContextMenuAction.LIKE -> { { onLike(); onDismiss() } }
                        ContextMenuAction.REPLY -> { { onReply(); onDismiss() } }
                        ContextMenuAction.REACT -> { { level = ContextLevel.Reactions } }
                        ContextMenuAction.EDIT_REACTION -> { { level = ContextLevel.Reactions } }
                        ContextMenuAction.REMOVE_REACTION -> { { onRemoveReaction(); onDismiss() } }
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        // The chevron zone stays clear so a row's tap target
                        // never sits under it.
                        .padding(bottom = ChevronZone),
                    // Bottom-bar-height rows, grouped at the panel's center —
                    // full-height weight(1f) rows sat too far apart.
                    verticalArrangement = Arrangement.Center,
                ) {
                    rows.forEach { (label, action) ->
                        // The 44 dp full-width row is layout spacing only —
                        // the tap target hugs the label (the full row fired
                        // on taps far off the text; feedback 2026-09-08).
                        Box(
                            modifier = Modifier
                                .height(44.dp)
                                .fillMaxWidth(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier.lightClickable(onClick = action),
                                contentAlignment = Alignment.Center,
                            ) {
                                LightText(
                                    text = label,
                                    variant = LightTextVariant.Button,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
            ContextLevel.Reactions -> Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
            ) {
                REACTION_ROWS.forEach { row ->
                    Row(modifier = Modifier.fillMaxWidth().height(EmojiCell)) {
                        row.forEach { key ->
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .lightClickable(onClick = {
                                        onReact(key)
                                        onDismiss()
                                    }),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(text = key, fontSize = EmojiFontSize)
                            }
                        }
                    }
                }
            }
        }
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .size(48.dp, 38.dp)
                .lightClickable(onClick = onDismiss),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painterResource(R.drawable.ic_lp3_chevron_down),
                contentDescription = "Close",
                contentScale = ContentScale.FillBounds,
                modifier = Modifier.size(width = 17.dp, height = 10.dp),
            )
        }
    }
}

/** A flash confirmation: a fullscreen black panel with [text] ("copied", or
 *  "saved" from the photo viewer) centered for one second (LP3 feedback
 *  2026-09-09; wording 2026-12-16) — replaces the system clipboard overlay.
 *  A tap dismisses it immediately. Mounted over the thread and the composer
 *  alike; both screens' COPY actions flip [visible]. The label wears the
 *  native overlay size — the raw Heading style, the volume-panel replica's
 *  own label treatment (`tools/volume-panel/VolumePanelOverlay.kt`) — which
 *  the SDK's scaled `LightTextVariant.Button` renders smaller than. */
@Composable
fun CopyFlashOverlay(
    visible: Boolean,
    onDismiss: () -> Unit,
    text: String = "copied",
) {
    if (!visible) return
    LaunchedEffect(Unit) {
        delay(1_000)
        onDismiss()
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .lightClickable(onClick = onDismiss),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = Color.White,
            style = LightThemeTokens.typography.heading,
        )
    }
}

// Geometry measured from the LP3 emoji panel (1080x1240 @ 480 dpi → px / 3).
/** Emoji cell height — row centers sit ~140 px (46.7 dp) apart. */
private val EmojiCell = 46.dp
/** The LP3 panel's glyphs at ~32 dp were too big in practice (LP3 feedback
 *  2026-09-03) — one size down. */
private val EmojiFontSize = 24.sp
/** The chevron's tap zone at the panel's bottom edge; action rows keep clear
 *  of it. The chevron itself touches the bottom edge — no float above it. */
private val ChevronZone = 38.dp
