package com.savescum.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

private val Accent = Color(0xFF7C6CF0)
private val Panel = Color(0xFF1C1A34)
private val Dim = Color(0xFFA5A3C8)
private val Warn = Color(0xFFF6AC34)
private val Colors = darkColorScheme(primary = Accent, onPrimary = Color.White, background = Color(0xFF0B0B18),
    surface = Panel, surfaceContainerHigh = Panel, surfaceVariant = Color(0xFF2A2848), onSurface = Color(0xFFF0F0FA),
    onSurfaceVariant = Dim, onBackground = Color(0xFFF0F0FA), outline = Color(0xFF55527F), secondaryContainer = Color(0xFF35315F),
    onSecondaryContainer = Color.White)

@OptIn(ExperimentalFoundationApi::class)
class MainActivity : ComponentActivity() {
    private val m: Model by viewModels()
    private var canReadFiles by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)      // light icons on our dark screens
        enableEdgeToEdge(bars, bars)
        setContent {
            MaterialTheme(colorScheme = Colors) {
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF0B0B18), Color(0xFF1B1540))))) { Root() }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        canReadFiles = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        m.resumed()
    }

    override fun onPause() {
        super.onPause()
        m.paused()
    }

    private fun askForFiles() {
        if (Build.VERSION.SDK_INT >= 30) {
            val page = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
            runCatching { startActivity(page) }.onFailure { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
        } else requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.READ_EXTERNAL_STORAGE), 1)
    }

    private fun askForUsage() {
        m.message = "Allow Usage access" to "Find SaveScum in the list and turn it on, then come back. Counting starts from then.\n\nIf Android says the " +
            "setting is restricted, open App info for SaveScum, tap the three dots, choose Allow restricted settings, and try again."
        leaving = true
    }
    private var leaving = false

    private fun openUsage() {
        val page = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:$packageName"))
        runCatching { startActivity(page) }.onFailure { runCatching { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) } }
    }

    @Composable
    private fun Root() {
        BackHandler(m.stack.size > 1) { m.back() }
        val snack = remember { SnackbarHostState() }
        LaunchedEffect(m.note) { m.note?.let { snack.showSnackbar(it); m.note = null } }
        Scaffold(containerColor = Color.Transparent, contentColor = Color(0xFFF0F0FA), snackbarHost = { SnackbarHost(snack) }) { pad ->
            Box(Modifier.padding(pad).fillMaxSize()) {
                when (val s = m.stack.last()) {
                    Screen.SignIn -> SignIn()
                    Screen.Home -> Home()
                    Screen.Host -> Host()
                    Screen.Settings -> SettingsPage()
                    is Screen.Setup -> Setup(m.sync.service(s.service))
                    is Screen.Folders -> key(s) { Folders(m.sync.service(s.service), s.inside) }
                    is Screen.Detail -> m.game(s.id)?.let { Detail(it) }
                    is Screen.Copies -> m.game(s.id)?.let { Copies(it) }
                    is Screen.Apps -> Apps(s.id)
                    is Screen.Pick -> key(s) { Picker(s) }
                }
            }
        }
        m.busy?.let { text ->
            AlertDialog(onDismissRequest = {}, confirmButton = { m.skip?.let { TextButton(it) { Text("Skip and play") } } }, text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(28.dp)); Spacer(Modifier.width(18.dp)); Text(text)
                }
            })
        }
        if (m.busy == null) m.asking.firstOrNull()?.let { Ask(it) }
        if (m.busy == null) m.sureToUpload?.let { SureToUpload(it) }
        m.message?.let { (title, text) ->
            AlertDialog({ m.message = null; leaving = false }, { TextButton({ m.message = null; if (leaving) { leaving = false; openUsage() } }) { Text("OK") } },
                title = { Text(title) }, text = { Text(text, Modifier.verticalScroll(rememberScrollState())) })
        }
    }

    @Composable
    private fun SureToUpload(g: Game) = AlertDialog({ m.sureToUpload = null }, title = { Text("Replace the cloud's save?") },
        text = { Text("The cloud has a save for ${g.name} that this phone hasn't seen, from ${g.saved.replace('T', ' ').ifEmpty { "an unknown time" }}. " +
            "Uploading replaces it with this phone's save, on all your devices.") },
        confirmButton = { TextButton({ m.uploadAnyway(g) }) { Text("Replace it") } }, dismissButton = { TextButton({ m.sureToUpload = null }) { Text("Cancel") } })

    @Composable
    private fun Ask(g: Game) {
        val gone = !g.inCloud
        AlertDialog({ m.asking.remove(g) }, title = { Text(g.name) },
            text = {
                Text(if (gone) "This game's backup was removed from the cloud on another device. Put this phone's save back in the cloud?"
                else "The save on this phone and the one in the cloud are different. Which one do you want to keep?\n\n" +
                    "Cloud save from ${g.saved.replace('T', ' ').ifEmpty { "an unknown time" }}.\n\n" +
                    "If you use the cloud save, this phone's is kept under Older copies.")
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    if (!gone) TextButton({ m.answer(g, Keep.CLOUD) }) { Text("Use the cloud save") }
                    TextButton({ m.answer(g, Keep.PHONE) }) { Text(if (gone) "Back it up again" else "Use this phone's save") }
                    TextButton({ m.asking.remove(g) }) { Text("Not now") }
                }
            })
    }

    // ── Sign in ─────────────────────────────────────────────────────────────

    @Composable
    private fun SignIn() {
        var name by remember { mutableStateOf("") }
        var password by remember { mutableStateOf("") }
        var typed by remember { mutableStateOf("") }
        val context = LocalContext.current
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(32.dp))
            Text("SaveScum", fontSize = 36.sp, fontWeight = FontWeight.Bold)
            Text("Sign in with the Steam account you use for SaveScum on your PC.", color = Dim, textAlign = TextAlign.Center)
            Spacer(Modifier.height(28.dp))
            val link = m.link
            val code = m.code
            when {
                link != null -> {
                    Button({
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link))) }
                            .onFailure { m.message = "Steam app not found" to "Scan the code with the Steam app on another phone, or sign in with your password." }
                    }, Modifier.fillMaxWidth()) { Text("Approve in the Steam app") }
                    Spacer(Modifier.height(20.dp))
                    Text("Or scan this with the Steam app on another phone", color = Dim, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(12.dp))
                    Image(remember(link) { qr(link) }, "Sign-in code", Modifier.size(240.dp).clip(RoundedCornerShape(12.dp)))
                    Spacer(Modifier.height(12.dp))
                    Text("Waiting for you to approve it…", color = Dim)
                    TextButton({ m.stopSignIn() }) { Text("Cancel") }
                }
                m.approve -> {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(16.dp))
                    Text("Open the Steam app and approve the sign-in, then come back here.", textAlign = TextAlign.Center)
                    TextButton({ m.stopSignIn() }) { Text("Cancel") }
                }
                code != null -> {
                    Text(if (code.wrong) "That code wasn't right. Try again." else if (code.email) "Enter the code Steam emailed you."
                    else "Enter the Steam Guard code from the Steam app.", textAlign = TextAlign.Center, color = if (code.wrong) Warn else Color.White)
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(typed, { typed = it.uppercase() }, label = { Text("Code") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(12.dp))
                    Button({ code.answer.complete(typed); typed = "" }, Modifier.fillMaxWidth(), enabled = typed.length >= 5) { Text("Continue") }
                    TextButton({ m.stopSignIn() }) { Text("Cancel") }
                }
                else -> {
                    Button({ m.signInByLink() }, Modifier.fillMaxWidth()) { Text("Sign in with the Steam app") }
                    Spacer(Modifier.height(24.dp))
                    Text("Or use your password", color = Dim)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(name, { name = it }, label = { Text("Steam account name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(password, { password = it }, label = { Text("Password") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    Spacer(Modifier.height(12.dp))
                    OutlinedButton({ m.signInByPassword(name.trim(), password); password = "" }, Modifier.fillMaxWidth(),
                        enabled = name.isNotBlank() && password.isNotEmpty()) { Text("Sign in") }
                    Spacer(Modifier.height(12.dp))
                    TextButton({ m.go(Screen.Settings) }) { Text("Use Google Drive, Dropbox or OneDrive instead") }
                    Text("Your password is encrypted and sent only to Steam. It isn't saved. SaveScum isn't made by Valve, and Steam doesn't " +
                        "officially support apps like this.", color = Dim, fontSize = 13.sp, textAlign = TextAlign.Center)
                }
            }
        }
    }

    private fun qr(text: String): ImageBitmap {
        val n = 480
        val bits = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, n, n, mapOf(EncodeHintType.MARGIN to 2))
        val px = IntArray(n * n) { if (bits[it % n, it / n]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
        return Bitmap.createBitmap(px, n, n, Bitmap.Config.ARGB_8888).asImageBitmap()
    }

    // ── Home ────────────────────────────────────────────────────────────────

    @Composable
    private fun Home() {
        var menu by remember { mutableStateOf(false) }
        val games = m.games.filter { m.isHidden(it) == m.showHidden }
        val linked = if (m.showHidden) emptyList() else games.filter { it.link.places.isNotEmpty() }
        val notSetUp = if (m.showHidden) emptyList() else games.filter { it.link.places.isEmpty() }
        val hiddenCount = m.games.count { m.isHidden(it) }
        val entries = remember(games, m.groupBy, m.sort, m.openGroup) { Shelf.arrange(games, m.groupBy, m.sort, m.openGroup) }
        LaunchedEffect(entries.isEmpty()) { if (entries.isEmpty()) m.openGroup = null }
        var sorting by remember { mutableStateOf(false) }
        BackHandler(m.showHidden) { m.showHidden = false }
        BackHandler(m.openGroup != null) { m.openGroup = null }
        LazyVerticalGrid(GridCells.Adaptive(150.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (m.openGroup != null) IconButton({ m.openGroup = null }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                        Text(m.openGroup ?: if (m.showHidden) "Hidden games" else "SaveScum", Modifier.weight(1f), fontSize = 28.sp, fontWeight = FontWeight.Bold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (m.games.isNotEmpty()) IconButton({ m.nextGroup() }) { Icon(Icons.Default.GridView, "Group games", tint = if (m.groupBy.isEmpty()) Color.White else Accent) }
                        IconButton({ m.refresh() }) { Icon(Icons.Default.Refresh, "Check the cloud") }
                        Box {
                            IconButton({ menu = true }) { Icon(Icons.Default.MoreVert, "Menu") }
                            DropdownMenu(menu, { menu = false }) {
                                DropdownMenuItem({ Text("Add a game from this phone") }, { menu = false; startAdd() })
                                if (notSetUp.isNotEmpty()) DropdownMenuItem({ Text("Hide games not set up here (${notSetUp.size})") },
                                    { menu = false; m.hide(notSetUp.map { it.id }) })
                                if (m.showHidden) DropdownMenuItem({ Text("Back to my games") }, { menu = false; m.showHidden = false })
                                else if (hiddenCount > 0) DropdownMenuItem({ Text("Hidden games ($hiddenCount)") }, { menu = false; m.showHidden = true })
                                DropdownMenuItem({ Text("Sort and group") }, { menu = false; sorting = true })
                                DropdownMenuItem({ Text("Settings") }, { menu = false; m.go(Screen.Settings) })
                            }
                        }
                    }
                    if (!canReadFiles) Card(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                        Column(Modifier.padding(16.dp)) {
                            Text("SaveScum needs access to your files", fontWeight = FontWeight.SemiBold)
                            Text("That's how it reads and replaces your games' saves.", color = Dim)
                            Spacer(Modifier.height(10.dp))
                            Button({ askForFiles() }) { Text("Allow access") }
                        }
                    }
                    if (linked.isNotEmpty()) Button({ m.sync(linked.map { it.id }) }, Modifier.fillMaxWidth().padding(top = 8.dp), enabled = canReadFiles) {
                        Icon(Icons.Default.Sync, null); Spacer(Modifier.width(8.dp)); Text("Sync all games")
                    } else if (m.showHidden) Text("These aren't synced. Hold one to put it back.", color = Dim)
                    else if (games.isNotEmpty()) Text("Tap a game to choose where it saves on this phone, or hold it to hide it.", color = Dim)
                }
            }
            items(entries, key = { it.key }) { if (it.name.isEmpty()) Tile(it.games[0]) else GroupTile(it) }
            if (m.games.isNotEmpty() && games.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                Text(if (m.showHidden) "No hidden games." else "All your games are hidden. Open the menu to see them.",
                    Modifier.padding(top = 40.dp).fillMaxWidth(), color = Dim, textAlign = TextAlign.Center)
            }
            if (m.games.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                Text("No games yet. Back up a game with SaveScum on your PC, then check the cloud here.\n\n" + if (m.where == "steam")
                    "The Steam Game to Use must match your PC. It's set to ${m.store.hostName}." else "It looks in your ${Service.label(m.where)}. You can change that in Settings.", Modifier.padding(top = 40.dp).fillMaxWidth(), color = Dim, textAlign = TextAlign.Center)
            }
        }
        AddDialog()
        if (sorting) SortDialog { sorting = false }
        held?.let { HoldDialog(it) }
    }

    private var held by mutableStateOf<Game?>(null)

    @Composable
    private fun HoldDialog(g: Game) {
        val gone = m.isHidden(g)
        AlertDialog({ held = null }, title = { Text(g.name) },
            text = { Text(if (gone) "Put this game back in your list?" else "Hide this game on this phone? It stays on your PC and in the cloud" +
                (if (g.link.places.isEmpty()) "." else ", but this phone stops syncing it.")) },
            confirmButton = { TextButton({ held = null; m.hide(listOf(g.id), !gone) }) { Text(if (gone) "Unhide" else "Hide") } },
            dismissButton = { TextButton({ held = null }) { Text("Cancel") } })
    }

    @Composable
    private fun Tile(g: Game) = Column(Modifier.clip(RoundedCornerShape(14.dp))
        .combinedClickable(onLongClickLabel = "Hide or show", onLongClick = { held = g }) { m.go(Screen.Detail(g.id)) }) {
        Art(g, Modifier.fillMaxWidth().aspectRatio(2 / 3f))
        Text(g.name, Modifier.padding(top = 8.dp, start = 4.dp, end = 4.dp), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(status(g), Modifier.padding(start = 4.dp, bottom = 6.dp), color = if (g.link.places.isEmpty()) Warn else Dim, fontSize = 13.sp, maxLines = 1,
            overflow = TextOverflow.Ellipsis)
    }

    /** Up to four of the games in a group, like a folder on the home screen. */
    @Composable
    private fun GroupTile(e: Shelf.Entry) = Column(Modifier.clip(RoundedCornerShape(14.dp)).clickable { m.openGroup = e.name }) {
        Column(Modifier.fillMaxWidth().aspectRatio(2 / 3f).clip(RoundedCornerShape(14.dp)).background(Color(0xFF2A2848)).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (row in 0..1) Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (n in 0..1) e.games.getOrNull(row * 2 + n).let { g -> if (g != null) Art(g, Modifier.weight(1f).fillMaxHeight(), 11) else Spacer(Modifier.weight(1f)) }
            }
        }
        Text(e.name, Modifier.padding(top = 8.dp, start = 4.dp, end = 4.dp), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("${e.games.size} game${if (e.games.size == 1) "" else "s"}", Modifier.padding(start = 4.dp, bottom = 6.dp), color = Dim, fontSize = 13.sp)
    }

    @Composable
    private fun SortDialog(close: () -> Unit) = AlertDialog(close, { TextButton(close) { Text("Done") } }, title = { Text("Sort and group") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            @Composable fun choice(text: String, on: Boolean, pick: () -> Unit) = Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { pick() },
                verticalAlignment = Alignment.CenterVertically) { RadioButton(on, pick); Text(text) }
            Head("Group by")
            for ((key, label) in Shelf.GROUPS) choice(label, m.groupBy == key) { m.groupWith(key) }
            if (m.groupBy == "mine" && m.games.none { it.group.isNotEmpty() }) Text("Make groups in SaveScum on your PC, and they appear here.", color = Dim, fontSize = 13.sp)
            Head("Sort by")
            for ((key, label) in Shelf.SORTS) choice(label, m.sort == key) { m.sortBy(key) }
        }
    })

    private fun status(g: Game) = when {
        g.link.places.isEmpty() -> "Not set up here"
        g.link.synced == 0L -> "Not synced yet"
        else -> "Synced ${DateUtils.getRelativeTimeSpanString(g.link.synced, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)}"
    }

    @Composable
    private fun Art(g: Game, modifier: Modifier, size: Int = 16) {
        val picture by produceState<ImageBitmap?>(null, g.art) {
            value = g.art?.let { f -> withContext(Dispatchers.IO) { load(f, 500) } }
        }
        Box(modifier.clip(RoundedCornerShape(14.dp)).background(Color(0xFF35315F)), Alignment.Center) {
            picture?.let { Image(it, g.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                ?: Text(g.name, Modifier.padding(if (size < 16) 4.dp else 12.dp), fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, fontSize = size.sp,
                    lineHeight = (size * 1.35f).sp, overflow = TextOverflow.Ellipsis)
        }
    }

    private fun load(f: File, width: Int): ImageBitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        o.inSampleSize = maxOf(1, o.outWidth / width)
        o.inJustDecodeBounds = false
        return BitmapFactory.decodeFile(f.path, o)?.asImageBitmap()
    }

    // ── Adding a game that's only on the phone ──────────────────────────────

    private var adding by mutableStateOf<List<String>?>(null)

    private fun startAdd() {
        if (!canReadFiles) { askForFiles(); return }
        m.go(Screen.Pick("Choose the game's saves", false, null) { adding = it })
    }

    @Composable
    private fun AddDialog() {
        val paths = adding ?: return
        var name by remember { mutableStateOf("") }
        AlertDialog({ adding = null }, title = { Text("What's the game called?") }, text = {
            Column {
                Text("Use the same name as on your PC if it's there too.", color = Dim)
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(name, { name = it }, label = { Text("Game name") }, singleLine = true)
            }
        }, confirmButton = { TextButton({ adding = null; m.addGame(name, paths) }, enabled = name.isNotBlank()) { Text("Add") } },
            dismissButton = { TextButton({ adding = null }) { Text("Cancel") } })
    }

    // ── One game ────────────────────────────────────────────────────────────

    @Composable
    private fun Top(title: String, back: () -> Unit = { m.back() }) = Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        Text(title, fontSize = 21.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }

    @Composable
    private fun Option(icon: ImageVector, title: String, sub: String = "", tint: Color = Color.White, on: Boolean = true, click: (() -> Unit)?) =
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(14.dp)).background(Panel)
            .then(if (click != null && on) Modifier.clickable { click() } else Modifier).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            val shade = if (on) tint else Dim
            Icon(icon, null, tint = shade)
            Spacer(Modifier.width(16.dp))
            Column {
                Text(title, color = shade, fontWeight = FontWeight.Medium)
                if (sub.isNotEmpty()) Text(sub, color = Dim, fontSize = 13.sp)
            }
        }

    @Composable
    private fun Head(text: String) = Text(text, Modifier.padding(top = 18.dp, bottom = 4.dp, start = 4.dp), color = Dim, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)

    @Composable
    private fun Detail(g: Game) = Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        val ready = canReadFiles && g.link.places.isNotEmpty()
        Top(g.name)
        Row {
            Art(g, Modifier.width(120.dp).aspectRatio(2 / 3f))
            Spacer(Modifier.width(16.dp))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(status(g), fontWeight = FontWeight.SemiBold, color = if (g.link.places.isEmpty()) Warn else Color.White)
                Text(if (g.inCloud) "Cloud save: ${Formatter.formatShortFileSize(this@MainActivity, g.cloudSize)}" else "Nothing in the cloud yet", color = Dim)
                if (g.saved.isNotEmpty()) Text("Backed up ${g.saved.replace('T', ' ').take(16)}", color = Dim)
                if (g.hours > 0) Text("Played ${time(g.hours)}", color = Dim)
                if (g.phoneHours > 0) Text("On this phone ${time(g.phoneHours)}", color = Dim)
            }
        }
        Spacer(Modifier.height(14.dp))
        if (!canReadFiles) Option(Icons.Default.Folder, "Allow access to your files", "Needed to reach the game's saves", Warn) { askForFiles() }
        if (g.link.app.isNotEmpty()) Option(Icons.Default.PlayArrow, "Play", "Gets the newest save first, and backs up when you come back here", on = ready) { m.play(g) }
        Option(Icons.Default.Sync, "Sync now", "Only replaces a save that hasn't changed since the last sync, or asks", on = ready) { m.sync(listOf(g.id)) }
        val saves by produceState(false, g) { value = m.sync.hasSaves(g) }
        Option(Icons.Default.CloudUpload, "Upload to cloud", if (ready && !saves) "There's no save on this phone yet" else "Replaces the cloud's save with this phone's",
            on = ready && saves) { m.upload(g) }
        if (g.link.app.isNotEmpty() && !m.canCount) Option(Icons.Default.Timer, "Count playtime",
            "Allow Usage access, so SaveScum can see how long it's on screen", Warn) { askForUsage() }

        Head("Where it saves on this phone")
        val roots = g.roots.ifEmpty { g.link.places.map { it.root } }
        for (root in roots) {
            val place = g.link.places.firstOrNull { it.root == root }
            val single = remember(g) { m.sync.isSingleFile(g.id, root) }
            Option(if (single) Icons.Default.Description else Icons.Default.Folder, if (place == null) "Choose the ${if (single) "file" else "folder"} for \"$root\"" else root,
                place?.path ?: "On your PC this is called \"$root\"", if (place == null) Warn else Color.White) {
                if (!canReadFiles) askForFiles() else m.go(Screen.Pick("Where is \"$root\"?", single, place?.path) { m.setPlace(g.id, root, it.first()) })
            }
        }
        if (g.roots.size > 1 && g.link.places.isNotEmpty()) for (p in g.link.places)
            TextButton({ m.removePlace(g.id, p.root) }) { Text("Stop syncing \"${p.root}\" here", color = Dim) }

        Head("More")
        Option(Icons.Default.Apps, if (g.link.app.isEmpty()) "Choose the app that plays it" else "App: ${appName(g.link.app)}", "Adds a Play button that syncs for you") { m.go(Screen.Apps(g.id)) }
        if (g.link.app.isNotEmpty() && m.canCount) {
            val many = Playtime.hasManyGames(g.link.app) || m.games.count { it.link.app == g.link.app } > 1
            Option(Icons.Default.Timer, "Counting playtime", if (many) "Only when you start it with Play, as this app runs several games" else
                "Whenever it's on screen, however you open it", click = null)
        }
        Option(Icons.Default.History, "Older copies", "Saves that a sync replaced on this phone", on = ready) { m.go(Screen.Copies(g.id)) }
        if (g.link.places.isNotEmpty()) Option(Icons.Default.LinkOff, "Remove from this phone", "Stops syncing it here. No saves are deleted") { m.forget(g.id) }
        if (m.isHidden(g)) Option(Icons.Default.Visibility, "Unhide this game", "Puts it back in your list") { m.hide(listOf(g.id), false); m.back() }
        else Option(Icons.Default.VisibilityOff, "Hide this game", "For games you don't play on this phone. Nothing is deleted") { m.hide(listOf(g.id)); m.back() }
        Spacer(Modifier.height(24.dp))
    }

    private fun time(hours: Double) = (hours * 60).toInt().let { m -> if (m >= 60) "${m / 60}h ${m % 60}m" else "$m min" }

    private fun appName(pkg: String) = runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault("not installed")

    @Composable
    private fun Copies(g: Game) = LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp)) {
        val copies = m.sync.olderCopies(g.name)
        item { Top("Older copies") }
        if (copies.isEmpty()) item { Text("There are none yet. When a sync replaces this phone's save, the old one is kept here. The last five are kept.", color = Dim) }
        items(copies) { c ->
            Option(Icons.Default.History, c.name.removeSuffix(".zip").replace('_', ' ').let { it.take(10) + it.drop(10).replace('-', ':') },
                "Tap to put this save back") { m.restoreCopy(c, g) }
        }
    }

    @Composable
    private fun Apps(id: String) {
        val apps by produceState<List<Pair<String, String>>?>(null) {
            value = withContext(Dispatchers.IO) {
                packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                    .map { it.activityInfo.packageName to it.loadLabel(packageManager).toString() }.distinctBy { it.first }
                    .filter { it.first != packageName }.sortedBy { it.second.lowercase() }
            }
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp)) {
            item { Top("Which app plays it?") }
            if (apps == null) item { Text("Looking…", color = Dim) }
            items(apps.orEmpty()) { (pkg, name) -> Option(Icons.Default.SportsEsports, name, pkg) { m.setApp(id, pkg); m.back() } }
        }
    }

    // ── Settings ────────────────────────────────────────────────────────────

    @Composable
    private fun SettingsPage() = Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        m.changed
        Top("Settings")
        Head("Keep Backups in...")
        Text("Choose the same place as on your PC.", Modifier.padding(start = 4.dp, bottom = 4.dp), color = Dim, fontSize = 13.sp)
        for (key in listOf("steam") + Service.KEYS) {
            val s = if (key == "steam") null else m.sync.service(key)
            val ready = s?.ready ?: (m.store.account != null)
            val used = key == m.where && ready
            Option(if (used) Icons.Default.CheckCircle else Icons.Default.Cloud, Service.label(key),
                if (used) "In use" else if (ready) "Ready. Tap to use it" else if (s == null) "Tap to sign in to Steam" else "Not set up",
                if (used) Accent else Color.White) {
                when {
                    used -> Unit
                    ready -> m.use(key)
                    s == null -> m.go(Screen.SignIn)
                    else -> m.go(Screen.Setup(key))
                }
            }
        }
        Head(Service.label(m.where))
        if (m.where != "steam") ServiceOptions(m.sync.service(m.where))
        else {
            Option(Icons.Default.SportsEsports, "Steam Game to Use", m.store.hostName) { m.go(Screen.Host) }
            if (m.store.account != null) Option(Icons.Default.Logout, "Sign Out of Steam", m.store.account?.name.orEmpty()) { m.signOut() }
        }
        Spacer(Modifier.height(24.dp))
    }

    /** Account, folder and space, once it's signed in. */
    @Composable
    private fun ServiceOptions(s: Service) {
        m.changed
        if (!s.signedIn) {
            Option(Icons.Default.Login, "Sign In to ${s.label}", "Backups can't sync until you do", Warn) { m.go(Screen.Setup(s.key)) }
            return
        }
        LaunchedEffect(s.key, m.changed) { m.space = ""; m.checkSpace(s) { Formatter.formatShortFileSize(this@MainActivity, it) } }
        Option(Icons.Default.AccountCircle, "Account", s.who, click = null)
        Option(Icons.Default.Folder, "Folder", s.folderName.ifEmpty { "Choose the one your PC uses" }, if (s.folder.isEmpty()) Warn else Color.White) { m.go(Screen.Folders(s.key)) }
        if (m.space.isNotEmpty()) Option(Icons.Default.Storage, "Space", m.space, click = null)
        Option(Icons.Default.Logout, "Sign Out of ${s.label}", "Nothing in the cloud is deleted") { m.signOutService(s) }
    }

    @Composable
    private fun Setup(s: Service) {
        m.changed
        val context = LocalContext.current
        val ids = remember(s.key) { mutableStateMapOf<String, String>().apply { s.fields.forEach { put(it.first, m.store.id(it.first)) } } }
        var typed by remember { mutableStateOf("") }
        fun open(url: String) { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }.onFailure { m.message = "No browser found" to "Go to $url" } }
        fun leave() { m.cancelService(); m.back() }
        BackHandler { leave() }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding().padding(horizontal = 16.dp)) {
            Top(s.label) { leave() }
            val step = m.step
            when {
                s.signedIn -> {
                    ServiceOptions(s)
                    Spacer(Modifier.height(12.dp))
                    if (s.key != m.where) Button({ m.use(s.key) }, Modifier.fillMaxWidth(), enabled = s.ready) { Text("Keep Backups in ${s.label}") }
                }
                step?.code != null -> {
                    Text("Enter this code at ${step.url.substringAfter("//")}", color = Dim)
                    Text(step.code, Modifier.padding(vertical = 20.dp).fillMaxWidth(), fontSize = 36.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                    Button({
                        (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(android.content.ClipData.newPlainText("code", step.code))
                        open(step.url)
                    }, Modifier.fillMaxWidth()) { Text("Copy the code and open the page") }
                    Text("Come back here once you've allowed it.", Modifier.padding(top = 12.dp), color = Dim)
                    TextButton({ m.cancelService() }) { Text("Cancel") }
                }
                step != null -> {
                    Text("Allow SaveScum on the page that opens. ${s.label} then shows a code to put in here.", color = Dim)
                    Spacer(Modifier.height(12.dp))
                    Button({ open(step.url) }, Modifier.fillMaxWidth()) { Text("Open the page") }
                    OutlinedTextField(typed, { typed = it }, label = { Text("Code from ${s.label}") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(12.dp))
                    Button({ m.finishService(s as Dropbox, typed) }, Modifier.fillMaxWidth(), enabled = typed.isNotBlank()) { Text("Sign in") }
                    TextButton({ m.cancelService() }) { Text("Cancel") }
                }
                else -> {
                    Text("Use the same ${s.fields[0].second} as on your PC. If this phone has synced with your PC through Steam since you put it in there, it's filled in already.", color = Dim)
                    for ((name, label) in s.fields) OutlinedTextField(ids[name].orEmpty(), { ids[name] = it; m.store.setId(name, it); m.changed++ },
                        label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                    Spacer(Modifier.height(12.dp))
                    Button({ m.startService(s) }, Modifier.fillMaxWidth(), enabled = s.registered) { Text("Sign in to ${s.label}") }
                    Head("How to get one, for free")
                    Text(s.setup, color = Dim)
                    TextButton({ open(s.web) }) { Text("Open ${s.web.split('/')[2]}") }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    @Composable
    private fun Folders(s: Service, inside: String) {
        var problem by remember { mutableStateOf("") }
        var naming by remember { mutableStateOf<String?>(null) }
        val found by produceState<List<Folder>?>(null) { value = try { s.folders(inside) } catch (e: Trouble) { problem = e.message!!; emptyList() } }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp)) {
            item { Top(if (inside == "/") "Choose a folder" else inside.trim('/')) }
            item {
                Text(problem.ifEmpty { "Choose the same folder as on your PC." + if (s.ownFoldersOnly) " Google only shows folders that SaveScum made." else "" },
                    color = if (problem.isEmpty()) Dim else Warn)
            }
            if (found == null) item { Text("Looking…", Modifier.padding(top = 12.dp), color = Dim) }
            else {
                if (inside != "/") item { Option(Icons.Default.Check, "Use this folder", inside.trim('/')) { m.useFolder(s, Folder(inside, inside.trim('/'))) } }
                items(found.orEmpty()) { f -> Option(Icons.Default.Folder, f.name) { if (s.ownFoldersOnly) m.useFolder(s, f) else m.go(Screen.Folders(s.key, f.where)) } }
                item { Option(Icons.Default.CreateNewFolder, "Make a new folder") { naming = "SaveScum" } }
            }
        }
        naming?.let { name ->
            AlertDialog({ naming = null }, title = { Text("New folder") }, text = { OutlinedTextField(name, { naming = it }, label = { Text("Name") }, singleLine = true) },
                confirmButton = { TextButton({ naming = null; m.makeFolder(s, inside, name.filterNot { it in "\\/:*?\"<>|" }.trim()) }, enabled = name.isNotBlank()) { Text("Make it") } },
                dismissButton = { TextButton({ naming = null }) { Text("Cancel") } })
        }
    }

    // ── Steam game to use ───────────────────────────────────────────────────

    @Composable
    private fun Host() {
        var query by remember { mutableStateOf("") }
        var found by remember { mutableStateOf<List<Pair<Int, String>>>(emptyList()) }
        var state by remember { mutableStateOf("") }
        LaunchedEffect(query) {
            found = emptyList()
            state = ""
            if (query.length < 2) return@LaunchedEffect
            delay(500)
            query.toIntOrNull()?.let { found = listOf(it to "Steam game $it") }
            try {
                found = found + Steam.searchGames(query)
                if (found.isEmpty()) state = "Nothing found"
            } catch (e: Trouble) { state = e.message!! }
        }
        LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = PaddingValues(horizontal = 16.dp)) {
            item { Top("Steam Game to Use") }
            item {
                Text("Pick the same game as in SaveScum's settings on your PC. It's set to ${m.store.hostName}.", color = Dim)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(query, { query = it }, label = { Text("Search by name, or enter its Steam number") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                if (state.isNotEmpty()) Text(state, color = Dim)
            }
            items(found) { (app, name) -> Option(Icons.Default.Cloud, name, "Steam number $app") { m.setHost(app, name) } }
        }
    }

    // ── File picker ─────────────────────────────────────────────────────────

    @Composable
    private fun Picker(s: Screen.Pick) {
        val top = Environment.getExternalStorageDirectory()
        val places = remember {
            listOf("Internal storage" to top) + (File("/storage").listFiles().orEmpty()
                .filter { it.name !in setOf("emulated", "self") && it.canRead() }.map { "SD card ${it.name}" to it })
        }
        var dir by remember { mutableStateOf(s.start?.let { File(it) }?.let { if (it.isDirectory) it else it.parentFile }?.takeIf { it.canRead() }
            ?: if (places.size == 1) top else null) }
        val ticked = remember { mutableStateListOf<File>() }
        var naming by remember { mutableStateOf(false) }
        fun finish(files: List<File>) { m.back(); s.done(files.map { it.path }) }
        fun up() {
            val d = dir
            if (d == null || (places.size == 1 && d == top)) m.back()
            else dir = if (places.any { it.second == d }) null else d.parentFile
        }
        BackHandler { up() }
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Top(s.title) { up() } }
                IconButton({ m.back() }) { Icon(Icons.Default.Close, "Cancel") }
            }
            Text(dir?.path ?: "Choose where to look", color = Dim, fontSize = 13.sp)
            Spacer(Modifier.height(6.dp))
            val list by produceState<List<File>?>(null, dir) {
                value = null
                val d = dir
                value = withContext(Dispatchers.IO) { d?.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })) }
            }
            val locked = dir?.path?.startsWith("${top.path}/Android/data") == true || dir?.path?.startsWith("${top.path}/Android/obb") == true
            LazyColumn(Modifier.weight(1f)) {
                if (dir == null) items(places) { (name, f) -> Option(Icons.Default.Storage, name) { dir = f } }
                else {
                    if (locked) item {
                        Text("Android doesn't let apps look in here. This game's APK would need changing to save somewhere else, such as a folder in internal storage.",
                            Modifier.padding(8.dp), color = Warn)
                    }
                    items(list.orEmpty(), key = { it.path }) { f ->
                        if (f.isDirectory) Option(Icons.Default.Folder, f.name) { dir = f }
                        else Option(if (f in ticked) Icons.Default.CheckCircle else Icons.Default.Description, f.name,
                            Formatter.formatShortFileSize(this@MainActivity, f.length()), if (f in ticked) Accent else Color.White) {
                            when {
                                s.single -> finish(listOf(f))
                                s.start != null || m.stack.size > 2 -> Unit      // matching a folder from the PC
                                f in ticked -> ticked.remove(f)
                                else -> ticked.add(f)
                            }
                        }
                    }
                }
            }
            val d = dir
            if (d != null && !locked) Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton({ naming = true }) { Icon(Icons.Default.CreateNewFolder, "New folder") }
                Button({ if (ticked.isNotEmpty()) finish(ticked.toList()) else finish(listOf(d)) }, Modifier.weight(1f), enabled = ticked.isNotEmpty() || d != top) {
                    Text(if (ticked.isNotEmpty()) "Use ${ticked.size} file${if (ticked.size == 1) "" else "s"}" else if (s.single) "Save it in this folder" else "Use this folder")
                }
            }
        }
        if (naming) {
            var name by remember { mutableStateOf("") }
            AlertDialog({ naming = false }, title = { Text("New folder") }, text = { OutlinedTextField(name, { name = it }, singleLine = true) },
                confirmButton = { TextButton({
                    val f = File(dir, name.trim())
                    naming = false
                    if (f.mkdir()) dir = f else m.message = "New folder" to "Android didn't allow a folder with that name here."
                }, enabled = name.isNotBlank() && '/' !in name) { Text("Create") } },
                dismissButton = { TextButton({ naming = false }) { Text("Cancel") } })
        }
    }
}
