package com.orion.emu.library

/** Which games the library lists. */
enum class LibraryShow(val title: String, val about: String?) {
    ALL("All games", null),
    INSTALLED("Installed", "Games that are on the phone"),
    NOT_INSTALLED("Not installed", "Games your accounts own that are not on the phone yet"),
    STEAM("Steam", null),
    EPIC("Epic Games", null),
    GOG("GOG", null),
    LOCAL("Added by me", "Games you added from the phone's own files"),
}

/** How the library orders them. */
enum class LibrarySort(val title: String) {
    NAME("Name"),
    PLAYED("Recently played"),
    ADDED("Recently added"),
    PLAYTIME("Most played"),
    STORE("Store"),
}

/** What the library shows and in which order; pure, so that it can be tested. */
object LibraryView {
    /** The store a game belongs to: 0 Steam, 1 Epic, 2 GOG, 3 none (added from the phone). */
    fun storeRank(game: Game): Int = when {
        game.steamApp != null || game.store == Store.STEAM -> 0
        game.store == Store.EPIC -> 1
        game.store == Store.GOG -> 2
        else -> 3
    }

    fun matches(game: Game, show: LibraryShow): Boolean = when (show) {
        LibraryShow.ALL -> true
        LibraryShow.INSTALLED -> game.pending == null
        LibraryShow.NOT_INSTALLED -> game.pending != null
        LibraryShow.STEAM -> storeRank(game) == 0
        LibraryShow.EPIC -> storeRank(game) == 1
        LibraryShow.GOG -> storeRank(game) == 2
        LibraryShow.LOCAL -> storeRank(game) == 3
    }

    fun arrange(games: List<Game>, show: LibraryShow, sort: LibrarySort, installedFirst: Boolean): List<Game> {
        val name = compareBy<Game, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
        val order: Comparator<Game> = when (sort) {
            LibrarySort.NAME -> name
            LibrarySort.PLAYED -> compareByDescending<Game> { it.info.lastPlayed }.then(name)
            LibrarySort.ADDED -> compareByDescending<Game> { it.info.added }.then(name)
            LibrarySort.PLAYTIME -> compareByDescending<Game> { it.playtimeMs }.then(name)
            LibrarySort.STORE -> compareBy<Game> { storeRank(it) }.then(name)
        }
        val first = if (installedFirst) compareBy<Game> { it.pending != null }.then(order) else order
        return games.filter { matches(it, show) }.sortedWith(first)
    }
}
