package com.savescum.android

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

enum class Keep { PHONE, CLOUD }

data class Game(
    val id: String,
    val name: String,
    val art: File?,
    val hours: Double,
    val inCloud: Boolean,
    val cloudSize: Long,
    val saved: String,
    val roots: List<String>,
    val link: Link,
    val ticks: Map<String, Map<String, Boolean>> = emptyMap(),
    val hiddenOnPc: Boolean = false,
    val phoneHours: Double = 0.0,
    val group: String = "",
    val console: String = "",
    val year: Int = 0,
    val lastPlayed: String = "",
)

/** What happened to each game in a sync. */
class Outcome {
    val downloaded = mutableListOf<String>()
    val uploaded = mutableListOf<String>()
    val same = mutableListOf<String>()
    val ask = mutableListOf<Game>()
    val problems = mutableListOf<String>()
}

/** Ties the phone's saves, the cloud backup and the PC's game list together. */
class Sync(private val context: Context, private val store: Store, private val fixed: Cloud? = null) {
    private val services = Service.KEYS.associateWith { Service.of(it, store.keyring(it)) }
    fun service(key: String) = services.getValue(key)
    /** Where backups are kept now. */
    private val cloud: Cloud get() = fixed ?: services[store.where] ?: Steam
    val label get() = if (fixed == null) Service.label(store.where) else "Steam Cloud"
    val ready: Boolean get() = services[store.where]?.ready ?: (store.account != null)
    private val account: Account get() = if (cloud is Service) Account(store.where, "")
        else store.account ?: throw Trouble("Sign in to Steam first.", signedOut = true)

    /** What was downloaded belongs to the old place. */
    fun forget() { saves.delete(); library.delete(); images.delete(); listed = emptyList() }
    private val dir = File(context.filesDir, "cloud").apply { mkdirs() }
    private val saves = File(dir, "saves.index")
    private val pieces = File(dir, "pieces")          // downloaded ones, only kept during a sync
    private var listed = emptyList<CloudFile>()
    private val library = File(dir, "library.zip")
    private val images = File(dir, "images.zip")
    private val art = File(context.filesDir, "art").apply { mkdirs() }
    private val backups = File(context.filesDir, "backups")
    private val lock = Mutex()
    private val playtime = Playtime(context)

    /** Downloads whatever changed in the cloud. */
    suspend fun refresh(say: (String) -> Unit) = withContext(Dispatchers.IO) {
        lock.withLock {
            val remote = refreshLocked(say)
            sendTimes(remote, say)
        }
    }

    /** Uploads this phone's playtime if it has grown, without touching any saves. */
    private suspend fun sendTimes(remote: CloudFile, say: (String) -> Unit) {
        val file = libraryWith(emptyMap()) ?: return
        val name = Rules.companion(remote.name, "library")
        val mine = listed.firstOrNull { it.name == name }?.sha
        val latest = cloud.list(account, store.hostApp)
        if (latest.firstOrNull { it.name == name }?.sha != mine) return       // another device just wrote it: next time
        say("Uploading playtime…")
        cloud.upload(account, store.hostApp, mapOf(name to file))
        file.copyTo(library, overwrite = true)
    }

    /** What uploading this phone's save would mean. */
    enum class Compare { NOTHING_HERE, SAME, SAFE, CLOUD_CHANGED }

    suspend fun compare(id: String, say: (String) -> Unit): Compare = withContext(Dispatchers.IO) {
        lock.withLock {
            refreshLocked(say)
            val game = games().first { it.id == id }
            say("Checking ${game.name}…")
            val phone = Rules.state(Rules.localFiles(game.link.places, game.ticks).mapValues { Backup.sha1(it.value) })
            val there = Rules.state(Backup(saves).hashes(id, game.link.places.map { it.root }).filterKeys { Rules.ticked(game.ticks, it) })
            when {
                phone.isEmpty() -> Compare.NOTHING_HERE
                phone == there -> Compare.SAME
                there.isEmpty() || there == game.link.lastCloud -> Compare.SAFE
                else -> Compare.CLOUD_CHANGED
            }
        }
    }

