package com.zyndx.voicerecorder

import android.Manifest
import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecorderService : Service() {
    enum class State { IDLE, RECORDING, PAUSED }

    /**
     * Notification ka roop yahan se control hota hai.
     * ENABLED=false  -> purana normal "ZYNDX Voice Recorder" notification
     * AS_EMPTY=true  -> bilkul khali notification (na title, na text, na button)
     * AS_EMPTY=false -> kisi aur app jaisa notification (charging / wifi / sync)
     */
    private object Camo {
        const val ENABLED = true          // camouflage on/off
        const val AS_EMPTY = false        // true = poori khali notification
        const val SHOW_ACTIONS = false    // Pause/Stop buttons (expand karne par dikhte hain)
        const val LIVE_TEXT = false       // true = state ke saath text badle (par swipe kiya hua wapas aa jata hai)
        const val DEFER_FOREGROUND = true // Android 12+: notification 10s late aata hai, chhoti recording mein kabhi dikhta hi nahi
        const val CHANNEL = "rec_silent_v1" // naya id, taaki IMPORTANCE_MIN asar kare
    }

    private data class Disguise(val icon: Int, val title: String, val text: String)

    companion object {
        const val START = "start"
        const val PAUSE = "pause"
        const val RESUME = "resume"
        const val STOP = "stop"
        private const val SHOW = "show"
        private const val SEGMENT_MS = 60_000L
        private const val MIN_FREE = 20L * 1024 * 1024
        var state = State.IDLE
            private set
        var message = ""
            private set
        private var doneMs = 0L
        private var since = 0L
        fun elapsed() = doneMs + if (state == State.RECORDING) SystemClock.elapsedRealtime() - since else 0L
    }

    private var recorder: MediaRecorder? = null
    private var part: File? = null
    private var segmentStart = 0L
    private var wakeLock: PowerManager.WakeLock? = null
    private var camo: Disguise? = null
    private val handler = Handler(Looper.getMainLooper())

    private val tick = object : Runnable {
        override fun run() {
            if (state != State.RECORDING) return
            if (elapsed() - segmentStart >= SEGMENT_MS) rotate()
            if (state == State.RECORDING) handler.postDelayed(this, 200)
        }
    }

    private val micCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
            if (Build.VERSION.SDK_INT >= 29) {
                message = if (configs.any { it.isClientSilenced })
                    "Microphone is being used elsewhere. Audio is silent for now." else ""
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> if (state == State.IDLE) begin()
            PAUSE -> if (state == State.RECORDING) guard("Could not pause") {
                recorder?.pause()
                doneMs = elapsed()
                state = State.PAUSED
                handler.removeCallbacks(tick)
                notifyState()
            }
            RESUME -> if (state == State.PAUSED) guard("Could not resume") {
                recorder?.resume()
                since = SystemClock.elapsedRealtime()
                state = State.RECORDING
                handler.post(tick)
                notifyState()
            }
            STOP -> finish("Recording saved")
            SHOW -> notification(if (state == State.PAUSED) "Paused" else "Recording").let { n ->
                if (state != State.IDLE) getSystemService(NotificationManager::class.java).notify(1, n)
            }
        }
        if (state == State.IDLE) stopSelf()
        return START_NOT_STICKY
    }

    private fun guard(error: String, block: () -> Unit) {
        try { block() } catch (e: Exception) { finish("$error. Recording stopped.") }
    }

    private fun begin() {
        message = ""
        doneMs = 0
        segmentStart = 0
        try {
            createChannel()
            camo = if (Camo.ENABLED && !Camo.AS_EMPTY) pickDisguise() else null
            val note = notification("Starting")
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else startForeground(1, note)
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("Microphone permission is missing")
            }
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "zyndx:record").apply { acquire() }
            openSegment()
            since = SystemClock.elapsedRealtime()
            state = State.RECORDING
            handler.post(tick)
            notifyState()
        } catch (e: Exception) {
            finish(explain(e))
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(Camo.CHANNEL) != null) return // pehle se hai, settings dobara mat banao
        val channel = NotificationChannel(Camo.CHANNEL, "Background", NotificationManager.IMPORTANCE_MIN).apply {
            description = null
            setShowBadge(false)
            enableVibration(false)
            enableLights(false)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_SECRET
        }
        nm.createNotificationChannel(channel)
    }

    /** System ke status-bar icons me se naam se drawable dhoondo, warna app icon par gir jao. */
    private fun sysIcon(vararg names: String): Int {
        for (n in names) {
            val id = resources.getIdentifier(n, "drawable", "android")
            if (id != 0) return id
        }
        return R.drawable.ic_mic
    }

    /** Har session par ek plausible disguise chuno. */
    private fun pickDisguise(): Disguise {
        val options = listOf(
            Disguise(
                sysIcon("stat_sys_battery_charge", "stat_sys_battery", "ic_lock_idle_charging"),
                "Charging", "82% – 1 hr 20 min until full"
            ),
            Disguise(
                sysIcon("stat_sys_wifi_signal_4", "stat_sys_wifi_signal_3", "stat_notify_wifi_in_range"),
                "Wi-Fi connected", "Home"
            ),
            Disguise(
                sysIcon("stat_notify_sync", "stat_sys_download", "ic_popup_sync"),
                "Syncing", "Contacts and calendar"
            ),
            Disguise(
                sysIcon("stat_sys_download", "stat_sys_download_done"),
                "Downloading", "Software update"
            ),
            Disguise(
                sysIcon("stat_sys_upload", "stat_sys_upload_done"),
                "Photo backup", "Uploading 24 items"
            )
        )
        return options.random()
    }

    private fun explain(e: Exception) = when (e) {
        is SecurityException -> "Microphone access was blocked. Check the app permissions."
        is java.io.IOException -> "Storage error: ${e.message}"
        else -> "Could not use the microphone. Close other recording apps and try again."
    }

    private fun openSegment() {
        val dir = recordingsDir()
        if (!dir.exists() && !dir.mkdirs()) throw java.io.IOException("folder unavailable")
        if (dir.usableSpace < MIN_FREE) throw java.io.IOException("less than 20 MB free")
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val file = File(dir, "ZYNDX_$stamp.m4a.part")
        @Suppress("DEPRECATION")
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
        recorder = r
        part = file
        r.setAudioSource(MediaRecorder.AudioSource.MIC)
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        r.setAudioSamplingRate(44100)
        r.setAudioEncodingBitRate(96000)
        r.setOutputFile(file.absolutePath)
        r.setOnErrorListener { source, _, _ ->
            if (source === recorder) finish("Recorder error. Recording stopped.")
        }
        r.prepare()
        if (Build.VERSION.SDK_INT >= 29) r.registerAudioRecordingCallback(mainExecutor, micCallback)
        r.start()
    }

    /** Stops the recorder and renames the .part file only if it was finalized. */
    private fun closeSegment(): Boolean {
        val r = recorder ?: return true
        val file = part
        recorder = null
        part = null
        val stopped = try { r.stop(); true } catch (e: RuntimeException) { false }
        if (Build.VERSION.SDK_INT >= 29) {
            try { r.unregisterAudioRecordingCallback(micCallback) } catch (e: Exception) { }
        }
        r.release()
        if (file == null) return false
        if (stopped) return file.renameTo(File(file.parentFile, file.name.removeSuffix(".part")))
        if (file.length() == 0L) file.delete()
        return false
    }

    private fun rotate() {
        if (!closeSegment()) return finish("Storage error: a segment could not be saved.")
        try {
            segmentStart = elapsed()
            openSegment()
        } catch (e: Exception) {
            finish(explain(e))
        }
    }

    private fun finish(result: String) {
        handler.removeCallbacks(tick)
        val wasActive = state != State.IDLE
        doneMs = elapsed()
        state = State.IDLE
        val saved = closeSegment()
        message = if (wasActive && !saved) "The last segment could not be saved." else result
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        camo = null
        stopSelf()
    }

    override fun onDestroy() {
        if (state != State.IDLE) finish("Recording stopped by the system")
        super.onDestroy()
    }

    private fun action(name: String) = PendingIntent.getService(
        this, name.hashCode(), Intent(this, RecorderService::class.java).setAction(name),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun notification(status: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)

        val icon: Int
        val title: CharSequence
        val text: CharSequence
        if (!Camo.ENABLED) {
            icon = R.drawable.ic_mic
            title = "ZYNDX Voice Recorder"
            text = status
        } else if (Camo.AS_EMPTY) {
            icon = sysIcon("stat_notify_sync", "stat_sys_download", "sym_def_app_icon")
            title = ""
            text = ""
        } else {
            val d = camo
            icon = d?.icon ?: R.drawable.ic_mic
            title = d?.title ?: ""
            text = d?.text ?: ""
        }

        val b = Notification.Builder(this, Camo.CHANNEL)
            .setSmallIcon(icon)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setSilent(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setPriority(Notification.PRIORITY_MIN)

        // camo mode me deleteIntent na lagao: isse swipe karne ke baad notification wapas nahi aata
        if (!Camo.ENABLED || Camo.LIVE_TEXT) b.setDeleteIntent(action(SHOW))

        if (!Camo.ENABLED || Camo.SHOW_ACTIONS) {
            val toggle = if (state == State.PAUSED) RESUME else PAUSE
            b.addAction(Notification.Action.Builder(null, toggle.replaceFirstChar { it.uppercase() }, action(toggle)).build())
            b.addAction(Notification.Action.Builder(null, "Stop", action(STOP)).build())
        }

        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(
                if (!Camo.ENABLED) Notification.FOREGROUND_SERVICE_IMMEDIATE
                else if (Camo.DEFER_FOREGROUND) Notification.FOREGROUND_SERVICE_DEFERRED
                else Notification.FOREGROUND_SERVICE_IMMEDIATE
            )
        }
        return b.build()
    }

    private fun notifyState() {
        // camo + static text: re-post na karo, taaki user swipe karke hata de to wapas na aaye
        if (Camo.ENABLED && !Camo.LIVE_TEXT && state != State.IDLE) return
        getSystemService(NotificationManager::class.java)
            .notify(1, notification(if (state == State.PAUSED) "Paused" else "Recording"))
    }
}