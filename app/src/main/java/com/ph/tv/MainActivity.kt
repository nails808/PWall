// language: Kotlin, file: MainActivity.kt, target: Android TV / Leanback, minSdk 24
// *Pornhub webmasters + page scrape for mediaDefinitions; HLS via Media3. Rate-limit friendly, UA required.*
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
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

class MainActivity : AppCompatActivity() {

    private lateinit var searchPanel: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var playBtn: Button
    private lateinit var statusText: TextView
    private lateinit var playerView: PlayerView
    private lateinit var overlayTitle: TextView

    private var player: ExoPlayer? = null
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val videoQueue = mutableListOf<VideoEntry>()
    private val history = mutableListOf<VideoEntry>()
    private var currentIndex = -1
    private var currentSearch = ""
    private var fetchJob: Job? = null
    private var isPlayingMode = false

    data class VideoEntry(
        val id: String,
        val title: String,
        val url: String,
        var streamUrl: String? = null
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
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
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
                statusText.text = "Found ${list.size} videos — starting shuffle"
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
        // Pull a few pages for a decent pool
        for (page in 1..4) {
            val url = "https://www.pornhub.com/webmasters/search?search=$encoded&thumbsize=medium&page=$page&ordering=mostviewed"
            val body = httpGet(url) ?: continue
            val json = JSONObject(body)
            val videos = json.optJSONArray("videos") ?: continue
            for (i in 0 until videos.length()) {
                val v = videos.getJSONObject(i)
                val id = v.optString("video_id")
                val title = v.optString("title")
                val link = v.optString("url")
                if (id.isNotBlank()) {
                    results.add(VideoEntry(id, title, link))
                }
            }
            if (results.size >= 80) break
            delay(300) // polite
        }
        return results.distinctBy { it.id }
    }

    private suspend fun resolveStream(entry: VideoEntry): String? {
        if (entry.streamUrl != null) return entry.streamUrl
        val pageUrl = if (entry.url.isNotBlank()) entry.url
        else "https://www.pornhub.com/view_video.php?viewkey=${entry.id}"
        val html = httpGet(pageUrl) ?: return null
        // mediaDefinitions is a JSON array embedded in the page
        val stream = extractBestHls(html)
        entry.streamUrl = stream
        return stream
    }

    private fun extractBestHls(html: String): String? {
        // Locate mediaDefinitions array robustly (balanced brackets)
        val key = "\"mediaDefinitions\""
        var idx = html.indexOf(key)
        if (idx < 0) idx = html.indexOf("mediaDefinitions")
        if (idx >= 0) {
            val start = html.indexOf('[', idx)
            if (start >= 0) {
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
                if (end > start) {
                    try {
                        val arr = JSONArray(html.substring(start, end + 1))
                        var bestUrl: String? = null
                        var bestQ = -1
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            val format = obj.optString("format", "")
                            val q = when (val qv = obj.opt("quality")) {
                                is Number -> qv.toInt()
                                is JSONArray -> if (qv.length() > 0) qv.optInt(0) else 0
                                is String -> qv.toIntOrNull() ?: 0
                                else -> 0
                            }
                            val videoUrl = obj.optString("videoUrl")
                            if (format.equals("hls", ignoreCase = true) && videoUrl.isNotBlank() && q >= bestQ) {
                                bestQ = q
                                bestUrl = videoUrl
                            }
                        }
                        if (bestUrl != null) return bestUrl
                    } catch (_: Exception) { /* fall through */ }
                }
            }
        }
        // Fallback: any .m3u8 from phncdn / cv
        val m3u8 = Pattern.compile("https?://[^\"'\\s]+\\.m3u8[^\"'\\s]*").matcher(html)
        val candidates = mutableListOf<String>()
        while (m3u8.find()) {
            val u = m3u8.group()
            if (u.contains("phncdn") || u.contains("pornhub") || u.contains("cv.")) {
                candidates.add(u)
            }
        }
        return candidates.maxByOrNull { it.length }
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

    private fun ensurePlayer() {
        if (player != null) return
        player = ExoPlayer.Builder(this).build().also { p ->
            playerView.player = p
            p.repeatMode = Player.REPEAT_MODE_OFF
            p.playWhenReady = true
            p.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_ENDED) {
                        playNext()
                    }
                }
                override fun onPlayerError(error: PlaybackException) {
                    overlayTitle.text = "Stream error — skipping…"
                    lifecycleScope.launch {
                        delay(800)
                        playNext()
                    }
                }
            })
        }
    }

    private fun playNext() {
        if (videoQueue.isEmpty()) {
            // re-shuffle history or re-fetch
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
        // move current back to front of queue, pop previous
        val current = history.removeAt(history.lastIndex)
        videoQueue.add(0, current)
        val prev = history.last()
        currentIndex = history.lastIndex
        playEntry(prev)
    }

    private fun playEntry(entry: VideoEntry) {
        overlayTitle.text = entry.title
        lifecycleScope.launch {
            val stream = withContext(Dispatchers.IO) { resolveStream(entry) }
            if (stream.isNullOrBlank()) {
                overlayTitle.text = "No stream — next…"
                delay(600)
                playNext()
                return@launch
            }
            withContext(Dispatchers.Main) {
                ensurePlayer()
                val item = MediaItem.fromUri(stream)
                player?.setMediaItem(item)
                player?.prepare()
                player?.play()
            }
        }
    }

    private suspend fun httpGet(url: String): String? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
                .header("Accept", "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Referer", "https://www.pornhub.com/")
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
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (isPlayingMode) {
                    playNext()
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_REWIND -> {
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
                // second back exits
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
