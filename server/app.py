import argparse
import asyncio
import hashlib
import io
import json
import logging
import os
import secrets
import socket
import time
import uuid
from pathlib import Path
from typing import Any, Dict, Optional

import aiohttp
from aiohttp import WSMsgType, web

from ai_detector import SmartDetector

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(message)s",
    datefmt="%H:%M:%S",
)
log = logging.getLogger("mctv")

STATIC_DIR = Path(__file__).parent / "static"
ROOT_DIR = Path(__file__).parent.parent
APK_PATH = ROOT_DIR / "MCTV.apk"
LEGACY_APK_PATH = ROOT_DIR / "MCTV-Camera.apk"
GRADLE_FILE = ROOT_DIR / "mobile-apk" / "app" / "build.gradle.kts"
EVENTS_DIR = Path(__file__).parent / "events"
AUTH_CONFIG_PATH = Path(__file__).parent / "auth_config.json"
EVENTS_DIR.mkdir(parents=True, exist_ok=True)
DISCOVERY_PORT = 8081


def load_or_create_auth() -> tuple[str, str]:
    """Return (admin_password, pairing_key). Always enforces authentication."""
    env_pass = os.environ.get("MCTV_ADMIN_PASS", "").strip()
    env_key = os.environ.get("MCTV_PAIR_KEY", "").strip()
    if AUTH_CONFIG_PATH.exists():
        try:
            cfg = json.loads(AUTH_CONFIG_PATH.read_text(encoding="utf-8"))
            ap = env_pass or str(cfg.get("admin_pass") or "")
            pk = env_key or str(cfg.get("pairing_key") or "")
            if ap and pk:
                return ap, pk
        except Exception:
            pass

    ap = env_pass or secrets.token_urlsafe(6)
    pk = env_key or secrets.token_hex(4)
    try:
        AUTH_CONFIG_PATH.write_text(
            json.dumps({"admin_pass": ap, "pairing_key": pk}, indent=2),
            encoding="utf-8",
        )
    except Exception:
        pass
    return ap, pk
DISCOVERY_MAGIC = b"MCTV_DISCOVER_V1"


def get_lan_ips() -> list[str]:
    """Return non-loopback IPv4 addresses on this machine."""
    ips: list[str] = []
    try:
        # Primary outbound interface IP
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            primary = s.getsockname()[0]
            if primary and not primary.startswith("127."):
                ips.append(primary)
    except OSError:
        pass

    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
            ip = info[4][0]
            if ip and not ip.startswith("127.") and ip not in ips:
                ips.append(ip)
    except OSError:
        pass

    return ips or ["127.0.0.1"]


class UdpDiscoveryProtocol(asyncio.DatagramProtocol):
    """Responds to UDP LAN discovery broadcasts from mobile APK clients."""

    def __init__(self, http_port: int):
        self.http_port = http_port
        self.transport: Optional[asyncio.DatagramTransport] = None

    def connection_made(self, transport: asyncio.BaseTransport) -> None:
        self.transport = transport  # type: ignore[assignment]

    def datagram_received(self, data: bytes, addr: tuple[str, int]) -> None:
        if data.strip() == DISCOVERY_MAGIC and self.transport:
            payload = json.dumps({
                "service": "MCTV",
                "port": self.http_port,
                "ips": get_lan_ips(),
                "hostname": socket.gethostname(),
            }).encode("utf-8")
            self.transport.sendto(payload, addr)


class DeviceSession:
    def __init__(self, device_id: str, ws: web.WebSocketResponse, remote_ip: str):
        self.device_id = device_id
        self.ws = ws
        self.remote_ip = remote_ip
        self.name = f"Phone-{device_id[:6]}"
        self.platform = "unknown"
        self.camera_facing = "back"
        self.is_recording = False
        self.recording_started_at = 0.0
        self.torch_on = False
        self.battery = -1
        self.battery_temp = -1.0
        self.thermal_paused = False
        self.storage_free = 0
        self.storage_total = 0
        self.local_http_port = 0
        self.direct_http_unreachable = False
        self.quality = "medium"
        self.fps = 0
        self.target_fps = 15
        self.smart_detect = False
        self.auto_recording = False
        self.last_major_event_at = 0.0
        self.last_ai_snapshot_at = 0.0
        self.connected_at = time.time()
        self.last_seen = time.time()
        self.last_frame: Optional[bytes] = None
        self.recordings: list[dict[str, Any]] = []

    def to_dict(self) -> dict[str, Any]:
        return {
            "deviceId": self.device_id,
            "name": self.name,
            "platform": self.platform,
            "remoteIp": self.remote_ip,
            "cameraFacing": self.camera_facing,
            "isRecording": self.is_recording,
            "recordingStartedAt": int(self.recording_started_at * 1000) if self.is_recording and self.recording_started_at > 0 else 0,
            "torchOn": self.torch_on,
            "battery": self.battery,
            "batteryTemp": self.battery_temp,
            "thermalPaused": self.thermal_paused,
            "storageFree": self.storage_free,
            "storageTotal": self.storage_total,
            "localHttpPort": self.local_http_port,
            "quality": self.quality,
            "fps": self.fps,
            "targetFps": self.target_fps,
            "smartDetect": self.smart_detect,
            "autoRecording": self.auto_recording,
            "connectedAt": self.connected_at,
            "lastSeen": self.last_seen,
            "online": not self.ws.closed,
            "recordingsCount": len(self.recordings),
        }


