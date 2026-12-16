package com.fenleon.chats.screens

import com.thelightphone.sdk.textentry.LightTextEditResult
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.fenleon.chats.ChatLabels
import com.fenleon.chats.ChatSettings
import com.thelightphone.sdk.SealedLightActivity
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

/**
 * The network picker: "All", then the custom labels (Favourites by default),
 * then each bridged account (WhatsApp, Instagram, …). The selection pops back
 * with the label; the chat list's bottom-right menu opens this panel.
 *
 * Labels are tool-local custom groups — never bridged networks. EDIT is always
 * there: it narrows the panel to the labels only (no All/networks), puts an X
 * beside each deletable label, makes a label's tap open its rename editor,
 * and reveals ADD LABEL (the standard text entry) in the bottom bar — edit
 * mode is the only time the bar is shown, so the plain panel uses the full
 * height. The first label (Favourites) is persistent — renameable, never
 * deletable. DONE leaves edit mode and the back chevron returns to the
 * current network/label.
 *
 * Result is a non-null [AccountChoice] wrapper — the SDK only delivers non-null
 * screen results, so a bare `null` ("All") would be dropped and the list would
 * be stuck on the previous account.
 */
data class AccountChoice(
    val label: String?,
    /** True when [label] is a custom label, false for All/a network. */
    val custom: Boolean = false,
)

class AccountsScreen(
    sealedActivity: SealedLightActivity,
    private val accounts: List<String>,
    private val selectedNetwork: String?,
    private val selectedLabel: String? = null,
) : SimpleLightScreen<AccountChoice>(sealedActivity) {

    // Screen-scoped so edit mode survives the trip to the rename editor (a
    // composition-scoped remember would reset when that screen pops back).
    private val editingState = mutableStateOf(false)

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val labels by ChatLabels.labels.collectAsState()
        val showLabels by ChatSettings.showLabels.collectAsState()
        val editing = editingState.value && showLabels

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
                Box {
                    LightTopBar(
                        leftButton = LightBarButton.LightIcon(
                            icon = LightIcons.BACK,
                            onClick = { goBack() },
                            contentDescription = "Back to chats",
                        ),
                        center = LightTopBarCenter.Text("Networks"),
                    )
                    // Persistent EDIT, Button-sized with a 1-unit end inset —
                    // the SDK's own right slot is Fine-sized and flush.
                    // Labels off (Features): no label manager to open.
                    if (showLabels) {
                        TopBarTextButton(
                            text = if (editing) "DONE" else "EDIT",
                            onClick = { editingState.value = !editingState.value },
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .padding(end = 1f.gridUnitsAsDp()),
                        )
                    }
                }
                LightScrollView(modifier = Modifier.weight(1f)) {
                    // Edit mode is a label manager: only the labels show.
                    if (!editing) {
                        AccountRow(
                            label = "All",
                            active = selectedNetwork == null && selectedLabel == null,
                            onClick = { goBack(AccountChoice(null)) },
                        )
                    }
                    if (showLabels) labels.forEach { label ->
                        AccountRow(
                            label = label,
                            // No selection underline while managing labels.
                            active = !editing && selectedLabel == label,
                            // In edit mode a label row opens its rename editor;
                            // otherwise it selects the label as the filter.
                            onClick = {
                                if (editing) {
                                    editText(title = "Rename label", text = label) { result ->
                                        val name = (result as? LightTextEditResult.Submitted)
                                            ?.text?.trim().orEmpty()
                                        if (name.isNotEmpty()) {
                                            ChatLabels.rename(lightContext, label, name)
                                        }
                                    }
                                } else {
                                    goBack(AccountChoice(label, custom = true))
                                }
                            },
                            // Edit mode drops the end inset so the X sits at
                            // the row's right edge.
                            endPaddingUnits = if (editing) 0f else 2f,
                            // The first label is persistent: no delete X.
                            trailing = if (editing && label != labels.firstOrNull()) {
                                {
                                    Box(
                                        modifier = Modifier
                                            .lightClickable {
                                                ChatLabels.delete(lightContext, label)
                                            }
                                            // Only a start inset — the X sits
                                            // at the row's right edge.
                                            .padding(start = 0.5f.gridUnitsAsDp()),
                                    ) {
                                        LightIcon(
                                            icon = LightIcons.CLOSE,
                                            size = 1.2f,
                                            contentDescription = "Delete $label",
                                        )
                                    }
                                }
                            } else {
                                null
                            },
                        )
                    }
                    if (!editing) {
                        accounts.forEach { account ->
                            AccountRow(
                                label = account,
                                active = selectedNetwork == account,
                                onClick = { goBack(AccountChoice(account)) },
                            )
                        }
                    }
                }
                // The bar exists only for ADD LABEL; without it the panel
                // uses the full height.
                if (editing) {
                    LightBottomBar(
                        modifier = Modifier.navigationBarsPadding(),
                        items = listOf(
                            null,
                            LightBarButton.Text(
                                text = "ADD LABEL",
                                onClick = {
                                    editText(title = "New label", text = "") { result ->
                                        val name = (result as? LightTextEditResult.Submitted)
                                            ?.text?.trim().orEmpty()
                                        if (name.isNotEmpty()) ChatLabels.add(lightContext, name)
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
}

@Composable
private fun AccountRow(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    trailing: (@Composable () -> Unit)? = null,
    endPaddingUnits: Float = 2f,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick)
            // Generous vertical padding — the choices need air between them
            // (feedback 2026-08-22: 1.5 gu was too roomy; the LP3's Ringer
            // Mode rows sit at a 200 px pitch, which is ~1.2 gu around the
            // Heading box).
            .padding(
                start = 2f.gridUnitsAsDp(),
                end = endPaddingUnits.gridUnitsAsDp(),
                top = 1.2f.gridUnitsAsDp(),
                bottom = 1.2f.gridUnitsAsDp(),
            ),
    ) {
        LightText(
            text = label,
            // Networks is an option panel — row label at Heading per DESIGN.md.
            variant = LightTextVariant.Heading,
            // Every row full color; the selected one is underlined — selection
            // is conveyed by underline, not color (design rule, feedback 2026-08-21).
            underline = active,
            modifier = Modifier.weight(1f),
        )
        trailing?.invoke()
    }
}

/** Top-bar text action (the other tools' TopBarTextButton): Button-sized on a
 *  3.5-unit-wide, bar-height tap target, inset from the edge. */
@Composable
private fun TopBarTextButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .height(3f.gridUnitsAsDp())
            .widthIn(min = 3.5f.gridUnitsAsDp())
            .lightClickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        LightText(
            text = text,
            variant = LightTextVariant.Button,
            maxLines = 1,
        )
    }
}
