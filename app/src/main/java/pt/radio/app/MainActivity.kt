package pt.radio.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import org.json.JSONObject
import android.view.ContextThemeWrapper
import androidx.mediarouter.app.MediaRouteChooserDialog
import androidx.mediarouter.app.MediaRouteControllerDialog
import androidx.mediarouter.media.MediaRouteSelector
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.framework.CastContext

/** Ecrã da app: mostra a app web (radiopt.pages.dev) e passa a reprodução para o leitor nativo. */
class MainActivity : ComponentActivity() {
    // ---------- cópia de segurança (guardar e abrir ficheiro) ----------
    private var pendingBackup: String? = null
    private val saveDoc = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val data = pendingBackup; pendingBackup = null
        if (uri == null || data == null) return@registerForActivityResult
        try {
            contentResolver.openOutputStream(uri, "wt")?.use { it.write(data.toByteArray(Charsets.UTF_8)) }
            emit("toast", "Cópia guardada.")
        } catch (e: Exception) { emit("toast", "Não foi possível guardar a cópia.") }
    }
    private val openDoc = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            val txt = contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            emit("restore", txt)
        } catch (e: Exception) { emit("toast", "Não foi possível ler o ficheiro.") }
    }


    companion object {
        const val HOME = "https://radiopt.pages.dev/"
        const val HOST = "radiopt.pages.dev"
    }

    private lateinit var web: WebView
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private val pending = ArrayList<(MediaController) -> Unit>()
    private var webStation: String? = null
    private val ui = Handler(Looper.getMainLooper())
    // posição do episódio para a barra de progresso da app
    private val ticker = object : Runnable {
        override fun run() {
            val c = controller
            if (c != null && c.isPlaying) {
                val d = c.duration
                emit("time", "${c.currentPosition},${if (d == C.TIME_UNSET) -1 else d}")
                ui.postDelayed(this, 1000)
            }
        }
    }

    private val askNotif = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#0B0D10"))
        setContentView(web)
        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
        }
        web.addJavascriptInterface(Bridge(), "RadioNative")
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if (u.host == HOST) return false
                // YouTube Music e outros links abrem fora da app
                try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (_: Exception) { }
                return true
            }
        }
        if (savedInstanceState != null) web.restoreState(savedInstanceState) else web.loadUrl(HOME)
        web.isFocusable = true; web.isFocusableInTouchMode = true; web.requestFocus()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else moveTaskToBack(true)
            }
        })

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) askNotif.launch(Manifest.permission.POST_NOTIFICATIONS)

        connect()
        RadioService.onEvent = { ev, arg -> emit(ev, arg) }
        handleAlarm(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleAlarm(intent)
    }

    /** O despertador abriu a app: mostrar por cima do ecrã bloqueado. */
    private fun handleAlarm(i: Intent?) {
        if (i?.action != Alarm.ACTION) return
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        if (RadioService.ringing) emit("alarm", JSONObject().put("name", RadioService.ringName).toString())
    }

    // com a app à vista, quem atualiza a música é a página; escondida, é o serviço
    override fun onStart() {
        super.onStart()
        RadioService.appVisible = true
        emit("colors")
    }

    override fun onStop() {
        RadioService.appVisible = false
        RadioService.instance?.kickNow()
        super.onStop()
    }

    // Android TV: os botões anterior/seguinte e canal +/- do comando mudam de rádio
    private val tv by lazy {
        (getSystemService(UI_MODE_SERVICE) as android.app.UiModeManager).currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature("android.software.leanback")
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                android.view.KeyEvent.KEYCODE_MEDIA_NEXT, android.view.KeyEvent.KEYCODE_CHANNEL_UP -> { emit("key", "next"); return true }
                android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS, android.view.KeyEvent.KEYCODE_CHANNEL_DOWN -> { emit("key", "prev"); return true }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onDestroy() {
        ui.removeCallbacks(ticker)
        RadioService.onEvent = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controller = null
        web.destroy()
        super.onDestroy()
    }

    private fun connect() {
        val token = SessionToken(this, ComponentName(this, RadioService::class.java))
        val f = MediaController.Builder(this, token).buildAsync()
        controllerFuture = f
        f.addListener({
            val c = try { f.get() } catch (e: Exception) { null } ?: return@addListener
            controller = c
            c.addListener(PlayerEvents())
            pending.forEach { it(c) }
            pending.clear()
        }, MoreExecutors.directExecutor())
    }

    private fun withController(block: (MediaController) -> Unit) {
        runOnUiThread {
            val c = controller
            if (c != null) block(c) else pending.add(block)
        }
    }

    private fun emit(ev: String, arg: String = "") {
        runOnUiThread {
            web.evaluateJavascript("window.__native&&window.__native(${JSONObject.quote(ev)},${JSONObject.quote(arg)})", null)
        }
    }

    private inner class PlayerEvents : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val c = controller ?: return
            if (isPlaying) {
                emit("playing")
                ui.removeCallbacks(ticker); ui.post(ticker)
            }
            else if (!c.playWhenReady || c.playbackState == Player.STATE_IDLE || c.playbackState == Player.STATE_ENDED) emit("pause")
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_BUFFERING) emit("waiting")
            if (state == Player.STATE_ENDED) emit("ended")
        }

        override fun onPlayerError(error: PlaybackException) {
            emit("error")
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            // rádio escolhida no carro ou na notificação: a app acompanha
            val id = mediaItem?.mediaId ?: return
            if (id != webStation) {
                webStation = id
                emit("station", id)
            }
        }
    }

    /** Funções chamadas pela parte web (window.RadioNative). */
    private inner class Bridge {
        @JavascriptInterface
        fun play(url: String, meta: String) {
            val o = try { JSONObject(meta) } catch (e: Exception) { JSONObject() }
            val id = o.optString("id", url)
            val name = o.optString("name", "Rádio")
            val logo = o.optString("logo", "")
            val pos = o.optLong("pos", 0L)
            if (!o.optBoolean("podcast", false))
                RadioService.sources[id] = RadioService.Src(name, o.optString("code", ""), o.optString("triton", ""), logo)
            val meta = if (o.optBoolean("podcast", false))
                Stations.episodeMeta(name, o.optString("artist", ""), logo)
            else Stations.metadata(name, logo)
            webStation = id
            withController { c ->
                c.setMediaItem(Stations.playable(id, url, meta, pos))
                c.prepare()
                c.play()
            }
        }

        @JavascriptInterface
        fun stop() {
            withController { c -> c.stop() }
        }

        @JavascriptInterface
        fun apps(json: String): String {
            val arr = org.json.JSONArray(json)
            val out = org.json.JSONArray()
            for (i in 0 until arr.length()) {
                val pkg = arr.getString(i)
                try { packageManager.getPackageInfo(pkg, 0); out.put(pkg) } catch (e: Exception) {}
            }
            return out.toString()
        }

        @JavascriptInterface
        fun openIn(pkg: String, url: String) {
            runOnUiThread {
                val uri = android.net.Uri.parse(url)
                val i = Intent(Intent.ACTION_VIEW, uri).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try { startActivity(i) } catch (e: Exception) {
                    try { startActivity(packageManager.getLaunchIntentForPackage(pkg) ?: Intent(Intent.ACTION_VIEW, uri)) } catch (e2: Exception) {}
                }
            }
        }

        /** Cores do tema do sistema (Android 12+), tiradas do papel de parede. */
        @JavascriptInterface
        fun colors(): String {
            if (android.os.Build.VERSION.SDK_INT < 31) return ""
            fun hex(id: Int) = String.format("#%06X", 0xFFFFFF and getColor(id))
            val o = JSONObject()
            o.put("a1", hex(android.R.color.system_accent1_400))
            o.put("a2", hex(android.R.color.system_accent2_400))
            o.put("a3", hex(android.R.color.system_accent3_400))
            o.put("a1d", hex(android.R.color.system_accent1_700))
            o.put("n", hex(android.R.color.system_neutral1_900))
            return o.toString()
        }

        @JavascriptInterface
        fun sleep(ms: Double) {
            val s = RadioService.instance
            if (s != null) s.sleep(ms.toLong()) else withController { _ -> RadioService.instance?.sleep(ms.toLong()) }
        }

        @JavascriptInterface
        fun getAlarm(): String = Alarm.get(this@MainActivity).toString()

        @JavascriptInterface
        fun setAlarm(json: String): String = Alarm.save(this@MainActivity, json)

        @JavascriptInterface
        fun alarmState(): String = JSONObject().put("ringing", RadioService.ringing).put("name", RadioService.ringName).toString()

        @JavascriptInterface
        fun alarmStop(stopRadio: Boolean) {
            RadioService.instance?.alarmStop(stopRadio)
            runOnUiThread { if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(false); setTurnScreenOn(false) } }
        }

        @JavascriptInterface
        fun snooze(min: Int) {
            RadioService.instance?.snooze(min)
            runOnUiThread { if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(false); setTurnScreenOn(false) } }
        }

        @JavascriptInterface
        fun castState(): String = RadioService.castDevice

        @JavascriptInterface
        fun isTv(): Boolean = tv

        @JavascriptInterface
        fun backupSave(name: String, data: String) {
            runOnUiThread { pendingBackup = data; try { saveDoc.launch(name) } catch (e: Exception) { emit("toast", "Não foi possível guardar a cópia.") } }
        }

        @JavascriptInterface
        fun backupOpen() {
            runOnUiThread { try { openDoc.launch(arrayOf("application/json", "text/plain", "application/octet-stream", "*/*")) } catch (e: Exception) {} }
        }

        /** Definições guardadas do lado nativo (despertador, equalizador, acerto da música). */
        @JavascriptInterface
        fun nativePrefs(): String {
            val p = getSharedPreferences("radio", MODE_PRIVATE)
            val o = JSONObject()
            p.getString("alarm", null)?.let { o.put("alarm", it) }
            p.getString("eq", null)?.let { o.put("eq", it) }
            if (p.contains("lagB")) o.put("lagB", p.getLong("lagB", 55000L))
            if (p.contains("lagO")) o.put("lagO", p.getLong("lagO", 16000L))
            return o.toString()
        }

        @JavascriptInterface
        fun setNativePrefs(json: String) {
            val o = try { JSONObject(json) } catch (e: Exception) { return }
            val e = getSharedPreferences("radio", MODE_PRIVATE).edit()
            if (o.has("alarm")) e.putString("alarm", o.getString("alarm"))
            if (o.has("eq")) e.putString("eq", o.getString("eq"))
            if (o.has("lagB")) e.putLong("lagB", o.getLong("lagB"))
            if (o.has("lagO")) e.putLong("lagO", o.getLong("lagO"))
            e.apply()
            val s = RadioService.instance
            if (o.has("eq")) s?.eqSet(o.getString("eq"))
            if (o.has("lagB") || o.has("lagO")) s?.setLag(o.optLong("lagB", 55000L), o.optLong("lagO", 16000L))
            if (o.has("alarm")) { if (JSONObject(o.getString("alarm")).optBoolean("on")) Alarm.restore(this@MainActivity) else Alarm.cancel(this@MainActivity) }
        }

        @JavascriptInterface
        fun eqInfo(): String = RadioService.instance?.eqInfo() ?: ""

        @JavascriptInterface
        fun eqSet(json: String) { RadioService.instance?.eqSet(json) }

        @JavascriptInterface
        fun setLag(bauer: Double, other: Double) {
            val s = RadioService.instance
            if (s != null) s.setLag(bauer.toLong(), other.toLong())
            else getSharedPreferences("radio", MODE_PRIVATE).edit().putLong("lagB", bauer.toLong()).putLong("lagO", other.toLong()).apply()
        }

        @JavascriptInterface
        fun version(): String = try {
            val p = packageManager.getPackageInfo(packageName, 0)
            "versão " + (p.versionName ?: "1.0") + " (" + (if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()) + ")"
        } catch (e: Exception) { "" }

        @JavascriptInterface
        fun battery() {
            runOnUiThread {
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                } catch (e: Exception) {}
            }
        }

        @JavascriptInterface
        fun cast() {
            runOnUiThread {
                try {
                    val cc = CastContext.getSharedInstance(this@MainActivity)
                    val themed = ContextThemeWrapper(this@MainActivity, androidx.appcompat.R.style.Theme_AppCompat)
                    if (cc.sessionManager.currentCastSession?.isConnected == true) {
                        MediaRouteControllerDialog(themed).show()
                    } else {
                        val d = MediaRouteChooserDialog(themed)
                        d.routeSelector = MediaRouteSelector.Builder()
                            .addControlCategory(CastMediaControlIntent.categoryForCast(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID))
                            .build()
                        d.show()
                    }
                } catch (e: Throwable) {
                    emit("toast", "Não foi possível procurar dispositivos (falta o Google Play Services?)")
                }
            }
        }

        @JavascriptInterface
        fun pause() {
            withController { c -> c.pause() }
        }

        @JavascriptInterface
        fun resume() {
            withController { c -> c.play() }
        }

        @JavascriptInterface
        fun seek(ms: Double) {
            withController { c -> c.seekTo(ms.toLong()) ; emit("time", "${ms.toLong()},${if (c.duration == C.TIME_UNSET) -1 else c.duration}") }
        }

        @JavascriptInterface
        fun speed(rate: Double) {
            withController { c -> c.setPlaybackSpeed(rate.toFloat()) }
        }

        @JavascriptInterface
        fun setNow(title: String, artist: String, art: String) {
            runOnUiThread { if (RadioService.appVisible) RadioService.instance?.updateNow(title, artist, art) }
        }

        @JavascriptInterface
        fun setStations(json: String) {
            Stations.save(this@MainActivity, json)
        }
    }
}
