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

    /** A backup made by the PC program, with its pieces cut small. */
    private fun fromPc() = tmp.newFolder().also { dir ->
        for (n in javaClass.getResource("/from_pc/list.txt")!!.readText().trim().lines())
            File(dir, n).writeBytes(javaClass.getResource("/from_pc/$n")!!.readBytes())
    }
    private fun read(dir: File, b: Backup, i: Backup.Item) = i.parts.fold(ByteArray(0)) { all, p ->
        all + Backup.unpack(File(dir, "cloudsave_p%04d.dat".format(b.number(p.piece))), p.piece).copyOfRange(p.from, p.from + p.length)
    }

    @Test fun readsPcBackup() {
        val dir = fromPc()
        val b = Backup(File(dir, "cloudsave.dat"))
        assertEquals(setOf("g1", "g2"), b.gameIds)
        assertEquals(listOf("Saves", "Saves~2", "one.sav"), b.roots("g1"))
        assertEquals("Moon: Harbour", b.name("g1"))
        assertTrue(b.isSingleFile("g1", "one.sav") && !b.isSingleFile("g1", "Saves"))
        assertEquals(setOf("one.sav"), b.hashes("g1", listOf("one.sav")).keys)
        for (g in b.gameIds) for (i in b.items(g)) assertEquals(i.path, i.sha, Backup.sha1(read(dir, b, i).inputStream()))
        assertTrue(b.items("g2").any { it.parts.size > 2 })
    }

    @Test fun changesOnlyWhatChanged() {
        val dir = fromPc()
        val b = Backup(File(dir, "cloudsave.dat"))
        // The phone has g2, with one spot of its large file changed and a new file
        val phone = tmp.newFolder("Two")
        for (i in b.items("g2")) File(phone, i.path.substringAfter('/')).apply { parentFile!!.mkdirs(); writeBytes(read(dir, b, i)) }
        val files = { Rules.localFiles(listOf(Place("Two", phone.path))) }
        val hashes = { files().mapValues { Backup.sha1(it.value) } }
        assertEquals(b.hashes("g2", listOf("Two")), hashes())
        assertTrue(b.Change(tmp.newFolder()).run { put("g2", "Two", listOf("Two"), files(), hashes(), "x"); save(tmp.newFile()) }.isEmpty())

        java.io.RandomAccessFile(File(phone, "big"), "rw").use { it.seek(60_000); it.write(7); it.write(8) }
        File(phone, "deep/é b.sav").apply { parentFile!!.mkdirs(); writeText("from phone") }
        val out = File(System.getProperty("user.dir"), "build/from_phone").apply { deleteRecursively(); mkdirs() }
        dir.listFiles()!!.forEach { it.copyTo(File(out, it.name)) }
        val change = b.Change(tmp.newFolder())
        change.put("g2", "Two", listOf("Two"), files(), hashes(), "2026-12-31T21:00:00")
        val new = change.save(File(out, "cloudsave.dat"))
        assertEquals(2, new.size)           // one piece of the large file, one for the new file
        new.forEach { (n, f) -> f.copyTo(File(out, "cloudsave_p%04d.dat".format(n)), overwrite = true) }
        val n = Backup(File(out, "cloudsave.dat"))
        assertEquals(hashes(), n.hashes("g2", listOf("Two")))
        assertEquals(b.items("g1").toSet(), n.items("g1").toSet())
        for (g in n.gameIds) for (i in n.items(g)) assertEquals(i.sha, Backup.sha1(read(out, n, i).inputStream()))

        // One of several save locations
        val one = tmp.newFile("one.sav").apply { writeText("1") }
        val c = b.Change(tmp.newFolder())
        c.put("g1", "Moon", listOf("one.sav"), mapOf("one.sav" to one), mapOf("one.sav" to Backup.sha1(one)), "x")
        val o = Backup(tmp.newFile().also { c.save(it) })
        assertEquals(b.roots("g1"), o.roots("g1"))
        assertEquals(b.hashes("g1", listOf("Saves", "Saves~2")), o.hashes("g1", listOf("Saves", "Saves~2")))
        assertTrue(runCatching { c.put("g1", "Moon", listOf("one.sav"), mapOf("one.sav" to one), mapOf("one.sav" to "no"), "x") }.exceptionOrNull() is Trouble)
    }

    @Test fun refusesOldAndDamaged() {
        assertTrue(runCatching { Backup(tmp.newFile().apply { writeText("PK old") }).json }.exceptionOrNull()!!.message!!.contains("older"))
        assertTrue(runCatching { Backup(tmp.newFile().apply { writeText("junk of some length") }).json }.exceptionOrNull() is Trouble)
        assertEquals(emptySet<String>(), Backup(File(tmp.root, "none")).gameIds)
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

    @Test fun countsTimeOnScreen() {
        fun e(t: Long, k: Int, p: String = "g", s: String = "a") = Playtime.Event(t, k, p, s)
        fun on(vararg l: Playtime.Event) = Playtime.onScreen(l.toList(), "g", 1000)
        assertEquals(listOf(10L to 50L), on(e(10, 1), e(50, 2)))
        assertEquals(listOf(10L to 30L, 40L to 1000L), on(e(10, 1), e(30, 16), e(40, 1)))                     // screen off, back on, still open
        assertEquals(listOf(10L to 60L), on(e(10, 1), e(20, 1, s = "b"), e(21, 2), e(60, 2, s = "b")))       // moved between its own screens
        assertEquals(listOf(10L to 30L), on(e(10, 1), e(30, 1, "other"), e(31, 2)))
        assertEquals(listOf(10L to 20L), on(e(10, 1), e(20, 26), e(500, 27)))
        assertEquals(emptyList<Pair<Long, Long>>(), on(e(10, 2), e(20, 1, "other")))
        assertTrue(Playtime.hasManyGames("com.retroarch.aarch64") && Playtime.hasManyGames("org.ppsspp.ppsspp") && !Playtime.hasManyGames("com.usm.android"))
    }

    @Test fun sortsAndGroups() {
        fun g(id: String, name: String, group: String = "", console: String = "PC", year: Int = 0, hours: Double = 0.0, here: Boolean = false) =
            Game(id, name, null, hours, true, 0, "", emptyList(), Link(if (here) listOf(Place("a", "/a")) else emptyList()), group = group, console = console, year = year)
        val all = listOf(g("1", "Zed 10", "S", hours = 1.0), g("2", "The Apple", year = 2001, hours = 5.0), g("3", "Zed 2", "S", "PlayStation 2", 2004, 6.0), g("4", "Moth", here = true))
        fun names(by: String, sort: String, open: String? = null) = Shelf.arrange(all, by, sort, open).map { it.title }
        assertEquals(listOf("The Apple", "Moth", "Zed 2", "Zed 10"), names("", "name"))
        assertEquals(listOf("Moth", "The Apple", "Zed 2", "Zed 10"), names("", ""))
        assertEquals(listOf("Zed 2", "The Apple", "Moth", "Zed 10"), names("", "year"))
        assertEquals(listOf("S", "The Apple", "Moth"), names("mine", "playtime"))
        assertEquals(listOf("Zed 2", "Zed 10"), names("mine", "name", "S"))
        assertEquals(listOf("PC", "PlayStation 2"), names("console", "name"))
        assertEquals(3, Shelf.arrange(all, "console", "name").first().games.size)
    }

    @Test fun names() {
        val n = "%WinMyDocuments%JustCause/Saves/JCSaves/cloudsave.dat"
        assertEquals("%WinMyDocuments%JustCause/Saves/JCSaves/cloudlibrary.dat", Rules.companion(n, "library"))
        assertEquals("%X%a/savescum_images.sav", Rules.companion("%X%a/savescum.sav", "images"))
        assertEquals("%X%savescum_library.ship.png", Rules.companion("%X%savescum.ship.png", "library"))
        assertNull(Rules.saveFile("%X%a/savescum_images.sav"))
        assertNull(Rules.saveFile("%X%a/mycloudsave.dat"))
        assertEquals("%X%a/savescum_p0012.ship.png", Rules.piece("%X%a/savescum.ship.png", 12))
        assertEquals(12, Rules.pieceNumber("%X%a/savescum.ship.png", "%X%a/savescum_p0012.ship.png"))
        assertNull(Rules.pieceNumber("%X%a/savescum.ship.png", "%X%a/savescum_images.ship.png"))
        assertNull(Rules.pieceNumber("%X%a/savescum.ship.png", "%X%a/my ship.ship.png"))
        assertNull(Rules.saveFile("%X%a/savescum_p0012.ship.png"))
        assertEquals(listOf("s", "s~2"), Rules.rootNames(listOf("/a/s", "/b/s")).map { it.root })
        assertNull(Rules.target(listOf(Place("s", "/a")), "s/../../x"))
        assertNull(Rules.target(listOf(Place("s", "/a")), "other/x"))
    }
}
