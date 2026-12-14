package com.fenleon.chats.screens

import com.fenleon.chats.ChatsMethods
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import com.fenleon.chats.server.MatrixRepository
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LocalHapticsEnabled
import com.thelightphone.sdk.ui.designVerticalPxToSp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * The app's gesture buzz for row taps and long-press context panels: a
 * LongPress-type click (the app's standard click feel), gated by the same
 * LocalHapticsEnabled the SDK's lightClickable reads. (The SDK's context-based
 * haptic helper is plugin-banned in tool code, so this goes through Compose's
 * haptic API.) The state stays fresh across recompositions, so a gesture
 * handler can just call the returned lambda.
 */
/**
 * Chats-local copy of the SDK's internal text-height scaling: upstream keeps
 * `TextStyle.scaledForScreenHeight()` internal, but its math is public
 * ([designVerticalPxToSp]) — same result, no SDK change needed.
 */
@Composable
fun TextStyle.scaledForScreenHeight(): TextStyle {
    @Composable fun TextUnit.scaled(): TextUnit =
        if (this == TextUnit.Unspecified) this else value.designVerticalPxToSp()
    return copy(
        fontSize = fontSize.scaled(),
        lineHeight = lineHeight.scaled(),
        letterSpacing = letterSpacing.scaled(),
    )
}

@Composable
fun rememberHapticBuzz(): () -> Unit {
    val haptic = LocalHapticFeedback.current
    val enabled = rememberUpdatedState(LocalHapticsEnabled.current)
    return remember(haptic) {
        {
            if (enabled.value) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        }
    }
}

/**
 * The live room census both list screens poll (NO-SEAM): collects the
 * repository's roomList into [rooms] trimmed to the old GetAllRooms row shape
 * (no preview/unread — those never render on list rows); an empty census never
 * wipes the first frame's seed (or an already-loaded list) during a cold
 * start. Returns the job for the caller's on-screen-hide cancel.
 */
fun collectRoomCensus(
    scope: CoroutineScope,
    rooms: MutableStateFlow<List<ChatsMethods.GetRooms.Room>>,
): Job = scope.launch {
    MatrixRepository.roomList.collect { census ->
        census.map { it.copy(lastMessage = "", unreadCount = 0, lastEventId = null) }
            .takeIf { it.isNotEmpty() || rooms.value.isEmpty() }
            ?.let { rooms.value = it }
    }
}

/**
 * The contact-panel flag toggle shared by both screens: flips [flow] locally
 * and persists the new value server-side. [roomId] is re-read per toggle
 * (the chat list's panel room changes); a null room skips the persist.
 */
fun CoroutineScope.toggleAndPersist(
    flow: MutableStateFlow<Boolean>,
    roomId: () -> String?,
    persist: suspend (String, Boolean) -> Unit,
) {
    val next = !flow.value
    flow.value = next
    roomId()?.let { id ->
        // NonCancellable: the persist must survive the screen going away —
        // leaving the panel right after the tap cancelled the PUT mid-flight
        // and the failure handler reverted the optimistic flip (the
        // "archive did nothing" report; unarchive LP3 2026-09-28).
        launch(NonCancellable) { persist(id, next) }
    }
}

/** Status value that never wraps: the font steps down from Heading toward
 * Fine until the text fits one line. */
@Composable
fun OneLineValue(text: String, modifier: Modifier = Modifier) {
    val typography = LightThemeTokens.typography
    val scale = LocalConfiguration.current.screenHeightDp.toFloat() / 600f
    fun scaled(style: TextStyle) = style.copy(fontSize = (style.fontSize.value * scale).sp)
    Text(
        text = text,
        modifier = modifier,
        color = LightThemeTokens.colors.content,
        style = scaled(typography.heading),
        maxLines = 1,
        autoSize = TextAutoSize.StepBased(
            scaled(typography.fine).fontSize,
            scaled(typography.heading).fontSize,
        ),
    )
}
