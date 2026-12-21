package com.tunadownloader.app

import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.os.Bundle
import android.os.Environment
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * In-app Samsung Gallery-style viewer for files saved in the private vault (filesDir/private_media).
 * Files here are hidden from Samsung Gallery / Google Photos until moved back to Downloads.
 */
class VaultActivity : AppCompatActivity() {

    private enum class Filter { ALL, VIDEO, PHOTO }

    private lateinit var gridView: GridView
    private lateinit var tvEmpty: TextView
    private lateinit var tvCount: TextView
    private lateinit var tabAll: TextView
    private lateinit var tabVideos: TextView
    private lateinit var tabPhotos: TextView

    private var allFiles: List<File> = emptyList()
    private var visibleFiles: List<File> = emptyList()
    private var activeFilter: Filter = Filter.ALL

    private val thumbCache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val durationCache = HashMap<String, String>()

    private val vaultDir: File
        get() = File(filesDir, "private_media").apply { if (!exists()) mkdirs() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_vault)

        tvEmpty = findViewById(R.id.tvEmpty)
        tvCount = findViewById(R.id.tvCount)
        gridView = findViewById(R.id.gridView)
        tabAll = findViewById(R.id.tabAll)
        tabVideos = findViewById(R.id.tabVideos)
        tabPhotos = findViewById(R.id.tabPhotos)

        gridView.setOnItemClickListener { _, _, position, _ ->
            visibleFiles.getOrNull(position)?.let { openViewer(it) }
        }
        gridView.setOnItemLongClickListener { _, _, position, _ ->
            visibleFiles.getOrNull(position)?.let { showActions(it) }
            true
        }

        tabAll.setOnClickListener { setFilter(Filter.ALL) }
        tabVideos.setOnClickListener { setFilter(Filter.VIDEO) }
        tabPhotos.setOnClickListener { setFilter(Filter.PHOTO) }
        findViewById<Button>(R.id.btnBack).setOnClickListener { finish() }

