package com.tunadownloader.app

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import java.io.File
import kotlin.math.abs

class VideoPlayerActivity : AppCompatActivity() {

    private lateinit var playerView: PlayerView
    private lateinit var topBar: LinearLayout
    private lateinit var tvTitle: TextView
    private lateinit var tvGestureIndicator: TextView
    private lateinit var tvSpeedHoldBadge: View
    private lateinit var btnSpeed: Button
    private lateinit var btnResize: Button
    private lateinit var btnLock: Button
    private lateinit var btnUnlock: Button

    private var player: ExoPlayer? = null
    private lateinit var audioManager: AudioManager

    private var isLocked = false
    private var isHoldSpeedActive = false
    private val speeds = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
    private var speedIndex = 2

    private val resizeModes = intArrayOf(
        AspectRatioFrameLayout.RESIZE_MODE_FIT,
        AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
        AspectRatioFrameLayout.RESIZE_MODE_FILL
    )
    private val resizeLabels = arrayOf("Vừa", "Phóng", "Đầy")
    private var resizeIndex = 0

    @OptIn(UnstableApi::class)
    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_video_player)
        hideSystemUI()

        playerView = findViewById(R.id.playerView)
        topBar = findViewById(R.id.topBar)
        tvTitle = findViewById(R.id.tvTitle)
        tvGestureIndicator = findViewById(R.id.tvGestureIndicator)
        tvSpeedHoldBadge = findViewById(R.id.tvSpeedHoldBadge)
        btnSpeed = findViewById(R.id.btnSpeed)
        btnResize = findViewById(R.id.btnResize)
        btnLock = findViewById(R.id.btnLock)
        btnUnlock = findViewById(R.id.btnUnlock)

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        val videoPath = intent.getStringExtra("VIDEO_PATH") ?: run { finish(); return }
        val file = File(videoPath)
        tvTitle.text = file.name

        player = ExoPlayer.Builder(this).build().apply {
            setSeekParameters(SeekParameters.CLOSEST_SYNC)
            setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            prepare()
            playWhenReady = true
        }
        playerView.player = player

        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            if (!isLocked) {
                topBar.visibility = visibility
            }
        })

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }

        btnSpeed.setOnClickListener {
            speedIndex = (speedIndex + 1) % speeds.size
            val spd = speeds[speedIndex]
            player?.playbackParameters = PlaybackParameters(spd)
            btnSpeed.text = "${spd}x"
        }

        btnResize.setOnClickListener {
            resizeIndex = (resizeIndex + 1) % resizeModes.size
            playerView.resizeMode = resizeModes[resizeIndex]
            btnResize.text = resizeLabels[resizeIndex]
        }

        findViewById<Button>(R.id.btnRotate).setOnClickListener {
            requestedOrientation = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
        }

        findViewById<Button>(R.id.btnPip).setOnClickListener { enterPipMode() }

        btnLock.setOnClickListener { toggleLock(true) }
        btnUnlock.setOnClickListener { toggleLock(false) }

        setupGestures()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        var gestureMode = 0 // 0: none, 1: brightness, 2: volume, 3: seek
        var startVolume = 0
        var startBrightness = 0.5f
        var startPosition = 0L
        var pendingSeekTarget = -1L

        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (isLocked) return true
                val p = player ?: return true
                val isRight = e.x > playerView.width / 2f
                val delta = if (isRight) 10_000L else -10_000L
                val newPos = (p.currentPosition + delta).coerceIn(0L, p.duration.coerceAtLeast(0L))
                p.seekTo(newPos)
                showIndicator(if (isRight) "+10s" else "-10s", autoHide = true)
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (isLocked) {
                    btnUnlock.visibility = if (btnUnlock.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                } else {
                    if (playerView.isControllerFullyVisible) playerView.hideController() else playerView.showController()
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (isLocked || gestureMode != 0) return
                val p = player ?: return
                isHoldSpeedActive = true
                p.playbackParameters = PlaybackParameters(2.0f)
                playerView.hideController()
                playerView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                tvSpeedHoldBadge.animate().cancel()
                tvSpeedHoldBadge.alpha = 0f
                tvSpeedHoldBadge.visibility = View.VISIBLE
                tvSpeedHoldBadge.animate().alpha(1f).setDuration(120L).start()
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                if (isLocked || isHoldSpeedActive || e1 == null) return true
                val dx = e2.x - e1.x
                val dy = e1.y - e2.y

                if (gestureMode == 0) {
                    if (abs(dx) > abs(dy) && abs(dx) > 30) {
                        gestureMode = 3
                        startPosition = player?.currentPosition ?: 0L
                    } else if (abs(dy) > 30) {
                        if (e1.x < playerView.width / 2f) {
                            gestureMode = 1
                            val cur = window.attributes.screenBrightness
                            startBrightness = if (cur < 0f) 0.5f else cur
                        } else {
                            gestureMode = 2
                            startVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                        }
                    }
                }

                when (gestureMode) {
                    1 -> {
                        val delta = dy / (playerView.height * 0.7f)
                        val newBright = (startBrightness + delta).coerceIn(0.05f, 1.0f)
                        window.attributes = window.attributes.apply { screenBrightness = newBright }
                        showIndicator("Độ sáng: ${(newBright * 100).toInt()}%")
                    }
                    2 -> {
                        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        val delta = (dy / (playerView.height * 0.7f) * maxVol).toInt()
                        val newVol = (startVolume + delta).coerceIn(0, maxVol)
                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, newVol, 0)
                        showIndicator("Âm lượng: ${(newVol * 100 / maxVol)}%")
                    }
                    3 -> {
                        val p = player ?: return true
                        val seekDelta = (dx / playerView.width * 90_000L).toLong()
                        pendingSeekTarget = (startPosition + seekDelta).coerceIn(0L, p.duration.coerceAtLeast(0L))
                        val sign = if (seekDelta >= 0) "+" else "-"
                        showIndicator("${formatTime(pendingSeekTarget)} ($sign${abs(seekDelta) / 1000}s)")
                    }
                }
                return true
            }
        })

        playerView.setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)
            if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) {
                if (isHoldSpeedActive) {
                    restorePlaybackSpeed()
                }
                if (gestureMode == 3 && pendingSeekTarget >= 0L) {
                    player?.seekTo(pendingSeekTarget)
                    pendingSeekTarget = -1L
                }
                if (gestureMode != 0) {
                    gestureMode = 0
                    tvGestureIndicator.visibility = View.GONE
                }
            }
            true
        }
    }

    private fun restorePlaybackSpeed() {
        if (!isHoldSpeedActive) return
        isHoldSpeedActive = false
        player?.playbackParameters = PlaybackParameters(speeds[speedIndex])
        tvSpeedHoldBadge.animate().cancel()
        tvSpeedHoldBadge.animate()
            .alpha(0f)
            .setDuration(150L)
            .withEndAction { tvSpeedHoldBadge.visibility = View.GONE }
            .start()
    }

    private fun toggleLock(lock: Boolean) {
        isLocked = lock
        if (lock) {
            restorePlaybackSpeed()
            playerView.useController = false
            topBar.visibility = View.GONE
            btnUnlock.visibility = View.VISIBLE
        } else {
            playerView.useController = true
            playerView.showController()
            topBar.visibility = View.VISIBLE
            btnUnlock.visibility = View.GONE
        }
    }

    private fun enterPipMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .build()
            enterPictureInPictureMode(params)
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            playerView.useController = false
            topBar.visibility = View.GONE
            btnUnlock.visibility = View.GONE
        } else {
            playerView.useController = !isLocked
        }
    }

    private fun showIndicator(text: String, autoHide: Boolean = false) {
        tvGestureIndicator.text = text
        tvGestureIndicator.visibility = View.VISIBLE
        if (autoHide) {
            tvGestureIndicator.removeCallbacks(hideIndicatorRunnable)
            tvGestureIndicator.postDelayed(hideIndicatorRunnable, 700L)
        }
    }

    private val hideIndicatorRunnable = Runnable {
        tvGestureIndicator.visibility = View.GONE
    }

    private fun formatTime(ms: Long): String {
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
    }

    private fun hideSystemUI() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onStop() {
        super.onStop()
        restorePlaybackSpeed()
        if (!isInPictureInPictureMode) {
            player?.pause()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        player?.release()
        player = null
    }
}
