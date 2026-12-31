package com.savescum.android

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * SaveScum's cloud file, in the format the PC program uses: a zip holding
 * "<game id>/<root>/<path>" for each save file, or "<game id>/<root>" when a save
 * location is a single file, plus savescum.json listing names and roots.
 */
class SaveZip(private val file: File) {

    data class Item(val name: String, val size: Long, val time: Long)

    val manifest: JSONObject by lazy {
        if (!file.exists()) JSONObject() else ZipFile(file).use { z ->
            z.getEntry(MANIFEST)?.let { JSONObject(z.getInputStream(it).readBytes().decodeToString()) } ?: JSONObject()
        }
    }

    private val items: List<Item> by lazy {
        if (!file.exists()) emptyList() else ZipFile(file).use { z ->
            z.entries().asSequence().filter { !it.isDirectory && it.name != MANIFEST && '/' in it.name }
                .map { Item(it.name, it.size, it.time) }.toList()
        }
    }

    val gameIds: Set<String> get() = manifest.keys().asSequence().toSet() + items.map { it.name.substringBefore('/') }

    fun items(game: String) = items.filter { it.name.startsWith("$game/") }

    /** The save locations of a game, in the order the PC lists them. */
    fun roots(game: String): List<String> {
        val listed = manifest.optJSONObject(game)?.optJSONArray("roots")
        val found = items(game).map { it.name.split('/')[1] }.distinct()
        return if (listed == null) found else (0 until listed.length()).map { listed.getString(it) }
    }

    /** True if this save location is one file, not a folder. */
    fun isSingleFile(game: String, root: String) = items.any { it.name == "$game/$root" }

    /** Contents of the given roots: path after the game id, to SHA-1. */
    fun hashes(game: String, roots: Collection<String>): Map<String, String> {
        if (!file.exists()) return emptyMap()
        return ZipFile(file).use { z ->
            items(game).filter { it.name.split('/')[1] in roots }
                .associate { it.name.substringAfter('/') to z.getInputStream(z.getEntry(it.name)).use(::sha1) }
        }
    }

    fun extract(item: Item, to: File) {
        to.parentFile?.mkdirs()
        val part = File(to.parentFile, to.name + ".savescum")
        ZipFile(file).use { z ->
            z.getInputStream(z.getEntry(item.name)).use { input -> part.outputStream().use { input.copyTo(it) } }
        }
        if (!part.renameTo(to)) {
            part.copyTo(to, overwrite = true)
            part.delete()
        }
        to.setLastModified(item.time)
    }

    /**
     * Writes a copy to [out] where [game]'s [roots] hold [files] (path after the game id, to file).
     * Every other game, and this game's other roots, are carried over untouched.
     */
    fun writeWith(out: File, game: String, name: String, roots: List<String>, files: Map<String, File>, saved: String) {
        val list = JSONObject(manifest.toString())
        val all = (roots(game) + roots).distinct()
        list.put(game, JSONObject().put("name", name).put("roots", JSONArray(all)).put("saved", saved))
        ZipOutputStream(out.outputStream().buffered()).use { zip ->
            if (file.exists()) ZipFile(file).use { old ->
                for (item in items) {
                    val parts = item.name.split('/')
                    if (parts[0] == game && parts[1] in roots) continue
                    zip.add(item.name, item.time) { o -> old.getInputStream(old.getEntry(item.name)).use { it.copyTo(o) } }
                }
            }
            for ((path, src) in files) zip.add("$game/$path", src.lastModified()) { o -> src.inputStream().use { it.copyTo(o) } }
            zip.add(MANIFEST, System.currentTimeMillis()) { it.write(list.toString().toByteArray()) }
        }
    }

    companion object {
        const val MANIFEST = "savescum.json"

        private fun ZipOutputStream.add(name: String, time: Long, write: (OutputStream) -> Unit) {
            putNextEntry(ZipEntry(name).also { it.time = time.coerceAtLeast(OLDEST) })
            write(this)
            closeEntry()
        }

        private const val OLDEST = 347_155_200_000L      // zip files can't hold dates before 1980 (this is 1981)

        fun sha1(input: InputStream): String {
            val md = MessageDigest.getInstance("SHA-1")
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        fun sha1(file: File) = file.inputStream().use(::sha1)
    }
}
