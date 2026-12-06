package dev.subcapture.poc

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Log dùng chung: ring buffer cho UI + ghi file + Logcat (tag SubCapture). */
object LogBus {
    private const val MAX_LINES = 300
    private val lines = ArrayDeque<String>()
    private val main = Handler(Looper.getMainLooper())
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private var file: File? = null

    @Volatile var listener: (() -> Unit)? = null

    fun init(ctx: Context) {
        if (file == null) file = File(ctx.getExternalFilesDir(null), "subcapture_log.txt")
    }

    fun logFile(): File? = file

    @Synchronized
    fun add(msg: String) {
        val line = "${fmt.format(Date())} $msg"
        lines.addLast(line)
        while (lines.size > MAX_LINES) lines.removeFirst()
        try { file?.appendText(line + "\n") } catch (_: Exception) {}
        Log.d("SubCapture", line)
        main.post { listener?.invoke() }
    }

    @Synchronized
    fun snapshot(): List<String> = lines.toList()

    @Synchronized
    fun clear() {
        lines.clear()
        try { file?.writeText("") } catch (_: Exception) {}
        main.post { listener?.invoke() }
    }
}

object Prefs {
    private fun sp(ctx: Context) = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)

    /** Danh sách prefix package, cách nhau dấu phẩy. Rỗng = log mọi app. */
    fun filter(ctx: Context): List<String> =
        sp(ctx).getString("filter", "")!!.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    fun setFilter(ctx: Context, v: String) = sp(ctx).edit().putString("filter", v).apply()

    fun speak(ctx: Context) = sp(ctx).getBoolean("speak", false)
    fun setSpeak(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("speak", v).apply()

    /** Xin audio focus kiểu "may duck" để thử giảm tiếng phim khi đọc. */
    fun duck(ctx: Context) = sp(ctx).getBoolean("duck", true)
    fun setDuck(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("duck", v).apply()

    /** Chỉ đọc text nằm ở nửa dưới màn hình (vị trí phụ đề). */
    fun bottomOnly(ctx: Context) = sp(ctx).getBoolean("bottom", true)
    fun setBottomOnly(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("bottom", v).apply()
}
