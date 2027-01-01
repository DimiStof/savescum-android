package com.savescum.android

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/**
 * The index of SaveScum's backup, in the PC program's format. The contents are in numbered pieces beside it,
 * so only what changed has to be sent. See Archive in the PC program's core.py.
 */
class Backup(private val file: File) {
    /** Part of a file: [length] bytes of a piece, starting at [from]. Pieces go by the SHA-1 of their contents. */
    data class Part(val piece: String, val from: Int, val length: Int)
    data class Item(val path: String, val size: Long, val time: Long, val sha: String, val parts: List<Part>)

    val json: JSONObject by lazy {
        if (!file.exists()) JSONObject().put("format", 2).put("games", JSONObject()).put("pieces", JSONObject())
        else {
            val data = file.readBytes()
            if (data.size > 2 && data[0] == 'P'.code.toByte() && data[1] == 'K'.code.toByte()) throw Trouble(
                "This backup is from an older SaveScum. Open the new version on your PC through Steam, close it again, then try here.")
            runCatching {
                check(data.decodeToString(0, START.length) == START)
                JSONObject(InflaterInputStream(data.inputStream(START.length, data.size - START.length)).readBytes().decodeToString())
                    .also { it.getJSONObject("games"); it.getJSONObject("pieces") }
            }.getOrElse { throw Trouble("The backup is damaged, so nothing was changed.") }
        }
    }

    private val games: JSONObject get() = json.getJSONObject("games")

    val gameIds: Set<String> get() = games.keys().asSequence().toSet()
    fun name(game: String): String = games.optJSONObject(game)?.optString("name").orEmpty()
    fun saved(game: String): String = games.optJSONObject(game)?.optString("saved").orEmpty()

    /** A game's files. Paths start with the save location's name. */
    fun items(game: String): List<Item> {
        val files = games.optJSONObject(game)?.optJSONObject("files") ?: return emptyList()
        return files.keys().asSequence().map { path ->
            val e = files.getJSONArray(path)
            Item(path, e.getLong(0), (e.getDouble(1) * 1000).toLong(), e.getString(2), parts(e))
        }.toList()
    }

    /** The save locations of a game, in the order the PC lists them. */
    fun roots(game: String): List<String> =
        games.optJSONObject(game)?.optJSONArray("roots")?.let { r -> (0 until r.length()).map { r.getString(it) } } ?: emptyList()

    /** True if this save location is one file, not a folder. */
    fun isSingleFile(game: String, root: String) = games.optJSONObject(game)?.optJSONObject("files")?.has(root) == true

    /** Path to SHA-1, for the given save locations. */
    fun hashes(game: String, roots: Collection<String>): Map<String, String> =
        items(game).filter { it.path.substringBefore('/') in roots }.associate { it.path to it.sha }

    /** The number of the cloud file holding a piece. */
    fun number(piece: String): Int = json.getJSONObject("pieces").optJSONArray(piece)?.getInt(0) ?: throw Trouble(MISSING)
    fun numbers(): Set<Int> = json.getJSONObject("pieces").let { p -> p.keys().asSequence().map { p.getJSONArray(it).getInt(0) }.toSet() }

