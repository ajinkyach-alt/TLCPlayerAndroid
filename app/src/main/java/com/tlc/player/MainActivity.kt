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
    private var currentDialog: AlertDialog? = null
    private var lastShow: Triple<String, String, Int>? = null
    private var lastSeason = 0
    private lateinit var topBar: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var nextEpisodeBtn: Button
    private var player: ExoPlayer? = null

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

        val rootFrame = FrameLayout(this).apply {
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
            setOnClickListener { openCurrentList() }
        }

        titleText = TextView(this).apply {
            text = "TLC Stream Player"
            setTextColor(Color.WHITE)
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        headerRow.addView(backBtn)
        headerRow.addView(titleText)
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
        openSeriesPicker()
    }

    // ---------------- FIRESTORE SERIES PICKER ----------------
    private fun openSeriesPicker() {
        Toast.makeText(this, "Loading Series...", Toast.LENGTH_SHORT).show()
        thread {
            try {
                val conn = URL("$baseFirestore/series").openConnection() as HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                val text = conn.inputStream.bufferedReader().readText()
                conn.disconnect()

                val docs = JSONObject(text).optJSONArray("documents")
                val names = mutableListOf<String>()
                val ids = mutableListOf<String>()
                val seasonCounts = mutableListOf<Int>()

                if (docs != null) {
                    for (i in 0 until docs.length()) {
                        val doc = docs.getJSONObject(i)
                        val fields = doc.optJSONObject("fields") ?: continue
                        val showId = fields.optJSONObject("show_id")?.optString("stringValue") ?: continue
                        val title = fields.optJSONObject("title_mr")?.optString("stringValue")?.takeIf { it.isNotBlank() }     ?: fields.optJSONObject("title_hi")?.optString("stringValue")?.takeIf { it.isNotBlank() }     ?: fields.optJSONObject("title")?.optString("stringValue")     ?: "Series $showId"
                        val totalS = fields.optJSONObject("total_seasons")?.optString("integerValue")?.toIntOrNull() ?: 1
                        names.add("$title ($totalS Seasons)")
                        ids.add(showId)
                        seasonCounts.add(totalS)
                    }
                }

                runOnUiThread {
                    if (names.isEmpty()) {
                        Toast.makeText(this, "Firestore madhe ekahi series nahiye.", Toast.LENGTH_SHORT).show()
                    } else {
                        showList("Select Series", names.toTypedArray(), 0, { goBackFromSeries() }) { which ->
                            openSeasonPicker(ids[which], names[which].substringBefore(" ("), seasonCounts[which])
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    showList("Internet check kara", arrayOf("Retry"), 0, { goBackFromSeries() }) { openSeriesPicker() }
                }
            }
        }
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

    private fun goBackFromSeries() {
    finish()
}

    private fun openSeasonPicker(showId: String, title: String, totalSeasons: Int) {
        lastShow = Triple(showId, title, totalSeasons)
        val labels = (1..totalSeasons).map { "Season $it" }.toTypedArray()
        showList(title, labels, 0, { openSeriesPicker() }) { which ->
            openEpisodePicker(showId, title, which + 1)
        }
    }

    private fun openEpisodePicker(showId: String, title: String, season: Int) {
        Toast.makeText(this, "Loading Season $season...", Toast.LENGTH_SHORT).show()
        thread {
            try {
                val url = "$baseFirestore/series/$showId/seasons/s$season/episodes?pageSize=100"
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                val text = conn.inputStream.bufferedReader().readText()
                conn.disconnect()

                val docs = JSONObject(text).optJSONArray("documents")
                data class EpItem(val num: Int, val label: String, val streamUrl: String, val pageUrl: String, val nextUrl: String)
                val list = mutableListOf<EpItem>()

                if (docs != null) {
                    for (i in 0 until docs.length()) {
                        val fields = docs.getJSONObject(i).optJSONObject("fields") ?: continue
                        val epNum = fields.optJSONObject("episode")?.optString("integerValue")?.toIntOrNull() ?: (i + 1)
                        val epTitle = fields.optJSONObject("title")?.optString("stringValue") ?: "S${season}E$epNum"
                        val streamUrl = fields.optJSONObject("url")?.optString("stringValue") ?: ""
                        val pageUrl = fields.optJSONObject("page_url")?.optString("stringValue") ?: ""
                        val nextUrl = fields.optJSONObject("next_url")?.optString("stringValue")
                            ?: fields.optJSONObject("next_page_url")?.optString("stringValue") ?: ""
                        list.add(EpItem(epNum, epTitle, streamUrl, pageUrl, nextUrl))
                    }
                }
                list.sortBy { it.num }

                runOnUiThread {
                    if (list.isEmpty()) {
                        Toast.makeText(this, "Episodes sapadle nahit.", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    val labels = list.map { if (it.streamUrl.isNotEmpty()) "${it.label} [Ready]" else it.label }.toTypedArray()
                    lastSeason = season
                    val playing = list.indexOfFirst { it.streamUrl == currentUrl }.coerceAtLeast(0)
                    val back = { openSeasonPicker(showId, title, lastShow?.third ?: season) }
                    showList("$title - Season $season", labels, playing, back) { which ->
                        val ep = list[which]
                        if (ep.streamUrl.isEmpty()) {
                            Toast.makeText(this, "Ha episode ajun ready nahi", Toast.LENGTH_LONG).show()
                            openEpisodePicker(showId, title, season)
                        } else {
                            titleText.text = ep.label
                            nextEpisodeUrl = ep.nextUrl
                            episodeQueue = list.map { it.label to it.streamUrl }
                            queueIndex = which
                            playStream(ep.streamUrl, "", "", defaultUa)
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Episode load error", Toast.LENGTH_SHORT).show()
                    openSeasonPicker(showId, title, lastShow?.third ?: season)
                }
            }
        }
    }

    // ---------------- PLAYER CORE ----------------
    private fun initPlayer() {
        val trackSelector = DefaultTrackSelector(this).apply {
            setParameters(
                buildUponParameters()
                    .setForceHighestSupportedBitrate(true)
                    .setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
                    .setMaxVideoBitrate(Int.MAX_VALUE)
            )
        }

        player = ExoPlayer.Builder(this)
            .setTrackSelector(trackSelector)
            .build()
            .apply {
                addListener(object : Player.Listener {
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
            nextFocusUpId = id
            setOnFocusChangeListener { v, f -> v.scaleY = if (f) 1.8f else 1f }
        }
    } // <-- YE CLOSING BRACE MISSING THA (initPlayer yahan band hota hai)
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
        currentReferer = referer
        currentOrigin = origin
        currentUa = if (ua.isNotEmpty()) ua else defaultUa

        val headers = mutableMapOf<String, String>()
        var ref = referer
        var orig = origin

        if (ref.isEmpty() && orig.isNotEmpty()) {
            ref = orig.trimEnd('/') + "/"
        } else if (ref.isEmpty() && orig.isEmpty()) {
            try {
                val uri = Uri.parse(url)
                val base = "${uri.scheme}://${uri.authority}/"
                ref = base
                orig = base.trimEnd('/')
            } catch (_: Exception) {}
        }

        if (ref.isNotEmpty()) headers["Referer"] = ref
        if (orig.isNotEmpty()) headers["Origin"] = orig

        val dataSourceFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(currentUa)
            .setDefaultRequestProperties(headers)
            .setAllowCrossProtocolRedirects(true)

        val mediaSource = DefaultMediaSourceFactory(dataSourceFactory)
            .createMediaSource(MediaItem.fromUri(url))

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
        else openSeriesPicker()
    }

    private fun getNextEpisodeCandidate(): String {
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
                                        if (title.isNotEmpty()) titleText.text = title
                                        queueIndex = -1
                                        nextEpisodeUrl = nextUrl
                                        playStream(url, referer, origin, ua)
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
        if (isSeekKey && event.action == KeyEvent.ACTION_DOWN &&
            !playerView.isControllerFullyVisible && !nextEpisodeBtn.hasFocus()) {
            return onKeyDown(event.keyCode, event)
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            openSeriesPicker()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (playerView.isControllerFullyVisible) playerView.hideController() else openCurrentList()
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
        handler.removeCallbacksAndMessages(null)
        player?.let {
            if (currentUrl.isNotEmpty()) saveProgress(currentUrl, it.currentPosition)
            it.release()
        }
        super.onDestroy()
    }
}
