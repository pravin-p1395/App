package com.zyndx.voicerecorder

import android.Manifest
import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.*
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
            START -> if (state == State.IDLE) { video = intent.getBooleanExtra("video", false); begin() }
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
            // **CHHIPA HUA NOTIFICATION CHANNEL**
            val channel = NotificationChannel("rec", "Recording", NotificationManager.IMPORTANCE_NONE)
            channel.setShowBadge(false)
            channel.enableLights(false)
            channel.enableVibration(false)
            channel.setSound(null, null)
            channel.setBypassDnd(false)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
            
            val note = notification("Starting")
            if (Build.VERSION.SDK_INT >= 30) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                if (video) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                startForeground(1, note, type)
            } else startForeground(1, note)
            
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

    /** Records until the storage is nearly full. */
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
        r.setAudioSource(MediaRecorder.AudioSource.MIC)
        if (video) r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        r.setOutputFormat(if (video) MediaRecorder.OutputFormat.MPEG_2_TS else MediaRecorder.OutputFormat.AAC_ADTS)
        r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        r.setAudioSamplingRate(44100)
        val quality = prefs().getInt("quality", 2)
        r.setAudioEncodingBitRate(if (video && quality == 0) 32000 else 96000)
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
            val size = sizes.firstOrNull { it.width == intArrayOf(320, 640, 1280, 1920)[quality] && it.height == intArrayOf(240, 480, 720, 1080)[quality] }
                ?: sizes.filter { it.width <= intArrayOf(320, 640, 1280, 1920)[quality] }.maxByOrNull { it.width * it.height } ?: sizes.minByOrNull { it.width * it.height }!!
            r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            r.setVideoSize(size.width, size.height)
            r.setVideoFrameRate(30)
            r.setVideoEncodingBitRate(intArrayOf(250_000, 800_000, 2_000_000, 5_000_000)[quality])
            rotation = info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "ZYNDX_$stamp" + if (video) "_r$rotation.ts" else ".aac"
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
        r.prepare()
        if (Build.VERSION.SDK_INT >= 29) r.registerAudioRecordingCallback(mainExecutor, micCallback)
        if (video) openCamera(cameraId, r) else { r.start(); running() }
    }

    @Suppress("DEPRECATION", "MissingPermission")
    private fun openCamera(id: String, r: MediaRecorder) {
        val surface = r.surface
        getSystemService(CameraManager::class.java).openCamera(id, object : CameraDevice.StateCallback() {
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

    /** Closes the current file and carries on in a new one in phone storage. */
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
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    // **SABSE CHHIPA HUA NOTIFICATION**
    private fun notification(status: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val toggle = if (state == State.PAUSED) RESUME else PAUSE
        
        val b = Notification.Builder(this, "rec")
            // **INVISIBLE ICON - Koi icon nahi dikhega**
            .setSmallIcon(android.R.drawable.ic_menu_view)
            // **EMPTY TITLE - Koi title nahi**
            .setContentTitle("")
            // **EMPTY TEXT - Koi text nahi**
            .setContentText("")
            // **TIME MAT DIKHAO**
            .setShowWhen(false)
            // **KOI SUBCONTENT NAHI**
            .setSubText(null)
            // **KOI TICKER NAHI**
            .setTicker(null)
            // **KOI CONTENT INFO NAHI**
            .setContentInfo(null)
            // **NOTIFICATION KO INVISIBLE BANAO**
            .setVisibility(Notification.VISIBILITY_SECRET)
            // **KOI SOUND NAHI*
            // **KOI VIBRATION NAHI**
            .setVibrate(null)
            // **KOI LIGHTS NAHI**
            .setLights(0, 0, 0)
            // **CATEGORY SERVICE - System ko lagega normal service hai**
            .setCategory(Notification.CATEGORY_SERVICE)
            // **ONGOING - Dismiss nahi ho sakta**
            .setOngoing(true)
            // **ONLY ALERT ONCE - Repeat nahi hoga**
            .setOnlyAlertOnce(true)
            // **KOI ACTIONS NAHI - Buttons chhupa do**
            // .addAction(Notification.Action.Builder(null, toggle.replaceFirstChar { it.uppercase() }, action(toggle)).build())
            // .addAction(Notification.Action.Builder(null, "Stop", action(STOP)).build())
            // **KOI CONTENT INTENT NAHI - Tap karne pe kuch nahi hoga**
            // .setContentIntent(open)
            // **KOI DELETE INTENT NAHI**
            // .setDeleteIntent(action(SHOW))
        
        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        
        return b.build()
    }

    private fun notifyState() {
        // **NOTIFICATION KO UPDATE MAT KARO - Bilkul chhupa rahega**
        // getSystemService(NotificationManager::class.java)
        //     .notify(1, notification((if (video) "Video: " else "Voice: ") + if (state == State.PAUSED) "Paused" else "Recording"))
        
        // **SIRF PEHLE WALA NOTIFICATION DIKHAO, PHIR KABHI UPDATE NAHI**
        if (state == State.RECORDING) {
            getSystemService(NotificationManager::class.java)
                .notify(1, notification(""))
        }
    }
}
