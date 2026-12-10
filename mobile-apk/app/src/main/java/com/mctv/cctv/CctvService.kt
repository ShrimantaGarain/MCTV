package com.mctv.cctv

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.util.Size
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileDescriptorOutputOptions
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CctvService : LifecycleService() {

    inner class LocalBinder : Binder() {
        fun getService(): CctvService = this@CctvService
    }

    private val binder = LocalBinder()
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val okHttp = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var serverHostPort: String = ""
    private var pairingKey: String = ""
    private var deviceName: String = Build.MODEL ?: "Android-CCTV"
    private lateinit var deviceId: String

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var previewView: PreviewView? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null

    private lateinit var recordingsDir: File

    var isConnected = false
        private set
    var isRecording = false
        private set
    var useBackCamera = true
        private set
    var torchOn = false
        private set
    var smartDetect = false
        private set
    var lastAiSummary = ""
        private set
    var thermalPaused = false
        private set
    private var wasRecordingBeforeThermal = false
    private var lastWarnToneMs = 0L
    private val overheatWarnC = 45.0
    private val thermalCutoffC = 90.0
    private val thermalResumeC = 75.0
    private var manualDisconnect = false

    var onStateChanged: (() -> Unit)? = null

    private var lastFrameSentMs = 0L
    @Volatile
    var targetFps = 15
        private set
    @Volatile
    var actualFps = 0
        private set
    private var fpsCount = 0
    private var fpsWindowStartMs = 0L
    private val frameIntervalMs: Long
        get() = (1000L / targetFps.coerceIn(15, 60))
    private var segmentDurationMs = 10 * 60 * 1000L // 10-minute CCTV segments
    private val retentionMs = 3L * 24 * 60 * 60 * 1000L // Auto-delete after 3 days
    private val minFreeBytes = 1_500_000_000L // Keep >= 1.5 GB free on 20 GB phones
    private val targetFreeBytes = 2_000_000_000L
    private var currentRecordingFile: File? = null
    private var currentRecordingName: String? = null
    private var currentPfd: ParcelFileDescriptor? = null
    private var finalizeDeferred: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    private var segmentJob: kotlinx.coroutines.Job? = null
    private var saveMode = "public_movies" // "public_movies", "app_private", "sd_card", "custom_tree"
    private var saveTreeUri: String? = null
    var qualityMode = "low" // "low", "medium", "high"
        private set

    override fun onCreate() {
        super.onCreate()
        deviceId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "android-cctv"
        reloadSettings()

        createNotificationChannel()
        startForeground(101, buildNotification("Standby — Camera OFF"))

        lifecycleScope.launch {
            while (isActive) {
                enforceRetentionAndSpace()
                if (isConnected) sendTelemetry()
                delay(5 * 60 * 1000L)
            }
        }
        lifecycleScope.launch {
            while (isActive) {
                checkThermalProtection()
                if (isConnected) sendTelemetry()
                else actualFps = 0
                onStateChanged?.invoke()
                delay(2000)
            }
        }
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    override fun onDestroy() {
        super.onDestroy()
        activeRecording?.stop()
        webSocket?.close(1000, "Service stopped")
        cameraExecutor.shutdown()
    }

    fun attachPreview(view: PreviewView) {
        previewView = view
        if (isConnected && !thermalPaused) {
            bindCameraUseCases()
        } else {
            unbindCamera()
        }
    }

    fun connect(hostPort: String, name: String, key: String = "") {
        manualDisconnect = false
        serverHostPort = hostPort.trim().trimEnd('/')
        pairingKey = key.trim()
        if (name.isNotBlank()) deviceName = name.trim()
        openWebSocket()
    }

    fun disconnect() {
        manualDisconnect = true
        isConnected = false
        if (isRecording) stopRecordingInternal()
        unbindCamera()
        webSocket?.close(1000, "User disconnected")
        webSocket = null
        updateNotification("Standby — Camera OFF")
        onStateChanged?.invoke()
    }

    private fun unbindCamera() {
        torchOn = false
        ContextCompat.getMainExecutor(this).execute {
            try { cameraProvider?.unbindAll() } catch (_: Exception) {}
            camera = null
        }
    }

    fun reloadSettings() {
        val prefs = getSharedPreferences("mctv", Context.MODE_PRIVATE)
        saveMode = prefs.getString("save_mode", "public_movies") ?: "public_movies"
        saveTreeUri = prefs.getString("save_tree_uri", null)
        qualityMode = prefs.getString("quality", "low") ?: "low"
        targetFps = prefs.getInt("target_fps", 15).coerceIn(15, 60)
        val chunkMin = prefs.getInt("chunk_minutes", 10).coerceIn(1, 60)
        segmentDurationMs = chunkMin * 60 * 1000L

        val dirs = getExternalFilesDirs(Environment.DIRECTORY_MOVIES)
        val baseMovies = if (saveMode == "sd_card" && dirs.size > 1 && dirs[1] != null) {
            dirs[1]!!
        } else {
            dirs.firstOrNull() ?: filesDir
        }
        recordingsDir = File(baseMovies, "MCTV").apply { mkdirs() }
        try {
            @Suppress("DEPRECATION")
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "MCTV").mkdirs()
        } catch (_: Exception) {}
        onStateChanged?.invoke()
    }

    fun setTargetFps(fps: Int) {
        val clamped = fps.coerceIn(15, 60)
        targetFps = clamped
        getSharedPreferences("mctv", Context.MODE_PRIVATE).edit().putInt("target_fps", clamped).apply()
        sendTelemetry()
        onStateChanged?.invoke()
    }

    fun setQuality(mode: String) {
        val q = when (mode.lowercase()) {
            "high" -> "high"
            "medium" -> "medium"
            else -> "low"
        }
        qualityMode = q
        getSharedPreferences("mctv", Context.MODE_PRIVATE).edit().putString("quality", q).apply()
        if (!isRecording) {
            bindCameraUseCases()
        }
        sendTelemetry()
        onStateChanged?.invoke()
    }

    fun getSaveLocationLabel(): String {
        return when (saveMode) {
            "custom_tree" -> {
                val doc = saveTreeUri?.let { DocumentFile.fromTreeUri(this, Uri.parse(it)) }
                "Folder: ${doc?.name ?: "Custom"}"
            }
            "public_movies" -> "Internal/Movies/MCTV"
            "sd_card" -> "SD Card/MCTV"
            else -> "App Folder/MCTV"
        }
    }

    fun toggleSmartDetect() {
        smartDetect = !smartDetect
        if (!smartDetect) lastAiSummary = ""
        sendTelemetry()
        onStateChanged?.invoke()
    }

    private fun openWebSocket() {
        webSocket?.close(1000, "Reconnect")
        if (serverHostPort.isBlank()) return
        val (_, wsUrl) = ServerUrl.normalize(serverHostPort)
        val req = Request.Builder().url(wsUrl).build()
        webSocket = okHttp.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                isConnected = true
                sendRegister()
                ContextCompat.getMainExecutor(this@CctvService).execute {
                    bindCameraUseCases()
                }
                updateNotification("Streaming to $serverHostPort")
                onStateChanged?.invoke()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerMessage(text)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                isConnected = false
                if (!isRecording || manualDisconnect) {
                    if (isRecording) stopRecordingInternal()
                    unbindCamera()
                }
                updateNotification("Standby — Camera OFF")
                onStateChanged?.invoke()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                isConnected = false
                if (!isRecording || manualDisconnect) {
                    if (isRecording) stopRecordingInternal()
                    unbindCamera()
                }
                updateNotification("Disconnected — Camera OFF")
                onStateChanged?.invoke()
                lifecycleScope.launch {
                    delay(3000)
                    if (!isConnected && !manualDisconnect && serverHostPort.isNotBlank()) openWebSocket()
                }
            }
        })
    }

    private fun bindCameraUseCases() {
        if (!isConnected || thermalPaused) return
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraProvider = future.get()
            val provider = cameraProvider ?: return@addListener

            val selector = if (useBackCamera) {
                CameraSelector.DEFAULT_BACK_CAMERA
            } else {
                CameraSelector.DEFAULT_FRONT_CAMERA
            }

            val previewUseCase = Preview.Builder().build().also { p ->
                previewView?.let { pv -> p.setSurfaceProvider(pv.surfaceProvider) }
            }
            preview = previewUseCase

            val analysisRes = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(640, 480),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                )
                .build()
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(analysisRes)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build().apply {
                    setAnalyzer(cameraExecutor) { image ->
                        val now = System.currentTimeMillis()
                        val ws = webSocket
                        if (isConnected && ws != null && ws.queueSize() <= 1024 * 1024L && now - lastFrameSentMs >= frameIntervalMs) {
                            lastFrameSentMs = now
                            val (maxW, jpegQ) = when (qualityMode) {
                                "high" -> 854 to 78
                                "medium" -> 640 to 68
                                else -> 480 to 56
                            }
                            val jpeg = imageToJpeg(image, jpegQ, maxW)
                            if (jpeg != null) {
                                ws.send(jpeg.toByteString())
                                if (fpsWindowStartMs == 0L) fpsWindowStartMs = now
                                fpsCount++
                                val elapsed = now - fpsWindowStartMs
                                if (elapsed >= 1000L) {
                                    actualFps = ((fpsCount * 1000L) / elapsed).toInt()
                                    fpsCount = 0
                                    fpsWindowStartMs = now
                                }
                            }
                        }
                        image.close()
                    }
                }

            val (recQuality, recBitrate) = when (qualityMode) {
                "high" -> Quality.FHD to 3_500_000
                "medium" -> Quality.HD to 1_500_000
                else -> Quality.SD to 400_000
            }
            val recorder = Recorder.Builder()
                .setQualitySelector(
                    QualitySelector.from(
                        recQuality,
                        FallbackStrategy.lowerQualityOrHigherThan(recQuality)
                    )
                )
                .setTargetVideoEncodingBitRate(recBitrate)
                .build()
            val video = VideoCapture.withOutput(recorder)
            videoCapture = video

            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, selector, previewUseCase, analysis, video)
                if (torchOn && useBackCamera) {
                    camera?.cameraControl?.enableTorch(true)
                }
            } catch (_: Exception) {
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @SuppressLint("MissingPermission")
    fun toggleRecording() {
        if (isRecording) {
            stopRecordingInternal()
            return
        }
        startNewSegment()
    }

    private fun stopRecordingInternal() {
        segmentJob?.cancel()
        segmentJob = null
        activeRecording?.stop()
        activeRecording = null
        currentRecordingFile = null
        currentRecordingName = null
        isRecording = false
        sendTelemetry()
        onStateChanged?.invoke()
    }

    @SuppressLint("MissingPermission")
    private fun startNewSegment() {
        enforceRetentionAndSpace()
        val vc = videoCapture ?: return
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "MCTV_$ts.mp4"
        currentRecordingName = fileName

        var pending = if (saveMode == "custom_tree" && !saveTreeUri.isNullOrBlank()) {
            currentRecordingFile = null
            val tree = DocumentFile.fromTreeUri(this, Uri.parse(saveTreeUri))
            val doc = tree?.createFile("video/mp4", fileName)
            val pfd = doc?.let { contentResolver.openFileDescriptor(it.uri, "rw") }
            if (pfd != null) {
                currentPfd = pfd
                vc.output.prepareRecording(this, FileDescriptorOutputOptions.Builder(pfd).build())
            } else {
                val outFile = File(recordingsDir, fileName)
                currentRecordingFile = outFile
                vc.output.prepareRecording(this, FileOutputOptions.Builder(outFile).build())
            }
        } else if (saveMode == "public_movies") {
            currentRecordingFile = null
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/MCTV")
                }
            }
            val msOpts = MediaStoreOutputOptions.Builder(
                contentResolver,
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            ).setContentValues(cv).build()
            vc.output.prepareRecording(this, msOpts)
        } else {
            val outFile = File(recordingsDir, fileName)
            currentRecordingFile = outFile
            val outputOptions = FileOutputOptions.Builder(outFile).build()
            vc.output.prepareRecording(this, outputOptions)
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            pending = pending.withAudioEnabled()
        }

        activeRecording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    isRecording = true
                    updateNotification("Recording 3-Day Loop to Phone")
                    sendTelemetry()
                    onStateChanged?.invoke()
                    scheduleNextSegmentRotation()
                }
                is VideoRecordEvent.Finalize -> {
                    try { currentPfd?.close() } catch (_: Exception) {}
                    currentPfd = null
                    finalizeDeferred?.complete(Unit)
                    finalizeDeferred = null
                    if (segmentJob == null) {
                        isRecording = false
                        currentRecordingFile = null
                        currentRecordingName = null
                        updateNotification(if (isConnected) "Streaming to $serverHostPort" else "MCTV Camera Ready")
                        sendTelemetry()
                        onStateChanged?.invoke()
                    }
                }
            }
        }
    }

    private fun scheduleNextSegmentRotation() {
        segmentJob?.cancel()
        segmentJob = lifecycleScope.launch {
            delay(segmentDurationMs)
            if (isRecording) {
                val def = kotlinx.coroutines.CompletableDeferred<Unit>()
                finalizeDeferred = def
                activeRecording?.stop()
                activeRecording = null
                kotlinx.coroutines.withTimeoutOrNull(3000L) { def.await() }
                startNewSegment()
            }
        }
    }

    private fun enforceRetentionAndSpace() {
        val now = System.currentTimeMillis()
        val files = recordingsDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".mp4") && it != currentRecordingFile }
            ?.sortedBy { it.lastModified() }
            ?.toMutableList() ?: mutableListOf()

        // 1. Auto-delete app/SD clips older than 3 days (72 hours)
        val iterator = files.iterator()
        while (iterator.hasNext()) {
            val f = iterator.next()
            if (now - f.lastModified() > retentionMs) {
                if (f.delete()) iterator.remove()
            }
        }

        // 2. Auto-delete custom folder clips older than 3 days
        val customDocs = if (!saveTreeUri.isNullOrBlank()) {
            DocumentFile.fromTreeUri(this, Uri.parse(saveTreeUri))?.listFiles()
                ?.filter { it.isFile && it.name?.endsWith(".mp4") == true && it.name != currentRecordingName }
                ?.sortedBy { it.lastModified() }
                ?.toMutableList() ?: mutableListOf()
        } else mutableListOf()

        val docIt = customDocs.iterator()
        while (docIt.hasNext()) {
            val d = docIt.next()
            if (now - d.lastModified() > retentionMs) {
                if (d.delete()) docIt.remove()
            }
        }

        // 3. Auto-delete MediaStore Movies/MCTV clips older than 3 days
        val msUris = mutableListOf<android.net.Uri>()
        try {
            val proj = arrayOf(
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.DATE_MODIFIED
            )
            val sel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?" else null
            val selArgs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) arrayOf("%MCTV%") else null
            contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                proj,
                sel,
                selArgs,
                "${MediaStore.Video.Media.DATE_MODIFIED} ASC"
            )?.use { c ->
                val idIdx = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameIdx = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val modIdx = c.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_MODIFIED)
                while (c.moveToNext()) {
                    val name = c.getString(nameIdx) ?: continue
                    if (name == currentRecordingName) continue
                    val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, c.getLong(idIdx))
                    val modMs = c.getLong(modIdx) * 1000L
                    if (modMs > 0 && now - modMs > retentionMs) {
                        try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                    } else {
                        msUris.add(uri)
                    }
                }
            }
        } catch (_: Exception) {}

        // 4. If phone free space drops below 1.5 GB, delete oldest clips until >= 2.0 GB free
        var (freeBytes, _) = getStorageStats()
        if (freeBytes < minFreeBytes) {
            for (f in files) {
                if (freeBytes >= targetFreeBytes) break
                f.delete()
                freeBytes = getStorageStats().first
            }
            for (d in customDocs) {
                if (freeBytes >= targetFreeBytes) break
                d.delete()
                freeBytes = getStorageStats().first
            }
            for (uri in msUris) {
                if (freeBytes >= targetFreeBytes) break
                try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                freeBytes = getStorageStats().first
            }
        }
    }

    fun switchCamera() {
        val wasRecording = isRecording
        useBackCamera = !useBackCamera
        torchOn = false
        if (wasRecording) {
            segmentJob?.cancel()
            segmentJob = null
            lifecycleScope.launch {
                val def = kotlinx.coroutines.CompletableDeferred<Unit>()
                finalizeDeferred = def
                activeRecording?.stop()
                activeRecording = null
                kotlinx.coroutines.withTimeoutOrNull(3000L) { def.await() }
                bindCameraUseCases()
                delay(700)
                if (isConnected && !thermalPaused) {
                    startNewSegment()
                }
            }
        } else {
            bindCameraUseCases()
        }
        sendTelemetry()
        onStateChanged?.invoke()
    }

    fun toggleTorch() {
        if (!useBackCamera) return
        torchOn = !torchOn
        camera?.cameraControl?.enableTorch(torchOn)
        sendTelemetry()
        onStateChanged?.invoke()
    }

    fun getStorageStats(): Pair<Long, Long> {
        val stat = StatFs(recordingsDir.absolutePath)
        return stat.availableBytes to stat.totalBytes
    }

    private fun checkThermalProtection() {
        val temp = getBatteryTempC()
        if (temp <= 0.0) return
        val now = System.currentTimeMillis()

        if (temp >= overheatWarnC && now - lastWarnToneMs >= 15_000L) {
            lastWarnToneMs = now
            try {
                val tg = ToneGenerator(AudioManager.STREAM_ALARM, 90)
                tg.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 600)
                lifecycleScope.launch {
                    delay(800)
                    try { tg.release() } catch (_: Exception) {}
                }
            } catch (_: Exception) {}
        }

        if (!thermalPaused && temp >= thermalCutoffC) {
            thermalPaused = true
            wasRecordingBeforeThermal = isRecording
            if (isRecording) stopRecordingInternal()
            unbindCamera()
            updateNotification("THERMAL OFF (${String.format("%.1f", temp)}°C) — Cooling")
            if (isConnected) sendTelemetry()
            onStateChanged?.invoke()
        } else if (thermalPaused && temp <= thermalResumeC) {
            thermalPaused = false
            bindCameraUseCases()
            updateNotification(if (isConnected) "Streaming to $serverHostPort" else "MCTV Camera Ready")
            if (wasRecordingBeforeThermal) {
                wasRecordingBeforeThermal = false
                lifecycleScope.launch {
                    delay(1200)
                    if (!thermalPaused && !isRecording) startNewSegment()
                }
            }
            if (isConnected) sendTelemetry()
            onStateChanged?.invoke()
        }
    }

    private fun getBatteryPct(): Int {
        val bm = getSystemService(BATTERY_SERVICE) as BatteryManager
        return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }

    private fun getBatteryTempC(): Double {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        return if (tenths > 0) tenths / 10.0 else -1.0
    }

    private fun sendRegister() {
        val (free, total) = getStorageStats()
        val json = JSONObject().apply {
            put("type", "register")
            put("deviceId", deviceId)
            put("authKey", pairingKey)
            put("name", deviceName)
            put("platform", "android-apk")
            put("cameraFacing", if (useBackCamera) "back" else "front")
            put("isRecording", isRecording)
            put("torchOn", torchOn)
            put("battery", getBatteryPct())
            put("batteryTemp", getBatteryTempC())
            put("thermalPaused", thermalPaused)
            put("storageFree", free)
            put("storageTotal", total)
            put("quality", qualityMode)
            put("fps", actualFps)
            put("targetFps", targetFps)
            put("smartDetect", smartDetect)
        }
        webSocket?.send(json.toString())
    }

    private fun sendTelemetry() {
        val (free, total) = getStorageStats()
        val json = JSONObject().apply {
            put("type", "telemetry")
            put("name", deviceName)
            put("cameraFacing", if (useBackCamera) "back" else "front")
            put("isRecording", isRecording)
            put("torchOn", torchOn)
            put("battery", getBatteryPct())
            put("batteryTemp", getBatteryTempC())
            put("thermalPaused", thermalPaused)
            put("storageFree", free)
            put("storageTotal", total)
            put("quality", qualityMode)
            put("fps", actualFps)
            put("targetFps", targetFps)
            put("smartDetect", smartDetect)
        }
        webSocket?.send(json.toString())
    }

    private fun handleServerMessage(text: String) {
        try {
            val msg = JSONObject(text)
            val mtype = msg.optString("type")
            if (mtype == "ai_status") {
                val detected = msg.optBoolean("detected", false)
                val summary = msg.optString("summary", "")
                lastAiSummary = if (detected) summary else ""
                onStateChanged?.invoke()
                return
            }
            if (mtype != "command") return
            val cmd = msg.optString("command")
            val reqId = msg.optString("requestId")
            val params = msg.optJSONObject("params")

            ContextCompat.getMainExecutor(this).execute {
                when (cmd) {
                    "start_record" -> if (!isRecording) toggleRecording()
                    "stop_record" -> if (isRecording) toggleRecording()
                    "switch_camera" -> switchCamera()
                    "toggle_torch" -> toggleTorch()
                    "set_quality" -> {
                        val q = params?.optString("quality", "medium") ?: "medium"
                        setQuality(q)
                    }
                    "set_fps" -> {
                        val f = params?.optInt("fps", 15) ?: 15
                        setTargetFps(f)
                    }
                    "set_smart_detect" -> {
                        smartDetect = params?.optBoolean("enabled", !smartDetect) ?: !smartDetect
                        if (!smartDetect) lastAiSummary = ""
                        sendTelemetry()
                        onStateChanged?.invoke()
                    }
                    "disconnect" -> disconnect()
                    "list_recordings" -> {
                        val arr = listAllRecordings()
                        webSocket?.send(JSONObject().apply {
                            put("type", "recordings_list")
                            put("requestId", reqId)
                            put("recordings", arr)
                        }.toString())
                    }
                    "delete_recording" -> {
                        val fname = params?.optString("filename") ?: ""
                        deleteRecordingByName(fname)
                        webSocket?.send(JSONObject().apply {
                            put("type", "command_result")
                            put("requestId", reqId)
                            put("ok", true)
                        }.toString())
                    }
                    "get_recording" -> {
                        val fname = params?.optString("filename") ?: ""
                        val offset = params?.optLong("offset", 0L) ?: 0L
                        val length = params?.optInt("length", 1024 * 1024) ?: (1024 * 1024)
                        lifecycleScope.launch(Dispatchers.IO) {
                            sendRecordingChunk(reqId, fname, offset, length)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun listAllRecordings(): JSONArray {
        val arr = JSONArray()
        val seen = mutableSetOf<String>()

        recordingsDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".mp4") }
            ?.sortedByDescending { it.lastModified() }
            ?.forEach { f ->
                seen.add(f.name)
                arr.put(JSONObject().apply {
                    put("name", f.name)
                    put("size", f.length())
                    put("modified", f.lastModified())
                    put("recording", f.name == currentRecordingName)
                })
            }

        val proj = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_MODIFIED
        )
        val sel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
        } else null
        val selArgs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) arrayOf("%MCTV%") else null

        contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            proj,
            sel,
            selArgs,
            "${MediaStore.Video.Media.DATE_MODIFIED} DESC"
        )?.use { c ->
            val nameIdx = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val sizeIdx = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
            val modIdx = c.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_MODIFIED)
            while (c.moveToNext()) {
                val name = c.getString(nameIdx) ?: continue
                if (seen.contains(name)) continue
                seen.add(name)
                arr.put(JSONObject().apply {
                    put("name", name)
                    put("size", c.getLong(sizeIdx))
                    put("modified", c.getLong(modIdx) * 1000L)
                    put("recording", name == currentRecordingName)
                })
            }
        }

        if (!saveTreeUri.isNullOrBlank()) {
            val tree = DocumentFile.fromTreeUri(this, Uri.parse(saveTreeUri))
            tree?.listFiles()
                ?.filter { it.isFile && (it.name?.endsWith(".mp4") == true) }
                ?.sortedByDescending { it.lastModified() }
                ?.forEach { doc ->
                    val name = doc.name ?: return@forEach
                    if (seen.contains(name)) return@forEach
                    seen.add(name)
                    arr.put(JSONObject().apply {
                        put("name", name)
                        put("size", doc.length())
                        put("modified", doc.lastModified())
                        put("recording", name == currentRecordingName)
                    })
                }
        }
        return arr
    }

    private fun deleteRecordingByName(fname: String) {
        if (fname.isEmpty() || fname.contains("..") || fname.contains("/")) return
        val local = File(recordingsDir, fname)
        if (local.exists()) local.delete()

        if (!saveTreeUri.isNullOrBlank()) {
            val tree = DocumentFile.fromTreeUri(this, Uri.parse(saveTreeUri))
            tree?.findFile(fname)?.delete()
        }

        contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Video.Media._ID),
            "${MediaStore.Video.Media.DISPLAY_NAME} = ?",
            arrayOf(fname),
            null
        )?.use { c ->
            val idIdx = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            while (c.moveToNext()) {
                val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, c.getLong(idIdx))
                contentResolver.delete(uri, null, null)
            }
        }
    }

    private fun sendRecordingChunk(reqId: String, fname: String, offset: Long, reqLen: Int) {
        if (fname.isEmpty() || fname.contains("..") || fname.contains("/")) {
            webSocket?.send(JSONObject().put("type", "file_data").put("requestId", reqId).put("error", "Invalid").toString())
            return
        }
        val file = File(recordingsDir, fname)
        if (file.exists() && file.isFile) {
            val total = file.length()
            if (offset >= total) {
                webSocket?.send(JSONObject().apply {
                    put("type", "file_data")
                    put("requestId", reqId)
                    put("totalSize", total)
                    put("offset", offset)
                    put("mimeType", "video/mp4")
                    put("dataBase64", "")
                }.toString())
                return
            }
            val toRead = minOf(reqLen.toLong(), total - offset).toInt()
            val buf = ByteArray(toRead)
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(offset)
                raf.readFully(buf)
            }
            val b64 = Base64.encodeToString(buf, Base64.NO_WRAP)
            webSocket?.send(JSONObject().apply {
                put("type", "file_data")
                put("requestId", reqId)
                put("totalSize", total)
                put("offset", offset)
                put("mimeType", "video/mp4")
                put("dataBase64", b64)
            }.toString())
            return
        }

        var sent = false
        contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.SIZE),
            "${MediaStore.Video.Media.DISPLAY_NAME} = ?",
            arrayOf(fname),
            null
        )?.use { c ->
            if (c.moveToFirst()) {
                val id = c.getLong(c.getColumnIndexOrThrow(MediaStore.Video.Media._ID))
                val total = c.getLong(c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE))
                val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                if (offset >= total) {
                    webSocket?.send(JSONObject().apply {
                        put("type", "file_data")
                        put("requestId", reqId)
                        put("totalSize", total)
                        put("offset", offset)
                        put("mimeType", "video/mp4")
                        put("dataBase64", "")
                    }.toString())
                    sent = true
                } else {
                    contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                        val toRead = minOf(reqLen.toLong(), total - offset).toInt()
                        val buf = ByteArray(toRead)
                        java.io.FileInputStream(pfd.fileDescriptor).use { fis ->
                            fis.channel.position(offset)
                            var readTotal = 0
                            while (readTotal < toRead) {
                                val r = fis.read(buf, readTotal, toRead - readTotal)
                                if (r <= 0) break
                                readTotal += r
                            }
                            val actual = if (readTotal == toRead) buf else buf.copyOf(readTotal)
                            val b64 = Base64.encodeToString(actual, Base64.NO_WRAP)
                            webSocket?.send(JSONObject().apply {
                                put("type", "file_data")
                                put("requestId", reqId)
                                put("totalSize", total)
                                put("offset", offset)
                                put("mimeType", "video/mp4")
                                put("dataBase64", b64)
                            }.toString())
                            sent = true
                        }
                    }
                }
            }
        }
        if (!sent && !saveTreeUri.isNullOrBlank()) {
            val tree = DocumentFile.fromTreeUri(this, Uri.parse(saveTreeUri))
            val doc = tree?.findFile(fname)
            if (doc != null && doc.isFile) {
                val total = doc.length()
                if (offset >= total) {
                    webSocket?.send(JSONObject().apply {
                        put("type", "file_data")
                        put("requestId", reqId)
                        put("totalSize", total)
                        put("offset", offset)
                        put("mimeType", "video/mp4")
                        put("dataBase64", "")
                    }.toString())
                    sent = true
                } else {
                    contentResolver.openFileDescriptor(doc.uri, "r")?.use { pfd ->
                        val toRead = minOf(reqLen.toLong(), total - offset).toInt()
                        val buf = ByteArray(toRead)
                        java.io.FileInputStream(pfd.fileDescriptor).use { fis ->
                            fis.channel.position(offset)
                            var readTotal = 0
                            while (readTotal < toRead) {
                                val r = fis.read(buf, readTotal, toRead - readTotal)
                                if (r <= 0) break
                                readTotal += r
                            }
                            val actual = if (readTotal == toRead) buf else buf.copyOf(readTotal)
                            val b64 = Base64.encodeToString(actual, Base64.NO_WRAP)
                            webSocket?.send(JSONObject().apply {
                                put("type", "file_data")
                                put("requestId", reqId)
                                put("totalSize", total)
                                put("offset", offset)
                                put("mimeType", "video/mp4")
                                put("dataBase64", b64)
                            }.toString())
                            sent = true
                        }
                    }
                }
            }
        }
        if (!sent) {
            webSocket?.send(JSONObject().put("type", "file_data").put("requestId", reqId).put("error", "Not found").toString())
        }
    }

    private fun imageToJpeg(image: ImageProxy, quality: Int, maxWidth: Int = 640): ByteArray? {
        return try {
            var bmp = image.toBitmap()
            val rot = image.imageInfo.rotationDegrees
            if (rot != 0) {
                val m = Matrix().apply { postRotate(rot.toFloat()) }
                val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                if (rotated !== bmp) bmp.recycle()
                bmp = rotated
            }
            if (bmp.width > maxWidth) {
                val targetH = (bmp.height * maxWidth) / bmp.width
                val scaled = Bitmap.createScaledBitmap(bmp, maxWidth, targetH, true)
                if (scaled !== bmp) bmp.recycle()
                bmp = scaled
            }
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
            bmp.recycle()
            out.toByteArray()
        } catch (_: Exception) {
            null
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel("mctv_cctv", "MCTV Camera Service", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, "mctv_cctv")
            .setContentTitle("MCTV Pro Camera")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(101, buildNotification(text))
    }
}
