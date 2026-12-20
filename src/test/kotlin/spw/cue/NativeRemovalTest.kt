package spw.cue

import org.junit.Assert.*
import org.junit.Test

class NativeRemovalTest {
    private fun selection(vararg ids: String) = CueSongMenuSelection.from(
        ids.toSet(), { it.toString().startsWith("disc:") }, { id -> id.toString().takeIf { it != "disc:stale" } }
    )

    @Test fun pureSelectionNeverCallsHostEvenWhenRowsShareOneSource() {
        for (ids in listOf(listOf("disc:1"), listOf("disc:1", "disc:3"))) {
            val target = checkNotNull(selection(*ids.toTypedArray()))
            val calls = mutableListOf<Set<String>>()
            target.applyRemoval({ fail("Whole file reached the host") }, { calls.add(it) })
            assertEquals(listOf(ids.toSet()), calls)
            assertTrue(target.prompt().contains("${ids.size} 首 CUE 分轨"))
        }
    }

    @Test fun mixedSelectionReportsBothCountsAndDoesNotInferTheWholeFile() {
        val target = checkNotNull(selection("independent", "disc:1", "disc:2"))
        val calls = mutableListOf<Set<*>>()
        target.applyRemoval({ calls.add(it) }, { calls.add(it) })
        assertEquals(listOf(setOf("independent"), setOf("disc:1", "disc:2")), calls)
        assertTrue(target.prompt().contains("1 首普通歌曲"))
        assertTrue(target.prompt().contains("2 首 CUE 分轨"))
    }

    @Test fun explicitlyCheckedWholeFileIsIncludedAndUnresolvedRowsBlockTheBatch() {
        assertEquals(setOf("disc"), selection("disc", "disc:1")!!.nativeTracks)
        assertNull(selection("disc", "disc:1", "disc:stale"))
        assertNull(selection("ordinary"))
    }

    @Test fun hostFailureDoesNotPartiallyRemoveVirtualRows() {
        val target = checkNotNull(selection("regular", "disc:1"))
        assertThrows(IllegalStateException::class.java) {
            target.applyRemoval({ error("refused") }, { fail("Unexpected CUE write") })
        }
    }
}
