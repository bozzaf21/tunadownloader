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
import android.webkit.CookieManager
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

    private fun applySessionHeaders(
        req: YoutubeDLRequest,
        referer: String?,
        origin: String?,
        userAgent: String?,
        cookieHeader: String?
    ) {
        if (!referer.isNullOrBlank()) req.addOption("--referer", referer)
        if (!userAgent.isNullOrBlank()) req.addOption("--user-agent", userAgent)
        if (!origin.isNullOrBlank()) req.addOption("--add-header", "Origin:$origin")
        if (!cookieHeader.isNullOrBlank()) req.addOption("--add-header", "Cookie:$cookieHeader")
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

        val fallbackHelper = MediaFallback(applicationContext)
        if (isFacebookPhotoUrl(url)) {
            val fb = fallbackHelper.download(url, downloadDir)
            if (fb.files.isNotEmpty()) {
                finish(fb.note ?: "Đã tải xong ${fb.files.size} ảnh vào $destLabel", done = true)
                return
            }
        }

        val pageOrigin = originFromUrl(url)
        val initialCookieHeader = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
        val cookieFile = when {
            url.contains("instagram.com", ignoreCase = true) && igCookies.exists() -> igCookies
            url.contains("facebook.com", ignoreCase = true) && fbCookies.exists() -> fbCookies
            else -> null
        }

        // Strategy 1: Primary yt-dlp + aria2c + avc/mp4 preference + forwarded session headers
        val primaryTail = ArrayDeque<String>()
        val primaryError = try {
            val request = YoutubeDLRequest(url).apply {
                addOption("-o", "${downloadDir.absolutePath}/%(title).80s.%(ext)s")
                addOption("-f", "bestvideo[vcodec^=avc][ext=mp4]+bestaudio[ext=m4a]/best[vcodec^=avc][ext=mp4]/best[ext=mp4]/best")
                addOption("-N", "8")
                addOption("--merge-output-format", "mp4")
                addOption("--remux-video", "mp4")
                addOption("--postprocessor-args", "ffmpeg:-movflags +faststart")
                addOption("--downloader", "http,https:libaria2c.so")
                addOption("--downloader-args", "aria2c:-x 16 -s 16 -k 1M --file-allocation=none")
                applySessionHeaders(
                    this,
                    referer = url,
                    origin = pageOrigin,
                    userAgent = MediaFallback.DEFAULT_USER_AGENT,
                    cookieHeader = if (cookieFile == null) initialCookieHeader else null
                )
                cookieFile?.let { addOption("--cookies", it.absolutePath) }
            }
            YoutubeDL.getInstance().execute(request) { progress, eta, line ->
                pushTail(primaryTail, line)
                if (progress >= 0f) report(progress.toInt().coerceIn(0, 100), "Đang tải: ${progress.toInt()}% (còn ${eta}s)")
            }
            if (!isPrivate) scanDir(downloadDir)
            finish("Tải xong! Đã lưu tại $destLabel", done = true)
            return
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.message
        }

        // Strategy 2: Deep fallback extraction (IG API / WebView sniffer / direct HTML+JSON-LD)
        report(0, "Đang dò luồng media nâng cao...")
        val fallback = fallbackHelper.download(url, downloadDir)
        if (fallback.files.isNotEmpty() && fallback.streamUrl == null) {
            finish(fallback.note ?: "Đã tải xong ${fallback.files.size} file vào $destLabel", done = true)
            return
        }

        val outBase = "video_${System.currentTimeMillis()}"
        val streamUrl = fallback.streamUrl
        val referer = fallback.referer ?: url
        val origin = fallback.origin ?: pageOrigin
        val userAgent = fallback.userAgent ?: MediaFallback.DEFAULT_USER_AGENT
        val cookieHeader = fallback.cookieHeader ?: initialCookieHeader
        val hlsTail = ArrayDeque<String>()
        var streamError: String? = null

        val downloadedStream = if (streamUrl != null) {
            // Strategy 2a: yt-dlp with forwarded headers & faststart remux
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
                    applySessionHeaders(this, referer, origin, userAgent, cookieHeader)
                }
                YoutubeDL.getInstance().execute(hlsReq) { progress, eta, line ->
                    pushTail(hlsTail, line)
                    if (progress >= 0f) report(progress.toInt().coerceIn(0, 100), "Đang tải video: ${progress.toInt()}% (còn ${eta}s)")
                }
                true
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                streamError = ex.message
                false
            }
        } else {
            false
        }

        if (downloadedStream) {
            finalizeAndFinish(downloadDir, outBase, isPrivate, destLabel)
            return
        }

        // Strategy 3: Relaxed format + native downloader (-N 8, no aria2c)
        val retryTarget = streamUrl ?: url
        report(0, "Đang thử tải lại (chế độ tương thích)...")
        val relaxedTail = ArrayDeque<String>()
        val relaxedOk = try {
            val req = YoutubeDLRequest(retryTarget).apply {
                addOption("-o", "${downloadDir.absolutePath}/$outBase.%(ext)s")
                addOption("-f", "best")
                addOption("--fixup", "force")
                addOption("--no-hls-use-mpegts")
                addOption("--retries", "5")
                addOption("--fragment-retries", "5")
                addOption("-N", "8")
                applySessionHeaders(
                    this,
                    referer = referer,
                    origin = origin,
                    userAgent = userAgent,
                    cookieHeader = if (retryTarget == url && cookieFile != null) null else cookieHeader
                )
                if (retryTarget == url) cookieFile?.let { addOption("--cookies", it.absolutePath) }
            }
            YoutubeDL.getInstance().execute(req) { progress, eta, line ->
                pushTail(relaxedTail, line)
                if (progress >= 0f) report(progress.toInt().coerceIn(0, 100), "Đang tải lại: ${progress.toInt()}% (còn ${eta}s)")
            }
            true
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            streamError = ex.message ?: streamError
            false
        }

        if (relaxedOk) {
            finalizeAndFinish(downloadDir, outBase, isPrivate, destLabel)
            return
        }

        // Strategy 4: Direct HTTP fallback if sniffed URL is a progressive file (not HLS/DASH manifest)
        if (streamUrl != null && !streamUrl.contains(".m3u8", ignoreCase = true) && !streamUrl.contains(".mpd", ignoreCase = true)) {
            val directFile = fallbackHelper.downloadDirectFile(
                mediaUrl = streamUrl,
                cookieHeader = cookieHeader,
                downloadDir = downloadDir,
                referer = referer,
                origin = origin,
                userAgent = userAgent
            )
            if (directFile != null) {
                finish("Tải video xong! (${directFile.name})", done = true)
                return
            }
        }

        if (fallback.files.isNotEmpty()) {
            finish(fallback.note ?: "Đã tải xong ${fallback.files.size} file vào $destLabel", done = true)
            return
        }

        val combinedLog = buildString {
            append(primaryError.orEmpty()).append(' ')
            append(streamError.orEmpty()).append(' ')
            append(primaryTail.joinToString(" ")).append(' ')
            append(hlsTail.joinToString(" ")).append(' ')
            append(relaxedTail.joinToString(" "))
        }
        val drmHint = fallback.drmHint ?: detectDrmHint(combinedLog)
        val diagTail = (relaxedTail.ifEmpty { hlsTail.ifEmpty { primaryTail } }).joinToString("\n")
        val msg = buildString {
            append("Tải thất bại: ${streamError ?: primaryError ?: "không rõ lỗi"}")
            if (drmHint != null) append("\n$drmHint")
            if (diagTail.isNotBlank()) append("\n$diagTail")
        }
        finish(msg)
    }

    private fun pushTail(tail: ArrayDeque<String>, line: String) {
        if (line.isBlank()) return
        if (tail.size >= 5) tail.removeFirst()
        tail.addLast(line.trim().take(120))
    }

    private fun finalizeAndFinish(downloadDir: File, outBase: String, isPrivate: Boolean, destLabel: String) {
        val rawFile = downloadDir.listFiles()?.firstOrNull {
            it.name.startsWith(outBase) && !it.name.endsWith(".part")
        }
        val cleanTs = if (rawFile != null) stripFakePngToTs(rawFile) else null
        val remuxError = arrayOfNulls<String>(1)
        val outFile = when {
            cleanTs != null -> {
                report(100, "Đang đóng gói lại MP4 (faststart)...")
                remuxTsToMp4(cleanTs, remuxError) ?: cleanTs
            }
            else -> rawFile
        }
        if (outFile != null && outFile.exists() && outFile.length() > 0L) {
            val hdr = ByteArray(64).also { buf -> runCatching { outFile.inputStream().use { s -> s.read(buf) } } }
            val ext = detectMediaExtension(hdr, "")
            if (ext == null) {
                outFile.delete()
                finish("Tải thất bại: tệp tải về không phải video/ảnh hợp lệ (có thể bị chặn hoặc trả trang lỗi HTML).")
                return
            }
            if (!isPrivate) scanDir(downloadDir)
            val mb = outFile.length() / (1024 * 1024)
            val note = when {
                cleanTs != null && outFile != cleanTs -> "đã gỡ PNG giả + remux MP4 -> "
                cleanTs != null -> "đã gỡ PNG giả (TS, remux lỗi: ${remuxError[0] ?: "?"}) -> "
                else -> ""
            }
            finish("Tải video xong! (${note}${outFile.name}, ${mb}MB, format=$ext) tại $destLabel", done = true)
        } else {
            if (!isPrivate) scanDir(downloadDir)
            finish("Tải video xong! Đã lưu tại $destLabel", done = true)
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
     * on every segment. Strips all fake headers across the entire file into a clean .ts file atomically.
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

            val partFile = File(file.parentFile, file.nameWithoutExtension + ".ts.part")
            val tsFile = File(file.parentFile, file.nameWithoutExtension + ".ts")
            file.inputStream().buffered(256 * 1024).use { input ->
                partFile.outputStream().buffered(256 * 1024).use { output ->
                    stripFakeHeadersFromTsStream(input, output)
                }
            }
            if (partFile.length() == 0L) {
                partFile.delete()
                return null
            }
            if (!partFile.renameTo(tsFile)) {
                partFile.delete()
                return null
            }
            file.delete()
            tsFile
        }.getOrNull()
    }

    /** Remuxes a clean MPEG-TS file into a faststart MP4 via bundled ffmpeg, writing to .part first for atomicity. */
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
        val partMp4 = File(tsFile.parentFile, tsFile.nameWithoutExtension + ".mp4.part")
        val mp4File = File(tsFile.parentFile, tsFile.nameWithoutExtension + ".mp4")
        return try {
            val cmd = listOf(
                ffmpegBin.absolutePath, "-y",
                "-i", tsFile.absolutePath,
                "-c", "copy",
                "-bsf:a", "aac_adtstoasc",
                "-movflags", "+faststart",
                "-f", "mp4",
                partMp4.absolutePath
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
            if (code == 0 && partMp4.exists() && partMp4.length() > 0L && partMp4.renameTo(mp4File)) {
                tsFile.delete()
                mp4File
            } else {
                errOut[0] = "exit=$code ${output.takeLast(160).trim()}"
                partMp4.delete()
                null
            }
        } catch (e: Exception) {
            errOut[0] = e.message
            partMp4.delete()
            null
        }
    }

    private fun scanDir(dir: File) {
        dir.listFiles()?.filterNot { it.name.endsWith(".part") }?.forEach {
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
