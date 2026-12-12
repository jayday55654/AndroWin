package com.jayday.androwin

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.webkit.CookieManager
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Downloads the two install media files the VM needs.
 *
 * Two paths, one state:
 *  - a background HttpURLConnection stream that writes `<name>.tmp` and renames it
 *    only after the last byte, so a broken download never looks finished;
 *  - the Android DownloadManager, used when the direct stream is refused. A
 *    BroadcastReceiver for ACTION_DOWNLOAD_COMPLETE moves the finished file into
 *    the target folder.
 *
 * Progress goes to [progress] as 0f..1f, or null while the size is unknown.
 */
object IsoDownloadManager {

    const val VIRTIO_URL =
        "https://fedorapeople.org/groups/virt/virtio-win/direct-downloads/stable-virtio/virtio-win.iso"
    const val VIRTIO_FILE = "virtio-win.iso"
    const val WINDOWS_FILE = "windows11_arm64.iso"

    /** The VirtIO ISO needs 1.5 GB free. */
    const val MIN_VIRTIO_FREE = 1536L * 1024L * 1024L

    /** The Windows 11 ARM64 ISO needs 8 GB free. */
    const val MIN_WINDOWS_FREE = 8L * 1024L * 1024L * 1024L

    private const val GB = 1024L * 1024L * 1024L
    private const val MB = 1024L * 1024L
    private const val BUFFER = 1 shl 20
    private const val CONNECT_TIMEOUT_MS = 30_000
    private const val READ_TIMEOUT_MS = 60_000
    private const val EMIT_INTERVAL_MS = 500L
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; arm64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    /** Progress of the active download, 0f..1f, or null when unknown. */
    private val _progress = MutableStateFlow<Float?>(null)
    val progress: StateFlow<Float?> = _progress.asStateFlow()

    /** One record for the UI: file name, progress, message, active flag. */
    data class IsoStatus(
        val fileName: String = "",
        val progress: Float? = null,
        val message: String = "",
        val active: Boolean = false
    )

    private val _status = MutableStateFlow(IsoStatus())
    val status: StateFlow<IsoStatus> = _status.asStateFlow()

    @Volatile
    private var busy = false

    /** Direct download of the official stable Fedora VirtIO-Win ISO. */
    suspend fun downloadVirtioIso(context: Context, targetDir: File): Boolean =
        download(
            context = context,
            url = VIRTIO_URL,
            targetDir = targetDir,
            fileName = VIRTIO_FILE,
            requiredFree = MIN_VIRTIO_FREE,
            label = "VirtIO drivers",
            referer = null,
            userAgent = null
        )

    /** Streams a direct Windows 11 ARM64 ISO link, e.g. one taken from the WebView. */
    suspend fun captureWindowsIsoFromUrl(
        context: Context,
        url: String,
        targetDir: File,
        userAgent: String? = null
    ): Boolean {
        if (url.isBlank()) {
            publish(WINDOWS_FILE, null, "The download link is empty.", false)
            return false
        }
        return download(
            context = context,
            url = url,
            targetDir = targetDir,
            fileName = WINDOWS_FILE,
            requiredFree = MIN_WINDOWS_FREE,
            label = "Windows 11 ARM64 ISO",
            referer = "https://www.microsoft.com/software-download/windows11arm64",
            userAgent = userAgent
        )
    }

    /** Clears the progress bar after the UI has shown the result. */
    fun reset() {
        if (busy) return
        _progress.value = null
        _status.value = IsoStatus()
    }

    // -----------------------------------------------------------------------
    // Core download
    // -----------------------------------------------------------------------

    private suspend fun download(
        context: Context,
        url: String,
        targetDir: File,
        fileName: String,
        requiredFree: Long,
        label: String,
        referer: String?,
        userAgent: String?
    ): Boolean = withContext(Dispatchers.IO) {
        synchronized(this@IsoDownloadManager) {
            if (busy) {
                publish(fileName, null, "Another download is already running.", true)
                return@withContext false
            }
            busy = true
        }

        try {
            if (!targetDir.exists() && !targetDir.mkdirs()) {
                publish(fileName, null, "Cannot create ${targetDir.absolutePath}.", false)
                return@withContext false
            }

            val free = AndroWinPaths.freeBytes(targetDir)
            if (free < requiredFree) {
                publish(
                    fileName, null,
                    "Not enough space. Need ${requiredFree / GB} GB free, found ${free / GB} GB.", false
                )
                return@withContext false
            }

            val destination = File(targetDir, fileName)
            val temp = File(targetDir, "$fileName.tmp")
            if (temp.exists() && !temp.delete()) {
                publish(fileName, null, "Cannot replace ${temp.name}.", false)
                return@withContext false
            }

            publish(fileName, 0f, "Downloading $label...", true)

            try {
                streamToFile(url, temp, fileName, label, referer, userAgent)
            } catch (t: Throwable) {
                temp.delete()
                // The server refused the direct stream: hand the URL to Android.
                if (enqueueWithSystemDownloader(context, url, targetDir, fileName, label)) {
                    publish(fileName, null, "The system download manager is fetching $fileName.", true)
                    return@withContext true
                }
                publish(fileName, null, "Download failed: ${t.message}", false)
                return@withContext false
            }

            if (!temp.isFile || temp.length() <= 0L) {
                temp.delete()
                publish(fileName, null, "Download failed: the file is empty.", false)
                return@withContext false
            }

            if (destination.exists()) destination.delete()
            if (!temp.renameTo(destination)) {
                try {
                    temp.copyTo(destination, overwrite = true)
                    temp.delete()
                } catch (t: Throwable) {
                    temp.delete()
                    publish(fileName, null, "Download failed while renaming: ${t.message}", false)
                    return@withContext false
                }
            }

            val size = destination.length()
            publish(
                fileName, 1f,
                "Saved ${destination.name} (${size / MB} MB) to ${destination.parentFile?.name ?: "ISO"}/.",
                false
            )
            true
        } finally {
            busy = false
        }
    }