class Hub:
    def __init__(self, http_port: int, admin_pass: str = "", pairing_key: str = ""):
        self.http_port = http_port
        self.admin_pass = admin_pass
        self.pairing_key = pairing_key
        self.devices: Dict[str, DeviceSession] = {}
        self.admins: set[web.WebSocketResponse] = set()
        self.pending_requests: Dict[str, asyncio.Future[Any]] = {}
        self.detector = SmartDetector()
        self.ai_events: list[dict[str, Any]] = []

    async def broadcast_admin(self, payload: dict[str, Any]) -> None:
        if not self.admins:
            return
        msg = json.dumps(payload)
        dead: list[web.WebSocketResponse] = []
        for ws in list(self.admins):
            if ws.closed:
                dead.append(ws)
                continue
            try:
                await ws.send_str(msg)
            except Exception:
                dead.append(ws)
        for ws in dead:
            self.admins.discard(ws)

    async def broadcast_frame(self, device_id: str, jpeg_bytes: bytes) -> None:
        if not self.admins:
            return
        # Binary frame format: [1 byte id_len][id_utf8][jpeg_bytes]
        id_bytes = device_id.encode("utf-8")
        packet = bytes([len(id_bytes)]) + id_bytes + jpeg_bytes
        dead: list[web.WebSocketResponse] = []
        for ws in list(self.admins):
            if ws.closed:
                dead.append(ws)
                continue
            try:
                await ws.send_bytes(packet)
            except Exception:
                dead.append(ws)
        for ws in dead:
            self.admins.discard(ws)

    async def broadcast_devices(self) -> None:
        await self.broadcast_admin({
            "type": "devices",
            "devices": [d.to_dict() for d in self.devices.values()],
        })

    async def send_command(
        self, device_id: str, command: str, params: Optional[dict[str, Any]] = None, wait_reply: bool = False
    ) -> Any:
        dev = self.devices.get(device_id)
        if not dev or dev.ws.closed:
            raise web.HTTPNotFound(text=json.dumps({"error": "Device not connected"}), content_type="application/json")

        if command == "set_fps":
            fps_val = max(15, min(60, int((params or {}).get("fps", 15))))
            dev.target_fps = fps_val
            await dev.ws.send_str(json.dumps({
                "type": "command",
                "requestId": uuid.uuid4().hex[:12],
                "command": "set_fps",
                "params": {"fps": fps_val},
            }))
            await self.broadcast_devices()
            return {"ok": True, "fps": fps_val}

        if command == "set_quality":
            q = str((params or {}).get("quality", "medium")).lower()
            if q not in ("low", "medium", "high"):
                q = "medium"
            dev.quality = q
            await dev.ws.send_str(json.dumps({
                "type": "command",
                "requestId": uuid.uuid4().hex[:12],
                "command": "set_quality",
                "params": {"quality": q},
            }))
            await self.broadcast_devices()
            return {"ok": True, "quality": q}

        if command == "set_smart_detect":
            enabled = bool((params or {}).get("enabled", not dev.smart_detect))
            dev.smart_detect = enabled
            if not enabled and dev.auto_recording and dev.is_recording:
                dev.auto_recording = False
                await dev.ws.send_str(json.dumps({
                    "type": "command",
                    "requestId": uuid.uuid4().hex[:12],
                    "command": "stop_record",
                    "params": {},
                }))
            await dev.ws.send_str(json.dumps({
                "type": "command",
                "requestId": uuid.uuid4().hex[:12],
                "command": "set_smart_detect",
                "params": {"enabled": enabled},
            }))
            await self.broadcast_devices()
            return {"ok": True, "smartDetect": enabled}

        req_id = uuid.uuid4().hex[:12]
        payload: dict[str, Any] = {
            "type": "command",
            "requestId": req_id,
            "command": command,
            "params": params or {},
        }

        fut: Optional[asyncio.Future[Any]] = None
        if wait_reply:
            loop = asyncio.get_running_loop()
            fut = loop.create_future()
            self.pending_requests[req_id] = fut

        await dev.ws.send_str(json.dumps(payload))

        if command == "disconnect":
            self.detector.clear_device(device_id)
            await dev.ws.close(code=1000, message=b"Disconnected by admin")
            await self.broadcast_devices()
            return {"ok": True, "disconnected": True}

        if fut is not None:
            try:
                return await asyncio.wait_for(fut, timeout=15.0)
            finally:
                self.pending_requests.pop(req_id, None)
        return {"ok": True, "requestId": req_id}


