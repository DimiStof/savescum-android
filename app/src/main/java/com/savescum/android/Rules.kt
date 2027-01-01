package com.savescum.android

import java.io.File

/** One save location of a game: its name in the backup, and where it is on this phone. */
data class Place(val root: String, val path: String)

enum class Move { NOTHING, SAME, DOWNLOAD, UPLOAD, ASK }

object Rules {
    /** A single value for a set of files. Empty text means there are none. */
    fun state(hashes: Map<String, String>): String =
        if (hashes.isEmpty()) "" else
            Backup.sha1(hashes.toSortedMap().entries.joinToString("\n") { "${it.key}=${it.value}" }.byteInputStream())

    /**
     * What to do about a game, from both sides now and how each looked after the last sync.
     * Only a side that hasn't changed since then is ever replaced without asking.
     */
    fun decide(phone: String, cloud: String, lastPhone: String?, lastCloud: String?): Move = when {
        phone == cloud -> if (phone.isEmpty()) Move.NOTHING else Move.SAME
        // Backed up before but gone from the cloud now: it was wiped or deleted on another device
        cloud.isEmpty() -> if (lastCloud.isNullOrEmpty()) Move.UPLOAD else Move.ASK
        phone.isEmpty() -> Move.DOWNLOAD
        lastPhone == null || lastCloud == null -> Move.ASK
        phone == lastPhone && cloud == lastCloud -> Move.SAME
        phone == lastPhone -> Move.DOWNLOAD
        cloud == lastCloud -> Move.UPLOAD
        else -> Move.ASK
    }

    /**
     * Whether a file is ticked for backup on the PC. Ticks are {save location: {path inside it: on or off}},
     * and anything not listed follows the closest folder above it that is.
     */
    fun ticked(ticks: Map<String, Map<String, Boolean>>, path: String): Boolean {
        val inside = ticks[path.substringBefore('/')] ?: return true
        var rel = path.substringAfter('/', "")
        while (rel.isNotEmpty()) {
            inside[rel]?.let { return it }
            rel = rel.substringBeforeLast('/', "")
        }
        return inside[""] ?: true
    }

    /** Files on the phone for these places: path in the backup (after the game id) to file. */
    fun localFiles(places: List<Place>, ticks: Map<String, Map<String, Boolean>> = emptyMap()): Map<String, File> {
        val out = linkedMapOf<String, File>()
        for (p in places) {
            val f = File(p.path)
            if (f.isFile) out[p.root] = f
            else f.walkTopDown().filter { it.isFile && !it.name.endsWith(".savescum") }.sortedBy { it.path }
                .forEach { out["${p.root}/${it.relativeTo(f).invariantSeparatorsPath}"] = it }
        }
        return out.filterKeys { ticked(ticks, it) }
    }

    /** Where a file from the backup belongs on the phone, or null if it isn't one of ours or is unsafe. */
    fun target(places: List<Place>, path: String): File? {
        val root = path.substringBefore('/')
        val place = places.firstOrNull { it.root == root } ?: return null
        val rest = path.substringAfter('/', "")
        if (rest.isEmpty()) return File(place.path)
        if (rest.split('/').any { it == ".." }) return null
        return File(place.path, rest)
    }

    /** Names for new save locations, unique within a game. Matches the PC program. */
    fun rootNames(paths: List<String>, taken: Collection<String> = emptyList()): List<Place> {
        val used = taken.toMutableSet()
        return paths.map { path ->
            val base = File(path).name.ifEmpty { "root" }
            var name = base
            var n = 2
            while (!used.add(name)) name = "$base~${n++}"
            Place(name, path)
        }
    }

    private val OURS = Regex("""(?:^|[/\\%])((?:cloudsave|savescum)(\.[^/\\%]+))$""")

    /** Splits a cloud file name into (folder part, extension) if it's SaveScum's save file. */
    fun saveFile(name: String): Pair<String, String>? = OURS.find(name)?.let { m ->
        name.removeSuffix(m.groupValues[1]) to m.groupValues[2]
    }

    /** The names of the companion files, following the PC program's scheme. */
    fun companion(saveName: String, kind: String): String {
        val (folder, ext) = saveFile(saveName) ?: error("not a SaveScum file")
        val stem = saveName.removePrefix(folder).removeSuffix(ext)
        return folder + (if (stem == "cloudsave") "cloud$kind" else "${stem}_$kind") + ext
    }

    /** The cloud file holding piece [number]. */
    fun piece(saveName: String, number: Int): String {
        val (folder, ext) = saveFile(saveName) ?: error("not a SaveScum file")
        return folder + saveName.removePrefix(folder).removeSuffix(ext) + "_p%04d".format(java.util.Locale.ROOT, number) + ext
    }

    /** The piece number of a cloud file, or null if it isn't a piece of this backup. */
    fun pieceNumber(saveName: String, name: String): Int? {
        val (folder, ext) = saveFile(saveName) ?: return null
        val start = folder + saveName.removePrefix(folder).removeSuffix(ext) + "_p"
        if (!name.startsWith(start) || !name.endsWith(ext) || name.length < start.length + ext.length) return null
        return name.substring(start.length, name.length - ext.length).takeIf { it.length >= 4 }?.toIntOrNull()
    }

    fun norm(name: String) = name.lowercase().replace("&", "and").filter { it in 'a'..'z' || it in '0'..'9' }
}
