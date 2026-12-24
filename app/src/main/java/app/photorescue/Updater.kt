package app.photorescue

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import app.photorescue.core.Library
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class Update(val name: String, val sha256: String)

/** Downloads new versions from GitHub Releases. Android itself refuses any APK not signed with our key. */
object Updater {
    private const val RELEASES = "https://github.com/rps321321/photo-rescue/releases"

    fun installedName(context: Context): String = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()

    /** Returns the newer version, or null when this one is current. */
    fun check(context: Context): Update? {
        val json = JSONObject(open("$RELEASES/latest/download/version.json") { it.readBytes().decodeToString() })
        val installed = context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
        return if (json.getLong("versionCode") > installed) Update(json.getString("versionName"), json.getString("sha256")) else null
    }

    fun download(context: Context, update: Update): File {
        val file = File(File(context.cacheDir, "updates").apply { mkdirs() }, "PhotoRescue.apk")
        open("$RELEASES/download/v${update.name}/PhotoRescue.apk") { input -> file.outputStream().use { input.copyTo(it) } }
        if (Library.sha256(file) != update.sha256) {
            file.delete()
            throw IOException("The update did not download correctly. Please try again.")
        }
        return file
    }

    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
        context.startActivity(
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
        )
    }

    private fun <T> open(url: String, read: (java.io.InputStream) -> T): T {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        try {
            if (connection.responseCode != 200) throw IOException("The update server answered ${connection.responseCode}.")
            return connection.inputStream.use(read)
        } finally { connection.disconnect() }
    }
}
