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
import android.text.TextUtils
import android.os.HandlerThread
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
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
    private val sound by lazy { KeySound(this) }

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener { grabClip() }

    override fun onCreate() {
        super.onCreate()
        clipboard = getSystemService(ClipboardManager::class.java)
        loadClips()
        clipboard.addPrimaryClipChangedListener(clipListener)
        // клавиатура рисуется видеокартой (на некоторых прошивках, например MIUI, это не всегда включено само)
        window.window?.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
        // готовим клавиатуру заранее, чтобы при первом открытии она уже была нарисована
        web = buildWeb()
    }

    private val bkPending = java.util.concurrent.atomic.AtomicInteger(0)

    // Вопросы приложению ("что перед курсором") задаём в отдельном потоке и не чаще раза в 25 мс.
    // Раньше это делалось 2 раза на каждую букву прямо в главном потоке — если приложение было занято
    // (Telegram грузит чат, браузер — страницу), клавиатура "зависала" до 2 секунд.
    private val readerThread = HandlerThread("primm-read").apply { start() }
    private val reader = Handler(readerThread.looper)
    private val wordRe = Regex("[\\p{L}'-]+$")
    private val prevRe = Regex("([\\p{L}'-]+)[ ,;:]+$")
    private val refreshTask = Runnable {
        val ic = currentInputConnection
        val ei = currentInputEditorInfo
        val before = try { ic?.getTextBeforeCursor(64, 0)?.toString() ?: "" } catch (e: Exception) { "" }
        val word = wordRe.find(before)?.value ?: ""
        val prev = prevRe.find(before.substring(0, before.length - word.length))?.groupValues?.get(1) ?: ""
        val caps = ic != null && ei != null && ei.inputType != 0 &&
            TextUtils.getCapsMode(before, before.length, ei.inputType) != 0
        main.post {
            js("onWord(${JSONObject.quote(word)},${JSONObject.quote(prev)},${JSONObject.quote(before)})")
            js("autoCaps($caps)")
        }
    }
    private fun refreshField(delay: Long = 25) {
        reader.removeCallbacks(refreshTask)
        reader.postDelayed(refreshTask, delay)
    }
    private var translator: Translator? = null
    private var trPair = ""

    override fun onDestroy() {
        sound.release()
        main.removeCallbacksAndMessages(null)
        web?.destroy()
        readerThread.quitSafely()
        translator?.close()
        clipboard.removePrimaryClipChangedListener(clipListener)
        super.onDestroy()
    }

    // ---------- вид клавиатуры: WebView с keyboard.html ----------

    private var container: FrameLayout? = null

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildWeb(): WebView {
        loaded = false
        val w = WebView(this)
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.setBackgroundColor(Color.TRANSPARENT)
        w.isVerticalScrollBarEnabled = false
        w.overScrollMode = View.OVER_SCROLL_NEVER
        // клавиатура важнее фоновых вкладок: система не "притормаживает" её процесс отрисовки
        w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        w.settings.offscreenPreRaster = false   // меньше памяти — меньше шансов, что система выгрузит клавиатуру
        w.addJavascriptInterface(Bridge(), "Android")
        w.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                if (view !== web) return
                loaded = true
                syncState()
            }
            // система выгрузила движок отрисовки (бывает на MIUI при нехватке памяти).
            // Раньше это роняло всю клавиатуру — теперь просто рисуем её заново.
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (view === web) recreateWeb()
                else view.destroy()
                return true
            }
        }
        w.loadUrl("file:///android_asset/keyboard.html")
        return w
    }

    private fun openPicker(what: String) {
        main.post {
            requestHideSelf(0)
            startActivity(
                Intent(this, MainActivity::class.java).putExtra("pick", what)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            )
        }
    }

    // пересоздать клавиатуру (после сбоя или если она перестала отвечать)
    private fun recreateWeb() {
        main.post {
            val old = web
            (old?.parent as? ViewGroup)?.removeView(old)
            old?.destroy()
            val w = buildWeb()
            web = w
            container?.addView(w, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, heightPx(prefs.getInt("h", 292))))
        }
    }

    override fun onCreateInputView(): View {
        val w = web ?: buildWeb().also { web = it }
        (w.parent as? ViewGroup)?.removeView(w)
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        return FrameLayout(this).apply {
            // пока клавиатура грузится — не прозрачная дыра, а фон в цвет темы
            try { setBackgroundColor(Color.parseColor(colors(night)["bg"])) } catch (e: Exception) {}
            addView(w, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, heightPx(prefs.getInt("h", 292))))
            container = this
        }
    }

    // сторож: если клавиатура не ответила за 2.5 с (зависла) — рисуем её заново
    private fun watchdog() {
        val w = web ?: return
        if (!loaded) {
            main.postDelayed({ if (!loaded && web === w) recreateWeb() }, 10000)
            return
        }
        var answered = false
        w.evaluateJavascript("1") { answered = true }
        main.postDelayed({ if (!answered && web === w) recreateWeb() }, 2500)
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

    // слово перед курсором — для подсказок Т9 (+ предыдущее слово); читается в фоне
    private fun updateWord() = refreshField()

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
        wakeWeb()
        grabClip()
        syncState()
        js("wake && wake()")       // сбросить зависшие нажатия и проверить, что клавиатура перерисовывается
        watchdog()
    }

    // переключились в другое приложение, не закрыв клавиатуру: WebView мог "уснуть" и перестать
    // перерисовываться (буквы печатаются, а язык/символы на экране не меняются) — будим его
    override fun onWindowShown() {
        super.onWindowShown()
        wakeWeb()
    }

    private fun wakeWeb() {
        val w = web ?: return
        w.onResume()
        w.resumeTimers()
        w.invalidate()
    }

    private var stuckAt = 0L

    // JS сообщил, что кадры не рисуются: сначала "передёргиваем" WebView, при повторе — пересоздаём
    private fun onStuck() {
        val w = web ?: return
        if (!isInputViewShown) return            // клавиатура скрыта — кадров и не должно быть
        val now = System.currentTimeMillis()
        if (now - stuckAt < 5000) { stuckAt = 0L; recreateWeb(); return }
        stuckAt = now
        w.visibility = View.INVISIBLE
        w.onResume(); w.resumeTimers()
        main.post { w.visibility = View.VISIBLE; w.requestLayout(); w.invalidate(); js("wake && wake()") }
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
        js("setIncogAuto && setIncogAuto(${incogAuto()})")
        updateWord()
        js("onClipsChanged()")
        js("loadBg()")
        js("reloadCfg && reloadCfg()")     // настройки могли поменять в приложении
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

    // нужна ли заглавная — считаем по тексту перед курсором, без лишнего вопроса приложению
    private fun updateCaps() = refreshField()

    // ---------- буфер обмена ----------

    // инкогнито: включено вручную в настройках или поле само просит не запоминать (пароль, инкогнито в браузере)
    @Volatile private var incogManual = false
    private fun incogAuto(): Boolean {
        val ei = currentInputEditorInfo ?: return false
        if ((ei.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0) return true
        val t = ei.inputType
        if ((t and InputType.TYPE_MASK_CLASS) != InputType.TYPE_CLASS_TEXT) return false
        return when (t and InputType.TYPE_MASK_VARIATION) {
            InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD -> true
            else -> false
        }
    }

    private fun grabClip() {
        if (incogManual || incogAuto()) return            // в инкогнито буфер не запоминаем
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

        // ---- общее хранилище (статистика и т.п.): видно и клавиатуре, и приложению ----
        @JavascriptInterface fun getKV(k: String): String = prefs.getString("kv_$k", "") ?: ""
        @JavascriptInterface fun setKV(k: String, v: String) { prefs.edit().putString("kv_$k", v).apply() }
        @JavascriptInterface fun copyText(t: String) {
            main.post { try { clipboard.setPrimaryClip(android.content.ClipData.newPlainText("PRIMM", t)) } catch (e: Exception) {} }
        }

        @JavascriptInterface fun stuck() { main.post { onStuck() } }
        @JavascriptInterface fun hideKb() { main.post { requestHideSelf(0) } }
        @JavascriptInterface fun setIncog(on: Boolean) { incogManual = on }

        // ---- настройки: общие для клавиатуры и приложения ----
        @JavascriptInterface fun getCfg(): String = prefs.getString("cfg", "") ?: ""
        @JavascriptInterface fun setCfg(v: String) { prefs.edit().putString("cfg", v).apply() }

        // ---- звук клавиш ----
        @JavascriptInterface
        fun setSound(pack: String, vol: Float) { main.post { sound.set(pack, vol) } }

        @JavascriptInterface
        fun click(kind: Int, force: Boolean) { sound.play(kind, force) }

        @JavascriptInterface
        fun soundName(): String = prefs.getString("soundName", "") ?: ""

        // ---- свой шрифт ----
        @JavascriptInterface
        fun fontVersion(): Long = prefs.getLong("fontVer", 0)

        @JavascriptInterface
        fun fontName(): String = prefs.getString("fontName", "") ?: ""

        @JavascriptInterface
        fun getFont(): String = UserFiles.dataUrl(this@KeyboardService, UserFiles.FONT, "font/ttf")

        // выбрать свой шрифт/звук — открывается приложение с выбором файла
        @JavascriptInterface
        fun openSettings() { openPicker("settings") }

        @JavascriptInterface
        fun pickFont() { openPicker("font") }

        @JavascriptInterface
        fun pickSound() { openPicker("sound") }

        @JavascriptInterface
        fun clearFont() {
            File(filesDir, UserFiles.FONT).delete()
            prefs.edit().putLong("fontVer", System.currentTimeMillis()).remove("fontName").apply()
        }

        @JavascriptInterface
        fun clearSound() {
            File(filesDir, KeySound.CUSTOM).delete()
            prefs.edit().remove("soundName").apply()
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
            reader.post {
                val ic = currentInputConnection ?: return@post
                val o = JSONObject().put("id", id).put("ok", suggestAllowed())
                try {
                    val sel = ic.getSelectedText(0)?.toString()
                    if (!sel.isNullOrEmpty()) o.put("sel", sel).put("before", "").put("after", "")
                    else o.put("before", ic.getTextBeforeCursor(4000, 0)?.toString() ?: "")
                        .put("after", ic.getTextAfterCursor(4000, 0)?.toString() ?: "")
                } catch (e: Exception) { o.put("ok", false) }
                main.post { js("onField($o)") }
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
