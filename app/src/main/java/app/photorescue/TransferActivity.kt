package app.photorescue

import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.DocumentsContract
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import app.photorescue.core.CheckResult
import app.photorescue.core.CopyTarget
import app.photorescue.core.FolderTarget
import app.photorescue.core.Transfer
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

const val PREF_LAST_COPY = "lastCopy"

class TransferActivity : AppCompatActivity() {
    private val progress by lazy { findViewById<ProgressBar>(R.id.progress) }
    private val result by lazy { findViewById<TextView>(R.id.result) }
    private var busy = false

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) copyToTree(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Back up and move"
        setContentView(R.layout.activity_transfer)
        findViewById<Button>(R.id.copy).setOnClickListener { chooseCard() }
        findViewById<Button>(R.id.prepare).setOnClickListener {
            run {
                val check = check()
                // Without this, Windows can list new files with an old size or not at all.
                val paths = (Transfer.files(library.root) + Transfer.checksumFiles(library.root)).map { it.path }
                MediaScannerConnection.scanFile(applicationContext, paths.toTypedArray(), null, null)
                if (check.problems.isEmpty()) "✓ All ${check.hashes.size} files are intact. You can connect the PC now."
                else "⚠ ${check.problems.size} problems found:\n" + check.problems.take(20).joinToString("\n")
            }
        }
        onBackPressedDispatcher.addCallback(this) {
            if (busy) result.text = "Please wait until this finishes." else finish()
        }
    }

    private suspend fun check(): CheckResult = Transfer.check(library) { done, total -> report("Checking", done, total) }

    private fun report(step: String, done: Int, total: Int) {
        lifecycleScope.coroutineContext.ensureActive()
        runOnUiThread {
            // A late update must not replace the final result.
            if (!busy) return@runOnUiThread
            progress.max = total
            progress.progress = done
            result.text = "$step $done of $total files. Keep this screen open."
        }
    }

    /** With file access allowed, the card is found automatically. Otherwise Android's folder picker is used. */
    private fun chooseCard() {
        val cards = if (!Environment.isExternalStorageManager()) emptyList() else
            getSystemService(StorageManager::class.java).storageVolumes
                .filter { it.isRemovable && it.state == Environment.MEDIA_MOUNTED && it.directory != null }
        when (cards.size) {
            1 -> copyToCard(cards[0])
            0 -> MaterialAlertDialogBuilder(this).setTitle("No SD card found")
                .setMessage(
                    if (Environment.isExternalStorageManager()) "Insert a microSD card and try again. For a USB drive, tap Choose folder and make a new folder on the drive."
                    else "Tap Allow file access on the main screen and the app will find your SD card by itself. Or choose a folder on the card yourself.",
                ).setPositiveButton("Choose folder") { _, _ -> pickFolder.launch(null) }.setNegativeButton("Cancel", null).show()
            else -> MaterialAlertDialogBuilder(this).setTitle("Copy to")
                .setItems(cards.map { it.getDescription(this) }.toTypedArray()) { _, i -> copyToCard(cards[i]) }.show()
        }
    }

    private fun copyToCard(card: StorageVolume) = copyTo(FolderTarget(File(card.directory, "PhotoRescue")))

    private fun copyToTree(tree: Uri) {
        if (tree.authority == "com.android.externalstorage.documents" && DocumentsContract.getTreeDocumentId(tree).startsWith("primary:")) {
            result.text = "That folder is on this phone, so it would not protect you if the phone is lost. Choose the SD card or USB drive."
            return
        }
        copyTo(TreeTarget(contentResolver, tree))
    }

    private fun copyTo(target: CopyTarget) {
        run {
            val started = System.currentTimeMillis()
            val check = check()
            val copy = Transfer.copy(library.root, check, target) { done, total -> report("Copying", done, total) }
            val problems = check.problems + copy.problems
            if (problems.isEmpty()) {
                prefs().edit().putLong(PREF_LAST_COPY, started).apply()
                if (copy.replaced.isNotEmpty()) "✓ The second copy is complete. ${count(copy.replaced.size, "photo file")} on the card had been incomplete or damaged and " +
                    "is now correct. If you did not interrupt an earlier copy, the card may be failing, so use another one."
                else if (copy.written == 0) "✓ Second copy is up to date. All ${check.hashes.size} files on the card match."
                else "✓ Copied ${copy.written} files. To test the card itself, eject it, put it back in and tap Copy again. That run should find nothing to copy and no problems."
            } else "⚠ The second copy is not complete:\n" + problems.take(20).joinToString("\n")
        }
    }

    private fun run(work: suspend () -> String) {
        if (busy) return
        setBusy(true)
        lifecycleScope.launch {
            val text = try { withContext(Dispatchers.IO) { work() } } catch (e: Exception) { "⚠ Stopped: ${e.message ?: e.javaClass.simpleName}" }
            result.text = text
            setBusy(false)
        }
    }

    private fun setBusy(value: Boolean) {
        busy = value
        progress.visibility = if (value) View.VISIBLE else View.GONE
        findViewById<Button>(R.id.copy).isEnabled = !value
        findViewById<Button>(R.id.prepare).isEnabled = !value
        if (value) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onSupportNavigateUp(): Boolean { onBackPressedDispatcher.onBackPressed(); return true }
}