async def handle_ws_device(request: web.Request) -> web.WebSocketResponse:
    hub: Hub = request.app["hub"]
    ws = web.WebSocketResponse(max_msg_size=16 * 1024 * 1024, heartbeat=20.0)
    await ws.prepare(request)

    remote_ip = request.remote or "unknown"
    if remote_ip.startswith("::ffff:"):
        remote_ip = remote_ip[7:]

    session: Optional[DeviceSession] = None

    try:
        async for msg in ws:
            if msg.type == WSMsgType.TEXT:
                try:
                    data = json.loads(msg.data)
                except json.JSONDecodeError:
                    continue

                mtype = data.get("type")
                if mtype == "register":
                    auth_key = str(data.get("authKey") or "")
                    if hub.pairing_key and auth_key != hub.pairing_key:
                        log.warning("Rejected unauthorized camera registration from %s", remote_ip)
                        await ws.send_str(json.dumps({"type": "error", "error": "Invalid pairing key"}))
                        await ws.close(code=4001, message=b"Unauthorized")
                        break
                    device_id = str(data.get("deviceId") or uuid.uuid4().hex[:10])
                    existing = hub.devices.get(device_id)
                    if existing and not existing.ws.closed and existing.ws is not ws:
                        await existing.ws.close()
                    session = DeviceSession(device_id, ws, remote_ip)
                    session.name = str(data.get("name") or session.name)
                    session.platform = str(data.get("platform") or "unknown")
                    session.camera_facing = str(data.get("cameraFacing") or "back")
                    session.is_recording = bool(data.get("isRecording", False))
                    if session.is_recording:
                        session.recording_started_at = time.time()
                    session.torch_on = bool(data.get("torchOn", False))
                    session.battery = int(data.get("battery", -1))
                    session.battery_temp = float(data.get("batteryTemp", -1.0))
                    session.thermal_paused = bool(data.get("thermalPaused", False))
                    session.storage_free = int(data.get("storageFree", 0))
                    session.storage_total = int(data.get("storageTotal", 0))
                    session.local_http_port = int(data.get("localHttpPort", 0))
                    session.quality = str(data.get("quality") or "medium")
                    session.fps = int(data.get("fps", 0))
                    session.target_fps = int(data.get("targetFps", 15))
                    session.smart_detect = bool(data.get("smartDetect", False))
                    hub.devices[device_id] = session
                    log.info("Device registered: %s (%s) from %s", session.name, session.platform, remote_ip)
                    await ws.send_str(json.dumps({"type": "registered", "deviceId": device_id}))
                    await hub.broadcast_devices()

                elif mtype == "telemetry" and session:
                    session.last_seen = time.time()
                    was_rec = session.is_recording
                    for field, attr, cast in [
                        ("name", "name", str),
                        ("cameraFacing", "camera_facing", str),
                        ("isRecording", "is_recording", bool),
                        ("torchOn", "torch_on", bool),
                        ("battery", "battery", int),
                        ("batteryTemp", "battery_temp", float),
                        ("thermalPaused", "thermal_paused", bool),
                        ("storageFree", "storage_free", int),
                        ("storageTotal", "storage_total", int),
                        ("localHttpPort", "local_http_port", int),
                        ("quality", "quality", str),
                        ("fps", "fps", int),
                        ("targetFps", "target_fps", int),
                        ("smartDetect", "smart_detect", bool),
                    ]:
                        if field in data and data[field] is not None:
                            setattr(session, attr, cast(data[field]))
                    if session.is_recording and not was_rec:
                        session.recording_started_at = time.time()
                    elif not session.is_recording:
                        session.recording_started_at = 0.0
                    await hub.broadcast_devices()

                elif mtype == "recordings_list" and session:
                    session.recordings = data.get("recordings", [])
                    req_id = data.get("requestId")
                    if req_id and req_id in hub.pending_requests:
                        fut = hub.pending_requests[req_id]
                        if not fut.done():
                            fut.set_result(session.recordings)
                    await hub.broadcast_admin({
                        "type": "recordings_list",
                        "deviceId": session.device_id,
                        "recordings": session.recordings,
                    })

                elif mtype == "command_result" and session:
                    req_id = data.get("requestId")
                    if req_id and req_id in hub.pending_requests:
                        fut = hub.pending_requests[req_id]
                        if not fut.done():
                            fut.set_result(data)

                elif mtype == "file_data" and session:
                    req_id = data.get("requestId")
                    if req_id and req_id in hub.pending_requests:
                        fut = hub.pending_requests[req_id]
                        if not fut.done():
                            fut.set_result(data)

            elif msg.type == WSMsgType.BINARY and session:
                session.last_seen = time.time()
                frame_bytes = msg.data

                if session.smart_detect:
                    res = await asyncio.to_thread(hub.detector.analyze, session.device_id, frame_bytes)
                    out_bytes = res.annotated_jpeg or frame_bytes
                    now = time.time()

                    if res.major_instance:
                        session.last_major_event_at = now
                        try:
                            await session.ws.send_str(json.dumps({
                                "type": "ai_status",
                                "detected": True,
                                "summary": res.summary or "Movement detected",
                            }))
                        except Exception:
                            pass
                        if not session.is_recording:
                            session.auto_recording = True
                            try:
                                await hub.send_command(session.device_id, "start_record")
                            except Exception:
                                pass

                        if (now - session.last_ai_snapshot_at) >= 5.0:
                            session.last_ai_snapshot_at = now
                            ev_id = f"{session.device_id}_{int(now * 1000)}"
                            ev_file = EVENTS_DIR / f"{ev_id}.jpg"
                            ev_file.write_bytes(out_bytes)
                            ev = {
                                "id": ev_id,
                                "deviceId": session.device_id,
                                "deviceName": session.name,
                                "timestamp": now * 1000,
                                "summary": res.summary or "Movement detected",
                                "motionPct": res.motion_pct,
                                "imageUrl": f"/api/events/{ev_id}.jpg",
                            }
                            hub.ai_events.insert(0, ev)
                            if len(hub.ai_events) > 60:
                                old = hub.ai_events.pop()
                                old_path = EVENTS_DIR / f"{old['id']}.jpg"
                                if old_path.exists():
                                    old_path.unlink(missing_ok=True)
                            await hub.broadcast_admin({"type": "ai_event", "event": ev})

                    elif session.auto_recording and session.is_recording and (now - session.last_major_event_at) >= 10.0:
                        session.auto_recording = False
                        try:
                            await hub.send_command(session.device_id, "stop_record")
                        except Exception:
                            pass
                    elif not res.major_instance:
                        try:
                            await session.ws.send_str(json.dumps({
                                "type": "ai_status",
                                "detected": False,
                                "summary": "",
                            }))
                        except Exception:
                            pass

                    session.last_frame = out_bytes
                    await hub.broadcast_frame(session.device_id, out_bytes)
                else:
                    session.last_frame = frame_bytes
                    await hub.broadcast_frame(session.device_id, frame_bytes)

            elif msg.type == WSMsgType.ERROR:
                log.warning("Device WS error: %s", ws.exception())
    finally:
        if session and hub.devices.get(session.device_id) is session:
            hub.detector.clear_device(session.device_id)
            log.info("Device disconnected: %s (%s)", session.name, session.device_id)
            await hub.broadcast_devices()

    return ws


