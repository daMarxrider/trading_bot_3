// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonElevation
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetState
import androidx.compose.material3.Text
import androidx.compose.material3.contentColorFor
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.PopupProperties
import io.github.damarxrider.tradebot.theme.EdgeShape
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.theme.PopupKind
import io.github.damarxrider.tradebot.theme.caps
import io.github.damarxrider.tradebot.theme.edgeSheet
import androidx.compose.foundation.interaction.MutableInteractionSource

/*
 * The app's dialogs, menus, bottom sheets and main buttons (#391). Each is Material 3's, unchanged in a plain theme; in
 * a theme with a distressed edge (Extra Edition, Letterpress Gazette, Green Phosphor, Neon Cyberdeck) the popups are
 * torn, chipped, glitched or notched sheets (theme/Distress.kt) and the buttons take the theme's corners and colours.
 * The pages import these instead of material3's; a test keeps it that way.
 */

/** Material's AlertDialog; a distressed sheet in an edge theme, its title in the headline face (see [DialogTitle]). */
@Composable
fun AlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: @Composable (() -> Unit)? = null,
    icon: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
    shape: Shape = AlertDialogDefaults.shape,
    containerColor: Color = AlertDialogDefaults.containerColor,
    iconContentColor: Color = AlertDialogDefaults.iconContentColor,
    titleContentColor: Color = AlertDialogDefaults.titleContentColor,
    textContentColor: Color = AlertDialogDefaults.textContentColor,
    tonalElevation: Dp = AlertDialogDefaults.TonalElevation,
    properties: DialogProperties = DialogProperties(),
) {
    val colors = LocalTradebotColors.current
    val edge = colors.edge
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = confirmButton,
        modifier = if (edge != null) modifier.edgeSheet(colors, PopupKind.Dialog) else modifier,
        dismissButton = dismissButton,
        icon = icon,
        title = title,
        text = text,
        shape = if (edge != null) EdgeShape(edge, PopupKind.Dialog) else shape,
        containerColor = if (edge != null) Color.Transparent else containerColor,
        iconContentColor = iconContentColor,
        titleContentColor = if (edge != null) colors.titleInk else titleContentColor,
        textContentColor = if (edge != null) colors.text else textContentColor,
        tonalElevation = if (edge != null) 0.dp else tonalElevation,
        properties = properties,
    )
}

/**
 * A dialog's title. In an edge theme it is set as the desktop's own title strip: the headline face, in capitals where
 * the theme wants them, a terminal's prompt before it ("> ", "// ") and an inked rule under it.
 */
@Composable
fun DialogTitle(text: String) {
    val colors = LocalTradebotColors.current
    val edge = colors.edge
    if (edge == null) {
        Text(text)
        return
    }
    val type = LocalTradebotType.current
    Text(
        edge.prompt + colors.caps(text),
        Modifier.fillMaxWidth().drawBehind { // the rule runs across the sheet, as the desktop's title strip
            val y = size.height + 6.dp.toPx()
            drawLine(colors.edgeInk, Offset(0f, y), Offset(size.width, y), strokeWidth = 2.dp.toPx())
        }.padding(bottom = 2.dp),
        color = colors.titleInk,
        style = type.dialogTitle,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

/** Material's DropdownMenu; a distressed sheet in an edge theme, its items clear of the edge. */
@Composable
fun DropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    offset: DpOffset = DpOffset(0.dp, 0.dp),
    scrollState: ScrollState = rememberScrollState(),
    properties: PopupProperties = PopupProperties(focusable = true),
    shape: Shape = MenuDefaults.shape,
    containerColor: Color = MenuDefaults.containerColor,
    tonalElevation: Dp = MenuDefaults.TonalElevation,
    shadowElevation: Dp = MenuDefaults.ShadowElevation,
    border: BorderStroke? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = LocalTradebotColors.current
    val edge = colors.edge
    if (edge == null) {
        androidx.compose.material3.DropdownMenu(
            expanded, onDismissRequest, modifier, offset, scrollState, properties, shape, containerColor,
            tonalElevation, shadowElevation, border, content,
        )
        return
    }
    val pad = edge.pad(PopupKind.Menu).dp
    androidx.compose.material3.DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier.edgeSheet(colors, PopupKind.Menu),
        offset = offset,
        scrollState = scrollState,
        properties = properties,
        shape = EdgeShape(edge, PopupKind.Menu),
        containerColor = Color.Transparent,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp, // a shadow would darken the painted sheet: the surface over it is see-through
        border = null,
    ) { Column(Modifier.padding(horizontal = pad, vertical = pad - 8.dp)) { content() } }
}

