package com.tunadownloader.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : AppCompatActivity() {

    private lateinit var etUrl: EditText
    private lateinit var btnDownload: Button
    private lateinit var btnIgLogin: Button
    private lateinit var btnCopyLog: Button
    private lateinit var btnUpdate: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var tvStatus: TextView
    private var isInitialized = false

    private val igCookiesFile: File
        get() = File(filesDir, "ig_cookies.txt")
    private val fbCookiesFile: File
        get() = File(filesDir, "fb_cookies.txt")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etUrl = findViewById(R.id.etUrl)
        btnDownload = findViewById(R.id.btnDownload)
        btnIgLogin = findViewById(R.id.btnIgLogin)
        btnCopyLog = findViewById(R.id.btnCopyLog)
        btnUpdate = findViewById(R.id.btnUpdate)
        progressBar = findViewById(R.id.progressBar)
        tvStatus = findViewById(R.id.tvStatus)

        requestLegacyStorageIfNeeded()

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                YoutubeDL.getInstance().init(applicationContext)
                FFmpeg.getInstance().init(applicationContext)
                runCatching { Aria2c.getInstance().init(applicationContext) }
                withContext(Dispatchers.Main) {
                    tvStatus.text = "Đang kiểm tra cập nhật yt-dlp..."
                }
                // Non-fatal: keeps working offline or if GitHub rate-limits updates
                runCatching { YoutubeDL.getInstance().updateYoutubeDL(applicationContext) }
                withContext(Dispatchers.Main) {
                    isInitialized = true
                    val ver = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrDefault("?")
                    tvStatus.text = "Đã khởi tạo xong (v$ver). Sẵn sàng tải!"
                    handleIncomingIntent(intent)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    tvStatus.text = "Lỗi khởi tạo: ${e.message}"
                }
            }
        }

        btnDownload.setOnClickListener {
            if (!isInitialized) {
                tvStatus.text = "Đang khởi tạo thư viện, vui lòng đợi..."
                return@setOnClickListener
            }
            val url = extractUrl(etUrl.text.toString())
            if (url != null) {
                startDownload(url)
            } else {
                tvStatus.text = "Không tìm thấy đường link hợp lệ."
            }
        }

        btnIgLogin.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Chọn nền tảng đăng nhập")
                .setItems(arrayOf("Instagram", "Facebook", "Dán Cookie Instagram thủ công")) { _, which ->
                    when (which) {
                        0 -> showWebLoginDialog(
                            title = "Đăng nhập Instagram",
                            loginUrl = "https://www.instagram.com/accounts/login/?next=/",
                            cookieDomain = ".instagram.com",
                            requiredCookie = "sessionid=",
                            targetFile = igCookiesFile
                        )
                        1 -> showWebLoginDialog(
                            title = "Đăng nhập Facebook",
                            loginUrl = "https://m.facebook.com/login/",
                            cookieDomain = ".facebook.com",
                            requiredCookie = "c_user=",
                            targetFile = fbCookiesFile
                        )
                        else -> showManualCookieDialog()
                    }
                }
                .show()
        }

        btnCopyLog.setOnClickListener { copyDebugLog() }
        btnUpdate.setOnClickListener { checkAndInstallUpdate() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
            val url = extractUrl(sharedText) ?: return
            etUrl.setText(url)
            if (isInitialized) {
                startDownload(url)
            }
        }
    }

    private fun requestLegacyStorageIfNeeded() {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            val perm = Manifest.permission.WRITE_EXTERNAL_STORAGE
            if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(perm), 1001)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showWebLoginDialog(
        title: String,
        loginUrl: String,
        cookieDomain: String,
        requiredCookie: String,
        targetFile: File
    ) {
        val dialog = Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar)
        val webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.setSupportZoom(true)
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.userAgentString =
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36"
            webChromeClient = WebChromeClient()
        }
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        val cookieCheckUrl = "https://${Uri.parse(loginUrl).host}"
        val rootCheckUrl = "https://${cookieDomain.trimStart('.')}"
        val readCookies = {
            listOfNotNull(
                cookieManager.getCookie(cookieCheckUrl),
                cookieManager.getCookie(rootCheckUrl)
            ).joinToString("; ")
        }
        val saveCookiesIfLoggedIn = {
            val raw = readCookies()
            val hasAuth = raw.contains(requiredCookie) ||
                (cookieDomain == ".instagram.com" && raw.contains("ds_user_id="))
            if (raw.isNotBlank() && hasAuth) {
                cookieManager.flush()
                targetFile.writeText(cookiesToNetscape(raw, cookieDomain))
                tvStatus.text = "Đã lưu cookie $title! Hãy thử tải lại."
                true
            } else {
                false
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val target = request?.url?.toString() ?: return false
                if (!target.startsWith("http://") && !target.startsWith("https://")) {
                    if (saveCookiesIfLoggedIn()) {
                        dialog.dismiss()
                    }
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (saveCookiesIfLoggedIn()) {
                    dialog.dismiss()
                }
            }
        }

        val closeBtn = Button(this).apply {
            text = "Đóng ($title)"
            setOnClickListener {
                if (!saveCookiesIfLoggedIn()) {
                    val keys = readCookies().split(';')
                        .mapNotNull { it.substringBefore('=').trim().takeIf { k -> k.isNotEmpty() } }
                        .distinct()
                        .joinToString(", ")
                    tvStatus.text = "Chưa thấy cookie đăng nhập ($keys). Hãy đăng nhập xong trong trình duyệt rồi đóng."
                }
                dialog.dismiss()
            }
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(webView)
            addView(closeBtn)
        }

        val pollHandler = Handler(Looper.getMainLooper())
        val pollTask = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                if (saveCookiesIfLoggedIn()) {
                    dialog.dismiss()
                } else {
                    pollHandler.postDelayed(this, 2000L)
                }
            }
        }

        dialog.setContentView(container)
        dialog.setOnDismissListener {
            pollHandler.removeCallbacks(pollTask)
            webView.destroy()
        }
        dialog.show()
        pollHandler.postDelayed(pollTask, 2000L)
        webView.loadUrl(loginUrl)
    }

    private fun showManualCookieDialog() {
        val input = EditText(this).apply {
            hint = "Dán chuỗi cookie (vd: sessionid=...; csrftoken=...)"
            minLines = 3
        }
        AlertDialog.Builder(this)
            .setTitle("Dán Cookie Instagram")
            .setView(input)
            .setPositiveButton("Lưu") { _, _ ->
                val raw = input.text.toString().trim()
                if (raw.contains("sessionid=")) {
                    val cm = CookieManager.getInstance()
                    raw.split(';').forEach { part ->
                        val trimmed = part.trim()
                        if (trimmed.contains('=')) cm.setCookie("https://www.instagram.com", trimmed)
                    }
                    cm.flush()
                    igCookiesFile.writeText(cookiesToNetscape(raw, ".instagram.com"))
                    tvStatus.text = "Đã lưu cookie Instagram thủ công! Hãy thử tải lại."
                } else {
                    tvStatus.text = "Cookie phải chứa 'sessionid='."
                }
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun startDownload(url: String) {
        btnDownload.isEnabled = false
        progressBar.progress = 0
        tvStatus.text = "Đang phân tích và tải..."

        lifecycleScope.launch(Dispatchers.IO) {
            val downloadDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "SocialDownloader"
            )
            if (!downloadDir.exists()) downloadDir.mkdirs()

            if (isFacebookPhotoUrl(url)) {
                val fbFallback = MediaFallback(applicationContext).download(url, downloadDir)
                if (fbFallback.files.isNotEmpty()) {
                    withContext(Dispatchers.Main) {
                        progressBar.progress = 100
                        tvStatus.text = fbFallback.note
                            ?: "Đã tải xong ${fbFallback.files.size} ảnh vào Downloads/SocialDownloader"
                        btnDownload.isEnabled = true
                    }
                    return@launch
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
                    if (url.contains("instagram.com", ignoreCase = true) && igCookiesFile.exists()) {
                        addOption("--cookies", igCookiesFile.absolutePath)
                    } else if (url.contains("facebook.com", ignoreCase = true) && fbCookiesFile.exists()) {
                        addOption("--cookies", fbCookiesFile.absolutePath)
                    }
                }

                YoutubeDL.getInstance().execute(request) { progress, etaInSeconds, _ ->
                    runOnUiThread {
                        if (progress >= 0f) {
                            val pct = progress.toInt().coerceIn(0, 100)
                            progressBar.progress = pct
                            tvStatus.text = "Đang tải: $pct% (còn ${etaInSeconds}s)"
                        }
                    }
                }

                // shortcut: rescans all files in SocialDownloader instead of tracking the new file path
                scanDownloadDir(downloadDir)

                withContext(Dispatchers.Main) {
                    progressBar.progress = 100
                    tvStatus.text = "Tải xong! Đã lưu tại Downloads/SocialDownloader"
                    btnDownload.isEnabled = true
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    tvStatus.text = "Đang thử chế độ dự phòng (ảnh / trình duyệt)..."
                }
                val fallback = MediaFallback(applicationContext).download(url, downloadDir)

                var hlsError: String? = null
                val hlsSuccess = fallback.streamUrl?.let { streamUrl ->
                    try {
                        val hlsReq = YoutubeDLRequest(streamUrl).apply {
                            addOption("-o", "${downloadDir.absolutePath}/video_${System.currentTimeMillis()}.%(ext)s")
                            addOption("-f", "best[ext=mp4]/best")
                            addOption("--merge-output-format", "mp4")
                            addOption("--remux-video", "mp4")
                            addOption("--postprocessor-args", "ffmpeg:-movflags +faststart")
                            addOption("-N", "8")
                            addOption("--referer", url)
                            addOption("--user-agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Mobile Safari/537.36")
                            if (!fallback.cookieHeader.isNullOrBlank()) {
                                addOption("--add-header", "Cookie:${fallback.cookieHeader}")
                            }
                        }
                        YoutubeDL.getInstance().execute(hlsReq) { progress, etaInSeconds, _ ->
                            runOnUiThread {
                                if (progress >= 0f) {
                                    val pct = progress.toInt().coerceIn(0, 100)
                                    progressBar.progress = pct
                                    tvStatus.text = "Đang tải video: $pct% (còn ${etaInSeconds}s)"
                                }
                            }
                        }
                        scanDownloadDir(downloadDir)
                        true
                    } catch (ex: Exception) {
                        hlsError = ex.message
                        false
                    }
                } ?: false

                withContext(Dispatchers.Main) {
                    when {
                        hlsSuccess -> {
                            progressBar.progress = 100
                            tvStatus.text = "Tải video xong! Đã lưu tại Downloads/SocialDownloader"
                        }
                        fallback.files.isNotEmpty() -> {
                            progressBar.progress = 100
                            tvStatus.text = fallback.note
                                ?: "Đã tải xong ${fallback.files.size} file vào Downloads/SocialDownloader"
                        }
                        else -> tvStatus.text = "Tải thất bại: ${hlsError ?: e.message}"
                    }
                    btnDownload.isEnabled = true
                }
            }
        }
    }

    private fun copyDebugLog() {
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrDefault("?")
        val log = buildString {
            appendLine("App: v$version | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("URL: ${etUrl.text}")
            appendLine("Cookies: IG=${igCookiesFile.exists()}, FB=${fbCookiesFile.exists()}")
            appendLine("Status:")
            append(tvStatus.text)
        }
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("TunaDownloader Log", log))
        Toast.makeText(this, "Đã copy log!", Toast.LENGTH_SHORT).show()
    }

    private fun checkAndInstallUpdate() {
        btnUpdate.isEnabled = false
        tvStatus.text = "Đang kiểm tra bản cập nhật..."

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val currentVer = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrDefault("0")
                val latestConn = (URL("https://github.com/bozzaf21/tunadownloader/releases/latest").openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 15_000
                    readTimeout = 15_000
                }
                val location = latestConn.getHeaderField("Location").orEmpty()
                val tagName = location.substringAfterLast('/').takeIf { it.startsWith("v") }
                    ?: throw IllegalStateException("Không đọc được phiên bản mới (HTTP ${latestConn.responseCode})")

                if (tagName == "v$currentVer") {
                    withContext(Dispatchers.Main) {
                        tvStatus.text = "App đang ở bản mới nhất ($tagName)."
                        btnUpdate.isEnabled = true
                    }
                    return@launch
                }

                val primaryAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
                val apkName = if (primaryAbi == "arm64-v8a" || primaryAbi == "armeabi-v7a") {
                    "app-$primaryAbi-debug.apk"
                } else {
                    "app-universal-debug.apk"
                }
                val apkUrl = "https://github.com/bozzaf21/tunadownloader/releases/download/$tagName/$apkName"

                withContext(Dispatchers.Main) {
                    tvStatus.text = "Đang tải bản $tagName..."
                    progressBar.progress = 0
                }
                val apkFile = File(cacheDir, "update.apk")
                val dlConn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 20_000
                    readTimeout = 60_000
                }
                val total = dlConn.contentLengthLong
                dlConn.inputStream.use { input ->
                    apkFile.outputStream().use { output ->
                        val buf = ByteArray(8192)
                        var copied = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            copied += n
                            if (total > 0) {
                                val pct = ((copied * 100) / total).toInt().coerceIn(0, 100)
                                runOnUiThread { progressBar.progress = pct }
                            }
                        }
                    }
                }

                withContext(Dispatchers.Main) {
                    progressBar.progress = 100
                    btnUpdate.isEnabled = true
                    installApk(apkFile)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    tvStatus.text = "Kiểm tra/tải cập nhật lỗi: ${e.message}"
                    btnUpdate.isEnabled = true
                }
            }
        }
    }

    private fun installApk(apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            tvStatus.text = "Hãy bật 'Cho phép từ nguồn này' rồi bấm Cập nhật app lại."
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    private fun scanDownloadDir(downloadDir: File) {
        downloadDir.listFiles()?.forEach { file ->
            MediaScannerConnection.scanFile(
                applicationContext,
                arrayOf(file.absolutePath),
                null,
                null
            )
        }
    }
}