async def handle_ws_admin(request: web.Request) -> web.WebSocketResponse:
    hub: Hub = request.app["hub"]
    ws = web.WebSocketResponse(max_msg_size=16 * 1024 * 1024, heartbeat=20.0)
    await ws.prepare(request)
    hub.admins.add(ws)

    try:
        await ws.send_str(json.dumps({
            "type": "devices",
            "devices": [d.to_dict() for d in hub.devices.values()],
        }))
        # Send latest cached frame for each online device
        for dev in hub.devices.values():
            if dev.last_frame and not dev.ws.closed:
                id_bytes = dev.device_id.encode("utf-8")
                await ws.send_bytes(bytes([len(id_bytes)]) + id_bytes + dev.last_frame)

        async for msg in ws:
            if msg.type == WSMsgType.TEXT:
                try:
                    data = json.loads(msg.data)
                except json.JSONDecodeError:
                    continue
                if data.get("type") == "command":
                    device_id = data.get("deviceId")
                    command = data.get("command")
                    params = data.get("params") or {}
                    if device_id and command:
                        try:
                            await hub.send_command(device_id, command, params)
                        except web.HTTPException:
                            pass
    finally:
        hub.admins.discard(ws)

    return ws


async def api_info(request: web.Request) -> web.Response:
    hub: Hub = request.app["hub"]
    ips = get_lan_ips()
    fwd_proto = request.headers.get("X-Forwarded-Proto", request.scheme)
    req_host = request.headers.get("X-Forwarded-Host") or request.host or f"{ips[0]}:{hub.http_port}"
    is_public_https = fwd_proto == "https" or req_host.endswith(".hf.space")
    scheme = "https" if is_public_https else "http"
    apk_host = req_host if is_public_https else f"{ips[0]}:{hub.http_port}"
    key_q = f"&key={hub.pairing_key}" if hub.pairing_key else ""
    apk_qr = (
        f"mctv://connect?host={req_host}&scheme={scheme}{key_q}"
        if is_public_https
        else f"mctv://connect?host={ips[0]}&port={hub.http_port}{key_q}"
    )
    cam_q = f"?key={hub.pairing_key}" if hub.pairing_key else ""
    return web.json_response({
        "service": "MCTV",
        "port": hub.http_port,
        "ips": ips,
        "displayHost": apk_host,
        "pairingKey": hub.pairing_key,
        "apkQr": apk_qr,
        "adminQr": f"{scheme}://{apk_host}/login?token={hub.admin_pass}",
        "primaryUrl": f"{scheme}://{apk_host}",
        "camUrl": f"{scheme}://{apk_host}/cam{cam_q}",
        "connectedCount": sum(1 for d in hub.devices.values() if not d.ws.closed),
    })


