package com.lev.expressive

import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Base64
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import org.json.JSONArray
import org.json.JSONObject
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import java.io.File

class KeyboardService : InputMethodService() {

    private var web: WebView? = null
    private var loaded = false
    private val main = Handler(Looper.getMainLooper())
    private lateinit var clipboard: ClipboardManager
    private val clips = mutableListOf<String>()
    private var lastSeen: String? = null
    private var lastClipTime = 0L
    private val prefs by lazy { getSharedPreferences("kb", Context.MODE_PRIVATE) }

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener { grabClip() }

    override fun onCreate() {
        super.onCreate()
        clipboard = getSystemService(ClipboardManager::class.java)
        loadClips()
        clipboard.addPrimaryClipChangedListener(clipListener)
        // клавиатура рисуется видеокартой (на некоторых прошивках, например MIUI, это не всегда включено само)
        window.window?.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
    }

    private val bkPending = java.util.concurrent.atomic.AtomicInteger(0)
    private var translator: Translator? = null
    private var trPair = ""

    override fun onDestroy() {
        translator?.close()
        clipboard.removePrimaryClipChangedListener(clipListener)
        super.onDestroy()
    }

    // ---------- вид клавиатуры: WebView с keyboard.html ----------

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreateInputView(): View {
        loaded = false
        val w = WebView(this)
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.setBackgroundColor(Color.TRANSPARENT)
        w.isVerticalScrollBarEnabled = false
        w.overScrollMode = View.OVER_SCROLL_NEVER
        // клавиатура важнее фоновых вкладок: система не "притормаживает" её процесс отрисовки
        w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        w.settings.offscreenPreRaster = true
        w.addJavascriptInterface(Bridge(), "Android")
        w.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                loaded = true
                syncState()
            }
        }
        w.loadUrl("file:///android_asset/keyboard.html")
        web = w

        return FrameLayout(this).apply {
            addView(w, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, heightPx(prefs.getInt("h", 292))))
        }
    }

    // высота клавиатуры (в dp) — в горизонтальном режиме ниже
    private fun heightPx(dp: Int): Int {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        return ((if (landscape) dp * 0.72f else dp.toFloat()) * resources.displayMetrics.density).toInt()
    }

    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        updateWord()
    }

    // слово перед курсором — для подсказок Т9 (+ предыдущее слово: Т9 учится, что ты пишешь после чего)
    private val wordRe = Regex("[\\p{L}'-]+$")
    private val prevRe = Regex("([\\p{L}'-]+)[ ,;:]+$")
    private fun updateWord() {
        val before = currentInputConnection?.getTextBeforeCursor(64, 0)?.toString() ?: ""
        val word = wordRe.find(before)?.value ?: ""
        val prev = prevRe.find(before.substring(0, before.length - word.length))?.groupValues?.get(1) ?: ""
        js("onWord(${JSONObject.quote(word)},${JSONObject.quote(prev)})")
    }

    // приложение просит не запоминать ввод (инкогнито в браузере и т.п.) — Т9 ничему не учится
    private fun learnAllowed(): Boolean {
        val ei = currentInputEditorInfo ?: return false
        return (ei.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) == 0 && suggestAllowed()
    }

    // можно ли показывать подсказки (не в паролях, почте и ссылках)
    private fun suggestAllowed(): Boolean {
        val t = currentInputEditorInfo?.inputType ?: return false
        if ((t and InputType.TYPE_MASK_CLASS) != InputType.TYPE_CLASS_TEXT) return false
        return when (t and InputType.TYPE_MASK_VARIATION) {
            InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD, InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS, InputType.TYPE_TEXT_VARIATION_URI -> false
            else -> true
        }
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        grabClip()
        syncState()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        js("releaseAll()")
        super.onFinishInputView(finishingInput)
    }

    private fun js(code: String) {
        if (loaded) web?.evaluateJavascript(code, null)
    }

    private fun syncState() {
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val theme = JSONObject()
            .put("light", JSONObject(colors(false)))
            .put("dark", JSONObject(colors(true)))
            .put("night", night)
        js("setTheme($theme)")
        js("setEnter('${enterKind()}')")
        js("setMode('${modeOf()}')")
        js("setSuggest(${suggestAllowed()})")
        js("setLearn(${learnAllowed()})")
        updateWord()
        js("onClipsChanged()")
        js("loadBg()")
        updateCaps()
    }

    // ---------- цвета Material You (из обоев) ----------

    // цвета Material You — общие с экраном приложения (Palette.kt)
    private fun colors(night: Boolean) = Palette.colors(this, night)

    // ---------- что за поле ввода ----------

    private fun enterKind(): String {
        val ei = currentInputEditorInfo ?: return "enter"
        if ((ei.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0) return "enter"
        return when (ei.imeOptions and EditorInfo.IME_MASK_ACTION) {
            EditorInfo.IME_ACTION_SEARCH -> "search"
            EditorInfo.IME_ACTION_SEND -> "send"
            EditorInfo.IME_ACTION_GO -> "go"
            EditorInfo.IME_ACTION_NEXT -> "next"
            EditorInfo.IME_ACTION_DONE -> "done"
            else -> "enter"
        }
    }

    private fun modeOf(): String {
        val cls = (currentInputEditorInfo?.inputType ?: 0) and InputType.TYPE_MASK_CLASS
        return when (cls) {
            InputType.TYPE_CLASS_NUMBER, InputType.TYPE_CLASS_PHONE, InputType.TYPE_CLASS_DATETIME -> "sym"
            else -> "abc"
        }
    }

    private fun updateCaps() {
        val ic = currentInputConnection
        val ei = currentInputEditorInfo
        val caps = ic != null && ei != null && ei.inputType != 0 &&
            ic.getCursorCapsMode(ei.inputType) != 0
        js("autoCaps($caps)")
    }

    // ---------- буфер обмена ----------

    private fun grabClip() {
        val clip = try { clipboard.primaryClip } catch (e: Exception) { null } ?: return
        if (clip.itemCount == 0) return
        // пароли и прочее "секретное" не сохраняем
        if (clip.description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true) return
        val text = clip.getItemAt(0).coerceToText(this)?.toString() ?: return
        if (text.isBlank() || text == lastSeen) return
        lastSeen = text
        lastClipTime = System.currentTimeMillis()
        synchronized(clips) {
            clips.remove(text)
            clips.add(0, text)
            while (clips.size > 30) clips.removeAt(clips.size - 1)
        }
        saveClips()
        js("onClipsChanged()")
    }

    private fun saveClips() {
        val s = synchronized(clips) { JSONArray(clips).toString() }
        prefs.edit().putString("clips", s).putString("last", lastSeen).apply()
    }

    private fun loadClips() {
        val a = JSONArray(prefs.getString("clips", "[]"))
        for (i in 0 until a.length()) clips.add(a.getString(i))
        lastSeen = prefs.getString("last", null)
    }

    // ---------- мост: эти функции вызывает JavaScript ----------

    inner class Bridge {
        @JavascriptInterface
        fun type(text: String) {
            main.post {
                currentInputConnection?.commitText(text, 1)
                updateCaps()
            }
        }

        @JavascriptInterface
        fun backspace() {
            // если приложение не успевает — не копим очередь стираний (иначе стирает и после отпускания)
            if (bkPending.get() > 2) return
            bkPending.incrementAndGet()
            main.post {
                bkPending.decrementAndGet()
                sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
                main.postDelayed({ updateCaps() }, 60)
            }
        }

        @JavascriptInterface
        fun enter() {
            main.post {
                val ic = currentInputConnection ?: return@post
                val ei = currentInputEditorInfo
                val action = ei.imeOptions and EditorInfo.IME_MASK_ACTION
                val noEnter = (ei.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
                if (!noEnter && action != EditorInfo.IME_ACTION_NONE &&
                    action != EditorInfo.IME_ACTION_UNSPECIFIED
                ) {
                    ic.performEditorAction(action)
                } else {
                    sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
                }
                main.postDelayed({ updateCaps() }, 60)
            }
        }

        @JavascriptInterface
        fun haptic() {
            main.post { web?.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }
        }

        @JavascriptInterface
        fun setNavColor(color: String) {
            main.post {
                try { window.window?.navigationBarColor = Color.parseColor(color) } catch (e: Exception) {}
            }
        }

        // ---- свой фон ----
        @JavascriptInterface
        fun bgVersion(): Long = prefs.getLong("bgVer", 0)

        @JavascriptInterface
        fun getBg(): String {
            val f = File(filesDir, "bg.jpg")
            if (!f.exists()) return ""
            return "data:image/jpeg;base64," + Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
        }

        @JavascriptInterface
        fun pickBg() {
            main.post {
                requestHideSelf(0)
                startActivity(
                    Intent(this@KeyboardService, MainActivity::class.java)
                        .putExtra("pickBg", true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                )
            }
        }

        @JavascriptInterface
        fun clearBg() {
            File(filesDir, "bg.jpg").delete()
            prefs.edit().putLong("bgVer", System.currentTimeMillis()).apply()
            main.post { js("loadBg()") }
        }

        // ---- размер ----
        @JavascriptInterface
        fun setHeight(dp: Int, save: Boolean) {
            main.post {
                val safe = dp.coerceIn(170, 480)
                if (save) prefs.edit().putInt("h", safe).apply()
                val w = web ?: return@post
                val lp = w.layoutParams ?: return@post
                val px = heightPx(safe)
                if (lp.height != px) { lp.height = px; w.layoutParams = lp }
            }
        }

        // ---- курсор пробелом: двигаем стрелками (работает почти во всех приложениях) ----
        @JavascriptInterface
        fun moveCursor(dx: Int, dy: Int) {
            main.post {
                val h = if (dx > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
                val v = if (dy > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
                repeat(minOf(Math.abs(dx), 40)) { sendDownUpKeyEvents(h) }
                repeat(minOf(Math.abs(dy), 10)) { sendDownUpKeyEvents(v) }
            }
        }

        // ---- Т9: заменить слово перед курсором ----
        @JavascriptInterface
        fun replaceWord(len: Int, text: String) {
            main.post {
                val ic = currentInputConnection ?: return@post
                ic.beginBatchEdit()
                if (len > 0) ic.deleteSurroundingText(len, 0)
                ic.commitText(text, 1)
                ic.endBatchEdit()
                updateCaps()
            }
        }

        // ---- переводчик (ML Kit, на телефоне) ----
        @JavascriptInterface
        fun translate(id: Int, text: String, from: String, to: String) {
            main.post {
                val src = TranslateLanguage.fromLanguageTag(from)
                val dst = TranslateLanguage.fromLanguageTag(to)
                if (src == null || dst == null || src == dst) {
                    js("onTranslated($id, ${JSONObject.quote(text)})"); return@post
                }
                val pair = "$src-$dst"
                if (pair != trPair) {
                    translator?.close()
                    translator = Translation.getClient(
                        TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(dst).build()
                    )
                    trPair = pair
                }
                val tr = translator ?: return@post
                val dl = tr.downloadModelIfNeeded(DownloadConditions.Builder().build())
                if (!dl.isComplete) js("onTrStatus('load')")
                dl.addOnSuccessListener {
                    tr.translate(text)
                        .addOnSuccessListener { out -> js("onTranslated($id, ${JSONObject.quote(out)})") }
                        .addOnFailureListener { js("onTrStatus('error')") }
                }.addOnFailureListener { js("onTrStatus('offline')") }
            }
        }

        // ---- ИИ-доработка текста: прочитать поле и заменить его исправленным ----
        @JavascriptInterface
        fun readField(id: Int) {
            main.post {
                val ic = currentInputConnection ?: return@post
                val o = JSONObject().put("id", id).put("ok", suggestAllowed())
                val sel = ic.getSelectedText(0)?.toString()
                if (!sel.isNullOrEmpty()) o.put("sel", sel).put("before", "").put("after", "")
                else o.put("before", ic.getTextBeforeCursor(4000, 0)?.toString() ?: "")
                    .put("after", ic.getTextAfterCursor(4000, 0)?.toString() ?: "")
                js("onField($o)")
            }
        }

        // стереть delBefore символов до курсора и delAfter после, вставить textBefore|курсор|textAfter
        @JavascriptInterface
        fun writeField(delBefore: Int, delAfter: Int, textBefore: String, textAfter: String) {
            main.post {
                val ic = currentInputConnection ?: return@post
                ic.beginBatchEdit()
                if (delBefore > 0 || delAfter > 0) ic.deleteSurroundingText(delBefore, delAfter)
                ic.commitText(textBefore, 1)
                if (textAfter.isNotEmpty()) ic.commitText(textAfter, 0)
                ic.endBatchEdit()
                updateCaps()
            }
        }

        @JavascriptInterface
        fun switchIme() {
            main.post { getSystemService(InputMethodManager::class.java).showInputMethodPicker() }
        }

        @JavascriptInterface
        fun getClips(): String = synchronized(clips) { JSONArray(clips).toString() }

        @JavascriptInterface
        fun lastClipAge(): Long = System.currentTimeMillis() - lastClipTime

        @JavascriptInterface
        fun pasteClip(i: Int) {
            main.post {
                val t = synchronized(clips) { clips.getOrNull(i) } ?: return@post
                currentInputConnection?.commitText(t, 1)
                updateCaps()
            }
        }

        @JavascriptInterface
        fun deleteClip(i: Int) {
            synchronized(clips) { if (i in clips.indices) clips.removeAt(i) }
            saveClips()
            main.post { js("onClipsChanged()") }
        }

        @JavascriptInterface
        fun clearClips() {
            synchronized(clips) { clips.clear() }
            saveClips()
            main.post { js("onClipsChanged()") }
        }
    }
}
