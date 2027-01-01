package com.savescum.android

import android.app.Application
import android.content.Intent
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

sealed interface Screen {
    data object SignIn : Screen
    data object Home : Screen
    data object Host : Screen
    data object Settings : Screen
    data class Setup(val service: String) : Screen
    data class Folders(val service: String, val inside: String = "/") : Screen
    data class Detail(val id: String) : Screen
    data class Copies(val id: String) : Screen
    data class Apps(val id: String) : Screen
    /** Choosing files or a folder. [single] means the save is one file. */
    data class Pick(val title: String, val single: Boolean, val start: String?, val done: (List<String>) -> Unit) : Screen
}

class Model(app: Application) : AndroidViewModel(app) {
    val store = Store(app)
    val sync = Sync(app, store)

    val stack = mutableStateListOf<Screen>(if (!sync.ready && store.where == "steam") Screen.SignIn else Screen.Home)
    var games by mutableStateOf<List<Game>>(emptyList())
    var busy by mutableStateOf<String?>(null)
    /** Stops what's going on, when there's something to skip. */
    var skip by mutableStateOf<(() -> Unit)?>(null)
    var message by mutableStateOf<Pair<String, String>?>(null)
    var note by mutableStateOf<String?>(null)
    val asking = mutableStateListOf<Game>()

    private var hidden by mutableStateOf(store.hidden)
    private var unhidden by mutableStateOf(store.unhidden)
    val playtime = Playtime(app)
    var canCount by mutableStateOf(playtime.allowed)
        private set
    /** Uploading this game would replace changes made somewhere else. */
    var sureToUpload by mutableStateOf<Game?>(null)

    /** Hidden here, or on the PC unless it was brought back here. */
    fun isHidden(g: Game) = g.id in hidden || (g.hiddenOnPc && g.id !in unhidden)
    var sort by mutableStateOf(store.sort)
        private set
    var groupBy by mutableStateOf(store.groupBy)
        private set
    /** The group being looked into. */
    var openGroup by mutableStateOf<String?>(null)

    fun sortBy(key: String) { sort = key; store.sort = key }
    fun groupWith(key: String) { groupBy = key; store.groupBy = key; openGroup = null }

    /** The button at the top: collapses games into your groups, then into consoles, then shows them all again. */
    fun nextGroup() {
        val keys = Shelf.GROUPS.keys.filter { it != "mine" || games.any { g -> g.group.isNotEmpty() } }
        val next = keys[(keys.indexOf(groupBy) + 1) % keys.size]
        groupWith(next)
        note = when (next) { "mine" -> "Showing your groups"; "console" -> "Grouped by console"; else -> "Showing every game" }
    }

    /** Looking at the hidden games instead of the others. */
    var showHidden by mutableStateOf(false)

    // sign-in
    var link by mutableStateOf<String?>(null)
    var approve by mutableStateOf(false)
    var code by mutableStateOf<Steam.CodeRequest?>(null)
    private var signIn: Job? = null

