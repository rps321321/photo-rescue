package app.photorescue.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** One camera frame, stored exactly as the camera delivered it. [raw] is the unprocessed sensor data (DNG), if the phone provides it. */
data class Frame(val file: String, val sha256: String, val sharpness: Double = 0.0, val raw: String = "", val rawSha256: String = "")

/** A burst taken with one press of the shutter. */
data class Shot(
    val id: String,
    val role: String,
    val frames: List<Frame>,
    val best: Int = 0,
    val rejected: Boolean = false,
    val info: Map<String, String> = emptyMap(),
) {
    val bestFrame get() = frames[best.coerceIn(frames.indices)]
}

/** One print (or one whole-page overview) in an album. */
data class Item(
    val dir: File,
    val page: Int,
    val number: Int, // 0 = whole page overview
    val note: String = "",
    val shots: List<Shot> = emptyList(),
) {
    val isOverview get() = number == 0
    val label get() = if (isOverview) "Page $page · whole page" else "Page $page · photo $number"
    /** The newest front, because a photo is taken again only when the older shot was not good enough. */
    val cover: Shot? get() = shots.lastOrNull { !it.rejected && it.role == Role.FRONT } ?: shots.firstOrNull { !it.rejected && it.role != Role.BACK }
        ?: shots.firstOrNull { !it.rejected } ?: shots.firstOrNull()
    fun file(frame: Frame) = File(dir, frame.file)

    /**
     * Rejected fronts and backs that already have a kept replacement. The only image of something is never deletable.
     * Parts, angles and recovered shots each may show something no other shot does, so they always stay.
     */
    val deletable get() = shots.filter { s -> s.rejected && s.role in setOf(Role.FRONT, Role.BACK) && shots.any { !it.rejected && it.role == s.role } }
}

data class Album(val dir: File, val title: String)

object Role {
    const val FRONT = "front"
    const val BACK = "back"
    const val ANGLE = "angle"
    const val PART = "part"
    const val RECOVERED = "recovered"
    fun label(role: String) = when (role) {
        FRONT -> "Front"; BACK -> "Back"; ANGLE -> "Extra angle"; PART -> "Large-print part"
        else -> "Recovered"
    }
}

/**
 * The folder tree is the only source of truth; there is no database to lose or corrupt.
 * `<root>/<album>/<item>/` holds the frames and an item.json describing them.
 */
class Library(val root: File) {
    private val cache = ConcurrentHashMap<File, Item>()

    /** Forces the next read to come from storage. */
    fun forget() = cache.clear()

    fun albums(): List<Album> = dirs(root).sortedByDescending { it.name }.map { dir ->
        // A folder whose album.json cannot be read is still shown, never hidden.
        val title = runCatching { JSONObject(File(dir, ALBUM_JSON).readText()).getString("title") }.getOrNull()
        Album(dir, title ?: dir.name)
    }

    fun album(dirName: String): Album? = albums().firstOrNull { it.dir.name == dirName }

    /**
     * Keeps the photos out of the Gallery, and so out of cloud backups that follow it. The photos do not change.
     * Failing to hide must never stop the scanning.
     */
    fun hideFromGallery() { if (root.isDirectory) runCatching { File(root, NO_MEDIA).createNewFile() } }

    fun createAlbum(title: String): Album {
        val dir = File(root, "${stamp()}_${safeName(title)}")
        makeDir(root)
        hideFromGallery()
        makeDir(dir)
        writeJson(File(dir, ALBUM_JSON), JSONObject().put("title", title))
        return Album(dir, title)
    }

    fun renameAlbum(album: Album, title: String) =
        writeJson(File(album.dir, ALBUM_JSON), JSONObject().put("title", title))

    fun items(album: Album): List<Item> = dirs(album.dir).mapNotNull { dir -> cache[dir] ?: loadItem(dir)?.also { cache[dir] = it } }
        .sortedWith(compareBy({ it.page }, { it.number }, { it.dir.name }))

