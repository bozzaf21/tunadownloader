package com.tunadownloader.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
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
    private lateinit var progressBar: ProgressBar
    private lateinit var tvStatus: TextView
    private var isInitialized = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etUrl = findViewById(R.id.etUrl)
        btnDownload = findViewById(R.id.btnDownload)
        progressBar = findViewById(R.id.progressBar)
        tvStatus = findViewById(R.id.tvStatus)

        requestLegacyStorageIfNeeded()

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                YoutubeDL.getInstance().init(applicationContext)
                FFmpeg.getInstance().init(applicationContext)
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

    private fun startDownload(url: String) {
        btnDownload.isEnabled = false
        progressBar.progress = 0
        tvStatus.text = "Đang phân tích và tải..."

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val downloadDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "SocialDownloader"
                )
                if (!downloadDir.exists()) downloadDir.mkdirs()

                val request = YoutubeDLRequest(url).apply {
                    addOption("-o", "${downloadDir.absolutePath}/%(title).80s.%(ext)s")
                    addOption("-f", "bestvideo[ext=mp4]+bestaudio[ext=m4a]/best[ext=mp4]/best")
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
                downloadDir.listFiles()?.forEach { file ->
                    MediaScannerConnection.scanFile(
                        applicationContext,
                        arrayOf(file.absolutePath),
                        null,
                        null
                    )
                }

                withContext(Dispatchers.Main) {
                    progressBar.progress = 100
                    tvStatus.text = "Tải xong! Đã lưu tại Downloads/SocialDownloader"
                    btnDownload.isEnabled = true
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    tvStatus.text = "Tải thất bại: ${e.message}"
                    btnDownload.isEnabled = true
                }
            }
        }
    }
}
