package com.orion.emu.library

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GameCollectionsTest {
    @get:Rule val temp = TemporaryFolder()

    private fun store() = GameCollections(File(temp.root, "collections.json"))

    private fun game(name: String, vararg tags: String) =
        Game("id-$name", name, File(""), 1, "c", null, LibraryStore.Info(tags = tags.toList()), null, null, null, null, 0, null, null, null)

    @Test fun startsEmptyAndKeepsWhatIsMade() {
        val c = store()
        assertTrue(c.all().isEmpty())
        val made = c.create("  Shooters  ", setOf("a", "b"))!!
        // a new object reads the same file
        assertEquals(listOf("Shooters"), store().all().map { it.name })
        assertEquals(setOf("a", "b"), store().all().single { it.id == made.id }.games)
    }

    @Test fun refusesEmptyAndRepeatedNamesIgnoringCase() {
        val c = store()
        assertNull(c.create("   "))
        assertNotNull(c.create("Co-op"))
        assertNull(c.create("co-OP"))
        val other = c.create("Finished")!!
        assertFalse(c.rename(other.id, "CO-OP"))
        assertTrue(c.rename(other.id, "Done"))
        // renaming to its own name in other letters is allowed
        assertTrue(c.rename(other.id, "DONE"))
        assertEquals(listOf("Co-op", "DONE"), c.all().map { it.name })
    }

    @Test fun cleansNamesToOneShortLine() {
        assertEquals("a b", GameCollections.clean("  a \n  b "))
        assertEquals(GameCollections.MAX_NAME, GameCollections.clean("x".repeat(100)).length)
    }

    @Test fun puttingAndTakingGamesOutAndForgettingThem() {
        val c = store()
        val a = c.create("A")!!
        val b = c.create("B")!!
        c.put(a.id, "g1", true); c.put(b.id, "g1", true); c.put(a.id, "g2", true)
        c.put(a.id, "g2", false)
        assertEquals(setOf("g1"), c.all().single { it.id == a.id }.games)
        c.forget("g1")
        assertTrue(c.all().all { it.games.isEmpty() })
        c.setGames(b.id, setOf("x", "y"))
        assertEquals(setOf("x", "y"), c.all().single { it.id == b.id }.games)
    }

    @Test fun deletingLeavesTheOthersAndAnEmptyOneStays() {
        val c = store()
        val a = c.create("A")!!
        c.create("B")
        c.delete(a.id)
        assertEquals(listOf("B"), c.all().map { it.name })
    }

    @Test fun aCollectionAndATagNarrowTogether() {
        val games = listOf(game("A", "Co-op"), game("B", "Co-op", "Finished"), game("C", "Finished"), game("D"))
        val members = setOf("id-B", "id-C", "id-D")
        fun names(tag: String?, m: Set<String>?) = LibraryView.arrange(games, LibraryShow.ALL, LibrarySort.NAME, false, tag, m).map { it.name }
        assertEquals(listOf("A", "B", "C", "D"), names(null, null))
        assertEquals(listOf("B", "C", "D"), names(null, members))
        assertEquals(listOf("A", "B"), names("co-op", null))
        assertEquals(listOf("B"), names("Co-op", members))
        assertEquals(listOf("B", "C"), names("Finished", members))
        assertTrue(names("Co-op", emptySet()).isEmpty())
        // the tags a collection offers are those of its own games
        assertEquals(listOf("Co-op", "Finished"), LibraryView.allTags(LibraryView.within(games, null, members)))
        assertEquals(listOf("Finished"), LibraryView.allTags(LibraryView.within(games, null, setOf("id-C", "id-D"))))
        assertEquals(1, LibraryView.within(games, "Co-op", members).size)
    }
}
