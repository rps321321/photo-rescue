package app.photorescue.core

import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class LibraryTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var lib: Library
    private lateinit var album: Album

    @Before fun setUp() {
        lib = Library(File(tmp.root, "PhotoRescue"))
        album = lib.createAlbum("Nani's / wedding: 1982")
    }

    private fun shoot(text: String = "jpeg", page: Int = 1, name: String = "front_1.jpg"): Item {
        val item = lib.newItem(album, page, false)
        val frame = lib.saveFrame(item, name, text.toByteArray())
        return item.copy(shots = listOf(Shot("s1", Role.FRONT, listOf(frame), info = mapOf("iso" to "100")))).also(lib::saveItem)
    }

    private class MemoryTarget(val files: MutableMap<String, ByteArray> = mutableMapOf(), var corrupt: Boolean = false) : CopyTarget {
        var writes = 0
        override fun hash(path: String) = files[path]?.let { Library.sha256(it) }
        override fun write(path: String, source: File) {
            writes++
            files[path] = source.readBytes().let { if (corrupt) it.copyOf(it.size / 2) else it }
        }
    }

    @Test fun roundTrip() {
        val saved = shoot().copy(note = "Diwali, अम्मा")
        lib.saveItem(saved)
        assertEquals("Nani's / wedding: 1982", lib.albums().single().title)
        assertEquals(listOf(saved), lib.items(album))
    }

    @Test fun photoNumbersContinuePerPage() {
        shoot(); shoot(name = "b.jpg"); shoot(page = 2)
        assertEquals(3, lib.newItem(album, 1, false).number)
        assertEquals(2, lib.newItem(album, 2, false).number)
        assertEquals(0, lib.newItem(album, 2, true).number)
    }

    @Test fun neverOverwritesAFrame() {
        val item = shoot("original")
        assertThrows(IOException::class.java) { lib.saveFrame(item, "front_1.jpg", "other".toByteArray()) }
        assertEquals("original", File(item.dir, "front_1.jpg").readText())
    }

    @Test fun framesWithoutRecordAreRecovered() {
        val item = lib.newItem(album, 4, false)
        lib.saveFrame(item, "front_1.jpg", byteArrayOf(1))
        val found = lib.items(album).single()
        assertEquals(4 to 1, found.page to found.number)
        assertEquals(Role.RECOVERED, found.shots.single().role)
    }

    @Test fun damagedRecordIsKeptAsideAndPhotosStillShown() {
        val item = shoot()
        File(item.dir, "item.json").writeText("{broken")
        val found = lib.items(album).single()
        assertEquals("front_1.jpg", found.shots.single().frames.single().file)
        lib.saveItem(found)
        assertTrue(item.dir.list()!!.any { it.startsWith("item.json.damaged") })
    }

    @Test fun photosAreHiddenFromTheGalleryButTheMarkerIsNotListedAsAFile() {
        val marker = File(lib.root, ".nomedia")
        assertTrue(marker.isFile)
        shoot()
        assertFalse(Transfer.files(lib.root).contains(marker))
        val card = MemoryTarget()
        assertEquals(emptyList<String>(), Transfer.copy(lib.root, Transfer.check(lib) { _, _ -> }, card) { _, _ -> }.problems)
        assertTrue(".nomedia" in card.files)
        assertEquals(1, lib.albums().size)
    }

    @Test fun coverIsTheNewestKeptFront() {
        val item = shoot()
        val newer = Shot("s2", Role.FRONT, listOf(Frame("new.jpg", "")))
        val back = Shot("s3", Role.BACK, listOf(Frame("back.jpg", "")))
        assertEquals("s2", item.copy(shots = item.shots + newer + back).cover?.id)
        assertEquals("s1", item.copy(shots = item.shots + newer.copy(rejected = true) + back).cover?.id)
    }

    @Test fun deleteRemovesOnlyRejected() {
        val keep = shoot(); val drop = shoot(name = "b.jpg")
        val better = Shot("s2", Role.FRONT, listOf(lib.saveFrame(drop, "c.jpg", byteArrayOf(2))))
        lib.saveItem(drop.copy(shots = drop.shots.map { it.copy(rejected = true) } + better))
        lib.deleteRejected(album)
        assertEquals(listOf(keep, drop.copy(shots = listOf(better))), lib.items(album))
        assertFalse(File(drop.dir, "b.jpg").exists())
    }

    @Test fun rawIsRecordedCheckedAndDeletedWithItsShot() {
        val item = shoot()
        val source = tmp.newFile().apply { writeText("sensor data") }
        val withRaw = item.shots[0].copy(frames = listOf(lib.saveRaw(item, item.shots[0].frames[0], source)))
        lib.saveItem(item.copy(shots = listOf(withRaw)))
        assertEquals(withRaw, lib.items(album).single().shots.single())
        val dng = File(item.dir, "front_1.dng")
        dng.writeText("sensor dat!")
        assertTrue(Transfer.check(lib) { _, _ -> }.problems.single().endsWith(".dng"))
        val better = Shot("s2", Role.FRONT, listOf(lib.saveFrame(item, "c.jpg", byteArrayOf(2))))
        lib.saveItem(item.copy(shots = listOf(withRaw.copy(rejected = true), better)))
        lib.deleteRejected(album)
        assertFalse(dng.exists())
    }

    @Test fun onlyImageIsKeptEvenWhenRejected() {
        val item = shoot()
        val back = Shot("s2", Role.BACK, listOf(lib.saveFrame(item, "back.jpg", byteArrayOf(2))))
        lib.saveItem(item.copy(shots = item.shots.map { it.copy(rejected = true) } + back))
        lib.deleteRejected(album)
        assertTrue(File(item.dir, "front_1.jpg").exists())
    }

    @Test fun partsOfALargePrintNeverReplaceEachOther() {
        val item = lib.newItem(album, 1, false)
        val shots = listOf("left", "right").map { Shot(it, Role.PART, listOf(lib.saveFrame(item, "$it.jpg", it.toByteArray())), rejected = it == "right") }
        lib.saveItem(item.copy(shots = shots))
        lib.deleteRejected(album)
        assertTrue(File(item.dir, "right.jpg").exists())
    }

    @Test fun interruptedRawIsNeverListed() {
        val item = shoot()
        val missing = File(tmp.root, "gone.dng")
        assertThrows(IOException::class.java) { lib.saveRaw(item, item.shots[0].frames[0], missing) }
        assertTrue(item.dir.list()!!.none { ".dng" in it })
        File(item.dir, "front_1.dng.tmp").writeText("half") // the battery died while saving
        assertTrue(Transfer.check(lib) { _, _ -> }.hashes.keys.none { ".dng" in it })
    }

    @Test fun retakenInterruptedFrameNoLongerFailsTheCheck() {
        val item = lib.newItem(album, 1, false)
        lib.saveFrame(item, "a.jpg", byteArrayOf(1))
        val better = Shot("s2", Role.FRONT, listOf(lib.saveFrame(item, "b.jpg", byteArrayOf(2))))
        val broken = Shot("s1", Role.RECOVERED, listOf(Frame("a.jpg", "")))
        lib.saveItem(item.copy(shots = listOf(broken, better)))
        assertEquals(1, Transfer.check(lib) { _, _ -> }.problems.size)
        lib.saveItem(item.copy(shots = listOf(broken.copy(rejected = true), better)))
        assertEquals(emptyList<String>(), Transfer.check(lib) { _, _ -> }.problems)
    }

    @Test fun anyEditCountsAsAChangeButACheckDoesNot() {
        val item = shoot()
        fun age() { (item.dir.parentFile!!.listFiles()!!.toList() + album.dir).forEach { it.setLastModified(1_000_000) } }
        age()
        Transfer.check(lib) { _, _ -> }
        assertEquals(1_000_000, lib.summary(album).changed)
        lib.saveItem(item.copy(note = "Nani"))
        assertTrue(lib.summary(album).changed > 1_000_000)
        age()
        File(item.dir, "voice_1.aac").writeText("story")
        assertTrue(lib.summary(album).changed > 1_000_000)
    }

    @Test fun halfWrittenFrameIsReported() {
        val whole = byteArrayOf(-1, 0xD8.toByte(), 1, 2, -1, 0xD9.toByte(), 0, 0)
        lib.saveFrame(lib.newItem(album, 1, false), "a.jpg", whole)
        assertEquals(emptyList<String>(), Transfer.check(lib) { _, _ -> }.problems)
        lib.saveFrame(lib.newItem(album, 2, false), "b.jpg", whole.copyOf(4))
        assertTrue(Transfer.check(lib) { _, _ -> }.problems.single().startsWith("Incomplete"))
    }

    @Test fun foldersFromEarlierInstallBlockSuccess() {
        shoot()
        File(album.dir, "page-002_photo-001_20261224-170000-000").mkdir() // looks empty to a reinstalled app
        assertEquals(1, Transfer.check(lib) { _, _ -> }.problems.size)
    }

    @Test fun resumesAtMostRecentPage() {
        assertEquals(1, lib.lastPage(album))
        File(album.dir, "page-009_overview_20260101-000000-000").mkdir()
        shoot(page = 3)
        assertEquals(3, lib.lastPage(album))
    }

    @Test fun checkFindsDamageAndMissing() {
        val a = shoot(); val b = shoot(name = "b.jpg"); shoot(name = "c.jpg")
        assertEquals(emptyList<String>(), Transfer.check(lib) { _, _ -> }.problems)
        File(a.dir, "front_1.jpg").writeText("jpeX"); File(b.dir, "b.jpg").delete()
        val problems = Transfer.check(lib) { _, _ -> }.problems
        assertEquals(2, problems.size)
        assertTrue(problems.any { it.startsWith("Damaged") } && problems.any { it.startsWith("Missing") })
    }

    @Test fun copyIsVerifiedAndIncremental() {
        shoot()
        val target = MemoryTarget()
        val check = Transfer.check(lib) { _, _ -> }
        assertEquals(emptyList<String>(), Transfer.copy(lib.root, check, target) { _, _ -> }.problems)
        assertEquals(4, (target.files - ".nomedia").size) // album.json, item.json, frame, checksums
        val before = target.writes
        Transfer.copy(lib.root, Transfer.check(lib) { _, _ -> }, target) { _, _ -> }
        assertEquals(before, target.writes)
        target.files[target.files.keys.single { it.endsWith(".jpg") }] = byteArrayOf(0) // card lost it
        val again = Transfer.copy(lib.root, Transfer.check(lib) { _, _ -> }, target) { _, _ -> }
        assertEquals(listOf(1, 0, 1), listOf(again.written, again.problems.size, again.replaced.size))
    }

    @Test fun copiesToAFolder() {
        val item = shoot()
        val card = File(tmp.root, "card/PhotoRescue")
        val copy = Transfer.copy(lib.root, Transfer.check(lib) { _, _ -> }, FolderTarget(card)) { _, _ -> }
        assertEquals(4 to 0, copy.written to copy.problems.size)
        assertEquals("jpeg", File(card, "${album.dir.name}/${item.dir.name}/front_1.jpg").readText())
    }

    @Test fun badCopyIsReported() {
        shoot()
        assertTrue(Transfer.copy(lib.root, Transfer.check(lib) { _, _ -> }, MemoryTarget(corrupt = true)) { _, _ -> }.problems.isNotEmpty())
    }

    @Test fun damagedOriginalNeverOverwritesGoodCopy() {
        val item = shoot("good")
        val target = MemoryTarget()
        Transfer.copy(lib.root, Transfer.check(lib) { _, _ -> }, target) { _, _ -> }
        File(item.dir, "front_1.jpg").writeText("bad!")
        Transfer.copy(lib.root, Transfer.check(lib) { _, _ -> }, target) { _, _ -> }
        assertEquals("good", target.files.entries.single { it.key.endsWith(".jpg") }.value.decodeToString())
    }

    @Test fun sharpBeatsBlurred() {
        val w = 64
        fun grey(v: Int) = (255 shl 24) or (v shl 16) or (v shl 8) or v
        val sharp = IntArray(w * w) { if ((it % w / 4 + it / w / 4) % 2 == 0) grey(40) else grey(200) }
        val soft = IntArray(w * w) { i -> grey((-2..2).sumOf { d -> sharp[(i + d).coerceIn(0, w * w - 1)] and 255 } / 5) }
        assertTrue(ImageCheck.sharpness(sharp, w, w) > ImageCheck.sharpness(soft, w, w))
        assertEquals(0.5, ImageCheck.burntOut(intArrayOf(-1, grey(100))), 0.0)
    }
}
