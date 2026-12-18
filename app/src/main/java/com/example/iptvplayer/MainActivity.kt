package com.example.iptvplayer

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.text.InputType
import android.util.LruCache
import android.util.Rational
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.concurrent.Semaphore

class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var playerView: PlayerView
    private var player: ExoPlayer? = null
    private var currentUrl: String? = null
    private var retry = 0
    private var bufProfile = 1
    private var maxQuality = false
    private var tunneling = false
    private var stalls = 0
    private var everReady = false
    private var seeking = false
    private var muted = false
    private var playReqAt = 0L
    private var ffMs = -1L
    private var ffSum = 0L
    private var ffCount = 0
    private var decName = ""
    private var lastCpuMs = 0L
    private var lastWallMs = 0L
    private var cpuPct = 0

    // ---- Poster kuculturme: dev resimleri TV'ye gitmeden once kucult ----
    private class Img(val bytes: ByteArray, val mime: String)

    private val imgCache = object : LruCache<String, Img>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Img): Int = value.bytes.size
    }
    private val imgBusy = Semaphore(4)
    private val maxImgSide = 640

    private fun slimImage(url: String): WebResourceResponse? {
        val hit = imgCache.get(url)
        if (hit != null) return WebResourceResponse(hit.mime, null, ByteArrayInputStream(hit.bytes))
        var conn: HttpURLConnection? = null
        imgBusy.acquire()
        try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 10000
            conn.setRequestProperty("User-Agent", UA)
            if (conn.responseCode != 200) return null
            val raw = conn.inputStream.use { it.readBytes() }
            val bounds = BitmapFactory.Options()
            bounds.inJustDecodeBounds = true
            BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            val type = bounds.outMimeType ?: return null
            if (w <= 0 || h <= 0) return null
            if (type != "image/jpeg" && type != "image/png" && type != "image/webp") return null
            val side = maxOf(w, h)
            val out: Img
            if (side <= maxImgSide) {
                out = Img(raw, type)
            } else {
                var sample = 1
                while (side / (sample * 2) >= maxImgSide) sample *= 2
                val opts = BitmapFactory.Options()
                opts.inSampleSize = sample
                val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size, opts) ?: return null
                val k = maxImgSide.toFloat() / maxOf(bmp.width, bmp.height).toFloat()
                val fin = if (k < 1f) {
                    Bitmap.createScaledBitmap(
                        bmp,
                        maxOf(1, (bmp.width * k).toInt()),
                        maxOf(1, (bmp.height * k).toInt()),
                        true
                    )
                } else bmp
                val keepPng = type == "image/png" && fin.hasAlpha()
                val bos = ByteArrayOutputStream()
                fin.compress(
                    if (keepPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG,
                    82,
                    bos
                )
                if (fin !== bmp) fin.recycle()
                bmp.recycle()
                out = Img(bos.toByteArray(), if (keepPng) "image/png" else "image/jpeg")
            }
            imgCache.put(url, out)
            return WebResourceResponse(out.mime, null, ByteArrayInputStream(out.bytes))
        } finally {
            conn?.disconnect()
            imgBusy.release()
        }
    }

    // ---- Web -> Android koprusu ----
    inner class Bridge {
        // CORS'a takilmadan Xtream/M3U istekleri
        @JavascriptInterface
        fun get(url: String, cb: String) {
            Thread {
                var ok = true
                var body = ""
                try {
                    val c = URL(url).openConnection() as HttpURLConnection
                    c.connectTimeout = 15000
                    c.readTimeout = 60000
                    c.instanceFollowRedirects = true
                    c.setRequestProperty("User-Agent", UA)
                    if (c.responseCode !in 200..299) throw Exception("HTTP ${c.responseCode}")
                    body = c.inputStream.bufferedReader().use { it.readText() }
                } catch (e: Exception) {
                    ok = false
                    body = e.message ?: "hata"
                }
                js("window['$cb']($ok, ${JSONObject.quote(body)})")
            }.start()
        }

        // Buyuk listeler: WebView'a yazi olarak degil dosya olarak aktarilir (TV'yi kilitlemez)
        @JavascriptInterface
        fun cachePath(url: String): String {
            val f = File(cacheDir, "api_" + Integer.toHexString(url.hashCode()) + ".json")
            return if (f.exists() && f.length() > 2) f.absolutePath else ""
        }

        @JavascriptInterface
        fun fetchFile(url: String, cb: String) {
            Thread {
                try {
                    val c = URL(url).openConnection() as HttpURLConnection
                    c.connectTimeout = 15000
                    c.readTimeout = 90000
                    c.instanceFollowRedirects = true
                    c.setRequestProperty("User-Agent", UA)
                    if (c.responseCode !in 200..299) throw Exception("HTTP ${c.responseCode}")
                    val f = File(cacheDir, "api_" + Integer.toHexString(url.hashCode()) + ".json")
                    val tmp = File(cacheDir, f.name + ".tmp")
                    c.inputStream.use { ins -> tmp.outputStream().use { out -> ins.copyTo(out) } }
                    if (f.exists()) f.delete()
                    tmp.renameTo(f)
                    js("window['$cb'](true, ${JSONObject.quote(f.absolutePath)})")
                } catch (e: Exception) {
                    js("window['$cb'](false, ${JSONObject.quote(e.message ?: "hata")})")
                }
            }.start()
        }

        @JavascriptInterface
        fun play(url: String) = runOnUiThread { startPlayback(url) }

        // Mini Player: ayni PlayerView'i kucultur / tam ekran yapar (ikinci player yok)
        @JavascriptInterface
        fun setVideoRect(l: Int, t: Int, w: Int, h: Int) = runOnUiThread {
            if (w > 0 && h > 0) {
                val lp = FrameLayout.LayoutParams(w, h)
                lp.leftMargin = l
                lp.topMargin = t
                playerView.layoutParams = lp
            }
        }

        @JavascriptInterface
        fun setVideoFull() = runOnUiThread {
            playerView.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        @JavascriptInterface
        fun setMuted(m: Boolean) = runOnUiThread {
            muted = m
            player?.volume = if (m) 0f else 1f
        }

        @JavascriptInterface
        fun viewW(): Int = web.width

        @JavascriptInterface
        fun stop() = runOnUiThread { player?.stop(); currentUrl = null }

        @JavascriptInterface
        fun pause(p: Boolean) = runOnUiThread { player?.playWhenReady = !p }

        @JavascriptInterface
        fun seekBy(ms: Long) = runOnUiThread { player?.let { it.seekTo((it.currentPosition + ms).coerceAtLeast(0L)) } }

        @JavascriptInterface
        fun seekTo(ms: Double) = runOnUiThread { player?.seekTo(ms.toLong().coerceAtLeast(0L)) }

        // Android'in kendi yazi kutusu: telefondan kumanda uygulamasiyla yazmak icin
        @JavascriptInterface
        fun prompt(title: String, text: String, cb: String, withOsk: Boolean) = runOnUiThread {
            val et = EditText(this@MainActivity)
            et.setText(text)
            et.setSelection(et.text.length)
            et.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            et.setSingleLine(true)
            et.imeOptions = EditorInfo.IME_ACTION_DONE
            val b = AlertDialog.Builder(this@MainActivity)
                .setTitle(title)
                .setView(et)
                .setPositiveButton("Tamam") { _, _ ->
                    js("window['$cb'](true, ${JSONObject.quote(et.text.toString())})")
                }
                .setNegativeButton("Iptal") { _, _ -> js("window['$cb'](false, '')") }
            if (withOsk) {
                b.setNeutralButton("Ekran klavyesi") { _, _ -> js("window['$cb'](false, '__osk__')") }
            }
            val d = b.create()
            d.setOnCancelListener { js("window['$cb'](false, '')") }
            d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
            et.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    d.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                    true
                } else false
            }
            d.show()
            et.requestFocus()
        }

        @JavascriptInterface
        fun clipboard(): String {
            return try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.primaryClip?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString() ?: ""
            } catch (e: Exception) { "" }
        }

        @JavascriptInterface
        fun showKeyboard() = runOnUiThread {
            web.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(web, InputMethodManager.SHOW_IMPLICIT)
        }

        @JavascriptInterface
        fun quit() = runOnUiThread { finish() }

        @JavascriptInterface
        fun setBuffer(p: Double) = runOnUiThread {
            val np = p.toInt().coerceIn(0, 3)
            if (np != bufProfile) {
                bufProfile = np
                player?.release()
                player = null
                playerView.player = null
                currentUrl = null
            }
        }

        @JavascriptInterface
        fun setPlayerOpts(maxQ: Boolean, tunnel: Boolean) = runOnUiThread {
            maxQuality = maxQ
            tunneling = tunnel
            player?.let { applyQuality(it) }
        }

        @JavascriptInterface
        fun seekLive() = runOnUiThread { player?.seekToDefaultPosition() }

        @JavascriptInterface
        fun backupSave(json: String): String {
            return try {
                val f = File(getExternalFilesDir(null), "metehan-yedek.json")
                f.writeText(json, Charsets.UTF_8)
                f.absolutePath
            } catch (e: Exception) { "" }
        }

        @JavascriptInterface
        fun backupLoad(): String {
            return try {
                val f = File(getExternalFilesDir(null), "metehan-yedek.json")
                if (f.exists()) f.readText(Charsets.UTF_8) else ""
            } catch (e: Exception) { "" }
        }

        @JavascriptInterface
        fun autoVideo() = runOnUiThread {
            val p = player
            if (p != null) {
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                    .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
                    .build()
            }
        }

        @JavascriptInterface
        fun setResize(mode: Double) = runOnUiThread {
            playerView.resizeMode = when (mode.toInt()) {
                1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
        }

        @JavascriptInterface
        fun pip() = runOnUiThread {
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    val params = PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()
                    enterPictureInPictureMode(params)
                } else {
                    subMsg("Bu TV resim içinde resmi desteklemiyor")
                }
            } catch (e: Exception) {
                subMsg("Bu TV resim içinde resmi desteklemiyor")
            }
        }

        @JavascriptInterface
        fun openExternal(url: String, title: String) = runOnUiThread {
            try {
                val i = Intent(Intent.ACTION_VIEW)
                i.setDataAndType(Uri.parse(url), "video/*")
                i.putExtra("title", title)
                startActivity(i)
            } catch (e: Exception) {
                subMsg("Harici oynatıcı bulunamadı. VLC ya da MX Player kur.")
            }
        }

        @JavascriptInterface
        fun openUrl(url: String) = runOnUiThread {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (e: Exception) {
                subMsg("Bu bağlantıyı açacak uygulama yok")
            }
        }

        // ---- Ses ve altyazi parcalari ----
        @JavascriptInterface
        fun getTracks(cb: String) = runOnUiThread {
            val arr = JSONArray()
            var textOff = false
            val p = player
            if (p != null) {
                val groups = p.currentTracks.groups
                for (gi in 0 until groups.size) {
                    val g = groups[gi]
                    if (g.type == C.TRACK_TYPE_TEXT || g.type == C.TRACK_TYPE_AUDIO || g.type == C.TRACK_TYPE_VIDEO) {
                        for (ti in 0 until g.length) {
                            val f = g.getTrackFormat(ti)
                            val o = JSONObject()
                            o.put("type", if (g.type == C.TRACK_TYPE_TEXT) "text" else if (g.type == C.TRACK_TYPE_VIDEO) "video" else "audio")
                            o.put("gi", gi)
                            o.put("ti", ti)
                            o.put("label", trackLabel(f, ti))
                            o.put("sel", g.isTrackSelected(ti))
                            arr.put(o)
                        }
                    }
                }
                textOff = p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
            }
            js("window['$cb'](${JSONObject.quote(arr.toString())}, $textOff)")
        }

        @JavascriptInterface
        fun selectTrack(type: String, gi: Double, ti: Double) = runOnUiThread {
            val p = player
            if (p != null) {
                val groups = p.currentTracks.groups
                val gIdx = gi.toInt()
                if (gIdx >= 0 && gIdx < groups.size) {
                    val g = groups[gIdx]
                    val tt = if (type == "text") C.TRACK_TYPE_TEXT else if (type == "video") C.TRACK_TYPE_VIDEO else C.TRACK_TYPE_AUDIO
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(tt, false)
                        .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, ti.toInt()))
                        .build()
                }
            }
        }

        @JavascriptInterface
        fun textOff() = runOnUiThread {
            val p = player
            if (p != null) {
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
            }
        }

        // ---- Disaridan altyazi ekleme ----
        @JavascriptInterface
        fun addSubtitleUrl(url: String) {
            Thread {
                try {
                    val bytes = httpBytes(url)
                    finishSub(bytes, url)
                } catch (e: Exception) {
                    subMsg("Altyazi indirilemedi: " + (e.message ?: "hata"))
                }
            }.start()
        }

        @JavascriptInterface
        fun pickSubtitleFile() = runOnUiThread {
            try {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
                i.addCategory(Intent.CATEGORY_OPENABLE)
                i.type = "*/*"
                startActivityForResult(i, REQ_SUB)
            } catch (e: Exception) {
                subMsg("Bu TV'de dosya secici yok. Link ile ekle.")
            }
        }

        // ---- Altyazi gorunumu ----
        @JavascriptInterface
        fun subStyle(frac: Double, fg: String, bg: String, edge: Double, bottom: Double) = runOnUiThread {
            applySubStyle(frac, fg, bg, edge.toInt(), bottom)
        }
    }

    // Tunel ayari sadece DefaultTrackSelector parametrelerinde var
    private fun applyQuality(p: ExoPlayer) {
        val ts = p.trackSelector as? DefaultTrackSelector ?: return
        ts.setParameters(
            ts.buildUponParameters()
                .setForceHighestSupportedBitrate(maxQuality)
                .setTunnelingEnabled(tunneling)
        )
    }

    private fun js(code: String) = web.post { web.evaluateJavascript(code, null) }

    private fun subMsg(m: String) = js("window.onSubMsg&&onSubMsg(${JSONObject.quote(m)})")

    private fun httpBytes(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 30000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", UA)
        if (c.responseCode !in 200..299) throw Exception("HTTP ${c.responseCode}")
        return c.inputStream.use { it.readBytes() }
    }

    // UTF-8 degilse Turkce (windows-1254) kabul et; ExoPlayer'a hep UTF-8 ver
    private fun decodeText(b: ByteArray): String {
        var bytes = b
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            bytes = bytes.copyOfRange(3, bytes.size)
        }
        return try {
            val dec = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            dec.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: Exception) {
            String(bytes, Charset.forName("windows-1254"))
        }
    }

    private fun finishSub(bytes: ByteArray, hint: String) {
        val txt = decodeText(bytes)
        val lower = hint.lowercase().substringBefore('?')
        val vtt = lower.endsWith(".vtt") || txt.trimStart().startsWith("WEBVTT")
        val ssa = lower.endsWith(".ass") || lower.endsWith(".ssa")
        val mime = if (vtt) MimeTypes.TEXT_VTT else if (ssa) MimeTypes.TEXT_SSA else MimeTypes.APPLICATION_SUBRIP
        val ext = if (vtt) ".vtt" else if (ssa) ".ssa" else ".srt"
        val f = File(cacheDir, "extsub_" + System.currentTimeMillis() + ext)
        f.writeText(txt, Charsets.UTF_8)
        runOnUiThread { attachSubtitle(f, mime) }
    }

    private fun attachSubtitle(file: File, mime: String) {
        val p = player
        val url = currentUrl
        if (p == null || url == null) {
            subMsg("Once bir video ac, sonra altyazi ekle.")
            return
        }
        val pos = p.currentPosition
        val sub = MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(file))
            .setMimeType(mime)
            .setLanguage("tr")
            .setLabel("Eklenen altyazi")
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
        val item = MediaItem.Builder()
            .setUri(Uri.parse(url))
            .setSubtitleConfigurations(listOf(sub))
            .build()
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .build()
        p.setMediaItem(item, pos)
        p.prepare()
        p.playWhenReady = true
        subMsg("Altyazi eklendi")
    }

    private fun trackLabel(f: Format, i: Int): String {
        if (f.width > 0 && f.height > 0) {
            return f.width.toString() + "×" + f.height + (if (f.bitrate > 0) " • " + (f.bitrate / 1000) + " kbps" else "")
        }
        var lang = ""
        val code = f.language
        if (code != null) {
            lang = try {
                Locale(code).getDisplayLanguage(Locale("tr"))
            } catch (e: Exception) { code }
        }
        val lab = f.label ?: ""
        val s = listOf(lab, lang).filter { it.isNotBlank() }.distinct().joinToString(" - ")
        return if (s.isBlank()) "Parca " + (i + 1) else s
    }

    private fun applySubStyle(frac: Double, fg: String, bg: String, edge: Int, bottom: Double) {
        val sv = playerView.subtitleView ?: return
        sv.setApplyEmbeddedStyles(false)
        sv.setApplyEmbeddedFontSizes(false)
        sv.setFractionalTextSize(frac.toFloat())
        sv.setBottomPaddingFraction(bottom.toFloat())
        val edgeType = when (edge) {
            1 -> CaptionStyleCompat.EDGE_TYPE_OUTLINE
            2 -> CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW
            else -> CaptionStyleCompat.EDGE_TYPE_NONE
        }
        sv.setStyle(
            CaptionStyleCompat(Color.parseColor(fg), Color.parseColor(bg), Color.TRANSPARENT, edgeType, Color.BLACK, null)
        )
    }

    private fun buildPlayer(): ExoPlayer {
        // Tampon profili: 0 cok hizli, 1 dengeli, 2 kararli, 3 maksimum
        val prof = when (bufProfile) {
            0 -> intArrayOf(2000, 20000, 800, 2000)
            2 -> intArrayOf(30000, 120000, 2500, 6000)
            3 -> intArrayOf(50000, 180000, 3000, 8000)
            else -> intArrayOf(15000, 60000, 1500, 4000)
        }
        // Tampon bellegi sinirli: yuksek bit hizli filmlerde bellek dolup TV donmasin
        val capMb = when (bufProfile) { 0 -> 24; 2 -> 64; 3 -> 80; else -> 48 }
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(prof[0], prof[1], prof[2], prof[3])
            .setTargetBufferBytes(capMb * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        // Donanim cozucu once, olmazsa yedek cozucu
        val rf = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(UA)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000)
            .setReadTimeoutMs(20000)
        val src = DefaultMediaSourceFactory(DefaultDataSource.Factory(this, http))
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(8))
        val p = ExoPlayer.Builder(this, rf)
            .setLoadControl(load)
            .setMediaSourceFactory(src)
            .build()
        // Turkce altyazi varsa otomatik sec; kalite ve tunel ayarlari
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setPreferredTextLanguage("tr")
            .build()
        applyQuality(p)
        p.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (ffMs < 0L && playReqAt > 0L) {
                    ffMs = SystemClock.elapsedRealtime() - playReqAt
                    ffSum += ffMs
                    ffCount++
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_BUFFERING -> {
                        if (everReady && !seeking) stalls++
                        js("window.onPlayerState&&onPlayerState('buffering')")
                        armWatchdog()
                    }
                    Player.STATE_READY -> {
                        retry = 0
                        everReady = true
                        seeking = false
                        web.removeCallbacks(bufWatch)
                        js("window.onPlayerState&&onPlayerState('playing')")
                    }
                    Player.STATE_ENDED -> {
                        web.removeCallbacks(bufWatch)
                        js("window.onPlayerState&&onPlayerState('ended')")
                    }
                    else -> {}
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) seeking = true
            }

            override fun onPlayerError(e: PlaybackException) {
                // Canli yayinda geride kalinca canliya don
                if (e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    player?.seekToDefaultPosition()
                    player?.prepare()
                    return
                }
                // Kopunca otomatik yeniden baglan (artan bekleme)
                val u = currentUrl
                if (u != null && retry < 10) {
                    retry++
                    js("window.onPlayerState&&onPlayerState('retry')")
                    val isLive = player?.isCurrentMediaItemLive == true || u.contains("/live/")
                    val resume = if (isLive) 0L else (player?.currentPosition ?: 0L)
                    web.postDelayed({ if (currentUrl == u) startPlayback(u, keepRetry = true, resumeMs = resume) }, minOf(1500L * retry, 6000L))
                } else {
                    js("window.onPlayerState&&onPlayerState('error')")
                }
            }
        })
        p.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                decName = decoderName
            }
        })
        return p
    }

    private val bufWatch = Runnable {
        val p = player
        val u = currentUrl
        if (p != null && u != null && p.playbackState == Player.STATE_BUFFERING && p.playWhenReady && retry < 10) {
            retry++
            js("window.onPlayerState&&onPlayerState('retry')")
            val isLive = p.isCurrentMediaItemLive || u.contains("/live/")
            startPlayback(u, keepRetry = true, resumeMs = if (isLive) 0L else p.currentPosition)
        }
    }

    private fun armWatchdog() {
        web.removeCallbacks(bufWatch)
        val isLiveUrl = currentUrl?.contains("/live/") == true
        web.postDelayed(bufWatch, if (isLiveUrl) 15000L else 30000L)
    }

    private var lastPos = -1L
    private var samePos = 0
    private var lastRend = -1
    private var sameRend = 0
    private var rendMoved = false

    // Oynatma ilerlemiyorsa ya da goruntu donduysa kaldigi yerden yeniden baslat
    private fun checkStuck(p: ExoPlayer) {
        val u = currentUrl ?: return
        if (p.playbackState != Player.STATE_READY || !p.playWhenReady || !p.isPlaying) {
            samePos = 0
            sameRend = 0
            return
        }
        val cp = p.currentPosition
        if (cp == lastPos) samePos++ else { samePos = 0; lastPos = cp }
        var rend = -1
        if (p.videoFormat != null) {
            val dc = p.videoDecoderCounters
            if (dc != null) {
                dc.ensureUpdated()
                rend = dc.renderedOutputBufferCount
            }
        }
        if (rend >= 0 && lastRend >= 0 && rend != lastRend) rendMoved = true
        if (rend >= 0 && rend == lastRend && rendMoved) sameRend++ else sameRend = 0
        lastRend = rend
        if ((samePos >= 8 || sameRend >= 10) && retry < 10) {
            samePos = 0
            sameRend = 0
            retry++
            js("window.onPlayerState&&onPlayerState('retry')")
            val isLive = p.isCurrentMediaItemLive || u.contains("/live/")
            startPlayback(u, keepRetry = true, resumeMs = if (isLive) 0L else cp)
        }
    }

    private val posTick = object : Runnable {
        override fun run() {
            val nowW = SystemClock.elapsedRealtime()
            val nowC = android.os.Process.getElapsedCpuTime()
            if (lastWallMs == 0L) {
                lastWallMs = nowW
                lastCpuMs = nowC
            } else if (nowW - lastWallMs >= 5000L) {
                cpuPct = ((nowC - lastCpuMs) * 100L / (nowW - lastWallMs)).toInt()
                lastWallMs = nowW
                lastCpuMs = nowC
            }
            player?.let {
                if (currentUrl != null) {
                    checkStuck(it)
                    val vf = it.videoFormat
                    if (vf != null) {
                        val ch = it.audioFormat?.channelCount ?: 0
                        js("window.onInfo&&onInfo(${vf.width},${vf.height},${vf.frameRate},$ch)")
                        val o = JSONObject()
                        o.put("w", vf.width)
                        o.put("h", vf.height)
                        o.put("fps", vf.frameRate.toDouble())
                        o.put("br", vf.bitrate)
                        o.put("mime", vf.sampleMimeType ?: "")
                        o.put("buf", it.totalBufferedDuration)
                        o.put("bw", DefaultBandwidthMeter.getSingletonInstance(this@MainActivity).bitrateEstimate)
                        o.put("stall", stalls)
                        val dc = it.videoDecoderCounters
                        if (dc != null) {
                            dc.ensureUpdated()
                            o.put("drop", dc.droppedBufferCount)
                        }
                        val ct = vf.colorInfo?.colorTransfer ?: -1
                        o.put("hdr", if (ct == C.COLOR_TRANSFER_ST2084) "HDR10" else if (ct == C.COLOR_TRANSFER_HLG) "HLG" else "")
                        o.put("ff", ffMs)
                        o.put("ffN", ffCount)
                        o.put("ffAvg", if (ffCount > 0) ffSum / ffCount else 0L)
                        o.put("dec", decName)
                        val dn = decName.lowercase(Locale.ROOT)
                        o.put(
                            "hw",
                            if (decName.isEmpty()) "" else if (dn.startsWith("omx.google.") || dn.startsWith("c2.android.") || dn.contains(".sw.")) "YAZILIM" else "DONANIM"
                        )
                        val rt = Runtime.getRuntime()
                        o.put("jh", (rt.totalMemory() - rt.freeMemory()) / 1048576L)
                        o.put("nh", Debug.getNativeHeapAllocatedSize() / 1048576L)
                        o.put("cpu", cpuPct)
                        js("window.onStats&&onStats(${o})")
                    }
                    if (it.isCurrentMediaItemLive) {
                        js("window.onLive&&onLive(${it.currentLiveOffset},${it.isPlaying},${it.isCurrentMediaItemSeekable})")
                    } else if (it.duration > 0) {
                        js("window.onPos&&onPos(${it.currentPosition},${it.duration},${it.isPlaying})")
                    }
                }
            }
            web.postDelayed(this, 1000)
        }
    }

    private fun startPlayback(url: String, keepRetry: Boolean = false, resumeMs: Long = 0L) {
        if (!keepRetry) { retry = 0; stalls = 0; playReqAt = SystemClock.elapsedRealtime(); ffMs = -1L }
        everReady = false
        seeking = false
        lastPos = -1L
        samePos = 0
        lastRend = -1
        sameRend = 0
        rendMoved = false
        currentUrl = url
        val p = player ?: buildPlayer().also { player = it; playerView.player = it }
        if (resumeMs > 0L) p.setMediaItem(MediaItem.fromUri(Uri.parse(url)), resumeMs)
        else p.setMediaItem(MediaItem.fromUri(Uri.parse(url)))
        p.volume = if (muted) 0f else 1f
        p.prepare()
        p.playWhenReady = true
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        playerView = findViewById(R.id.player)
        web = findViewById(R.id.web)
        // Web katmani seffaf: ExoPlayer videosu arkada gorunur
        web.setBackgroundColor(Color.TRANSPARENT)
        web.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            @Suppress("DEPRECATION") allowFileAccessFromFileURLs = true
            @Suppress("DEPRECATION") allowUniversalAccessFromFileURLs = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        }
        web.isFocusable = true
        web.isFocusableInTouchMode = true
        web.requestFocus()
        web.addJavascriptInterface(Bridge(), "Native")
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val r = request ?: return null
                val u = r.url?.toString() ?: return null
                if (r.method != "GET") return null
                if (!u.startsWith("http://") && !u.startsWith("https://")) return null
                val accept = r.requestHeaders?.entries?.firstOrNull { it.key.equals("Accept", true) }?.value ?: return null
                if (!accept.startsWith("image")) return null
                return try {
                    slimImage(u)
                } catch (e: Throwable) {
                    null
                }
            }
        }
        web.webChromeClient = WebChromeClient()
        web.loadUrl("file:///android_asset/index.html")
        web.postDelayed(posTick, 1000)
    }

    // Kumanda tuslarini dogrudan yakala, web arayuzune ilet
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val name = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> "ArrowUp"
            KeyEvent.KEYCODE_DPAD_DOWN -> "ArrowDown"
            KeyEvent.KEYCODE_DPAD_LEFT -> "ArrowLeft"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "ArrowRight"
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> "Enter"
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> "Back"
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> "ChannelUp"
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> "ChannelDown"
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> "FastForward"
            KeyEvent.KEYCODE_MEDIA_REWIND -> "Rewind"
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> "PlayPause"
            KeyEvent.KEYCODE_MEDIA_NEXT -> "MediaNext"
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "MediaPrev"
            KeyEvent.KEYCODE_CAPTIONS -> "Captions"
            KeyEvent.KEYCODE_INFO -> "Info"
            KeyEvent.KEYCODE_MENU -> "ContextMenu"
            else -> null
        } ?: return super.dispatchKeyEvent(event)
        val act = if (event.action == KeyEvent.ACTION_UP) "up" else "down"
        js("window.onNativeKey&&onNativeKey('$name','$act',${event.repeatCount > 0})")
        return true
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SUB && resultCode == RESULT_OK) {
            val u = data?.data ?: return
            Thread {
                try {
                    val bytes = contentResolver.openInputStream(u)!!.use { it.readBytes() }
                    finishSub(bytes, u.toString())
                } catch (e: Exception) {
                    subMsg("Dosya okunamadi: " + (e.message ?: "hata"))
                }
            }.start()
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        js("window.onPip&&onPip($isInPictureInPictureMode)")
    }

    override fun onStop() { super.onStop(); player?.playWhenReady = false }
    override fun onStart() { super.onStart(); if (currentUrl != null) player?.playWhenReady = true }
    override fun onDestroy() {
        player?.release(); player = null
        web.destroy()
        super.onDestroy()
    }

    companion object {
        const val UA = "Mozilla/5.0 (Linux; Android 11; TV) IPTVPlayer/2.0"
        const val REQ_SUB = 4711
    }
}
