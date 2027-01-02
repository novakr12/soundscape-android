package io.github.novakr12.soundscape

import android.Manifest
import android.app.Activity
import android.app.DownloadManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import org.json.JSONObject
import java.io.File
import java.util.concurrent.RejectedExecutionException

internal object WebDownloads {
    const val MAX_SHARED_BYTES = 10 * 1024 * 1024
    private const val MAX_SHARED_BASE64_CHARS = (MAX_SHARED_BYTES / 3 + 2) * 4
    private const val MAX_RETAINED_SHARED_FILES = 5
    private const val SHARED_DIR = "shared"

    fun isHttpAddress(address: String): Boolean {
        val scheme = runCatching { address.toUri().scheme?.lowercase() }.getOrNull()
        return scheme == "http" || scheme == "https"
    }

    fun needsLegacyStoragePermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED

    fun enqueue(context: Context, address: String, agent: String?, disposition: String?, kind: String?) {
        val uri = runCatching { address.toUri() }.getOrNull()
        val scheme = uri?.scheme?.lowercase()
        if (uri == null || (scheme != "http" && scheme != "https")) {
            Toast.makeText(context, R.string.download_unsupported, Toast.LENGTH_SHORT).show()
            return
        }
        val name = URLUtil.guessFileName(address, disposition, kind)
        val request = DownloadManager.Request(uri)
            .setMimeType(kind)
            .setTitle(name)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
        if (needsLegacyStoragePermission(context)) {
            request.setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, name)
        } else {
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
        }
        CookieManager.getInstance().getCookie(address)?.takeIf { it.isNotEmpty() }?.let {
            request.addRequestHeader("Cookie", it)
        }
        if (!agent.isNullOrBlank()) request.addRequestHeader("User-Agent", agent)
        val queued = runCatching {
            context.getSystemService(DownloadManager::class.java).enqueue(request)
            true
        }.getOrDefault(false)
        val message = if (queued) {
            context.getString(R.string.downloading, name)
        } else {
            context.getString(R.string.download_failed, name)
        }
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    internal fun sanitizeFileName(raw: String?, mimeType: String?): String {
        val base = raw.orEmpty()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(Regex("[\\u0000-\\u001f<>:\"|?*]"), "")
            .trim()
            .trimStart('.')
            .take(120)
        if (base.isNotEmpty()) return base
        val ext = when (mimeType?.lowercase()?.substringBefore(';')?.trim()) {
            "image/png" -> "png"
            "image/jpeg" -> "jpg"
            "image/webp" -> "webp"
            else -> "bin"
        }
        return "soundscape-share.$ext"
    }

    internal fun writeSharedFile(cacheDir: File, fileName: String, bytes: ByteArray): File {
        val dir = File(cacheDir, SHARED_DIR)
        dir.mkdirs()
        val existing = dir.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
        for (stale in existing.drop(MAX_RETAINED_SHARED_FILES - 1)) {
            runCatching { stale.delete() }
        }
        val target = File(dir, fileName)
        target.writeBytes(bytes)
        return target
    }

    fun shareFromPage(activity: Activity, jsonText: String?) {
        if (activity.isDestroyed || activity.isFinishing || jsonText.isNullOrBlank()) return
        val item = runCatching { JSONObject(jsonText) }.getOrNull() ?: return
        val encoded = item.optString("data")
        if (encoded.isEmpty() || encoded.length > MAX_SHARED_BASE64_CHARS) {
            Toast.makeText(activity, R.string.share_failed, Toast.LENGTH_SHORT).show()
            return
        }
        val mime = item.optString("type").takeIf { it.isNotBlank() } ?: "application/octet-stream"
        val name = sanitizeFileName(item.optString("name"), mime)
        val title = item.optString("title").takeIf { it.isNotBlank() }
        val app = activity.applicationContext
        try {
            Pools.io.execute {
                val uri = runCatching {
                    val bytes = Base64.decode(encoded, Base64.DEFAULT)
                    if (bytes.isEmpty() || bytes.size > MAX_SHARED_BYTES) return@runCatching null
                    val file = writeSharedFile(app.cacheDir, name, bytes)
                    FileProvider.getUriForFile(app, "${app.packageName}.files", file)
                }.getOrNull()
                activity.runOnUiThread {
                    if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                    if (uri == null) {
                        Toast.makeText(activity, R.string.share_failed, Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, uri)
                        if (title != null) putExtra(Intent.EXTRA_SUBJECT, title)
                        clipData = ClipData.newRawUri(name, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val chooser = Intent.createChooser(shareIntent, title ?: activity.getString(R.string.share_file))
                    runCatching { activity.startActivity(chooser) }.onFailure {
                        Toast.makeText(activity, R.string.share_failed, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            Toast.makeText(activity, R.string.share_failed, Toast.LENGTH_SHORT).show()
        }
    }
}
