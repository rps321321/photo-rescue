package app.photorescue

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import app.photorescue.core.Item
import app.photorescue.core.Role
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Look closely at one photo, write down who is in it, reject or add shots. */
class ItemActivity : AppCompatActivity() {
    private lateinit var item: Item
    private var index = 0
    private var loading: Job? = null
    private var voice: VoiceNotes? = null
    private val askMicrophone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // Android stops asking after two refusals, so the settings screen is then the only way.
        if (granted) toggleRecording() else MaterialAlertDialogBuilder(this).setMessage("Photo Rescue needs the microphone to record stories.")
            .setPositiveButton("Open settings") { _, _ -> startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
            .setNegativeButton("Cancel", null).show()
    }
    private val note by lazy { findViewById<EditText>(R.id.note) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_item)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        findViewById<Button>(R.id.prev).setOnClickListener { index--; show() }
        findViewById<Button>(R.id.next).setOnClickListener { index++; show() }
        findViewById<Button>(R.id.reject).setOnClickListener {
            val shots = item.shots.mapIndexed { i, s -> if (i == index) s.copy(rejected = !s.rejected) else s }
            save(item.copy(shots = shots))
            show()
        }
        findViewById<Button>(R.id.record).setOnClickListener {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) toggleRecording()
            else askMicrophone.launch(Manifest.permission.RECORD_AUDIO)
        }
        findViewById<Button>(R.id.play).setOnClickListener { togglePlaying() }
        findViewById<Button>(R.id.more).setOnClickListener {
            startActivity(
                Intent(this, CaptureActivity::class.java)
                    .putExtra(EXTRA_ALBUM, item.dir.parentFile?.name).putExtra(EXTRA_ITEM, item.dir.name),
            )
        }
    }

    override fun onResume() {
        super.onResume()
        val dir = File(File(library.root, intent.getStringExtra(EXTRA_ALBUM).orEmpty()), intent.getStringExtra(EXTRA_ITEM).orEmpty())
        val before = if (::item.isInitialized) item.shots.size else Int.MAX_VALUE
        item = library.loadItem(dir)?.takeIf { it.shots.isNotEmpty() } ?: return finish()
        if (item.shots.size > before) index = item.shots.lastIndex // show the shot that was just added
        title = item.label
        note.setText(item.note)
        // Kept across pauses: the microphone prompt returns here after recording has already begun.
        if (voice == null) voice = VoiceNotes(this, item.dir)
        showVoice()
        show()
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    override fun onPause() {
        super.onPause()
        voice?.run { stopRecording(); stopPlaying() }
        if (::item.isInitialized && note.text.toString() != item.note) save(item.copy(note = note.text.toString()))
    }

    private fun toggleRecording() {
        val v = voice ?: return
        try {
            if (v.recording) v.stopRecording() else v.record()
            if (v.recording) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } catch (e: Exception) { showError(e) }
        showVoice()
    }

    private fun togglePlaying() {
        val v = voice ?: return
        if (v.playing) { v.stopPlaying(); return showVoice() }
        val stories = v.all()
        fun play(i: Int) { try { v.play(stories[i], ::showVoice) } catch (e: Exception) { showError(e) }; showVoice() }
        if (stories.size == 1) play(0)
        else MaterialAlertDialogBuilder(this).setTitle("Play a story")
            .setItems(Array(stories.size) { "Story ${it + 1}" }) { _, i -> play(i) }.show()
    }

    private fun showVoice() {
        val v = voice ?: return
        val count = v.all().size
        findViewById<Button>(R.id.record).text = if (v.recording) "■ Stop recording" else "Record a story"
        findViewById<Button>(R.id.play).run {
            isEnabled = count > 0 && !v.recording
            text = when { v.playing -> "■ Stop"; count > 1 -> "Play stories ($count)"; else -> "Play story" }
        }
    }

    private fun save(changed: Item) = try {
        library.saveItem(changed)
        item = changed
    } catch (e: Exception) { showError(e) }

    private fun show() {
        index = index.coerceIn(item.shots.indices)
        val shot = item.shots[index]
        findViewById<Button>(R.id.prev).isEnabled = index > 0
        findViewById<Button>(R.id.next).isEnabled = index < item.shots.lastIndex
        findViewById<Button>(R.id.reject).text = if (shot.rejected) "Restore" else "Reject"
        val details = listOfNotNull(
            "${Role.label(shot.role)}, shot ${index + 1} of ${item.shots.size}", "${shot.frames.size} frames",
            shot.info["size"], shot.info["iso"]?.let { "ISO $it" }, if (shot.rejected) "REJECTED" else null,
        )
        findViewById<TextView>(R.id.info).text = details.joinToString(" · ")
        val view = findViewById<ZoomImageView>(R.id.image)
        view.setImageBitmap(null)
        loading?.cancel()
        loading = lifecycleScope.launch {
            view.setImageBitmap(withContext(Dispatchers.IO) { Images.decode(item.file(shot.bestFrame), 1) })
        }
    }
}