async def api_devices(request: web.Request) -> web.Response:
    hub: Hub = request.app["hub"]
    return web.json_response({
        "devices": [d.to_dict() for d in hub.devices.values()],
    })


async def api_device_delete(request: web.Request) -> web.Response:
    hub: Hub = request.app["hub"]
    device_id = request.match_info["id"]
    dev = hub.devices.pop(device_id, None)
    if dev and not dev.ws.closed:
        await dev.ws.close(code=1000, message=b"Removed")
    hub.detector.clear_device(device_id)
    await hub.broadcast_devices()
    return web.json_response({"ok": True})


async def api_device_command(request: web.Request) -> web.Response:
    hub: Hub = request.app["hub"]
    device_id = request.match_info["id"]
    body = await request.json()
    command = body.get("command")
    params = body.get("params") or {}
    wait_reply = bool(body.get("waitReply", False))
    if not command:
        raise web.HTTPBadRequest(text=json.dumps({"error": "Missing command"}), content_type="application/json")
    result = await hub.send_command(device_id, command, params, wait_reply=wait_reply)
    return web.json_response({"ok": True, "result": result})


async def api_device_recordings(request: web.Request) -> web.Response:
    hub: Hub = request.app["hub"]
    device_id = request.match_info["id"]
    dev = hub.devices.get(device_id)
    if not dev or dev.ws.closed:
        raise web.HTTPNotFound(text=json.dumps({"error": "Device not connected"}), content_type="application/json")

    recordings = await hub.send_command(device_id, "list_recordings", {}, wait_reply=True)
    if isinstance(recordings, list):
        dev.recordings = recordings
    return web.json_response({"recordings": recordings})


