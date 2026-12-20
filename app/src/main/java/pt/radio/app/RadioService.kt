package pt.radio.app

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import com.google.common.util.concurrent.MoreExecutors
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import androidx.core.app.NotificationCompat
import androidx.media3.cast.CastPlayer
import androidx.media3.cast.SessionAvailabilityListener
import androidx.media3.common.MimeTypes
import com.google.android.gms.cast.framework.CastContext
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * Leitor de rádio em segundo plano. Toca para a app no telemóvel e para o Android Auto,
 * mostra a notificação com os controlos e entrega ao carro a lista de rádios.
 */
class RadioService : MediaLibraryService() {

    companion object {
        @Volatile var instance: RadioService? = null
        const val WORKER = "https://radio-meta.foot4.workers.dev"
        // o som chega uns segundos depois de a rádio anunciar a música (ajustável nas Definições)
        @Volatile var LAG = 16000L
        @Volatile var LAG_BAUER = 55000L // na Bauer cada ligação começa com publicidade
        @Volatile var appVisible = false
        @Volatile var ringing = false
        @Volatile var ringName = ""
        @Volatile var castDevice = ""
        var onEvent: ((String, String) -> Unit)? = null
        val sources = ConcurrentHashMap<String, Src>()
    }

    data class Src(val name: String, val code: String, val triton: String, val logo: String = "")

    // ---------- música a tocar, lida pelo próprio serviço (app em segundo plano ou Android Auto) ----------
    private val artCache = ConcurrentHashMap<String, String>()
    private var nowGen = 0
    private val nowLoop = object : Runnable {
        override fun run() {
            ui.removeCallbacks(this)
            val item = active.currentMediaItem
            if (item == null || item.mediaId.startsWith("ep:") || !active.playWhenReady || appVisible) return
            val id = item.mediaId
            val url = item.localConfiguration?.uri?.toString() ?: item.requestMetadata.mediaUri?.toString() ?: ""
            val st = Stations.find(this@RadioService, id)
            val src = sources[id] ?: Src(st?.name ?: "", st?.code ?: "", st?.triton ?: "")
            val g = ++nowGen
            io.execute {
                val r = try { fetchNow(src, url) } catch (e: Exception) { null }
                ui.post {
                    if (g != nowGen || active.currentMediaItem?.mediaId != id || appVisible) return@post
                    if (r != null && System.currentTimeMillis() - streamAt > 6 * 60000) applyNow(r.first, r.second)
                    ui.postDelayed(this, 15000)
                }
            }
        }
    }

    fun kickNow() { ui.post { ui.removeCallbacks(nowLoop); ui.postDelayed(nowLoop, 1500) } }

    private fun get(u: String, timeout: Int = 12000): String {
        val c = URL(u).openConnection() as HttpURLConnection
        c.connectTimeout = timeout; c.readTimeout = timeout
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) RadioPT")
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    private fun jingle(artist: String, name: String): Boolean {
        val a = artist.lowercase().trim()
        return a.isEmpty() || Regex("^(radio |rádio )?(comercial|m80|cidade|smooth|rayo)\\b").containsMatchIn(a) || a == name.lowercase().trim()
    }

    /** Devolve (título, artista); título vazio = sem música (locução, publicidade). null = não se sabe. */
    private fun fetchNow(src: Src, url: String): Pair<String, String>? {
        if (src.code.isNotEmpty()) {
            val f = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            f.timeZone = java.util.TimeZone.getTimeZone("Europe/London")
            val p = "events/" + src.code + "/" + URLEncoder.encode(f.format(java.util.Date()), "UTF-8").replace("+", "%20") + "/20"
            val arr = org.json.JSONArray(get(WORKER + "/bauer?p=" + URLEncoder.encode(p, "UTF-8") + "&_=" + System.currentTimeMillis()))
            var best: org.json.JSONObject? = null; var bestAt = 0L
            for (i in 0 until arr.length()) {
                val e = arr.getJSONObject(i)
                val t = e.optString("nowPlayingTrack"); val a = e.optString("nowPlayingArtist")
                if (t.isEmpty() || jingle(a, src.name)) continue
                val at = f.parse(e.optString("nowPlayingTime"))?.time ?: continue
                if (at + LAG_BAUER > System.currentTimeMillis()) continue // ainda não chegou ao som
                if (at > bestAt) { bestAt = at; best = e }
            }
            val b = best ?: return Pair("", "")
            val dur = b.optString("nowPlayingDuration").toLongOrNull() ?: 240L
            return if (System.currentTimeMillis() < bestAt + LAG_BAUER + (dur + 75) * 1000) Pair(b.optString("nowPlayingTrack"), b.optString("nowPlayingArtist")) else Pair("", "")
        }
        if (src.triton.isNotEmpty()) {
            val x = get("https://np.tritondigital.com/public/nowplaying?mountName=" + URLEncoder.encode(src.triton, "UTF-8") + "&numberToFetch=8&eventType=track&_=" + System.currentTimeMillis())
            val info = Regex("<nowplaying-info[\\s\\S]*?</nowplaying-info>").findAll(x)
            for (m in info) {
                fun prop(n: String) = Regex("<property name=\"" + n + "\"[^>]*>(?:<!\\[CDATA\\[)?([\\s\\S]*?)(?:\\]\\]>)?</property>").find(m.value)?.groupValues?.get(1)?.trim() ?: ""
                val t = tc(prop("cue_title")); val a = tc(prop("track_artist_name"))
                if (t.isEmpty() || jingle(a, src.name)) continue
                val start = prop("cue_time_start").toLongOrNull() ?: 0L
                val dur = (prop("cue_time_duration").toLongOrNull() ?: 240000L)
                if (start > 0 && start + LAG > System.currentTimeMillis()) continue // ainda não chegou ao som
                return if (start == 0L || System.currentTimeMillis() < start + LAG + dur + 75000) Pair(t, a) else Pair("", "")
            }
            return Pair("", "")
        }
        if (url.contains(".m3u8")) return null
        val j = org.json.JSONObject(get(WORKER + "/meta?url=" + URLEncoder.encode(url, "UTF-8") + "&_=" + System.currentTimeMillis(), 15000))
        if (j.optBoolean("unchanged")) return null
        if (j.isNull("title")) return null
        return split(j.optString("title"))
    }

