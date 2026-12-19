package spw.cue

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text

// A transient popup scene can be disposed while the desktop pointer is still over it.
// Keep both hover labels in the owning composition.
@Composable
internal fun CueHint(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier.background(SaltTheme.colors.popup, SaltTheme.shapes.small)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        color = SaltTheme.colors.text,
        style = SaltTheme.textStyles.sub,
        fontSize = 12.sp,
        maxLines = 1
    )
}