async def api_device_recording_stream(request: web.Request) -> web.StreamResponse:
    hub: Hub = request.app["hub"]
    device_id = request.match_info["id"]
    filename = request.match_info["filename"]
    dev = hub.devices.get(device_id)
    if not dev or dev.ws.closed:
        raise web.HTTPNotFound(text="Device not connected")

    # Stream directly over the persistent WebSocket tunnel (supports Range seeking & full download)
    import base64

    is_download = "download" in request.query
    chunk_size = 1024 * 1024  # 1 MB per WS chunk

    if is_download:
        offset = 0
        out: Optional[web.StreamResponse] = None
        while True:
            res = await hub.send_command(
                device_id,
                "get_recording",
                {"filename": filename, "offset": offset, "length": chunk_size},
                wait_reply=True,
            )
            if not res or res.get("error") or not res.get("dataBase64"):
                if offset == 0:
                    raise web.HTTPNotFound(text="Recording not found on device")
                break
            raw = base64.b64decode(res["dataBase64"])
            total_size = int(res.get("totalSize") or len(raw))
            mime = res.get("mimeType") or "video/mp4"
            if out is None:
                out = web.StreamResponse(
                    status=200,
                    headers={
                        "Content-Type": mime,
                        "Content-Length": str(total_size),
                        "Content-Disposition": f'attachment; filename="{filename}"',
                    },
                )
                await out.prepare(request)
            try:
                await out.write(raw)
            except (ConnectionResetError, aiohttp.ClientConnectionResetError):
                return out
            offset += len(raw)
            if offset >= total_size or len(raw) == 0:
                break
        if out is not None:
            try:
                await out.write_eof()
            except (ConnectionResetError, aiohttp.ClientConnectionResetError):
                pass
            return out
        raise web.HTTPNotFound(text="Recording not found on device")

    range_hdr = request.headers.get("Range")
    start = 0
    req_len = chunk_size
    if range_hdr and range_hdr.startswith("bytes="):
        spec = range_hdr[6:].split(",")[0].strip()
        parts = spec.split("-")
        start = max(0, int(parts[0])) if parts[0] else 0
        if len(parts) > 1 and parts[1]:
            end_req = int(parts[1])
            req_len = max(1, min(chunk_size, end_req - start + 1))

    res = await hub.send_command(
        device_id,
        "get_recording",
        {"filename": filename, "offset": start, "length": req_len},
        wait_reply=True,
    )
    if not res or res.get("error"):
        raise web.HTTPNotFound(text="Recording not found on device")

    total_size = int(res.get("totalSize") or 0)
    b64 = res.get("dataBase64") or ""
    if not b64:
        if total_size > 0 and start >= total_size:
            return web.Response(status=416, headers={"Content-Range": f"bytes */{total_size}"})
        raise web.HTTPNotFound(text="Recording not found on device")

    raw = base64.b64decode(b64)
    total_size = max(total_size, start + len(raw))
    mime = res.get("mimeType") or "video/mp4"
    end = min(total_size - 1, start + len(raw) - 1)

    if range_hdr or total_size > len(raw):
        return web.Response(
            status=206,
            body=raw,
            headers={
                "Content-Type": mime,
                "Content-Length": str(len(raw)),
                "Content-Range": f"bytes {start}-{end}/{total_size}",
                "Accept-Ranges": "bytes",
            },
        )

    return web.Response(
        status=200,
        body=raw,
        headers={
            "Content-Type": mime,
            "Content-Length": str(len(raw)),
            "Accept-Ranges": "bytes",
        },
    )


async def api_device_recording_delete(request: web.Request) -> web.Response:
    hub: Hub = request.app["hub"]
    device_id = request.match_info["id"]
    filename = request.match_info["filename"]
    result = await hub.send_command(device_id, "delete_recording", {"filename": filename}, wait_reply=True)
    return web.json_response({"ok": True, "result": result})


async def api_device_snapshot(request: web.Request) -> web.Response:
    hub: Hub = request.app["hub"]
    device_id = request.match_info["id"]
    dev = hub.devices.get(device_id)
    if not dev or not dev.last_frame:
        raise web.HTTPNotFound(text="No frame available")
    return web.Response(body=dev.last_frame, content_type="image/jpeg")


async def api_qr_svg(request: web.Request) -> web.Response:
    import qrcode
    import qrcode.image.svg

    text = request.query.get("text", "")
    if not text:
        ips = get_lan_ips()
        hub: Hub = request.app["hub"]
        text = f"http://{ips[0]}:{hub.http_port}/cam"

    img = qrcode.make(text, image_factory=qrcode.image.svg.SvgPathImage, box_size=8, border=2)
    buf = io.BytesIO()
    img.save(buf)
    return web.Response(body=buf.getvalue(), content_type="image/svg+xml")


async def api_events(request: web.Request) -> web.Response:
    hub: Hub = request.app["hub"]
    return web.json_response({"events": hub.ai_events})


async def api_event_image(request: web.Request) -> web.Response:
    filename = request.match_info["filename"]
    if ".." in filename or "/" in filename or "\\" in filename:
        raise web.HTTPBadRequest(text="Invalid filename")
    path = EVENTS_DIR / filename
    if not path.exists():
        raise web.HTTPNotFound(text="Event snapshot not found")
    return web.FileResponse(path)


async def api_events_clear(request: web.Request) -> web.Response:
    hub: Hub = request.app["hub"]
    hub.ai_events.clear()
    for f in EVENTS_DIR.glob("*.jpg"):
        f.unlink(missing_ok=True)
    await hub.broadcast_admin({"type": "events_cleared"})
    return web.json_response({"ok": True})


def _read_apk_version() -> tuple[int, str]:
    import re
    code, name = 1, "1.0.0"
    if GRADLE_FILE.exists():
        txt = GRADLE_FILE.read_text(encoding="utf-8", errors="ignore")
        m_code = re.search(r"versionCode\s*=\s*(\d+)", txt)
        m_name = re.search(r'versionName\s*=\s*"([^"]+)"', txt)
        if m_code:
            code = int(m_code.group(1))
        if m_name:
            name = m_name.group(1)
    return code, name


