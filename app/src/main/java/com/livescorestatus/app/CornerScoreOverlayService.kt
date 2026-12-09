package com.livescorestatus.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CornerScoreOverlayService : Service() {

    companion object {
        const val ACTION_START = "com.livescorestatus.app.ACTION_START"
        const val ACTION_UPDATE = "com.livescorestatus.app.ACTION_UPDATE"
        const val ACTION_STOP = "com.livescorestatus.app.ACTION_STOP"

        const val EXTRA_SPORT_SLUG = "extra_sport_slug"
        const val EXTRA_MATCH_KEY = "extra_match_key"
        const val EXTRA_SCORE_TEXT = "extra_score_text"
        const val EXTRA_API_URL = "extra_api_url"

        const val PREFS_NAME = "live_score_prefs"
        const val KEY_SPORT_SLUG = "pref_sport_slug"
        const val KEY_MATCH_ID = "pref_match_id"
        const val KEY_SCORE_TEXT = "pref_score_text"
        const val KEY_API_URL = "pref_api_url"
        const val KEY_BATTERY_PROMPTED = "pref_battery_prompted"

        const val CRICAPI_KEY = "YOUR_CRICAPI_KEY"

        private const val CHANNEL_ID = "live_score_overlay_channel"
        private const val NOTIFICATION_ID = 1042
        private const val POLL_INTERVAL_MS = 10_000L
    }

    private var windowManager: WindowManager? = null
    private var overlayTextView: TextView? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var currentSportSlug: String = "football"
    private var currentMatchId: String = ""
    private var currentScoreText: String = "LIVE"
    private var currentApiUrl: String = ""
    private var pulseBright: Boolean = true

    @Volatile
    private var isLoopRunning: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val httpClient = OkHttpClient.Builder()
        .callTimeout(10, TimeUnit.SECONDS)
        .cache(null)
        .build()

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isLoopRunning) return
            bgExecutor.execute {
                if (!isLoopRunning) return@execute
                fetchScoreOnce()
            }
            mainHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        loadSavedMatchState()
        acquireWakeLock()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopServiceAndCleanup()
                return START_NOT_STICKY
            }
            ACTION_UPDATE, null -> {
                applyIntentAndSave(intent)
                startForeground(NOTIFICATION_ID, buildNotification())
                if (Settings.canDrawOverlays(this)) {
                    ensureOverlayView()
                    renderOverlayText()
                }
                startPollingLoopIfNeeded()
                bgExecutor.execute { fetchScoreOnce() }
                return START_STICKY
            }
            else -> {
                applyIntentAndSave(intent)
                startForeground(NOTIFICATION_ID, buildNotification())
                if (Settings.canDrawOverlays(this)) {
                    ensureOverlayView()
                    renderOverlayText()
                }
                startPollingLoopIfNeeded()
                bgExecutor.execute { fetchScoreOnce() }
                return START_STICKY
            }
        }
    }

    private fun loadSavedMatchState() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        currentSportSlug = prefs.getString(KEY_SPORT_SLUG, "football") ?: "football"
        currentMatchId = prefs.getString(KEY_MATCH_ID, "") ?: ""
        currentScoreText = prefs.getString(KEY_SCORE_TEXT, "LIVE") ?: "LIVE"
        currentApiUrl = prefs.getString(KEY_API_URL, "") ?: ""
    }

    private fun applyIntentAndSave(intent: Intent?) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit()

        intent?.getStringExtra(EXTRA_SPORT_SLUG)?.takeIf { it.isNotBlank() }?.let {
            currentSportSlug = it.lowercase(Locale.US)
            editor.putString(KEY_SPORT_SLUG, currentSportSlug)
        }
        intent?.getStringExtra(EXTRA_MATCH_KEY)?.let {
            currentMatchId = it
            editor.putString(KEY_MATCH_ID, currentMatchId)
        }
        intent?.getStringExtra(EXTRA_SCORE_TEXT)?.takeIf { it.isNotBlank() }?.let {
            currentScoreText = it
            editor.putString(KEY_SCORE_TEXT, currentScoreText)
        }
        intent?.getStringExtra(EXTRA_API_URL)?.takeIf { it.isNotBlank() }?.let {
            currentApiUrl = it
            editor.putString(KEY_API_URL, currentApiUrl)
        }
        editor.apply()
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LiveScoreStatus:BgPollingLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(12 * 60 * 60 * 1000L)
            }
        } catch (ex: Exception) {
            Log.w("LiveScoreStatus", "WakeLock acquire failed: ${ex.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun startPollingLoopIfNeeded() {
        isLoopRunning = true
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
    }

    private fun cricApiUrl(): String? {
        val cleanKey = CRICAPI_KEY.trim()
        if (cleanKey.isEmpty() || cleanKey == "YOUR_CRICAPI_KEY") return null
        return "https://api.cricapi.com/v1/currentMatches?apikey=$cleanKey&offset=0"
    }

    private fun defaultEndpointsForSport(slug: String): List<String> {
        val ts = System.currentTimeMillis()
        return when (slug) {
            "cricket" -> buildList {
                cricApiUrl()?.let { add(it) }
                add("https://site.api.espn.com/apis/site/v2/sports/cricket/scoreboard?limit=200&_t=$ts")
                add("https://site.api.espn.com/apis/site/v2/sports/cricket/score?_t=$ts")
            }
            "tennis" -> listOf(
                "https://site.api.espn.com/apis/site/v2/sports/tennis/atp/scoreboard?limit=200&_t=$ts",
                "https://site.api.espn.com/apis/site/v2/sports/tennis/wta/scoreboard?limit=200&_t=$ts",
                "https://site.api.espn.com/apis/site/v2/sports/tennis/scoreboard?limit=200&_t=$ts"
            )
            else -> listOf(
                "https://site.api.espn.com/apis/site/v2/sports/soccer/all/scoreboard?limit=200&_t=$ts"
            )
        }
    }
        private fun candidateUrls(): List<String> {
        val ts = System.currentTimeMillis()
        val list = mutableListOf<String>()
        if (currentApiUrl.isNotBlank()) {
            val isCricApi = currentApiUrl.contains("api.cricapi.com", ignoreCase = true)
            val sep = if (currentApiUrl.contains("?")) "&" else "?"
            list.add(if (isCricApi) currentApiUrl else "${currentApiUrl}${sep}_t=$ts")
        }
        list.addAll(defaultEndpointsForSport(currentSportSlug))
        return list.distinct()
    }

    private fun fetchScoreOnce() {
        val slug = currentSportSlug
        val targetId = currentMatchId
        for (url in candidateUrls()) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .cacheControl(CacheControl.FORCE_NETWORK)
                    .header("Accept", "application/json")
                    .header("Cache-Control", "no-cache")
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (resp.isSuccessful && body.isNotBlank()) {
                        val parsedText = extractScoreForMatch(body, slug, targetId)
                        if (!parsedText.isNullOrBlank()) {
                            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                                .edit().putString(KEY_SCORE_TEXT, parsedText).apply()
                            mainHandler.post {
                                if (!isLoopRunning) return@post
                                currentScoreText = parsedText
                                pulseBright = !pulseBright
                                renderOverlayText()
                            }
                            return
                        }
                    }
                }
            } catch (ex: Exception) {
                Log.d("LiveScoreStatus", "Background poll error: ${ex.message}")
            }
        }
        mainHandler.post {
            if (!isLoopRunning) return@post
            pulseBright = !pulseBright
            renderOverlayText()
        }
    }

    private fun extractCricApiScore(root: JSONObject, targetId: String): String? {
        val dataArr = root.optJSONArray("data") ?: return null
        var fallbackLive: String? = null
        for (i in 0 until dataArr.length()) {
            val mObj = dataArr.optJSONObject(i) ?: continue
            val mId = mObj.optString("id", "").trim()
            val statusStr = mObj.optString("status", "").trim()
            val started = mObj.optBoolean("matchStarted", false)
            val ended = mObj.optBoolean("matchEnded", false)
            val isLive = started && !ended

            val scoreArr = mObj.optJSONArray("score")
            val innParts = mutableListOf<String>()
            if (scoreArr != null) {
                for (s in 0 until scoreArr.length()) {
                    val sObj = scoreArr.optJSONObject(s) ?: continue
                    val r = sObj.opt("r")?.toString()?.trim().orEmpty()
                    val w = sObj.opt("w")?.toString()?.trim().orEmpty()
                    val o = sObj.opt("o")?.toString()?.trim().orEmpty()
                    if (r.isNotEmpty() || w.isNotEmpty()) {
                        val rw = if (w.isNotEmpty()) "$r/$w" else r
                        innParts.add(if (o.isNotEmpty()) "$rw ($o)" else rw)
                    }
                }
            }
            val scoreSummary = if (innParts.isNotEmpty()) {
                val tail = innParts.takeLast(2).joinToString(" • ")
                if (statusStr.isNotEmpty() && isLive) "$tail • $statusStr" else tail
            } else if (statusStr.isNotEmpty()) {
                statusStr
            } else {
                continue
            }

            if (targetId.isNotBlank() && mId == targetId) return scoreSummary
            if (isLive && fallbackLive == null) fallbackLive = scoreSummary
        }
        return fallbackLive
    }

    private fun extractScoreForMatch(rawJson: String, slug: String, targetId: String): String? {
        val root = JSONObject(rawJson.trim())
        if (slug == "cricket" && root.has("data") && root.optJSONArray("data") != null) {
            extractCricApiScore(root, targetId)?.let { return it }
        }

        val events = root.optJSONArray("events") ?: root.optJSONArray("scores") ?: return null
        val comps = mutableListOf<Pair<String, JSONObject>>()

        for (i in 0 until events.length()) {
            val ev = events.optJSONObject(i) ?: continue
            val evId = ev.optString("id", "").trim()
            val groupings = ev.optJSONArray("groupings")
            if (slug == "tennis" && groupings != null && groupings.length() > 0) {
                for (g in 0 until groupings.length()) {
                    val grpComps = groupings.optJSONObject(g)?.optJSONArray("competitions") ?: continue
                    for (k in 0 until grpComps.length()) {
                        val cObj = grpComps.optJSONObject(k) ?: continue
                        val cId = cObj.optString("id", "").trim().ifBlank { "$evId-$g-$k" }
                        comps.add(cId to cObj)
                    }
                }
            } else {
                val comp0 = ev.optJSONArray("competitions")?.optJSONObject(0) ?: ev
                comps.add(evId to comp0)
            }
        }

        val chosen = comps.firstOrNull { targetId.isNotBlank() && it.first == targetId }?.second
            ?: comps.firstOrNull { (_, cObj) ->
                val st = cObj.optJSONObject("status")?.optJSONObject("type")?.optString("state", "")
                    ?.lowercase(Locale.US).orEmpty()
                st == "in" || st == "live"
            }?.second ?: return null

        val competitors = chosen.optJSONArray("competitors") ?: return null
        val c0 = competitors.optJSONObject(0)
        val c1 = competitors.optJSONObject(1)

        val n0 = c0?.optJSONObject("athlete")?.optString("shortName", "")
            ?.ifBlank { c0.optJSONObject("team")?.optString("abbreviation", "") ?: "" }?.trim().orEmpty().ifBlank { "T1" }
        val n1 = c1?.optJSONObject("athlete")?.optString("shortName", "")
            ?.ifBlank { c1.optJSONObject("team")?.optString("abbreviation", "") ?: "" }?.trim().orEmpty().ifBlank { "T2" }

        val s0 = c0?.opt("score")?.toString()?.trim().orEmpty().ifBlank { "0" }
        val s1 = c1?.opt("score")?.toString()?.trim().orEmpty().ifBlank { "0" }

        val stObj = chosen.optJSONObject("status")
        val clock = stObj?.optString("displayClock", "").orEmpty().trim()
        val detail = stObj?.optJSONObject("type")?.optString("detail", "")
            ?.ifBlank { stObj.optJSONObject("type")?.optString("shortDetail", "") ?: "" }?.trim().orEmpty()

        val tag = when {
            clock.isNotEmpty() && clock != "0:00" -> if (slug == "football" && !clock.endsWith("'")) "$clock'" else clock
            detail.isNotEmpty() -> detail
            else -> ""
        }

        val core = when (slug) {
            "cricket" -> "$n0 $s0 • $n1 $s1"
            "tennis" -> "$n0 vs $n1 ($s0 - $s1)"
            else -> "$n0 $s0 - $s1 $n1"
        }
        return if (tag.isNotEmpty()) "$core • $tag" else core
    }

    private fun ensureOverlayView() {
        if (overlayTextView != null) return
        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            x = 24
            y = 140
        }

        val tv = TextView(this).apply {
            text = formatWithPulse(currentScoreText, pulseBright)
            textSize = 11f
            setTextColor(Color.parseColor("#CBD5E1"))
            setBackgroundColor(Color.parseColor("#990B0F14"))
            setPadding(16, 8, 16, 8)
        }

        var downX = 0f
        var downY = 0f
        var origX = params.x
        var origY = params.y

        tv.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    origX = params.x
                    origY = params.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = (origX - (event.rawX - downX)).toInt().coerceAtLeast(0)
                    params.y = (origY - (event.rawY - downY)).toInt().coerceAtLeast(0)
                    windowManager?.updateViewLayout(v, params)
                    true
                }
                else -> false
            }
        }

        windowManager?.addView(tv, params)
        overlayTextView = tv
    }

    private fun formatWithPulse(scoreText: String, bright: Boolean): String {
        val dot = if (bright) "●" else "○"
        return "$dot $scoreText"
    }

    private fun renderOverlayText() {
        overlayTextView?.let { tv ->
            tv.text = formatWithPulse(currentScoreText, pulseBright)
            tv.setTextColor(if (pulseBright) Color.parseColor("#E2E8F0") else Color.parseColor("#94A3B8"))
        }
    }

    private fun stopServiceAndCleanup() {
        isLoopRunning = false
        mainHandler.removeCallbacks(pollRunnable)
        bgExecutor.shutdownNow()
        overlayTextView?.let { v ->
            try {
                windowManager?.removeView(v)
            } catch (_: Exception) {
            }
        }
        overlayTextView = null
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Live Score Status", NotificationManager.IMPORTANCE_LOW)
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Live Score Status")
            .setContentText("10s background score polling active")
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        isLoopRunning = false
        mainHandler.removeCallbacks(pollRunnable)
        bgExecutor.shutdownNow()
        releaseWakeLock()
        super.onDestroy()
    }
}