    fun newItem(album: Album, page: Int, overview: Boolean): Item {
        // Folder names alone are enough here, which keeps this fast in large albums.
        val taken = dirs(album.dir).mapNotNull { NAME.find(it.name) }
            .filter { it.groupValues[1].toInt() == page }.maxOfOrNull { it.groupValues[2].toIntOrNull() ?: 0 } ?: 0
        val number = if (overview) 0 else taken + 1
        val kind = if (overview) "overview" else "photo-%03d".format(Locale.ROOT, number)
        val name = "page-%03d_%s_%s".format(Locale.ROOT, page, kind, stamp())
        return Item(File(album.dir, name), page, number)
    }

    /** [changed] is when anything in the album was last added or edited, including notes, backs and stories. */
    class Summary(val photos: Int, val pages: Int, val changed: Long, val cover: Item?)

    /** Worked out from folder names, so the album list opens quickly however many photos there are. */
    fun summary(album: Album): Summary {
        val named = dirs(album.dir).sortedBy { it.name }.mapNotNull { d -> NAME.find(d.name)?.let { d to it.groupValues } }
        return Summary(
            photos = named.count { it.second[2].isNotEmpty() },
            pages = named.distinctBy { it.second[1] }.size,
            changed = (named.map { it.first } + album.dir).maxOf { it.lastModified() },
            cover = named.firstNotNullOfOrNull { (d, _) -> loadItem(d) },
        )
    }

    /** The page most recently worked on. */
    fun lastPage(album: Album): Int = dirs(album.dir).filter { NAME.containsMatchIn(it.name) }
        .maxByOrNull { it.name.takeLast(stamp().length) }?.let { NAME.find(it.name)!!.groupValues[1].toInt() } ?: 1

    /** Photo folders in which this app can see nothing, for example ones made before the app was reinstalled. */
    fun unreadable(): List<File> = dirs(root).flatMap(::dirs).filter { NAME.containsMatchIn(it.name) && loadItem(it) == null }

    fun loadItem(dir: File): Item? {
        val onDisk = dir.listFiles { f -> f.name.endsWith(".jpg") }?.map { it.name }?.sorted() ?: emptyList()
        val json = readItemJson(dir)
        if (json == null && onDisk.isEmpty()) return null
        val fromName = NAME.find(dir.name)
        val page = json?.optInt("page", 1) ?: fromName?.groupValues?.get(1)?.toInt() ?: 1
        val number = json?.optInt("number", 0) ?: fromName?.groupValues?.get(2)?.toIntOrNull() ?: 0
        val shots = json?.optJSONArray("shots").objects().map(::shotFrom).filter { it.frames.isNotEmpty() }
        // Frames saved just before a crash or battery failure are adopted instead of ignored.
        val known = shots.flatMap { s -> s.frames.map { it.file } }.toSet()
        val orphans = onDisk.filter { it !in known }
        val recovered = if (orphans.isEmpty()) emptyList()
            else listOf(Shot("recovered-${orphans.first()}", Role.RECOVERED, orphans.map { Frame(it, "") }))
        return Item(dir, page, number, json?.optString("note") ?: "", shots + recovered)
    }

    fun saveItem(item: Item) {
        val target = File(item.dir, ITEM_JSON)
        if (target.exists() && readItemJson(item.dir) == null) {
            move(target, File(item.dir, "item.json.damaged-${stamp()}"))
        }
        val shots = JSONArray()
        item.shots.forEach { s ->
            val frames = JSONArray()
            s.frames.forEach { frames.put(JSONObject().put("file", it.file).put("sha256", it.sha256).put("sharpness", it.sharpness).put("raw", it.raw).put("rawSha256", it.rawSha256)) }
            shots.put(
                JSONObject().put("id", s.id).put("role", s.role).put("best", s.best)
                    .put("rejected", s.rejected).put("info", JSONObject(s.info)).put("frames", frames),
            )
        }
        writeJson(
            target,
            JSONObject().put("page", item.page).put("number", item.number).put("note", item.note).put("shots", shots),
        )
        cache.remove(item.dir)
    }

