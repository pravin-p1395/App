package com.zyndx.voicerecorder

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.os.Bundle
import android.text.format.Formatter
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.core.content.FileProvider
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlin.concurrent.thread

class LibraryActivity : Activity() {
    private var files = listOf<File>()
    private val durations = HashMap<String, String>()
    private var player: MediaPlayer? = null
    private var current: File? = null
    private lateinit var empty: TextView

    private val adapter = object : BaseAdapter() {
        override fun getCount() = files.size
        override fun getItem(position: Int) = files[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, old: View?, parent: ViewGroup): View {
            val file = files[position]
            val playing = file == current && player?.isPlaying == true
            val date = DateFormat.getDateTimeInstance().format(Date(file.lastModified()))
            val size = Formatter.formatShortFileSize(this@LibraryActivity, file.length())
            return LinearLayout(this@LibraryActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(10), 0, dp(10))
                addView(label(file.name, 15f))
                addView(label("$date\n${durations[file.name] ?: "…"}, $size", 13f))
                addView(LinearLayout(context).apply {
                    addView(button(if (playing) "Pause" else "Play") { toggle(file) })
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
        empty = label("No recordings yet. Each segment appears here once saved.", 15f)
        root.addView(empty)
        root.addView(ListView(this).apply { adapter = this@LibraryActivity.adapter })
    }

    override fun onResume() { super.onResume(); load() }
    override fun onStop() { release(); adapter.notifyDataSetChanged(); super.onStop() }

    private fun load() {
        files = recordingsDir().listFiles { f -> f.isFile && f.name.endsWith(".m4a") }
            ?.sortedByDescending { it.name } ?: emptyList()
        empty.visibility = if (files.isEmpty()) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged()
        val pending = files.filter { it.name !in durations }
        thread {
            for (file in pending) {
                val meta = MediaMetadataRetriever()
                val text = try {
                    meta.setDataSource(file.absolutePath)
                    val s = (meta.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0) / 1000
                    "%d:%02d".format(s / 60, s % 60)
                } catch (e: Exception) { "Unreadable" } finally { meta.release() }
                runOnUiThread { durations[file.name] = text; adapter.notifyDataSetChanged() }
            }
        }
    }

    private fun toggle(file: File) {
        try {
            val p = player
            if (p != null && current == file) {
                if (p.isPlaying) p.pause() else p.start()
            } else {
                release()
                val next = MediaPlayer()
                player = next
                current = file
                next.setDataSource(file.absolutePath)
                next.setOnCompletionListener { release(); adapter.notifyDataSetChanged() }
                next.prepare()
                next.start()
            }
        } catch (e: Exception) {
            release()
            Toast.makeText(this, "This recording could not be played.", Toast.LENGTH_LONG).show()
        }
        adapter.notifyDataSetChanged()
    }

    private fun release() {
        player?.release()
        player = null
        current = null
    }

    private fun share(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        val send = Intent(Intent.ACTION_SEND).setType("audio/mp4").putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(file.name, uri)
        startActivity(Intent.createChooser(send, "Share recording"))
    }

    private fun confirmDelete(file: File) {
        AlertDialog.Builder(this).setTitle("Delete recording?").setMessage(file.name)
            .setPositiveButton("Delete") { _, _ ->
                if (current == file) release()
                if (!file.delete()) Toast.makeText(this, "Could not delete the file.", Toast.LENGTH_LONG).show()
                load()
            }
            .setNegativeButton("Cancel", null).show()
    }
}
