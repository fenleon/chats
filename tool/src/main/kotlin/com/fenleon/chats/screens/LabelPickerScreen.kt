package com.fenleon.chats.screens

import com.thelightphone.sdk.textentry.LightTextEditResult
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import com.fenleon.chats.ChatLabels
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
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

/**
 * Label assignment for one contact: the custom labels, the assigned one
 * underlined. Selecting assigns in place (no pop), and tapping the assigned
 * label again clears it. The top bar stays "Label" — renaming lives on the
 * label's feed title and in Networks' edit mode. ADD NEW opens the same text
 * entry as Networks → ADD LABEL and assigns the new label to this contact.
 * Unlabelling is also on the contact panel's UNLABEL toggle.
 */
class LabelPickerScreen(
    sealedActivity: SealedLightActivity,
    private val roomId: String,
) : SimpleLightScreen<Unit>(sealedActivity) {

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val labels by ChatLabels.labels.collectAsState()
        val assignments by ChatLabels.assignments.collectAsState()
        val current = assignments[roomId]

        LaunchedEffect(Unit) { ChatLabels.load(lightContext) }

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
                        contentDescription = "Back to contact",
                    ),
                    center = LightTopBarCenter.Text("Label"),
                )
                LightScrollView(modifier = Modifier.weight(1f)) {
                    labels.forEach { label ->
                        LabelRow(
                            label = label,
                            active = current == label,
                            onClick = {
                                ChatLabels.assign(
                                    lightContext,
                                    roomId,
                                    if (current == label) null else label,
                                )
                            },
                        )
                    }
                }
                LightBottomBar(
                    modifier = Modifier.navigationBarsPadding(),
                    items = listOf(
                        null,
                        LightBarButton.Text(
                            text = "ADD NEW",
                            onClick = {
                                editText(title = "New label", text = "") { result ->
                                    val name = (result as? LightTextEditResult.Submitted)
                                        ?.text?.trim().orEmpty()
                                    if (name.isNotEmpty()) {
                                        val stored = ChatLabels.add(lightContext, name)
                                        if (stored != null) {
                                            ChatLabels.assign(lightContext, roomId, stored)
                                        }
                                    }
                                }
                            },
                        ),
                        null,
                    ),
                )
            }
        }
    }
}

@Composable
private fun LabelRow(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    LightText(
        text = label,
        variant = LightTextVariant.Heading,
        // Selection is an underline, not a color (design rule).
        underline = active,
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick)
            .padding(horizontal = 2f.gridUnitsAsDp(), vertical = 1.2f.gridUnitsAsDp()),
    )
}
