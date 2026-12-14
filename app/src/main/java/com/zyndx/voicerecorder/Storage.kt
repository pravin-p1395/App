package com.zyndx.voicerecorder

import android.content.ContentValues
import android.content.Context
import android.media.*
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors

fun Context.prefs() = getSharedPreferences("zyndx", Context.MODE_PRIVATE)
fun mimeOf(name: String) = when (name.substringAfterLast('.')) {
    "mp4" -> "video/mp4"
    "ts" -> "video/mp2t"
    "aac" -> "audio/aac"
    else -> "audio/mp4"
}

object Storage {
    @Volatile var note = ""
    private val worker = Executors.newSingleThreadExecutor()

    private fun own(c: Context) = DocumentFile.fromFile(c.recordingsDir())

    private fun chosen(c: Context, tree: String): DocumentFile? = try {
        DocumentFile.fromTreeUri(c, Uri.parse(tree))?.takeIf { it.canWrite() }?.let {
            val dir = it.findFile("ZYNDX") ?: it.createDirectory("ZYNDX")
            if (dir != null && dir.findFile(".nomedia") == null) dir.createFile("application/octet-stream", ".nomedia")
            dir
        }
    } catch (e: Exception) { null }

    /** Where the next recording is written. Fails rather than silently using another place. */
    fun target(c: Context, phone: Boolean): DocumentFile {
        if (phone) return own(c)
        val tree = c.prefs().getString("folder", null) ?: return own(c)
        return chosen(c, tree) ?: throw java.io.IOException("Selected folder is unavailable. Choose it again.")
    }

    private fun folders(c: Context) =
        listOf(own(c)) + (c.prefs().getStringSet("folders", emptySet()) ?: emptySet()).mapNotNull { chosen(c, it) }

    fun recordings(c: Context): List<DocumentFile> = folders(c).flatMap { dir ->
        val all = dir.listFiles().filter { it.isFile }
        val unfinished = all.mapNotNull { it.name }.filter { it.endsWith(".ts") || it.endsWith(".aac") }
            .map { it.substringBeforeLast('.').substringBefore("_r") }
        all.filter {
            val n = it.name ?: ""
            n.endsWith(".ts") || n.endsWith(".aac") ||
                ((n.endsWith(".mp4") || n.endsWith(".m4a")) && n.substringBeforeLast('.') !in unfinished)
        }
    }.sortedByDescending { it.name }

    /** Turns every finished .ts/.aac into one seekable .mp4/.m4a, then removes the raw file. */
    fun convertAll(context: Context) {
        val c = context.applicationContext
        val raw = folders(c).flatMap { dir ->
            dir.listFiles().filter { it.name?.endsWith(".ts") == true || it.name?.endsWith(".aac") == true }.map { dir to it }
        }
        worker.execute { raw.forEach { (dir, file) -> if (file.exists() && file.length() > 0) convert(c, dir, file) } }
    }

    private fun convert(c: Context, dir: DocumentFile, raw: DocumentFile) {
        val name = raw.name ?: return
        val video = name.endsWith(".ts")
        val base = name.substringBeforeLast('.').substringBefore("_r")
        val finalName = base + if (video) ".mp4" else ".m4a"
        var out: DocumentFile? = null
        try {
            // Very large files, or too little free space: the original stays as the final recording.
            val free = c.contentResolver.openFileDescriptor(raw.uri, "r")!!.use {
                val s = android.system.Os.fstatvfs(it.fileDescriptor)
                s.f_bavail * s.f_frsize
            }
            if (raw.length() > 3_800_000_000L || free < raw.length() + 100_000_000L) {
                note = "Saved as one original file: $name"
                return
            }
            dir.findFile(finalName)?.delete()
            out = dir.createFile("application/octet-stream", finalName)!!
            c.contentResolver.openFileDescriptor(out.uri, "rw")!!.use { fd ->
                val muxer = MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                val source = MediaExtractor()
                try {
                    source.setDataSource(c, raw.uri, null)
                    val tracks = HashMap<Int, Int>()
                    for (i in 0 until source.trackCount) {
                        tracks[i] = muxer.addTrack(source.getTrackFormat(i))
                        source.selectTrack(i)
                    }
                    if (video) muxer.setOrientationHint(name.substringAfter("_r").substringBefore('.').toInt())
                    muxer.start()
                    val buffer = ByteBuffer.allocate(4 * 1024 * 1024)
                    val info = MediaCodec.BufferInfo()
                    val start = source.sampleTime
                    while (true) {
                        val size = source.readSampleData(buffer, 0)
                        if (size < 0) break
                        val key = source.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                        info.set(0, size, maxOf(0L, source.sampleTime - start),
                            if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                        muxer.writeSampleData(tracks.getValue(source.sampleTrackIndex), buffer, info)
                        source.advance()
                    }
                    muxer.stop()
                } finally {
                    source.release()
                    muxer.release()
                }
            }
            raw.delete()
            note = "Saved: $finalName"
        } catch (e: Exception) {
            out?.delete()
            note = "Could not prepare $name. The original is kept."
        }
    }

    fun saveToGallery(c: Context, file: DocumentFile): Boolean = try {
        val name = file.name!!
        val video = mimeOf(name).startsWith("video")
        val type = if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_MUSIC
        val input = c.contentResolver.openInputStream(file.uri)!!
        input.use {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(name))
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "$type/ZYNDX")
                }
                val base = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                c.contentResolver.openOutputStream(c.contentResolver.insert(base, values)!!)!!.use { out -> it.copyTo(out) }
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(type), "ZYNDX").apply { mkdirs() }
                val copy = File(dir, name)
                copy.outputStream().use { out -> it.copyTo(out) }
                MediaScannerConnection.scanFile(c, arrayOf(copy.path), arrayOf(mimeOf(name)), null)
            }
        }
        true
    } catch (e: Exception) { false }
}
