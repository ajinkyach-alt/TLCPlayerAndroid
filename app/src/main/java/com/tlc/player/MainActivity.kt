package com.tlc.player

import android.app.AlertDialog
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.TrackSelectionDialogBuilder
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.regex.Pattern
import kotlin.concurrent.thread

@UnstableApi
class MainActivity : AppCompatActivity() {

    private lateinit var playerView: PlayerView
    private lateinit var rootFrame: FrameLayout
    private var currentDialog: android.app.Dialog? = null
    private val metaCache = java.util.concurrent.ConcurrentHashMap<String, Map<String, EpRow>>()
    private val thumbCache = java.util.concurrent.ConcurrentHashMap<String, android.graphics.Bitmap>()
    private var lastShow: Triple<String, String, Int>? = null
    private var lastSeason = 0
    private var homeView: View? = null
    private var isMovie = false
    private lateinit var topBar: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var episodesBtn: Button
    private lateinit var nextEpisodeBtn: Button
    private var player: ExoPlayer? = null
    private var webView: android.webkit.WebView? = null

    private val baseFirestore = "https://firestore.googleapis.com/v1/projects/tv-stream-40b76/databases/(default)/documents"
    private val firebaseUrl = "$baseFirestore/stream/current"
    private val defaultUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private var currentUrl = ""
    private var currentReferer = ""
    private var currentOrigin = ""
    private var currentUa = defaultUa
    private var nextEpisodeUrl = ""
    private var lastFirebaseUrl: String? = null

    private val handler = Handler(Looper.getMainLooper())
    private var isPolling = true
    private var isNextPromptShown = false
    // Current season chi list: (title, stream URL)
    private var episodeQueue: List<Pair<String, String>> = emptyList()
    private var queueIndex = -1
    private var isZoomed = false
    private var seekStepMs = 10000L
    private var seekHoldToast: Toast? = null

