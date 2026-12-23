package com.tlc.player

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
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
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.regex.Pattern
import kotlin.concurrent.thread

@UnstableApi
class MainActivity : AppCompatActivity() {

    private lateinit var playerView: PlayerView
    private lateinit var urlInput: EditText
    private lateinit var topBar: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var nextEpisodeBtn: Button
    private var player: ExoPlayer? = null

    private val firebaseUrl = "https://firestore.googleapis.com/v1/projects/tv-stream-40b76/databases/(default)/documents/stream/current"
    private val defaultUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private var currentUrl = ""
    private var currentReferer = ""
    private var currentOrigin = ""
    private var currentUa = defaultUa
    private var nextEpisodeUrl = ""
    private var lastFirebaseUrl = ""

    private val handler = Handler(Looper.getMainLooper())
    private var isPolling = true
    private var isNextPromptShown = false
    private var nextTimer: CountDownTimer? = null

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
                if (visibility == View.VISIBLE) {
                    topBar.visibility = View.VISIBLE
                } else {
                    topBar.visibility = View.GONE
                }
            })
        }

        // 2. Floating Sleek Top Bar (Dark Purple Glass Style)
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

        titleText = TextView(this).apply {
            text = "TLC Stream Player"
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(4, 0, 4, 12)
        }

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val inputBg = GradientDrawable().apply {
            setColor(Color.parseColor("#9909070E"))
            cornerRadius = 18f
            setStroke(2, Color.parseColor("#3B2B63"))
        }

        urlInput = EditText(this).apply {
            hint = "Stream URL paste kara..."
            setHintTextColor(Color.parseColor("#A1A1AA"))
            setTextColor(Color.WHITE)
            textSize = 13f
            background = inputBg
            setPadding(28, 18, 28, 18)
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, 14, 0)
            }
        }

        val btnBg = GradientDrawable().apply {
            setColor(Color.parseColor("#7C3AED"))
            cornerRadius = 18f
        }

        val loadBtn = Button(this).apply {
            text = "▶ Play"
            background = btnBg
            setTextColor(Color.WHITE)
            textSize = 13f
            isAllCaps = false
            setPadding(34, 14, 34, 14)
            setOnClickListener {
                val url = urlInput.text.toString().trim()
                if (url.isNotEmpty()) {
                    nextEpisodeUrl = ""
                    titleText.text = "Playing Stream"
                    playStream(url, "", "", defaultUa)
                }
            }
        }

        inputRow.addView(urlInput)
        inputRow.addView(loadBtn)
        topBar.addView(titleText)
        topBar.addView(inputRow)

        // 3. Floating "Next Episode" Button (Bottom Right)
        val nextBtnBg = GradientDrawable().apply {
            setColor(Color.parseColor("#E67C3AED"))
            cornerRadius = 24f
            setStroke(2, Color.parseColor("#A78BFA"))
        }

        nextEpisodeBtn = Button(this).apply {
            text = "⏭ Next Episode"
            background = nextBtnBg
            setTextColor(Color.WHITE)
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
            setOnClickListener {
                playNextEpisodeNow()
            }
        }

        rootFrame.addView(playerView)
        rootFrame.addView(topBar)
        rootFrame.addView(nextEpisodeBtn)
        setContentView(rootFrame)

        initPlayer()
        startFirebasePolling()
        startProgressWatcher()
    }

    private fun initPlayer() {
        player = ExoPlayer.Builder(this).build().apply {
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_ENDED) {
                        saveProgress(currentUrl, 0L) // Samplyavar reset kara
                        val candidate = getNextEpisodeCandidate()
                        if (candidate.isNotEmpty()) {
                            playNextEpisodeNow()
                        }
                    }
                }
            })
        }
        playerView.player = player
    }

    private fun playStream(url: String, referer: String, origin: String, ua: String) {
        cancelNextPrompt()
        if (currentUrl.isNotEmpty() && currentUrl != url) {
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
                            // Dar 3 second ni progress save kara
                            saveProgress(currentUrl, pos)

                            // Episode sampaychya 30 second aadhi Next Episode button dakhva
                            val remaining = dur - pos
                            if (remaining in 1000L..30000L && !isNextPromptShown && getNextEpisodeCandidate().isNotEmpty()) {
                                showNextEpisodePrompt()
                            }
                        }
                    }
                }
                handler.postDelayed(this, 3000)
            }
        }
        handler.post(watcher)
    }

    private fun showNextEpisodePrompt() {
        isNextPromptShown = true
        nextEpisodeBtn.visibility = View.VISIBLE
        nextTimer?.cancel()
        nextTimer = object : CountDownTimer(10000, 1000) {
            override fun onTick(millisUntilFinished: Long) {
                val sec = (millisUntilFinished / 1000) + 1
                nextEpisodeBtn.text = "⏭ Next Episode (${sec}s)"
            }

            override fun onFinish() {
                playNextEpisodeNow()
            }
        }.start()
    }

    private fun cancelNextPrompt() {
        isNextPromptShown = false
        nextTimer?.cancel()
        nextEpisodeBtn.visibility = View.GONE
    }

    private fun playNextEpisodeNow() {
        val nextUrl = getNextEpisodeCandidate()
        if (nextUrl.isEmpty()) return
        cancelNextPrompt()
        urlInput.setText(nextUrl)
        titleText.text = "Next Episode"
        nextEpisodeUrl = "" // Reset for the following episode
        playStream(nextUrl, currentReferer, currentOrigin, currentUa)
    }

    private fun getNextEpisodeCandidate(): String {
        if (nextEpisodeUrl.isNotEmpty()) return nextEpisodeUrl
        return guessNextEpisodeUrl(currentUrl)
    }

    // URL madhe E01/ep1/episode=1 asel tar automatic next number banvato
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

                                if (url.isNotEmpty() && url != lastFirebaseUrl) {
                                    lastFirebaseUrl = url
                                    runOnUiThread {
                                        urlInput.setText(url)
                                        if (title.isNotEmpty()) titleText.text = title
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

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU || (keyCode == KeyEvent.KEYCODE_BACK && topBar.visibility == View.GONE)) {
            topBar.visibility = View.VISIBLE
            return true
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
