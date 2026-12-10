# How to Use MCTV Pro

## 1. Install the App
Install **[MCTV.apk](MCTV.apk)** on all Android phones you want to use (allow "Install unknown apps" once if prompted so future Wi-Fi OTA updates work automatically).

---

## 2. Choose Your Setup (Same Wi-Fi)

### Option A: Phone-Only (No PC Needed)
1. **On your Hub phone:**
   - Open **MCTV Pro** → **Hub Server** tab → (optional) enter an Admin Password → tap **Start Hub Server**.
   - *(Optional)* Tap **Use This Phone Cam** if you also want this same phone to act as a camera.
2. **On other camera phones:**
   - Open **MCTV Pro** → **Camera** tab → tap **QR** (scan the QR code on the Hub phone) or tap **Find** → **Connect**.
3. **To view all cameras:**
   - Open the **Admin Panel** tab inside **MCTV Pro**, or open `http://<HUB_PHONE_IP>:8080/` in any phone/tablet/PC browser.

### Option B: PC Server (Full YOLOv5n + MediaPipe AI)
1. Double-click **`start_server.bat`** on your PC.
2. Open the printed `http://<PC_IP>:8080/` URL in your browser and click **+ Connect**.
3. On each phone, open **MCTV Pro** → **Camera** tab → tap **QR** or **Find** → **Connect**.

---

## 3. Daily Controls
- **Record to Phone:** Tap **● Record** (or **● Record** in Admin Panel) to save MP4 clips onto that phone's storage (10-min segments, auto-deletes after 3 days or if free space < 1.5 GB).
- **AI Auto-Capture:** Toggle **🤖 AI** ON to detect movement/objects/hands and auto-record major events.
- **View Saved Clips:** Tap **📁 Vault** in the Admin Panel to play, download, or delete clips from any phone.
- **Settings (`⚙`):** Change save folder (**Pick Any Folder**), video quality (**480p / 720p / 1080p**), chunk duration, or screen orientation (**Auto / Landscape / Portrait**).
- **OTA Updates:** Tap **Update** in the top bar whenever a newer version is hosted on your Hub/PC server.
