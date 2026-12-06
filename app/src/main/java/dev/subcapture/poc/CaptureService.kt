package dev.subcapture.poc

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * PoC2: sau khi người dùng cấp quyền ghi màn hình, đếm ngược để họ chuyển sang
 * app phim, rồi trong 10 giây:
 *  - chụp 3 khung hình → báo ĐEN hay CÓ HÌNH, OCR phần dưới màn hình (dòng sub)
 *  - thu âm thanh của app khác (AudioPlaybackCapture) → báo CÓ TIẾNG hay IM LẶNG
 */
class CaptureService : Service() {

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CH_ID = "capture"
        private const val COUNTDOWN_S = 8
        private const val RECORD_S = 10
        private const val SAMPLE_RATE = 48000
        @Volatile var lastFrame: File? = null
        @Volatile var running = false
    }

    private var projection: MediaProjection? = null
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running) return START_NOT_STICKY
        startAsForeground()
        val code = intent?.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra(EXTRA_DATA)
        if (code != Activity.RESULT_OK || data == null) {
            LogBus.add("CAP ✗ thiếu quyền ghi màn hình"); stopSelf(); return START_NOT_STICKY
        }
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(code, data)
        if (mp == null) { LogBus.add("CAP ✗ getMediaProjection null"); stopSelf(); return START_NOT_STICKY }
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { LogBus.add("CAP projection stopped") }
        }, main)
        projection = mp
        running = true
        Thread({ runTest(mp) }, "capture-test").start()
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CH_ID, "Capture test", NotificationManager.IMPORTANCE_LOW))
        }
        val n: Notification = (if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH_ID) else @Suppress("DEPRECATION") Notification.Builder(this))
            .setContentTitle("SubCapture: đang test chụp màn hình + thu âm")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }
    }

    private fun runTest(mp: MediaProjection) {
        var vd: VirtualDisplay? = null
        var reader: ImageReader? = null
        var rec: AudioRecord? = null
        try {
            for (s in COUNTDOWN_S downTo 1) {
                LogBus.add("CAP ⏳ chuyển sang app phim và cho phát — bắt đầu sau ${s}s")
                Thread.sleep(1000)
            }

            // ---- video setup ----
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
            val w = dm.widthPixels; val h = dm.heightPixels
            reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            vd = mp.createVirtualDisplay("subcap", w, h, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, null)
            LogBus.add("CAP video ${w}x$h OK")

            // ---- audio setup ----
            if (Build.VERSION.SDK_INT >= 29) {
                try {
                    val cfg = AudioPlaybackCaptureConfiguration.Builder(mp)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build()
                    val fmt = AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                    rec = AudioRecord.Builder()
                        .setAudioFormat(fmt)
                        .setBufferSizeInBytes(SAMPLE_RATE * 2)
                        .setAudioPlaybackCaptureConfig(cfg)
                        .build()
                    rec.startRecording()
                    LogBus.add("CAP audio state=${rec.recordingState} (3=đang thu)")
                } catch (e: SecurityException) {
                    LogBus.add("CAP ✗ audio: thiếu quyền RECORD_AUDIO (${e.message})")
                } catch (e: Exception) {
                    LogBus.add("CAP ✗ audio init: ${e.javaClass.simpleName} ${e.message}")
                }
            } else {
                LogBus.add("CAP audio: Android < 10, không hỗ trợ thu âm app khác")
            }

            // ---- record loop ----
            val outDir = getExternalFilesDir(null)!!
            val pcmFile = File(outDir, "capture_audio.pcm")
            val pcmOut = FileOutputStream(pcmFile)
            val buf = ShortArray(SAMPLE_RATE / 10)
            val bytes = ByteArray(buf.size * 2)
            var peak = 0; var sumSq = 0.0; var nSamples = 0L
            val frameAt = setOf(1, 5, 9)
            val start = System.currentTimeMillis()
            var nextSec = 0
            while (System.currentTimeMillis() - start < RECORD_S * 1000L) {
                val sec = ((System.currentTimeMillis() - start) / 1000).toInt()
                if (sec >= nextSec) {
                    if (sec in frameAt) grabFrame(reader, w, h, outDir, sec)
                    nextSec = sec + 1
                }
                val r = rec
                if (r != null && r.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    val n = r.read(buf, 0, buf.size)
                    if (n > 0) {
                        for (i in 0 until n) {
                            val v = buf[i].toInt()
                            if (abs(v) > peak) peak = abs(v)
                            sumSq += v.toDouble() * v
                            bytes[2 * i] = (v and 0xff).toByte()
                            bytes[2 * i + 1] = ((v shr 8) and 0xff).toByte()
                        }
                        nSamples += n
                        pcmOut.write(bytes, 0, n * 2)
                    }
                } else {
                    Thread.sleep(100)
                }
            }
            pcmOut.close()

            if (rec != null) {
                val rms = if (nSamples > 0) sqrt(sumSq / nSamples) else 0.0
                val db = if (rms > 0) 20 * log10(rms / 32768.0) else -120.0
                val verdict = if (peak < 200) "IM LẶNG ✗ (app phim chặn thu âm hoặc không phát tiếng)" else "CÓ TIẾNG ✓"
                LogBus.add("CAP AUDIO → $verdict  peak=$peak rms=${"%.1f".format(db)} dBFS samples=$nSamples")
                val wav = File(outDir, "capture_audio.wav")
                pcmToWav(pcmFile, wav, SAMPLE_RATE)
                pcmFile.delete()
                LogBus.add("CAP file âm thanh: ${wav.absolutePath}")
            }
        } catch (e: Exception) {
            LogBus.add("CAP ✗ lỗi: ${e.javaClass.simpleName} ${e.message}")
        } finally {
            try { rec?.stop() } catch (_: Exception) {}
            rec?.release()
            vd?.release()
            reader?.close()
            projection?.stop()
            running = false
            LogBus.add("CAP ■ xong. Quay lại app SubCapture để xem kết quả.")
            main.post {
                if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
                stopSelf()
            }
        }
    }

    private fun grabFrame(reader: ImageReader, w: Int, h: Int, outDir: File, sec: Int) {
        var img = reader.acquireLatestImage()
        var tries = 0
        while (img == null && tries < 10) { Thread.sleep(100); img = reader.acquireLatestImage(); tries++ }
        if (img == null) { LogBus.add("CAP frame@${sec}s: không nhận được khung hình"); return }
        val bmp: Bitmap
        try {
            val plane = img.planes[0]
            val pixelStride = plane.pixelStride
            val rowPadding = plane.rowStride - pixelStride * w
            val full = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(plane.buffer)
            bmp = if (full.width != w) Bitmap.createBitmap(full, 0, 0, w, h) else full
        } finally {
            img.close()
        }

        // Tỉ lệ pixel không đen
        var lit = 0; var total = 0
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val c = bmp.getPixel(x, y)
                val lum = ((c shr 16 and 0xff) * 3 + (c shr 8 and 0xff) * 6 + (c and 0xff)) / 10
                if (lum > 20) lit++
                total++
                x += 8
            }
            y += 8
        }
        val ratio = lit.toDouble() / total
        val verdict = if (ratio < 0.01) "ĐEN ✗ (bị chặn chụp)" else "CÓ HÌNH ✓"
        LogBus.add("CAP FRAME@${sec}s → $verdict  sáng=${"%.1f".format(ratio * 100)}%")

        val f = File(outDir, "capture_frame_${sec}s.png")
        try { FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 90, it) } } catch (_: Exception) {}
        lastFrame = f

        if (ratio >= 0.01) {
            // OCR 40% dưới màn hình – vùng phụ đề
            try {
                val top = (h * 0.6).toInt()
                val crop = Bitmap.createBitmap(bmp, 0, top, w, h - top)
                val rec = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                val res = Tasks.await(rec.process(InputImage.fromBitmap(crop, 0)))
                val text = res.text.replace('\n', ' / ').trim()
                LogBus.add("CAP OCR@${sec}s: " + if (text.isEmpty()) "(không thấy chữ)" else "\"$text\"")
            } catch (e: Exception) {
                LogBus.add("CAP OCR lỗi: ${e.message}")
            }
        }
    }

    private fun pcmToWav(pcm: File, wav: File, rate: Int) {
        val dataLen = pcm.length().toInt()
        val hdr = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        hdr.put("RIFF".toByteArray()); hdr.putInt(36 + dataLen); hdr.put("WAVE".toByteArray())
        hdr.put("fmt ".toByteArray()); hdr.putInt(16); hdr.putShort(1); hdr.putShort(1)
        hdr.putInt(rate); hdr.putInt(rate * 2); hdr.putShort(2); hdr.putShort(16)
        hdr.put("data".toByteArray()); hdr.putInt(dataLen)
        FileOutputStream(wav).use { out ->
            out.write(hdr.array())
            pcm.inputStream().use { it.copyTo(out) }
        }
    }
}
