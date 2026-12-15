package com.orion.emu.library

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryTagsTest {
    private fun game(name: String, vararg tags: String) =
        Game("id-$name", name, File(""), 1, "c", null, LibraryStore.Info(tags = tags.toList()), null, null, null, null, 0, null, null, null)

    private val all = listOf(game("A", "Co-op", "Finished"), game("B", "co-op"), game("C"), game("D", "Backlog"))

    @Test fun parsesTrimsAndDropsRepeats() {
        assertEquals(listOf("Co-op", "finished", "x"), LibraryView.parseTags(" Co-op , finished;; Co-OP\n x "))
        assertTrue(LibraryView.parseTags("  ,, ").isEmpty())
        assertEquals(LibraryView.MAX_TAGS, LibraryView.parseTags((1..40).joinToString(",")).size)
        assertEquals(LibraryView.MAX_TAG_LENGTH, LibraryView.parseTags("x".repeat(100)).single().length)
    }

    @Test fun listsEveryTagOnceIgnoringCase() = assertEquals(listOf("Backlog", "Co-op", "Finished"), LibraryView.allTags(all))

    @Test fun filtersByTagIgnoringCase() {
        fun names(tag: String?) = LibraryView.arrange(all, LibraryShow.ALL, LibrarySort.NAME, false, tag).map { it.name }
        assertEquals(listOf("A", "B"), names("CO-OP"))
        assertEquals(listOf("D"), names("Backlog"))
        assertEquals(listOf("A", "B", "C", "D"), names(null))
        assertTrue(names("nothing").isEmpty())
    }
}
