package com.savescum.android

/** How the list of games is sorted and grouped. The groups and consoles come from the PC. */
object Shelf {
    val GROUPS = linkedMapOf("" to "Nothing", "mine" to "My groups", "console" to "Console")
    val SORTS = linkedMapOf("" to "Set up here first", "name" to "Name", "year" to "Release year", "played" to "Last played", "playtime" to "Most played", "backup" to "Last backup")

    /** One tile: a game, or a group of them when [name] isn't empty. */
    data class Entry(val name: String, val games: List<Game>) {
        val key get() = if (name.isEmpty()) games[0].id else "group/$name"
        val title get() = name.ifEmpty { games[0].name }
    }

    /** For sorting by name: without The, and with 2 before 10. */
    fun titleKey(name: String) = name.trim().lowercase().replace(Regex("^(the|a|an)\\s+"), "").replace(Regex("\\d+")) { it.value.padStart(8, '0') }

    fun groupOf(g: Game, by: String) = if (by == "console") g.console else g.group

    fun arrange(games: List<Game>, by: String, sort: String, open: String? = null): List<Entry> {
        val single = { list: List<Game> -> list.map { Entry("", listOf(it)) } }
        if (by.isEmpty()) return order(single(games), sort)
        if (open != null) return order(single(games.filter { groupOf(it, by) == open }), sort)
        val (loose, grouped) = games.partition { groupOf(it, by).isEmpty() }
        return order(single(loose) + grouped.groupBy { groupOf(it, by) }.map { (name, list) -> Entry(name, order(single(list), sort).map { it.games[0] }) }, sort)
    }

    private fun order(entries: List<Entry>, sort: String): List<Entry> {
        val name = compareBy<Entry> { titleKey(it.title) }
        return when (sort) {
            "name" -> entries.sortedWith(name)
            "year" -> entries.sortedWith(compareByDescending<Entry> { e -> e.games.maxOf { it.year } }.then(name))
            "played" -> entries.sortedWith(compareByDescending<Entry> { e -> e.games.maxOf { it.lastPlayed } }.then(name))
            "playtime" -> entries.sortedWith(compareByDescending<Entry> { e -> e.games.sumOf { it.hours } }.then(name))
            "backup" -> entries.sortedWith(compareByDescending<Entry> { e -> e.games.maxOf { it.saved } }.then(name))
            else -> entries.sortedWith(compareBy<Entry> { e -> e.games.all { it.link.places.isEmpty() } }.then(name))
        }
    }
}
