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
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = screen()
        root.addView(label("ZYNDX Voice Recorder", 22f))
        status = label("", 16f).apply { gravity = Gravity.CENTER }
        timer = label("00:00:00", 56f).apply { gravity = Gravity.CENTER; setPadding(0, dp(48), 0, dp(24)) }
        main = button("Start") {
            when (RecorderService.state) {
                State.IDLE -> start()
                State.RECORDING -> send(RecorderService.PAUSE)
                State.PAUSED -> send(RecorderService.RESUME)
            }
        }
        stop = button("Stop") { send(RecorderService.STOP) }
        listOf(timer, status, main, stop).forEach { root.addView(it) }
        root.addView(button("Recordings") { startActivity(Intent(this, LibraryActivity::class.java)) })
        root.addView(button("Battery settings") {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e: Exception) { openAppSettings() }
        })
        root.addView(label("If recording stops in the background, set this app to unrestricted in battery settings. Force stop, revoked permission or shutdown always ends recording.", 13f))
    }

    override fun onResume() { super.onResume(); refresh.run() }
    override fun onPause() { handler.removeCallbacks(refresh); super.onPause() }

    private fun render() {
        val s = RecorderService.state
        val t = RecorderService.elapsed() / 1000
        timer.text = "%02d:%02d:%02d".format(t / 3600, t / 60 % 60, t % 60)
        main.text = when (s) { State.IDLE -> "Start"; State.RECORDING -> "Pause"; State.PAUSED -> "Resume" }
        stop.isEnabled = s != State.IDLE
        val name = when (s) { State.IDLE -> "Ready"; State.RECORDING -> "Recording"; State.PAUSED -> "Paused" }
        status.text = listOf(name, RecorderService.message).filter { it.isNotEmpty() }.joinToString("\n")
    }

    private fun send(action: String) {
        startService(Intent(this, RecorderService::class.java).setAction(action))
    }

    private fun start() {
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) needed.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = needed.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1) else launch()
    }

    private fun launch() {
        if (!getSystemService(NotificationManager::class.java).areNotificationsEnabled()) {
            return explain("Turn on notifications so the recording indicator stays visible.")
        }
        try {
            startForegroundService(Intent(this, RecorderService::class.java).setAction(RecorderService.START))
        } catch (e: Exception) {
            explain("Android did not allow recording to start. Keep the app open and try again.")
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (results.isEmpty()) return
        if (results.all { it == PackageManager.PERMISSION_GRANTED }) handler.post { launch() }
        else explain("Microphone and notification permissions are needed to record.")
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
