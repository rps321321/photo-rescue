package app.photorescue

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.Environment
import android.text.InputType
import android.util.LruCache
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import app.photorescue.core.Library
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

const val EXTRA_ALBUM = "album"
const val EXTRA_ITEM = "item"

/** Shared storage, so the photos survive the app being uninstalled and are visible over USB. */
val library = Library(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "PhotoRescue"))

fun count(n: Int, thing: String) = if (n == 1) "1 $thing" else "$n ${thing}s"

fun freeBytes(): Long = Environment.getExternalStorageDirectory().usableSpace

fun Context.prefs() = getSharedPreferences("settings", Context.MODE_PRIVATE)

/** RAW makes every frame about four times larger, so fewer are taken unless the user chose a number. */
fun Context.burst() = prefs().run { getInt(PREF_BURST, if (getBoolean(PREF_RAW_ON, false)) 3 else 5) }

object Images {
    private val decoding = Dispatchers.IO.limitedParallelism(2)
    private val cache = object : LruCache<String, Bitmap>(24 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount / 1024
    }

    fun decode(file: File, sample: Int): Bitmap? {
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = BitmapFactory.decodeFile(file.path, options) ?: return null
        val degrees = runCatching { ExifInterface(file).rotationDegrees }.getOrDefault(0)
        if (degrees == 0) return raw
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(degrees.toFloat()) }, true)
    }

    /** The camera's built-in thumbnail loads far faster than decoding 8 megapixels. */
    private fun small(file: File): Bitmap? {
        val exif = runCatching { ExifInterface(file) }.getOrNull()
        val thumb = exif?.thumbnailBitmap?.takeIf { it.width >= 300 || it.height >= 300 } ?: return decode(file, 8)
        val turn = Matrix().apply { postRotate(exif.rotationDegrees.toFloat()) }
        return Bitmap.createBitmap(thumb, 0, 0, thumb.width, thumb.height, turn, true)
    }

    fun thumbnail(owner: LifecycleOwner, view: ImageView, file: File?) {
        view.tag = file?.path
        view.setImageBitmap(file?.let { cache.get(it.path) })
        if (file == null || view.drawable != null && cache.get(file.path) != null) return
        owner.lifecycleScope.launch {
            val bitmap = withContext(decoding) { if (view.tag == file.path) small(file) else null } ?: return@launch
            cache.put(file.path, bitmap)
            if (view.tag == file.path) view.setImageBitmap(bitmap)
        }
    }
}

fun Activity.askText(title: String, initial: String, number: Boolean = false, done: (String) -> Unit) {
    val input = EditText(this).apply {
        // An old number is only shown as a hint, so that typing 3 on page 12 cannot give page 123.
        if (number) hint = initial else { setText(initial); setSelection(text.length) }
        inputType = if (number) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
    }
    val pad = (24 * resources.displayMetrics.density).toInt()
    val box = FrameLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(input) }
    MaterialAlertDialogBuilder(this).setTitle(title).setView(box)
        .setPositiveButton("OK") { _, _ -> input.text.toString().trim().takeIf { it.isNotEmpty() }?.let(done) }
        .setNegativeButton("Cancel", null).show()
    input.requestFocus()
}

fun Activity.showError(e: Throwable) {
    if (isFinishing || isDestroyed) return
    MaterialAlertDialogBuilder(this).setTitle("Something went wrong")
        .setMessage(e.message ?: e.javaClass.simpleName).setPositiveButton("OK", null).show()
}
