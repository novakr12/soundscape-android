package io.github.novakr12.soundscape

import android.app.DownloadManager
import android.content.Context
import android.os.Environment
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.widget.Toast
import androidx.core.net.toUri

internal object WebDownloads {
    fun enqueue(context: Context, address: String, agent: String?, disposition: String?, kind: String?) {
        val uri = runCatching { address.toUri() }.getOrNull() ?: return
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return
        val name = URLUtil.guessFileName(address, disposition, kind)
        val request = DownloadManager.Request(uri)
            .setMimeType(kind)
            .setTitle(name)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
        CookieManager.getInstance().getCookie(address)?.takeIf { it.isNotEmpty() }?.let {
            request.addRequestHeader("Cookie", it)
        }
        if (!agent.isNullOrBlank()) request.addRequestHeader("User-Agent", agent)
        val queued = runCatching {
            context.getSystemService(DownloadManager::class.java).enqueue(request)
            true
        }.getOrDefault(false)
        if (queued) Toast.makeText(context, context.getString(R.string.downloading, name), Toast.LENGTH_SHORT).show()
    }
}
