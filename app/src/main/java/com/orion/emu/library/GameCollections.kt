package com.orion.emu.library

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * The player's own collections of games, like folders: each has a name and any games, and a game can be in several.
 * They live in one small file, apart from the games, so that a rename or a delete touches nothing else and an empty
 * collection stays until it is deleted.
 */
class GameCollections(private val file: File) {

    data class Collection(val id: String, val name: String, val games: Set<String>)

    @Synchronized
    fun all(): List<Collection> {
        val list = runCatching { JSONObject(file.readText()).optJSONArray("collections") }.getOrNull() ?: return emptyList()
        return (0 until list.length()).mapNotNull { list.optJSONObject(it) }.mapNotNull { j ->
            val id = j.optString("id").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val name = j.optString("name").trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val games = j.optJSONArray("games")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotEmpty() } }.orEmpty()
            Collection(id, name, games.toCollection(LinkedHashSet()))
        }
    }

    /** The collection made, or null when the name is empty or another collection has it (case aside). */
    @Synchronized
    fun create(name: String, games: Set<String> = emptySet()): Collection? {
        val clean = clean(name)
        val now = all()
        if (clean.isEmpty() || now.any { it.name.equals(clean, ignoreCase = true) }) return null
        val made = Collection(UUID.randomUUID().toString(), clean, games)
        save(now + made)
        return made
    }

    /** False when the name is empty or another collection has it. */
    @Synchronized
    fun rename(id: String, name: String): Boolean {
        val clean = clean(name)
        val now = all()
        if (clean.isEmpty() || now.any { it.id != id && it.name.equals(clean, ignoreCase = true) } || now.none { it.id == id }) return false
        save(now.map { if (it.id == id) it.copy(name = clean) else it })
        return true
    }

    @Synchronized
    fun delete(id: String) = save(all().filter { it.id != id })

    @Synchronized
    fun setGames(id: String, games: Set<String>) = save(all().map { if (it.id == id) it.copy(games = games) else it })

    /** Puts a game into a collection, or takes it out. */
    @Synchronized
    fun put(id: String, game: String, inside: Boolean) =
        save(all().map { if (it.id == id) it.copy(games = if (inside) it.games + game else it.games - game) else it })

    /** A game that left the library is in no collection. */
    @Synchronized
    fun forget(game: String) {
        val now = all()
        if (now.any { game in it.games }) save(now.map { it.copy(games = it.games - game) })
    }

    private fun save(list: List<Collection>) {
        val j = JSONObject().put("collections", JSONArray(list.map {
            JSONObject().put("id", it.id).put("name", it.name).put("games", JSONArray(it.games.toList()))
        }))
        file.parentFile?.mkdirs()
        val part = File(file.path + ".part")
        part.writeText(j.toString())
        if (!part.renameTo(file)) {
            file.delete()
            part.renameTo(file)
        }
    }

    companion object {
        const val MAX_NAME = 30

        fun clean(name: String): String = name.trim().replace(Regex("\\s+"), " ").take(MAX_NAME).trim()
    }
}
