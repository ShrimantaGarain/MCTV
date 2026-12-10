# MCTV Pro — Mobile Surveillance & NVR Suite

Turn any Android phone into a **CCTV Camera**, **Hub Server**, and **Admin Panel** — or run the Python NVR Command Center on a PC/Linux server.

## Core Architecture
1. **Unified Android App (`mobile-apk/` → `MCTV.apk` v2.0.0)**
   - **Camera Tab:** Live CameraX video streaming (`480p / 720p / 1080p`), MP4 capture directly to phone storage (custom folder picker, Gallery `Movies/MCTV`, or App Folder) with 3-day automatic loop retention, QR pairing, UDP LAN discovery, and in-app OTA updates.
   - **Admin Tab:** Built-in responsive NVR Command Center (`WebView`) for live monitoring, remote recording, torch/lens controls, AI event review, and phone-storage MP4 playback/downloads.
   - **Hub Server Tab:** Embedded Ktor HTTP + WebSocket server (`port 8080`) + UDP Auto-Discovery (`port 8081`) + Motion AI auto-capture + peer-to-peer OTA APK hosting so you can run everything on a phone with no PC required.
2. **Python Command Server (`server/app.py`)**
   - Full `aiohttp` WebSocket hub + YOLOv5n ONNX + MediaPipe Hand & Everyday Object detection (`server/ai_detector.py`).
   - Responsive Admin Panel (`/`) for phones, tablets, and desktops + Mobile Web Camera (`/cam`).

## Quick Start

### Option A: Phone-Only (Hub + Cameras on Phones)
1. Install `MCTV.apk` on your phones (and allow "Install unknown apps" once for future OTA updates).
2. On the Hub phone, open **Hub Server** → **Start Hub Server** (and tap **Use This Phone Cam** to also use that same phone as a camera).
3. On other phones on the same Wi-Fi, tap **QR** or **Find** in the **Camera** tab to connect.
4. Open the **Admin Panel** tab in the app or visit `http://<HUB_IP>:8080/` from any browser.

### Option B: PC Server (Full YOLOv5n + MediaPipe AI)
```powershell
pip install -r requirements.txt
python server/app.py --port 8080
```
Or run `start_server.bat`. Set `MCTV_ADMIN_PASS` to protect the Admin Panel with a login prompt.
