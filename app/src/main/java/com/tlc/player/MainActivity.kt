package com.tlc.player

import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

@UnstableApi
class MainActivity : AppCompatActivity() {

    private lateinit var playerView: PlayerView
    private lateinit var urlInput: EditText
    private lateinit var topBar: LinearLayout
    private var player: ExoPlayer? = null

    // Tumchya TLCPlayer.pyw madhli same Firestore URL
    private val firebaseUrl = "https://firestore.googleapis.com/v1/projects/tv-stream-40b76/databases/(default)/documents/stream/current"
    private val defaultUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private var lastFirebaseUrl = ""
    private val handler = Handler(Looper.getMainLooper())
    private var isPolling = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemUI()

        // Programmatic UI (XML layout file banvaychi garaj nahi)
        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0D0B14.toInt())
        }

        // Top Bar (URL paste karnya sathi)
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xFF120F1C.toInt())
            setPadding(16, 12, 16, 12)
            gravity = Gravity.CENTER_VERTICAL
        }

        urlInput = EditText(this).apply {
            hint = "Stream URL paste kara..."
            setHintTextColor(0xFFA1A1AA.toInt())
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0xFF09070E.toInt())
            setPadding(20, 14, 20, 14)
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val loadBtn = Button(this).apply {
            text = "▶ Load"
            setBackgroundColor(0xFF7C3AED.toInt())
            setTextColor(0xFFFFFFFF.toInt())
            setOnClickListener {
                val url = urlInput.text.toString().trim()
                if (url.isNotEmpty()) {
                    playStream(url, "", "", defaultUa)
                }
            }
        }

        val hideBtn = Button(this).apply {
            text = "Full"
            setBackgroundColor(0xFF1A1625.toInt())
            setTextColor(0xFFFFFFFF.toInt())
            setOnClickListener {
                topBar.visibility = View.GONE
            }
        }

        topBar.addView(urlInput)
        topBar.addView(loadBtn)
        topBar.addView(hideBtn)

        // Video Player Area
        playerView = PlayerView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
        }

        rootLayout.addView(topBar)
        rootLayout.addView(playerView)
        setContentView(rootLayout)

        initPlayer()
        startFirebasePolling()
    }

    private fun initPlayer() {
        player = ExoPlayer.Builder(this).build()
        playerView.player = player
    }

    private fun playStream(url: String, referer: String, origin: String, ua: String) {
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
            .setUserAgent(if (ua.isNotEmpty()) ua else defaultUa)
            .setDefaultRequestProperties(headers)
            .setAllowCrossProtocolRedirects(true)

        val mediaSource = DefaultMediaSourceFactory(dataSourceFactory)
            .createMediaSource(MediaItem.fromUri(url))

        player?.apply {
            setMediaSource(mediaSource)
            prepare()
            playWhenReady = true
        }
        Toast.makeText(this, "Stream Loading...", Toast.LENGTH_SHORT).show()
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
                                val referer = fields.optJSONObject("referer")?.optString("stringValue", "")?.trim() ?: ""
                                val origin = fields.optJSONObject("origin")?.optString("stringValue", "")?.trim() ?: ""
                                val ua = fields.optJSONObject("ua")?.optString("stringValue", "")?.trim() ?: ""

                                if (url.isNotEmpty() && url != lastFirebaseUrl) {
                                    lastFirebaseUrl = url
                                    runOnUiThread {
                                        urlInput.setText(url)
                                        topBar.visibility = View.GONE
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

    // TV Remote chya Menu / Back button ne Top Bar parat aananyasathi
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

    override fun onDestroy() {
        isPolling = false
        handler.removeCallbacksAndMessages(null)
        player?.release()
        super.onDestroy()
    }
}
