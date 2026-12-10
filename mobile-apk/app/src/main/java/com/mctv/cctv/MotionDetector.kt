package com.mctv.cctv

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

data class MotionResult(
    val motionPct: Float,
    val majorInstance: Boolean,
    val summary: String,
    val annotatedJpeg: ByteArray
)

class MotionDetector(private val motionThresholdPct: Float = 4.0f) {

    private val prevLuma = ConcurrentHashMap<String, IntArray>()
    private val paint = Paint().apply {
        color = Color.rgb(0, 191, 255)
        textSize = 24f
        isAntiAlias = true
        style = Paint.Style.FILL
    }

    fun clearDevice(deviceId: String) {
        prevLuma.remove(deviceId)
    }

    fun analyze(deviceId: String, jpegBytes: ByteArray): MotionResult {
        val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
            ?: return MotionResult(0f, false, "", jpegBytes)

        val sw = 160
        val sh = 90
        val small = Bitmap.createScaledBitmap(bmp, sw, sh, false)
        val pixels = IntArray(sw * sh)
        small.getPixels(pixels, 0, sw, 0, 0, sw, sh)
        small.recycle()

        val luma = IntArray(pixels.size) { i ->
            val p = pixels[i]
            (((p shr 16) and 0xFF) * 30 + ((p shr 8) and 0xFF) * 59 + (p and 0xFF) * 11) / 100
        }

        var motionPct = 0f
        val prev = prevLuma[deviceId]
        if (prev != null && prev.size == luma.size) {
            var changed = 0
            for (i in luma.indices) {
                if (abs(luma[i] - prev[i]) > 25) changed++
            }
            motionPct = (changed.toFloat() / luma.size) * 100f
        }
        prevLuma[deviceId] = luma

        val major = motionPct >= motionThresholdPct
        val summary = if (major) String.format("Motion %.1f%%", motionPct) else ""

        val outBytes = if (major) {
            val mutable = bmp.copy(Bitmap.Config.ARGB_8888, true)
            val canvas = Canvas(mutable)
            canvas.drawText(String.format("MOTION %.1f%%", motionPct), 14f, mutable.height - 16f, paint)
            val baos = ByteArrayOutputStream()
            mutable.compress(Bitmap.CompressFormat.JPEG, 70, baos)
            mutable.recycle()
            baos.toByteArray()
        } else {
            jpegBytes
        }
        bmp.recycle()
        return MotionResult(motionPct, major, summary, outBytes)
    }
}
