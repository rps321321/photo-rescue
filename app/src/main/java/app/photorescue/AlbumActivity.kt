package app.photorescue

import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.photorescue.core.Album
import app.photorescue.core.Item
import app.photorescue.core.Role
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class AlbumActivity : AppCompatActivity() {
    private lateinit var album: Album
    private var items = emptyList<Item>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        album = library.album(intent.getStringExtra(EXTRA_ALBUM).orEmpty()) ?: return finish()
        title = album.title
        setContentView(R.layout.activity_album)
        findViewById<RecyclerView>(R.id.list).apply {
            layoutManager = GridLayoutManager(this@AlbumActivity, 3)
            adapter = Cells()
        }
        findViewById<View>(R.id.shoot).setOnClickListener {
            startActivity(Intent(this, CaptureActivity::class.java).putExtra(EXTRA_ALBUM, album.dir.name))
        }
    }

    override fun onResume() { super.onResume(); refresh() }

    private fun refresh() = lifecycleScope.launch {
        items = withContext(Dispatchers.IO) { library.items(album) }
        findViewById<RecyclerView>(R.id.list).adapter?.notifyDataSetChanged()
        findViewById<TextView>(R.id.summary).text =
            if (items.isEmpty()) "Start with page 1. Take the whole page first, then each photo on it."
            else "${count(items.count { !it.isOverview }, "photo")} on ${count(items.distinctBy { it.page }.size, "page")}"
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "Rename album")
        menu.add(0, 2, 0, "Delete rejected shots")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            1 -> askText("Album name", album.title) { name ->
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) { library.renameAlbum(album, name) }
                        album = album.copy(title = name)
                        title = name
                    } catch (e: Exception) { showError(e) }
                }
            }
            2 -> confirmDelete()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun confirmDelete() = lifecycleScope.launch {
        val items = withContext(Dispatchers.IO) { library.items(album) }
        val rejected = items.flatMap { i -> i.deletable.map { i to it } }
        val kept = items.sumOf { i -> i.shots.count { it.rejected } } - rejected.size
        val keptText = if (kept == 0) "" else "\n\n${count(kept, "rejected shot")} may be the only picture of something, so nothing happens to ${if (kept == 1) "it" else "them"}."
        val dialog = MaterialAlertDialogBuilder(this@AlbumActivity).setTitle("Delete rejected shots")
        if (rejected.isEmpty()) {
            dialog.setMessage("There is nothing to delete.$keptText").setPositiveButton("OK", null).show()
            return@launch
        }
        val bytes = rejected.sumOf { (item, shot) -> shot.frames.sumOf { item.file(it).length() + if (it.raw.isEmpty()) 0 else File(item.dir, it.raw).length() } }
        dialog.setMessage("Permanently delete ${count(rejected.size, "rejected shot")} and free ${Formatter.formatFileSize(this@AlbumActivity, bytes)}? This cannot be undone.$keptText")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                lifecycleScope.launch {
                    try { withContext(Dispatchers.IO) { library.deleteRejected(album) } } catch (e: Exception) { showError(e) }
                    refresh()
                }
            }.show()
    }

    private inner class Cells : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = items.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) =
            object : RecyclerView.ViewHolder(layoutInflater.inflate(R.layout.cell_item, parent, false)) {}
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val item = items[position]
            val good = item.shots.filter { !it.rejected }
            val extra = when {
                item.shots.isNotEmpty() && good.isEmpty() -> "\n⚠ needs a retake"
                good.any { it.role == Role.RECOVERED } -> "\n⚠ interrupted, check it"
                good.any { it.role == Role.BACK } -> "\nwith back"
                else -> ""
            }
            holder.itemView.alpha = if (good.isEmpty()) 0.5f else 1f
            holder.itemView.findViewById<TextView>(R.id.title).text = item.label + extra
            Images.thumbnail(this@AlbumActivity, holder.itemView.findViewById(R.id.thumb), item.cover?.let { item.file(it.bestFrame) })
            holder.itemView.setOnClickListener {
                startActivity(
                    Intent(this@AlbumActivity, ItemActivity::class.java)
                        .putExtra(EXTRA_ALBUM, album.dir.name).putExtra(EXTRA_ITEM, item.dir.name),
                )
            }
        }
    }
}
