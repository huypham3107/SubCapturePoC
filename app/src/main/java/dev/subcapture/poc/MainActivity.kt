package dev.subcapture.poc

import android.app.Activity
import android.content.ComponentName
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var preview: ImageView

    companion object { private const val REQ_CAPTURE = 42; private const val REQ_PERMS = 43 }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogBus.init(this)
        val pad = (12 * resources.displayMetrics.density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        status = TextView(this).apply { textSize = 16f; setTypeface(null, Typeface.BOLD) }
        root.addView(status)

        root.addView(btn("1. Mở cài đặt Trợ năng (bật SubCapture PoC)") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })

        root.addView(btn("2. TEST chụp màn hình + thu âm (10 giây)") { startCaptureTest() })

        val filterEdit = EditText(this).apply {
            hint = "Lọc package, vd: com.netflix, vieon (trống = tất cả)"
            setText(Prefs.filter(this@MainActivity).joinToString(", "))
            isSingleLine = true
        }
        root.addView(filterEdit)
        root.addView(btn("Lưu bộ lọc") {
            Prefs.setFilter(this, filterEdit.text.toString())
            toast("Đã lưu")
        })

        root.addView(check("Đọc to text mới (TTS tiếng Việt)", Prefs.speak(this)) { Prefs.setSpeak(this, it) })
        root.addView(check("Chỉ đọc text ở nửa dưới màn hình", Prefs.bottomOnly(this)) { Prefs.setBottomOnly(this, it) })
        root.addView(check("Xin audio focus 'may duck' (thử giảm tiếng phim)", Prefs.duck(this)) { Prefs.setDuck(this, it) })

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(btn("Test giọng") {
            SubCaptureService.instance?.speak("Xin chào, đây là thử nghiệm đọc phụ đề tiếng Việt.")
                ?: toast("Bật service trước")
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(btn("Chia sẻ log") { shareLog() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(btn("Xoá log") { LogBus.clear() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(row)

        preview = ImageView(this).apply { adjustViewBounds = true }
        root.addView(preview, LinearLayout.LayoutParams(MATCH_PARENT, (140 * resources.displayMetrics.density).toInt()))

        logView = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        logScroll = ScrollView(this).apply { addView(logView) }
        root.addView(logScroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        status.text = if (isServiceEnabled()) "● Service: ĐANG BẬT" else "○ Service: CHƯA BẬT"
        LogBus.listener = { renderLog() }
        renderLog()
        CaptureService.lastFrame?.takeIf { it.exists() }?.let { f ->
            val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
            preview.setImageBitmap(BitmapFactory.decodeFile(f.absolutePath, opts))
        }
    }

    private fun startCaptureTest() {
        if (CaptureService.running) { toast("Đang test, chờ chút"); return }
        val need = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            need += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need += Manifest.permission.POST_NOTIFICATIONS
        if (need.isNotEmpty()) { requestPermissions(need.toTypedArray(), REQ_PERMS); return }
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startCaptureTest()
            else toast("Cần quyền Micro/Ghi âm để thu tiếng app khác")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) { toast("Đã huỷ quyền ghi màn hình"); return }
        LogBus.add("CAP ▶ đã cấp quyền — mở app phim NGAY và cho phát có phụ đề")
        val i = Intent(this, CaptureService::class.java)
            .putExtra(CaptureService.EXTRA_CODE, resultCode)
            .putExtra(CaptureService.EXTRA_DATA, data)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
    }

    override fun onPause() {
        LogBus.listener = null
        super.onPause()
    }

    private fun renderLog() {
        logView.text = LogBus.snapshot().takeLast(150).joinToString("\n")
        logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun isServiceEnabled(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val me = ComponentName(this, SubCaptureService::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    private fun shareLog() {
        val f = LogBus.logFile()
        val text = if (f != null && f.exists()) f.readText().takeLast(200_000) else LogBus.snapshot().joinToString("\n")
        if (text.isBlank()) { toast("Log trống"); return }
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "SubCapture log")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(i, "Chia sẻ log"))
    }

    private fun btn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun check(label: String, value: Boolean, onChange: (Boolean) -> Unit) = CheckBox(this).apply {
        text = label
        isChecked = value
        setOnCheckedChangeListener { _, v -> onChange(v) }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
