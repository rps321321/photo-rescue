package app.photorescue

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.photorescue.core.Album
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class MainActivity : AppCompatActivity() {
    private class Row(val album: Album, val photos: Int, val pages: Int, val cover: File?, val changed: Long)

    private var rows = emptyList<Row>()
    private var updateCheck: Job? = null
    private var hidden = 0 // photo folders from an earlier installation that we may not read yet

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        findViewById<RecyclerView>(R.id.list).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = Rows()
        }
        findViewById<View>(R.id.transfer).setOnClickListener { startActivity(Intent(this, TransferActivity::class.java)) }
        findViewById<View>(R.id.access).setOnClickListener { openFileAccess() }
        findViewById<View>(R.id.add).setOnClickListener {
            askText("Album name", "") { name ->
                lifecycleScope.launch {
                    try { open(withContext(Dispatchers.IO) { library.createAlbum(name) }) } catch (e: Exception) { showError(e) }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // Not while an update is already offered or downloading.
        if (updateCheck?.isActive != true && findViewById<View>(R.id.update).visibility != View.VISIBLE) updateCheck = checkForUpdate(asked = false)
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "Check for updates (this is ${Updater.installedName(this)})")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId != 1) return super.onOptionsItemSelected(item)
        checkForUpdate(asked = true)
        return true
    }

    /** Runs each time this screen opens. Being offline is normal, so that is only mentioned when the user asked. */
    private fun checkForUpdate(asked: Boolean) = lifecycleScope.launch {
        try {
            val update = withContext(Dispatchers.IO) { Updater.check(applicationContext) }
            if (update != null) offer(update)
            else if (asked) Toast.makeText(this@MainActivity, "You have the latest version.", Toast.LENGTH_LONG).show()
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            val offline = e is UnknownHostException || e is ConnectException || e is SocketTimeoutException
            if (asked) showError(if (offline) IOException("Connect to the internet, then try again.") else e)
        }
    }

    private fun offer(update: Update) = findViewById<Button>(R.id.update).run {
        visibility = View.VISIBLE
        text = "Install update ${update.name}"
        setOnClickListener {
            isEnabled = false
            text = "Downloading update…"
            lifecycleScope.launch {
                try {
                    val apk = withContext(Dispatchers.IO) { Updater.download(applicationContext, update) }
                    if (!packageManager.canRequestPackageInstalls()) {
                        Toast.makeText(this@MainActivity, "If asked, switch on Allow, go back, and tap Install update again.", Toast.LENGTH_LONG).show()
                    }
                    Updater.install(this@MainActivity, apk)
                } catch (e: CancellationException) { throw e } catch (e: Exception) { showError(e) }
                isEnabled = true
                text = "Install update ${update.name}"
            }
        }
    }

    private fun openFileAccess() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        } catch (e: ActivityNotFoundException) {
            try { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } catch (e: ActivityNotFoundException) { showError(e) }
        }
    }

    private fun open(album: Album) =
        startActivity(Intent(this, AlbumActivity::class.java).putExtra(EXTRA_ALBUM, album.dir.name))

    override fun onResume() {
        super.onResume()
        val access = Environment.isExternalStorageManager()
        findViewById<View>(R.id.access).visibility = if (access) View.GONE else View.VISIBLE
        lifecycleScope.launch {
            hidden = if (access) 0 else withContext(Dispatchers.IO) { library.unreadable().size }
            rows = withContext(Dispatchers.IO) {
                library.hideFromGallery() // for albums made by an earlier version
                library.albums().map { album ->
                    val sum = library.summary(album)
                    Row(album, sum.photos, sum.pages, sum.cover?.let { i -> i.cover?.let { i.file(it.bestFrame) } }, sum.changed)
                }
            }
            findViewById<RecyclerView>(R.id.list).adapter?.notifyDataSetChanged()
            findViewById<View>(R.id.empty).visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            val photos = rows.sumOf { it.photos }
            findViewById<TextView>(R.id.total).text = "${count(photos, "photo")} saved"
            findViewById<TextView>(R.id.status).text = status()
        }
    }

    private fun status(): String {
        val free = freeBytes()
        val lastCopy = prefs().getLong(PREF_LAST_COPY, 0)
        val copy = when {
            rows.sumOf { it.photos } == 0 -> ""
            lastCopy == 0L -> "\n⚠ No second copy yet. If this phone is lost, so are these photos."
            rows.any { it.changed > lastCopy } -> "\n⚠ Something was added or changed since your last second copy."
            else -> "\nSecond copy made ${DateUtils.getRelativeTimeSpanString(lastCopy)}."
        }
        val room = (free - MIN_FREE).coerceAtLeast(0) / (burst() * prefs().getLong(PREF_FRAME_BYTES, 4_500_000L).coerceAtLeast(1))
        return "Room for about $room more (${Formatter.formatFileSize(this, free)} free)$copy" +
            if (hidden > 0) "\n⚠ $hidden earlier photos are safe but hidden. Tap Allow file access." else ""
    }

    private inner class Rows : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) =
            object : RecyclerView.ViewHolder(layoutInflater.inflate(R.layout.row_album, parent, false)) {}
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val row = rows[position]
            holder.itemView.findViewById<TextView>(R.id.title).text = row.album.title
            holder.itemView.findViewById<TextView>(R.id.detail).text = "${count(row.photos, "photo")} · ${count(row.pages, "page")}"
            Images.thumbnail(this@MainActivity, holder.itemView.findViewById<ImageView>(R.id.thumb), row.cover)
            holder.itemView.setOnClickListener { open(row.album) }
        }
    }
}
