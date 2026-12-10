# MCTV Pro — Mobile Surveillance & NVR Suite

Turn any Android phone into a **CCTV Camera**, **Hub Server**, and **Admin Panel** on a common Wi-Fi network — or run the full **Python Command Server** on a PC/Linux machine with **YOLOv5n + MediaPipe AI** object and hand detection.

---

## Key Features

### Unified 3-in-1 Android App (`MCTV.apk` — v2.4.0)
- **Camera Mode:**
  - Live CameraX streaming & MP4 video capture saved **directly onto the phone's own storage**.
  - **Custom Save Location:** Choose between **Pick Any Folder (Browse...)**, **Phone Gallery (`Movies/MCTV`)**, **App Folder**, or **SD Card**.
  - **3-Day Loop Retention:** Low-bitrate (`480p / 400 kbps`) segmented recording (configurable `1m / 5m / 10m / 30m` chunks) automatically deletes clips older than 3 days or when free storage drops below `1.5 GB`.
  - **Quality & Orientation Controls:** Switch between `480p`, `720p`, and `1080p`, flip front/back lens, toggle flashlight, and lock `Auto / Landscape / Portrait`.
  - **Thermal Protection:** Monitors battery temperature (`°C`), sounds an overheat alarm at `≥ 45°C`, **shuts off the camera completely at `≥ 90°C`** to prevent heat damage, and **auto-resumes at `≤ 75°C`**.
- **Admin Panel Mode:**
  - Built-in responsive NVR Command Center (`WebView`) with inline `<video>` playback, clip downloads, QR login, and 1-tap **Local** connection.
- **Hub Server Mode (Phone-Only Setup — No PC Needed):**
  - Embedded Ktor HTTP + WebSocket server (`port 8080`) + UDP LAN Auto-Discovery (`port 8081`) + WakeLock & Wi-Fi Lock.
  - Displays scannable **Camera Pair QR** and **Admin Login QR** codes directly on the Hub phone's screen.
  - Supports **Use This Phone Cam** to run Hub Server + Camera on the exact same phone (`127.0.0.1:8080`).
  - **Peer-to-Peer OTA Updates:** Serves `MCTV.apk` over Wi-Fi so other phones can update in-app without manual file transfers.

### Responsive Web Admin Panel & Python Command Server (`server/app.py`)
- **Multi-Device Responsive UI:** Adapts cleanly across **Desktops**, **Tablets**, and **Phones** with a slide-out camera drawer, `Auto / 1×1 / 2×2 / 3×3` grid, fullscreen view, `0° / 90° / 180° / 270°` rotation, `16:9 / 9:16` aspect toggle, and `Fit / Fill`.
- **AI Object, Hand & Movement Detection (`server/ai_detector.py`):**
  - Combines **YOLOv5n ONNX**, **MediaPipe HandLandmarker**, **MediaPipe EfficientNet (1,000 everyday classes)**, and frame-difference motion detection.
  - Auto-records major instances onto the phone's storage and logs snapshots in the **🤖 Events** lightbox.
- **Phone Storage Vault:** Browse, stream/seek (`206 Partial Content`), download, or delete MP4 clips stored on any connected phone over WebSocket.
- **QR Token Login & Pairing Key Security:**
  - Admin Panel is protected by session-cookie authentication (`/login?token=...` via QR scan or access token) — no open unauthenticated access.
  - Camera connections require a matching **Pairing Key** (embedded automatically in the Camera Pair QR code).
- **Overheat Alarm:** Displays live phone temperature (`°C`) next to battery `%` and plays a Web Audio warning tone (with a **🔔 Alarm / 🔇 Muted** toggle) when any phone overheats.

---

## Quick Start

### Option 1: Phone-Only Setup (No PC Required)
1. Install **`MCTV.apk`** on your Android phones (allow *"Install unknown apps"* once for future Wi-Fi OTA updates).
2. On your **Hub phone**, open **MCTV Pro → Hub Server** → tap **Start Hub Server**.
   - *(Optional)* Tap **Use This Phone Cam** if you also want the Hub phone to record video.
3. On your **Camera phones** (same Wi-Fi), open **MCTV Pro → Camera** → tap **QR** and scan the **Camera Pair QR** on the Hub phone *(or tap **Find** → **Connect**)*.
4. Open the **Admin Panel** tab in **MCTV Pro**, or open `http://<HUB_IP>:8080/` in any browser and scan the **Admin Login QR** (or enter the Access Token).

### Option 2: PC Server Setup (Full YOLOv5n + MediaPipe AI)
1. **Install Python dependencies:**
   ```powershell
   pip install -r requirements.txt
   ```
2. **Start the server:**
   ```powershell
   python server/app.py --port 8080
   ```
   *(Or double-click `start_server.bat` on Windows.)*
3. **Log in to the Admin Panel:**
   - Ctrl+Click the printed **Admin QR URL** (`http://<PC_IP>:8080/login?token=...`) or scan the terminal QR code from your phone.
   - *(Credentials are stored locally in `server/auth_config.json`, or override via `MCTV_ADMIN_PASS` and `MCTV_PAIR_KEY` environment variables.)*
4. **Connect Phones:**
   - Click **+ Connect** in the Admin Panel and scan the **MCTV Pro App** QR code from each phone's **Camera → QR** button.

---

## Building the APK from Source
```powershell
cd mobile-apk
gradle assembleDebug
```
Output APK: `mobile-apk/app/build/outputs/apk/debug/app-debug.apk`.
