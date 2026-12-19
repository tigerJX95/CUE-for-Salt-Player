package spw.cue

import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.v2.ScrollbarAdapter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.lazy.LazyListState

// Compose Desktop's built-in adapters only accept Compose list/scroll states.
// SaltUI exposes the same pixel metrics via the public ScrollableState contract.
internal class CueScrollbarAdapter(private val state: ScrollableState) : ScrollbarAdapter {
    private val metrics get() = state.scrollIndicatorState
    override val viewportSize get() = metrics?.viewportSize?.toDouble() ?: 0.0
    override val contentSize get() = metrics?.contentSize?.toDouble() ?: 0.0
    private val limit get() = (contentSize - viewportSize).coerceAtLeast(0.0)
    override val scrollOffset: Double
        get() = when {
            !state.canScrollBackward -> 0.0
            !state.canScrollForward -> limit
            else -> (metrics?.scrollOffset?.toDouble() ?: 0.0).coerceIn(0.0, limit)
        }

    override suspend fun scrollTo(scrollOffset: Double) {
        if (!scrollOffset.isFinite() || viewportSize <= 0 || limit <= 0) return
        val target = scrollOffset.coerceIn(0.0, limit)
        // Disc headings and tracks have different heights. Snap to real endpoints
        // instead of accumulating the lazy layout's estimated average row height.
        if (state is LazyListState) {
            val count = state.layoutInfo.totalItemsCount
            if (count == 0) return
            if (target == 0.0) return state.scrollToItem(0)
            if (target == limit) return state.scrollToItem(count - 1)
        }
        state.scrollBy((target - this.scrollOffset).toFloat())
    }
}

@Composable
internal fun CueScrollbar(state: ScrollableState, modifier: Modifier) {
    val colors = SaltTheme.colors
    VerticalScrollbar(
        adapter = remember(state) { CueScrollbarAdapter(state) },
        modifier = modifier,
        style = LocalScrollbarStyle.current.copy(
            thickness = 8.dp,
            unhoverColor = colors.text.copy(alpha = .26f),
            hoverColor = colors.text.copy(alpha = .50f)
        )
    )
}
