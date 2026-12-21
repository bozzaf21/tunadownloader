package com.tunadownloader.app

import android.app.Dialog
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.MediaController
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.io.File

/**
 * In-app viewer for files saved in the private vault (filesDir/private_media).
 * Files here are hidden from Samsung Gallery / Google Photos until moved back to Downloads.
 */
class VaultActivity : AppCompatActivity() {

    private lateinit var listView: ListView
    private lateinit var tvEmpty: TextView
    private lateinit var tvCount: TextView
    private var files: List<File> = emptyList()

    private val vaultDir: File
        get() = File(filesDir, "private_media").apply { if (!exists()) mkdirs() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_vault)

        tvEmpty = findViewById(R.id.tvEmpty)
        tvCount = findViewById(R.id.tvCount)
        listView = findViewById(R.id.listView)
        listView.setOnItemClickListener { _, _, position, _ ->
            files.getOrNull(position)?.let { openViewer(it) }
        }
        listView.setOnItemLongClickListener { _, _, position, _ ->
            files.getOrNull(position)?.let { showActions(it) }
            true
        }
        findViewById<Button>(R.id.btnBack).setOnClickListener { finish() }
        refreshList()
    }

    private fun refreshList() {
        files = vaultDir.listFiles()
            ?.filter { it.isFile }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
        tvCount.text = "${files.size} tệp"
        tvEmpty.visibility = if (files.isEmpty()) View.VISIBLE else View.GONE
        listView.adapter = object : BaseAdapter() {
            override fun getCount(): Int = files.size
            override fun getItem(position: Int): File = files[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = convertView ?: LayoutInflater.from(this@VaultActivity)
                    .inflate(R.layout.item_vault, parent, false)
                val f = files[position]
                val isVideo = isVideoFile(f)
                val sizeKb = f.length() / 1024
                val sizeText = if (sizeKb >= 1024) "${sizeKb / 1024} MB" else "$sizeKb KB"
                view.findViewById<TextView>(R.id.tvBadge).text = if (isVideo) "VIDEO" else "ẢNH"
                view.findViewById<TextView>(R.id.tvName).text = f.name
                view.findViewById<TextView>(R.id.tvMeta).text = "${f.extension.uppercase()} · $sizeText"
                return view
            }
        }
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
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val mediaView = if (isVideoFile(file)) {
            VideoView(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                val mc = MediaController(this@VaultActivity)
                mc.setAnchorView(this)
                setMediaController(mc)
                setVideoURI(Uri.fromFile(file))
                setOnPreparedListener { start() }
                setOnErrorListener { _, _, _ ->
                    Toast.makeText(this@VaultActivity, "Không phát được video này trong trình phát mặc định.", Toast.LENGTH_LONG).show()
                    true
                }
            }
        } else {
            ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageBitmap(BitmapFactory.decodeFile(file.absolutePath))
            }
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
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
        dialog.setOnDismissListener {
            if (mediaView is VideoView) mediaView.stopPlayback()
        }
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
            file.delete()
            MediaScannerConnection.scanFile(applicationContext, arrayOf(dest.absolutePath), null, null)
            Toast.makeText(this, "Đã chuyển ra Downloads/SocialDownloader", Toast.LENGTH_SHORT).show()
            refreshList()
        }.onFailure { e ->
            Toast.makeText(this, "Không chuyển được: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}