        refreshList()
    }

    private fun setFilter(filter: Filter) {
        activeFilter = filter
        updateTabUI()
        applyFilter()
    }

    private fun updateTabUI() {
        val tabs = listOf(tabAll to Filter.ALL, tabVideos to Filter.VIDEO, tabPhotos to Filter.PHOTO)
        for ((view, f) in tabs) {
            if (f == activeFilter) {
                view.setBackgroundResource(R.drawable.bg_pill_primary)
                view.setTextColor(ContextCompat.getColor(this, R.color.white))
            } else {
                view.background = null
                view.setTextColor(ContextCompat.getColor(this, R.color.ash))
            }
        }
    }

    private fun refreshList() {
        allFiles = vaultDir.listFiles()
            ?.filter { it.isFile }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
        applyFilter()
    }

    private fun applyFilter() {
        visibleFiles = when (activeFilter) {
            Filter.ALL -> allFiles
            Filter.VIDEO -> allFiles.filter { isVideoFile(it) }
            Filter.PHOTO -> allFiles.filter { !isVideoFile(it) }
        }
        tvCount.text = "${visibleFiles.size} tệp"
        tvEmpty.visibility = if (visibleFiles.isEmpty()) View.VISIBLE else View.GONE
        gridView.visibility = if (visibleFiles.isEmpty()) View.GONE else View.VISIBLE
        gridView.adapter = VaultGridAdapter()
    }

    private inner class VaultGridAdapter : BaseAdapter() {
        override fun getCount(): Int = visibleFiles.size
        override fun getItem(position: Int): File = visibleFiles[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: LayoutInflater.from(this@VaultActivity)
                .inflate(R.layout.item_vault, parent, false)
            val ivThumb = view.findViewById<ImageView>(R.id.ivThumb)
            val tvDuration = view.findViewById<TextView>(R.id.tvDuration)
            val file = visibleFiles[position]
            val key = "${file.absolutePath}:${file.lastModified()}"
            val isVideo = isVideoFile(file)

            ivThumb.tag = key
            val cachedThumb = thumbCache.get(key)
            if (cachedThumb != null) {
                ivThumb.setImageBitmap(cachedThumb)
            } else {
                ivThumb.setImageDrawable(null)
            }

            if (isVideo) {
                val cachedDur = durationCache[key]
                tvDuration.text = cachedDur ?: "VIDEO"
                tvDuration.visibility = View.VISIBLE
            } else {
                tvDuration.visibility = View.GONE
            }

            if (cachedThumb == null || (isVideo && !durationCache.containsKey(key))) {
                lifecycleScope.launch(Dispatchers.IO) {
                    val (thumb, duration) = loadThumbAndDuration(file, isVideo)
                    if (thumb != null) thumbCache.put(key, thumb)
                    if (duration != null) durationCache[key] = duration
                    withContext(Dispatchers.Main) {
                        if (ivThumb.tag == key) {
                            thumb?.let { ivThumb.setImageBitmap(it) }
                            if (isVideo && duration != null) {
                                tvDuration.text = duration
                                tvDuration.visibility = View.VISIBLE
                            }
                        }
                    }
                }
            }
            return view
        }
    }

    private fun loadThumbAndDuration(file: File, isVideo: Boolean): Pair<Bitmap?, String?> {
        return if (isVideo) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                val durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                val durText = durMs?.let { formatDuration(it) }
                val raw = retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.frameAtTime
                val scaled = raw?.let { scaleCenterThumb(it, 360) }
                scaled to durText
            } catch (_: Exception) {
                null to null
            } finally {
                runCatching { retriever.release() }
            }
        } else {
            try {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, opts)
                var sample = 1
                while (opts.outWidth / sample > 512 && opts.outHeight / sample > 512) {
                    sample *= 2
                }
                val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeFile(file.absolutePath, decodeOpts) to null
            } catch (_: Exception) {
                null to null
            }
        }
    }

    private fun scaleCenterThumb(src: Bitmap, maxDim: Int): Bitmap {
        val ratio = minOf(maxDim.toFloat() / src.width, maxDim.toFloat() / src.height)
        if (ratio >= 1f) return src
        val w = (src.width * ratio).toInt().coerceAtLeast(1)
        val h = (src.height * ratio).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(src, w, h, true)
        if (scaled !== src) src.recycle()
        return scaled
    }

    private fun formatDuration(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
    }

    private fun isVideoFile(file: File): Boolean =
        file.extension.lowercase() in setOf("mp4", "ts", "mkv", "webm", "mov")

    private fun openViewer(file: File) {
        if (isVideoFile(file)) {
            startActivity(Intent(this, VideoPlayerActivity::class.java).putExtra("VIDEO_PATH", file.absolutePath))
            return
        }
        val dialog = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0A0A0A"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val mediaView = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(BitmapFactory.decodeFile(file.absolutePath))
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(24, 16, 24, 24)
            addView(Button(this@VaultActivity).apply {
                text = "Chuyển ra Bộ sưu tập"
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    moveToGallery(file)
                    dialog.dismiss()
                }
            })
            addView(Button(this@VaultActivity).apply {
                text = "Đóng"
                setOnClickListener { dialog.dismiss() }
            })
        }

        container.addView(mediaView)
        container.addView(btnRow)
        dialog.setContentView(container)
        dialog.show()
    }

    private fun showActions(file: File) {
        AlertDialog.Builder(this)
            .setTitle(file.name)
            .setItems(arrayOf("Xem", "Chuyển ra Bộ sưu tập", "Xóa khỏi Kho riêng")) { _, which ->
                when (which) {
                    0 -> openViewer(file)
                    1 -> moveToGallery(file)
                    2 -> {
                        val key = "${file.absolutePath}:${file.lastModified()}"
                        thumbCache.remove(key)
                        durationCache.remove(key)
                        file.delete()
                        Toast.makeText(this, "Đã xóa file.", Toast.LENGTH_SHORT).show()
                        refreshList()
                    }
                }
            }
            .show()
    }

    private fun moveToGallery(file: File) {
        runCatching {
            val publicDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "SocialDownloader"
            ).apply { if (!exists()) mkdirs() }
            val dest = File(publicDir, file.name)
            file.inputStream().use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            val key = "${file.absolutePath}:${file.lastModified()}"
            thumbCache.remove(key)
            durationCache.remove(key)
            file.delete()
            MediaScannerConnection.scanFile(applicationContext, arrayOf(dest.absolutePath), null, null)
            Toast.makeText(this, "Đã chuyển ra Downloads/SocialDownloader", Toast.LENGTH_SHORT).show()
            refreshList()
        }.onFailure { e ->
            Toast.makeText(this, "Không chuyển được: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}
