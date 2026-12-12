package spw.cue

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import com.moriafly.salt.ui.Text

@Composable
internal fun NativeAlbumText(
    label: String, modifier: Modifier = Modifier, singleLine: Boolean = false,
    style: TextStyle? = null, color: Long? = null
) {
    val tint = color?.let { Color(it.toULong()) } ?: Color.Unspecified
    val overflow = if (singleLine) TextOverflow.Ellipsis else TextOverflow.Clip
    val maxLines = if (singleLine) 1 else Int.MAX_VALUE
    if (style == null) {
        Text(label, modifier, color = tint, overflow = overflow, maxLines = maxLines)
    } else {
        Text(label, modifier, color = tint, overflow = overflow, maxLines = maxLines, style = style)
    }
}
