package app.photorescue.core

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

class CheckResult(val hashes: Map<String, String>, val problems: List<String>)

/** [replaced] lists photos that were incomplete or damaged on the target and are now correct. */
class CopyResult(val written: Int, val problems: List<String>, val replaced: List<String> = emptyList())

/** Somewhere a second copy can live, such as an SD card. Paths use '/' and are relative to the library root. */
interface CopyTarget {
    /** SHA-256 of what is stored at [path], or null when nothing is there. */
    fun hash(path: String): String?
    fun write(path: String, source: File)
}

/** A folder reachable by path, such as an SD card once file access is allowed. */
class FolderTarget(private val root: File) : CopyTarget {
    override fun hash(path: String) = File(root, path).takeIf { it.isFile }?.let { Library.sha256(it) }
    override fun write(path: String, source: File) {
        val file = File(root, path)
        file.parentFile?.mkdirs()
        FileOutputStream(file).use { out -> source.inputStream().use { it.copyTo(out, 1 shl 16) }; out.flush(); out.fd.sync() }
    }
}

object Transfer {
    const val CHECKSUMS = "checksums.sha256"

    /** Re-reads every stored file, compares it with the fingerprint taken at capture, and writes the checksum list. */
    fun check(library: Library, progress: (done: Int, total: Int) -> Unit): CheckResult {
        library.forget()
        val root = library.root
        val problems = mutableListOf<String>()
        val recorded = mutableMapOf<String, String>()
        val retaken = mutableSetOf<String>() // interrupted frames the user has already replaced
        library.albums().flatMap { library.items(it) }.forEach { item ->
            if (item.shots.any { !it.rejected && it.role != Role.RECOVERED }) {
                item.shots.filter { it.rejected }.flatMap { it.frames }.forEach { retaken += path(root, item.file(it)) }
            }
            item.shots.flatMap { it.frames }.forEach {
                recorded[path(root, item.file(it))] = it.sha256
                if (it.raw.isNotEmpty()) recorded[path(root, File(item.dir, it.raw))] = it.rawSha256
            }
        }
        val hidden = library.unreadable()
        if (hidden.isNotEmpty()) {
            problems += "${hidden.size} photo folders cannot be read, probably because the app was reinstalled. " +
                "They are NOT in the SD card copy. Tap Allow file access on the main screen, then try again."
        }
        val files = files(root)
        val hashes = sortedMapOf<String, String>()
        files.forEachIndexed { i, file ->
            val path = path(root, file)
            try {
                val hash = Library.sha256(file)
                hashes[path] = hash
                val expected = recorded[path]
                if (!expected.isNullOrEmpty() && expected != hash) problems += "Damaged since capture: $path"
                // Frames recovered after a crash have no fingerprint, so make sure they are at least whole.
                if (file.name.endsWith(".jpg") && expected.isNullOrEmpty() && path !in retaken && !isWholeJpeg(file)) {
                    problems += "Incomplete photo. Take it again, then reject the interrupted shot: $path"
                }
                if (file.name.endsWith(".json") && runCatching { JSONObject(file.readText()) }.isFailure) problems += "Damaged record: $path"
            } catch (e: java.io.IOException) {
                problems += "Cannot read: $path"
            }
            progress(i + 1, files.size)
        }
        recorded.keys.filter { it !in hashes && !File(root, it).exists() }.forEach { problems += "Missing: $it" }
        // List damaged and missing files with their original fingerprint so the PC check flags them too.
        writeChecksums(root, (hashes + recorded.filterValues { it.isNotEmpty() }).toSortedMap())
        return CheckResult(hashes, problems)
    }

    /** Copies everything not already present and identical, then reads each copy back. Never deletes from the target. */
    fun copy(root: File, check: CheckResult, target: CopyTarget, progress: (done: Int, total: Int) -> Unit): CopyResult {
        val problems = mutableListOf<String>()
        val replaced = mutableListOf<String>()
        var written = 0
        // Hides the copy as well. It is not a photo, so failing here is not a problem worth reporting.
        File(root, Library.NO_MEDIA).takeIf { it.isFile }?.let { runCatching { if (target.hash(it.name) == null) target.write(it.name, it) } }
        val damaged = check.problems.filter { it.startsWith("Damaged since capture") }.map { it.substringAfter(": ") }.toSet()
        // A damaged original must never overwrite a good copy.
        val work = check.hashes.filterKeys { it !in damaged }
        val list = checksumFiles(root).associate { path(root, it) to Library.sha256(it) }
        val all = work.entries.map { it.key to it.value } + list.toList() // checksum list goes last
        all.forEachIndexed { i, (path, hash) ->
            try {
                val before = target.hash(path)
                if (before != hash) {
                    target.write(path, File(root, path))
                    written++
                    if (target.hash(path) != hash) problems += "Copy does not match: $path"
                    // Photos never change, so a different one on the card means the card failed or an earlier copy was interrupted.
                    else if (before != null && (path.endsWith(".jpg") || path.endsWith(".dng"))) replaced += path
                }
            } catch (e: Exception) {
                problems += "Could not copy $path: ${e.message}"
                if (problems.size >= 20) return CopyResult(written, problems + "Stopped after 20 problems.", replaced)
            }
            progress(i + 1, all.size)
        }
        return CopyResult(written, problems, replaced)
    }

    fun isWholeJpeg(file: File): Boolean {
        val bytes = file.readBytes()
        var end = bytes.size
        while (end > 0 && bytes[end - 1] == 0.toByte()) end-- // some cameras pad the file with zeros
        fun at(i: Int) = bytes[i].toInt() and 255
        return end > 4 && at(0) == 0xFF && at(1) == 0xD8 && at(end - 2) == 0xFF && at(end - 1) == 0xD9
    }

    fun files(root: File): List<File> = root.walkTopDown()
        .filter { it.isFile && !it.name.endsWith(".tmp") && it.name != Library.NO_MEDIA && !isChecksums(it) }.toList()

    fun checksumFiles(root: File): List<File> = root.listFiles { f -> isChecksums(f) }?.toList() ?: emptyList()

    private fun isChecksums(f: File) = f.name.startsWith("checksums") && f.name.endsWith(".sha256")

    private fun writeChecksums(root: File, hashes: Map<String, String>) {
        val text = hashes.entries.joinToString("") { "${it.value}  ${it.key}\n" }
        try {
            Library.writeAtomically(File(root, CHECKSUMS), text)
        } catch (e: java.io.IOException) {
            // After a reinstall Android will not let us replace the old installation's list.
            Library.writeAtomically(File(root, "checksums-${Library.stamp()}.sha256"), text)
        }
    }

    private fun path(root: File, file: File) = file.relativeTo(root).invariantSeparatorsPath
}