def _resolve_apk_path() -> Optional[Path]:
    if APK_PATH.exists():
        return APK_PATH
    if LEGACY_APK_PATH.exists():
        return LEGACY_APK_PATH
    return None


async def api_apk_version(request: web.Request) -> web.Response:
    apk = _resolve_apk_path()
    if not apk:
        return web.json_response({"available": False})
    code, name = _read_apk_version()
    stat = apk.stat()
    sha = hashlib.sha256(apk.read_bytes()).hexdigest()[:16]
    return web.json_response({
        "available": True,
        "versionCode": code,
        "versionName": name,
        "size": stat.st_size,
        "sha256": sha,
        "url": f"/api/apk/{apk.name}",
    })


async def api_apk_download(request: web.Request) -> web.StreamResponse:
    apk = _resolve_apk_path()
    if not apk:
        raise web.HTTPNotFound(text="APK not found on server")
    return web.FileResponse(
        apk,
        headers={
            "Content-Type": "application/vnd.android.package-archive",
            "Content-Disposition": f'attachment; filename="{apk.name}"',
        },
    )


async def serve_favicon(request: web.Request) -> web.Response:
    svg = (
        '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64">'
        '<rect width="64" height="64" rx="14" fill="#0B0E14"/>'
        '<circle cx="32" cy="32" r="18" fill="none" stroke="#3B82F6" stroke-width="4"/>'
        '<circle cx="32" cy="32" r="8" fill="#22C55E"/></svg>'
    )
    return web.Response(text=svg, content_type="image/svg+xml")


async def serve_admin(request: web.Request) -> web.FileResponse:
    return web.FileResponse(STATIC_DIR / "admin.html")


async def serve_cam(request: web.Request) -> web.FileResponse:
    return web.FileResponse(STATIC_DIR / "cam.html")


def _make_login_html(error: str = "") -> str:
    err_html = f'<div style="color:#fca5a5;font-size:12.5px;margin-bottom:10px">{error}</div>' if error else ""
    return f"""<!DOCTYPE html>
<html lang="en"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>MCTV Pro — Login</title>
<style>
body{{margin:0;height:100vh;display:grid;place-items:center;background:#070a0f;color:#eef3fb;font-family:Inter,system-ui,sans-serif}}
.card{{width:min(380px,92vw);background:#0e131d;border:1px solid #232f46;border-radius:14px;padding:24px;text-align:center}}
h2{{margin:0 0 8px;font-size:19px}} p{{margin:0 0 16px;color:#8b9bb4;font-size:13px;line-height:1.45}}
input{{width:100%;box-sizing:border-box;padding:11px 12px;border-radius:9px;border:1px solid #232f46;background:#151c2b;color:#eef3fb;font-size:14px;margin-bottom:12px}}
button{{width:100%;padding:11px;border-radius:9px;border:none;background:#3b82f6;color:#fff;font-weight:600;font-size:14px;cursor:pointer}}
</style></head><body>
<div class="card">
<h2>MCTV Pro Login</h2>
<p>Scan the <strong>Admin Login QR</strong> from your server console/hub, or enter your Access Token below.</p>
{err_html}
<form method="GET" action="/login">
<input name="token" type="password" placeholder="Access Token" required autofocus />
<button type="submit">Unlock Admin Panel</button>
</form>
</div></body></html>"""


async def handle_login(request: web.Request) -> web.Response:
    hub: Hub = request.app["hub"]
    token = (request.query.get("token") or "").strip()
    if token and token == hub.admin_pass:
        resp = web.HTTPFound("/")
        resp.set_cookie("mctv_session", hub.admin_pass, httponly=True, samesite="Lax", max_age=30 * 86400)
        raise resp
    return web.Response(text=_make_login_html("Invalid access token" if token else ""), content_type="text/html", status=401 if token else 200)


@web.middleware
async def admin_auth_middleware(request: web.Request, handler):
    hub: Hub = request.app["hub"]
    admin_pass = hub.admin_pass.strip()
    if not admin_pass:
        return await handler(request)

    path = request.path
    if path.startswith("/ws/device") or path.startswith("/api/apk/") or path in ("/favicon.ico", "/login"):
        return await handler(request)
    if path == "/cam" and hub.pairing_key and request.query.get("key") == hub.pairing_key:
        return await handler(request)

    if request.cookies.get("mctv_session") == admin_pass:
        return await handler(request)

    import base64
    auth = request.headers.get("Authorization", "")
    if auth.startswith("Basic "):
        try:
            decoded = base64.b64decode(auth[6:]).decode("utf-8")
            _, pwd = decoded.split(":", 1)
            if pwd == admin_pass:
                return await handler(request)
        except Exception:
            pass

    if path.startswith("/api/") or path.startswith("/ws/"):
        return web.Response(status=401, text="Unauthorized")
    return web.Response(text=_make_login_html(), content_type="text/html", status=401)


