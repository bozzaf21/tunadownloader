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
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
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
    private lateinit var cbPrivate: CheckBox
    private lateinit var btnDownload: Button
    private lateinit var btnWebViewDownload: Button
    private lateinit var btnVault: Button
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
    private val tiktokCookiesFile: File
        get() = File(filesDir, "tiktok_cookies.txt")
    private val xCookiesFile: File
        get() = File(filesDir, "x_cookies.txt")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etUrl = findViewById(R.id.etUrl)
        cbPrivate = findViewById(R.id.cbPrivate)
        btnDownload = findViewById(R.id.btnDownload)
        btnWebViewDownload = findViewById(R.id.btnWebViewDownload)
        btnVault = findViewById(R.id.btnVault)
        btnIgLogin = findViewById(R.id.btnIgLogin)
        btnCopyLog = findViewById(R.id.btnCopyLog)
        btnUpdate = findViewById(R.id.btnUpdate)
        progressBar = findViewById(R.id.progressBar)
        tvStatus = findViewById(R.id.tvStatus)

        val appVer = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrDefault("1.0")
        findViewById<TextView>(R.id.tvVersion)?.text = "v$appVer"

        requestLegacyStorageIfNeeded()
        requestNotificationPermissionIfNeeded()

        val updateDownloadBtn = {
            val busy = DownloadState.busy.value == true
            val queued = DownloadState.queueSize.value ?: 0
            btnDownload.text = when {
                !busy -> "Tải xuống"
                queued > 0 -> "Thêm vào hàng đợi (chờ $queued)"
                else -> "Thêm vào hàng đợi"
            }
        }
        DownloadState.progress.observe(this) { progressBar.progress = it }
        DownloadState.status.observe(this) { if (it != null) tvStatus.text = it }
        DownloadState.busy.observe(this) { updateDownloadBtn() }
        DownloadState.queueSize.observe(this) { updateDownloadBtn() }
        DownloadState.interactiveSniff.observe(this) { req ->
            if (req != null) {
                DownloadState.interactiveSniff.value = null
                showInteractiveSniffDialog(req)
            }
        }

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

        btnWebViewDownload.setOnClickListener {
            if (!isInitialized) {
                tvStatus.text = "Đang khởi tạo thư viện, vui lòng đợi..."
                return@setOnClickListener
            }
            val url = extractUrl(etUrl.text.toString())
            if (url != null) {
                showInteractiveSniffDialog(InteractiveSniffRequest(url, cbPrivate.isChecked))
            } else {
                tvStatus.text = "Không tìm thấy đường link hợp lệ."
            }
        }

        btnIgLogin.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Chọn nền tảng đăng nhập")
                .setItems(
                    arrayOf(
                        "Instagram",
                        "Facebook",
                        "TikTok",
                        "X / Twitter",
                        "Dán Cookie Instagram thủ công",
                        "Dán Cookie X (auth_token + ct0)"
                    )
                ) { _, which ->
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
                        2 -> showWebLoginDialog(
                            title = "Đăng nhập TikTok",
                            loginUrl = "https://www.tiktok.com/login",
                            cookieDomain = ".tiktok.com",
                            requiredCookie = "sessionid=",
                            targetFile = tiktokCookiesFile
                        )
                        3 -> showWebLoginDialog(
                            title = "Đăng nhập X / Twitter",
                            loginUrl = "https://x.com/i/flow/login",
                            cookieDomain = ".x.com",
                            requiredCookie = "auth_token=",
                            targetFile = xCookiesFile
                        )
                        4 -> showManualCookieDialog()
                        else -> showManualXCookieDialog()
                    }
                }
                .show()
        }

        btnCopyLog.setOnClickListener { copyDebugLog() }
        btnUpdate.setOnClickListener { checkAndInstallUpdate() }
        btnVault.setOnClickListener { openVaultWithBiometric() }
    }

    override fun onResume() {
        super.onResume()
        MediaFallback.attachHostView(findViewById(android.R.id.content))
    }

    override fun onPause() {
        MediaFallback.attachHostView(null)
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun openVaultWithBiometric() {
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL
        val canAuth = BiometricManager.from(this).canAuthenticate(authenticators)
        if (canAuth != BiometricManager.BIOMETRIC_SUCCESS) {
            Toast.makeText(this, "Máy chưa bật vân tay/khóa màn hình, mở trực tiếp Kho riêng.", Toast.LENGTH_SHORT).show()
            startActivity(Intent(this, VaultActivity::class.java))
            return
        }

        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(this, executor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                super.onAuthenticationSucceeded(result)
                startActivity(Intent(this@MainActivity, VaultActivity::class.java))
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                super.onAuthenticationError(errorCode, errString)
                if (errorCode != BiometricPrompt.ERROR_USER_CANCELED &&
                    errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON
                ) {
                    Toast.makeText(this@MainActivity, "Xác thực thất bại: $errString", Toast.LENGTH_SHORT).show()
                }
            }
        })
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Mở khóa Kho riêng")
            .setSubtitle("Quét vân tay hoặc nhập mã khóa máy để xem")
            .setAllowedAuthenticators(authenticators)
            .build()
        prompt.authenticate(info)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
            val url = extractUrl(sharedText) ?: return
            etUrl.setText(url)
            if (isInitialized) {
                showDestinationPicker(url)
            }
        }
    }

    private fun showDestinationPicker(url: String) {
        AlertDialog.Builder(this)
            .setTitle("Lưu vào đâu?")
            .setItems(arrayOf("Bộ sưu tập (Downloads/SocialDownloader)", "Kho riêng (ẩn khỏi Bộ sưu tập)")) { _, which ->
                val isPrivate = which == 1
                cbPrivate.isChecked = isPrivate
                startDownload(url, isPrivate)
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            val perm = Manifest.permission.POST_NOTIFICATIONS
            if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(perm), 1002)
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
                (cookieDomain == ".instagram.com" && raw.contains("ds_user_id=")) ||
                (cookieDomain == ".tiktok.com" && raw.contains("sessionid_ss="))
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

    private fun showManualXCookieDialog() {
        val input = EditText(this).apply {
            hint = "Dán cookie X (vd: auth_token=...; ct0=...)"
            minLines = 3
        }
        AlertDialog.Builder(this)
            .setTitle("Dán Cookie X / Twitter")
            .setView(input)
            .setPositiveButton("Lưu") { _, _ ->
                val raw = input.text.toString().trim()
                if (raw.contains("auth_token=") && raw.contains("ct0=")) {
                    val cm = CookieManager.getInstance()
                    raw.split(';').forEach { part ->
                        val trimmed = part.trim()
                        if (trimmed.contains('=')) {
                            cm.setCookie("https://x.com", trimmed)
                            cm.setCookie("https://twitter.com", trimmed)
                        }
                    }
                    cm.flush()
                    xCookiesFile.writeText(cookiesToNetscape(raw, ".x.com"))
                    tvStatus.text = "Đã lưu cookie X / Twitter thủ công! Hãy thử tải lại."
                } else {
                    tvStatus.text = "Cookie X phải chứa cả 'auth_token=' và 'ct0='."
                }
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showInteractiveSniffDialog(req: InteractiveSniffRequest) {
        val dialog = Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar)
        var captured = false
        var downloading = false
        val currentPageUrl = java.util.concurrent.atomic.AtomicReference(req.pageUrl)
        val cm = CookieManager.getInstance()
        val downloadDir = if (req.isPrivate) {
            File(filesDir, "private_media")
        } else {
            File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "SocialDownloader"
            )
        }
        val destLabel = if (req.isPrivate) "Kho riêng" else "Downloads/SocialDownloader"
        downloadDir.mkdirs()

        val outBase = "wv_${System.currentTimeMillis()}"
        var rawOutFile: File? = null
        var rawOutStream: java.io.BufferedOutputStream? = null
        val ioLock = Any()

        val closeAndDeleteRaw = {
            synchronized(ioLock) {
                runCatching { rawOutStream?.close() }
                rawOutStream = null
                rawOutFile?.delete()
                rawOutFile = null
            }
        }

        val hint = TextView(this).apply {
            text = "Bấm Play video — app sẽ tự tải từng đoạn HLS ngay trong WebView (vượt chặn trình duyệt)!"
            setPadding(24, 16, 24, 12)
        }
        val dlProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = android.view.View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            keepScreenOn = true
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.userAgentString = (settings.userAgentString ?: MediaFallback.DEFAULT_USER_AGENT)
                .replace("; wv", "")
            webChromeClient = WebChromeClient()
        }
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)

        val ua = webView.settings.userAgentString ?: MediaFallback.DEFAULT_USER_AGENT

        val launchInWebViewHls = { manifestUrl: String ->
            val safeUrl = JSONObject.quote(manifestUrl)
            synchronized(ioLock) {
                val f = File(downloadDir, "$outBase.raw.part")
                rawOutFile = f
                rawOutStream = java.io.BufferedOutputStream(f.outputStream(), 256 * 1024)
            }
            downloading = true
            dlProgress.visibility = android.view.View.VISIBLE
            dlProgress.progress = 0
            hint.text = "Đã bắt HLS! Đang phân tích playlist trong WebView..."
            tvStatus.text = "Đang tải HLS trong WebView: $manifestUrl"
            val jsDl = """
                (async function(startUrl) {
                    window.__tunaCancel = false;
                    const toAbs = (line, base) => new URL(line, base).href;
                    const toB64 = (bytes) => {
                        let bin = '';
                        const step = 0x8000;
                        for (let i = 0; i < bytes.length; i += step) {
                            bin += String.fromCharCode.apply(null, bytes.subarray(i, i + step));
                        }
                        return btoa(bin);
                    };
                    const hexToBytes = (hex) => {
                        const clean = hex.replace(/^0x/i, '').padStart(32, '0');
                        const out = new Uint8Array(16);
                        for (let i = 0; i < 16; i++) out[i] = parseInt(clean.substr(i * 2, 2), 16);
                        return out;
                    };
                    const seqToIv = (seq) => {
                        const out = new Uint8Array(16);
                        let v = BigInt(seq);
                        for (let i = 15; i >= 0; i--) {
                            out[i] = Number(v & 0xffn);
                            v >>= 8n;
                        }
                        return out;
                    };
                    const parseAttr = (line, key) => {
                        const m = line.match(new RegExp(key + '=("([^"]+)"|([^,]+))'));
                        return m ? (m[2] || m[3]) : null;
                    };
                    const smartFetch = async (url, label) => {
                        try {
                            const r = await fetch(url, { credentials: 'include' });
                            if (!r.ok) throw new Error('HTTP ' + r.status + ' (' + label + ')');
                            return { ok: true, mode: 'fetch', res: r };
                        } catch (e1) {
                            if (String(e1 && e1.message || '').startsWith('HTTP ')) throw e1;
                            try {
                                const r2 = await fetch(url, { credentials: 'omit' });
                                if (!r2.ok) throw new Error('HTTP ' + r2.status + ' (' + label + ')');
                                return { ok: true, mode: 'fetch', res: r2 };
                            } catch (e2) {
                                if (String(e2 && e2.message || '').startsWith('HTTP ')) throw e2;
                                // Cross-origin CDN without CORS headers: fall back to native Android BoringSSL HTTP
                                return { ok: true, mode: 'native', url, label };
                            }
                        }
                    };
                    const fetchTextSmart = async (url, label) => {
                        const res = await smartFetch(url, label);
                        if (res.mode === 'fetch') return await res.res.text();
                        const txt = AndroidInteractive.nativeFetchText(res.url, currentRef);
                        if (!txt || txt.startsWith('__ERR__:')) {
                            throw new Error('Failed to fetch [' + label + '] ' + (txt ? txt.slice(8) : url));
                        }
                        return txt;
                    };
                    const fetchBytesSmart = async (url, label) => {
                        const res = await smartFetch(url, label);
                        if (res.mode === 'fetch') return await res.res.arrayBuffer();
                        const b64 = AndroidInteractive.nativeFetchBase64(res.url, currentRef);
                        if (!b64 || b64.startsWith('__ERR__:')) {
                            throw new Error('Failed to fetch [' + label + '] ' + (b64 ? b64.slice(8) : url));
                        }
                        const bin = atob(b64);
                        const out = new Uint8Array(bin.length);
                        for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
                        return out.buffer;
                    };
                    const currentRef = location.href;
                    try {
                        let curUrl = startUrl;
                        let text = '';
                        for (let depth = 0; depth < 3; depth++) {
                            text = await fetchTextSmart(curUrl, 'playlist ' + (depth + 1));
                            if (!text.includes('#EXT-X-STREAM-INF')) break;
                            const lines = text.split(/\r?\n/);
                            let bestBw = -1, bestUrl = null;
                            for (let i = 0; i < lines.length; i++) {
                                if (lines[i].startsWith('#EXT-X-STREAM-INF')) {
                                    const bw = parseInt(parseAttr(lines[i], 'BANDWIDTH') || '0', 10);
                                    for (let j = i + 1; j < lines.length; j++) {
                                        const next = lines[j].trim();
                                        if (next && !next.startsWith('#')) {
                                            if (bw >= bestBw) { bestBw = bw; bestUrl = toAbs(next, curUrl); }
                                            break;
                                        }
                                    }
                                }
                            }
                            if (!bestUrl) throw new Error('Không tìm thấy stream trong master playlist');
                            curUrl = bestUrl;
                        }

                        const lines = text.split(/\r?\n/);
                        let mediaSeq = 0;
                        let isFmp4 = false;
                        let initUrl = null;
                        let activeKey = null;
                        let activeIvHex = null;
                        const segments = [];

                        for (let i = 0; i < lines.length; i++) {
                            const line = lines[i].trim();
                            if (!line) continue;
                            if (line.startsWith('#EXT-X-MEDIA-SEQUENCE:')) {
                                mediaSeq = parseInt(line.split(':')[1], 10) || 0;
                            } else if (line.startsWith('#EXT-X-MAP:')) {
                                const uri = parseAttr(line, 'URI');
                                if (uri) { initUrl = toAbs(uri, curUrl); isFmp4 = true; }
                            } else if (line.startsWith('#EXT-X-KEY:')) {
                                const method = (parseAttr(line, 'METHOD') || 'NONE').toUpperCase();
                                if (method === 'NONE') {
                                    activeKey = null;
                                    activeIvHex = null;
                                } else if (method === 'AES-128') {
                                    const keyUri = parseAttr(line, 'URI');
                                    activeIvHex = parseAttr(line, 'IV');
                                    if (!keyUri) throw new Error('Thiếu URI khóa AES-128');
                                    const kb = await fetchBytesSmart(toAbs(keyUri, curUrl), 'key');
                                    activeKey = await crypto.subtle.importKey('raw', kb, 'AES-CBC', false, ['decrypt']);
                                } else {
                                    throw new Error('Web dùng DRM không hỗ trợ: ' + method);
                                }
                            } else if (!line.startsWith('#')) {
                                segments.push({
                                    url: toAbs(line, curUrl),
                                    seq: mediaSeq + segments.length,
                                    key: activeKey,
                                    ivHex: activeIvHex
                                });
                            }
                        }

                        if (!segments.length) throw new Error('Playlist không có segment nào');
                        const total = segments.length + (initUrl ? 1 : 0);
                        let done = 0;

                        if (initUrl) {
                            const ib = new Uint8Array(await fetchBytesSmart(initUrl, 'init'));
                            AndroidInteractive.onChunk(toB64(ib));
                            done++;
                            AndroidInteractive.onProgress(done, total);
                        }

                        for (const seg of segments) {
                            if (window.__tunaCancel) return;
                            let buf = await fetchBytesSmart(seg.url, 'seg ' + (done + 1) + '/' + total);
                            if (seg.key) {
                                const iv = seg.ivHex ? hexToBytes(seg.ivHex) : seqToIv(seg.seq);
                                buf = await crypto.subtle.decrypt({ name: 'AES-CBC', iv }, seg.key, buf);
                            }
                            const bytes = new Uint8Array(buf);
                            const chunkSize = 262144;
                            for (let off = 0; off < bytes.length; off += chunkSize) {
                                AndroidInteractive.onChunk(toB64(bytes.subarray(off, off + chunkSize)));
                            }
                            done++;
                            if (done === total || done % 2 === 0) {
                                AndroidInteractive.onProgress(done, total);
                            }
                        }
                        if (!window.__tunaCancel) AndroidInteractive.onDone(isFmp4);
                    } catch (e) {
                        if (!window.__tunaCancel) AndroidInteractive.onError(String(e && e.message ? e.message : e));
                    }
                })($safeUrl);
            """.trimIndent()
            webView.evaluateJavascript(jsDl, null)
        }

        val startWithCaptured = { streamUrl: String, referer: String?, origin: String?, forceHls: Boolean ->
            runOnUiThread {
                if (captured) return@runOnUiThread
                captured = true
                val isHls = forceHls || streamUrl.contains(".m3u8", ignoreCase = true)
                if (isHls) {
                    launchInWebViewHls(streamUrl)
                } else {
                    val cookie = cm.getCookie(streamUrl) ?: cm.getCookie(currentPageUrl.get())
                    dialog.dismiss()
                    tvStatus.text = "Đã bắt stream! Đang chuyển sang yt-dlp tải..."
                    ContextCompat.startForegroundService(
                        this,
                        Intent(this, DownloadService::class.java)
                            .putExtra(DownloadService.EXTRA_URL, req.pageUrl)
                            .putExtra(DownloadService.EXTRA_PRIVATE, req.isPrivate)
                            .putExtra(DownloadService.EXTRA_STREAM_URL, streamUrl)
                            .putExtra(DownloadService.EXTRA_REFERER, referer ?: currentPageUrl.get())
                            .putExtra(DownloadService.EXTRA_ORIGIN, origin ?: originFromUrl(referer ?: currentPageUrl.get()))
                            .putExtra(DownloadService.EXTRA_USER_AGENT, ua)
                            .putExtra(DownloadService.EXTRA_COOKIE, cookie)
                    )
                }
            }
        }

        val jsHook = """
            (function() {
                if (window.__tunaInteractiveHook) return;
                window.__tunaInteractiveHook = true;
                var origOpen = XMLHttpRequest.prototype.open;
                XMLHttpRequest.prototype.open = function(m, u) {
                    this._u = u;
                    this.addEventListener('load', function() {
                        try {
                            if (typeof this.responseText === 'string' && this.responseText.trim().indexOf('#EXTM3U') === 0) {
                                AndroidInteractive.onStream(this.responseURL || this._u, true);
                            }
                        } catch (e) {}
                    });
                    return origOpen.apply(this, arguments);
                };
                var origFetch = window.fetch;
                window.fetch = function() {
                    return origFetch.apply(this, arguments).then(function(res) {
                        try {
                            res.clone().text().then(function(t) {
                                if (t && t.trim().indexOf('#EXTM3U') === 0) AndroidInteractive.onStream(res.url, true);
                            }).catch(function() {});
                        } catch (e) {}
                        return res;
                    });
                };
            })();
        """.trimIndent()

        webView.addJavascriptInterface(object {
            @JavascriptInterface
            fun onStream(url: String?, isHls: Boolean) {
                val norm = normalizeMediaUrl(url) ?: return
                if (!isAdOrTrackerUrl(norm) && !isImageOrThumbnailUrl(norm)) {
                    startWithCaptured(norm, currentPageUrl.get(), originFromUrl(currentPageUrl.get()), isHls)
                }
            }

            private fun nativeHttpGet(url: String, referer: String?): ByteArray {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    setRequestProperty("User-Agent", ua)
                    val ref = referer ?: currentPageUrl.get()
                    setRequestProperty("Referer", ref)
                    originFromUrl(ref)?.let { setRequestProperty("Origin", it) }
                    cm.getCookie(url)?.let { if (it.isNotBlank()) setRequestProperty("Cookie", it) }
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code (${Uri.parse(url).host})")
                }
                return conn.inputStream.use { it.readBytes() }
            }

            @JavascriptInterface
            fun nativeFetchText(url: String, referer: String?): String =
                runCatching { String(nativeHttpGet(url, referer), Charsets.UTF_8) }
                    .getOrElse { "__ERR__:${it.message}" }

            @JavascriptInterface
            fun nativeFetchBase64(url: String, referer: String?): String =
                runCatching { android.util.Base64.encodeToString(nativeHttpGet(url, referer), android.util.Base64.NO_WRAP) }
                    .getOrElse { "__ERR__:${it.message}" }

            @JavascriptInterface
            fun onChunk(b64: String) {
                val bytes = runCatching { android.util.Base64.decode(b64, android.util.Base64.DEFAULT) }.getOrNull() ?: return
                synchronized(ioLock) {
                    runCatching { rawOutStream?.write(bytes) }
                }
            }

            @JavascriptInterface
            fun onProgress(done: Int, total: Int) {
                val pct = if (total > 0) (done * 100 / total).coerceIn(0, 100) else 0
                runOnUiThread {
                    dlProgress.progress = pct
                    hint.text = "Đang tải trong WebView: $pct% ($done/$total đoạn)"
                    progressBar.progress = pct
                }
            }

            @JavascriptInterface
            fun onError(msg: String) {
                downloading = false
                closeAndDeleteRaw()
                runOnUiThread {
                    dlProgress.visibility = android.view.View.GONE
                    hint.text = "Lỗi tải trong WebView: $msg"
                    tvStatus.text = "Tải trong WebView thất bại: $msg"
                    Toast.makeText(this@MainActivity, "Lỗi tải WebView: $msg", Toast.LENGTH_LONG).show()
                }
            }

            @JavascriptInterface
            fun onDone(isFmp4: Boolean) {
                val rawFile = synchronized(ioLock) {
                    runCatching { rawOutStream?.flush() }
                    runCatching { rawOutStream?.close() }
                    rawOutStream = null
                    rawOutFile
                } ?: return
                runOnUiThread { hint.text = "Đã tải đủ! Đang đóng gói MP4 (faststart)..." }
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        val workFile = if (!isFmp4) {
                            val head = ByteArray(16)
                            val n = runCatching { rawFile.inputStream().use { it.read(head) } }.getOrDefault(0)
                            val isFakeImg = (n >= 4 && head[0] == 0x89.toByte() && head[1] == 0x50.toByte() &&
                                head[2] == 0x4E.toByte() && head[3] == 0x47.toByte()) ||
                                (n >= 3 && head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() && head[2] == 0xFF.toByte())
                            if (isFakeImg) {
                                val tsPart = File(downloadDir, "$outBase.ts.part")
                                val tsClean = File(downloadDir, "$outBase.ts")
                                rawFile.inputStream().buffered(256 * 1024).use { input ->
                                    tsPart.outputStream().buffered(256 * 1024).use { output ->
                                        stripFakeHeadersFromTsStream(input, output)
                                    }
                                }
                                if (tsPart.length() > 0L && tsPart.renameTo(tsClean)) {
                                    rawFile.delete()
                                    tsClean
                                } else {
                                    tsPart.delete()
                                    rawFile
                                }
                            } else {
                                val tsFile = File(downloadDir, "$outBase.ts")
                                if (rawFile.renameTo(tsFile)) tsFile else rawFile
                            }
                        } else {
                            val fmp4File = File(downloadDir, "$outBase.fmp4")
                            if (rawFile.renameTo(fmp4File)) fmp4File else rawFile
                        }
                        val errOut = arrayOfNulls<String>(1)
                        val outFile = DownloadService.remuxMediaToMp4(applicationContext, workFile, isFmp4, errOut) ?: workFile
                        if (!req.isPrivate) {
                            MediaScannerConnection.scanFile(applicationContext, arrayOf(outFile.absolutePath), null, null)
                        }
                        val sizeMb = "%.1fMB".format(outFile.length() / (1024.0 * 1024.0))
                        downloading = false
                        withContext(Dispatchers.Main) {
                            progressBar.progress = 100
                            tvStatus.text = "Tải xong qua WebView! (${outFile.name}, $sizeMb) tại $destLabel\n[webview-fetch] ${req.pageUrl}"
                            Toast.makeText(this@MainActivity, "Đã tải xong (${outFile.name})!", Toast.LENGTH_LONG).show()
                            dialog.dismiss()
                        }
                    } catch (e: Exception) {
                        downloading = false
                        closeAndDeleteRaw()
                        withContext(Dispatchers.Main) {
                            tvStatus.text = "Đóng gói file WebView lỗi: ${e.message}"
                            hint.text = "Lỗi đóng gói: ${e.message}"
                        }
                    }
                }
            }
        }, "AndroidInteractive")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                if (request?.isForMainFrame != true) return false
                val targetHost = request.url?.host?.lowercase().orEmpty()
                val allowedHost = runCatching { Uri.parse(currentPageUrl.get()).host?.lowercase().orEmpty() }.getOrDefault("")
                return allowedHost.isNotBlank() && targetHost.isNotBlank() && !targetHost.endsWith(allowedHost)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                if (!url.isNullOrBlank()) currentPageUrl.set(url)
                view?.evaluateJavascript(jsHook, null)
                super.onPageStarted(view, url, favicon)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (!url.isNullOrBlank()) currentPageUrl.set(url)
                view?.evaluateJavascript(jsHook, null)
                super.onPageFinished(view, url)
            }

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val reqUrl = request?.url?.toString()
                if (reqUrl != null && !captured && !isAdOrTrackerUrl(reqUrl) && !isImageOrThumbnailUrl(reqUrl)) {
                    val headers = request.requestHeaders.orEmpty()
                    val accept = headers["Accept"].orEmpty()
                    val looksHls = reqUrl.contains("/hls/", true) ||
                        reqUrl.contains("/manifest", true) ||
                        reqUrl.contains("/playlist", true) ||
                        reqUrl.contains("/master", true)
                    if (isVideoStreamUrl(reqUrl, accept) || looksHls) {
                        val ref = headers["Referer"] ?: headers["Origin"] ?: currentPageUrl.get()
                        startWithCaptured(reqUrl, ref, headers["Origin"] ?: originFromUrl(ref), looksHls || reqUrl.contains(".m3u8", true))
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }
        }

        val closeBtn = Button(this).apply {
            text = "Đóng / Hủy"
            setOnClickListener { dialog.dismiss() }
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            addView(hint)
            addView(dlProgress)
            addView(webView)
            addView(closeBtn)
        }
        dialog.setContentView(container)
        dialog.setOnDismissListener {
            if (downloading) {
                runCatching { webView.evaluateJavascript("window.__tunaCancel = true;", null) }
                closeAndDeleteRaw()
            }
            webView.destroy()
        }
        dialog.show()
        webView.loadUrl(req.pageUrl)
    }

    private fun startDownload(url: String, isPrivate: Boolean = cbPrivate.isChecked) {
        if (DownloadState.running.get()) {
            Toast.makeText(this, "Đã thêm vào hàng đợi tải!", Toast.LENGTH_SHORT).show()
        } else {
            progressBar.progress = 0
            tvStatus.text = if (isPrivate) "Đang tải vào Kho riêng (chạy nền)..." else "Đang phân tích và tải (chạy nền)..."
        }
        ContextCompat.startForegroundService(
            this,
            Intent(this, DownloadService::class.java)
                .putExtra(DownloadService.EXTRA_URL, url)
                .putExtra(DownloadService.EXTRA_PRIVATE, isPrivate)
        )
    }

    private fun copyDebugLog() {
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrDefault("?")
        val log = buildString {
            appendLine("App: v$version | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("URL: ${etUrl.text}")
            appendLine("Cookies: IG=${igCookiesFile.exists()}, FB=${fbCookiesFile.exists()}, TT=${tiktokCookiesFile.exists()}, X=${xCookiesFile.exists()}")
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

}