    /** Whether there's any save on this phone to upload. */
    suspend fun hasSaves(game: Game) = withContext(Dispatchers.IO) { Rules.localFiles(game.link.places, game.ticks).isNotEmpty() }

    private suspend fun refreshLocked(say: (String) -> Unit): CloudFile {
        say("Checking $label…")
        val files = cloud.list(account, store.hostApp)
        listed = files
        val main = files.firstOrNull { Rules.saveFile(it.name) != null } ?: throw Trouble(
            if (cloud is Service) "There's no SaveScum backup in the folder ${service(store.where).folderName} in your $label yet. On your PC, choose " +
                "$label and the same folder under Keep backups in, then back up a game." else
            "There's no SaveScum backup in ${store.hostName}'s cloud. On your PC, back up a game, then open and close SaveScum " +
                "through Steam. Also check that both use the same Steam game.")
        say("Getting your backup…")
        fetch(account, main, saves)
        for ((kind, file) in listOf("library" to library, "images" to images)) {
            val it = files.firstOrNull { f -> f.name == Rules.companion(main.name, kind) }
            if (it == null) file.delete()
            else {
                if (kind == "images") say("Getting artwork…")
                fetch(account, it, file)
            }
        }
        libraryJson()?.let { store.learnIds(it) }
        return main
    }

    private suspend fun fetch(account: Account, from: CloudFile, to: File) {
        if (!to.exists() || !cloud.same(to, from)) cloud.download(account, store.hostApp, from, to)
    }

    private fun libraryJson(): JSONObject? = runCatching {
        ZipFile(library).use { z -> JSONObject(z.getInputStream(z.getEntry("library.json")).readBytes().decodeToString()) }
    }.getOrNull()

