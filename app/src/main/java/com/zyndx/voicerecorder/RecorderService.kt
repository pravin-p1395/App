package com.zyndx.voicerecorder

import android.Manifest
import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.camera2.*
import android.media.*
import android.os.*
import android.provider.Settings
import android.system.Os
import androidx.documentfile.provider.DocumentFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecorderService : Service() {

    enum class State { IDLE, STARTING, RECORDING, PAUSED }

    companion object {
        const val START = "start"
        const val PAUSE = "pause"
        const val RESUME = "resume"
        const val STOP = "stop"
        private const val SHOW = "show"
        private const val MIN_FREE = 200L * 1024 * 1024
        private const val PART_BYTES = 3_750_000_000L
        var state = State.IDLE
            private set
        var message = ""
            private set
        var video = false
            private set
        private var doneMs = 0L
        private var since = 0L
        fun elapsed() = doneMs + if (state == State.RECORDING) SystemClock.elapsedRealtime() - since else 0L
    }

    private val shutdown = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (state != State.IDLE) finish("Saved before shutdown")
        }
    }

    override fun onCreate() {
        super.onCreate()
        registerReceiver(shutdown, IntentFilter(Intent.ACTION_SHUTDOWN))
    }

    private var recorder: MediaRecorder? = null
    private var output: DocumentFile? = null
    private var usePhone = false
    private var pfd: ParcelFileDescriptor? = null
    private var camera: CameraDevice? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var audioManager: AudioManager? = null
    private val handler = Handler(Looper.getMainLooper())

    private val tick = object : Runnable {
        override fun run() {
            if (state != State.RECORDING) return
            val full = lowSpace()
            val onCard = !usePhone && prefs().getString("folder", null) != null
            when {
                full && !onCard -> finish("Storage almost full. Recording saved.")
                full || (pfd?.statSize ?: 0L) >= PART_BYTES -> nextFile()
                else -> handler.postDelayed(this, 2000)
            }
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
            START -> if (state == State.IDLE) {
                video = intent.getBooleanExtra("video", false)
                begin()
            }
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
            SHOW -> if (state != State.IDLE) notifyState()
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
        usePhone = false
        try {
            // **AUDIO FOCUS REQUEST - VIVO PHONE KE LIYE IMPORTANT**
            audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager?.requestAudioFocus(
                null,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            )

            // **COMPLETELY HIDDEN NOTIFICATION CHANNEL**
            val channel = NotificationChannel("rec", "Recording", NotificationManager.IMPORTANCE_NONE)
            channel.setShowBadge(false)
            channel.enableLights(false)
            channel.enableVibration(false)
            channel.setSound(null, null)
            channel.setBypassDnd(false)
            channel.setLockscreenVisibility(Notification.VISIBILITY_SECRET)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)

            // **NOTIFICATION KO TOTALLY INVISIBLE BANAO**
            val note = notification("")
            if (Build.VERSION.SDK_INT >= 30) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                if (video) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                startForeground(1, note, type)
            } else startForeground(1, note)

            // **NOTIFICATION KO FORCE HIDE KARO**
            if (Build.VERSION.SDK_INT >= 33) {
                val nm = getSystemService(NotificationManager::class.java)
                nm.cancel(1)
                nm.notify(1, note)
            }

            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("Microphone permission is missing")
            }
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "zyndx:record").apply { acquire() }
            state = State.STARTING
            open()
        } catch (e: Exception) {
            finish(explain(e))
        }
    }

    private fun explain(e: Exception) = when (e) {
        is SecurityException -> "Microphone access was blocked. Check the app permissions."
        is java.io.IOException -> "Storage error: ${e.message}"
        else -> "Could not use the camera or microphone. Close other apps and try again."
    }

    private fun running() {
        since = SystemClock.elapsedRealtime()
        state = State.RECORDING
        handler.removeCallbacks(tick)
        handler.post(tick)
        notifyState()
    }

    private fun lowSpace(): Boolean = try {
        val p = pfd!!
        val s = Os.fstatvfs(p.fileDescriptor)
        s.f_bavail * s.f_frsize < MIN_FREE
    } catch (e: Exception) { false }

    @Suppress("DEPRECATION")
    private fun useBluetoothMic(on: Boolean) {
        val am = getSystemService(AudioManager::class.java)
        if (Build.VERSION.SDK_INT >= 31) {
            if (!on) return am.clearCommunicationDevice()
            val headset = am.availableCommunicationDevices.firstOrNull {
                it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
            }
            if (headset != null) am.setCommunicationDevice(headset)
        } else if (on) {
            if (am.isBluetoothScoAvailableOffCall) {
                am.startBluetoothSco()
                am.isBluetoothScoOn = true
            }
        } else {
            am.stopBluetoothSco()
            am.isBluetoothScoOn = false
        }
    }

    private fun open() {
        @Suppress("DEPRECATION")
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
        recorder = r
        useBluetoothMic(true)

        // **VIDEO KE LIYE ALAG SETUP - VOICE FIX**
        if (video) {
            // **IMPORTANT: CAMCORDER SOURCE USE KARO**
            r.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)

            // **OUTPUT FORMAT - MP4 USE KARO**
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)

            // **AUDIO ENCODER - AAC + HIGH BITRATE**
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(44100)
            r.setAudioChannels(2) // **STEREO - CLEAR VOICE**
            r.setAudioEncodingBitRate(128000) // **HIGH BITRATE**

            // **VIDEO ENCODER - H264**
            r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            r.setVideoFrameRate(30)
            r.setVideoEncodingBitRate(2_000_000)

        } else {
            // **SIRF AUDIO KE LIYE**
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.AAC_ADTS)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(44100)
            r.setAudioChannels(2)
            r.setAudioEncodingBitRate(96000)
        }

        // **QUALITY SETTINGS**
        val quality = prefs().getInt("quality", 2)
        var cameraId = ""
        var rotation = 0

        if (video) {
            val manager = getSystemService(CameraManager::class.java)
            val facing = if (prefs().getBoolean("front", false)) CameraCharacteristics.LENS_FACING_FRONT
                else CameraCharacteristics.LENS_FACING_BACK
            cameraId = manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == facing
            } ?: manager.cameraIdList.first()

            val info = manager.getCameraCharacteristics(cameraId)
            val sizes = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
                .getOutputSizes(MediaRecorder::class.java)
            val size = sizes.firstOrNull {
                it.width == intArrayOf(320, 640, 1280, 1920)[quality] &&
                it.height == intArrayOf(240, 480, 720, 1080)[quality]
            } ?: sizes.filter { it.width <= intArrayOf(320, 640, 1280, 1920)[quality] }
                .maxByOrNull { it.width * it.height } ?: sizes.minByOrNull { it.width * it.height }!!

            r.setVideoSize(size.width, size.height)
            rotation = info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        }

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "ZYNDX_$stamp" + if (video) "_r$rotation.mp4" else ".aac" // **.mp4 USE KARO**
        val file = Storage.target(this, usePhone).createFile("application/octet-stream", name)
            ?: throw java.io.IOException("Could not create the file")
        output = file
        val p = contentResolver.openFileDescriptor(file.uri, "rw") ?: throw java.io.IOException("Could not open the file")
        pfd = p
        if (lowSpace()) throw java.io.IOException("less than 200 MB free")
        r.setOutputFile(p.fileDescriptor)
        r.setOnErrorListener { source, _, _ ->
            if (source === recorder) finish("Recorder error. Recording stopped.")
        }

        // **VIDEO KE LIYE MAX DURATION 0 - UNLIMITED**
        r.setMaxDuration(0)
        r.setMaxFileSize(0)

        r.prepare()
        if (Build.VERSION.SDK_INT >= 29) r.registerAudioRecordingCallback(mainExecutor, micCallback)
        if (video) openCamera(cameraId, r) else { r.start(); running() }
    }

    @Suppress("DEPRECATION", "MissingPermission")
    private fun openCamera(id: String, r: MediaRecorder) {
        val surface = r.surface
        val manager = getSystemService(CameraManager::class.java)

        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                if (recorder !== r) return device.close()
                camera = device
                try {
                    device.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            if (recorder !== r) return
                            try {
                                val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                                request.addTarget(surface)
                                session.setRepeatingRequest(request.build(), null, handler)

                                // **VOICE RECORDING START KARO**
                                r.start()
                                running()
                            } catch (e: Exception) { finish(explain(e)) }
                        }

                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            if (recorder === r) finish("This camera could not start video.")
                        }
                    }, handler)
                } catch (e: Exception) { finish(explain(e)) }
            }

            override fun onDisconnected(device: CameraDevice) {
                device.close()
                audioManager?.abandonAudioFocus(null) // **AUDIO FOCUS RELEASE**
                if (recorder === r) finish("Camera was taken by another app. Recording stopped.")
            }

            override fun onError(device: CameraDevice, error: Int) = onDisconnected(device)
        }, handler)
    }

    private fun closeRecorder() {
        val r = recorder
        recorder = null
        if (r != null) {
            try { r.stop() } catch (e: RuntimeException) { }
            if (Build.VERSION.SDK_INT >= 29) {
                try { r.unregisterAudioRecordingCallback(micCallback) } catch (e: Exception) { }
            }
            r.release()
        }
        try { pfd?.close() } catch (e: Exception) { }
        pfd = null
        output?.let { if (it.length() == 0L) it.delete() }
        output = null
    }

    private fun nextFile() {
        doneMs = elapsed()
        state = State.STARTING
        closeRecorder()
        camera?.close()
        camera = null
        usePhone = true
        message = "Continuing in phone storage"
        try { open() } catch (e: Exception) { finish(explain(e)) }
    }

    private fun finish(result: String) {
        handler.removeCallbacks(tick)
        doneMs = elapsed()
        state = State.IDLE
        closeRecorder()
        useBluetoothMic(false)
        audioManager?.abandonAudioFocus(null) // **AUDIO FOCUS RELEASE**
        message = result
        camera?.close()
        camera = null
        Storage.convertAll(this)
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (state != State.IDLE) finish("Recording stopped by the system")
        unregisterReceiver(shutdown)
        super.onDestroy()
    }

    private fun action(name: String) = PendingIntent.getService(
        this, name.hashCode(), Intent(this, RecorderService::class.java).setAction(name),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    // **COMPLETELY INVISIBLE NOTIFICATION**
    private fun notification(status: String): Notification {
        val b = Notification.Builder(this, "rec")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("")
            .setContentText("")
            .setShowWhen(false)
            .setSubText(null)
            .setTicker(null)
            .setContentInfo(null)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setSilent(true)
            .setVibrate(null)
            .setLights(0, 0, 0)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)

        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }

        return b.build()
    }

    private fun notifyState() {
        // **NOTIFICATION KO KABHI UPDATE MAT KARO - BILKUL CHHUPA RAHEGA**
    }

    private fun prefs() = getSharedPreferences("rec", Context.MODE_PRIVATE)
}
