// language: Kotlin, file: MainActivity.kt, target: Android TV / Leanback, minSdk 24
// *Pornhub webmasters + page scrape for mediaDefinitions; HLS via Media3 with UA/Referer.
//  CDN rejects requests without browser-like headers and age cookies.*
package com.ph.tv

import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var searchPanel: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var playBtn: Button
    private lateinit var statusText: TextView
    private lateinit var playerView: PlayerView
    private lateinit var overlayTitle: TextView

    private var player: ExoPlayer? = null

    private val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val videoQueue = mutableListOf<VideoEntry>()
    private val history = mutableListOf<VideoEntry>()
    private var currentIndex = -1
    private var currentSearch = ""
    private var fetchJob: Job? = null
    private var isPlayingMode = false
    private var currentEntry: VideoEntry? = null
    private var currentQualityIndex = 0

    data class VideoEntry(
        val id: String,
        val title: String,
        val url: String,
        /** quality descending (1080, 720, 480, 240) — filled after resolve */
        var streams: List<Pair<Int, String>> = emptyList()
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        searchPanel = findViewById(R.id.searchPanel)
        searchInput = findViewById(R.id.searchInput)
        playBtn = findViewById(R.id.playBtn)
        statusText = findViewById(R.id.statusText)
        playerView = findViewById(R.id.playerView)
        overlayTitle = findViewById(R.id.overlayTitle)

        playerView.useController = false
        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)

        searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                startSearch()
                true
            } else false
        }
        playBtn.setOnClickListener { startSearch() }

        searchInput.requestFocus()
        hideSystemUi()
    }

    private fun hideSystemUi() {
        WindowInsetsControllerCompat(window, window.decorView).let { c ->
            c.hide(WindowInsetsCompat.Type.systemBars())
            c.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun startSearch() {
        val term = searchInput.text.toString().trim()
        if (term.isEmpty()) {
            Toast.makeText(this, "Enter a search term", Toast.LENGTH_SHORT).show()
            return
        }
        currentSearch = term
        statusText.visibility = View.VISIBLE
        statusText.text = "Searching “$term”…"
        playBtn.isEnabled = false

        fetchJob?.cancel()
        fetchJob = lifecycleScope.launch {
            try {
                val list = withContext(Dispatchers.IO) { fetchSearchResults(term) }
                if (list.isEmpty()) {
                    statusText.text = "No results for “$term”"
                    playBtn.isEnabled = true
                    return@launch
                }
                videoQueue.clear()
                videoQueue.addAll(list.shuffled())
                history.clear()
                currentIndex = -1
                statusText.text = "Found ${list.size} — starting"
                enterPlayMode()
                playNext()
            } catch (e: Exception) {
                statusText.text = "Error: ${e.message?.take(80)}"
                playBtn.isEnabled = true
            }
        }
    }

    private suspend fun fetchSearchResults(term: String): List<VideoEntry> {
        val encoded = URLEncoder.encode(term, "UTF-8")
        val results = mutableListOf<VideoEntry>()
        for (page in 1..4) {
            val url =
                "https://www.pornhub.com/webmasters/search?search=$encoded&thumbsize=medium&page=$page&ordering=mostviewed"
            val body = httpGet(url) ?: continue
            val json = JSONObject(body)
            val videos = json.optJSONArray("videos") ?: continue
            for (i in 0 until videos.length()) {
                val v = videos.getJSONObject(i)
                val id = v.optString("video_id")
                val title = v.optString("title")
                val link = v.optString("url")
                if (id.isNotBlank()) results.add(VideoEntry(id, title, link))
            }
            if (results.size >= 80) break
            delay(250)
        }
        return results.distinctBy { it.id }
    }

    /** Resolve all HLS qualities for a video, highest first. */
    private suspend fun resolveStreams(entry: VideoEntry): List<Pair<Int, String>> {
        if (entry.streams.isNotEmpty()) return entry.streams
        val pageUrl = if (entry.url.isNotBlank()) entry.url
        else "https://www.pornhub.com/view_video.php?viewkey=${entry.id}"
        val html = httpGet(pageUrl) ?: return emptyList()
        val streams = extractHlsList(html)
        entry.streams = streams
        return streams
    }

    private fun extractHlsList(html: String): List<Pair<Int, String>> {
        val key = "\"mediaDefinitions\""
        var idx = html.indexOf(key)
        if (idx < 0) idx = html.indexOf("mediaDefinitions")
        if (idx < 0) return fallbackM3u8(html)

        val start = html.indexOf('[', idx)
        if (start < 0) return fallbackM3u8(html)

        var depth = 0
        var end = -1
        for (i in start until html.length) {
            when (html[i]) {
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) {
                        end = i
                        break
                    }
                }
            }
        }
        if (end <= start) return fallbackM3u8(html)

        val out = mutableListOf<Pair<Int, String>>()
        try {
            val arr = JSONArray(html.substring(start, end + 1))
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val format = obj.optString("format", "")
                if (!format.equals("hls", ignoreCase = true)) continue
                val q = when (val qv = obj.opt("quality")) {
                    is Number -> qv.toInt()
                    is String -> qv.toIntOrNull() ?: 0
                    is JSONArray -> if (qv.length() > 0) qv.optInt(0) else 0
                    else -> 0
                }
                val videoUrl = obj.optString("videoUrl")
                if (videoUrl.isNotBlank() && q > 0) out.add(q to videoUrl)
            }
        } catch (_: Exception) {
            return fallbackM3u8(html)
        }
        // Prefer 720, then 480, 1080, 240 — mid qualities more reliable on some CDNs
        val order = listOf(720, 480, 1080, 360, 240)
        return out.sortedWith(compareBy { pair ->
            val pos = order.indexOf(pair.first)
            if (pos >= 0) pos else 100 - pair.first / 10
        })
    }

    private fun fallbackM3u8(html: String): List<Pair<Int, String>> {
        val re = Regex("""https?://[^"'\s]+\.m3u8[^"'\s]*""")
        val hits = re.findAll(html)
            .map { it.value }
            .filter { it.contains("phncdn") || it.contains("cv.") }
            .distinct()
            .toList()
        return hits.mapIndexed { i, u -> (1000 - i) to u }
    }

    private fun enterPlayMode() {
        isPlayingMode = true
        searchPanel.visibility = View.GONE
        playerView.visibility = View.VISIBLE
        overlayTitle.visibility = View.VISIBLE
        ensurePlayer()
        hideSystemUi()
    }

    private fun leavePlayMode() {
        isPlayingMode = false
        player?.stop()
        player?.clearMediaItems()
        playerView.visibility = View.GONE
        overlayTitle.visibility = View.GONE
        searchPanel.visibility = View.VISIBLE
        statusText.visibility = View.GONE
        playBtn.isEnabled = true
        searchInput.requestFocus()
        hideSystemUi()
    }

    private fun mediaHttpFactory(): DefaultHttpDataSource.Factory {
        // Critical: CDN returns 403/410 without browser UA + Referer
        return DefaultHttpDataSource.Factory()
            .setUserAgent(UA)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(12_000)
            .setReadTimeoutMs(20_000)
            .setDefaultRequestProperties(
                mapOf(
                    "Referer" to "https://www.pornhub.com/",
                    "Origin" to "https://www.pornhub.com",
                    "Accept" to "*/*",
                    "Accept-Language" to "en-US,en;q=0.9"
                )
            )
    }

    private fun ensurePlayer() {
        if (player != null) return
        val http = mediaHttpFactory()
        val mediaSourceFactory = DefaultMediaSourceFactory(this)
            .setDataSourceFactory(http)

        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
            .also { p ->
                playerView.player = p
                p.repeatMode = Player.REPEAT_MODE_OFF
                p.playWhenReady = true
                p.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_ENDED) playNext()
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        val msg = error.message?.take(60) ?: "stream error"
                        overlayTitle.text = "Retry… $msg"
                        // Try next quality of same video, else next video
                        lifecycleScope.launch {
                            delay(400)
                            if (!tryNextQuality()) playNext()
                        }
                    }
                })
            }
    }

    private fun tryNextQuality(): Boolean {
        val entry = currentEntry ?: return false
        currentQualityIndex++
        if (currentQualityIndex >= entry.streams.size) return false
        val (q, url) = entry.streams[currentQualityIndex]
        overlayTitle.text = "${entry.title}  ·  ${q}p"
        playUrl(url)
        return true
    }

    private fun playNext() {
        if (videoQueue.isEmpty()) {
            if (history.isNotEmpty()) {
                videoQueue.addAll(history.shuffled())
                history.clear()
            } else {
                leavePlayMode()
                statusText.visibility = View.VISIBLE
                statusText.text = "Queue empty"
                return
            }
        }
        val next = videoQueue.removeAt(0)
        history.add(next)
        currentIndex = history.lastIndex
        playEntry(next)
    }

    private fun playPrevious() {
        if (history.size < 2) return
        val current = history.removeAt(history.lastIndex)
        videoQueue.add(0, current)
        val prev = history.last()
        currentIndex = history.lastIndex
        playEntry(prev)
    }

    private fun playEntry(entry: VideoEntry) {
        currentEntry = entry
        currentQualityIndex = 0
        overlayTitle.text = entry.title
        lifecycleScope.launch {
            val streams = withContext(Dispatchers.IO) { resolveStreams(entry) }
            if (streams.isEmpty()) {
                overlayTitle.text = "No stream — next…"
                delay(500)
                playNext()
                return@launch
            }
            entry.streams = streams
            val (q, url) = streams[0]
            overlayTitle.text = "${entry.title}  ·  ${q}p"
            withContext(Dispatchers.Main) {
                ensurePlayer()
                playUrl(url)
            }
        }
    }

    private fun playUrl(url: String) {
        val p = player ?: return
        // Explicit HLS source so Media3 doesn't mis-detect
        val http = mediaHttpFactory()
        val item = MediaItem.fromUri(url)
        val source = if (url.contains(".m3u8")) {
            HlsMediaSource.Factory(http).createMediaSource(item)
        } else {
            ProgressiveMediaSource.Factory(http).createMediaSource(item)
        }
        p.setMediaSource(source)
        p.prepare()
        p.play()
    }

    private suspend fun httpGet(url: String): String? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header(
                    "Accept",
                    "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8"
                )
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Referer", "https://www.pornhub.com/")
                .header("Origin", "https://www.pornhub.com")
                // Age-gate cookies — required or page may omit mediaDefinitions
                .header(
                    "Cookie",
                    "age_verified=1; accessAgeDisclaimerPH=1; accessPH=1; cookiesBanner=1"
                )
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                resp.body?.string()
            }
        } catch (_: Exception) {
            null
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (isPlayingMode) {
                    playNext()
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (isPlayingMode) {
                    playPrevious()
                    return true
                }
            }
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                if (isPlayingMode) {
                    leavePlayMode()
                    return true
                }
                finish()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> {
                player?.let {
                    if (it.isPlaying) it.pause() else it.play()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onStop() {
        super.onStop()
        player?.pause()
    }

    override fun onDestroy() {
        fetchJob?.cancel()
        player?.release()
        player = null
        super.onDestroy()
    }
}
