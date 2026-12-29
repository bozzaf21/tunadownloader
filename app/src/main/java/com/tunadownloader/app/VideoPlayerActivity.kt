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
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import android.widget.Toast
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerView
import androidx.media3.ui.TimeBar
import java.io.File
import kotlin.math.abs

@OptIn(UnstableApi::class)
class VideoPlayerActivity : AppCompatActivity() {

    private lateinit var playerView: PlayerView
    private lateinit var controlsOverlay: View
    private lateinit var tvTitle: TextView
    private lateinit var tvPosition: TextView
    private lateinit var tvDuration: TextView
    private lateinit var tvResizeLabel: TextView
    private lateinit var tvSpeedLabel: TextView
    private lateinit var tvGestureIndicator: TextView
    private lateinit var tvSpeedHoldBadge: View
    private lateinit var btnPlayPause: ImageButton
    private lateinit var timeBar: DefaultTimeBar
    private lateinit var btnUnlock: Button

    private var player: ExoPlayer? = null
    private lateinit var audioManager: AudioManager
    private val handler = Handler(Looper.getMainLooper())

    private var isLocked = false
    private var isControlsVisible = true
    private var isHoldSpeedActive = false
    private var isScrubbing = false

    private val speeds = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
    private var speedIndex = 2

    private val resizeModes = intArrayOf(
        AspectRatioFrameLayout.RESIZE_MODE_FIT,
        AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
        AspectRatioFrameLayout.RESIZE_MODE_FILL
    )
    private val resizeLabels = arrayOf("Vừa", "Phóng", "Đầy")
    private var resizeIndex = 0

    private val hideControlsRunnable = Runnable { setControlsVisible(false) }