    private val prefs by lazy { getSharedPreferences("tlc_resume_prefs", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemUI()

        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0D0B14"))
        }

        // 1. Fullscreen ExoPlayer
        playerView = PlayerView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            controllerShowTimeoutMs = 3500
            setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
                topBar.visibility = if (visibility == View.VISIBLE) View.VISIBLE else View.GONE
                if (visibility == View.VISIBLE) {
                    playerView.post {
                        playerView.findViewById<View>(androidx.media3.ui.R.id.exo_play_pause)?.requestFocus()
                    }
                }
            })
        }

        // 2. Floating Sleek Top Bar
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#CC120F1C"))
            setPadding(24, 24, 24, 20)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(4, 0, 4, 10)
        }

        val backBtn = Button(this).apply {
            text = "←"
            setTextColor(Color.WHITE)
            textSize = 20f
            background = null
            setPadding(12, 0, 24, 0)
            minWidth = 0
            minimumWidth = 0
            setOnClickListener { showHome() }
        }

        titleText = TextView(this).apply {
            text = "TLC Stream Player"
            setTextColor(Color.WHITE)
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        // Top-right corner: clean Episodes List icon (image jaisa minimal style)
        episodesBtn = Button(this).apply {
            id = View.generateViewId()
            nextFocusDownId = androidx.media3.ui.R.id.exo_progress
            text = "☰"
            setTextColor(Color.WHITE)
            textSize = 22f
            isAllCaps = false
            isFocusable = true
            isFocusableInTouchMode = false
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(24, 10, 24, 10)
            background = null
            setOnFocusChangeListener { v, hasFocus ->
                // focus button var astana controls lapu naye
                playerView.controllerShowTimeoutMs = if (hasFocus) 0 else 3500
                if (hasFocus) playerView.showController()
                v.background = if (hasFocus) {
                    GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.parseColor("#557C3AED"))
                        setStroke(3, Color.parseColor("#A78BFA"))
                    }
                } else null
            }
            setOnClickListener { openCurrentList() }
        }

        headerRow.addView(backBtn)
        headerRow.addView(titleText)
        headerRow.addView(episodesBtn)
        topBar.addView(headerRow)

        // 3. Floating Next Episode Button
        val nextBtnBg = GradientDrawable().apply {
            setColor(Color.parseColor("#EDEDED"))
            cornerRadius = 100f
        }

        nextEpisodeBtn = Button(this).apply {
            text = "Next Episode  ⏭"
            background = nextBtnBg
            isFocusable = true
            setOnFocusChangeListener { v, f ->
                v.scaleX = if (f) 1.12f else 1f
                v.scaleY = if (f) 1.12f else 1f
            }
            setTextColor(Color.BLACK)
            textSize = 14f
            isAllCaps = false
            setPadding(40, 22, 40, 22)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply {
                setMargins(0, 0, 48, 180)
            }
            setOnClickListener { playNextEpisodeNow() }
        }

        rootFrame.addView(playerView)
        rootFrame.addView(topBar)
        rootFrame.addView(nextEpisodeBtn)
        setContentView(rootFrame)

        initPlayer()
        startFirebasePolling()
        startProgressWatcher()
        showHome()
    }

    // ---------------- HOME SCREEN (TILES) ----------------
    private data class Tile(val id: String, val title: String, val sub: String, var poster: String,
                            val seasons: Int, val movieUrl: String,
                            val searchName: String = title,
                            val referer: String = "", val origin: String = "", val ua: String = "")

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(t: String, size: Float, color: Int = Color.WHITE) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color); maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    private fun showHome() {
        currentDialog?.dismiss()
        closeWeb()
        player?.let { saveProgress(currentUrl, if (it.playbackState == Player.STATE_ENDED) 0L else it.currentPosition) }
        currentUrl = ""
        queueIndex = -1
        isMovie = false
        player?.stop()
        cancelNextPrompt()
        playerView.hideController()
        playerView.visibility = View.GONE
        topBar.visibility = View.GONE
        homeView?.let { rootFrame.removeView(it) }

        val row = android.widget.LinearLayout(this).apply {
            clipChildren = false; clipToPadding = false; setPadding(dp(64), dp(24), dp(64), dp(24))
        }
        val status = label("Loading...", 16f, Color.LTGRAY)
        val home = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.BLACK)
            addView(label("Web Series & Movies", 24f).apply { setPadding(dp(64), 0, 0, dp(8)) })
            addView(status.apply { setPadding(dp(64), 0, 0, 0) })
            addView(android.widget.HorizontalScrollView(this@MainActivity).apply { clipChildren = false; clipToPadding = false; addView(row) })
        }
        homeView = home
        rootFrame.addView(home, android.widget.FrameLayout.LayoutParams(-1, -1))

        thread {
            try {
                val tiles = readDocs("series").map { (id, f) ->
                    val n = f.optJSONObject("total_seasons")?.optString("integerValue")?.toIntOrNull() ?: 1
                    val en = f.str("title").ifEmpty { "Series $id" }
                    val shown = f.str("title_mr").ifBlank { f.str("title_hi") }.ifBlank { en }
                    Tile(f.str("show_id").ifEmpty { id }, shown,
                        "Series · $n Seasons", f.str("poster"), n, "", en)
                } + (try { readDocs("movies") } catch (e: Exception) { emptyList() }).map { (id, f) ->
                    Tile(id, f.str("title").ifEmpty { "Movie" }, "Movie", f.str("poster"), 0, f.str("url"),
                        referer = f.str("referer"), origin = f.str("origin"), ua = f.str("ua"))
                } + (try { readDocs("stream") } catch (e: Exception) { emptyList() }).map { (id, f) ->
                    Tile(id, f.str("title").ifEmpty { "Cast Link" }, "Cast Link", "", 0, f.str("url"),
                        referer = f.str("referer"), origin = f.str("origin"), ua = f.str("ua"))
                }
                runOnUiThread {
                    if (homeView !== home) return@runOnUiThread
                    status.text = if (tiles.isEmpty()) "Ajun kahi add kelele nahi" else ""
                    tiles.forEach { row.addView(makeTile(it)) }
                    row.getChildAt(0)?.requestFocus()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    status.text = "Internet check kara, ani OK daba"
                    status.isFocusable = true
                    status.requestFocus()
                    status.setOnClickListener { showHome() }
                }
            }
        }
    }

    private fun JSONObject.str(key: String) = optJSONObject(key)?.optString("stringValue") ?: ""

    private fun readDocs(collection: String): List<Pair<String, JSONObject>> {
        val conn = URL("$baseFirestore/$collection").openConnection() as HttpURLConnection
        conn.connectTimeout = 5000
        conn.readTimeout = 5000
        val docs = JSONObject(conn.inputStream.bufferedReader().readText()).optJSONArray("documents")
            ?: return emptyList()
        return (0 until docs.length()).mapNotNull { i ->
            val d = docs.getJSONObject(i)
            d.optJSONObject("fields")?.let { d.optString("name").substringAfterLast('/') to it }
        }
    }

    private fun makeTile(tile: Tile): View {
        val image = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
        }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            isFocusable = true
            isClickable = true
            setPadding(dp(6), dp(6), dp(6), dp(6))
            addView(android.widget.FrameLayout(this@MainActivity).apply {
                addView(label(tile.title, 18f).apply {
                    gravity = android.view.Gravity.CENTER
                    maxLines = 3
                    setBackgroundColor(Color.parseColor("#22222A"))
                }, -1, -1)
                addView(image, -1, -1)
            }, dp(130), dp(195))
            addView(label(tile.title, 15f), dp(130), -2)
            addView(label(tile.sub, 12f, Color.LTGRAY), dp(130), -2)
            setOnFocusChangeListener { v, f ->
                v.scaleX = if (f) 1.1f else 1f
                v.scaleY = v.scaleX
                v.background = if (f) GradientDrawable().apply { setStroke(dp(3), Color.parseColor("#A78BFA")) } else null
            }
            setOnClickListener { playTile(tile) }
            // OK dabun dharla tar season / episode list
            setOnLongClickListener {
                if (tile.seasons > 0) openSeasonPicker(tile.id, tile.title, tile.seasons)
                true
            }
        }
        box.layoutParams = android.widget.LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(16) }
        thread {
            try {
                if (tile.poster.isEmpty() && tile.seasons > 0) {
                    val q = Uri.encode(tile.searchName)
                    tile.poster = JSONObject(URL("https://api.tvmaze.com/singlesearch/shows?q=$q").readText())
                        .optJSONObject("image")?.optString("medium") ?: ""
                }
                val bmp = URL(tile.poster.replaceFirst("http://", "https://")).openStream().use { android.graphics.BitmapFactory.decodeStream(it) }
                runOnUiThread { image.setImageBitmap(bmp) }
            } catch (e: Exception) { android.util.Log.e("POSTER", "${tile.searchName}: $e") }
        }
        return box
    }

    private fun playTile(tile: Tile) {
        if (tile.seasons == 0) {
            if (tile.movieUrl.isEmpty()) return
            isMovie = true
            queueIndex = -1
            nextEpisodeUrl = ""
            titleText.text = tile.title
            playStream(tile.movieUrl, tile.referer, tile.origin, tile.ua)
            return
        }
        lastShow = Triple(tile.id, tile.title, tile.seasons)
        val last = prefs.getString("last_${tile.id}", null)?.split(",")
        openEpisodePicker(tile.id, tile.title, last?.get(0)?.toInt() ?: 1, last?.get(1)?.toInt() ?: 0)
    }

    private fun showList(title: String, labels: Array<String>, checked: Int, onBack: () -> Unit, onPick: (Int) -> Unit) {
        currentDialog?.dismiss()
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(labels) { _, which -> onPick(which) }
            .setOnCancelListener { onBack() }
            .create()
        dialog.show()
        dialog.listView.apply {
            selector = GradientDrawable().apply { setColor(Color.parseColor("#887C3AED")) }
            isDrawSelectorOnTop = true
            requestFocus()
            setSelection(checked)
        }
        currentDialog = dialog
    }

    private fun openSeasonPicker(showId: String, title: String, totalSeasons: Int) {
        lastShow = Triple(showId, title, totalSeasons)
        val labels = (1..totalSeasons).map { "Season $it" }.toTypedArray()
        showList(title, labels, 0, { showHome() }) { which ->
            openEpisodePicker(showId, title, which + 1)
        }
    }

    private fun openEpisodePicker(showId: String, title: String, season: Int, autoIndex: Int = -1) {
        Toast.makeText(this, "Loading episodes...", Toast.LENGTH_SHORT).show()
        thread {
            try {
                data class EpItem(val season: Int, val num: Int, val label: String, val streamUrl: String, val pageUrl: String, val nextUrl: String,
                                  val referer: String, val origin: String, val ua: String)
                val list = mutableListOf<EpItem>()
                val wanted = if (season == 0) (1..(lastShow?.third ?: 1)).toList() else listOf(season)

                for (sn in wanted) {
                    val url = "$baseFirestore/series/$showId/seasons/s$sn/episodes?pageSize=100"
                    val conn = URL(url).openConnection() as HttpURLConnection
                    conn.connectTimeout = 5000
                    conn.readTimeout = 5000
                    val text = conn.inputStream.bufferedReader().readText()
                    conn.disconnect()

                    val docs = JSONObject(text).optJSONArray("documents") ?: continue
                    for (i in 0 until docs.length()) {
                        val fields = docs.getJSONObject(i).optJSONObject("fields") ?: continue
                        val epNum = fields.optJSONObject("episode")?.optString("integerValue")?.toIntOrNull() ?: (i + 1)
                        val epTitle = fields.optJSONObject("title")?.optString("stringValue") ?: "S${sn}E$epNum"
                        val streamUrl = fields.optJSONObject("url")?.optString("stringValue") ?: ""
                        val pageUrl = fields.optJSONObject("page_url")?.optString("stringValue") ?: ""
                        val nextUrl = fields.optJSONObject("next_url")?.optString("stringValue")
                            ?: fields.optJSONObject("next_page_url")?.optString("stringValue") ?: ""
                        list.add(EpItem(sn, epNum, epTitle, streamUrl, pageUrl, nextUrl,
                            fields.str("referer"), fields.str("origin"), fields.str("ua")))
                    }
                }
                list.sortWith(compareBy<EpItem>({ it.season }, { it.num }))

                val meta = if (autoIndex < 0) episodeMeta(showId) else emptyMap()
                val rows = list.map {
                    val m = meta["${it.season}-${it.num}"]
                    val prefix = if (season == 0) "S${it.season} · " else ""
                    EpRow(it.num, prefix + (m?.name ?: it.label), m?.summary ?: "", m?.runtime ?: 0,
                        m?.image ?: "", it.streamUrl.isNotEmpty())
                }

                runOnUiThread {
                    if (list.isEmpty()) {
                        Toast.makeText(this, "Episodes sapadle nahit.", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    val playing = list.indexOfFirst { it.streamUrl == currentUrl }.coerceAtLeast(0)
                    val back: () -> Unit = { if (homeView == null) playerView.requestFocus() }
                    val pick: (Int) -> Unit = { which ->
                        val ep = list[which]
                        if (ep.streamUrl.isEmpty()) {
                            Toast.makeText(this, "Ha episode ajun ready nahi", Toast.LENGTH_LONG).show()
                            openEpisodePicker(showId, title, season)
                        } else {
                            titleText.text = ep.label
                            nextEpisodeUrl = ep.nextUrl
                            val same = list.filter { it.season == ep.season }
                            episodeQueue = same.map { it.label to it.streamUrl }
                            queueIndex = same.indexOf(ep)
                            lastSeason = ep.season
                            isMovie = false
                            playStream(ep.streamUrl, ep.referer, ep.origin, ep.ua)
                        }
                    }
                    if (autoIndex in list.indices) pick(autoIndex)
                    else showEpisodeList(showId, title, season, rows, playing, back, pick)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Episode load error", Toast.LENGTH_SHORT).show()
                    openSeasonPicker(showId, title, lastShow?.third ?: season)
                }
            }
        }
    }

    // ---------------- EPISODE LIST (thumbnail style) ----------------
    private data class EpRow(val num: Int, val name: String, val summary: String,
                             val runtime: Int, val image: String, val ready: Boolean)

    // TVMaze varun episode che naav, photo, mahiti (background thread)
    private fun episodeMeta(showId: String): Map<String, EpRow> {
        metaCache[showId]?.let { return it }
        return try {
            val doc = JSONObject(URL("$baseFirestore/series/$showId").readText())
            val en = doc.getJSONObject("fields").str("title")
            val show = JSONObject(URL("https://api.tvmaze.com/singlesearch/shows?q=${Uri.encode(en)}&embed=episodes").readText())
            val eps = show.getJSONObject("_embedded").getJSONArray("episodes")
            val map = (0 until eps.length()).associate { i ->
                val e = eps.getJSONObject(i)
                val summary = e.optString("summary").takeIf { it != "null" } ?: ""
                "${e.optInt("season")}-${e.optInt("number")}" to EpRow(
                    e.optInt("number"), e.optString("name"),
                    summary.replace(Regex("<[^>]*>"), "").replace("&amp;", "&"),
                    e.optInt("runtime"),
                    (e.optJSONObject("image")?.optString("medium") ?: "").replaceFirst("http://", "https://"),
                    true)
            }
            metaCache[showId] = map
            map
        } catch (e: Exception) {
            emptyMap()
        }
    }

    private fun loadThumb(view: android.widget.ImageView, url: String) {
        view.tag = url
        view.setImageBitmap(thumbCache[url])
        if (url.isEmpty() || thumbCache.containsKey(url)) return
        thread {
            try {
                val bmp = URL(url).openStream().use { android.graphics.BitmapFactory.decodeStream(it) }
                    ?: return@thread
                thumbCache[url] = bmp
                runOnUiThread { if (view.tag == url) view.setImageBitmap(bmp) }
            } catch (e: Exception) { }
        }
    }

    private fun showEpisodeList(showId: String, title: String, season: Int, rows: List<EpRow>,
                                playing: Int, onBack: () -> Unit, onPick: (Int) -> Unit) {
        currentDialog?.dismiss()
        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)

        val total = lastShow?.third ?: maxOf(season, 1)
        fun go(target: Int) = openEpisodePicker(showId, title, target)

        val tabs = LinearLayout(this)
        for (n in 0..total) {
            val normal = Color.parseColor(if (n == season) "#5B3FA8" else "#2A2240")
            val tab = Button(this).apply {
                text = if (n == 0) "All" else "Season $n"
                isAllCaps = false
                setTextColor(Color.WHITE)
                setBackgroundColor(normal)
                setOnFocusChangeListener { v, f ->
                    v.setBackgroundColor(if (f) Color.parseColor("#A855F7") else normal)
                }
                setOnClickListener { go(n) }
            }
            tabs.addView(tab, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), 0, dp(8), dp(10))
            addView(label("Episodes", 22f))
            addView(android.widget.HorizontalScrollView(this@MainActivity).apply { addView(tabs) })
        }

        val adapter = object : android.widget.BaseAdapter() {
            override fun getCount() = rows.size
            override fun getItem(position: Int) = rows[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                val ep = rows[position]
                val image = android.widget.ImageView(this@MainActivity).apply {
                    scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                    setBackgroundColor(Color.parseColor("#2A2240"))
                }
                loadThumb(image, ep.image)
                val info = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(14), 0, dp(8), 0)
                    val mark = if (position == playing) "▶  " else ""
                    addView(label("$mark${ep.num}  ${ep.name}", 16f))
                    addView(label(if (ep.ready) ep.summary else "Ajun ready nahi", 12f, Color.LTGRAY).apply {
                        maxLines = 3
                    })
                }
                return LinearLayout(this@MainActivity).apply {
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    alpha = if (ep.ready) 1f else 0.5f
                    addView(image, dp(128), dp(72))
                    addView(info, LinearLayout.LayoutParams(0, -2, 1f))
                    if (ep.runtime > 0) addView(label("${ep.runtime} min", 11f, Color.GRAY))
                }
            }
        }

        val listView = android.widget.ListView(this).apply {
            this.adapter = adapter
            divider = null
            selector = GradientDrawable().apply {
                setColor(Color.parseColor("#3B2A63"))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(2), Color.parseColor("#A78BFA"))
            }
            // Left/Right se season badlo
            setOnKeyListener { _, keyCode, event ->
                val step = when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> -1
                    KeyEvent.KEYCODE_DPAD_RIGHT -> 1
                    else -> 0
                }
                if (step != 0 && event.action == KeyEvent.ACTION_DOWN && season + step in 0..total) {
                    go(season + step)
                }
                step != 0
            }
            setOnItemClickListener { _, _, position, _ ->
                dialog.dismiss()
                onPick(position)
            }
        }

        dialog.setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F2161022"))
                cornerRadius = dp(16).toFloat()
            }
            addView(header, -1, -2)
            addView(listView, LinearLayout.LayoutParams(-1, 0, 1f))
        })
        dialog.setOnCancelListener { onBack() }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            val screen = resources.displayMetrics
            setLayout((screen.widthPixels * 0.75).toInt(), (screen.heightPixels * 0.9).toInt())
        }
        listView.requestFocus()
        listView.setSelection(playing)
        currentDialog = dialog
    }

    // ---------------- PLAYER CORE ----------------
    private fun initPlayer() {
        val trackSelector = DefaultTrackSelector(this).apply {
            setParameters(
                buildUponParameters()
                    .setPreferredAudioLanguage("hi")
                    .setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
                    .setMaxVideoBitrate(Int.MAX_VALUE)
            )
        }

        player = ExoPlayer.Builder(this,
                androidx.media3.exoplayer.DefaultRenderersFactory(this).setEnableDecoderFallback(true))
            .setTrackSelector(trackSelector)
            .build()
            .apply {
                addListener(object : Player.Listener {
                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        val http = (error.cause as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)?.responseCode
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("Play Error: ${error.errorCodeName}")
                            .setMessage("HTTP: ${http ?: "-"}\n${error.cause?.message ?: error.message}")
                            .setPositiveButton("OK", null)
                            .show()
                    }

                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_ENDED) {
                            saveProgress(currentUrl, 0L)
                            if (getNextEpisodeCandidate().isNotEmpty()) {
                                playNextEpisodeNow()
                            } else if (hasNext()) {
                                showNextEpisodePrompt()
                            }
                        }
                    }
                })
            }
        playerView.player = NextAwarePlayer(player!!)

        // Full screen button (settings icon chya bajula): Fit <-> Zoom
        playerView.setFullscreenButtonClickListener { zoom ->
            isZoomed = zoom
            playerView.resizeMode = if (isZoomed) AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                                    else AspectRatioFrameLayout.RESIZE_MODE_FIT
            hideSystemUI()
        }

        // Settings icon: aplaa menu
        playerView.findViewById<View>(androidx.media3.ui.R.id.exo_settings)
            ?.setOnClickListener { openSettingsMenu() }

        // TV Remote Focus Highlight + Explicit Left/Right order (taaki Settings pe return na ho)
        val ctrlIds = listOf(
            androidx.media3.ui.R.id.exo_prev,
            androidx.media3.ui.R.id.exo_rew,
            androidx.media3.ui.R.id.exo_play_pause,
            androidx.media3.ui.R.id.exo_ffwd,
            androidx.media3.ui.R.id.exo_next,
            androidx.media3.ui.R.id.exo_settings,
            androidx.media3.ui.R.id.exo_fullscreen
        )

        val visibleViews = ctrlIds.mapNotNull { id ->
            playerView.findViewById<View>(id)?.also { v ->
                v.isFocusable = true
                v.isFocusableInTouchMode = false
                v.setOnFocusChangeListener { view, hasFocus ->
                    // Scale hataya taaki icons phate/blur na hon
                    view.scaleX = 1f
                    view.scaleY = 1f
                    view.background = if (hasFocus) {
                        GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(Color.parseColor("#557C3AED"))
                            setStroke(3, Color.parseColor("#A78BFA"))
                        }
                    } else null
                }
            }
        }

        val playPauseId = androidx.media3.ui.R.id.exo_play_pause

        for (i in visibleViews.indices) {
            val v = visibleViews[i]
            v.nextFocusLeftId = if (i > 0) visibleViews[i - 1].id else v.id
            v.nextFocusRightId = if (i < visibleViews.lastIndex) visibleViews[i + 1].id else v.id

            v.nextFocusUpId = androidx.media3.ui.R.id.exo_progress
            v.nextFocusDownId = v.id
        }

        // Seek bar: Up ne ya, Left/Right ne 10s seek, Down ne parat Play/Pause
        playerView.findViewById<androidx.media3.ui.DefaultTimeBar>(androidx.media3.ui.R.id.exo_progress)?.apply {
            isFocusable = true
            setKeyTimeIncrement(10000L)
            nextFocusDownId = playPauseId
            nextFocusUpId = episodesBtn.id
            setOnFocusChangeListener { v, f -> v.scaleY = if (f) 1.8f else 1f }
        }
    }

    // Next button nehmi enabled thevnyasathi
    private inner class NextAwarePlayer(p: Player) : ForwardingPlayer(p) {
        override fun getAvailableCommands(): Player.Commands =
            super.getAvailableCommands().buildUpon().add(Player.COMMAND_SEEK_TO_NEXT).build()

        override fun isCommandAvailable(command: Int): Boolean =
            command == Player.COMMAND_SEEK_TO_NEXT || super.isCommandAvailable(command)

        override fun seekToNext() = playNextEpisodeNow()
    }

    private fun openSettingsMenu() {
        val items = arrayOf("Video Quality", "Audio Language", "Playback Speed")
        AlertDialog.Builder(this)
            .setTitle("Settings")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showTracks("Video Quality", C.TRACK_TYPE_VIDEO)
                    1 -> showTracks("Audio Language", C.TRACK_TYPE_AUDIO)
                    else -> showSpeeds()
                }
            }
            .show()
    }

    private fun showTracks(title: String, type: Int) {
        val p = player ?: return
        if (p.currentTracks.groups.none { it.type == type }) {
            Toast.makeText(this, "$title options available nahit", Toast.LENGTH_SHORT).show()
            return
        }
        TrackSelectionDialogBuilder(this, title, p, type).build().show()
    }

    private fun showSpeeds() {
        val speeds = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        AlertDialog.Builder(this)
            .setTitle("Playback Speed")
            .setItems(speeds.map { "${it}x" }.toTypedArray()) { _, i ->
                player?.setPlaybackSpeed(speeds[i])
            }
            .show()
    }

    private fun playStream(url: String, referer: String, origin: String, ua: String) {
        cancelNextPrompt()
        if (currentUrl.isNotEmpty() && currentUrl != url && player?.playbackState != Player.STATE_ENDED) {
            player?.let { saveProgress(currentUrl, it.currentPosition) }
        }

        currentUrl = url
        homeView?.let { rootFrame.removeView(it) }
        homeView = null
        closeWeb()
        if (url.contains("/embed/")) {
            openWeb(url, referer)
            return
        }
        playerView.visibility = View.VISIBLE
        playerView.requestFocus()
        val show = lastShow
        if (queueIndex >= 0 && show != null) {
            prefs.edit().putString("last_${show.first}", "$lastSeason,$queueIndex").apply()
        }
        episodesBtn.visibility = if (queueIndex >= 0) View.VISIBLE else View.GONE
        currentReferer = referer
        currentOrigin = origin
        currentUa = if (ua.isNotEmpty()) ua else defaultUa

        val headers = mutableMapOf<String, String>()
        var ref = referer
        var orig = origin

        if (ref.isEmpty() && orig.isNotEmpty()) {
            ref = orig.trimEnd('/') + "/"
        }

        if (ref.isNotEmpty()) headers["Referer"] = ref
        if (orig.isNotEmpty()) headers["Origin"] = orig

        val dataSourceFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(currentUa)
            .setDefaultRequestProperties(headers)
            .setAllowCrossProtocolRedirects(true)

        val mediaSource = DefaultMediaSourceFactory(dataSourceFactory)
            .createMediaSource(MediaItem.Builder()
                .setUri(url)
                .apply { if (url.contains(".m3u8")) setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8) }
                .build())

        val savedPos = getSavedProgress(url)

        player?.apply {
            setMediaSource(mediaSource)
            prepare()
            if (savedPos > 5000L) {
                seekTo(savedPos)
                Toast.makeText(this@MainActivity, "Resumed from ${formatTime(savedPos)}", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@MainActivity, "Loading Stream...", Toast.LENGTH_SHORT).show()
            }
            playWhenReady = true
        }
        topBar.visibility = View.GONE
    }

    // Embed page video file nahi hoti, isliye WebView mein chalti hai
    private fun openWeb(url: String, referer: String) {
        player?.stop()
        playerView.hideController()
        playerView.visibility = View.GONE
        topBar.visibility = View.GONE
        val host = Uri.parse(url).host
        val web = android.webkit.WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            webChromeClient = android.webkit.WebChromeClient()
            webViewClient = object : android.webkit.WebViewClient() {
                // Ads ke redirect roko
                override fun shouldOverrideUrlLoading(
                    view: android.webkit.WebView, request: android.webkit.WebResourceRequest
                ) = request.isForMainFrame && request.url.host != host
            }
        }
        webView = web
        rootFrame.addView(web, FrameLayout.LayoutParams(-1, -1))
        web.requestFocus()
        web.loadUrl(url, if (referer.isEmpty()) emptyMap() else mapOf("Referer" to referer))
    }

    private fun closeWeb() {
        webView?.let {
            rootFrame.removeView(it)
            it.destroy()
        }
        webView = null
    }

    private fun startProgressWatcher() {
        val watcher = object : Runnable {
            override fun run() {
                player?.let { p ->
                    if (currentUrl.isNotEmpty() && p.isPlaying) {
                        val pos = p.currentPosition
                        val dur = p.duration
                        if (dur > 0) {
                            saveProgress(currentUrl, pos)
                            val remaining = dur - pos
                            if (remaining <= 30000L && hasNext()) {
                                showNextEpisodePrompt()
                            } else {
                                cancelNextPrompt()
                            }
                        }
                    }
                }
                handler.postDelayed(this, 1000)
            }
        }
        handler.post(watcher)
    }

    private fun showNextEpisodePrompt() {
        nextEpisodeBtn.visibility = View.VISIBLE
        if (!isNextPromptShown) {
            playerView.hideController()
            nextEpisodeBtn.requestFocus()
        }
        isNextPromptShown = true
    }

    private fun cancelNextPrompt() {
        if (!isNextPromptShown) return
        isNextPromptShown = false
        val hadFocus = nextEpisodeBtn.hasFocus()
        nextEpisodeBtn.visibility = View.GONE
        if (hadFocus) playerView.requestFocus()
    }

    private fun playNextEpisodeNow() {
        val nextUrl = getNextEpisodeCandidate()
        if (nextUrl.isEmpty()) {
            Toast.makeText(this, "Next episode ready nahi, list madhun nivda", Toast.LENGTH_LONG).show()
            openCurrentList()
            return
        }
        cancelNextPrompt()
        if (queueIndex >= 0) {
            queueIndex++
            titleText.text = episodeQueue[queueIndex].first
        } else {
            titleText.text = "Next Episode"
        }
        nextEpisodeUrl = ""
        playStream(nextUrl, currentReferer, currentOrigin, currentUa)
    }

    private fun hasNext() = queueIndex >= 0 || getNextEpisodeCandidate().isNotEmpty()

    private fun openCurrentList() {
        val show = lastShow
        if (show != null && lastSeason > 0) openEpisodePicker(show.first, show.second, lastSeason)
        else showHome()
    }

    private fun getNextEpisodeCandidate(): String {
        if (isMovie) return ""
        if (queueIndex >= 0) return episodeQueue.getOrNull(queueIndex + 1)?.second ?: ""
        if (nextEpisodeUrl.isNotEmpty() && !nextEpisodeUrl.contains("/watch/")) return nextEpisodeUrl
        return guessNextEpisodeUrl(currentUrl)
    }

    private fun guessNextEpisodeUrl(url: String): String {
        val pattern = Pattern.compile("(?i)(episode[=_-]?|ep[=_-]?|e)(\\d{1,3})")
        val matcher = pattern.matcher(url)
        var lastMatchStart = -1
        var lastMatchEnd = -1
        var prefix = ""
        var numStr = ""

        while (matcher.find()) {
            lastMatchStart = matcher.start()
            lastMatchEnd = matcher.end()
            prefix = matcher.group(1) ?: ""
            numStr = matcher.group(2) ?: ""
        }

        if (lastMatchStart != -1 && numStr.isNotEmpty()) {
            val nextNum = numStr.toInt() + 1
            val formattedNext = nextNum.toString().padStart(numStr.length, '0')
            return url.substring(0, lastMatchStart) + prefix + formattedNext + url.substring(lastMatchEnd)
        }
        return ""
    }

    private fun saveProgress(url: String, posMs: Long) {
        if (url.isEmpty()) return
        prefs.edit().putLong("pos_${url.hashCode()}", posMs).apply()
    }

    private fun getSavedProgress(url: String): Long {
        if (url.isEmpty()) return 0L
        return prefs.getLong("pos_${url.hashCode()}", 0L)
    }

    private fun formatTime(ms: Long): String {
        val totalSec = ms / 1000
        val min = totalSec / 60
        val sec = totalSec % 60
        return String.format("%02d:%02d", min, sec)
    }

    private fun startFirebasePolling() {
        val runnable = object : Runnable {
            override fun run() {
                if (!isPolling) return
                thread {
                    try {
                        val conn = URL(firebaseUrl).openConnection() as HttpURLConnection
                        conn.connectTimeout = 4000
                        conn.readTimeout = 4000
                        if (conn.responseCode == 200) {
                            val response = conn.inputStream.bufferedReader().readText()
                            val json = JSONObject(response)
                            val fields = json.optJSONObject("fields")
                            if (fields != null) {
                                val url = fields.optJSONObject("url")?.optString("stringValue", "")?.trim() ?: ""
                                val title = fields.optJSONObject("title")?.optString("stringValue", "")?.trim() ?: ""
                                val nextUrl = fields.optJSONObject("next_url")?.optString("stringValue", "")?.trim() ?: ""
                                val referer = fields.optJSONObject("referer")?.optString("stringValue", "")?.trim() ?: ""
                                val origin = fields.optJSONObject("origin")?.optString("stringValue", "")?.trim() ?: ""
                                val ua = fields.optJSONObject("ua")?.optString("stringValue", "")?.trim() ?: ""

                                if (lastFirebaseUrl == null) lastFirebaseUrl = url
                                if (url.isNotEmpty() && url != lastFirebaseUrl) {
                                    lastFirebaseUrl = url
                                    runOnUiThread {
                                        currentDialog?.dismiss()
                                        currentDialog = AlertDialog.Builder(this@MainActivity)
                                            .setTitle("Naya link aaya")
                                            .setMessage(title.ifEmpty { url })
                                            .setPositiveButton("Play") { _, _ ->
                                                titleText.text = title.ifEmpty { "Cast Link" }
                                                isMovie = false
                                                queueIndex = -1
                                                nextEpisodeUrl = nextUrl
                                                playStream(url, referer, origin, ua)
                                            }
                                            .setNegativeButton("Cancel", null)
                                            .show()
                                    }
                                }
                            }
                        }
                        conn.disconnect()
                    } catch (_: Exception) {}
                }
                handler.postDelayed(this, 2000)
            }
        }
        handler.post(runnable)
    }

    // Controls laplele astana Left/Right seedha seek karel
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val isSeekKey = event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
            event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        if (webView == null && homeView == null && isSeekKey && event.action == KeyEvent.ACTION_DOWN &&
            !playerView.isControllerFullyVisible && !nextEpisodeBtn.hasFocus()) {
            return onKeyDown(event.keyCode, event)
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (homeView != null) {
            if (keyCode == KeyEvent.KEYCODE_BACK) { finish(); return true }
            return super.onKeyDown(keyCode, event)
        }
        if (webView != null) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_MENU) {
                showHome()
                return true
            }
            return super.onKeyDown(keyCode, event)
        }
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            showHome()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (playerView.isControllerFullyVisible) playerView.hideController() else showHome()
            return true
        }
        // Controller (UI) laplela asel tarach Left/Right ne YouTube-style continuous seek
        if (!playerView.isControllerFullyVisible) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT || keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                val isForward = (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
                // Arrow dabun thevla (event.repeatCount > 0) tar speed vadhte
                val step = when {
                    event == null || event.repeatCount == 0 -> 10000L
                    event.repeatCount < 5 -> 15000L
                    event.repeatCount < 12 -> 30000L
                    else -> 60000L
                }
                player?.let { p ->
                    val dur = p.duration.coerceAtLeast(0L)
                    val delta = if (isForward) step else -step
                    val target = (p.currentPosition + delta).coerceIn(0L, dur)
                    p.seekTo(target)
                    val sign = if (isForward) "⏩ +" else "⏪ -"
                    seekHoldToast?.cancel()
                    seekHoldToast = Toast.makeText(
                        this,
                        "$sign${step / 1000}s  (${formatTime(target)})",
                        Toast.LENGTH_SHORT
                    )
                    seekHoldToast?.show()
                }
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                playerView.showController()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun hideSystemUI() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).let { controller ->
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onPause() {
        super.onPause()
        player?.let { if (currentUrl.isNotEmpty()) saveProgress(currentUrl, it.currentPosition) }
    }

    override fun onDestroy() {
        isPolling = false
        cancelNextPrompt()
        closeWeb()
        handler.removeCallbacksAndMessages(null)
        player?.let {
            if (currentUrl.isNotEmpty()) saveProgress(currentUrl, it.currentPosition)
            it.release()
        }
        super.onDestroy()
    }
}
