package com.mctv.cctv

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.IBinder
import android.view.View
import android.webkit.HttpAuthHandler
import android.webkit.JsResult
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.mctv.cctv.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var cctvService: CctvService? = null
    private var serverService: ServerService? = null
    private var cctvBound = false
    private var serverBound = false
    private var adminLoadedOnce = false
    private var showAdminQrOnHub = false

    private val cctvConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as CctvService.LocalBinder).getService()
            cctvService = svc
            cctvBound = true
            svc.attachPreview(binding.previewView)
            svc.onStateChanged = { runOnUiThread { refreshUi() } }
            refreshUi()
            handleDeepLink(intent)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            cctvBound = false
            cctvService = null
        }
    }

    private val serverConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as ServerService.LocalBinder).getService()
            serverService = svc
            serverBound = true
            svc.onStateChanged = { runOnUiThread { refreshUi() } }
            refreshUi()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serverBound = false
            serverService = null
        }
    }

    private val qrLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == RESULT_OK) {
            val raw = res.data?.getStringExtra("qr_text") ?: return@registerForActivityResult
            applyScannedQr(raw)
        }
    }

    private val adminQrLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == RESULT_OK) {
            val raw = res.data?.getStringExtra("qr_text")?.trim() ?: return@registerForActivityResult
            if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) {
                binding.adminUrlInput.setText(raw)
                getSharedPreferences("mctv", Context.MODE_PRIVATE).edit().putString("admin_url", raw).apply()
                binding.adminWebView.loadUrl(raw)
                adminLoadedOnce = true
            } else {
                Toast.makeText(this, "Scan the Admin Login QR code", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            try {
                contentResolver.takePersistableUriPermission(uri, flags)
            } catch (_: Exception) {
            }
            getSharedPreferences("mctv", Context.MODE_PRIVATE).edit()
                .putString("save_mode", "custom_tree")
                .putString("save_tree_uri", uri.toString())
                .apply()
            cctvService?.reloadSettings()
            refreshUi()
            Toast.makeText(this, "Save folder: ${cctvService?.getSaveLocationLabel()}", Toast.LENGTH_LONG).show()
        }
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results[Manifest.permission.CAMERA] == true) {
            startAndBindServices()
        } else {
            Toast.makeText(this, "Camera permission needed for Camera mode", Toast.LENGTH_LONG).show()
            bindServerServiceOnly()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val prefs = getSharedPreferences("mctv", Context.MODE_PRIVATE)
        applySavedOrientation(prefs.getString("orientation", "auto") ?: "auto")
        binding.serverInput.setText(prefs.getString("server", ""))
        binding.deviceNameInput.setText(prefs.getString("name", Build.MODEL ?: "Android-CCTV"))
        binding.pairingKeyInput.setText(prefs.getString("pairing_key", ""))
        if (prefs.getString("hub_password", "").isNullOrBlank()) {
            prefs.edit().putString("hub_password", java.util.UUID.randomUUID().toString().replace("-", "").take(8)).apply()
        }
        if (prefs.getString("hub_pair_key", "").isNullOrBlank()) {
            prefs.edit().putString("hub_pair_key", java.util.UUID.randomUUID().toString().replace("-", "").take(8)).apply()
        }
        binding.hubPasswordInput.setText(prefs.getString("hub_password", ""))
        binding.adminUrlInput.setText(prefs.getString("admin_url", "http://127.0.0.1:8080/"))

        setupBottomNav()
        setupCameraControls(prefs)
        setupAdminWebView(prefs)
        setupServerControls(prefs)
        requestPermissionsAndStart()
    }

    private fun setupBottomNav() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            binding.cameraTab.visibility = if (item.itemId == R.id.nav_camera) View.VISIBLE else View.GONE
            binding.adminTab.visibility = if (item.itemId == R.id.nav_admin) View.VISIBLE else View.GONE
            binding.serverTab.visibility = if (item.itemId == R.id.nav_server) View.VISIBLE else View.GONE
            if (item.itemId == R.id.nav_admin && !adminLoadedOnce) {
                loadAdminUrl()
            }
            true
        }
    }

    private fun setupCameraControls(prefs: android.content.SharedPreferences) {
        binding.discoverBtn.setOnClickListener {
            binding.discoverBtn.isEnabled = false
            binding.discoverBtn.text = "..."
            lifecycleScope.launch {
                val found = LanDiscovery.discover()
                binding.discoverBtn.isEnabled = true
                binding.discoverBtn.text = "Find"
                if (found != null) {
                    val addr = "${found.host}:${found.port}"
                    binding.serverInput.setText(addr)
                    binding.adminUrlInput.setText("http://$addr/")
                    Toast.makeText(this@MainActivity, "Found ${found.hostname}", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@MainActivity, "No server found on Wi-Fi", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.scanQrBtn.setOnClickListener {
            qrLauncher.launch(Intent(this, QrScanActivity::class.java))
        }

        binding.updateBtn.setOnClickListener {
            val addr = binding.serverInput.text.toString().trim().ifEmpty {
                if (serverService?.isRunning == true) "127.0.0.1:8080" else ""
            }
            if (addr.isEmpty()) {
                Toast.makeText(this, "Enter Server address or tap Find first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            checkOtaUpdate(addr, manual = true)
        }

        binding.connectBtn.setOnClickListener {
            if (cctvService?.isConnected == true) {
                cctvService?.disconnect()
                return@setOnClickListener
            }
            val addr = binding.serverInput.text.toString().trim()
            val name = binding.deviceNameInput.text.toString().trim()
            val key = binding.pairingKeyInput.text.toString().trim()
            if (addr.isEmpty()) {
                Toast.makeText(this, "Enter Server IP, tap Find, or Scan QR", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.edit().putString("server", addr).putString("name", name).putString("pairing_key", key).apply()
            cctvService?.connect(addr, name, key)
            checkOtaUpdate(addr, manual = false)
        }

        binding.recordBtn.setOnClickListener { cctvService?.toggleRecording() }
        binding.switchBtn.setOnClickListener { cctvService?.switchCamera() }
        binding.torchBtn.setOnClickListener { cctvService?.toggleTorch() }
        binding.aiBtn.setOnClickListener { cctvService?.toggleSmartDetect() }
        binding.settingsBtn.setOnClickListener { openSettingsDialog() }

        mapOf(
            binding.fpsBtn5 to 5,
            binding.fpsBtn10 to 10,
            binding.fpsBtn15 to 15,
            binding.fpsBtn24 to 24,
            binding.fpsBtn30 to 30
        ).forEach { (btn, fpsVal) ->
            btn.setOnClickListener {
                cctvService?.setTargetFps(fpsVal)
                Toast.makeText(this, "FPS set to $fpsVal", Toast.LENGTH_SHORT).show()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupAdminWebView(prefs: android.content.SharedPreferences) {
        val wv = binding.adminWebView
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        wv.webViewClient = object : WebViewClient() {
            override fun onReceivedHttpAuthRequest(
                view: WebView?,
                handler: HttpAuthHandler?,
                host: String?,
                realm: String?
            ) {
                val input = EditText(this@MainActivity).apply {
                    hint = "Admin Password"
                    inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                val box = LinearLayout(this@MainActivity).apply {
                    setPadding(48, 20, 48, 0)
                    addView(input)
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Admin Login ($host)")
                    .setView(box)
                    .setPositiveButton("Sign In") { _, _ ->
                        handler?.proceed("admin", input.text.toString())
                    }
                    .setNegativeButton("Cancel") { _, _ -> handler?.cancel() }
                    .show()
            }
        }
        wv.webChromeClient = object : WebChromeClient() {
            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message)
                    .setPositiveButton("OK") { _, _ -> result?.confirm() }
                    .setNegativeButton("Cancel") { _, _ -> result?.cancel() }
                    .show()
                return true
            }
        }
        wv.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            try {
                val req = DownloadManager.Request(Uri.parse(url)).apply {
                    setMimeType(mimetype)
                    addRequestHeader("User-Agent", userAgent)
                    val fileName = URLUtil.guessFileName(url, contentDisposition, mimetype)
                    setTitle(fileName)
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                }
                val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
                dm.enqueue(req)
                Toast.makeText(this, "Downloading to Downloads...", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            }
        }

        binding.adminGoBtn.setOnClickListener {
            loadAdminUrl()
        }
        binding.adminLocalBtn.setOnClickListener {
            val url = if (serverService?.isRunning == true) {
                "http://127.0.0.1:8080/login?token=${serverService?.adminPassword ?: ""}"
            } else {
                val addr = binding.serverInput.text.toString().trim()
                if (addr.isNotEmpty()) "${ServerUrl.normalize(addr).first}/" else "http://127.0.0.1:8080/"
            }
            binding.adminUrlInput.setText(url)
            prefs.edit().putString("admin_url", url).apply()
            loadAdminUrl()
        }

        binding.adminQrBtn.setOnClickListener {
            adminQrLauncher.launch(Intent(this, QrScanActivity::class.java))
        }
    }

    private fun loadAdminUrl() {
        var url = binding.adminUrlInput.text.toString().trim()
        if (url.isEmpty()) url = "http://127.0.0.1:8080/"
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
            url = "${ServerUrl.normalize(url).first}/"
        }
        getSharedPreferences("mctv", Context.MODE_PRIVATE).edit().putString("admin_url", url).apply()
        binding.adminUrlInput.setText(url)
        binding.adminWebView.loadUrl(url)
        adminLoadedOnce = true
    }

    private fun setupServerControls(prefs: android.content.SharedPreferences) {
        binding.hubToggleBtn.setOnClickListener {
            val svc = serverService ?: return@setOnClickListener
            if (svc.isRunning) {
                svc.stopServer()
            } else {
                val pwd = binding.hubPasswordInput.text.toString().trim().ifEmpty {
                    prefs.getString("hub_password", "") ?: ""
                }
                val pairKey = prefs.getString("hub_pair_key", "") ?: ""
                if (pwd.isEmpty()) {
                    Toast.makeText(this, "Admin password is required", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                prefs.edit().putString("hub_password", pwd).apply()
                svc.startServer(pwd, pairKey)
                binding.adminUrlInput.setText("http://127.0.0.1:8080/")
            }
            refreshUi()
        }

        binding.hubQrSwitchBtn.setOnClickListener {
            showAdminQrOnHub = !showAdminQrOnHub
            refreshUi()
        }

        binding.hubConnectLocalBtn.setOnClickListener {
            val pwd = binding.hubPasswordInput.text.toString().trim().ifEmpty {
                prefs.getString("hub_password", "") ?: ""
            }
            val pairKey = prefs.getString("hub_pair_key", "") ?: ""
            if (serverService?.isRunning != true) {
                if (pwd.isEmpty()) {
                    Toast.makeText(this, "Admin password is required", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                prefs.edit().putString("hub_password", pwd).apply()
                serverService?.startServer(pwd, pairKey)
            }
            val activeKey = serverService?.hub?.pairingKey?.ifEmpty { pairKey } ?: pairKey
            val addr = "127.0.0.1:8080"
            val name = binding.deviceNameInput.text.toString().trim()
            binding.serverInput.setText(addr)
            binding.pairingKeyInput.setText(activeKey)
            prefs.edit().putString("server", addr).putString("name", name).putString("pairing_key", activeKey).apply()
            cctvService?.connect(addr, name, activeKey)
            binding.bottomNav.selectedItemId = R.id.nav_camera
            refreshUi()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleDeepLink(intent)
    }

    private fun tintBtn(btn: MaterialButton, active: Boolean, activeColor: Int = 0xFF3B82F6.toInt(), idleColor: Int = 0xFF151C2B.toInt()) {
        btn.backgroundTintList = ColorStateList.valueOf(if (active) activeColor else idleColor)
    }

    private fun openSettingsDialog() {
        val prefs = getSharedPreferences("mctv", Context.MODE_PRIVATE)
        val sheet = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.dialog_settings, null)
        sheet.setContentView(view)

        val saveSummary = view.findViewById<android.widget.TextView>(R.id.setSaveSummary)
        val btnPub = view.findViewById<MaterialButton>(R.id.setSavePublic)
        val btnApp = view.findViewById<MaterialButton>(R.id.setSaveApp)
        val btnBrowse = view.findViewById<MaterialButton>(R.id.setSaveBrowse)

        val fpsBtns = mapOf(
            5 to view.findViewById<MaterialButton>(R.id.setFps5),
            10 to view.findViewById<MaterialButton>(R.id.setFps10),
            15 to view.findViewById<MaterialButton>(R.id.setFps15),
            24 to view.findViewById<MaterialButton>(R.id.setFps24),
            30 to view.findViewById<MaterialButton>(R.id.setFps30)
        )
        val qualBtns = mapOf(
            "low" to view.findViewById<MaterialButton>(R.id.setQualLow),
            "medium" to view.findViewById<MaterialButton>(R.id.setQualMed),
            "high" to view.findViewById<MaterialButton>(R.id.setQualHigh)
        )
        val chunkBtns = mapOf(
            1 to view.findViewById<MaterialButton>(R.id.setChunk1),
            5 to view.findViewById<MaterialButton>(R.id.setChunk5),
            10 to view.findViewById<MaterialButton>(R.id.setChunk10),
            30 to view.findViewById<MaterialButton>(R.id.setChunk30)
        )
        val oriBtns = mapOf(
            "auto" to view.findViewById<MaterialButton>(R.id.setOriAuto),
            "landscape" to view.findViewById<MaterialButton>(R.id.setOriLand),
            "portrait" to view.findViewById<MaterialButton>(R.id.setOriPort)
        )

        fun refreshSheet() {
            val mode = prefs.getString("save_mode", "public_movies") ?: "public_movies"
            saveSummary.text = cctvService?.getSaveLocationLabel() ?: "Internal/Movies/MCTV"
            tintBtn(btnPub, mode == "public_movies")
            tintBtn(btnApp, mode == "app_private")
            tintBtn(btnBrowse, mode == "custom_tree")

            val curFps = cctvService?.targetFps ?: prefs.getInt("target_fps", 15)
            fpsBtns.forEach { (f, b) -> tintBtn(b, f == curFps) }

            val curQ = cctvService?.qualityMode ?: (prefs.getString("quality", "low") ?: "low")
            qualBtns.forEach { (q, b) -> tintBtn(b, q == curQ) }

            val curChunk = prefs.getInt("chunk_minutes", 10)
            chunkBtns.forEach { (m, b) -> tintBtn(b, m == curChunk) }

            val curOri = prefs.getString("orientation", "auto") ?: "auto"
            oriBtns.forEach { (o, b) -> tintBtn(b, o == curOri) }
        }

        btnPub.setOnClickListener {
            prefs.edit().putString("save_mode", "public_movies").apply()
            cctvService?.reloadSettings()
            refreshSheet()
            refreshUi()
        }
        btnApp.setOnClickListener {
            prefs.edit().putString("save_mode", "app_private").apply()
            cctvService?.reloadSettings()
            refreshSheet()
            refreshUi()
        }
        btnBrowse.setOnClickListener {
            sheet.dismiss()
            folderPickerLauncher.launch(null)
        }

        fpsBtns.forEach { (f, b) ->
            b.setOnClickListener {
                cctvService?.setTargetFps(f)
                refreshSheet()
            }
        }
        qualBtns.forEach { (q, b) ->
            b.setOnClickListener {
                cctvService?.setQuality(q)
                refreshSheet()
            }
        }
        chunkBtns.forEach { (m, b) ->
            b.setOnClickListener {
                prefs.edit().putInt("chunk_minutes", m).apply()
                cctvService?.reloadSettings()
                refreshSheet()
                refreshUi()
            }
        }
        oriBtns.forEach { (o, b) ->
            b.setOnClickListener {
                prefs.edit().putString("orientation", o).apply()
                applySavedOrientation(o)
                refreshSheet()
            }
        }

        refreshSheet()
        sheet.show()
    }

    private fun applySavedOrientation(mode: String) {
        requestedOrientation = when (mode) {
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    private fun applyScannedQr(raw: String) {
        val uri = Uri.parse(raw.trim())
        val host = uri.getQueryParameter("host") ?: uri.host
        val scheme = uri.getQueryParameter("scheme")
        val key = uri.getQueryParameter("key") ?: ""
        val portParam = uri.getQueryParameter("port")?.toIntOrNull()
        val port = portParam ?: if (uri.port > 0) uri.port else -1
        if (!host.isNullOrBlank()) {
            val addr = when {
                scheme == "https" -> "https://$host" + if (port > 0 && port != 443) ":$port" else ""
                port > 0 -> "$host:$port"
                else -> host
            }
            binding.serverInput.setText(addr)
            if (key.isNotEmpty()) binding.pairingKeyInput.setText(key)
            binding.adminUrlInput.setText("${ServerUrl.normalize(addr).first}/")
            val name = binding.deviceNameInput.text.toString().trim()
            getSharedPreferences("mctv", Context.MODE_PRIVATE).edit()
                .putString("server", addr)
                .putString("name", name)
                .putString("pairing_key", key)
                .apply()
            cctvService?.connect(addr, name, key)
            checkOtaUpdate(addr, manual = false)
        } else {
            Toast.makeText(this, "Unrecognized QR: $raw", Toast.LENGTH_SHORT).show()
        }
    }

    private fun checkOtaUpdate(addr: String, manual: Boolean) {
        lifecycleScope.launch {
            val info = AppUpdater.checkForUpdate(addr)
            if (info == null) {
                if (manual) Toast.makeText(this@MainActivity, "Could not reach server for updates", Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (info.versionCode > BuildConfig.VERSION_CODE) {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("App Update Available (v${info.versionName})")
                    .setMessage("A newer MCTV Pro APK is ready on your server. Download and install now?")
                    .setPositiveButton("Update") { _, _ ->
                        Toast.makeText(this@MainActivity, "Downloading update...", Toast.LENGTH_SHORT).show()
                        lifecycleScope.launch {
                            val ok = AppUpdater.downloadAndInstall(this@MainActivity, addr, info.url)
                            if (!ok) Toast.makeText(this@MainActivity, "Update download failed", Toast.LENGTH_SHORT).show()
                        }
                    }
                    .setNegativeButton("Later", null)
                    .show()
            } else if (manual) {
                Toast.makeText(this@MainActivity, "Already on latest version (v${BuildConfig.VERSION_NAME})", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun handleDeepLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "mctv" && data.host == "connect") {
            applyScannedQr(data.toString())
        }
    }

    private fun requestPermissionsAndStart() {
        val needed = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startAndBindServices()
        } else {
            permLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startAndBindServices() {
        val camIntent = Intent(this, CctvService::class.java)
        ContextCompat.startForegroundService(this, camIntent)
        bindService(camIntent, cctvConn, Context.BIND_AUTO_CREATE)
        bindServerServiceOnly()
    }

    private fun bindServerServiceOnly() {
        val srvIntent = Intent(this, ServerService::class.java)
        ContextCompat.startForegroundService(this, srvIntent)
        bindService(srvIntent, serverConn, Context.BIND_AUTO_CREATE)
    }

    private fun renderQrBitmap(text: String): Bitmap? {
        return try {
            val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 360, 360)
            val bmp = Bitmap.createBitmap(m.width, m.height, Bitmap.Config.RGB_565)
            for (x in 0 until m.width) {
                for (y in 0 until m.height) {
                    bmp.setPixel(x, y, if (m.get(x, y)) Color.BLACK else Color.WHITE)
                }
            }
            bmp
        } catch (_: Exception) {
            null
        }
    }

    private fun refreshUi() {
        val cam = cctvService
        val srv = serverService

        if (cam != null) {
            binding.connectBtn.text = if (cam.isConnected) "Disconnect" else "Connect"
            tintBtn(binding.connectBtn, cam.isConnected, 0xFFEF4444.toInt(), 0xFF3B82F6.toInt())
            binding.recordBtn.text = if (cam.isRecording) "■ Stop Rec" else "● Record"
            tintBtn(binding.recordBtn, cam.isRecording, 0xFFEF4444.toInt(), 0xFF2563EB.toInt())
            binding.switchBtn.text = if (cam.useBackCamera) "Flip (Back)" else "Flip (Front)"
            binding.torchBtn.text = if (cam.torchOn) "Torch: ON" else "Torch: OFF"
            tintBtn(binding.torchBtn, cam.torchOn, 0xFFF59E0B.toInt(), 0xFF151C2B.toInt())
            binding.aiBtn.text = if (cam.smartDetect) "AI Detect: ON" else "AI Detect: OFF"
            tintBtn(binding.aiBtn, cam.smartDetect, 0xFF10B981.toInt(), 0xFF151C2B.toInt())

            binding.liveFpsBadge.text = "${cam.actualFps}/${cam.targetFps} FPS"
            mapOf(
                binding.fpsBtn5 to 5,
                binding.fpsBtn10 to 10,
                binding.fpsBtn15 to 15,
                binding.fpsBtn24 to 24,
                binding.fpsBtn30 to 30
            ).forEach { (btn, fpsVal) ->
                tintBtn(btn, cam.targetFps == fpsVal)
            }

            if (cam.thermalPaused) {
                binding.aiOverlayText.visibility = View.VISIBLE
                binding.aiOverlayText.text = "🛑 THERMAL SHUTDOWN (≥90°C) — Camera OFF"
                binding.aiOverlayText.setTextColor(0xFFFCA5A5.toInt())
            } else if (!cam.isConnected) {
                binding.aiOverlayText.visibility = View.VISIBLE
                binding.aiOverlayText.text = "🔋 Camera OFF (Standby) — Connect to start"
                binding.aiOverlayText.setTextColor(0xFF93C5FD.toInt())
            } else if (cam.smartDetect) {
                binding.aiOverlayText.visibility = View.VISIBLE
                if (cam.lastAiSummary.isNotEmpty()) {
                    binding.aiOverlayText.text = "Detected: ${cam.lastAiSummary}"
                    binding.aiOverlayText.setTextColor(0xFFFCA5A5.toInt())
                } else {
                    binding.aiOverlayText.text = if (cam.isRecording) "AI: Recording..." else "AI: Monitoring..."
                    binding.aiOverlayText.setTextColor(0xFF6EE7B7.toInt())
                }
            } else {
                binding.aiOverlayText.visibility = View.GONE
            }

            val (free, total) = cam.getStorageStats()
            val freeGb = String.format("%.2f GB", free / (1024.0 * 1024.0 * 1024.0))
            val totalGb = String.format("%.2f GB", total / (1024.0 * 1024.0 * 1024.0))
            binding.storageInfoText.text = "Free: $freeGb / $totalGb • ${cam.getSaveLocationLabel()}"
        }

        val camConnected = cam?.isConnected == true
        val hubRunning = srv?.isRunning == true
        binding.statusBadge.text = when {
            hubRunning && camConnected -> "Hub + Cam"
            hubRunning -> "Hub Live"
            camConnected -> "Cam Live"
            else -> "Offline"
        }
        binding.statusBadge.setTextColor(if (hubRunning || camConnected) 0xFF86EFAC.toInt() else 0xFF8B9BB4.toInt())

        if (srv != null) {
            binding.hubToggleBtn.text = if (hubRunning) "Stop Hub Server" else "Start Hub Server"
            tintBtn(binding.hubToggleBtn, hubRunning, 0xFFEF4444.toInt(), 0xFF3B82F6.toInt())
            val onlineCount = srv.hub.devices.values.count { it.online }
            binding.hubCamerasText.text = "Connected Cameras: $onlineCount"

            if (hubRunning) {
                val ips = srv.hub.getLanIps()
                binding.hubUrlText.text = ips.joinToString("\n") { "http://$it:8080/" }
                val qrUri = if (showAdminQrOnHub) {
                    "http://${ips.first()}:8080/login?token=${srv.adminPassword}"
                } else {
                    "mctv://connect?host=${ips.first()}&port=8080&key=${srv.hub.pairingKey}"
                }
                val bmp = renderQrBitmap(qrUri)
                if (bmp != null) {
                    binding.hubQrImage.setImageBitmap(bmp)
                    binding.hubQrImage.visibility = View.VISIBLE
                    binding.hubQrSwitchBtn.visibility = View.VISIBLE
                    binding.hubQrSwitchBtn.text = if (showAdminQrOnHub) {
                        "Showing: Admin Login QR (Tap for Camera QR)"
                    } else {
                        "Showing: Camera Pair QR (Tap for Admin Login QR)"
                    }
                    binding.hubQrHint.text = "Access Token: ${srv.adminPassword}  •  Pairing Key: ${srv.hub.pairingKey}"
                    binding.hubQrHint.visibility = View.VISIBLE
                }
            } else {
                binding.hubUrlText.text = "Stopped"
                binding.hubQrImage.visibility = View.GONE
                binding.hubQrSwitchBtn.visibility = View.GONE
                binding.hubQrHint.visibility = View.GONE
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (cctvBound) {
            unbindService(cctvConn)
            cctvBound = false
        }
        if (serverBound) {
            unbindService(serverConn)
            serverBound = false
        }
    }
}