    private fun streamToFile(
        url: String,
        temp: File,
        fileName: String,
        label: String,
        referer: String?,
        userAgent: String?
    ) {
        var connection: HttpURLConnection? = null
        try {
            connection = openConnection(url, referer, userAgent)
            val total = connection.contentLengthLong
            val input: InputStream = connection.inputStream
            var copied = 0L
            var lastPercent = -1
            var lastEmit = 0L

            input.use { source ->
                FileOutputStream(temp).use { output ->
                    val buffer = ByteArray(BUFFER)
                    while (true) {
                        val read = source.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read

                        val percent = if (total > 0) ((copied * 100L) / total).toInt() else -1
                        val now = System.currentTimeMillis()
                        if (percent != lastPercent || now - lastEmit >= EMIT_INTERVAL_MS) {
                            lastPercent = percent
                            lastEmit = now
                            val fraction = if (total > 0) {
                                (copied.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f)
                            } else {
                                null
                            }
                            val message = if (total > 0) {
                                "Downloading $label: $percent% (${copied / MB} of ${total / MB} MB)"
                            } else {
                                "Downloading $label: ${copied / MB} MB"
                            }
                            publish(fileName, fraction, message, true)
                        }
                    }
                }
            }
        } finally {
            connection?.disconnect()
        }
    }

    private fun openConnection(
        url: String,
        referer: String?,
        userAgent: String?
    ): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = true
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.setRequestProperty("User-Agent", userAgent ?: USER_AGENT)
        connection.setRequestProperty("Accept", "*/*")
        if (!referer.isNullOrBlank()) connection.setRequestProperty("Referer", referer)
        cookieFor(url)?.let { connection.setRequestProperty("Cookie", it) }
        connection.connect()

        val code = connection.responseCode
        if (code !in 200..299) {
            connection.disconnect()
            throw IOException("HTTP $code")
        }
        return connection
    }

    /** Microsoft links often work only with the WebView cookies. */
    private fun cookieFor(url: String): String? = try {
        CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }
    } catch (t: Throwable) {
        null
    }

    // -----------------------------------------------------------------------
    // Android DownloadManager fallback + BroadcastReceiver
    // -----------------------------------------------------------------------

    private fun enqueueWithSystemDownloader(
        context: Context,
        url: String,
        targetDir: File,
        fileName: String,
        label: String
    ): Boolean {
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
            ?: return false
        return try {
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle(fileName)
                .setDescription("AndroWin $label")
                .setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                .setDestinationInExternalFilesDir(context, null, "AndroWin/download/$fileName")
                .setAllowedOverMetered(true)
                .setAllowedOverRoaming(false)

            val id = manager.enqueue(request)
            val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(receiverContext: Context, intent: Intent) {
                    val finishedId = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
                    if (finishedId != id) return
                    try {
                        receiverContext.unregisterReceiver(this)
                    } catch (_: Throwable) {
                    }
                    finishSystemDownload(receiverContext, manager, id, targetDir, fileName)
                }
            }
            ContextCompat.registerReceiver(
                context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED
            )
            true
        } catch (t: Throwable) {
            publish(fileName, null, "Download failed: ${t.message}", false)
            false
        }
    }

    private fun finishSystemDownload(
        context: Context,
        manager: DownloadManager,
        id: Long,
        targetDir: File,
        fileName: String
    ) {
        val source = File(context.getExternalFilesDir(null), "AndroWin/download/$fileName")
        val succeeded = try {
            val cursor = manager.query(DownloadManager.Query().setFilterById(id))
            cursor?.use {
                if (!it.moveToFirst()) return@use false
                val index = it.getColumnIndex(DownloadManager.COLUMN_STATUS)
                index >= 0 && it.getInt(index) == DownloadManager.STATUS_SUCCESSFUL
            } ?: false
        } catch (t: Throwable) {
            source.isFile
        }

        if (!succeeded || !source.isFile) {
            publish(fileName, null, "The system download failed. Try again.", false)
            return
        }

        val destination = File(targetDir, fileName)
        val temp = File(targetDir, "$fileName.tmp")
        try {
            source.copyTo(temp, overwrite = true)
            source.delete()
            if (destination.exists()) destination.delete()
            if (!temp.renameTo(destination)) {
                temp.copyTo(destination, overwrite = true)
                temp.delete()
            }
            publish(fileName, 1f, "Saved ${destination.name} (${destination.length() / MB} MB).", false)
        } catch (t: Throwable) {
            temp.delete()
            publish(fileName, null, "Could not move the file: ${t.message}", false)
        }
    }

    private fun publish(fileName: String, fraction: Float?, message: String, active: Boolean) {
        _progress.value = fraction
        _status.value = IsoStatus(fileName, fraction, message, active)
    }
}
