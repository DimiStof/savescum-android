package com.savescum.android

import android.content.Intent
import android.os.Environment
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File

private const val MAIN = "%WinMyDocuments%JustCause/Saves/JCSaves/cloudsave.dat"

/** A cloud kept in a folder. */
private class FakeCloud(private val dir: File) : Cloud {
    var uploads = 0
    var beforeUpload: () -> Unit = {}
    var slow = 0L
    var last = emptySet<String>()
    val downloads = mutableListOf<String>()
    val main = File(dir, "0")
    val files = linkedMapOf(MAIN to main)
    override suspend fun list(account: Account, app: Int) =
        files.map { (n, f) -> CloudFile(n, Backup.sha1(f), 0, f.length().toInt()) }.also { beforeUpload() }
    override suspend fun download(account: Account, app: Int, file: CloudFile, to: File) { kotlinx.coroutines.delay(slow); downloads += file.name; files[file.name]!!.copyTo(to, true) }
    override suspend fun upload(account: Account, app: Int, files: Map<String, File>) {
        uploads++
        last = files.keys.toSet()
        for ((n, f) in files) f.copyTo(this.files.getOrPut(n) { File(dir, "${this.files.size}") }, true)
    }
}

@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class PhoneTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext
    private val ui = UiDevice.getInstance(inst)
    private val phone = File(Environment.getExternalStorageDirectory(), "A Test Game")

    @Before fun clean() {
        ui.executeShellCommand("appops set ${app.packageName} MANAGE_EXTERNAL_STORAGE allow")
        app.filesDir.listFiles()?.forEach { it.deleteRecursively() }
        phone.deleteRecursively()
    }

    /** Copies a backup made by the PC program to wherever [to] puts each file. */
    private fun pc(to: (String) -> File) {
        fun res(n: String) = javaClass.getResourceAsStream("/from_pc/$n")!!.use { it.readBytes() }
        for (n in res("list.txt").decodeToString().trim().lines()) to(n).writeBytes(res(n))
    }

    @Test fun a_wholeSync() = runBlocking {
        val cloud = FakeCloud(File(app.cacheDir, "fake").apply { deleteRecursively(); mkdirs() })
        pc { n -> if (n == "cloudsave.dat") cloud.main else File(cloud.main.parentFile, n).also { cloud.files[MAIN.replace("cloudsave.dat", n)] = it } }
        val store = Store(app)
        store.account = Account("someone", "secret-token")
        assertEquals(Account("someone", "secret-token"), Store(app).account)
        assertFalse(File(app.filesDir, "state.json").readText().contains("secret-token"))
        val sync = Sync(app, store, cloud)
        sync.refresh {}
        assertEquals(listOf("Moon: Harbour", "Two"), sync.games().map { it.name })
        store.setLink("g1", Link(listOf(Place("Saves", File(phone, "s").path), Place("one.sav", File(phone, "one.sav").path))))
        store.setLink("g2", Link(listOf(Place("Two", File(phone, "two").path))))
        suspend fun go(vararg c: Pair<String, Keep>) = sync.sync(listOf("g1", "g2"), mapOf(*c)) {}

        assertEquals(2, go().downloaded.size)
        assertTrue(File(phone, "s/sub/b.sav").isFile && File(phone, "one.sav").isFile && File(phone, "two/x").isFile)
        assertEquals(2, go().same.size)
        assertEquals(0, cloud.uploads)

        File(phone, "s/a.sav").writeText("phone 1")
        assertEquals(listOf("Moon: Harbour"), go().uploaded)
        assertEquals(1, cloud.uploads)
        val z = Backup(cloud.main)
        assertEquals(listOf("Saves", "Saves~2", "one.sav"), z.roots("g1"))
        assertEquals(2, go().same.size)

        // Only what changed is sent, and only what's missing is fetched
        java.io.RandomAccessFile(File(phone, "two/big"), "rw").use { it.seek(60_000); it.write(7); it.write(8) }
        assertEquals(listOf("Two"), go().uploaded)
        assertEquals("${cloud.last}", 3, cloud.last.size)       // the new piece, the index, and the old piece emptied
        assertTrue(cloud.files.values.any { it.readText() == "unused" })
        val big = File(phone, "two/big").readBytes()
        java.io.RandomAccessFile(File(phone, "two/big"), "rw").use { it.seek(150_000); it.write(1); it.write(2) }
        cloud.downloads.clear()
        assertEquals(listOf("Two"), go("g2" to Keep.CLOUD).downloaded)
        assertEquals("${cloud.downloads}", 1, cloud.downloads.count { "_p" in it })
        assertArrayEquals(big, File(phone, "two/big").readBytes())

        // Skipping leaves the save here alone
        File(phone, "two/x").writeText("keep me")
        cloud.slow = 1500
        val job = launch(kotlinx.coroutines.Dispatchers.Default) { go("g2" to Keep.CLOUD) }
        kotlinx.coroutines.delay(800)
        job.cancel(); job.join()
        cloud.slow = 0
        assertEquals("keep me", File(phone, "two/x").readText())
        assertTrue(phone.walk().none { it.name.endsWith(".savescum") })
        assertEquals(listOf("Two"), go("g2" to Keep.CLOUD).downloaded)

        // Changed on both sides
        fun otherDevice(text: String) {
            val f = File(app.cacheDir, "other").apply { writeText(text) }
            val work = File(app.cacheDir, "otherwork").apply { deleteRecursively(); mkdirs() }
            val c = Backup(cloud.main).Change(work)
            c.put("g2", "Two", listOf("Two"), mapOf("Two/x" to f), mapOf("Two/x" to Backup.sha1(f)), "2027-01-01T00:00:00")
            val next = File(app.cacheDir, "next")
            for ((n, p) in c.save(next)) p.copyTo(cloud.files.getOrPut(Rules.piece(MAIN, n)) { File(cloud.main.parentFile, "o$n") }, true)
            next.copyTo(cloud.main, true)
        }
        otherDevice("pc 1")
        File(phone, "two/x").writeText("phone 2")
        assertEquals(listOf("Two"), go().ask.map { it.name })
        assertEquals("phone 2", File(phone, "two/x").readText())
        assertEquals(listOf("Two"), go("g2" to Keep.CLOUD).downloaded)
        assertEquals("pc 1", File(phone, "two/x").readText())
        val copy = sync.olderCopies("Two").first()
        sync.restoreCopy(copy, sync.games().first { it.id == "g2" })
        assertEquals("phone 2", File(phone, "two/x").readText())

        // Another device uploads while this one is working
        var calls = 0
        cloud.beforeUpload = { if (++calls == 1) otherDevice("pc 2") }
        val before = cloud.uploads
        val e = runCatching { go() }.exceptionOrNull()
        assertTrue("$e", e is Trouble)
        assertEquals(before, cloud.uploads)
        cloud.beforeUpload = {}

        // Moves off the old default once, and only once
        assertEquals(1110960, store.hostApp)
        File(app.filesDir, "state.json").let { f -> f.writeText(f.readText().replace("\"leftJustCause\":true", "\"host\":6880")) }
        assertEquals("Cosmoteer Demo", Store(app).hostName)
        Store(app).hostApp = 6880
        assertEquals(6880, Store(app).hostApp)

        // A missing save folder never wipes the backup
        phone.deleteRecursively()
        assertEquals(2, go().downloaded.size)
        assertEquals("pc 2", File(phone, "two/x").readText())

        store.keyring("google").login = org.json.JSONObject().put("refresh", "secret-token")
        assertEquals("secret-token", Store(app).keyring("google").login.getString("refresh"))
        assertTrue("secret-token" !in File(app.filesDir, "state.json").readText())
        store.keyring("google").login = org.json.JSONObject()
        assertTrue(!Store(app).keyring("google").login.has("refresh"))

        // Uploading this phone's save
        assertEquals(Sync.Compare.SAME, sync.compare("g2") {})
        File(phone, "two/x").writeText("phone 9")
        assertEquals(Sync.Compare.SAFE, sync.compare("g2") {})
        otherDevice("pc 9")
        assertEquals(Sync.Compare.CLOUD_CHANGED, sync.compare("g2") {})
        assertEquals(listOf("Two"), go("g2" to Keep.PHONE).uploaded)
        assertEquals(Sync.Compare.SAME, sync.compare("g2") {})
        store.setLink("none", Link(listOf(Place("Nope", File(phone, "nope").path)), name = "None"))
        assertEquals(Sync.Compare.NOTHING_HERE, sync.compare("none") {})
        store.setLink("none", null)

        // Playtime joins the PC's, and uploads without a save changing
        fun library(edit: (org.json.JSONObject) -> Unit = {}): org.json.JSONObject {
            val f = cloud.files.getOrPut(MAIN.replace("cloudsave", "cloudlibrary")) { File(cloud.main.parentFile, "lib") }
            val json = if (f.exists()) java.util.zip.ZipFile(f).use { z -> org.json.JSONObject(z.getInputStream(z.getEntry("library.json")).readBytes().decodeToString()) }
                else org.json.JSONObject("""{"games":[{"id":"g1","name":"Moon: Harbour","hidden":true,"playtimes":{"PC":3600},"last_played":""},{"id":"g2","name":"Two","playtimes":{"PC":60}}]}""")
            edit(json)
            java.util.zip.ZipOutputStream(f.outputStream()).use { it.putNextEntry(java.util.zip.ZipEntry("library.json")); it.write(json.toString().toByteArray()) }
            return json
        }
        library()
        val time = Playtime(app)
        val uploads = cloud.uploads
        sync.refresh {}
        assertEquals(uploads, cloud.uploads)
        assertTrue(sync.games().first { it.id == "g1" }.hiddenOnPc && !sync.games().first { it.id == "g2" }.hiddenOnPc)
        File(app.filesDir, "playtime.json").let { f -> f.writeText(org.json.JSONObject(f.readText()).apply {
            getJSONObject("games").put("g1", org.json.JSONObject().put("ms", 1_800_000).put("last", System.currentTimeMillis())) }.toString()) }
        assertEquals(1.5, sync.games().first { it.id == "g1" }.hours, 0.001)
        assertEquals(2, go().same.size)
        assertEquals(uploads + 1, cloud.uploads)
        val entry = library().getJSONArray("games").getJSONObject(0)
        assertEquals(1800, entry.getJSONObject("playtimes").getInt(time.device))
        assertEquals(3600, entry.getJSONObject("playtimes").getInt("PC"))
        assertTrue(entry.getString("last_played").startsWith("20"))
        sync.refresh {}
        assertEquals(uploads + 1, cloud.uploads)
        cloud.files.remove(MAIN.replace("cloudsave", "cloudlibrary"))

        File(phone, "new").mkdirs(); File(phone, "new/n.sav").writeText("n")
        val id = sync.addGame("Brand New", listOf(File(phone, "new").path))
        assertEquals(listOf("Brand New"), sync.sync(listOf(id)) {}.uploaded)
        assertEquals(setOf("g1", "g2", id), Backup(cloud.main).gameIds)
    }

    /** Saved for looking at in the build's log. */
    private fun shot(name: String) {
        Thread.sleep(1500)
        ui.executeShellCommand("mkdir -p /data/local/tmp/shots")
        ui.executeShellCommand("screencap -p /data/local/tmp/shots/$name.png")
    }

    private fun open() {
        app.startActivity(app.packageManager.getLaunchIntentForPackage(app.packageName)!!
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    }
    private fun see(text: String, ms: Long = 30000) {
        val end = System.currentTimeMillis() + ms
        while (ui.wait(Until.findObject(By.textContains(text)), 2000) == null) {
            // The virtual phone's own programs can stall and cover the app
            ui.findObject(By.res("android:id/aerr_wait"))?.click()
            if (System.currentTimeMillis() > end) {
                shot("failed")
                fail("\"$text\" isn't on screen")
            }
        }
    }
    private fun tap(text: String) {
        see(text)
        for (i in 1..10) {      // the screen can redraw between finding something and tapping it
            val done = runCatching { ui.findObject(By.textContains(text))!!.click() }.isSuccess
            ui.waitForIdle()
            if (done) return
            Thread.sleep(500)
        }
        fail("Couldn't tap \"$text\"")
    }

    @Test fun b_steamAnswers() {
        open()
        tap("Sign in with the Steam app")
        see("Approve in the Steam app", 60000)
        Log.i("SaveScumTest", "Steam gave a sign-in link")
        tap("Cancel")
        see("Or use your password")
        shot("1signin")
    }

    /** Real time on screen, from Android's own history. */
    @Test fun b_playtime() {
        ui.executeShellCommand("appops set ${app.packageName} GET_USAGE_STATS allow")
        val time = Playtime(app)
        val deskClock = "com.android.settings"
        assertTrue(time.allowed)
        time.count(mapOf("a" to deskClock))
        assertEquals(0, time.seconds("a"))
        ui.pressHome(); Thread.sleep(1500)
        ui.executeShellCommand("am start -W -a android.settings.SETTINGS")
        Thread.sleep(8000)
        ui.pressHome(); Thread.sleep(6000)
        time.count(mapOf("a" to deskClock))
        assertTrue("${time.seconds("a")}", time.seconds("a") in 6..12)
        val first = time.seconds("a")
        time.count(mapOf("a" to deskClock))
        assertEquals(first, time.seconds("a"))
        // Two games in one app: only the one that was started counts
        time.count(mapOf("a" to deskClock, "b" to deskClock))
        time.started("b")
        ui.executeShellCommand("am start -W -a android.settings.SETTINGS")
        Thread.sleep(6000)
        ui.pressHome(); Thread.sleep(3000)
        time.ended()
        time.count(mapOf("a" to deskClock, "b" to deskClock))
        assertEquals(first, time.seconds("a"))
        assertTrue("${time.seconds("b")}", time.seconds("b") in 4..10)
    }

    @Test fun c_screens() {
        val cloud = File(app.filesDir, "cloud").apply { mkdirs() }
        pc { n -> File(cloud, if (n == "cloudsave.dat") "saves.index" else n) }
        File(phone, "saves").mkdirs()
        File(phone, "saves/a.sav").writeText("x")
        // A made-up token, so Steam is out of reach: keep the phone offline for this one
        ui.executeShellCommand("appops set ${app.packageName} GET_USAGE_STATS default")
        ui.executeShellCommand("svc wifi disable"); ui.executeShellCommand("svc data disable")
        try {
            Thread.sleep(3000)
            Store(app).account = Account("someone", "not-real")
            open()
            see("OK", 90000); tap("OK")
            see("Not set up here")
            shot("2home")
            tap("Moon: Harbour")
            see("Where it saves on this phone")
            shot("3game")
            tap("Choose the folder for \"Saves\"")
            tap("A Test Game"); tap("saves"); see("a.sav")
            shot("4picker")
            tap("Use this folder")
            see("${phone.path}/saves")
            shot("5linked")
            see("Upload to cloud")
            ui.swipe(500, 1900, 500, 700, 20)
            tap("Choose the app that plays it")
            see("Which app plays it?"); see("com.")
            tap("com.android.camera2")
            shot("9playtime")
            tap("Count playtime"); see("Allow Usage access"); tap("OK")
            see("Usage access"); shot("9usage")
            ui.pressBack()
            see("Upload to cloud")
            ui.swipe(500, 1900, 500, 700, 20)
            tap("App: ")
            ui.pressBack(); see("Where it saves on this phone")
            ui.pressBack(); see("Sync all games"); see("Not synced yet")
            assertEquals(listOf(Place("Saves", "${phone.path}/saves")), Store(app).link("g1").places)

            // Hiding: hold a game, then find it again
            ui.findObject(By.text("Two").clazz("android.widget.TextView")).longClick()
            see("Hide this game on this phone?")
            shot("6hide")
            ui.findObject(By.text("Hide")).click()
            assertTrue("Two is still listed", ui.wait(Until.gone(By.text("Two")), 15000))
            assertEquals(setOf("g2"), Store(app).hidden)
            ui.wait(Until.findObject(By.desc("Menu")), 5000).click()
            shot("7menu")
            tap("Hidden games (1)")
            see("These aren't synced"); see("Two")
            shot("8hidden")
            tap("Two"); see("Where it saves")
            ui.swipe(500, 1900, 500, 500, 20)
            tap("Unhide this game")
            see("Moon: Harbour"); see("Two")
            assertEquals(emptySet<String>(), Store(app).hidden)
            ui.wait(Until.findObject(By.desc("Menu")), 5000).click()
            tap("Hide games not set up here (1)")
            assertTrue("Two is still listed", ui.wait(Until.gone(By.text("Two")), 15000))
            assertEquals(setOf("g2"), Store(app).hidden)

            // Sorting and grouping
            ui.wait(Until.findObject(By.desc("Group games")), 5000).click()
            see("Grouped by console")
            ui.wait(Until.findObject(By.desc("Menu")), 5000).click()
            tap("Sort and group"); see("Release year"); tap("Last played")
            shot("sort1")
            tap("Done"); see("1 game"); see("Android")
            assertEquals("played" to "console", Store(app).sort to Store(app).groupBy)
            shot("sort2")
            tap("Android"); see("Moon: Harbour")
            ui.pressBack(); see("1 game")
            ui.wait(Until.findObject(By.desc("Group games")), 5000).click()
            see("Moon: Harbour")

            // Settings, and setting up another service
            ui.wait(Until.findObject(By.desc("Menu")), 5000).click()
            tap("Settings"); see("Keep backups in"); see("Steam game to use"); see("OneDrive")
            shot("settings1")
            tap("Google Drive"); see("Client secret"); see("How to get one, for free")
            shot("settings2")
            for (f in ui.findObjects(By.clazz("android.widget.EditText"))) f.text = "made-up"
            Thread.sleep(800)
            assertEquals("made-up", Store(app).id("google_secret"))
            tap("Sign in to Google Drive")
            see("Couldn't reach Google Drive", 60000)
            shot("settings3")
            tap("OK"); ui.pressBack(); see("Keep backups in")
            tap("Steam game to use"); see("Search by name")
        } finally {
            ui.executeShellCommand("svc wifi enable"); ui.executeShellCommand("svc data enable")
        }
    }
}
