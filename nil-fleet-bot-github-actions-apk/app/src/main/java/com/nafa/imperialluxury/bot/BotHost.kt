package com.nafa.imperialluxury.bot

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Pemilik TUNGGAL WebView game.
 *
 * Kenapa object (singleton) dan bukan field di Activity?
 *  - WebView hidup di level proses, bukan di Activity. Jadi waktu Activity ditutup,
 *    di-swipe dari recents, atau layar mati, WebView (dan sesi login game) TIDAK ikut mati.
 *
 * Kenapa overlay 1x1 px?
 *  - Kalau WebView tidak punya window yang "visible", Chromium menandai halaman sebagai hidden:
 *    timer JS di-throttle / dibekukan, heartbeat ke server telat, lalu akun dianggap offline.
 *  - Dengan menempelkan WebView ke window overlay kecil (butuh izin "Tampil di atas aplikasi
 *    lain"), halaman tetap dianggap visible walau app sudah di background / layar mati.
 */
object BotHost {

    private const val GAME_URL = "https://game.idnbusmanager.com/"
    private const val BOT_ASSET = "content-webview.js"

    private class Slot(val view: WebView, val ctx: MutableContextWrapper) {
        var overlay = false
    }

    private val slots = mutableListOf<Slot>()
    private var botScript: String = ""

    @Volatile
    var activityVisible = false
        private set

    fun canOverlay(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

    // ---------------------------------------------------------------- WebView

    /** Akun 2 butuh Android System WebView yang mendukung multi-profil. */
    fun dualSupported(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    private fun ensure(context: Context) {
        if (slots.isNotEmpty()) return
        val app = context.applicationContext
        botScript = readAsset(app, BOT_ASSET)
        slots.add(create(app, null))
        if (dualSupported()) slots.add(create(app, "akun2"))
    }

    @SuppressLint("SetJavaScriptEnabled", "RequiresFeature")
    private fun create(app: Context, profile: String?): Slot {
        val wrapper = MutableContextWrapper(app)
        val wv = WebView(wrapper)
        // Profil harus dipasang sebelum WebView dipakai: cookie & login jadi terpisah.
        if (profile != null) WebViewCompat.setProfile(wv, profile)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
            // Sama seperti app yang sudah terbukti aman: layout tidak ikut menciut
            // waktu WebView dipindah ke window overlay 1x1 px.
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        wv.webChromeClient = WebChromeClient()
        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (view != null) injectBot(view)
            }
        }
        wv.loadUrl(GAME_URL)
        return Slot(wv, wrapper)
    }

    private fun injectBot(view: WebView) {
        if (botScript.isBlank()) botScript = readAsset(view.context, BOT_ASSET)
        if (botScript.isBlank()) return
        val js = "(function(){\n" +
            "if (window.__NAFA_IMPERIAL_LUXURY_BOT__) return;\n" +
            botScript + "\n" +
            "})();"
        view.evaluateJavascript(js, null)
    }

    private fun readAsset(context: Context, name: String): String =
        try {
            context.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Exception) {
            ""
        }

    // ------------------------------------------------- Activity <-> background

    /** Kedua WebView ditumpuk dan tetap VISIBLE, supaya akun yang di belakang tidak di-throttle. */
    fun attachToActivity(activity: Activity, container: ViewGroup, selected: Int) {
        ensure(activity)
        activityVisible = true
        for (slot in slots) {
            detach(activity.applicationContext, slot)
            slot.ctx.setBaseContext(activity)
            container.addView(
                slot.view,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            slot.view.resumeTimers()
            slot.view.onResume()
        }
        show(selected)
    }

    fun show(index: Int) {
        slots.getOrNull(index)?.view?.bringToFront()
    }

    fun detachFromActivity(appContext: Context) {
        activityVisible = false
        val app = appContext.applicationContext
        slots.forEachIndexed { i, slot ->
            detach(app, slot)
            slot.ctx.setBaseContext(app)
            if (BotKeepAliveService.running) {
                if (canOverlay(app)) addOverlay(app, slot, i)
                slot.view.resumeTimers()
            } else {
                slot.view.pauseTimers()
            }
        }
    }

    fun onServiceStarted(context: Context) {
        ensure(context)
        slots.forEachIndexed { i, slot ->
            slot.view.resumeTimers()
            if (!activityVisible && canOverlay(context)) addOverlay(context, slot, i)
        }
    }

    fun onServiceStopped(context: Context) {
        if (activityVisible) return
        for (slot in slots) {
            detach(context, slot)
            slot.view.pauseTimers()
        }
    }

    // ---------------------------------------------------------------- Overlay

    private fun addOverlay(context: Context, slot: Slot, index: Int) {
        if (slot.overlay) return
        val wm = context.applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val lp = WindowManager.LayoutParams(
            1, 1, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.START or Gravity.TOP
        lp.x = index * 2

        try {
            wm.addView(slot.view, lp)
            slot.overlay = true
            slot.view.resumeTimers()
        } catch (_: Exception) {
            slot.overlay = false
        }
    }

    private fun detach(context: Context, slot: Slot) {
        if (slot.overlay) {
            try {
                val wm = context.applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                wm.removeViewImmediate(slot.view)
            } catch (_: Exception) {
            }
            slot.overlay = false
        }
        (slot.view.parent as? ViewGroup)?.removeView(slot.view)
    }
}
