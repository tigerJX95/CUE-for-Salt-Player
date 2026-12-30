package spw.cue

import androidx.compose.runtime.MutableState
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import com.moriafly.salt.ui.popup.PopupState
import org.junit.Assert.*
import org.junit.Test

class TrackListLayoutTest {
    private class Selector
    private class Decorator
    private interface Scope
    private val column = Array<Class<*>>(15) { Any::class.java }.apply {
        this[2] = Selector::class.java
        this[6] = Decorator::class.java
    }
    private val common = arrayOf(Selector::class.java, java.lang.Long.TYPE, TextMeasurer::class.java,
        TextStyle::class.java, java.lang.Long.TYPE, PopupState::class.java, MutableState::class.java)
    private val tail = arrayOf(java.lang.Boolean.TYPE, Any::class.java, FocusRequester::class.java, Scope::class.java)
    private val original = arrayOf<Class<*>>(List::class.java, java.lang.Boolean.TYPE, Decorator::class.java,
        Function2::class.java, Any::class.java, *common, Any::class.java, *tail)
    private val recent = arrayOf<Class<*>>(List::class.java, Decorator::class.java, Function1::class.java,
        Function2::class.java, Function2::class.java, Any::class.java, *common, Function3::class.java, Function3::class.java, *tail)

    @Test fun twoLayoutsUseTheirOwnSelectorPopupAndPointer() {
        for ((layout, types) in listOf(TrackListLayout.ORIGINAL to original, TrackListLayout.WITH_ROW_ACTIONS to recent)) {
            assertEquals(layout, TrackListLayout.entries.single { it.matches(types, column) })
            assertEquals(Selector::class.java, types[layout.selector])
            assertEquals(PopupState::class.java, types[layout.popup])
            assertEquals(FocusRequester::class.java, types[layout.pointer + 1])
            for (slot in listOf(layout.selector, layout.popup, layout.popup + 1, layout.decorator, layout.pointer + 1)) {
                val broken = types.clone().apply { this[slot] = String::class.java }
                assertFalse(TrackListLayout.entries.any { it.matches(broken, column) })
            }
        }
    }

    @Test fun rejectUnverifiedActionsAndChangedCounts() {
        for (slot in listOf(2,4,13,14)) {
            assertFalse(TrackListLayout.WITH_ROW_ACTIONS.matches(recent.clone().apply { this[slot] = Any::class.java }, column))
        }
        assertFalse(TrackListLayout.entries.any { it.matches(recent + Any::class.java, column) })
    }

    @Test fun sharedSongListCannotBecomeAlbumAndOldFlagStillApplies() {
        val old = arrayOfNulls<Any>(17).apply { this[1] = false; this[2] = Decorator() }
        val new = arrayOfNulls<Any>(19).apply { this[1] = Decorator() }
        assertTrue(TrackListLayout.ORIGINAL.acceptsAlbum(old, Decorator::class.java))
        old[1] = true
        assertFalse(TrackListLayout.ORIGINAL.acceptsAlbum(old, Decorator::class.java))
        assertTrue(TrackListLayout.WITH_ROW_ACTIONS.acceptsAlbum(new, Decorator::class.java))
        new[1] = Selector()
        assertFalse(TrackListLayout.WITH_ROW_ACTIONS.acceptsAlbum(new, Decorator::class.java))
        assertFalse(TrackListLayout.WITH_ROW_ACTIONS.acceptsAlbum(old, Decorator::class.java))
    }
}
