package com.orion.emu.steam

import java.io.File

/**
 * Tells from the names of a game's files which anti-cheat it ships. Online play of such a game needs a driver or a
 * service that Wine on a phone does not give it; the game's offline modes usually do not.
 */
object AntiCheat {

    enum class Kind(val label: String) {
        EASY("Easy Anti-Cheat"),
        BATTLEYE("BattlEye"),
        GUARD("nProtect GameGuard"),
        XIGNCODE("XIGNCODE3"),
        PUNKBUSTER("PunkBuster"),
    }

    /** The anti-cheat the paths show, in a fixed order; empty when none is seen. */
    fun find(paths: Sequence<String>): List<Kind> {
        val seen = HashSet<Kind>()
        for (path in paths) {
            for (part in path.split('/', '\\')) {
                kindOf(part.lowercase())?.let(seen::add)
            }
            if (seen.size == Kind.values().size) break
        }
        return Kind.values().filter { it in seen }
    }

    /** The anti-cheat a folder on disk shows, looking three levels down. */
    fun inFolder(root: File): List<Kind> =
        find(root.walkTopDown().maxDepth(3).filter { it != root }.map { it.relativeTo(root).path })

    fun warning(found: List<Kind>): String? = found.takeIf { it.isNotEmpty() }?.let {
        it.joinToString(" and ") { kind -> kind.label } +
            ": online play is unlikely to work here. The game's offline modes usually do."
    }

    private fun kindOf(name: String): Kind? = when {
        name == "easyanticheat" || name == "easyanticheat_eos" || name.startsWith("easyanticheat_") ||
            name.startsWith("start_protected_game") -> Kind.EASY
        name == "battleye" || name.startsWith("beservice") || name.startsWith("beclient") -> Kind.BATTLEYE
        name == "gameguard" || name.startsWith("npgg") -> Kind.GUARD
        name == "xigncode" || name == "xigncode3" || name.startsWith("xcoronahost") -> Kind.XIGNCODE
        name == "punkbuster" || name == "pbsvc.exe" || name.startsWith("pbsetup") -> Kind.PUNKBUSTER
        else -> null
    }
}
