package com.savescum.android

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.random.Random

/** The phone's side of Google Drive, Dropbox and OneDrive, against the same stand-ins the PC program is tested with. */
class CloudsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val here = File(System.getProperty("user.dir")!!)
    private val server = ProcessBuilder("python3", "serve.py", File(here, "src/test/resources/from_pc").path)
        .directory(File(here, "src/test/fake")).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    private val port = server.inputStream.bufferedReader().readLine().trim().toInt()
    private val http = OkHttpClient.Builder().addInterceptor { c ->
        val r = c.request()
        val url = "http://127.0.0.1:$port".toHttpUrl()
        val (path, query) = r.url.encodedPath to r.url.encodedQuery
        c.proceed(r.newBuilder().url(url.newBuilder().encodedPath(path).encodedQuery(query).build()).header("X-Host", r.url.host).build())
    }.build()

    @After fun stop() { server.destroy() }

    private fun control(what: String) = http.newCall(Request.Builder().url("http://control/$what").build()).execute().use { it.body.string() }

    private class Keys(var bad: Boolean = false) : Keyring {
        override fun id(name: String) = if (bad) "bad" else if (name == "google_secret") "sec" else "id"
        override var login = JSONObject()
    }

    private fun trouble(block: suspend () -> Unit): String = runBlocking {
        try { block(); fail("no trouble"); "" } catch (e: Trouble) { e.message!! }
    }

    @Test fun checksums() {
        val one = Service.of("onedrive", Keys(), http)
        val f = tmp.newFile()
        f.writeText("J"); assertEquals("SgAAAAAAAAAAAAAAAQAAAAAAAAA=", one.digest(f))
        f.writeText(""); assertEquals("AAAAAAAAAAAAAAAAAAAAAAAAAAA=", one.digest(f))
    }

    @Test fun everyService() = runBlocking {
        for (key in Service.KEYS) {
            control("reset")
            val keys = Keys(true)
            var s = Service.of(key, keys, http)
            if (key != "dropbox") assertTrue(trouble { s.begin() }.contains("didn't accept the"))
            keys.bad = false
            assertFalse(s.signedIn)
            val step = s.begin()
            if (s is Dropbox) {
                assertTrue(step.code == null && "code_challenge=" in step.url)
                assertTrue(trouble { (s as Dropbox).finish("nope") }.contains("didn't accept that code"))
                (s as Dropbox).finish(" CODE ")
            } else { assertEquals("ABC-DEF", step.code); s.wait(step) }
            assertEquals("me@x", s.who)
            assertEquals(emptyList<Folder>(), s.folders("/"))
            var f = s.newFolder("/", "My Saves")
            assertEquals(listOf("My Saves"), s.folders("/").map { it.name })
            if (!s.ownFoldersOnly) { f = s.newFolder(f.where, "Déep er"); assertEquals(f.where, s.folders("/My Saves").single().where) }
            s.useFolder(f)
            assertTrue(s.ready)

            // A backup the PC made, read by the phone
            val id = org.json.JSONArray(control("list")).let { a -> (0 until a.length()).map { a.getJSONArray(it) } }.last().getString(0)
            control("load/$id")
            s = Service.of(key, keys, http)          // as after a restart
            control("expire"); control("busy")
            val me = Account(key, "")
            val files = s.list(me, 0)
            assertEquals(7, files.size)
            for (c in files) {
                val to = File(tmp.root, "$key-${c.name}")
                s.download(me, 0, c, to)
                assertTrue(s.same(to, c))
                assertEquals(Backup.sha1(javaClass.getResourceAsStream("/from_pc/${c.name}")!!), Backup.sha1(to))
            }
            val index = files.first { Rules.saveFile(it.name) != null }
            assertEquals(setOf("g1", "g2"), Backup(File(tmp.root, "$key-${index.name}")).gameIds)

            // Replacing one file and adding others, one of them over the size for a single Dropbox upload
            if (s is Dropbox) { s.big = 1_000_000; s.partSize = 700_000 }
            val large = tmp.newFile().apply { writeBytes(Random(1).nextBytes(2_500_000)) }
            val small = tmp.newFile().apply { writeText("unused") }
            s.upload(me, 0, linkedMapOf("cloudsave_p0009.dat" to large, "cloudsave_p0001.dat" to small, "cloudlibrary.dat" to large))
            val after = s.list(me, 0).associateBy { it.name }
            assertEquals(9, after.size)
            assertTrue(s.same(large, after.getValue("cloudsave_p0009.dat")) && s.same(small, after.getValue("cloudsave_p0001.dat")))
            assertEquals(6, after.getValue("cloudsave_p0001.dat").size)
            val (used, all) = s.space()
            assertTrue(used > 5_000_000 && all == 1_000_000_000L)
            s.useFolder(Folder(if (key == "google") "gone" else "/Gone", "Gone"))
            assertTrue(trouble { s.list(me, 0) }.contains("Gone isn't in your"))
            keys.login.put("refresh", "old").put("until", 0)
            assertTrue(trouble { s.list(me, 0) }.contains("signed this phone out"))
            s.signOut()
            assertFalse(s.signedIn)
        }
    }
}