    init {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { playtime.count(store.apps) }
            load()
        }
        Playtime.schedule(app)
        if (sync.ready && store.playing == null) refresh()
    }

    fun go(s: Screen) { stack.add(s) }
    fun back() { if (stack.size > 1) stack.removeAt(stack.lastIndex) }
    fun game(id: String) = games.firstOrNull { it.id == id }

    private fun work(first: String, quiet: Boolean = false, block: suspend () -> Unit): Job? {
        if (busy != null) return null
        busy = first
        return viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Trouble) {
                if (e.signedOut) { if (store.where == "steam") signOut() else { sync.service(store.where).signOut(); changed++ } }
                if (quiet && !e.signedOut) note = e.message else message = "That didn't work" to e.message!!
            } catch (e: Exception) {
                Log.e("SaveScum", "work", e)
                message = "Something went wrong" to (e.message ?: e.javaClass.simpleName)
            } finally {
                busy = null
                skip = null
                load()
            }
        }
    }

    private suspend fun load() {
        games = sync.games()
        // Once the PC shows a game again, bringing it back here no longer means anything
        val stale = unhidden.filter { id -> games.none { it.id == id && it.hiddenOnPc } }
        if (stale.isNotEmpty() && games.isNotEmpty()) { unhidden = unhidden - stale.toSet(); store.unhidden = unhidden }
    }

    fun refresh() = work("Checking ${sync.label}…") {
        withContext(Dispatchers.IO) { playtime.count(store.apps) }
        sync.refresh { busy = it }
    }

    /** Sends this phone's save whatever the cloud has, after a warning if that would replace something newer. */
    fun upload(game: Game) = work("Checking ${sync.label}…") {
        when (sync.compare(game.id) { busy = it }) {
            Sync.Compare.NOTHING_HERE -> message = "No save to upload" to "There's no save for ${game.name} on this phone yet."
            Sync.Compare.SAME -> note = "The cloud already has this save"
            Sync.Compare.CLOUD_CHANGED -> { games = sync.games(); sureToUpload = game(game.id) }
            Sync.Compare.SAFE -> uploadNow(game)
        }
    }

    fun uploadAnyway(game: Game) { sureToUpload = null; work("Checking ${sync.label}…") { uploadNow(game) } }

    private suspend fun uploadNow(game: Game) {
        val r = sync.sync(listOf(game.id), mapOf(game.id to Keep.PHONE)) { busy = it }
        asking.removeAll { it.id == game.id }
        if (r.problems.isNotEmpty()) message = "It wasn't uploaded" to r.problems.joinToString("\n\n")
        else note = if (r.uploaded.isEmpty()) "The cloud already has this save" else "Uploaded ${game.name}'s save"
    }

    fun sync(ids: Collection<String>, choices: Map<String, Keep> = emptyMap(), after: () -> Unit = {}) = work("Checking ${sync.label}…") {
        val r = sync.sync(ids, choices) { busy = it }
        asking.removeAll { it.id in ids }
        asking.addAll(r.ask)
        if (r.problems.isNotEmpty()) message = "Not everything synced" to r.problems.joinToString("\n\n")
        else if (r.ask.isEmpty()) {
            note = listOfNotNull(
                r.downloaded.size.takeIf { it > 0 }?.let { "Restored $it game${if (it == 1) "" else "s"}" },
                r.uploaded.size.takeIf { it > 0 }?.let { "Backed up $it game${if (it == 1) "" else "s"}" },
            ).joinToString(". ").ifEmpty { "Everything is up to date" }
            after()
        }
    }

    fun answer(game: Game, keep: Keep) {
        asking.remove(game)
        sync(listOf(game.id), mapOf(game.id to keep))
    }

    // ── Sign-in ──

    fun signInByLink() = startSignIn { Steam.signInByLink { link = it } }

    fun signInByPassword(name: String, password: String) =
        startSignIn { Steam.signInByPassword(name, password, { approve = true }, { approve = false; code = it }) }

    private fun startSignIn(block: suspend () -> Account) {
        signIn?.cancel()
        link = null; approve = false; code = null
        signIn = viewModelScope.launch {
            try {
                val account = block()
                withContext(Dispatchers.IO) { store.account = account }
                if (where != "steam") { store.where = "steam"; where = "steam"; store.forgetSyncs(); sync.forget() }
                stack.clear()
                stack.add(Screen.Home)
                refresh()
            } catch (e: Trouble) {
                message = "Sign-in" to e.message!!
            } finally {
                link = null; approve = false; code = null
            }
        }
    }

    fun stopSignIn() {
        signIn?.cancel()
        link = null; approve = false; code = null
    }

    // ── Google Drive, Dropbox and OneDrive ──

    var where by mutableStateOf(store.where)
        private set
    /** Goes up when a service's sign-in, folder or IDs change, so screens read them again. */
    var changed by mutableStateOf(0)
    var step by mutableStateOf<SignInStep?>(null)
    var space by mutableStateOf("")

    fun startService(s: Service) {
        signIn?.cancel()
        signIn = viewModelScope.launch {
            try {
                val next = s.begin()
                step = next
                if (next.code != null) { s.wait(next); signedIn(s) }
            } catch (e: Trouble) {
                step = null
                message = "Sign-in" to e.message!!
            }
        }
    }

    fun finishService(s: Dropbox, code: String) = work("Signing in…") { s.finish(code); signedIn(s) }

    private fun signedIn(s: Service) {
        step = null
        changed++
        note = "Signed in as ${s.who}"
        if (s.folder.isEmpty()) go(Screen.Folders(s.key)) else if (s.key == where) refresh()
    }

    fun cancelService() { signIn?.cancel(); step = null }

    fun signOutService(s: Service) { s.signOut(); changed++ }

    fun useFolder(s: Service, f: Folder) {
        s.useFolder(f)
        while (stack.last() is Screen.Folders) stack.removeAt(stack.lastIndex)
        changed++
        if (s.key == where) moved()
    }

    fun makeFolder(s: Service, inside: String, name: String) = work("Making the folder…") { useFolder(s, s.newFolder(inside, name)) }

    /** Keep backups somewhere else from now on. Saves on this phone stay as they are, and are compared afresh. */
    fun use(key: String) {
        stack.clear()
        stack.add(Screen.Home)
        if (key == where) return
        store.where = key
        where = key
        moved()
    }

    private fun moved() {
        space = ""
        store.forgetSyncs()
        sync.forget()
        reload()
        refresh()
    }

    fun checkSpace(s: Service, format: (Long) -> String) {
        viewModelScope.launch {
            space = try {
                val (used, all) = s.space()
                if (all == null) "${format(used)} used" else "${format(used)} used, ${format(maxOf(0, all - used))} free"
            } catch (e: Exception) { if (e is CancellationException) throw e; "" }
        }
    }

    fun signOut() {
        store.account = null
        viewModelScope.launch { Steam.disconnect() }
        stack.clear()
        stack.add(Screen.SignIn)
    }

    // ── Choices ──

    fun setHost(app: Int, name: String) {
        if (app != store.hostApp) store.forgetSyncs()
        store.hostApp = app
        store.hostName = name
        back()
        refresh()
    }

    fun setPlace(id: String, root: String, path: String) {
        val l = store.link(id)
        // A save that is one file goes inside the folder if a folder was chosen
        val target = if (sync.isSingleFile(id, root) && File(path).isDirectory) File(path, root).path else path
        val all = game(id)?.roots.orEmpty()
        val places = (l.places.filter { it.root != root } + Place(root, target)).sortedBy { all.indexOf(it.root) }
        store.setLink(id, l.copy(places = places, lastPhone = null, lastCloud = null, name = game(id)?.name.orEmpty()))
        reload()
    }

    fun removePlace(id: String, root: String) {
        val l = store.link(id)
        store.setLink(id, l.copy(places = l.places.filter { it.root != root }, lastPhone = null, lastCloud = null))
        reload()
    }

    fun setApp(id: String, pkg: String) {
        store.setLink(id, store.link(id).copy(app = pkg))
        reload()
    }

    fun addGame(name: String, paths: List<String>) {
        val id = sync.addGame(name.trim(), paths)
        viewModelScope.launch {
            games = sync.games()
            go(Screen.Detail(id))
            if (store.link(id).places.isEmpty()) note = "This game is already in the cloud. Choose where it saves on this phone"
        }
    }

    fun hide(ids: Collection<String>, hide: Boolean = true) {
        if (ids.isEmpty()) return
        hidden = if (hide) hidden + ids else hidden - ids.toSet()
        unhidden = if (hide) unhidden - ids.toSet() else unhidden + ids.filter { game(it)?.hiddenOnPc == true }
        store.hidden = hidden
        store.unhidden = unhidden
        if (games.none { isHidden(it) }) showHidden = false
        val what = if (ids.size == 1) game(ids.first())?.name ?: "1 game" else "${ids.size} games"
        note = if (hide) "Hid $what. To see hidden games, open the menu" else "$what is back in your list"
    }

    /** Takes a phone-only game off the list, or unlinks one that's in the cloud. */
    fun forget(id: String) {
        store.setLink(id, null)
        back()
        reload()
    }

    fun restoreCopy(copy: File, game: Game) = work("Restoring…") {
        withContext(Dispatchers.IO) { sync.restoreCopy(copy, game) }
        note = "Restored. Sync to send it to the cloud"
        back()
    }

    private fun reload() { viewModelScope.launch { load() } }

    // ── Playing ──

    /** Gets the newest save, starts the game, and backs up when the user returns. */
    fun play(game: Game) {
        val pm = getApplication<Application>().packageManager
        val intent = pm.getLaunchIntentForPackage(game.link.app)
        if (intent == null) {
            message = "Can't open it" to "That app isn't installed any more. Choose it again."
            return
        }
        fun start() {
            store.playing = game.id
            playtime.started(game.id)
            getApplication<Application>().startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        val job = sync(listOf(game.id)) { start() } ?: return
        skip = {
            skip = null
            busy = "Skipping…"
            job.cancel()
            viewModelScope.launch {
                job.join()          // it may be putting files in place
                games = sync.games()
                start()
            }
        }
    }

    private var left = store.playing != null      // Android may have closed us during the game
    fun paused() { left = store.playing != null }
    fun resumed() {
        val id = store.playing
        if (left && id != null && sync.ready && busy == null) {
            store.playing = null
            left = false
            playtime.ended()
            viewModelScope.launch {
                withContext(Dispatchers.IO) { playtime.count(store.apps) }
                sync(listOf(id))
            }
        } else if (sync.ready && busy == null) viewModelScope.launch {
            // A game opened from the home screen may have been played meanwhile
            val grew = withContext(Dispatchers.IO) {
                val before = store.apps.keys.sumOf { playtime.seconds(it) }
                playtime.count(store.apps)
                store.apps.keys.sumOf { playtime.seconds(it) } - before
            }
            if (grew >= 30) refresh() else if (grew > 0) load()
        }
        canCount = playtime.allowed
    }
}
