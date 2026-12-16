package com.tunadownloader.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var etUrl: EditText
    private lateinit var btnDownload: Button
    private lateinit var btnIgLogin: Button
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
        progressBar = findViewById(R.id.progressBar)
        tvStatus = findViewById(R.id.tvStatus)

        requestLegacyStorageIfNeeded()

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                YoutubeDL.getInstance().init(applicationContext)
                FFmpeg.getInstance().init(applicationContext)
                withContext(Dispatchers.Main) {
                    tvStatus.text = "Đang kiểm tra cập nhật yt-dlp..."
                }
                // Non-fatal: keeps working offline or if GitHub rate-limits updates
                runCatching { YoutubeDL.getInstance().updateYoutubeDL(applicationContext) }
                withContext(Dispatchers.Main) {
                    isInitialized = true
                    tvStatus.text = "Đã khởi tạo xong. Sẵn sàng tải!"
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
                .setItems(arrayOf("Instagram", "Facebook")) { _, which ->
                    if (which == 0) {
                        showWebLoginDialog(
                            title = "Đăng nhập Instagram",
                            loginUrl = "https://www.instagram.com/accounts/login/",
                            cookieDomain = ".instagram.com",
                            requiredCookie = "sessionid=",
                            targetFile = igCookiesFile
                        )
                    } else {
                        showWebLoginDialog(
                            title = "Đăng nhập Facebook",
                            loginUrl = "https://m.facebook.com/login/",
                            cookieDomain = ".facebook.com",
                            requiredCookie = "c_user=",
                            targetFile = fbCookiesFile
                        )
                    }
                }
                .show()
        }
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
        val webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
        }
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        var dialog: AlertDialog? = null
        val saveCookiesIfLoggedIn = {
            val raw = cookieManager.getCookie(loginUrl)
            if (!raw.isNullOrBlank() && raw.contains(requiredCookie)) {
                targetFile.writeText(cookiesToNetscape(raw, cookieDomain))
                tvStatus.text = "Đã lưu cookie $title! Hãy thử tải lại."
                true
            } else {
                false
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                if (saveCookiesIfLoggedIn()) {
                    dialog?.dismiss()
                }
            }
        }

        webView.loadUrl(loginUrl)
        dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(webView)
            .setNegativeButton("Đóng") { d, _ ->
                saveCookiesIfLoggedIn()
                d.dismiss()
            }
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

            try {
                val request = YoutubeDLRequest(url).apply {
                    addOption("-o", "${downloadDir.absolutePath}/%(title).80s.%(ext)s")
                    addOption("-f", "bestvideo[ext=mp4]+bestaudio[ext=m4a]/best[ext=mp4]/best")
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
                if (fallback.files.isNotEmpty()) {
                    withContext(Dispatchers.Main) {
                        progressBar.progress = 100
                        tvStatus.text = "Đã tải xong ${fallback.files.size} file vào Downloads/SocialDownloader"
                        btnDownload.isEnabled = true
                    }
                    return@launch
                }

                val hlsSuccess = fallback.streamUrl?.let { streamUrl ->
                    runCatching {
                        val hlsReq = YoutubeDLRequest(streamUrl).apply {
                            addOption("-o", "${downloadDir.absolutePath}/video_${System.currentTimeMillis()}.mp4")
                            addOption("-f", "best[ext=mp4]/best")
                            addOption("--referer", url)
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
                    }.getOrDefault(false)
                } ?: false

                withContext(Dispatchers.Main) {
                    if (hlsSuccess) {
                        progressBar.progress = 100
                        tvStatus.text = "Tải video xong! Đã lưu tại Downloads/SocialDownloader"
                    } else {
                        tvStatus.text = "Tải thất bại: ${e.message}"
                    }
                    btnDownload.isEnabled = true
                }
            }
        }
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
