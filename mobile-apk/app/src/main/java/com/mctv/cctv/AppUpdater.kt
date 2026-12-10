package com.mctv.cctv

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class ApkUpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val size: Long,
    val sha256: String,
    val url: String = "/api/apk/MCTV.apk"
)

object AppUpdater {
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    suspend fun checkForUpdate(serverHostPort: String): ApkUpdateInfo? = withContext(Dispatchers.IO) {
        if (serverHostPort.isBlank()) return@withContext null
        val (httpBase, _) = ServerUrl.normalize(serverHostPort)
        try {
            val req = Request.Builder().url("$httpBase/api/apk/version").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val json = JSONObject(resp.body?.string() ?: return@withContext null)
                if (!json.optBoolean("available", false)) return@withContext null
                ApkUpdateInfo(
                    versionCode = json.optInt("versionCode", 1),
                    versionName = json.optString("versionName", "1.0.0"),
                    size = json.optLong("size", 0L),
                    sha256 = json.optString("sha256", ""),
                    url = json.optString("url", "/api/apk/MCTV.apk")
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun downloadAndInstall(context: Context, serverHostPort: String, relPath: String = "/api/apk/MCTV.apk"): Boolean = withContext(Dispatchers.IO) {
        if (serverHostPort.isBlank()) return@withContext false
        val (httpBase, _) = ServerUrl.normalize(serverHostPort)
        val path = if (relPath.startsWith("/")) relPath else "/$relPath"
        try {
            val req = Request.Builder().url("$httpBase$path").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext false
                val dir = File(context.cacheDir, "updates").apply { mkdirs() }
                val outFile = File(dir, "MCTV.apk")
                resp.body?.byteStream()?.use { input ->
                    outFile.outputStream().use { output -> input.copyTo(output) }
                } ?: return@withContext false

                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                withContext(Dispatchers.Main) {
                    context.startActivity(installIntent)
                }
                true
            }
        } catch (_: Exception) {
            false
        }
    }
}
