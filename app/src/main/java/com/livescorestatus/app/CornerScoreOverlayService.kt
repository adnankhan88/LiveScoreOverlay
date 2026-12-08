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
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

class CornerScoreOverlayService : Service() {

    companion object {
        const val ACTION_START = "com.livescorestatus.app.ACTION_START"
        const val ACTION_UPDATE = "com.livescorestatus.app.ACTION_UPDATE"
        const val ACTION_STOP = "com.livescorestatus.app.ACTION_STOP"

        const val EXTRA_SPORT_SLUG = "extra_sport_slug"
        const val EXTRA_MATCH_KEY = "extra_match_key"
        const val EXTRA_SCORE_TEXT = "extra_score_text"

        private const val CHANNEL_ID = "live_score_overlay_channel"
        private const val NOTIFICATION_ID = 1042
        private const val POLL_INTERVAL_MS = 10_000L
    }

    private var windowManager: WindowManager? = null
    private var overlayView: TextView? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var currentSportSlug: String = "football"
    private var currentMatchKey: String = ""
    private var currentScoreText: String = "LIVE"
    private var isPollingActive: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val httpClient = OkHttpClient.Builder()
        .callTimeout(10, TimeUnit.SECONDS)
        .cache(null)
        .build()

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isPollingActive) return
            fetchAndUpdateSelectedMatch()
            mainHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        acquireWakeLock()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopPollingAndRemoveOverlay()
                return START_NOT_STICKY
            }
            ACTION_UPDATE -> {
                readExtras(intent)
                renderOverlayText()
                if (isPollingActive) {
                    fetchAndUpdateSelectedMatch()
                }
                return START_STICKY
            }
            else -> {
                readExtras(intent)
                startForeground(NOTIFICATION_ID, buildNotification())
                if (Settings.canDrawOverlays(this)) {
                    ensureOverlayView()
                    renderOverlayText()
                }
                startPollingLoop()
                return START_STICKY
            }
        }
    }

    private fun readExtras(intent: Intent?) {
        if (intent == null) return
        intent.getStringExtra(EXTRA_SPORT_SLUG)?.let { if (it.isNotBlank()) currentSportSlug = it.lowercase(Locale.US) }
        intent.getStringExtra(EXTRA_MATCH_KEY)?.let { currentMatchKey = it }
        intent.getStringExtra(EXTRA_SCORE_TEXT)?.let { if (it.isNotBlank()) currentScoreText = it }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LiveScoreStatus:OverlayPollLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(6 * 60 * 60 * 1000L)
            }
        } catch (ex: Exception) {
            Log.w("LiveScoreStatus", "WakeLock error: ${ex.message}")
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

    private fun startPollingLoop() {
        isPollingActive = true
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
    }
        private fun endpointsForSlug(slug: String): List<String> {
        val ts = System.currentTimeMillis()
        return when (slug) {
            "cricket" -> listOf(
                "https://site.api.espn.com/apis/site/v2/sports/cricket/scoreboard?limit=200&_t=$ts",
                "https://site.api.espn.com/apis/site/v2/sports/cricket/score?_t=$ts"
            )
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

    private fun fetchAndUpdateSelectedMatch() {
        val slug = currentSportSlug
        val targetKey = currentMatchKey
        Thread {
            try {
                for (url in endpointsForSlug(slug)) {
                    val req = Request.Builder()
                        .url(url)
                        .cacheControl(CacheControl.FORCE_NETWORK)
                        .header("Accept", "application/json")
                        .build()

                    httpClient.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (resp.isSuccessful && body.isNotBlank()) {
                            val updatedText = extractUpdatedScore(body, slug, targetKey)
                            if (!updatedText.isNullOrBlank()) {
                                mainHandler.post {
                                    currentScoreText = updatedText
                                    renderOverlayText()
                                }
                                return@Thread
                            }
                        }
                    }
                }
            } catch (ex: Exception) {
                Log.d("LiveScoreStatus", "Bg poll error: ${ex.message}")
            }
        }.start()
    }

    private fun extractUpdatedScore(rawJson: String, slug: String, targetKey: String): String? {
        val root = JSONObject(rawJson.trim())
        val events = root.optJSONArray("events") ?: return null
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
                val evComps = ev.optJSONArray("competitions")
                val c0 = evComps?.optJSONObject(0) ?: ev
                comps.add(evId to c0)
            }
        }

        val chosen = comps.firstOrNull { it.first == targetKey && targetKey.isNotBlank() }?.second
            ?: comps.firstOrNull { (_, cObj) ->
                val st = cObj.optJSONObject("status")?.optJSONObject("type")?.optString("state", "")
                    ?.lowercase(Locale.US).orEmpty()
                st == "in"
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
        val detail = stObj?.optJSONObject("type")?.optString("shortDetail", "")
            ?.ifBlank { stObj.optJSONObject("type")?.optString("detail", "") ?: "" }?.trim().orEmpty()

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
        if (overlayView != null) return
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
            text = currentScoreText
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
        overlayView = tv
    }

    private fun renderOverlayText() {
        overlayView?.text = currentScoreText
    }

    private fun stopPollingAndRemoveOverlay() {
        isPollingActive = false
        mainHandler.removeCallbacks(pollRunnable)
        overlayView?.let { v ->
            try {
                windowManager?.removeView(v)
            } catch (_: Exception) {
            }
        }
        overlayView = null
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
            .setContentText("Background score polling active")
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        isPollingActive = false
        mainHandler.removeCallbacks(pollRunnable)
        releaseWakeLock()
        super.onDestroy()
    }
}
