package app.photorescue

import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Bundle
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
import app.photorescue.core.Transfer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

const val PREF_LAST_COPY = "lastCopy"

class TransferActivity : AppCompatActivity() {
    private val progress by lazy { findViewById<ProgressBar>(R.id.progress) }
    private val result by lazy { findViewById<TextView>(R.id.result) }
    private var busy = false

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) copyTo(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Back up and move"
        setContentView(R.layout.activity_transfer)
        findViewById<Button>(R.id.copy).setOnClickListener { pickFolder.launch(null) }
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
            progress.max = total
            progress.progress = done
            result.text = "$step $done of $total files. Keep this screen open."
        }
    }

    private fun copyTo(tree: Uri) {
        if (tree.authority == "com.android.externalstorage.documents" && DocumentsContract.getTreeDocumentId(tree).startsWith("primary:")) {
            result.text = "That folder is on this phone, so it would not protect you if the phone is lost. Choose the SD card or USB drive."
            return
        }
        run {
            val started = System.currentTimeMillis()
            val check = check()
            val copy = Transfer.copy(library.root, check, TreeTarget(contentResolver, tree)) { done, total -> report("Copying", done, total) }
            val problems = check.problems + copy.problems
            if (problems.isEmpty()) {
                prefs().edit().putLong(PREF_LAST_COPY, started).apply()
                if (copy.written == 0) "✓ Second copy is up to date. All ${check.hashes.size} files on the card match."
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
