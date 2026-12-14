package com.zyndx.voicerecorder

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.graphics.Bitmap
import android.os.Bundle
import android.text.format.Formatter
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.core.content.FileProvider
import java.io.File
import androidx.documentfile.provider.DocumentFile
import java.text.DateFormat
import java.util.Date
import kotlin.concurrent.thread

class LibraryActivity : Activity() {
    private var files = listOf<DocumentFile>()
    private val durations = HashMap<String, String>()
    private val previews = HashMap<String, Bitmap>()
    private lateinit var empty: TextView

    private val adapter = object : BaseAdapter() {
        override fun getCount() = files.size
        override fun getItem(position: Int) = files[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, old: View?, parent: ViewGroup): View {
            val file = files[position]
            val name = file.name ?: ""
            val date = DateFormat.getDateTimeInstance().format(Date(file.lastModified()))
            val size = Formatter.formatShortFileSize(this@LibraryActivity, file.length())
            return LinearLayout(this@LibraryActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(10), 0, dp(10))
                previews[name]?.let { addView(ImageView(context).apply { setImageBitmap(it); setOnClickListener { play(file) } }) }
                addView(label((if (mimeOf(name).startsWith("video") || name.endsWith(".ts")) "Video: " else "Voice: ") + name, 15f))
                addView(label("$date\n${durations[name] ?: "…"}, $size", 13f))
                addView(LinearLayout(context).apply {
                    addView(button("Play") { play(file) })
                    addView(button(if (mimeOf(name).startsWith("video")) "To gallery" else "Save to phone") { export(file) })
                    addView(button("Share") { share(file) })
                    addView(button("Delete") { confirmDelete(file) })
                })
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = screen()
        root.addView(label("Recordings", 22f))
        root.addView(button("Refresh") { load() })
        empty = label("No recordings yet. Stop a recording to see it here.", 15f)
        root.addView(empty)
        root.addView(ListView(this).apply { adapter = this@LibraryActivity.adapter })
    }

    override fun onResume() { super.onResume(); load() }

    private fun play(file: DocumentFile) {
        startActivity(Intent(this, PlayerActivity::class.java).putExtra("uri", file.uri.toString()).putExtra("name", file.name))
    }

    private fun load() {
        files = Storage.recordings(this)
        empty.visibility = if (files.isEmpty()) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged()
        val pending = files.filter { it.name !in durations }
        thread {
            for (file in pending) {
                val meta = MediaMetadataRetriever()
                val text = try {
                    meta.setDataSource(applicationContext, file.uri)
                    val s = (meta.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0) / 1000
                    if (file.name?.endsWith(".mp4") == true) meta.getFrameAtTime(0)?.let {
                        val small = Bitmap.createScaledBitmap(it, dp(160), dp(160) * it.height / it.width, true)
                        runOnUiThread { previews[file.name ?: ""] = small }
                    }
                    "%d:%02d".format(s / 60, s % 60)
                } catch (e: Exception) { "Unreadable" } finally { meta.release() }
                runOnUiThread { durations[file.name ?: ""] = text; adapter.notifyDataSetChanged() }
            }
        }
    }

    private fun export(file: DocumentFile) {
        if (android.os.Build.VERSION.SDK_INT < 29 &&
            checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != 0) {
            return requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 3)
        }
        thread {
            val ok = Storage.saveToGallery(applicationContext, file)
            runOnUiThread {
                Toast.makeText(this, if (ok) "Saved to phone" else "Could not save", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun share(file: DocumentFile) {
        val uri = if (file.uri.scheme == "file") FileProvider.getUriForFile(this, "$packageName.files", File(file.uri.path!!)) else file.uri
        val send = Intent(Intent.ACTION_SEND).setType(mimeOf(file.name ?: "")).putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri("recording", uri)
        startActivity(Intent.createChooser(send, "Share recording"))
    }

    private fun confirmDelete(file: DocumentFile) {
        AlertDialog.Builder(this).setTitle("Delete recording?").setMessage(file.name ?: "")
            .setPositiveButton("Delete") { _, _ ->
                if (!file.delete()) Toast.makeText(this, "Could not delete the file.", Toast.LENGTH_LONG).show()
                load()
            }
            .setNegativeButton("Cancel", null).show()
    }
}
