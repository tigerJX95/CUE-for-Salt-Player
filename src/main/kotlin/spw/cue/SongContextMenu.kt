package spw.cue

import androidx.compose.foundation.ContextMenuArea
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.ContextMenuRepresentation
import androidx.compose.foundation.ContextMenuState
import androidx.compose.foundation.LocalContextMenuRepresentation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.round
import androidx.compose.ui.window.PopupPositionProvider
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.UnstableSaltUiApi
import com.moriafly.salt.ui.dialog.YesNoDialog
import com.moriafly.salt.ui.popup.PopupActionMenu
import com.moriafly.salt.ui.popup.popupMenuAnchor
import com.moriafly.salt.ui.popup.rememberPopupMenuAnchor
import com.moriafly.salt.ui.popup.rememberPopupState

@OptIn(UnstableSaltUiApi::class, ExperimentalComposeUiApi::class)
@Composable
internal fun SongContextMenu(
    items: () -> List<ContextMenuItem>, key: String, entry: String, source: CueRemovalSource,
    native: NativeCueMenuRequest?, menu: NativeSongMenu?,
    content: @Composable (Modifier) -> Unit
) {
    val checked = native?.checked(key) == true
    val batch = native?.canOpen(key) == true
    if (menu != null && native != null && (batch || !checked)) {
        val anchor = rememberPopupMenuAnchor()
        // Unchecked rows use the same host popup without changing any checkboxes.
        var single by remember(menu, entry, source, checked) { mutableStateOf(false) }
        if (single) {
            val state = rememberPopupState(true)
            val target = remember { CueSongMenuSelection(emptySet(), setOf(entry), setOf(source)) }
            val tracks = menu.select(anchor, target, state.expend)
            if (tracks != null) menu.render(state, anchor, tracks, null)
            if (tracks == null || !menu.showing(state, tracks)) {
                LaunchedEffect(state) { single = false }
            }
        }
        val input = Modifier.popupMenuAnchor(anchor).onPointerEvent(PointerEventType.Press) { event ->
            if (event.buttons.isSecondaryPressed && !event.buttons.isPrimaryPressed) {
                val down = event.changes.firstOrNull { it.type == PointerType.Mouse && it.changedToDown() }
                if (down != null) {
                    if (batch) native.open(key, anchor)
                    else if (!native.checked(key)) anchor.open { single = true }
                    down.consume()
                }
            }
        }
        content(input)
        return
    }
    if (checked && !batch) {
        // A checked but unmappable row must not quietly operate on a subset.
        content(Modifier)
        return
    }
    // Compatibility path when the host adapters are unavailable. Never remove immediately.
    var pending by remember(entry) { mutableStateOf<ContextMenuItem?>(null) }
    CompositionLocalProvider(LocalContextMenuRepresentation provides CueContextMenu) {
        ContextMenuArea(items = {
            val actions = items()
            val removal = actions.first()
            listOf(ContextMenuItem(removal.label) { pending = removal }) + actions.drop(1)
        }) { content(Modifier) }
    }
    pending?.let { action ->
        YesNoDialog(
            onDismissRequest = { pending = null },
            onConfirm = {
                if (pending === action) {
                    pending = null
                    action.onClick()
                }
            },
            title = "从音乐库中移除",
            content = "确定${action.label}？仅移除 CUE 分轨，保留整轨音频。"
        )
    }
}

private object CueContextMenu : ContextMenuRepresentation {
    @OptIn(UnstableSaltUiApi::class)
    @Composable
    override fun Representation(state: ContextMenuState, items: () -> List<ContextMenuItem>) {
        val open = state.status as? ContextMenuState.Status.Open ?: return
        val entries = remember(open) { items() }
        val position = remember(open) {
            object : PopupPositionProvider {
                override fun calculatePosition(
                    anchorBounds: IntRect,
                    windowSize: IntSize,
                    layoutDirection: LayoutDirection,
                    popupContentSize: IntSize
                ): IntOffset {
                    val pointer = anchorBounds.topLeft + open.rect.topLeft.round()
                    val maxX = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
                    val maxY = (windowSize.height - popupContentSize.height).coerceAtLeast(0)
                    val y = if (pointer.y <= maxY) pointer.y else pointer.y - popupContentSize.height
                    return IntOffset(pointer.x.coerceIn(0, maxX), y.coerceIn(0, maxY))
                }
            }
        }
        PopupActionMenu(
            expanded = entries.isNotEmpty(),
            onDismissRequest = { state.status = ContextMenuState.Status.Closed },
            popupPositionProvider = position
        ) {
            entries.forEach { entry ->
                item(text = { Text(entry.label) }, onClick = entry.onClick, enabled = entry.enabled)
            }
        }
    }
}
