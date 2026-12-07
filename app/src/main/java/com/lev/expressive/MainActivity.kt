package com.lev.expressive

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONObject
import java.io.File

// Экран PRIMM: включение клавиатуры, выбор, проверка, фон. Дизайн — assets/app.html
class MainActivity : Activity() {

    private lateinit var web: WebView
    private var loaded = false
    private var fromKeyboard = false
    private val main = Handler(Looper.getMainLooper())

    private val night get() =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bg = Color.parseColor(Palette.colors(this, night)["bg"])
        paintSystemBars(bg)

        web = WebView(this)
        web.setBackgroundColor(bg)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.isVerticalScrollBarEnabled = false
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.isFocusable = true
        web.isFocusableInTouchMode = true
        web.addJavascriptInterface(AppBridge(), "App")
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) { loaded = true; refresh() }
        }
        web.loadUrl("file:///android_asset/app.html")
        setContentView(web)

        // открыли из настроек клавиатуры — сразу показываем выбор фото
        if (savedInstanceState == null && intent.getBooleanExtra("pickBg", false)) {
            fromKeyboard = true
            pickImage()
        }
    }

    // статус-бар и панель навигации в цвет фона
    @Suppress("DEPRECATION")
    private fun paintSystemBars(bg: Int) {
        window.statusBarColor = bg
        window.navigationBarColor = bg
        window.decorView.systemUiVisibility = if (night) 0 else
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
    }

    override fun onResume() { super.onResume(); refresh() }

    // закрылось окно выбора клавиатуры — обновляем шаги
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) { refresh(); main.postDelayed({ refresh() }, 400) }
    }

    private fun refresh() { if (loaded) web.evaluateJavascript("refresh()", null) }

    private fun isEnabled(): Boolean =
        getSystemService(InputMethodManager::class.java).enabledInputMethodList.any { it.packageName == packageName }

    private fun isDefault(): Boolean {
        // Android 14+: спрашиваем систему напрямую; на старых — через настройку
        if (Build.VERSION.SDK_INT >= 34) {
            val cur = getSystemService(InputMethodManager::class.java).currentInputMethodInfo
            if (cur != null) return cur.packageName == packageName
        }
        val id = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) ?: return false
        return id.startsWith("$packageName/")
    }

    inner class AppBridge {
        @JavascriptInterface
        fun theme(): String = JSONObject()
            .put("light", JSONObject(Palette.colors(this@MainActivity, false)))
            .put("dark", JSONObject(Palette.colors(this@MainActivity, true)))
            .put("night", night).toString()

        @JavascriptInterface fun enabled(): Boolean = isEnabled()
        @JavascriptInterface fun isDefault(): Boolean = this@MainActivity.isDefault()
        @JavascriptInterface fun hasBg(): Boolean = File(filesDir, "bg.jpg").exists()
        @JavascriptInterface fun version(): String =
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""

        @JavascriptInterface
        fun openEnable() { main.post { startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) } }

        @JavascriptInterface
        fun openPicker() { main.post { getSystemService(InputMethodManager::class.java).showInputMethodPicker() } }

        @JavascriptInterface
        fun pickBg() { main.post { pickImage() } }

        @JavascriptInterface
        fun clearBg() {
            File(filesDir, "bg.jpg").delete()
            getSharedPreferences("kb", Context.MODE_PRIVATE).edit().putLong("bgVer", System.currentTimeMillis()).apply()
            main.post { refresh() }
        }

        // показать клавиатуру для поля "Попробуй" (на некоторых телефонах сама не открывается)
        @JavascriptInterface
        fun showKeyboard() {
            main.post {
                web.requestFocus()
                getSystemService(InputMethodManager::class.java).showSoftInput(web, InputMethodManager.SHOW_IMPLICIT)
            }
        }

        @JavascriptInterface
        fun haptic() { main.post { web.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK) } }
    }

    private fun pickImage() {
        val i = if (Build.VERSION.SDK_INT >= 33) Intent(MediaStore.ACTION_PICK_IMAGES)
        else Intent(Intent.ACTION_GET_CONTENT).setType("image/*")
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_BG)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_BG) return
        val uri = data?.data
        if (resultCode == RESULT_OK && uri != null) {
            try {
                saveBackground(this, uri)
                Toast.makeText(this, "Фон установлен", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Не получилось открыть фото", Toast.LENGTH_SHORT).show()
            }
        }
        if (fromKeyboard) finish() else refresh()
    }

    companion object {
        private const val REQ_BG = 7

        // уменьшаем фото (до 1440px) и сохраняем в память приложения
        fun saveBackground(ctx: Context, uri: Uri) {
            val src = ImageDecoder.createSource(ctx.contentResolver, uri)
            val bmp = ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val w = info.size.width
                val h = info.size.height
                val scale = minOf(1f, 1440f / maxOf(w, h))
                decoder.setTargetSize((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
            }
            File(ctx.filesDir, "bg.jpg").outputStream().use {
                bmp.compress(Bitmap.CompressFormat.JPEG, 85, it)
            }
            ctx.getSharedPreferences("kb", Context.MODE_PRIVATE).edit()
                .putLong("bgVer", System.currentTimeMillis()).apply()
        }
    }
}
