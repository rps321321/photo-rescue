package app.photorescue

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import app.photorescue.core.Item
import app.photorescue.core.Role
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
    private val note by lazy { findViewById<EditText>(R.id.note) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_item)
        findViewById<Button>(R.id.prev).setOnClickListener { index--; show() }
        findViewById<Button>(R.id.next).setOnClickListener { index++; show() }
        findViewById<Button>(R.id.reject).setOnClickListener {
            val shots = item.shots.mapIndexed { i, s -> if (i == index) s.copy(rejected = !s.rejected) else s }
            save(item.copy(shots = shots))
            show()
        }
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
        item = library.loadItem(dir)?.takeIf { it.shots.isNotEmpty() } ?: return finish()
        title = item.label
        note.setText(item.note)
        show()
    }

    override fun onPause() {
        super.onPause()
        if (::item.isInitialized && note.text.toString() != item.note) save(item.copy(note = note.text.toString()))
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