    private fun tc(x: String): String =
        if (x.isNotEmpty() && x == x.uppercase() && x.any { it.isLetter() })
            x.lowercase().split(" ").joinToString(" ") { w -> w.replaceFirstChar { it.titlecase() } } else x

    private fun split(raw: String): Pair<String, String> {
        val r = raw.trim()
        if (r.isEmpty() || r.startsWith("<") || r.startsWith("{")) return Pair("", "")
        val i = r.indexOf(" - ")
        return if (i > 0) Pair(r.substring(i + 3).trim(), r.substring(0, i).trim()) else Pair(r, "")
    }

    private fun applyNow(title: String, artist: String) {
        if (title.isEmpty()) { updateNow("", "", ""); return }
        val key = "$artist|$title".lowercase()
        val known = artCache[key]
        updateNow(title, artist, known ?: "")
        if (known == null) io.execute {
            val art = try { findArt(artist, title) } catch (e: Exception) { "" }
            artCache[key] = art
            if (art.isNotEmpty()) ui.post { if (!appVisible) updateNow(title, artist, art) }
        }
    }

    private fun findArt(artist: String, title: String): String {
        val a0 = artist.replace(Regex("\\s+(feat\\.?|ft\\.?|featuring|&|e|x|vs\\.?)\\s+.*$", RegexOption.IGNORE_CASE), "").replace(Regex(",.*$"), "").trim()
        var t = title.replace(Regex("\\s*[(\\[].*?[)\\]]\\s*"), " ").replace(Regex("\\s+-\\s+.*$"), "")
            .replace(Regex("\\b(feat\\.?|ft\\.?|featuring)\\b.*$", RegexOption.IGNORE_CASE), "").trim()
        val t2 = if (t.any { it.isLowerCase() }) t.replace(Regex("(\\s+[\\p{Lu}0-9'’.]{2,})+$"), "").trim() else t
        for (tt in listOf(t, t2).distinct().filter { it.isNotEmpty() }) {
            val q = URLEncoder.encode("$a0 $tt".trim(), "UTF-8")
            try {
                val r = org.json.JSONObject(get("https://itunes.apple.com/search?media=music&entity=song&country=PT&limit=1&term=$q", 8000)).optJSONArray("results")
                val a = r?.optJSONObject(0)?.optString("artworkUrl100") ?: ""
                if (a.isNotEmpty()) return a.replace("100x100bb", "600x600bb")
            } catch (e: Exception) {}
            try {
                val d = org.json.JSONObject(get("https://api.deezer.com/search?limit=1&q=$q", 8000)).optJSONArray("data")
                val c = d?.optJSONObject(0)?.optJSONObject("album")?.optString("cover_xl") ?: ""
                if (c.isNotEmpty()) return c
            } catch (e: Exception) {}
        }
        // sem capa: foto do artista; se nem isso, fica o logótipo da rádio
        try {
            val d = org.json.JSONObject(get("https://api.deezer.com/search/artist?limit=1&q=" + URLEncoder.encode(a0, "UTF-8"), 8000)).optJSONArray("data")
            val x = d?.optJSONObject(0)
            if (x != null && x.optString("name").equals(a0, true)) {
                val p = x.optString("picture_xl")
                if (p.isNotEmpty() && !p.contains("/artist//")) return p
            }
        } catch (e: Exception) {}
        return ""
    }

    // músicas que vêm dentro do próprio som (ICY ou ID3)
    @Volatile var streamAt = 0L // última vez que a música veio dentro do próprio som (sincronizada)