    /** A new backup built from this one. New pieces go in [folder], named by number. */
    inner class Change(private val folder: File) {
        private val index = JSONObject(json.toString())
        private val pieces = index.getJSONObject("pieces")
        private val limit = json.optInt("piece", PIECE).coerceIn(1, 200_000_000)
        private val taken = numbers().toMutableSet()
        private val made = linkedMapOf<Int, File>()
        private var next = 1

        private fun put(raw: ByteArray): String {
            val key = sha1(raw.inputStream())
            if (!pieces.has(key)) {
                while (!taken.add(next)) next++
                val out = File(folder, "$next")
                DeflaterOutputStream(out.outputStream().buffered(), Deflater(3)).use { it.write(raw) }
                made[next] = out
                pieces.put(key, JSONArray().put(next).put(raw.size).put(out.length()))
            }
            return key
        }

        /**
         * Makes [game]'s [roots] hold [files]. Its other save locations stay as they are.
         * Nothing is kept if the files turn out not to match [expected].
         */
        fun put(game: String, name: String, roots: List<String>, files: Map<String, File>, expected: Map<String, String>, saved: String) {
            val before = items(game).associateBy { it.path }
            val entries = linkedMapOf<String, JSONArray>()
            val pack = ByteArrayOutputStream()
            val waiting = mutableListOf<Pair<JSONArray, Int>>()
            fun flush() {
                if (pack.size() > 0) {
                    val key = put(pack.toByteArray())
                    waiting.forEach { (parts, from) -> parts.getJSONArray(0).put(0, key).put(1, from) }
                }
                pack.reset()
                waiting.clear()
            }
            for ((path, f) in files) {
                val parts = JSONArray()
                val sha: String
                var size = f.length()
                if (size > limit) {
                    val md = MessageDigest.getInstance("SHA-1")
                    size = 0
                    f.inputStream().use { input ->
                        while (true) {
                            val raw = input.upTo(limit)
                            if (raw.isEmpty()) break
                            md.update(raw)
                            size += raw.size
                            parts.put(JSONArray().put(put(raw)).put(0).put(raw.size))
                        }
                    }
                    sha = md.digest().hex()
                } else {
                    val raw = f.readBytes()
                    size = raw.size.toLong()
                    sha = sha1(raw.inputStream())
                    val old = before[path]?.takeIf { it.sha == sha }
                    if (old != null) old.parts.forEach { parts.put(JSONArray().put(it.piece).put(it.from).put(it.length)) }
                    else if (raw.isNotEmpty()) {
                        if (pack.size() + raw.size > limit) flush()
                        parts.put(JSONArray().put("").put(0).put(raw.size))
                        waiting += parts to pack.size()
                        pack.write(raw)
                    }
                }
                if (sha != expected[path]) throw Trouble("$name's saves changed while being read. Close the game and try again.")
                entries[path] = JSONArray().put(size).put(f.lastModified() / 1000.0).put(sha).put(parts)
            }
            flush()
            val games = index.getJSONObject("games")
            val all = games.optJSONObject(game)?.optJSONObject("files") ?: JSONObject()
            all.keys().asSequence().toList().filter { it.substringBefore('/') in roots }.forEach { all.remove(it) }
            entries.forEach { (path, e) -> all.put(path, e) }
            games.put(game, JSONObject().put("name", name).put("roots", JSONArray((roots(game) + roots).distinct())).put("saved", saved).put("files", all))
        }

        /** Writes the index to [out]. Returns the new pieces to send with it: number to file. */
        fun save(out: File): Map<Int, File> {
            val used = mutableSetOf<String>()
            val games = index.getJSONObject("games")
            for (g in games.keys()) {
                val files = games.getJSONObject(g).getJSONObject("files")
                for (p in files.keys()) parts(files.getJSONArray(p)).forEach { used += it.piece }
            }
            pieces.keys().asSequence().toList().filter { it !in used }.forEach { pieces.remove(it) }
            out.outputStream().use { o ->
                o.write(START.toByteArray())
                DeflaterOutputStream(o, Deflater(6)).use { it.write(index.toString().toByteArray()) }
            }
            val numbers = pieces.keys().asSequence().map { pieces.getJSONArray(it).getInt(0) }.toSet()
            return made.filterKeys { it in numbers }
        }
    }

    companion object {
        const val START = "SaveScum2\n"
        const val PIECE = 16_000_000
        const val MISSING = "Part of the backup is missing from Steam's cloud, so nothing was changed. " +
            "Open SaveScum through Steam on the device that made it, and close it again."

        private fun parts(entry: JSONArray): List<Part> = entry.getJSONArray(3).let { a ->
            (0 until a.length()).map { a.getJSONArray(it) }.map { Part(it.getString(0), it.getInt(1), it.getInt(2)) }
        }

        /** Unpacks a piece and checks it's the right one. */
        fun unpack(packed: File, piece: String): ByteArray {
            val raw = runCatching { InflaterInputStream(packed.inputStream().buffered()).use { it.readBytes() } }.getOrNull()
            if (raw == null || sha1(raw.inputStream()) != piece) throw Trouble(MISSING)
            return raw
        }

        fun InputStream.upTo(n: Int): ByteArray {
            val out = ByteArray(n)
            var at = 0
            while (at < n) {
                val r = read(out, at, n - at)
                if (r < 0) break
                at += r
            }
            return if (at == n) out else out.copyOf(at)
        }

        fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

        /** [check] runs now and then, and can throw to stop it. */
        fun sha1(input: InputStream, check: () -> Unit = {}): String {
            val md = MessageDigest.getInstance("SHA-1")
            val buf = ByteArray(1 shl 18)
            while (true) {
                check()
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
            return md.digest().hex()
        }

        fun sha1(file: File, check: () -> Unit = {}) = file.inputStream().use { sha1(it, check) }
    }
}