    /** Writes a frame, forces it to storage, then reads it back to prove it was stored correctly. */
    fun saveFrame(item: Item, name: String, bytes: ByteArray): Frame {
        makeDir(item.dir)
        val file = File(item.dir, name)
        cache.remove(item.dir)
        if (!file.createNewFile()) throw IOException("$name already exists")
        FileOutputStream(file).use { it.write(bytes); it.flush(); it.fd.sync() }
        val expected = sha256(bytes)
        if (sha256(file) != expected) throw IOException("$name was not stored correctly")
        return Frame(name, expected)
    }

    /** Stores the sensor data belonging to [frame], with the same read-back check. It gets its final name only once complete. */
    fun saveRaw(item: Item, frame: Frame, source: File): Frame {
        val file = File(item.dir, frame.file.removeSuffix(".jpg") + ".dng")
        cache.remove(item.dir)
        if (file.exists()) throw IOException("${file.name} already exists")
        val tmp = File(item.dir, file.name + ".tmp")
        val expected = sha256(source)
        try {
            FileOutputStream(tmp).use { out -> source.inputStream().use { it.copyTo(out, 1 shl 16) }; out.flush(); out.fd.sync() }
            if (sha256(tmp) != expected) throw IOException("${file.name} was not stored correctly")
            move(tmp, file)
        } finally { tmp.delete() }
        return frame.copy(raw = file.name, rawSha256 = expected)
    }

    /** Only ever removes shots the user has explicitly rejected and replaced. */
    fun deleteRejected(album: Album) = items(album).forEach { item ->
        val gone = item.deletable
        if (gone.isEmpty()) return@forEach
        saveItem(item.copy(shots = item.shots - gone))
        gone.flatMap { it.frames }.forEach {
            item.file(it).delete()
            if (it.raw.isNotEmpty()) File(item.dir, it.raw).delete()
        }
    }

    private fun readItemJson(dir: File) = runCatching { JSONObject(File(dir, ITEM_JSON).readText()) }.getOrNull()

    private fun shotFrom(o: JSONObject): Shot {
        val info = o.optJSONObject("info") ?: JSONObject()
        return Shot(
            o.optString("id"), o.optString("role", Role.RECOVERED),
            o.optJSONArray("frames").objects().map { Frame(it.getString("file"), it.optString("sha256"), it.optDouble("sharpness", 0.0), it.optString("raw"), it.optString("rawSha256")) },
            o.optInt("best"), o.optBoolean("rejected"),
            info.keys().asSequence().associateWith { info.optString(it) },
        )
    }

    companion object {
        const val NO_MEDIA = ".nomedia"
        const val ALBUM_JSON = "album.json"
        const val ITEM_JSON = "item.json"
        private val NAME = Regex("""^page-(\d+)_(?:photo-(\d+)|overview)""")

        fun stamp(time: Long = System.currentTimeMillis()): String = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(Date(time))

        fun safeName(title: String) =
            title.replace(Regex("""[^\p{L}\p{M}\p{N}]+"""), "-").trim('-').take(40).ifEmpty { "album" }

        fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

        fun sha256(file: File): String = file.inputStream().use { sha256(it) }

        fun sha256(input: java.io.InputStream): String {
            val md = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                md.update(buffer, 0, n)
            }
            return hex(md.digest())
        }

        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(Locale.ROOT, it) }

        fun writeAtomically(target: File, text: String) {
            val tmp = File(target.parentFile, target.name + ".tmp")
            FileOutputStream(tmp).use { it.write(text.toByteArray()); it.flush(); it.fd.sync() }
            move(tmp, target)
        }

        private fun writeJson(target: File, json: JSONObject) = writeAtomically(target, json.toString(2))

        private fun move(from: File, to: File) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }

        private fun makeDir(dir: File) {
            if (!dir.mkdirs() && !dir.isDirectory) throw IOException("Could not create folder ${dir.path}")
        }

        private fun dirs(parent: File) = parent.listFiles { f -> f.isDirectory }?.toList() ?: emptyList()

        private fun JSONArray?.objects(): List<JSONObject> =
            if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
    }
}