    private fun xmlTag(x: String, key: String): String =
        Regex("<([A-Z_]*" + key + "[A-Z_]*)>\\s*(?:<!\\[CDATA\\[)?([^<\\]]*)").find(x)?.groupValues?.get(2)?.trim() ?: ""

    /** Músicas que vêm dentro do próprio som: ICY, ID3 simples ou o XML "RadioInfo" das rádios portuguesas. */
    private fun inStream(md: androidx.media3.common.Metadata) {
        val id = player.currentMediaItem?.mediaId ?: return
        if (id.startsWith("ep:")) return
        var t = ""; var a = ""; var art = ""; var xml = false
        for (i in 0 until md.length()) {
            val e = md.get(i)
            if (e is androidx.media3.extractor.metadata.icy.IcyInfo) { val p = split(e.title ?: ""); t = p.first; a = p.second }
            if (e is androidx.media3.extractor.metadata.id3.TextInformationFrame) {
                val v = (e.values.firstOrNull() ?: "").trim()
                if (v.startsWith("<")) {
                    xml = true
                    val tt = xmlTag(v, "TITLE_NAME").ifEmpty { xmlTag(v, "SONG_NAME") }
                    val aa = xmlTag(v, "DALET_ARTIST_NAME").ifEmpty { xmlTag(v, "ARTIST_NAME") }
                    if (tt.isNotEmpty()) { t = tt; a = aa; art = xmlTag(v, "ALBUM_IMAGE").let { if (it.startsWith("http")) it else "" } }
                } else if (!xml) {
                    if (e.id == "TIT2") t = v else if (e.id == "TPE1") a = v
                }
            }
        }
        if (t.isEmpty() || t.startsWith("<")) return
        val src = sources[id] ?: Stations.find(this, id)?.let { Src(it.name, it.code, it.triton, it.logo) }
        // rádios com serviço próprio (Bauer, Triton): o que vem dentro do som fica parado na
        // música do início da ligação, por isso manda sempre o serviço
        if (src != null && (src.code.isNotEmpty() || src.triton.isNotEmpty())) return
        if (a.isNotEmpty() && jingle(a, src?.name ?: "")) return
        streamAt = System.currentTimeMillis()
        if (appVisible) onEvent?.invoke("meta", org.json.JSONObject().put("title", tc(t)).put("artist", tc(a)).put("art", art).toString())
        else applyNow(tc(t), tc(a))
    }