    private val progressRunnable = object : Runnable {
        override fun run() {
            updateProgress()
            if (isControlsVisible && player != null) {
                handler.postDelayed(this, 250L)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_video_player)
        hideSystemUI()

        playerView = findViewById(R.id.playerView)
        controlsOverlay = findViewById(R.id.controlsOverlay)
        tvTitle = findViewById(R.id.tvTitle)
        tvPosition = findViewById(R.id.tvPosition)
        tvDuration = findViewById(R.id.tvDuration)
        tvResizeLabel = findViewById(R.id.tvResizeLabel)
        tvSpeedLabel = findViewById(R.id.tvSpeedLabel)
        tvGestureIndicator = findViewById(R.id.tvGestureIndicator)
        tvSpeedHoldBadge = findViewById(R.id.tvSpeedHoldBadge)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        timeBar = findViewById(R.id.timeBar)
        btnUnlock = findViewById(R.id.btnUnlock)

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        val videoPath = intent.getStringExtra("VIDEO_PATH") ?: run { finish(); return }
        val file = File(videoPath)
        tvTitle.text = file.name

        player = ExoPlayer.Builder(this).build().apply {
            setSeekParameters(SeekParameters.CLOSEST_SYNC)
            setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    updatePlayPauseIcon(isPlaying)
                    if (isPlaying && isControlsVisible) {
                        scheduleHideControls()
                    } else if (!isPlaying) {
                        handler.removeCallbacks(hideControlsRunnable)
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    updateProgress()
                }

                override fun onPlayerError(error: PlaybackException) {
                    Toast.makeText(
                        this@VideoPlayerActivity,
                        "Lỗi phát video: ${error.errorCodeName}",
                        Toast.LENGTH_LONG
                    ).show()
                    setControlsVisible(true)
                }
            })
            prepare()
            playWhenReady = true
        }
        playerView.player = player

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.btnPip).setOnClickListener { enterPipMode() }
        findViewById<ImageButton>(R.id.btnMore).setOnClickListener { showSpeedDialog() }

        btnPlayPause.setOnClickListener {
            val p = player ?: return@setOnClickListener
            if (p.isPlaying) p.pause() else p.play()
            scheduleHideControls()
        }

        findViewById<ImageButton>(R.id.btnRew).setOnClickListener {
            seekBy(-10_000L)
            showIndicator("-10s", autoHide = true)
            scheduleHideControls()
        }

        findViewById<ImageButton>(R.id.btnFwd).setOnClickListener {
            seekBy(10_000L)
            showIndicator("+10s", autoHide = true)
            scheduleHideControls()
        }

        findViewById<View>(R.id.btnLock).setOnClickListener { toggleLock(true) }
        btnUnlock.setOnClickListener { toggleLock(false) }

        findViewById<View>(R.id.btnRotate).setOnClickListener {
            requestedOrientation = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
            scheduleHideControls()
        }

        findViewById<View>(R.id.btnResize).setOnClickListener {
            resizeIndex = (resizeIndex + 1) % resizeModes.size
            playerView.resizeMode = resizeModes[resizeIndex]
            tvResizeLabel.text = resizeLabels[resizeIndex]
            scheduleHideControls()
        }

        findViewById<View>(R.id.btnSpeed).setOnClickListener {
            showSpeedDialog()
        }

        timeBar.addListener(object : TimeBar.OnScrubListener {
            override fun onScrubStart(timeBar: TimeBar, position: Long) {
                isScrubbing = true
                handler.removeCallbacks(hideControlsRunnable)
                tvPosition.text = formatTime(position)
            }

            override fun onScrubMove(timeBar: TimeBar, position: Long) {
                tvPosition.text = formatTime(position)
            }

            override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) {
                isScrubbing = false
                if (!canceled) {
                    player?.seekTo(position)
                }
                scheduleHideControls()
            }
        })

        setupGestures()
        handler.post(progressRunnable)
        scheduleHideControls()
    }

    private fun showSpeedDialog() {
        handler.removeCallbacks(hideControlsRunnable)
        val labels = speeds.map { "${it}x" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Tốc độ phát")
            .setSingleChoiceItems(labels, speedIndex) { dialog, which ->
                speedIndex = which
                val spd = speeds[speedIndex]
                player?.playbackParameters = PlaybackParameters(spd)
                tvSpeedLabel.text = if (spd == 1.0f) "Tốc độ" else "${spd}x"
                dialog.dismiss()
                scheduleHideControls()
            }
            .setOnCancelListener { scheduleHideControls() }
            .show()
    }

    private fun seekBy(deltaMs: Long) {
        val p = player ?: return
        val newPos = (p.currentPosition + deltaMs).coerceIn(0L, p.duration.coerceAtLeast(0L))
        p.seekTo(newPos)
        updateProgress()
    }

    private fun updatePlayPauseIcon(isPlaying: Boolean) {
        btnPlayPause.setImageResource(
            if (isPlaying) R.drawable.ic_player_pause else R.drawable.ic_player_play
        )
    }

    private fun updateProgress() {
        val p = player ?: return
        val duration = p.duration.coerceAtLeast(0L)
        val position = p.currentPosition.coerceAtLeast(0L)
        tvDuration.text = formatTime(duration)
        if (!isScrubbing) {
            tvPosition.text = formatTime(position)
            timeBar.setPosition(position)
        }
        timeBar.setDuration(duration)
        timeBar.setBufferedPosition(p.bufferedPosition.coerceAtLeast(0L))
    }

    private fun setControlsVisible(visible: Boolean) {
        if (isLocked && visible) return
        isControlsVisible = visible
        controlsOverlay.animate().cancel()
        if (visible) {
            controlsOverlay.visibility = View.VISIBLE
            controlsOverlay.animate().alpha(1f).setDuration(150L).start()
            handler.removeCallbacks(progressRunnable)
            handler.post(progressRunnable)
            scheduleHideControls()
        } else {
            handler.removeCallbacks(hideControlsRunnable)
            handler.removeCallbacks(progressRunnable)
            controlsOverlay.animate()
                .alpha(0f)
                .setDuration(180L)
                .withEndAction { controlsOverlay.visibility = View.GONE }
                .start()
        }
    }

    private fun scheduleHideControls() {
        handler.removeCallbacks(hideControlsRunnable)
        if (player?.isPlaying == true && !isScrubbing && !isLocked) {
            handler.postDelayed(hideControlsRunnable, 3500L)
        }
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
                val isRight = e.x > playerView.width / 2f
                seekBy(if (isRight) 10_000L else -10_000L)
                showIndicator(if (isRight) "+10s" else "-10s", autoHide = true)
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (isLocked) {
                    btnUnlock.visibility = if (btnUnlock.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                } else {
                    setControlsVisible(!isControlsVisible)
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (isLocked || gestureMode != 0) return
                val p = player ?: return
                isHoldSpeedActive = true
                p.playbackParameters = PlaybackParameters(2.0f)
                setControlsVisible(false)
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
            setControlsVisible(false)
            btnUnlock.visibility = View.VISIBLE
        } else {
            btnUnlock.visibility = View.GONE
            setControlsVisible(true)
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
            setControlsVisible(false)
            btnUnlock.visibility = View.GONE
        } else if (!isLocked) {
            setControlsVisible(true)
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
        handler.removeCallbacks(progressRunnable)
        handler.removeCallbacks(hideControlsRunnable)
        if (!isInPictureInPictureMode) {
            player?.pause()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        player?.release()
        player = null
    }
}
