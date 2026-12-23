package com.tunadownloader.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.webkit.CookieManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.MutableLiveData
import com.yausername.ffmpeg.FFmpeg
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
data class InteractiveSniffRequest(
    val pageUrl: String,
    val isPrivate: Boolean
)

object DownloadState {
    val progress = MutableLiveData(0)
    val status = MutableLiveData<String?>(null)
    val busy = MutableLiveData(false)
    val interactiveSniff = MutableLiveData<InteractiveSniffRequest?>(null)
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
        val directStreamUrl = intent?.getStringExtra(EXTRA_STREAM_URL)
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
                if (!directStreamUrl.isNullOrBlank()) {
                    runDirectSniffedStream(
                        pageUrl = url,
                        streamUrl = directStreamUrl,
                        referer = intent.getStringExtra(EXTRA_REFERER),
                        origin = intent.getStringExtra(EXTRA_ORIGIN),
                        userAgent = intent.getStringExtra(EXTRA_USER_AGENT),
                        cookieHeader = intent.getStringExtra(EXTRA_COOKIE),
                        isPrivate = isPrivate
                    )
                } else {
                    runDownload(url, isPrivate)
                }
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
        targetUrl: String,
        referer: String?,
        origin: String?,
        userAgent: String?,
        cookieFile: File?
    ) {
        if (!referer.isNullOrBlank()) req.addOption("--referer", referer)
        if (!userAgent.isNullOrBlank()) req.addOption("--user-agent", userAgent)
        if (!origin.isNullOrBlank()) req.addOption("--add-header", "Origin:$origin")
        // Always pass cookies as a domain-scoped Netscape file (never deprecated --add-header Cookie:...)
        if (cookieFile != null && cookieFile.exists() && cookieFile.length() > 0L) {
            req.addOption("--cookies", cookieFile.absolutePath)
        }
    }

    private fun resolveDomainCookieFile(targetUrl: String): File? {
        val name = resolveCookieFileNameForUrl(targetUrl) ?: return null
        return File(filesDir, name).takeIf { it.exists() && it.length() > 0L }
    }

    private fun createTempCookieFile(targetUrl: String, cookieHeader: String?): File? {
        if (cookieHeader.isNullOrBlank()) return null
        val domain = cookieDomainFromUrl(targetUrl) ?: return null
        return runCatching {
            val f = File(cacheDir, "tmp_cookies_${System.currentTimeMillis()}_${(100..999).random()}.txt")
            f.writeText(cookiesToNetscape(cookieHeader, domain))
            f
        }.getOrNull()
    }

    /** Validates video output has a real video track and size > 50 KB using MediaMetadataRetriever. */
    private fun hasValidVideoTrack(file: File): Boolean {
        if (!file.exists() || file.length() <= MIN_VIDEO_BYTES) return false
        val hdr = ByteArray(64).also { buf -> runCatching { file.inputStream().use { s -> s.read(buf) } } }
        val ext = detectMediaExtension(hdr, "")
        if (ext == null || ext in IMAGE_EXTS) return false
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
            hasVideo.equals("yes", ignoreCase = true)
        } catch (_: Exception) {
            // Fall back to magic-byte validation if retriever cannot parse a valid container
            ext in VIDEO_EXTS && file.length() > MIN_VIDEO_BYTES
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun formatSize(bytes: Long): String {
        val kb = bytes / 1024.0
        return if (kb >= 1024.0) "%.1fMB".format(kb / 1024.0) else "%.0fKB".format(kb)
    }

    private fun finishWithFiles(
        branch: String,
        resolvedUrl: String,
        files: List<File>,
        destLabel: String,
        isPrivate: Boolean,
        note: String? = null
    ) {
        if (!isPrivate) files.forEach { MediaScannerConnection.scanFile(applicationContext, arrayOf(it.absolutePath), null, null) }
        val total = files.sumOf { it.length() }
        val names = files.take(3).joinToString(", ") { it.name } + if (files.size > 3) " (+${files.size - 3})" else ""
        val summary = note ?: "Đã tải xong ${files.size} file ($names, ${formatSize(total)}) vào $destLabel\n[$branch] $resolvedUrl"
        finish(summary, done = true)
    }

    private suspend fun runDirectSniffedStream(
        pageUrl: String,
        streamUrl: String,
        referer: String?,
        origin: String?,
        userAgent: String?,
        cookieHeader: String?,
        isPrivate: Boolean
    ) {
        runCatching { FFmpeg.getInstance().init(applicationContext) }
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

        val outBase = "video_${System.currentTimeMillis()}"
        val ref = referer ?: pageUrl
        val orig = origin ?: originFromUrl(ref) ?: originFromUrl(pageUrl)
        val ua = userAgent ?: MediaFallback.DEFAULT_USER_AGENT
        val tempCookie = resolveDomainCookieFile(streamUrl) ?: createTempCookieFile(streamUrl, cookieHeader)
        val deleteTemp = tempCookie != null && tempCookie.parentFile == cacheDir
        val tail = ArrayDeque<String>()
        try {
            report(0, "Đã bắt được stream tương tác! Đang tải...")
            val req = YoutubeDLRequest(streamUrl).apply {
                addOption("-o", "${downloadDir.absolutePath}/$outBase.%(ext)s")
                addOption("-f", VIDEO_FORMAT_SPEC)
                addOption("--merge-output-format", "mp4")
                addOption("--remux-video", "mp4")
                addOption("--fixup", "force")
                if (streamUrl.contains(".m3u8", ignoreCase = true)) {
                    addOption("--no-hls-use-mpegts")
                }
                addOption("--postprocessor-args", "ffmpeg:-movflags +faststart")
                addOption("-N", "8")
                applySessionHeaders(this, streamUrl, ref, orig, ua, tempCookie)
            }
            YoutubeDL.getInstance().execute(req) { progress, eta, line ->
                pushTail(tail, line)
                if (progress >= 0f) report(progress.toInt().coerceIn(0, 100), "Đang tải video: ${progress.toInt()}% (còn ${eta}s)")
            }
            finalizeAndFinish(downloadDir, outBase, isPrivate, destLabel, "interactive-webview", pageUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            finish(
                buildString {
                    append("Tải stream tương tác thất bại: ${e.message}")
                    append("\nStream: ${streamUrl.take(120)} | Referer: $ref")
                    if (tail.isNotEmpty()) append("\n${tail.joinToString("\n")}")
                }
            )
        } finally {
            if (deleteTemp) runCatching { tempCookie?.delete() }
        }
    }

    private suspend fun runDownload(rawUrl: String, isPrivate: Boolean) {
        runCatching { FFmpeg.getInstance().init(applicationContext) }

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
        val url = when {
            isPinterestUrl(rawUrl) -> normalizePinterestUrl(fallbackHelper.resolveRedirectUrl(rawUrl)).first
            isTikTokUrl(rawUrl) -> fallbackHelper.resolveRedirectUrl(rawUrl)
            else -> rawUrl
        }

        // Photo-first routes: avoid yt-dlp video extractor grabbing wrong media or failing
        if (isFacebookPhotoUrl(url)) {
            val fb = fallbackHelper.download(url, downloadDir, allowImageOutput = true)
            if (fb.files.isNotEmpty()) {
                finishWithFiles(fb.branch, url, fb.files, destLabel, isPrivate, fb.note)
                return
            }
        }

        val tweetRef = extractTweetStatusRef(url)
        if (tweetRef != null && tweetRef.isPhotoUrl) {
            report(10, "Đang tải ảnh gốc X/Twitter (FxTwitter)...")
            val xRes = fallbackHelper.tryFxTwitterPhotos(url, downloadDir)
            if (xRes.files.isNotEmpty()) {
                finishWithFiles(xRes.branch, url, xRes.files, destLabel, isPrivate)
                return
            }
        }

        if (isPinterestUrl(url)) {
            report(10, "Đang phân tích dữ liệu Pinterest...")
            val pinRes = fallbackHelper.tryPinterest(url, downloadDir)
            if (pinRes.files.isNotEmpty()) {
                finishWithFiles(pinRes.branch, pinRes.resolvedUrl ?: url, pinRes.files, destLabel, isPrivate)
                return
            }
            if (pinRes.streamUrl != null) {
                val outBase = "video_${System.currentTimeMillis()}"
                val pinTail = ArrayDeque<String>()
                val pinOk = try {
                    val req = YoutubeDLRequest(pinRes.streamUrl).apply {
                        addOption("-o", "${downloadDir.absolutePath}/$outBase.%(ext)s")
                        addOption("-f", VIDEO_FORMAT_SPEC)
                        addOption("--merge-output-format", "mp4")
                        addOption("--remux-video", "mp4")
                        addOption("--postprocessor-args", "ffmpeg:-movflags +faststart")
                        addOption("-N", "8")
                        applySessionHeaders(
                            this,
                            targetUrl = pinRes.streamUrl,
                            referer = pinRes.referer ?: url,
                            origin = pinRes.origin ?: originFromUrl(url),
                            userAgent = pinRes.userAgent ?: MediaFallback.DEFAULT_USER_AGENT,
                            cookieFile = null
                        )
                    }
                    YoutubeDL.getInstance().execute(req) { progress, eta, line ->
                        pushTail(pinTail, line)
                        if (progress >= 0f) report(progress.toInt().coerceIn(0, 100), "Đang tải video Pinterest: ${progress.toInt()}% (còn ${eta}s)")
                    }
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (pinOk) {
                    finalizeAndFinish(downloadDir, outBase, isPrivate, destLabel, pinRes.branch, pinRes.resolvedUrl ?: url)
                    return
                }
            }
        }

        val pageOrigin = originFromUrl(url)
        val domainCookieFile = resolveDomainCookieFile(url)
        val primaryOutBase = "ytdlp_${System.currentTimeMillis()}"

        // Strategy 1: Primary yt-dlp + aria2c + unified merge format + domain-scoped Netscape cookie file
        val primaryTail = ArrayDeque<String>()
        val primaryError = try {
            val request = YoutubeDLRequest(url).apply {
                addOption("-o", "${downloadDir.absolutePath}/$primaryOutBase.%(ext)s")
                addOption("-f", VIDEO_FORMAT_SPEC)
                addOption("-N", "8")
                addOption("--merge-output-format", "mp4")
                addOption("--remux-video", "mp4")
                addOption("--postprocessor-args", "ffmpeg:-movflags +faststart")
                addOption("--downloader", "http,https:libaria2c.so")
                addOption("--downloader-args", "aria2c:-x 16 -s 16 -k 1M --file-allocation=none")
                applySessionHeaders(
                    this,
                    targetUrl = url,
                    referer = url,
                    origin = pageOrigin,
                    userAgent = MediaFallback.DEFAULT_USER_AGENT,
                    cookieFile = domainCookieFile
                )
            }
            YoutubeDL.getInstance().execute(request) { progress, eta, line ->
                pushTail(primaryTail, line)
                if (progress >= 0f) report(progress.toInt().coerceIn(0, 100), "Đang tải: ${progress.toInt()}% (còn ${eta}s)")
            }
            finalizeAndFinish(downloadDir, primaryOutBase, isPrivate, destLabel, "yt-dlp", url)
            return
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.message
        }

        // If X/Twitter says no video found, switch immediately to FxTwitter photo extraction
        val primaryCombined = (primaryError.orEmpty() + " " + primaryTail.joinToString(" "))
        if (tweetRef != null && primaryCombined.contains("no video could be found", ignoreCase = true)) {
            report(10, "Tweet chỉ có ảnh, đang tải qua FxTwitter...")
            val xRes = fallbackHelper.tryFxTwitterPhotos(url, downloadDir)
            if (xRes.files.isNotEmpty()) {
                finishWithFiles(xRes.branch, url, xRes.files, destLabel, isPrivate)
                return
            }
        }

        // If Pinterest failed with No video formats, route strictly to Pinterest Image Extractor (never WebView Sniffer)
        if (isPinterestUrl(url)) {
            val pinId = extractPinterestPinId(url)
            report(10, "Fallback -> Pinterest Image Extractor (Pin ${pinId ?: "board"})")
            val pinRes = fallbackHelper.tryPinterest(url, downloadDir)
            if (pinRes.files.isNotEmpty()) {
                finishWithFiles(pinRes.branch, pinRes.resolvedUrl ?: url, pinRes.files, destLabel, isPrivate)
                return
            }
            val pinHint = classifyDownloadError(primaryCombined)
            finish(
                buildString {
                    append("Tải thất bại: không lấy được ảnh/video Pinterest.")
                    if (pinHint != null) append("\n$pinHint")
                    append("\nFallback -> Pinterest Image Extractor (Pin ${pinId ?: "board"})")
                    if (!pinRes.trace.isNullOrBlank()) append("\n${pinRes.trace}")
                    append("\nResolved URL: $url")
                    if (primaryTail.isNotEmpty()) append("\n${primaryTail.joinToString("\n")}")
                }
            )
            return
        }

        // Strategy 2: Platform/WebView fallback (explicitly log Unsupported URL / No video formats trigger)
        val allowImages = isFacebookPhotoUrl(url) ||
            extractInstagramShortcode(url) != null ||
            isTikTokUrl(url) ||
            tweetRef != null
        val triggerReason = when {
            primaryCombined.contains("unsupported url", ignoreCase = true) -> "Unsupported URL"
            primaryCombined.contains("no video formats", ignoreCase = true) -> "No video formats"
            else -> "yt-dlp failed"
        }
        report(0, "Fallback -> WebView Sniffer ($triggerReason): đang quét luồng stream...")
        val fallback = fallbackHelper.download(url, downloadDir, allowImageOutput = allowImages)
        if (fallback.files.isNotEmpty() && fallback.streamUrl == null) {
            finishWithFiles(fallback.branch, fallback.resolvedUrl ?: url, fallback.files, destLabel, isPrivate, fallback.note)
            return
        }

        val outBase = "video_${System.currentTimeMillis()}"
        val streamUrl = fallback.streamUrl
        val referer = fallback.referer ?: url
        val origin = fallback.origin ?: originFromUrl(referer) ?: pageOrigin
        val userAgent = fallback.userAgent ?: MediaFallback.DEFAULT_USER_AGENT
        val cookieHeader = fallback.cookieHeader
        val hlsTail = ArrayDeque<String>()
        var streamError: String? = null
        val tempStreamCookieFile = if (streamUrl != null) {
            resolveDomainCookieFile(streamUrl) ?: createTempCookieFile(streamUrl, cookieHeader)
        } else {
            domainCookieFile
        }
        val shouldDeleteTempCookie = tempStreamCookieFile != null &&
            tempStreamCookieFile.parentFile == cacheDir

        try {
            val downloadedStream = if (streamUrl != null) {
                // Strategy 2a: yt-dlp with domain-scoped Netscape cookie file & unified format spec
                try {
                    val hlsReq = YoutubeDLRequest(streamUrl).apply {
                        addOption("-o", "${downloadDir.absolutePath}/$outBase.%(ext)s")
                        addOption("-f", VIDEO_FORMAT_SPEC)
                        addOption("--merge-output-format", "mp4")
                        addOption("--remux-video", "mp4")
                        addOption("--fixup", "force")
                        if (streamUrl.contains(".m3u8", ignoreCase = true)) {
                            addOption("--no-hls-use-mpegts")
                        }
                        addOption("--postprocessor-args", "ffmpeg:-movflags +faststart")
                        addOption("-N", "8")
                        applySessionHeaders(this, streamUrl, referer, origin, userAgent, tempStreamCookieFile)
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
                finalizeAndFinish(downloadDir, outBase, isPrivate, destLabel, fallback.branch, url)
                return
            }

            // Strategy 3: Native yt-dlp downloader (-N 8, no aria2c) with unified format spec
            val retryTarget = streamUrl ?: url
            report(0, "Đang thử tải lại (chế độ tương thích)...")
            val relaxedTail = ArrayDeque<String>()
            val retryCookie = if (retryTarget == url) domainCookieFile else tempStreamCookieFile
            val relaxedOk = try {
                val req = YoutubeDLRequest(retryTarget).apply {
                    addOption("-o", "${downloadDir.absolutePath}/$outBase.%(ext)s")
                    addOption("-f", VIDEO_FORMAT_SPEC)
                    addOption("--merge-output-format", "mp4")
                    addOption("--fixup", "force")
                    if (retryTarget.contains(".m3u8", ignoreCase = true)) {
                        addOption("--no-hls-use-mpegts")
                    }
                    addOption("--retries", "5")
                    addOption("--fragment-retries", "5")
                    addOption("-N", "8")
                    applySessionHeaders(this, retryTarget, referer, origin, userAgent, retryCookie)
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
                finalizeAndFinish(downloadDir, outBase, isPrivate, destLabel, "yt-dlp-retry", url)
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
                if (directFile != null && hasValidVideoTrack(directFile)) {
                    finishWithFiles("direct-http", url, listOf(directFile), destLabel, isPrivate)
                    return
                } else {
                    directFile?.delete()
                }
            }

            val combinedLog = buildString {
                append(primaryError.orEmpty()).append(' ')
                append(streamError.orEmpty()).append(' ')
                append(primaryTail.joinToString(" ")).append(' ')
                append(hlsTail.joinToString(" ")).append(' ')
                append(relaxedTail.joinToString(" "))
            }
            val errorHint = fallback.drmHint ?: classifyDownloadError(combinedLog)
            val diagTail = (relaxedTail.ifEmpty { hlsTail.ifEmpty { primaryTail } }).joinToString("\n")
            val msg = buildString {
                append("Tải thất bại: ${streamError ?: primaryError ?: "không rõ lỗi"}")
                if (errorHint != null) append("\n$errorHint")
                append("\nFallback -> WebView Sniffer ($triggerReason)")
                if (!fallback.trace.isNullOrBlank()) append("\n${fallback.trace}")
                if (streamUrl != null) append("\nStream: ${streamUrl.take(120)} | Referer: $referer")
                append("\nResolved URL: $url")
                if (diagTail.isNotBlank()) append("\n$diagTail")
            }
            finish(msg)
            // Offer Interactive WebView Dialog (1DM / Coc Coc style) when headless sniffer finds no stream
            if (fallback.needsInteractive && streamUrl == null) {
                DownloadState.interactiveSniff.postValue(InteractiveSniffRequest(url, isPrivate))
            }
        } finally {
            if (shouldDeleteTempCookie) {
                runCatching { tempStreamCookieFile?.delete() }
            }
        }
    }

    private fun pushTail(tail: ArrayDeque<String>, line: String) {
        if (line.isBlank()) return
        if (tail.size >= 5) tail.removeFirst()
        tail.addLast(line.trim().take(120))
    }

    private fun finalizeAndFinish(
        downloadDir: File,
        outBase: String,
        isPrivate: Boolean,
        destLabel: String,
        branch: String,
        resolvedUrl: String
    ) {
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
        if (outFile == null || !outFile.exists() || outFile.length() == 0L) {
            finish("Tải thất bại: không tạo được file video đầu ra.\n[$branch] $resolvedUrl")
            return
        }
        if (!hasValidVideoTrack(outFile)) {
            val badSize = formatSize(outFile.length())
            val badName = outFile.name
            outFile.delete()
            finish("Tải thất bại: tệp $badName ($badSize) không phải video hợp lệ hoặc quá nhỏ (có thể là ảnh thumbnail/trang lỗi).\n[$branch] $resolvedUrl")
            return
        }
        if (!isPrivate) scanDir(downloadDir)
        val note = when {
            cleanTs != null && outFile != cleanTs -> "đã gỡ PNG giả + remux MP4 -> "
            cleanTs != null -> "đã gỡ PNG giả (TS, remux lỗi: ${remuxError[0] ?: "?"}) -> "
            else -> ""
        }
        finish(
            "Tải video xong! (${note}${outFile.name}, ${formatSize(outFile.length())}) tại $destLabel\n[$branch] $resolvedUrl",
            done = true
        )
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
        const val EXTRA_STREAM_URL = "stream_url"
        const val EXTRA_REFERER = "referer"
        const val EXTRA_ORIGIN = "origin"
        const val EXTRA_USER_AGENT = "user_agent"
        const val EXTRA_COOKIE = "cookie"
        private const val VIDEO_FORMAT_SPEC = "bv*[ext=mp4]+ba[ext=m4a]/bv*+ba/b/bv"
        private const val MIN_VIDEO_BYTES = 50L * 1024L
        private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp")
        private val VIDEO_EXTS = setOf("mp4", "webm", "mov", "mkv", "ts")
        private const val CHANNEL_ID = "downloads"
        private const val NOTIF_ID = 1001
        private const val NOTIF_DONE_ID = 1002
    }
}