    private data class Ep(val url: String, val title: String, val pod: String, val art: String)
    private val episodes = ConcurrentHashMap<String, Ep>()
    private val io = MoreExecutors.listeningDecorator(Executors.newCachedThreadPool())
    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("radio", Context.MODE_PRIVATE) }

    // guarda onde ficaste em cada episódio, para retomar
    private val saver = object : Runnable {
        override fun run() {
            savePos()
            if (player.isPlaying) ui.postDelayed(this, 5000)
        }
    }

    private fun savePos() {
        val item = player.currentMediaItem ?: return
        if (!item.mediaId.startsWith("ep:")) return
        val pos = player.currentPosition
        if (pos > 0) prefs.edit().putLong("pos:" + item.mediaId, pos).apply()
    }

    private lateinit var player: ExoPlayer
    private var session: MediaLibrarySession? = null

    // rádios escolhidas no carro: endereços alternativos se um falhar
    private var fallbackId: String? = null
    private var fallbackUrls: List<String> = emptyList()
    private var fallbackIndex = 0
    private var lastNow = ""

    override fun onCreate() {
        super.onCreate()
        watchOutputs()
        instance = this
        val attrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        val rf = object : androidx.media3.exoplayer.DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): androidx.media3.exoplayer.audio.AudioSink =
                androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                    .setAudioProcessors(arrayOf(eqProc))
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .build()
        }
        player = ExoPlayer.Builder(this, rf)
            .setAudioAttributes(attrs, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                tryNextUrl()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                ui.removeCallbacks(saver)
                if (isPlaying) ui.postDelayed(saver, 5000) else savePos()
                if (isPlaying && !appVisible) kickNow()
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) { nowGen++; streamAt = 0L; if (!appVisible) kickNow() }
                if (mediaItem != null) saveLast(mediaItem)
            }



            override fun onMetadata(metadata: androidx.media3.common.Metadata) {
                inStream(metadata)
            }
        })
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        // o sistema (notificação, ilha, Android Auto) vê só a informação que a app escolhe,
        // e não o texto em bruto que algumas rádios metem dentro do som (ex.: XML da Comercial)
        local = object : androidx.media3.common.ForwardingPlayer(player) {
            override fun getMediaMetadata(): androidx.media3.common.MediaMetadata =
                player.currentMediaItem?.mediaMetadata ?: androidx.media3.common.MediaMetadata.EMPTY
        }
        session = MediaLibrarySession.Builder(this, local, LibraryCallback())
            .setSessionActivity(open)
            .build()
        LAG = prefs.getLong("lagO", LAG); LAG_BAUER = prefs.getLong("lagB", LAG_BAUER)
        setupEq()
        try {
            val cc = CastContext.getSharedInstance(this)
            castPlayer = CastPlayer(cc, CastConverter()).also { cp ->
                cp.setSessionAvailabilityListener(object : SessionAvailabilityListener {
                    override fun onCastSessionAvailable() {
                        castDevice = cc.sessionManager.currentCastSession?.castDevice?.friendlyName ?: "TV"
                        switchTo(cp); onEvent?.invoke("cast", castDevice)
                    }
                    override fun onCastSessionUnavailable() {
                        castDevice = ""; switchTo(local); onEvent?.invoke("cast", "")
                    }
                })
                // a TV recusou (formato que o Chromecast não aceita): continuar no telemóvel
                cp.addListener(object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) {
                        castFailed = true
                        onEvent?.invoke("toast", "Esta rádio não dá para transmitir. Continua a tocar no telemóvel.")
                        try { cc.sessionManager.endCurrentSession(true) } catch (e: Exception) {}
                    }
                })
                if (cp.isCastSessionAvailable) {
                    castDevice = cc.sessionManager.currentCastSession?.castDevice?.friendlyName ?: "TV"
                    switchTo(cp)
                }
            }
        } catch (e: Throwable) { castPlayer = null }
    }

    // ---------- transmitir (Chromecast) ----------
    private var castPlayer: CastPlayer? = null
    private lateinit var local: Player
    val active: Player get() = session?.player ?: player

    private fun castable(item: MediaItem): MediaItem {
        val r = if (item.localConfiguration == null) resolve(item) else item
        val uri = r.localConfiguration?.uri?.toString() ?: return r
        val mime = r.localConfiguration?.mimeType ?: if (uri.contains(".m3u8")) MimeTypes.APPLICATION_M3U8 else MimeTypes.AUDIO_MPEG
        val b = r.buildUpon().setMimeType(mime)
        if (!r.mediaId.startsWith("ep:")) {
            // na TV mostra-se a rádio (a música não é atualizada lá)
            val st = Stations.find(this, r.mediaId)
            val name = st?.name ?: (r.mediaMetadata.station?.toString() ?: r.mediaMetadata.title?.toString() ?: "Rádio")
            val logo = st?.logo?.ifEmpty { null } ?: sources[r.mediaId]?.logo ?: ""
            b.setMediaMetadata(Stations.metadata(name, logo))
        }
        return b.build()
    }

    // o último que se pediu para tocar (a TV pode ainda mostrar o anterior se recusou o novo)
    private var wantedItem: MediaItem? = null
    private var castFailed = false

    private fun switchTo(target: Player) {
        val s = session ?: return
        val from = s.player
        if (from === target) return
        val fromCast = from === castPlayer
        val item = if (fromCast && wantedItem != null) wantedItem else from.currentMediaItem
        val pos = if (fromCast && item?.mediaId != from.currentMediaItem?.mediaId) C.TIME_UNSET else from.currentPosition
        // episódio que já acabou na TV: não recomeçar sozinho no telemóvel
        val ended = from.playbackState == Player.STATE_ENDED && item?.mediaId == from.currentMediaItem?.mediaId
        val play = castFailed || (from.playWhenReady && !ended)
        castFailed = false
        from.stop()
        s.player = target
        if (item != null) {
            val it2 = castable(item)
            if (item.mediaId.startsWith("ep:") && pos != C.TIME_UNSET) target.setMediaItem(it2, pos) else target.setMediaItem(it2)
            target.prepare()
            target.playWhenReady = play
        }
    }

    // ---------- equalizador ----------
    private val eqProc = EqProcessor()

    private fun setupEq() { applyEq() }

    private fun eqPrefs() = try { org.json.JSONObject(prefs.getString("eq", "{}") ?: "{}") } catch (x: Exception) { org.json.JSONObject() }

    private fun wanted(o: org.json.JSONObject): IntArray {
        val p = o.optInt("preset", -1)
        if (p >= 0 && p < EqProcessor.PRESETS.size) return IntArray(EqProcessor.FREQS.size) { EqProcessor.PRESETS[p].second[it] * 100 }
        val lv = o.optJSONArray("levels")
        return IntArray(EqProcessor.FREQS.size) { i -> if (lv != null && i < lv.length()) lv.optInt(i) else 0 }
    }

    private fun applyEq() {
        val o = eqPrefs()
        eqProc.set(o.optBoolean("on", false), wanted(o))
    }

    fun eqInfo(): String {
        val o = eqPrefs()
        val w = wanted(o)
        val freqs = org.json.JSONArray(); val levels = org.json.JSONArray(); val presets = org.json.JSONArray()
        for (i in EqProcessor.FREQS.indices) { freqs.put(EqProcessor.FREQS[i]); levels.put(w[i]) }
        for (p in EqProcessor.PRESETS) presets.put(p.first)
        return org.json.JSONObject().put("on", o.optBoolean("on", false)).put("preset", o.optInt("preset", -1))
            .put("min", EqProcessor.MIN_MB).put("max", EqProcessor.MAX_MB).put("freqs", freqs).put("levels", levels).put("presets", presets).toString()
    }

    fun eqSet(json: String) {
        val n = try { org.json.JSONObject(json) } catch (x: Exception) { return }
        val o = try { org.json.JSONObject(prefs.getString("eq", "{}") ?: "{}") } catch (x: Exception) { org.json.JSONObject() }
        for (k in n.keys()) o.put(k, n.get(k))
        if (!n.has("preset") && n.optBoolean("on")) { if (!o.has("preset")) o.put("preset", 0) }
        if (n.has("preset") && n.optInt("preset", -1) < 0 && !n.has("levels")) o.remove("levels")
        prefs.edit().putString("eq", o.toString()).apply()
        applyEq()
    }

    fun setLag(bauer: Long, other: Long) {
        LAG_BAUER = bauer; LAG = other
        prefs.edit().putLong("lagB", bauer).putLong("lagO", other).apply()
    }

    // última rádio, para retomar pelo Bluetooth, auscultadores ou Android Auto
    private fun saveLast(item: MediaItem) {
        if (item.mediaId.startsWith("ep:")) return
        val uri = item.localConfiguration?.uri?.toString() ?: item.requestMetadata.mediaUri?.toString() ?: return
        val st = Stations.find(this, item.mediaId)
        val o = org.json.JSONObject().put("id", item.mediaId).put("url", uri)
            .put("name", st?.name ?: item.mediaMetadata.station?.toString() ?: item.mediaMetadata.title?.toString() ?: "Rádio")
            .put("logo", st?.logo ?: sources[item.mediaId]?.logo ?: "")
        prefs.edit().putString("lastItem", o.toString()).apply()
    }

    fun lastItem(): MediaItem? {
        val o = try { org.json.JSONObject(prefs.getString("lastItem", "") ?: "") } catch (e: Exception) { return null }
        val id = o.optString("id"); val url = o.optString("url")
        if (id.isEmpty() || url.isEmpty()) return null
        return Stations.playable(id, url, Stations.metadata(o.optString("name"), o.optString("logo")))
    }

    // ---------- desligar o carro / auscultadores: parar em vez de passar para o altifalante ----------
    private var carType = -1
    private val carObserver = androidx.lifecycle.Observer<Int> { t ->
        val was = carType; carType = t
        if (was > 0 && t == androidx.car.app.connection.CarConnection.CONNECTION_TYPE_NOT_CONNECTED) pauseLocal("car")
    }
    private val deviceCb = object : android.media.AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removed: Array<out android.media.AudioDeviceInfo>) {
            val ext = removed.any { d -> d.isSink && d.type in setOf(
                android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                android.media.AudioDeviceInfo.TYPE_USB_DEVICE, android.media.AudioDeviceInfo.TYPE_USB_ACCESSORY,
                android.media.AudioDeviceInfo.TYPE_USB_HEADSET, android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
                android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES, android.media.AudioDeviceInfo.TYPE_BUS,
                26 /* BLE headset */, 27 /* BLE speaker */) }
            if (ext) pauseLocal("device")
        }
    }
    private fun watchOutputs() {
        try { getSystemService(AudioManager::class.java).registerAudioDeviceCallback(deviceCb, ui) } catch (e: Throwable) {}
        try { androidx.car.app.connection.CarConnection(this).type.observeForever(carObserver) } catch (e: Throwable) {}
    }
    private fun unwatchOutputs() {
        try { getSystemService(AudioManager::class.java).unregisterAudioDeviceCallback(deviceCb) } catch (e: Throwable) {}
        try { androidx.car.app.connection.CarConnection(this).type.removeObserver(carObserver) } catch (e: Throwable) {}
    }
    private fun pauseLocal(why: String) {
        ui.post {
            if (castPlayer == null || active !== castPlayer) if (player.playWhenReady && !ringing) {
                player.pause()
                onEvent?.invoke("toast", if (why == "car") "Pausado: o telemóvel desligou-se do carro." else "Pausado: o som saiu dos auscultadores ou do carro.")
            }
        }
    }

    // ---------- temporizador ----------
    private val sleeper = Runnable { active.pause(); onEvent?.invoke("sleepdone", "") }
    fun sleep(ms: Long) { ui.post { ui.removeCallbacks(sleeper); if (ms > 0) ui.postDelayed(sleeper, ms) } }

    // ---------- despertador ----------
    private var ringtone: Ringtone? = null
    private var ramp = 0f
    private val ramper = object : Runnable {
        override fun run() {
            ramp = minOf(1f, ramp + 0.05f)
            player.volume = ramp
            if (ramp < 1f && ringing) ui.postDelayed(this, 3000)
        }
    }
    private val watchdog = Runnable {
        if (ringing && !active.isPlaying) try {
            val u = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ringtone = RingtoneManager.getRingtone(this, u)?.also { r ->
                if (android.os.Build.VERSION.SDK_INT >= 28) r.isLooping = true
                r.play()
            }
        } catch (e: Exception) {}
    }

    private fun alarmNotification(name: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (android.os.Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel("alarm") == null)
            nm.createNotificationChannel(NotificationChannel("alarm", "Despertador", NotificationManager.IMPORTANCE_HIGH))
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val full = PendingIntent.getActivity(this, 73, Intent(this, MainActivity::class.java).setAction(Alarm.ACTION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags)
        val stop = PendingIntent.getService(this, 74, Intent(this, RadioService::class.java).setAction(Alarm.STOP), flags)
        val snz = PendingIntent.getService(this, 75, Intent(this, RadioService::class.java).setAction(Alarm.SNOOZE), flags)
        return NotificationCompat.Builder(this, "alarm")
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("Despertador")
            .setContentText(name)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setFullScreenIntent(full, true)
            .setContentIntent(full)
            .setOngoing(true)
            .addAction(0, "Adiar 10 min", snz)
            .addAction(0, "Desligar", stop)
            .build()
    }

    private fun ring() {
        val o = Alarm.get(this)
        val st = o.optJSONObject("st") ?: return
        val urls = st.optJSONArray("urls")
        val list = if (urls == null) emptyList() else (0 until urls.length()).map { urls.getString(it) }
        val id = st.optString("id")
        val name = st.optString("name", "Rádio")
        ringing = true; ringName = name
        try { startForeground(77, alarmNotification(name)) } catch (e: Exception) {}
        if (o.optLong("snooze", 0L) > 0) { o.remove("snooze") }
        Alarm.fired(this)
        sources[id] = Src(name, st.optString("code"), st.optString("triton"), st.optString("logo"))
        // som audível mesmo que o volume esteja quase a zero
        try {
            val am = getSystemService(AudioManager::class.java)
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (am.getStreamVolume(AudioManager.STREAM_MUSIC) < max * 2 / 5) am.setStreamVolume(AudioManager.STREAM_MUSIC, max * 2 / 5, 0)
        } catch (e: Exception) {}
        if (castPlayer != null && session?.player === castPlayer) switchTo(local)
        if (list.isNotEmpty()) {
            fallbackId = id; fallbackUrls = list; fallbackIndex = 0
            ramp = if (o.optBoolean("ramp", true)) 0.1f else 1f
            player.volume = ramp
            player.setMediaItem(Stations.playable(id, list[0], Stations.metadata(name, st.optString("logo"))))
            player.prepare(); player.play()
            ui.removeCallbacks(ramper); if (ramp < 1f) ui.postDelayed(ramper, 3000)
        }
        ui.removeCallbacks(watchdog); ui.postDelayed(watchdog, 30000)
        val info = org.json.JSONObject().put("name", name).toString()
        onEvent?.invoke("alarm", info)
        try {
            startActivity(Intent(this, MainActivity::class.java).setAction(Alarm.ACTION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {}
    }

    fun alarmStop(stopRadio: Boolean) {
        ui.post {
            ringing = false
            ui.removeCallbacks(ramper); ui.removeCallbacks(watchdog)
            player.volume = 1f
            try { ringtone?.stop() } catch (e: Exception) {}
            ringtone = null
            if (stopRadio) player.pause()
            getSystemService(NotificationManager::class.java).cancel(77)
            onEvent?.invoke("alarmoff", "")
        }
    }

    fun snooze(min: Int) { alarmStop(true); Alarm.snooze(this, min) }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val r = super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            Alarm.ACTION -> ring()
            Alarm.STOP -> alarmStop(true)
            Alarm.SNOOZE -> snooze(10)
        }
        return r
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!active.playWhenReady || active.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        instance = null
        ui.removeCallbacks(saver)
        ui.removeCallbacks(nowLoop)
        ui.removeCallbacks(sleeper); ui.removeCallbacks(ramper); ui.removeCallbacks(watchdog)
        unwatchOutputs()
        try { ringtone?.stop() } catch (e: Exception) {}
        castPlayer?.setSessionAvailabilityListener(null)
        castPlayer?.release()
        io.shutdown()
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }

    /** A app no telemóvel diz qual a música a tocar: aparece na notificação e no ecrã do carro. */
    fun updateNow(title: String, artist: String, art: String) {
        val key = "$title|$artist|$art"
        // na TV não se mexe: voltar a enviar a emissão faz repetir anúncios e saltar a música
        if (castPlayer != null && active === castPlayer) return
        if (key == lastNow || player.mediaItemCount == 0 || active === castPlayer) return
        lastNow = key
        val item = player.currentMediaItem ?: return
        val st = Stations.find(this, item.mediaId)
        val name = st?.name ?: (item.mediaMetadata.station?.toString() ?: "")
        val logo = st?.logo ?: ""
        val meta = Stations.metadata(name, logo, title, artist, art)
        player.replaceMediaItem(player.currentMediaItemIndex, item.buildUpon().setMediaMetadata(meta).build())
        // capa com o logótipo da rádio no canto (carro, notificação, ilha): o nome não cabe ao lado do artista
        if (logo.isNotEmpty() && title.isNotEmpty()) {
            val myKey = key
            val ck = "$art|$logo"
            val cached = badgeCache.get(ck)
            if (cached != null) setArtData(myKey, cached)
            else io.execute {
                val b = try { compose(art, logo) } catch (e: Throwable) { null }
                if (b != null) { badgeCache.put(ck, b); ui.post { setArtData(myKey, b) } }
            }
        }
    }

    private val badgeCache = android.util.LruCache<String, ByteArray>(16)

    private fun setArtData(forKey: String, bytes: ByteArray) {
        if (lastNow != forKey || active === castPlayer) return
        val item = player.currentMediaItem ?: return
        val m = item.mediaMetadata.buildUpon().setArtworkData(bytes, androidx.media3.common.MediaMetadata.PICTURE_TYPE_FRONT_COVER).setArtworkUri(null).build()
        player.replaceMediaItem(player.currentMediaItemIndex, item.buildUpon().setMediaMetadata(m).build())
    }

    private fun bitmap(u: String): android.graphics.Bitmap? = try {
        val c = URL(u).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 10000; c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) RadioPT")
        c.inputStream.use { android.graphics.BitmapFactory.decodeStream(it) }
    } catch (e: Exception) { null }

    private fun compose(art: String, logo: String): ByteArray? {
        val lg = bitmap(logo) ?: return null
        val base = if (art.isNotEmpty()) bitmap(art) else null
        val S = 640
        val out = android.graphics.Bitmap.createBitmap(S, S, android.graphics.Bitmap.Config.ARGB_8888)
        val cv = android.graphics.Canvas(out)
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG)
        fun cover(b: android.graphics.Bitmap, dst: android.graphics.RectF) {
            val s = maxOf(dst.width() / b.width, dst.height() / b.height)
            val w = dst.width() / s; val h = dst.height() / s
            val l = (b.width - w) / 2; val t = (b.height - h) / 2
            cv.drawBitmap(b, android.graphics.Rect(l.toInt(), t.toInt(), (l + w).toInt(), (t + h).toInt()), dst, p)
        }
        fun contain(b: android.graphics.Bitmap, dst: android.graphics.RectF) {
            val s = minOf(dst.width() / b.width, dst.height() / b.height)
            val w = b.width * s; val h = b.height * s
            cv.drawBitmap(b, null, android.graphics.RectF(dst.centerX() - w / 2, dst.centerY() - h / 2, dst.centerX() + w / 2, dst.centerY() + h / 2), p)
        }
        val square = lg.width.toFloat() / lg.height in 0.9f..1.1f
        if (base != null) {
            cover(base, android.graphics.RectF(0f, 0f, S.toFloat(), S.toFloat()))
            // selo: logótipo arredondado em baixo à esquerda
            val bs = 190f; val m = 26f
            val r = android.graphics.RectF(m, S - m - bs, m + bs, S - m)
            val sh = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = 0x66000000; maskFilter = android.graphics.BlurMaskFilter(18f, android.graphics.BlurMaskFilter.Blur.NORMAL) }
            cv.drawRoundRect(android.graphics.RectF(r.left, r.top + 6, r.right, r.bottom + 6), 40f, 40f, sh)
            cv.save()
            val path = android.graphics.Path().apply { addRoundRect(r, 40f, 40f, android.graphics.Path.Direction.CW) }
            cv.clipPath(path)
            cv.drawColor(android.graphics.Color.WHITE)
            if (square) cover(lg, r) else contain(lg, android.graphics.RectF(r.left + 14, r.top + 14, r.right - 14, r.bottom - 14))
            cv.restore()
        } else {
            cv.drawColor(0xFF1D1933.toInt())
            val r = android.graphics.RectF(S * 0.2f, S * 0.2f, S * 0.8f, S * 0.8f)
            cv.save()
            cv.clipPath(android.graphics.Path().apply { addRoundRect(r, 60f, 60f, android.graphics.Path.Direction.CW) })
            cv.drawColor(android.graphics.Color.WHITE)
            if (square) cover(lg, r) else contain(lg, android.graphics.RectF(r.left + 30, r.top + 30, r.right - 30, r.bottom - 30))
            cv.restore()
        }
        val bo = java.io.ByteArrayOutputStream()
        out.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, bo)
        return bo.toByteArray()
    }

    private fun tryNextUrl() {
        val id = fallbackId ?: return
        val cur = player.currentMediaItem ?: return
        if (cur.mediaId != id || fallbackIndex >= fallbackUrls.size - 1) return
        fallbackIndex++
        player.setMediaItem(Stations.playable(id, fallbackUrls[fallbackIndex], cur.mediaMetadata))
        player.prepare()
        player.play()
    }

    /** Transforma o pedido (do carro ou do telemóvel) num item com endereço para tocar. */
    private fun resolve(item: MediaItem): MediaItem {
        lastNow = ""
        val uri = item.requestMetadata.mediaUri ?: item.localConfiguration?.uri
        if (uri != null) {
            fallbackId = null
            return Stations.playable(item.mediaId, uri.toString(), item.mediaMetadata)
        }
        episodes[item.mediaId]?.let { e ->
            fallbackId = null
            return Stations.playable(item.mediaId, e.url, Stations.episodeMeta(e.title, e.pod, e.art))
        }
        val st = Stations.find(this, item.mediaId) ?: return item
        if (st.urls.isEmpty()) return item
        fallbackId = st.id
        fallbackUrls = st.urls
        fallbackIndex = 0
        return Stations.playable(st.id, st.urls[0], Stations.metadata(st.name, st.logo))
    }

    /** Episódios mais recentes de um podcast seguido (para o Android Auto). */
    private fun fetchEpisodes(podId: String): List<MediaItem> {
        val st = Stations.find(this, "pod:$podId")
        val feed = st?.urls?.firstOrNull() ?: ""
        val u = WORKER + "/pod?id=" + podId + (if (feed.isNotEmpty()) "&feed=" + URLEncoder.encode(feed, "UTF-8") else "")
        val conn = URL(u).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        val txt = conn.inputStream.bufferedReader().use { it.readText() }
        val j = org.json.JSONObject(txt)
        val name = j.optString("name", st?.name ?: "")
        val art = j.optString("art", st?.logo ?: "")
        val arr = j.getJSONArray("episodes")
        return (0 until minOf(arr.length(), 40)).map { i ->
            val e = arr.getJSONObject(i)
            val id = "ep:" + e.getString("id")
            val ea = e.optString("art", "").ifEmpty { art }
            val title = e.optString("title", "")
            episodes[id] = Ep(e.getString("url"), title, name, ea)
            MediaItem.Builder().setMediaId(id).setMediaMetadata(Stations.episodeMeta(title, name, ea)).build()
        }
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {
        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(LibraryResult.ofItem(Stations.root(), params))

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            if (parentId.startsWith("pod:")) {
                val podId = parentId.removePrefix("pod:")
                return io.submit<LibraryResult<ImmutableList<MediaItem>>> {
                    try {
                        LibraryResult.ofItemList(ImmutableList.copyOf(fetchEpisodes(podId)), params)
                    } catch (e: Exception) {
                        LibraryResult.ofError(LibraryResult.RESULT_ERROR_IO)
                    }
                }
            }
            return Futures.immediateFuture(
                LibraryResult.ofItemList(ImmutableList.copyOf(Stations.children(this@RadioService, parentId)), params)
            )
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> {
            episodes[mediaId]?.let { e ->
                val epItem = MediaItem.Builder().setMediaId(mediaId).setMediaMetadata(Stations.episodeMeta(e.title, e.pod, e.art)).build()
                return Futures.immediateFuture(LibraryResult.ofItem(epItem, null))
            }
            val st = Stations.find(this@RadioService, mediaId)
                ?: return Futures.immediateFuture(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE))
            val item = MediaItem.Builder().setMediaId(st.id).setMediaMetadata(Stations.metadata(st.name, st.logo)).build()
            return Futures.immediateFuture(LibraryResult.ofItem(item, null))
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> =
            Futures.immediateFuture(mediaItems.map { resolve(it) }.toMutableList().also { l -> l.firstOrNull()?.let { wantedItem = it } })

        // episódios começam onde ficaste
        // o Android Auto desligou-se (carro desligado ou cabo tirado): parar, não passar para o altifalante
        override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
            val pkg = controller.packageName
            if (pkg.contains("gearhead") || pkg.contains("android.car") || pkg.contains("projection")) pauseLocal("car")
        }

        // botão "tocar" do Bluetooth, auscultadores ou do carro sem nada escolhido: a última rádio
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val it = lastItem() ?: return Futures.immediateFailedFuture(UnsupportedOperationException())
            return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(listOf(it), 0, C.TIME_UNSET))
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val first = mediaItems.firstOrNull()
            var pos = startPositionMs
            if (first != null && first.mediaId.startsWith("ep:")) {
                val asked = first.requestMetadata.extras?.getLong("pos", 0L) ?: 0L
                pos = if (asked > 0) asked else prefs.getLong("pos:" + first.mediaId, 0L)
                if (pos <= 0) pos = C.TIME_UNSET
            }
            val items = mediaItems.map { resolve(it) }
            wantedItem = items.getOrNull(if (startIndex == C.INDEX_UNSET) 0 else startIndex)
            return Futures.immediateFuture(
                MediaSession.MediaItemsWithStartPosition(items, if (startIndex == C.INDEX_UNSET) 0 else startIndex, pos)
            )
        }
    }
}
