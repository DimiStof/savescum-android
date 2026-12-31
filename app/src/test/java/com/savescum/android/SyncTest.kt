package com.savescum.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SyncTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun fromPc() = tmp.newFile().also { out ->
        javaClass.getResourceAsStream("/from_pc.dat")!!.use { i -> out.outputStream().use { i.copyTo(it) } }
    }

    @Test fun readsPcBackup() {
        val z = SaveZip(fromPc())
        assertEquals(setOf("g1", "g2"), z.gameIds)
        assertEquals(listOf("Saves", "Saves~2", "one.sav"), z.roots("g1"))
        assertEquals("Moon: Harbour", z.manifest.getJSONObject("g1").getString("name"))
        assertTrue(z.isSingleFile("g1", "one.sav"))
        assertEquals(4, z.hashes("g1", z.roots("g1")).size)
        assertEquals(setOf("one.sav"), z.hashes("g1", listOf("one.sav")).keys)
    }

    @Test fun roundTripKeepsOthers() {
        val pc = fromPc()
        val z = SaveZip(pc)
        val dir = tmp.newFolder("phone", "saves")
        val places = listOf(Place("Saves", dir.path))
        z.items("g1").forEach { i -> Rules.target(places, i.name.substringAfter('/'))?.let { z.extract(i, it) } }
        assertEquals(z.hashes("g1", listOf("Saves")), Rules.localFiles(places).mapValues { SaveZip.sha1(it.value) })
        File(dir, "deep/é b.sav").apply { parentFile!!.mkdirs(); writeText("from phone") }
        File(dir, "a.sav").delete()

        val out = File(System.getProperty("user.dir"), "build/from_phone.dat").apply { parentFile!!.mkdirs() }
        z.writeWith(out, "g1", "Moon: Harbour", listOf("Saves"), Rules.localFiles(places), "2026-12-31T21:00:00")
        val n = SaveZip(out)
        assertEquals(z.hashes("g2", z.roots("g2")), n.hashes("g2", n.roots("g2")))
        assertEquals(z.hashes("g1", listOf("Saves~2", "one.sav")), n.hashes("g1", listOf("Saves~2", "one.sav")))
        assertEquals(z.roots("g1"), n.roots("g1"))
        assertTrue("Saves/deep/é b.sav" in n.hashes("g1", listOf("Saves")))
        assertTrue("Saves/a.sav" !in n.hashes("g1", listOf("Saves")))
    }

    @Test fun decides() {
        fun d(p: String, c: String, lp: String?, lc: String?) = Rules.decide(p, c, lp, lc)
        assertEquals(Move.NOTHING, d("", "", null, null))
        assertEquals(Move.SAME, d("a", "a", null, null))
        assertEquals(Move.DOWNLOAD, d("", "a", null, null))
        assertEquals(Move.UPLOAD, d("a", "", null, null))
        assertEquals(Move.ASK, d("a", "b", null, null))
        assertEquals(Move.DOWNLOAD, d("a", "b", "a", "a"))
        assertEquals(Move.UPLOAD, d("b", "a", "a", "a"))
        assertEquals(Move.ASK, d("b", "c", "a", "a"))
        assertEquals(Move.ASK, d("a", "", "a", "a"))           // wiped elsewhere
        assertEquals(Move.SAME, d("a+", "a", "a+", "a"))       // extra files on the phone stay put
    }

    @Test fun followsTicks() {
        val t = mapOf("s" to mapOf("ps3" to false, "ps3/home/savedata" to true, "ps2/a.txt" to false))
        fun on(p: String) = Rules.ticked(t, p)
        assertTrue(on("s/ps2/card") && on("s/new") && on("other/ps3/x") && on("s/ps3/home/savedata/A/S"))
        assertTrue(!on("s/ps3/game/x") && !on("s/ps3") && !on("s/ps2/a.txt") && !on("s/ps3/home/savedata2"))
        assertTrue(!Rules.ticked(mapOf("s" to mapOf("" to false, "b" to true)), "s/a") && Rules.ticked(mapOf("s" to mapOf("" to false, "b" to true)), "s/b/c"))
        val dir = tmp.newFolder("s")
        listOf("ps3/game/x", "ps3/home/savedata/y", "ps2/card").forEach { File(dir, it).apply { parentFile!!.mkdirs(); writeText("1") } }
        assertEquals(setOf("s/ps3/home/savedata/y", "s/ps2/card"), Rules.localFiles(listOf(Place("s", dir.path)), t).keys)
    }

    @Test fun names() {
        val n = "%WinMyDocuments%JustCause/Saves/JCSaves/cloudsave.dat"
        assertEquals("%WinMyDocuments%JustCause/Saves/JCSaves/cloudlibrary.dat", Rules.companion(n, "library"))
        assertEquals("%X%a/savescum_images.sav", Rules.companion("%X%a/savescum.sav", "images"))
        assertEquals("%X%savescum_library.ship.png", Rules.companion("%X%savescum.ship.png", "library"))
        assertNull(Rules.saveFile("%X%a/savescum_images.sav"))
        assertNull(Rules.saveFile("%X%a/mycloudsave.dat"))
        assertEquals(listOf("s", "s~2"), Rules.rootNames(listOf("/a/s", "/b/s")).map { it.root })
        assertNull(Rules.target(listOf(Place("s", "/a")), "s/../../x"))
        assertNull(Rules.target(listOf(Place("s", "/a")), "other/x"))
    }
}
