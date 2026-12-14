package com.zyndx.voicerecorder

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.TextView
import com.zyndx.voicerecorder.RecorderService.State

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var timer: TextView
    private lateinit var main: Button
    private lateinit var stop: Button
    private lateinit var videoButton: Button
    private var wantVideo = false
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 250)
        }
    }
// MainActivity.kt mein onCreate() ke andar yeh add karo:

override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    
    // **BATTERY OPTIMIZATION OFF KARO - VIVO PHONE KE LIYE**
    if (Build.VERSION.SDK_INT >= 23) {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            intent.data = Uri.parse("package:$packageName")
            startActivity(intent)
        }
    }
    
    // **AUDIO PERMISSIONS REQUEST KARO**
    if (Build.VERSION.SDK_INT >= 23) {
        requestPermissions(
            arrayOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.CAMERA,
                Manifest.permission.POST_NOTIFICATIONS
            ),
            100
        )
    }
    
    setContentView(R.layout.activity_main)
    // ... baaki code
}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = screen()
        root.addView(label("Snap", 22f))
        status = label("", 16f).apply { gravity = Gravity.CENTER }
        timer = label("00:00:00", 56f).apply { gravity = Gravity.CENTER; setPadding(0, dp(48), 0, dp(24)) }
        main = button("Start") {
            when (RecorderService.state) {
                State.IDLE -> start(false)
                State.STARTING -> {}
                State.RECORDING -> send(RecorderService.PAUSE)
                State.PAUSED -> send(RecorderService.RESUME)
            }
        }
        stop = button("Stop") { send(RecorderService.STOP) }
        videoButton = button("Start video") { start(true) }
        listOf(timer, status, main, videoButton, stop).forEach { root.addView(it) }
        root.addView(button("Recordings") { startActivity(Intent(this, LibraryActivity::class.java)) })
        lateinit var lens: Button
        fun lensText() = "Camera: " + if (prefs().getBoolean("front", false)) "Front" else "Back"
        lens = button(lensText()) {
            if (RecorderService.state == State.IDLE) {
                prefs().edit().putBoolean("front", !prefs().getBoolean("front", false)).apply()
                lens.text = lensText()
            }
        }
        root.addView(lens)
        val names = listOf("Very low (240p, ~140 MB/hour)", "Low (480p, ~450 MB/hour)",
            "Medium (720p, ~1 GB/hour)", "High (1080p, ~2.4 GB/hour)")
        lateinit var quality: Button
        fun qualityText() = "Video: " + names[prefs().getInt("quality", 2)]
        quality = button(qualityText()) {
            AlertDialog.Builder(this).setTitle("Video quality").setItems(names.toTypedArray()) { _, i ->
                prefs().edit().putInt("quality", i).apply()
                quality.text = qualityText()
            }.show()
        }
        root.addView(quality)
        root.addView(button("Choose save folder") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 2)
        })
        if (RecorderService.state == State.IDLE) Storage.convertAll(this)
        root.addView(button("Battery settings") {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e: Exception) { openAppSettings() }
        })
        root.addView(label("If recording stops in the background, set this app to unrestricted in battery settings. Force stop, revoked permission or shutdown always ends recording.", 13f))
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (requestCode != 2 || resultCode != RESULT_OK) return
        contentResolver.takePersistableUriPermission(uri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        val all = HashSet(prefs().getStringSet("folders", emptySet()) ?: emptySet())
        all.add(uri.toString())
        prefs().edit().putString("folder", uri.toString()).putStringSet("folders", all).apply()
        Storage.note = "New recordings will be saved only in that folder."
    }

    override fun onResume() { super.onResume(); refresh.run() }
    override fun onPause() { handler.removeCallbacks(refresh); super.onPause() }

    private fun render() {
        val s = RecorderService.state
        val t = RecorderService.elapsed() / 1000
        timer.text = "%02d:%02d:%02d".format(t / 3600, t / 60 % 60, t % 60)
        main.text = when (s) { State.IDLE -> "Start voice"; State.STARTING -> "Starting…"; State.RECORDING -> "Pause"; State.PAUSED -> "Resume" }
        main.isEnabled = s != State.STARTING
        videoButton.visibility = if (s == State.IDLE) android.view.View.VISIBLE else android.view.View.GONE
        stop.isEnabled = s != State.IDLE
        val name = when (s) { State.IDLE -> "Ready"; State.STARTING -> "Starting"; State.RECORDING -> "Recording"; State.PAUSED -> "Paused" }
        status.text = listOf(name, RecorderService.message, Storage.note).filter { it.isNotEmpty() }.joinToString("\n")
    }

    private fun send(action: String) {
        startService(Intent(this, RecorderService::class.java).setAction(action))
    }

    private fun start(video: Boolean) {
        wantVideo = video
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (video) needed.add(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 33) needed.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = needed.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1) else launch()
    }

    private fun launch() {
        if (!getSystemService(NotificationManager::class.java).areNotificationsEnabled()) {
            return explain("Turn on notifications so the recording indicator stays visible.")
        }
        try {
            startForegroundService(Intent(this, RecorderService::class.java).setAction(RecorderService.START).putExtra("video", wantVideo))
        } catch (e: Exception) {
            explain("Android did not allow recording to start. Keep the app open and try again.")
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (results.isEmpty()) return
        if (results.all { it == PackageManager.PERMISSION_GRANTED }) handler.post { launch() }
        else explain("Camera (for video), microphone and notification permissions are needed to record.")
    }

    private fun explain(text: String) {
        AlertDialog.Builder(this).setMessage(text)
            .setPositiveButton("Open settings") { _, _ -> openAppSettings() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun openAppSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    }
}