def create_app(http_port: int) -> web.Application:
    admin_pass, pairing_key = load_or_create_auth()
    app = web.Application(middlewares=[admin_auth_middleware])
    hub = Hub(http_port, admin_pass=admin_pass, pairing_key=pairing_key)
    app["hub"] = hub

    app.router.add_get("/", serve_admin)
    app.router.add_get("/login", handle_login)
    app.router.add_get("/cam", serve_cam)
    app.router.add_get("/favicon.ico", serve_favicon)
    app.router.add_get("/ws/device", handle_ws_device)
    app.router.add_get("/ws/admin", handle_ws_admin)

    app.router.add_get("/api/info", api_info)
    app.router.add_get("/api/qr.svg", api_qr_svg)
    app.router.add_get("/api/devices", api_devices)
    app.router.add_delete("/api/devices/{id}", api_device_delete)
    app.router.add_post("/api/devices/{id}/command", api_device_command)
    app.router.add_get("/api/devices/{id}/recordings", api_device_recordings)
    app.router.add_get("/api/devices/{id}/recordings/{filename}", api_device_recording_stream)
    app.router.add_delete("/api/devices/{id}/recordings/{filename}", api_device_recording_delete)
    app.router.add_get("/api/devices/{id}/snapshot.jpg", api_device_snapshot)
    app.router.add_get("/api/events", api_events)
    app.router.add_get("/api/events/{filename}", api_event_image)
    app.router.add_delete("/api/events", api_events_clear)
    app.router.add_get("/api/apk/version", api_apk_version)
    app.router.add_get("/api/apk/MCTV.apk", api_apk_download)
    app.router.add_get("/api/apk/MCTV-Camera.apk", api_apk_download)

    if STATIC_DIR.exists():
        app.router.add_static("/static", STATIC_DIR)

    async def on_startup(app: web.Application) -> None:
        loop = asyncio.get_running_loop()
        try:
            transport, _ = await loop.create_datagram_endpoint(
                lambda: UdpDiscoveryProtocol(http_port),
                local_addr=("0.0.0.0", DISCOVERY_PORT),
                allow_broadcast=True,
            )
            app["udp_transport"] = transport
            log.info("UDP LAN Discovery listening on 0.0.0.0:%d", DISCOVERY_PORT)
        except OSError as e:
            log.warning("Could not bind UDP discovery port %d: %s", DISCOVERY_PORT, e)

    async def on_cleanup(app: web.Application) -> None:
        transport = app.get("udp_transport")
        if transport:
            transport.close()

    app.on_startup.append(on_startup)
    app.on_cleanup.append(on_cleanup)
    return app


def main() -> None:
    parser = argparse.ArgumentParser(description="MCTV Mobile CCTV LAN Server")
    parser.add_argument("--host", default="0.0.0.0", help="Bind host (default: 0.0.0.0)")
    parser.add_argument("--port", type=int, default=int(os.environ.get("PORT", 8080)), help="HTTP/WS port (default: 8080)")
    parser.add_argument("--open", action="store_true", help="Open Admin Panel in default browser on startup")
    args = parser.parse_args()

    ips = get_lan_ips()
    admin_pass, pairing_key = load_or_create_auth()
    print("=" * 60)
    print("  MCTV Pro - Password-Protected Surveillance Server")
    print("=" * 60)
    for ip in ips:
        print(f"  Admin QR URL: http://{ip}:{args.port}/login?token={admin_pass}")
    print(f"  Access Token: {admin_pass}")
    print(f"  Pairing Key : {pairing_key}")
    print(f"  UDP Auto-Discovery Port: {DISCOVERY_PORT}")
    print("=" * 60)
    try:
        import qrcode
        qr = qrcode.QRCode(border=1)
        qr.add_data(f"http://{ips[0]}:{args.port}/login?token={admin_pass}")
        qr.print_ascii(invert=True)
    except Exception:
        pass

    app = create_app(args.port)
    if args.open:
        import threading
        import webbrowser
        login_url = f"http://{ips[0]}:{args.port}/login?token={admin_pass}"
        threading.Timer(1.2, lambda: webbrowser.open(login_url)).start()
    web.run_app(app, host=args.host, port=args.port, print=None)


if __name__ == "__main__":
    main()
