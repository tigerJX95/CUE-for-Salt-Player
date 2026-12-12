package spw.cue

import androidx.compose.foundation.ContextMenuArea
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.ContextMenuRepresentation
import androidx.compose.foundation.ContextMenuState
import androidx.compose.foundation.LocalContextMenuRepresentation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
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
import com.moriafly.salt.ui.popup.PopupActionMenu
import com.moriafly.salt.ui.popup.popupMenuAnchor
import com.moriafly.salt.ui.popup.rememberPopupMenuAnchor

@OptIn(UnstableSaltUiApi::class, ExperimentalComposeUiApi::class)
@Composable
internal fun SongContextMenu(
    items: () -> List<ContextMenuItem>, key: String, native: NativeCueMenuRequest?,
    content: @Composable (Modifier) -> Unit
) {
    val useNative = native?.canOpen(key) == true
    val input = if (useNative && native != null) {
        val anchor = rememberPopupMenuAnchor()
        Modifier.popupMenuAnchor(anchor).onPointerEvent(PointerEventType.Press) { event ->
            if (event.buttons.isSecondaryPressed && !event.buttons.isPrimaryPressed) {
                val down = event.changes.firstOrNull { it.type == PointerType.Mouse && it.changedToDown() }
                if (down != null) {
                    native.open(key, anchor)
                    down.consume()
                }
            }
        }
    } else Modifier
    CompositionLocalProvider(LocalContextMenuRepresentation provides CueContextMenu) {
        ContextMenuArea(items = items, enabled = !useNative) { content(input) }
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
