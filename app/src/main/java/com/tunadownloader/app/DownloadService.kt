package com.tunadownloader.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.MutableLiveData
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Shared download state observed by MainActivity; survives the activity being closed. */
object DownloadState {
    val progress = MutableLiveData(0)
    val status = MutableLiveData<String?>(null)
    val busy = MutableLiveData(false)
    val running = AtomicBoolean(false)
}

/** Foreground service so downloads keep running when the app is closed or in the background. */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var lastNotifiedPct = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val url = intent?.getStringExtra(EXTRA_URL)
        val isPrivate = intent?.getBooleanExtra(EXTRA_PRIVATE, false) ?: false
        if (url == null || !DownloadState.running.compareAndSet(false, true)) {
            if (!DownloadState.running.get()) stopSelf(startId)
            return START_NOT_STICKY
        }

        createChannel()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, buildNotification("Đang chuẩn bị tải...", 0, true), type)
        DownloadState.busy.postValue(true)

        scope.launch {
            try {
                runDownload(url, isPrivate)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                finish("Tải thất bại: ${e.message}")
            } finally {
                DownloadState.running.set(false)
                DownloadState.busy.postValue(false)
                ServiceCompat.stopForeground(this@DownloadService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun runDownload(url: String, isPrivate: Boolean) {
        val igCookies = File(filesDir, "ig_cookies.txt")
        val fbCookies = File(filesDir, "fb_cookies.txt")
        val downloadDir = if (isPrivate) {
            File(filesDir, "private_media")
        } else {
            File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "SocialDownloader"
            )
        }
        val destLabel = if (isPrivate) "Kho riêng" else "Downloads/SocialDownloader"
        if (!downloadDir.exists()) downloadDir.mkdirs()

        if (isFacebookPhotoUrl(url)) {
            val fb = MediaFallback(applicationContext).download(url, downloadDir)
            if (fb.files.isNotEmpty()) {
                finish(fb.note ?: "Đã tải xong ${fb.files.size} ảnh vào $destLabel", done = true)
                return
            }
        }

        try {
            val request = YoutubeDLRequest(url).apply {
                addOption("-o", "${downloadDir.absolutePath}/%(title).80s.%(ext)s")
                addOption("-f", "bestvideo[vcodec^=avc][ext=mp4]+bestaudio[ext=m4a]/best[vcodec^=avc][ext=mp4]/best[ext=mp4]/best")
                addOption("-N", "8")
                addOption("--merge-output-format", "mp4")
                addOption("--remux-video", "mp4")
                addOption("--postprocessor-args", "ffmpeg:-movflags +faststart")
                addOption("--downloader", "http,https:libaria2c.so")
                addOption("--downloader-args", "aria2c:-x 16 -s 16 -k 1M --file-allocation=none")
                if (url.contains("instagram.com", ignoreCase = true) && igCookies.exists()) {
                    addOption("--cookies", igCookies.absolutePath)
                } else if (url.contains("facebook.com", ignoreCase = true) && fbCookies.exists()) {
                    addOption("--cookies", fbCookies.absolutePath)
                }
            }
            YoutubeDL.getInstance().execute(request) { progress, eta, _ ->
                if (progress >= 0f) report(progress.toInt().coerceIn(0, 100), "Đang tải: ${progress.toInt()}% (còn ${eta}s)")
            }
            if (!isPrivate) scanDir(downloadDir)
            finish("Tải xong! Đã lưu tại $destLabel", done = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            report(0, "Đang thử chế độ dự phòng (video / ảnh)...")
            val fallback = MediaFallback(applicationContext).download(url, downloadDir)

            var hlsError: String? = null
            val outBase = "video_${System.currentTimeMillis()}"
            val hlsTail = ArrayDeque<String>()
            val hlsSuccess = fallback.streamUrl?.let { streamUrl ->
                try {
                    val hlsReq = YoutubeDLRequest(streamUrl).apply {
                        addOption("-o", "${downloadDir.absolutePath}/$outBase.%(ext)s")
                        addOption("-f", "best[ext=mp4]/best")
                        addOption("--merge-output-format", "mp4")
                        addOption("--remux-video", "mp4")
                        addOption("--fixup", "force")
                        addOption("--no-hls-use-mpegts")
                        addOption("--postprocessor-args", "ffmpeg:-movflags +faststart")
                        addOption("-N", "8")
                        addOption("--referer", url)
                        addOption("--user-agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Mobile Safari/537.36")
                        if (!fallback.cookieHeader.isNullOrBlank()) {
                            addOption("--add-header", "Cookie:${fallback.cookieHeader}")
                        }
                    }
                    YoutubeDL.getInstance().execute(hlsReq) { progress, eta, line ->
                        if (line.isNotBlank()) {
                            if (hlsTail.size >= 5) hlsTail.removeFirst()
                            hlsTail.addLast(line.trim().take(120))
                        }
                        if (progress >= 0f) report(progress.toInt().coerceIn(0, 100), "Đang tải video: ${progress.toInt()}% (còn ${eta}s)")
                    }
                    if (!isPrivate) scanDir(downloadDir)
                    true
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    hlsError = ex.message
                    false
                }
            } ?: false

            when {
                hlsSuccess -> {
                    val rawFile = downloadDir.listFiles()?.firstOrNull { it.name.startsWith(outBase) }
                    val cleanTs = if (rawFile != null) stripFakePngToTs(rawFile) else null
                    val remuxError = arrayOfNulls<String>(1)
                    val outFile = when {
                        cleanTs != null -> {
                            report(100, "Đang đóng gói lại MP4 (faststart)...")
                            remuxTsToMp4(cleanTs, remuxError) ?: cleanTs
                        }
                        else -> rawFile
                    }
                    if (!isPrivate && outFile != null && outFile != rawFile) scanDir(downloadDir)
                    val diag = outFile?.let { file ->
                        val hdr = ByteArray(12).also { buf -> runCatching { file.inputStream().use { s -> s.read(buf) } } }
                        val ext = detectMediaExtension(hdr, "")
                        val mb = file.length() / (1024 * 1024)
                        val note = when {
                            cleanTs != null && outFile != cleanTs -> "đã gỡ PNG giả + remux MP4 -> "
                            cleanTs != null -> "đã gỡ PNG giả (TS, remux lỗi: ${remuxError[0] ?: "?"}) -> "
                            else -> ""
                        }
                        " (${note}${file.name}, ${mb}MB, format=${ext ?: "hex:" + hdr.take(4).joinToString("") { "%02x".format(it) }})"
                    }.orEmpty()
                    finish("Tải video xong!$diag", done = true)
                }
                fallback.files.isNotEmpty() -> finish(
                    fallback.note ?: "Đã tải xong ${fallback.files.size} file vào $destLabel",
                    done = true
                )
                else -> finish("Tải thất bại: ${hlsError ?: e.message}" + if (hlsTail.isNotEmpty()) "\n${hlsTail.joinToString("\n")}" else "")
            }
        }
    }

    private fun report(pct: Int, text: String) {
        DownloadState.progress.postValue(pct)
        DownloadState.status.postValue(text)
        if (pct != lastNotifiedPct) {
            lastNotifiedPct = pct
            notify(buildNotification(text, pct, false))
        }
    }

    private fun finish(text: String, done: Boolean = false) {
        if (done) DownloadState.progress.postValue(100)
        DownloadState.status.postValue(text)
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(if (done) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
            .setContentTitle("TunaDownloader")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openAppIntent())
            .setAutoCancel(true)
            .build()
        notify(n, NOTIF_DONE_ID)
    }

    /**
     * Streaming sites sometimes disguise MPEG-TS HLS segments with a fake PNG/JPG header
     * on every segment. Strips all fake headers across the entire file into a clean .ts file.
     */
    private fun stripFakePngToTs(file: File): File? {
        return runCatching {
            val head = ByteArray(16)
            val read = file.inputStream().use { it.read(head) }
            if (read < 4) return null
            val isPng = head[0] == 0x89.toByte() && head[1] == 0x50.toByte() &&
                head[2] == 0x4E.toByte() && head[3] == 0x47.toByte()
            val isJpg = head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() && head[2] == 0xFF.toByte()
            if (!isPng && !isJpg) return null

            val tsFile = File(file.parentFile, file.nameWithoutExtension + ".ts")
            file.inputStream().buffered(256 * 1024).use { input ->
                tsFile.outputStream().buffered(256 * 1024).use { output ->
                    stripFakeHeadersFromTsStream(input, output)
                }
            }
            if (tsFile.length() == 0L) {
                tsFile.delete()
                return null
            }
            file.delete()
            tsFile
        }.getOrNull()
    }

    /** Remuxes a clean MPEG-TS file into a faststart MP4 with a full seek index via bundled ffmpeg. */
    private fun remuxTsToMp4(tsFile: File, errOut: Array<String?>): File? {
        val pkgDir = File(noBackupFilesDir, "youtubedl-android/packages/ffmpeg/usr")
        val extractedBin = File(pkgDir, "bin/ffmpeg")
        val nativeBin = File(applicationInfo.nativeLibraryDir, "libffmpeg.so")
        val ffmpegBin = when {
            extractedBin.exists() -> extractedBin
            nativeBin.exists() -> nativeBin
            else -> {
                errOut[0] = "không thấy ffmpeg"
                return null
            }
        }
        val mp4File = File(tsFile.parentFile, tsFile.nameWithoutExtension + ".mp4")
        return try {
            val cmd = listOf(
                ffmpegBin.absolutePath, "-y",
                "-i", tsFile.absolutePath,
                "-c", "copy",
                "-bsf:a", "aac_adtstoasc",
                "-movflags", "+faststart",
                mp4File.absolutePath
            )
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            val packagesDir = File(noBackupFilesDir, "youtubedl-android/packages")
            val ldPaths = listOf(
                File(pkgDir, "lib"),
                File(packagesDir, "python/usr/lib"),
                File(packagesDir, "aria2c/usr/lib"),
                File(applicationInfo.nativeLibraryDir)
            ).filter { it.exists() }.joinToString(":") { it.absolutePath }
            pb.environment()["LD_LIBRARY_PATH"] = ldPaths
            val proc = pb.start()
            val output = proc.inputStream.bufferedReader().readText()
            val code = proc.waitFor()
            if (code == 0 && mp4File.exists() && mp4File.length() > 0L) {
                tsFile.delete()
                mp4File
            } else {
                errOut[0] = "exit=$code ${output.takeLast(160).trim()}"
                mp4File.delete()
                null
            }
        } catch (e: Exception) {
            errOut[0] = e.message
            mp4File.delete()
            null
        }
    }

    private fun scanDir(dir: File) {
        dir.listFiles()?.forEach {
            MediaScannerConnection.scanFile(applicationContext, arrayOf(it.absolutePath), null, null)
        }
    }

    private fun notify(n: Notification, id: Int = NOTIF_ID) {
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(id, n)
    }

    private fun buildNotification(text: String, pct: Int, indeterminate: Boolean): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("TunaDownloader")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, pct, indeterminate)
            .setContentIntent(openAppIntent())
            .build()

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Tải xuống", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_PRIVATE = "private"
        private const val CHANNEL_ID = "downloads"
        private const val NOTIF_ID = 1001
        private const val NOTIF_DONE_ID = 1002
    }
}
