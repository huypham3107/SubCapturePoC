package dev.subcapture.poc

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale

/**
 * PoC: kiểm tra xem app player (Netflix, VieON...) có để lộ chữ phụ đề
 * qua cây Accessibility hay không. Mọi text MỚI xuất hiện đều được log kèm
 * class / view id / toạ độ để nhận ra node phụ đề.
 */
class SubCaptureService : AccessibilityService(), TextToSpeech.OnInitListener {

    companion object {
        @Volatile var instance: SubCaptureService? = null
        private const val SCAN_DEBOUNCE_MS = 120L
        private const val MAX_NODES = 3000
    }

    private data class Item(val text: String, val cls: String, val id: String, val rect: Rect)

    private val handler = Handler(Looper.getMainLooper())
    private var lastPkg: String? = null
    private var scanPkg: String = ""
    private var prevTexts: Set<String> = emptySet()
    private var lastEvtText: String? = null
    private var lastSpoken: String? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var utterSeq = 0
    private lateinit var audio: AudioManager
    private var focusReq: AudioFocusRequest? = null

    private val scanRunnable = Runnable { scan() }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        LogBus.init(this)
        audio = getSystemService(AUDIO_SERVICE) as AudioManager
        LogBus.add("SERVICE connected (SDK ${Build.VERSION.SDK_INT}, ${Build.MANUFACTURER} ${Build.MODEL})")
        tts = TextToSpeech(this, this)
    }

    // ---------------- TTS ----------------

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            LogBus.add("TTS init FAILED status=$status")
            return
        }
        val t = tts ?: return
        val r = t.setLanguage(Locale("vi", "VN"))
        ttsReady = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
        LogBus.add("TTS engine=${t.defaultEngine} vi-VN result=$r ready=$ttsReady")
        t.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { releaseFocus() }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { releaseFocus() }
            override fun onError(id: String?, code: Int) { LogBus.add("TTS error $code"); releaseFocus() }
        })
    }

    fun speak(text: String) {
        val t = tts
        if (t == null || !ttsReady) {
            LogBus.add("TTS chưa sẵn sàng — cài giọng Tiếng Việt trong Cài đặt > Chuyển văn bản thành giọng nói")
            return
        }
        if (Prefs.duck(this)) requestFocus()
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "u${++utterSeq}")
        LogBus.add("TTS ▶ \"$text\"")
    }

    private fun requestFocus() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener { LogBus.add("FOCUS change=$it") }
            .build()
        focusReq = req
        val r = audio.requestAudioFocus(req)
        LogBus.add("FOCUS request may_duck result=$r")
    }

    private fun releaseFocus() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        focusReq?.let { audio.abandonAudioFocusRequest(it) }
        focusReq = null
    }

    // ---------------- Accessibility ----------------

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        val pkg = e.packageName?.toString() ?: return
        if (pkg == packageName) return
        val filter = Prefs.filter(this)
        if (filter.isNotEmpty() && filter.none { pkg.startsWith(it) }) return

        if (pkg != lastPkg) {
            lastPkg = pkg
            prevTexts = emptySet()
            LogBus.add("APP $pkg")
        }

        // Một số app đẩy text thẳng trong event thay vì trong cây node
        val evtText = e.text?.joinToString(" | ")?.trim().orEmpty()
        if (evtText.isNotEmpty() && evtText != lastEvtText &&
            e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            lastEvtText = evtText
            LogBus.add("EVT ${AccessibilityEvent.eventTypeToString(e.eventType)} cls=${e.className} \"$evtText\"")
        }

        scanPkg = pkg
        handler.removeCallbacks(scanRunnable)
        handler.postDelayed(scanRunnable, SCAN_DEBOUNCE_MS)
    }

    private fun scan() {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        try {
            windows?.forEach { w -> w.root?.let { roots += it } }
        } catch (_: Exception) {}
        if (roots.isEmpty()) rootInActiveWindow?.let { roots += it }
        if (roots.isEmpty()) return

        val found = LinkedHashMap<String, Item>()
        var count = 0
        for (root in roots) {
            if (root.packageName?.toString() != scanPkg) continue
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.addLast(root)
            while (stack.isNotEmpty() && count < MAX_NODES) {
                val n = stack.removeLast()
                count++
                val txt = (n.text ?: n.contentDescription)?.toString()?.trim()
                if (!txt.isNullOrEmpty() && !found.containsKey(txt)) {
                    val r = Rect(); n.getBoundsInScreen(r)
                    found[txt] = Item(
                        txt,
                        n.className?.toString()?.substringAfterLast('.') ?: "?",
                        n.viewIdResourceName?.substringAfter(":id/") ?: "-",
                        r
                    )
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { stack.addLast(it) }
            }
        }

        val newOnes = found.keys - prevTexts
        prevTexts = found.keys
        if (newOnes.isEmpty()) return

        val screenH = resources.displayMetrics.heightPixels
        for (k in newOnes) {
            val it = found.getValue(k)
            LogBus.add("NEW \"${it.text}\" cls=${it.cls} id=${it.id} y=${it.rect.top}-${it.rect.bottom}/$screenH")
        }

        if (Prefs.speak(this)) {
            // Ưu tiên node thấp nhất màn hình = khả năng cao là phụ đề
            val cand = newOnes.map { found.getValue(it) }
                .filter { looksLikeSub(it, screenH) }
                .sortedBy { it.rect.top }
            if (cand.isNotEmpty()) {
                val line = cand.joinToString(" ") { it.text }
                if (line != lastSpoken) {
                    lastSpoken = line
                    speak(line)
                }
            }
        }
    }

    private val timeLike = Regex("^[\\d:\\s/.\\-%]+$")

    private fun looksLikeSub(it: Item, screenH: Int): Boolean {
        if (it.text.length > 200) return false
        if (timeLike.matches(it.text)) return false
        if (Prefs.bottomOnly(this) && it.rect.top < screenH / 2) return false
        return true
    }

    override fun onInterrupt() {
        tts?.stop()
    }

    override fun onDestroy() {
        instance = null
        tts?.shutdown()
        releaseFocus()
        LogBus.add("SERVICE destroyed")
        super.onDestroy()
    }
}
