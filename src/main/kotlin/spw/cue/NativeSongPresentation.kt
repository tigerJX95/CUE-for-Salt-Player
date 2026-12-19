package spw.cue

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.text.TextStyle
import com.moriafly.salt.ui.SaltColors
import com.moriafly.salt.ui.SaltDynamicColors
import com.moriafly.salt.ui.SaltTheme

internal data class SongRowTheme(
    val gap: Float,
    val isDark: Boolean,
    val accentColor: Long,
    val titleColor: Long,
    val detailColor: Long,
    val background: Long,
    val panel: Long,
    val detailStyle: TextStyle
)

private val lastHostSongRowTheme = mutableStateOf<SongRowTheme?>(null)

@Composable
internal fun probeHostTheme(): SongRowTheme? = lastHostSongRowTheme.value

@Composable
internal fun nativeSongRowTheme(): SongRowTheme {
    val colors = SaltTheme.colors
    val theme = SongRowTheme(
        gap = SaltTheme.dimens.padding.value,
        isDark = SaltTheme.configs.isDarkTheme,
        accentColor = colors.highlight.value.toLong(),
        titleColor = colors.text.value.toLong(),
        detailColor = colors.subText.value.toLong(),
        background = colors.background.value.toLong(),
        panel = colors.subBackground.value.toLong(),
        detailStyle = SaltTheme.textStyles.sub
    )
    SideEffect { lastHostSongRowTheme.value = theme }
    return theme
}

internal fun neutralRowColors(colors: SaltColors): SaltColors = colors.copy(highlight = colors.text)

@Composable
internal fun NeutralNativeRowAccent(suppress: Boolean, render: @Composable () -> Unit) {
    if (!suppress) {
        render()
        return
    }

    val colors = SaltTheme.colors
    val neutral = remember(colors, colors.text, colors.highlight) { neutralRowColors(colors) }
    SaltTheme(
        configs = SaltTheme.configs,
        dynamicColors = SaltDynamicColors(light = neutral, dark = neutral),
        content = render
    )
}
