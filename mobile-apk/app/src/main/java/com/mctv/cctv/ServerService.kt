package com.mctv.cctv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.origin
import io.ktor.server.request.header
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.utils.io.writeFully
import io.ktor.websocket.Frame
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.security.MessageDigest
import java.time.Duration
import java.util.UUID

class ServerService : LifecycleService() {

    inner class LocalBinder : Binder() {
        fun getService(): ServerService = this@ServerService
    }

    private val binder = LocalBinder()
    val hub = MctvHub(8080)

    private var engine: ApplicationEngine? = null
    private var udpJob: Job? = null
    private var udpSocket: DatagramSocket? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    var isRunning = false
        private set
    var adminPassword = ""
        private set
    var onStateChanged: (() -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(201, buildNotification("MCTV Hub Stopped"))
        hub.onDevicesChanged = { onStateChanged?.invoke() }
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    override fun onDestroy() {
        super.onDestroy()
        stopServer()
    }

    fun startServer(password: String, pairingKey: String = "") {
        if (isRunning) return
        adminPassword = password.trim().ifEmpty { UUID.randomUUID().toString().replace("-", "").take(8) }
        hub.pairingKey = pairingKey.trim().ifEmpty { UUID.randomUUID().toString().replace("-", "").take(8) }
        acquireLocks()
        startUdpDiscovery()

        val adminHtml = assets.open("admin.html").bufferedReader().use { it.readText() }
        val camHtml = assets.open("cam.html").bufferedReader().use { it.readText() }
        val selfApkFile = File(applicationInfo.sourceDir)

        engine = embeddedServer(CIO, port = 8080, host = "0.0.0.0") {
            install(WebSockets) {
                pingPeriod = Duration.ofSeconds(20)
                timeout = Duration.ofSeconds(30)
                maxFrameSize = 16L * 1024L * 1024L
                masking = false
            }

            routing {
                get("/login") {
                    val token = (call.request.queryParameters["token"] ?: "").trim()
                    if (token.isNotEmpty() && token == adminPassword) {
                        call.response.cookies.append(
                            io.ktor.http.Cookie(
                                name = "mctv_session",
                                value = adminPassword,
                                maxAge = 30 * 86400,
                                path = "/",
                                httpOnly = true
                            )
                        )
                        call.respondRedirect("/")
                        return@get
                    }
                    val err = if (token.isNotEmpty()) "Invalid access token" else ""
                    call.respondText(
                        makeLoginHtml(err),
                        ContentType.Text.Html,
                        if (token.isNotEmpty()) HttpStatusCode.Unauthorized else HttpStatusCode.OK
                    )
                }

                get("/") {
                    if (!checkAuth(call, isHtml = true)) return@get
                    call.respondText(adminHtml, ContentType.Text.Html)
                }

                get("/cam") {
                    val keyParam = call.request.queryParameters["key"] ?: ""
                    if (hub.pairingKey.isNotEmpty() && keyParam != hub.pairingKey) {
                        if (!checkAuth(call)) return@get
                    }
                    call.respondText(camHtml, ContentType.Text.Html)
                }

                get("/favicon.ico") {
                    val svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 64 64\"><rect width=\"64\" height=\"64\" rx=\"14\" fill=\"#0B0E14\"/><circle cx=\"32\" cy=\"32\" r=\"18\" fill=\"none\" stroke=\"#3B82F6\" stroke-width=\"4\"/><circle cx=\"32\" cy=\"32\" r=\"8\" fill=\"#22C55E\"/></svg>"
                    call.respondText(svg, ContentType.Image.SVG)
                }

                get("/api/info") {
                    if (!checkAuth(call)) return@get
                    val ips = hub.getLanIps()
                    val hostHeader = call.request.header("X-Forwarded-Host") ?: call.request.header("Host")
                    val fwdProto = call.request.header("X-Forwarded-Proto")
                    val isHttps = fwdProto == "https"
                    val scheme = if (isHttps) "https" else "http"
                    val displayHost = if (isHttps && !hostHeader.isNullOrBlank()) hostHeader else "${ips.first()}:${hub.httpPort}"
                    val keyQ = if (hub.pairingKey.isNotEmpty()) "&key=${hub.pairingKey}" else ""
                    val apkQr = if (isHttps && !hostHeader.isNullOrBlank()) {
                        "mctv://connect?host=$hostHeader&scheme=https$keyQ"
                    } else {
                        "mctv://connect?host=${ips.first()}&port=${hub.httpPort}$keyQ"
                    }
                    val camQ = if (hub.pairingKey.isNotEmpty()) "?key=${hub.pairingKey}" else ""
                    val onlineCount = hub.devices.values.count { it.online }
                    val json = JSONObject().apply {
                        put("service", "MCTV")
                        put("port", hub.httpPort)
                        put("ips", JSONArray(ips))
                        put("displayHost", displayHost)
                        put("pairingKey", hub.pairingKey)
                        put("apkQr", apkQr)
                        put("adminQr", "$scheme://$displayHost/login?token=$adminPassword")
                        put("primaryUrl", "$scheme://$displayHost")
                        put("camUrl", "$scheme://$displayHost/cam$camQ")
                        put("connectedCount", onlineCount)
                    }
                    call.respondText(json.toString(), ContentType.Application.Json)
                }

                get("/api/qr.svg") {
                    if (!checkAuth(call)) return@get
                    val ips = hub.getLanIps()
                    val text = call.request.queryParameters["text"].orEmpty()
                        .ifBlank { "http://${ips.first()}:${hub.httpPort}/cam" }
                    call.respondText(generateQrSvg(text), ContentType.Image.SVG)
                }

                get("/api/apk/version") {
                    if (!selfApkFile.exists()) {
                        call.respondText("{\"available\":false}", ContentType.Application.Json)
                        return@get
                    }
                    val sha = MessageDigest.getInstance("SHA-256")
                        .digest(selfApkFile.readBytes().take(1024 * 1024).toByteArray())
                        .joinToString("") { "%02x".format(it) }.take(16)
                    val info = JSONObject().apply {
                        put("available", true)
                        put("versionCode", BuildConfig.VERSION_CODE)
                        put("versionName", BuildConfig.VERSION_NAME)
                        put("size", selfApkFile.length())
                        put("sha256", sha)
                        put("url", "/api/apk/MCTV.apk")
                    }
                    call.respondText(info.toString(), ContentType.Application.Json)
                }

                get("/api/apk/MCTV.apk") {
                    if (!selfApkFile.exists()) {
                        call.respondText("Not found", status = HttpStatusCode.NotFound)
                        return@get
                    }
                    call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"MCTV.apk\"")
                    call.respondFile(selfApkFile)
                }

                get("/api/apk/MCTV-Camera.apk") {
                    if (!selfApkFile.exists()) {
                        call.respondText("Not found", status = HttpStatusCode.NotFound)
                        return@get
                    }
                    call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"MCTV.apk\"")
                    call.respondFile(selfApkFile)
                }

                get("/api/devices") {
                    if (!checkAuth(call)) return@get
                    val arr = JSONArray()
                    hub.devices.values.forEach { arr.put(it.toJson()) }
                    call.respondText(JSONObject().put("devices", arr).toString(), ContentType.Application.Json)
                }

                delete("/api/devices/{id}") {
                    if (!checkAuth(call)) return@delete
                    val id = call.parameters["id"] ?: return@delete call.respondText("Missing id", status = HttpStatusCode.BadRequest)
                    hub.removeDevice(id)
                    call.respondText("{\"ok\":true}", ContentType.Application.Json)
                }

                post("/api/devices/{id}/command") {
                    if (!checkAuth(call)) return@post
                    val id = call.parameters["id"] ?: return@post call.respondText("Missing id", status = HttpStatusCode.BadRequest)
                    val body = JSONObject(call.receiveText())
                    val cmd = body.optString("command")
                    val params = body.optJSONObject("params") ?: JSONObject()
                    val waitReply = body.optBoolean("waitReply", false)
                    val res = hub.sendCommand(id, cmd, params, waitReply)
                    call.respondText(JSONObject().put("ok", true).put("result", res).toString(), ContentType.Application.Json)
                }

                get("/api/devices/{id}/recordings") {
                    if (!checkAuth(call)) return@get
                    val id = call.parameters["id"] ?: return@get call.respondText("Missing id", status = HttpStatusCode.BadRequest)
                    val res = hub.sendCommand(id, "list_recordings", JSONObject(), waitReply = true)
                    val recs = res.optJSONArray("recordings") ?: JSONArray()
                    call.respondText(JSONObject().put("recordings", recs).toString(), ContentType.Application.Json)
                }

                get("/api/devices/{id}/recordings/{filename}") {
                    if (!checkAuth(call)) return@get
                    val id = call.parameters["id"] ?: return@get call.respondText("Missing id", status = HttpStatusCode.BadRequest)
                    val filename = call.parameters["filename"] ?: return@get call.respondText("Missing file", status = HttpStatusCode.BadRequest)
                    val isDownload = call.request.queryParameters.contains("download")
                    val chunkSize = 1024 * 1024

                    if (isDownload) {
                        var offset = 0L
                        val first = hub.sendCommand(
                            id,
                            "get_recording",
                            JSONObject().put("filename", filename).put("offset", 0L).put("length", chunkSize),
                            waitReply = true
                        )
                        if (first.has("error") || first.optString("dataBase64").isEmpty()) {
                            call.respondText("Not found", status = HttpStatusCode.NotFound)
                            return@get
                        }
                        val totalSize = first.optLong("totalSize", 0L)
                        call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"$filename\"")
                        call.respondBytesWriter(ContentType.Video.MP4, HttpStatusCode.OK) {
                            var cur = first
                            while (true) {
                                val b64 = cur.optString("dataBase64")
                                if (b64.isEmpty()) break
                                val raw = Base64.decode(b64, Base64.DEFAULT)
                                writeFully(raw)
                                offset += raw.size
                                if (offset >= totalSize || raw.isEmpty()) break
                                cur = hub.sendCommand(
                                    id,
                                    "get_recording",
                                    JSONObject().put("filename", filename).put("offset", offset).put("length", chunkSize),
                                    waitReply = true
                                )
                            }
                        }
                        return@get
                    }

                    val rangeHdr = call.request.header(HttpHeaders.Range)
                    var start = 0L
                    var reqLen = chunkSize
                    if (rangeHdr != null && rangeHdr.startsWith("bytes=")) {
                        val spec = rangeHdr.removePrefix("bytes=").substringBefore(",").trim()
                        val parts = spec.split("-")
                        start = (parts[0].toLongOrNull() ?: 0L).coerceAtLeast(0L)
                        if (parts.size > 1 && parts[1].isNotEmpty()) {
                            val endReq = parts[1].toLongOrNull() ?: (start + chunkSize - 1)
                            reqLen = (endReq - start + 1).coerceIn(1L, chunkSize.toLong()).toInt()
                        }
                    }

                    val res = hub.sendCommand(
                        id,
                        "get_recording",
                        JSONObject().put("filename", filename).put("offset", start).put("length", reqLen),
                        waitReply = true
                    )
                    if (res.has("error")) {
                        call.respondText("Not found", status = HttpStatusCode.NotFound)
                        return@get
                    }
                    val totalSize = res.optLong("totalSize", 0L)
                    val b64 = res.optString("dataBase64")
                    if (b64.isEmpty()) {
                        if (totalSize > 0 && start >= totalSize) {
                            call.response.header(HttpHeaders.ContentRange, "bytes */$totalSize")
                            call.respondText("Range Not Satisfiable", status = HttpStatusCode.RequestedRangeNotSatisfiable)
                        } else {
                            call.respondText("Not found", status = HttpStatusCode.NotFound)
                        }
                        return@get
                    }
                    val raw = Base64.decode(b64, Base64.DEFAULT)
                    val effectiveTotal = maxOf(totalSize, start + raw.size)
                    val end = minOf(effectiveTotal - 1, start + raw.size - 1)
                    if (rangeHdr != null || effectiveTotal > raw.size) {
                        call.response.header(HttpHeaders.ContentRange, "bytes $start-$end/$effectiveTotal")
                        call.response.header(HttpHeaders.AcceptRanges, "bytes")
                        call.respondBytes(raw, ContentType.Video.MP4, HttpStatusCode.PartialContent)
                    } else {
                        call.response.header(HttpHeaders.AcceptRanges, "bytes")
                        call.respondBytes(raw, ContentType.Video.MP4, HttpStatusCode.OK)
                    }
                }

                delete("/api/devices/{id}/recordings/{filename}") {
                    if (!checkAuth(call)) return@delete
                    val id = call.parameters["id"] ?: return@delete call.respondText("Missing id", status = HttpStatusCode.BadRequest)
                    val filename = call.parameters["filename"] ?: return@delete call.respondText("Missing file", status = HttpStatusCode.BadRequest)
                    val res = hub.sendCommand(id, "delete_recording", JSONObject().put("filename", filename), waitReply = true)
                    call.respondText(JSONObject().put("ok", true).put("result", res).toString(), ContentType.Application.Json)
                }

                get("/api/devices/{id}/snapshot.jpg") {
                    if (!checkAuth(call)) return@get
                    val id = call.parameters["id"] ?: return@get call.respondText("Missing id", status = HttpStatusCode.BadRequest)
                    val frame = hub.devices[id]?.lastFrame
                    if (frame == null) {
                        call.respondText("No frame", status = HttpStatusCode.NotFound)
                    } else {
                        call.respondBytes(frame, ContentType.Image.JPEG)
                    }
                }

                get("/api/events") {
                    if (!checkAuth(call)) return@get
                    val arr = JSONArray()
                    hub.aiEvents.forEach { arr.put(it) }
                    call.respondText(JSONObject().put("events", arr).toString(), ContentType.Application.Json)
                }

                get("/api/events/{filename}") {
                    if (!checkAuth(call)) return@get
                    val name = call.parameters["filename"] ?: ""
                    val bytes = hub.eventSnapshots[name]
                    if (bytes == null) {
                        call.respondText("Not found", status = HttpStatusCode.NotFound)
                    } else {
                        call.respondBytes(bytes, ContentType.Image.JPEG)
                    }
                }

                delete("/api/events") {
                    if (!checkAuth(call)) return@delete
                    hub.aiEvents.clear()
                    hub.eventSnapshots.clear()
                    hub.broadcastAdmin(JSONObject().put("type", "events_cleared"))
                    call.respondText("{\"ok\":true}", ContentType.Application.Json)
                }

                webSocket("/ws/device") {
                    var session: DeviceSession? = null
                    val remoteIp = call.request.origin.remoteHost
                    try {
                        for (frame in incoming) {
                            when (frame) {
                                is Frame.Text -> {
                                    val data = JSONObject(frame.readText())
                                    when (data.optString("type")) {
                                        "register" -> {
                                            val authKey = data.optString("authKey", "")
                                            if (hub.pairingKey.isNotEmpty() && authKey != hub.pairingKey) {
                                                send(Frame.Text(JSONObject().put("type", "error").put("error", "Invalid pairing key").toString()))
                                                return@webSocket
                                            }
                                            val devId = data.optString("deviceId").ifBlank { UUID.randomUUID().toString().take(10) }
                                            val dev = DeviceSession(devId, this, remoteIp).apply {
                                                name = data.optString("name", name)
                                                platform = data.optString("platform", "unknown")
                                                cameraFacing = data.optString("cameraFacing", "back")
                                                isRecording = data.optBoolean("isRecording", false)
                                                if (isRecording) recordingStartedAt = System.currentTimeMillis()
                                                torchOn = data.optBoolean("torchOn", false)
                                                battery = data.optInt("battery", -1)
                                                batteryTemp = data.optDouble("batteryTemp", -1.0)
                                                thermalPaused = data.optBoolean("thermalPaused", false)
                                                storageFree = data.optLong("storageFree", 0L)
                                                storageTotal = data.optLong("storageTotal", 0L)
                                                quality = data.optString("quality", "medium")
                                                fps = data.optInt("fps", 0)
                                                targetFps = data.optInt("targetFps", 15)
                                                smartDetect = data.optBoolean("smartDetect", false)
                                            }
                                            hub.devices[devId] = dev
                                            session = dev
                                            send(Frame.Text(JSONObject().put("type", "registered").put("deviceId", devId).toString()))
                                            hub.broadcastDevices()
                                        }
                                        "telemetry" -> {
                                            session?.let { s ->
                                                s.lastSeen = System.currentTimeMillis() / 1000L
                                                val wasRec = s.isRecording
                                                if (data.has("name")) s.name = data.optString("name", s.name)
                                                if (data.has("cameraFacing")) s.cameraFacing = data.optString("cameraFacing", s.cameraFacing)
                                                if (data.has("isRecording")) s.isRecording = data.optBoolean("isRecording", s.isRecording)
                                                if (s.isRecording && !wasRec) s.recordingStartedAt = System.currentTimeMillis()
                                                else if (!s.isRecording) s.recordingStartedAt = 0L
                                                if (data.has("torchOn")) s.torchOn = data.optBoolean("torchOn", s.torchOn)
                                                if (data.has("battery")) s.battery = data.optInt("battery", s.battery)
                                                if (data.has("batteryTemp")) s.batteryTemp = data.optDouble("batteryTemp", s.batteryTemp)
                                                if (data.has("thermalPaused")) s.thermalPaused = data.optBoolean("thermalPaused", s.thermalPaused)
                                                if (data.has("storageFree")) s.storageFree = data.optLong("storageFree", s.storageFree)
                                                if (data.has("storageTotal")) s.storageTotal = data.optLong("storageTotal", s.storageTotal)
                                                if (data.has("quality")) s.quality = data.optString("quality", s.quality)
                                                if (data.has("fps")) s.fps = data.optInt("fps", s.fps)
                                                if (data.has("targetFps")) s.targetFps = data.optInt("targetFps", s.targetFps)
                                                if (data.has("smartDetect")) s.smartDetect = data.optBoolean("smartDetect", s.smartDetect)
                                                hub.broadcastDevices()
                                            }
                                        }
                                        "recordings_list" -> {
                                            session?.let { s ->
                                                val recs = data.optJSONArray("recordings") ?: JSONArray()
                                                s.recordings = recs
                                                val reqId = data.optString("requestId")
                                                if (reqId.isNotEmpty()) {
                                                    hub.pendingRequests[reqId]?.complete(JSONObject().put("recordings", recs))
                                                }
                                            }
                                        }
                                        "command_result", "file_data" -> {
                                            val reqId = data.optString("requestId")
                                            if (reqId.isNotEmpty()) {
                                                hub.pendingRequests[reqId]?.complete(data)
                                            }
                                        }
                                    }
                                }
                                is Frame.Binary -> {
                                    val dev = session ?: continue
                                    val raw = frame.readBytes()
                                    if (dev.smartDetect) {
                                        val res = hub.detector.analyze(dev.deviceId, raw)
                                        val now = System.currentTimeMillis()
                                        if (res.majorInstance) {
                                            dev.lastMajorEventAt = now
                                            try {
                                                dev.ws.send(Frame.Text(JSONObject().apply {
                                                    put("type", "ai_status")
                                                    put("detected", true)
                                                    put("summary", res.summary)
                                                }.toString()))
                                            } catch (_: Exception) {}
                                            if (!dev.isRecording) {
                                                dev.autoRecording = true
                                                try { hub.sendCommand(dev.deviceId, "start_record") } catch (_: Exception) {}
                                            }
                                            if (now - dev.lastAiSnapshotAt >= 5000L) {
                                                dev.lastAiSnapshotAt = now
                                                val evId = "${dev.deviceId}_$now"
                                                val fname = "$evId.jpg"
                                                hub.eventSnapshots[fname] = res.annotatedJpeg
                                                val ev = JSONObject().apply {
                                                    put("id", evId)
                                                    put("deviceId", dev.deviceId)
                                                    put("deviceName", dev.name)
                                                    put("timestamp", now)
                                                    put("summary", res.summary)
                                                    put("motionPct", res.motionPct)
                                                    put("imageUrl", "/api/events/$fname")
                                                }
                                                hub.aiEvents.add(0, ev)
                                                if (hub.aiEvents.size > 40) {
                                                    val old = hub.aiEvents.removeAt(hub.aiEvents.size - 1)
                                                    hub.eventSnapshots.remove("${old.optString("id")}.jpg")
                                                }
                                                hub.broadcastAdmin(JSONObject().put("type", "ai_event").put("event", ev))
                                            }
                                        } else {
                                            try {
                                                dev.ws.send(Frame.Text(JSONObject().apply {
                                                    put("type", "ai_status")
                                                    put("detected", false)
                                                    put("summary", "")
                                                }.toString()))
                                            } catch (_: Exception) {}
                                            if (dev.autoRecording && dev.isRecording && (now - dev.lastMajorEventAt) >= 10_000L) {
                                                dev.autoRecording = false
                                                try { hub.sendCommand(dev.deviceId, "stop_record") } catch (_: Exception) {}
                                            }
                                        }
                                        dev.lastFrame = res.annotatedJpeg
                                        hub.broadcastFrame(dev.deviceId, res.annotatedJpeg)
                                    } else {
                                        dev.lastFrame = raw
                                        hub.broadcastFrame(dev.deviceId, raw)
                                    }
                                }
                                else -> {}
                            }
                        }
                    } finally {
                        session?.let { s ->
                            if (hub.devices[s.deviceId]?.ws === this) {
                                s.online = false
                                hub.detector.clearDevice(s.deviceId)
                                hub.broadcastDevices()
                            }
                        }
                    }
                }

                webSocket("/ws/admin") {
                    if (!checkAuth(call)) return@webSocket
                    hub.admins.add(this)
                    try {
                        val arr = JSONArray()
                        hub.devices.values.forEach { arr.put(it.toJson()) }
                        send(Frame.Text(JSONObject().put("type", "devices").put("devices", arr).toString()))
                        for (dev in hub.devices.values) {
                            val frame = dev.lastFrame
                            if (frame != null && dev.online) {
                                val idBytes = dev.deviceId.toByteArray(Charsets.UTF_8)
                                val packet = ByteArray(1 + idBytes.size + frame.size)
                                packet[0] = idBytes.size.toByte()
                                System.arraycopy(idBytes, 0, packet, 1, idBytes.size)
                                System.arraycopy(frame, 0, packet, 1 + idBytes.size, frame.size)
                                send(Frame.Binary(true, packet))
                            }
                        }
                        for (frame in incoming) {
                            // Keep alive
                        }
                    } finally {
                        hub.admins.remove(this)
                    }
                }
            }
        }.start(wait = false)

        isRunning = true
        val ip = hub.getLanIps().firstOrNull() ?: "127.0.0.1"
        updateNotification("Hub running on http://$ip:8080")
        onStateChanged?.invoke()
    }

    fun stopServer() {
        isRunning = false
        try { engine?.stop(500, 1000) } catch (_: Exception) {}
        engine = null
        udpJob?.cancel()
        try { udpSocket?.close() } catch (_: Exception) {}
        udpSocket = null
        releaseLocks()
        updateNotification("MCTV Hub Stopped")
        onStateChanged?.invoke()
    }

    private fun makeLoginHtml(error: String = ""): String {
        val errHtml = if (error.isNotEmpty()) "<div style=\"color:#fca5a5;font-size:12.5px;margin-bottom:10px\">$error</div>" else ""
        return """<!DOCTYPE html><html lang="en"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>MCTV Pro — Login</title><style>body{margin:0;height:100vh;display:grid;place-items:center;background:#070a0f;color:#eef3fb;font-family:Inter,system-ui,sans-serif}.card{width:min(380px,92vw);background:#0e131d;border:1px solid #232f46;border-radius:14px;padding:24px;text-align:center}h2{margin:0 0 8px;font-size:19px}p{margin:0 0 16px;color:#8b9bb4;font-size:13px;line-height:1.45}input{width:100%;box-sizing:border-box;padding:11px 12px;border-radius:9px;border:1px solid #232f46;background:#151c2b;color:#eef3fb;font-size:14px;margin-bottom:12px}button{width:100%;padding:11px;border-radius:9px;border:none;background:#3b82f6;color:#fff;font-weight:600;font-size:14px;cursor:pointer}</style></head><body><div class="card"><h2>MCTV Pro Login</h2><p>Scan the <strong>Admin Login QR</strong> from your Hub Server, or enter your Access Token below.</p>$errHtml<form method="GET" action="/login"><input name="token" type="password" placeholder="Access Token" required autofocus /><button type="submit">Unlock Admin Panel</button></form></div></body></html>"""
    }

    private suspend fun checkAuth(call: ApplicationCall, isHtml: Boolean = false): Boolean {
        if (adminPassword.isEmpty()) return true
        if (call.request.cookies["mctv_session"] == adminPassword) return true
        val auth = call.request.header(HttpHeaders.Authorization) ?: ""
        if (auth.startsWith("Basic ")) {
            try {
                val decoded = String(Base64.decode(auth.removePrefix("Basic "), Base64.DEFAULT), Charsets.UTF_8)
                val pwd = decoded.substringAfter(":", "")
                if (pwd == adminPassword) return true
            } catch (_: Exception) {}
        }
        if (isHtml) {
            call.respondText(makeLoginHtml(), ContentType.Text.Html, HttpStatusCode.Unauthorized)
        } else {
            call.respondText("Unauthorized", status = HttpStatusCode.Unauthorized)
        }
        return false
    }

    private fun startUdpDiscovery() {
        udpJob?.cancel()
        udpJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                val sock = DatagramSocket(8081).apply { broadcast = true }
                udpSocket = sock
                val buf = ByteArray(1024)
                while (isActive && isRunning) {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim()
                    if (msg == "MCTV_DISCOVER_V1") {
                        val ips = hub.getLanIps()
                        val payload = JSONObject().apply {
                            put("service", "MCTV")
                            put("port", hub.httpPort)
                            put("ips", JSONArray(ips))
                            put("hostname", Build.MODEL ?: "MCTV-Hub")
                        }.toString().toByteArray(Charsets.UTF_8)
                        sock.send(DatagramPacket(payload, payload.size, pkt.address, pkt.port))
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun generateQrSvg(text: String): String {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 33, 33)
        val w = matrix.width
        val h = matrix.height
        val sb = StringBuilder()
        sb.append("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 $w $h\" shape-rendering=\"crispEdges\">")
        sb.append("<rect width=\"$w\" height=\"$h\" fill=\"#ffffff\"/>")
        sb.append("<path fill=\"#000000\" d=\"")
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (matrix.get(x, y)) sb.append("M$x,${y}h1v1h-1z")
            }
        }
        sb.append("\"/></svg>")
        return sb.toString()
    }

    private fun acquireLocks() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MCTV::HubWakeLock").apply { acquire() }
        val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "MCTV::HubWifiLock").apply { acquire() }
    }

    private fun releaseLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
        wakeLock = null
        wifiLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel("mctv_server", "MCTV Hub Server", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, "mctv_server")
            .setContentTitle("MCTV Pro Hub")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(201, buildNotification(text))
    }
}