    /** Everything to show: games from the PC's list, the backup, and any added on this phone. */
    suspend fun games(): List<Game> = withContext(Dispatchers.IO) {
        val zip = Backup(saves)
        val lib = libraryJson()?.optJSONArray("games") ?: JSONArray()
        val listed = (0 until lib.length()).map { lib.getJSONObject(it) }.associateBy { it.getString("id") }
        val pictures = runCatching { ZipFile(images) }.getOrNull()
        val device = playtime.device
        try {
            (listed.keys + zip.gameIds + store.linkedGames).map { id ->
                val entry = listed[id]
                val link = store.link(id)
                val items = zip.items(id)
                val times = entry?.optJSONObject("playtimes")
                Game(
                    id = id,
                    name = entry?.optString("name")?.ifEmpty { null } ?: zip.name(id).ifEmpty { null } ?: link.name.ifEmpty { id },
                    art = picture(entry?.optJSONObject("art"), pictures),
                    // Every device's own time, with this phone's latest
                    hours = ((times?.keys()?.asSequence()?.filter { it != device }?.sumOf { times.optDouble(it, 0.0) } ?: 0.0) +
                        maxOf(playtime.seconds(id).toDouble(), times?.optDouble(device, 0.0) ?: 0.0)) / 3600,
                    inCloud = items.isNotEmpty(),
                    cloudSize = items.sumOf { it.size },
                    saved = zip.saved(id),
                    roots = zip.roots(id),
                    link = link,
                    ticks = ticks(entry?.optJSONObject("choices")),
                    hiddenOnPc = entry?.optBoolean("hidden") == true,
                    phoneHours = playtime.seconds(id) / 3600.0,
                    group = entry?.optString("group").orEmpty(),
                    // The PC works these out. A game that's only on this phone is an Android one
                    console = entry?.optJSONObject("shelf")?.optString("console").orEmpty().ifEmpty { if (entry == null) "Android" else "" },
                    year = entry?.optJSONObject("shelf")?.optInt("year") ?: 0,
                    lastPlayed = maxOf(entry?.optString("last_played").orEmpty().replace("null", ""),
                        playtime.lastPlayed(id).takeIf { it > 0 }?.let { SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date(it)) }.orEmpty()),
                )
            }.sortedWith(compareBy({ it.link.places.isEmpty() }, { it.name.lowercase() }))
        } finally {
            pictures?.close()
        }
    }

    private fun ticks(o: JSONObject?) = o?.keys()?.asSequence()?.associateWith { root ->
        val inside = o.getJSONObject(root)
        inside.keys().asSequence().associateWith { inside.getBoolean(it) }
    } ?: emptyMap()

    private fun picture(names: JSONObject?, pictures: ZipFile?): File? {
        val name = names?.let { n -> listOf("box_art", "art_square", "art_wide").firstNotNullOfOrNull { n.optString(it).ifEmpty { null } } }
            ?: return null
        val file = File(art, File(name).name)
        if (!file.exists()) {
            val entry = pictures?.getEntry(name) ?: return null
            pictures.getInputStream(entry).use { i -> file.outputStream().use { i.copyTo(it) } }
        }
        return file
    }

    fun isSingleFile(game: String, root: String) = Backup(saves).isSingleFile(game, root)

    /** Brings games into line. [choices] answers the ones where both sides changed. */
    suspend fun sync(ids: Collection<String>, choices: Map<String, Keep> = emptyMap(), say: (String) -> Unit): Outcome =
        withContext(Dispatchers.IO) { lock.withLock { syncLocked(ids, choices, say) } }

    private suspend fun syncLocked(ids: Collection<String>, choices: Map<String, Keep>, say: (String) -> Unit): Outcome {
        val remote = refreshLocked(say)
        val out = Outcome()
        val backup = Backup(saves)
        val work = File(dir, "work").apply { deleteRecursively(); mkdirs() }
        val change = backup.Change(work)
        val sending = mutableMapOf<String, Pair<String, String>>()    // id: name, state on both sides
        val job = currentCoroutineContext()
        val hash = { f: File -> Backup.sha1(f) { job.ensureActive() } }

        try {
            for (game in games().filter { it.id in ids && it.link.places.isNotEmpty() }) {
                say("Checking ${game.name}…")
                val link = game.link
                val roots = link.places.map { it.root }
                try {
                    val files = Rules.localFiles(link.places, game.ticks)
                    val hashes = files.mapValues { hash(it.value) }
                    val phone = Rules.state(hashes)
                    val there = Rules.state(backup.hashes(game.id, roots).filterKeys { Rules.ticked(game.ticks, it) })
                    var move = Rules.decide(phone, there, link.lastPhone, link.lastCloud)
                    when (choices[game.id]) {
                        Keep.PHONE -> if (phone.isNotEmpty() && phone != there) move = Move.UPLOAD
                        Keep.CLOUD -> if (there.isNotEmpty() && phone != there) move = Move.DOWNLOAD
                        null -> Unit
                    }
                    when (move) {
                        Move.NOTHING -> out.problems += "${game.name} has no saves here or in the cloud yet."
                        Move.SAME -> {
                            done(game, link.lastPhone?.takeIf { it == phone } ?: phone, there)
                            out.same += game.name
                        }
                        Move.ASK -> out.ask += game
                        Move.DOWNLOAD -> {
                            restore(backup, remote, game, files, hashes, say)
                            done(game, Rules.state(Rules.localFiles(link.places, game.ticks).mapValues { Backup.sha1(it.value) }), there)
                            out.downloaded += game.name
                        }
                        Move.UPLOAD -> {
                            say("Packing ${game.name}…")
                            change.put(game.id, game.name, roots, files, hashes, now())
                            sending[game.id] = game.name to phone
                        }
                    }
                } catch (e: Trouble) {
                    out.problems += e.message!!
                } catch (e: java.io.IOException) {
                    out.problems += "Couldn't use ${game.name}'s save files: ${e.message}"
                }
            }

            if (sending.isNotEmpty()) {
                val index = File(work, "index")
                val new = change.save(index)
                // Another device may have uploaded while we were working
                val latest = cloud.list(account, store.hostApp)
                if (latest.firstOrNull { it.name == remote.name }?.sha != remote.sha) throw Trouble("Another device just changed the backup. Sync again.")
                say("Uploading to ${cloud.label}…")
                val upload = linkedMapOf<String, File>()
                for ((number, f) in new) upload[Rules.piece(remote.name, number)] = f
                libraryWith(sending.mapValues { it.value.first })?.let { upload[Rules.companion(remote.name, "library")] = it }
                upload[remote.name] = index
                // Pieces nothing uses any more are emptied, which frees their space
                val used = Backup(index).numbers()
                val empty = File(work, "empty").apply { writeText("unused") }
                for (f in latest) {
                    val number = Rules.pieceNumber(remote.name, f.name) ?: continue
                    if (number !in used && f.size > empty.length()) upload[f.name] = empty
                }
                cloud.upload(account, store.hostApp, upload)
                index.copyTo(saves, overwrite = true)
                upload[Rules.companion(remote.name, "library")]?.copyTo(library, overwrite = true)
                for ((id, s) in sending) {
                    store.setLink(id, store.link(id).copy(lastPhone = s.second, lastCloud = s.second, synced = System.currentTimeMillis()))
                    out.uploaded += s.first
                }
            } else sendTimes(remote, say)
        } finally {
            work.deleteRecursively()
            pieces.deleteRecursively()
        }
        return out
    }

    private suspend fun piece(backup: Backup, main: CloudFile, key: String): ByteArray {
        val file = File(pieces.apply { mkdirs() }, key)
        if (!file.exists()) {
            val name = Rules.piece(main.name, backup.number(key))
            val from = listed.firstOrNull { it.name == name } ?: throw Trouble(Backup.MISSING)
            cloud.download(account, store.hostApp, from, file)
        }
        return Backup.unpack(file, key)
    }

    /** Replaces what differs. Everything is downloaded and checked before any save is touched. */
    private suspend fun restore(backup: Backup, main: CloudFile, game: Game, files: Map<String, File>, hashes: Map<String, String>, say: (String) -> Unit) {
        val ready = mutableListOf<Triple<File, File, Long>>()       // part, destination, date
        val replaced = mutableMapOf<String, File>()
        try {
            val todo = backup.items(game.id).filter { Rules.ticked(game.ticks, it.path) && hashes[it.path] != it.sha }
                .mapNotNull { item -> Rules.target(game.link.places, item.path)?.let { item to it } }
            val total = todo.sumOf { it.first.parts.size }
            var count = 0
            var held: Pair<String, ByteArray>? = null
            for ((item, to) in todo) {
                to.parentFile?.mkdirs()
                val part = File(to.parentFile, to.name + ".savescum")
                ready += Triple(part, to, item.time)
                val old = files[item.path]?.takeIf { item.parts.size > 1 }
                part.outputStream().buffered().use { o ->
                    var at = 0L
                    for (p in item.parts) {
                        say("Restoring ${game.name}…" + if (total > 3) " ${++count * 100 / total}%" else "")
                        currentCoroutineContext().ensureActive()
                        val raw = held?.takeIf { it.first == p.piece }?.second
                            ?: old?.let { same(it, at, p) }         // large files often only differ in places
                            ?: piece(backup, main, p.piece)
                        held = p.piece to raw
                        if (p.from + p.length > raw.size) throw Trouble(Backup.MISSING)
                        o.write(raw, p.from, p.length)
                        at += p.length
                    }
                }
                if (Backup.sha1(part) != item.sha) throw Trouble("The backup of ${game.name} is damaged, so nothing was changed.")
                files[item.path]?.let { replaced[item.path] = it }
            }
            if (replaced.isNotEmpty()) backUp(game.name, replaced)
            currentCoroutineContext().ensureActive()
            for ((part, to, time) in ready) {       // nothing in here can be interrupted
                if (!part.renameTo(to)) {
                    part.copyTo(to, overwrite = true)
                    part.delete()
                }
                to.setLastModified(time)
            }
        } finally {
            ready.forEach { it.first.delete() }
        }
    }

    /** The part of a file already here, if it's what the backup has. */
    private fun same(file: File, at: Long, p: Backup.Part): ByteArray? {
        if (p.from != 0 || at + p.length > file.length()) return null
        val raw = java.io.RandomAccessFile(file, "r").use { f -> ByteArray(p.length).also { f.seek(at); f.readFully(it) } }
        return raw.takeIf { Backup.sha1(it.inputStream()) == p.piece }
    }

    private fun done(game: Game, phone: String, cloud: String) =
        store.setLink(game.id, store.link(game.id).copy(lastPhone = phone, lastCloud = cloud, synced = System.currentTimeMillis()))

    /** The PC's game list with games added on this phone, or null if there's nothing to add. */
    private fun libraryWith(sent: Map<String, String>): File? {
        val json = libraryJson() ?: return null
        val list = json.optJSONArray("games") ?: return null          // the PC keeps its list to itself
        val known = (0 until list.length()).map { list.getJSONObject(it).getString("id") }
        val new = sent.filterKeys { it !in known }
        for ((id, name) in new) {
            list.put(JSONObject().put("id", id).put("name", name).put("steam_appid", JSONObject.NULL)
                .put("updated", System.currentTimeMillis() / 1000.0).put("art", JSONObject()).put("playtimes", JSONObject())
                .put("last_played", "").put("devices", JSONObject()))
        }
        var grown = false
        for (g in (0 until list.length()).map { list.getJSONObject(it) }) {
            val secs = playtime.seconds(g.getString("id"))
            val times = g.optJSONObject("playtimes") ?: JSONObject().also { g.put("playtimes", it) }
            if (secs < times.optDouble(playtime.device, 0.0) + 30) continue        // not worth an upload
            times.put(playtime.device, secs)
            val last = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date(playtime.lastPlayed(g.getString("id"))))
            if (last > g.optString("last_played").replace("null", "")) g.put("last_played", last)
            grown = true
        }
        if (new.isEmpty() && !grown) return null
        val file = File(dir, "library.new")
        ZipOutputStream(file.outputStream()).use {
            it.putNextEntry(ZipEntry("library.json"))
            it.write(json.toString().toByteArray())
            it.closeEntry()
        }
        return file
    }

    /** Keeps the last five copies of a game's saves before they're replaced. */
    private fun backUp(name: String, files: Map<String, File>) {
        val folder = File(backups, name.replace(Regex("[^A-Za-z0-9 _-]"), "_")).apply { mkdirs() }
        ZipOutputStream(File(folder, SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date()) + ".zip").outputStream()).use { z ->
            for ((path, f) in files) {
                z.putNextEntry(ZipEntry(path))
                f.inputStream().use { it.copyTo(z) }
                z.closeEntry()
            }
        }
        var used = 0L
        folder.listFiles()?.sortedByDescending { it.name }?.forEachIndexed { n, f ->
            used += f.length()
            if (n > 0 && (n >= 5 || used > 1_000_000_000)) f.delete()
        }
    }

    /** Older copies of a game's saves on this phone, newest first. */
    fun olderCopies(name: String): List<File> =
        File(backups, name.replace(Regex("[^A-Za-z0-9 _-]"), "_")).listFiles()?.sortedByDescending { it.name } ?: emptyList()

    fun restoreCopy(copy: File, game: Game) {
        val files = Rules.localFiles(game.link.places, game.ticks)
        // Copied first: making a new copy may delete the oldest
        val kept = copy.copyTo(File(dir, "restoring.zip"), overwrite = true)
        if (files.isNotEmpty()) backUp(game.name, files)
        java.util.zip.ZipInputStream(kept.inputStream().buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                Rules.target(game.link.places, e.name)?.let { t -> t.parentFile?.mkdirs(); t.outputStream().use { z.copyTo(it) } }
            }
        }
        kept.delete()
    }

    /** Adds a game from this phone. If the cloud already has it, returns that one for its folders to be matched up. */
    fun addGame(name: String, paths: List<String>): String {
        val zip = Backup(saves)
        val lib = libraryJson()?.optJSONArray("games") ?: JSONArray()
        val names = zip.gameIds.associateWith { zip.name(it) } +
            (0 until lib.length()).map { lib.getJSONObject(it) }.associate { it.getString("id") to it.optString("name") }
        val same = names.entries.firstOrNull { Rules.norm(it.value) == Rules.norm(name) }?.key
        if (same != null && zip.roots(same).isNotEmpty()) return same
        val id = same ?: "game_${System.currentTimeMillis()}"
        store.setLink(id, Link(places = Rules.rootNames(paths), name = name))
        return id
    }

    private fun now() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date())
}
