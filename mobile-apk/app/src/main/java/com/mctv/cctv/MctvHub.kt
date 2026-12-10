package com.mctv.cctv

import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet

class DeviceSession(
    val deviceId: String,
    var ws: WebSocketSession,
    val remoteIp: String
) {
    var name: String = "Phone-${deviceId.take(6)}"
    var platform: String = "unknown"
    var cameraFacing: String = "back"
    var isRecording: Boolean = false
    var recordingStartedAt: Long = 0L
    var torchOn: Boolean = false
    var battery: Int = -1
    var batteryTemp: Double = -1.0
    var thermalPaused: Boolean = false
    var storageFree: Long = 0L
    var storageTotal: Long = 0L
    var quality: String = "medium"
    var fps: Int = 0
    var targetFps: Int = 15
    var smartDetect: Boolean = false
    var autoRecording: Boolean = false
    var lastMajorEventAt: Long = 0L
    var lastAiSnapshotAt: Long = 0L
    var connectedAt: Long = System.currentTimeMillis() / 1000L
    var lastSeen: Long = System.currentTimeMillis() / 1000L
    @Volatile
    var lastFrame: ByteArray? = null
    @Volatile
    var online: Boolean = true
    var recordings: JSONArray = JSONArray()

    fun toJson(): JSONObject = JSONObject().apply {
        put("deviceId", deviceId)
        put("name", name)
        put("platform", platform)
        put("remoteIp", remoteIp)
        put("cameraFacing", cameraFacing)
        put("isRecording", isRecording)
        put("recordingStartedAt", if (isRecording && recordingStartedAt > 0L) recordingStartedAt else 0L)
        put("torchOn", torchOn)
        put("battery", battery)
        put("batteryTemp", batteryTemp)
        put("thermalPaused", thermalPaused)
        put("storageFree", storageFree)
        put("storageTotal", storageTotal)
        put("quality", quality)
        put("fps", fps)
        put("targetFps", targetFps)
        put("smartDetect", smartDetect)
        put("autoRecording", autoRecording)
        put("connectedAt", connectedAt)
        put("lastSeen", lastSeen)
        put("online", online)
        put("recordingsCount", recordings.length())
    }
}

class MctvHub(val httpPort: Int = 8080) {
    var pairingKey: String = ""
    val devices = ConcurrentHashMap<String, DeviceSession>()
    val admins = CopyOnWriteArraySet<WebSocketSession>()
    val pendingRequests = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
    val detector = MotionDetector()
    val aiEvents = CopyOnWriteArrayList<JSONObject>()
    val eventSnapshots = ConcurrentHashMap<String, ByteArray>()

    var onDevicesChanged: (() -> Unit)? = null

    fun getLanIps(): List<String> {
        val ips = mutableListOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (!ips.contains(ip)) ips.add(ip)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return ips.ifEmpty { listOf("127.0.0.1") }
    }

    suspend fun broadcastAdmin(payload: JSONObject) {
        val msg = payload.toString()
        val dead = mutableListOf<WebSocketSession>()
        for (ws in admins) {
            try {
                ws.send(Frame.Text(msg))
            } catch (_: Exception) {
                dead.add(ws)
            }
        }
        admins.removeAll(dead.toSet())
    }

    suspend fun broadcastFrame(deviceId: String, jpegBytes: ByteArray) {
        if (admins.isEmpty()) return
        val idBytes = deviceId.toByteArray(Charsets.UTF_8)
        val packet = ByteArray(1 + idBytes.size + jpegBytes.size)
        packet[0] = idBytes.size.toByte()
        System.arraycopy(idBytes, 0, packet, 1, idBytes.size)
        System.arraycopy(jpegBytes, 0, packet, 1 + idBytes.size, jpegBytes.size)

        val dead = mutableListOf<WebSocketSession>()
        for (ws in admins) {
            try {
                ws.send(Frame.Binary(true, packet))
            } catch (_: Exception) {
                dead.add(ws)
            }
        }
        admins.removeAll(dead.toSet())
    }

    suspend fun broadcastDevices() {
        val arr = JSONArray()
        devices.values.forEach { arr.put(it.toJson()) }
        broadcastAdmin(JSONObject().apply {
            put("type", "devices")
            put("devices", arr)
        })
        onDevicesChanged?.invoke()
    }

    suspend fun removeDevice(deviceId: String) {
        val dev = devices.remove(deviceId)
        detector.clearDevice(deviceId)
        if (dev != null) {
            dev.online = false
            try { dev.ws.close() } catch (_: Exception) {}
        }
        broadcastDevices()
    }

    suspend fun sendCommand(
        deviceId: String,
        command: String,
        params: JSONObject = JSONObject(),
        waitReply: Boolean = false
    ): JSONObject {
        val dev = devices[deviceId] ?: return JSONObject().put("error", "Device not found")
        if (!dev.online) return JSONObject().put("error", "Device offline")

        if (command == "set_fps") {
            val fpsVal = params.optInt("fps", 15).coerceIn(15, 60)
            dev.targetFps = fpsVal
            dev.ws.send(Frame.Text(JSONObject().apply {
                put("type", "command")
                put("requestId", UUID.randomUUID().toString().take(12))
                put("command", "set_fps")
                put("params", JSONObject().put("fps", fpsVal))
            }.toString()))
            broadcastDevices()
            return JSONObject().put("ok", true).put("fps", fpsVal)
        }

        if (command == "set_quality") {
            val q = params.optString("quality", "medium").lowercase()
            dev.quality = if (q in listOf("low", "medium", "high")) q else "medium"
            dev.ws.send(Frame.Text(JSONObject().apply {
                put("type", "command")
                put("requestId", UUID.randomUUID().toString().take(12))
                put("command", "set_quality")
                put("params", JSONObject().put("quality", dev.quality))
            }.toString()))
            broadcastDevices()
            return JSONObject().put("ok", true).put("quality", dev.quality)
        }

        if (command == "set_smart_detect") {
            val enabled = params.optBoolean("enabled", !dev.smartDetect)
            dev.smartDetect = enabled
            if (!enabled && dev.autoRecording && dev.isRecording) {
                dev.autoRecording = false
                dev.ws.send(Frame.Text(JSONObject().apply {
                    put("type", "command")
                    put("requestId", UUID.randomUUID().toString().take(12))
                    put("command", "stop_record")
                    put("params", JSONObject())
                }.toString()))
            }
            dev.ws.send(Frame.Text(JSONObject().apply {
                put("type", "command")
                put("requestId", UUID.randomUUID().toString().take(12))
                put("command", "set_smart_detect")
                put("params", JSONObject().put("enabled", enabled))
            }.toString()))
            broadcastDevices()
            return JSONObject().put("ok", true).put("smartDetect", enabled)
        }

        val reqId = UUID.randomUUID().toString().replace("-", "").take(12)
        val payload = JSONObject().apply {
            put("type", "command")
            put("requestId", reqId)
            put("command", command)
            put("params", params)
        }

        val deferred = if (waitReply) {
            CompletableDeferred<JSONObject>().also { pendingRequests[reqId] = it }
        } else null

        dev.ws.send(Frame.Text(payload.toString()))

        if (command == "disconnect") {
            detector.clearDevice(deviceId)
            dev.online = false
            try { dev.ws.close() } catch (_: Exception) {}
            broadcastDevices()
            return JSONObject().put("ok", true).put("disconnected", true)
        }

        if (deferred != null) {
            return try {
                withTimeout(15_000L) { deferred.await() }
            } finally {
                pendingRequests.remove(reqId)
            }
        }
        return JSONObject().put("ok", true).put("requestId", reqId)
    }
}