/** Material's ModalBottomSheet; a distressed sheet in an edge theme (its torn bottom runs off the screen). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModalBottomSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    sheetState: SheetState = rememberModalBottomSheetState(),
    sheetMaxWidth: Dp = BottomSheetDefaults.SheetMaxWidth,
    sheetGesturesEnabled: Boolean = true,
    shape: Shape = BottomSheetDefaults.ExpandedShape,
    containerColor: Color = BottomSheetDefaults.ContainerColor,
    contentColor: Color = contentColorFor(containerColor),
    tonalElevation: Dp = 0.dp,
    scrimColor: Color = BottomSheetDefaults.ScrimColor,
    dragHandle: @Composable (() -> Unit)? = { BottomSheetDefaults.DragHandle() },
    contentWindowInsets: @Composable () -> WindowInsets = { BottomSheetDefaults.windowInsets },
    properties: ModalBottomSheetProperties = ModalBottomSheetProperties(),
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = LocalTradebotColors.current
    val edge = colors.edge
    androidx.compose.material3.ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        // Material moves the sheet down inside this modifier, so the paint has to follow it by the same offset
        modifier = if (edge != null) modifier.edgeSheet(colors, PopupKind.Sheet) { sheetState.requireOffset() } else modifier,
        sheetState = sheetState,
        sheetMaxWidth = sheetMaxWidth,
        sheetGesturesEnabled = sheetGesturesEnabled,
        shape = if (edge != null) EdgeShape(edge, PopupKind.Sheet) else shape,
        containerColor = if (edge != null) Color.Transparent else containerColor,
        contentColor = if (edge != null) colors.text else contentColor,
        tonalElevation = tonalElevation,
        scrimColor = scrimColor,
        dragHandle = if (edge != null && dragHandle != null) {
            { BottomSheetDefaults.DragHandle(Modifier.padding(top = (edge.pad(PopupKind.Sheet) - 8f).coerceAtLeast(0f).dp), color = colors.edgeInk) }
        } else {
            dragHandle
        },
        contentWindowInsets = contentWindowInsets,
        properties = properties,
        content = content,
    )
}

/** The main buttons' corners in an edge theme (desktop `radius`); Material's pill elsewhere. */
@Composable
private fun buttonShape(default: Shape): Shape = LocalTradebotColors.current.radius?.let { RoundedCornerShape(it.dp) } ?: default

/** Material's Button; Extra Edition's are red (its primary buttons), the edge themes' square-cornered. */
@Composable
fun Button(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = ButtonDefaults.shape,
    colors: ButtonColors = ButtonDefaults.buttonColors(),
    elevation: ButtonElevation? = ButtonDefaults.buttonElevation(),
    border: BorderStroke? = null,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    interactionSource: MutableInteractionSource? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val palette = LocalTradebotColors.current
    val fill = palette.primary
    androidx.compose.material3.Button(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = buttonShape(shape),
        colors = if (fill != null) ButtonDefaults.buttonColors(containerColor = fill, contentColor = palette.onPrimary ?: Color.White) else colors,
        elevation = elevation,
        border = border,
        contentPadding = contentPadding,
        interactionSource = interactionSource,
        content = content,
    )
}

/** Material's OutlinedButton with the edge themes' corners. */
@Composable
fun OutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = ButtonDefaults.outlinedShape,
    colors: ButtonColors = ButtonDefaults.outlinedButtonColors(),
    elevation: ButtonElevation? = null,
    border: BorderStroke? = ButtonDefaults.outlinedButtonBorder(enabled),
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    interactionSource: MutableInteractionSource? = null,
    content: @Composable RowScope.() -> Unit,
) = androidx.compose.material3.OutlinedButton(
    onClick, modifier, enabled, buttonShape(shape), colors, elevation, border, contentPadding, interactionSource, content,
)
