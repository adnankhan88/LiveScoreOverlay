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
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class CornerScoreOverlayService : Service() {

    companion object {
        const val CHANNEL_ID = "corner_overlay_channel"
        const val NOTIF_ID = 7001
        const val ACTION_START = "ACTION_START"
        const val ACTION_UPDATE = "ACTION_UPDATE"
        const val ACTION_STOP = "ACTION_STOP"
        const val EXTRA_SCORE_TEXT = "EXTRA_SCORE_TEXT"
        const val EXTRA_SPORT_SLUG = "EXTRA_SPORT_SLUG"
        const val EXTRA_MATCH_KEY = "EXTRA_MATCH_KEY"
        private const val POLL_INTERVAL_MS = 60_000L
    }

    private lateinit var windowManager: WindowManager
    private var overlayView: TextView? = null
    private var activeSportSlug: String = "football"
    private var selectedMatchKey: String = ""
    private var lastKnownScore: String = "2-1 67'"

    private val handler = Handler(Looper.getMainLooper())
    private val httpClient = OkHttpClient.Builder()
        .callTimeout(10, TimeUnit.SECONDS)
        .build()

    private val pollRunnable = object : Runnable {
        override fun run() {
            Thread {
                val fetched = fetchCompactScore(activeSportSlug, selectedMatchKey)
                handler.post {
                    if (!fetched.isNullOrBlank()) {
                        lastKnownScore = fetched
                    }
                    overlayView?.text = lastKnownScore
                }
            }.start()
            handler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopPolling()
                removeOverlay()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE -> {
                intent.getStringExtra(EXTRA_SPORT_SLUG)?.let { activeSportSlug = it }
                selectedMatchKey = intent.getStringExtra(EXTRA_MATCH_KEY).orEmpty()
                intent.getStringExtra(EXTRA_SCORE_TEXT)?.let {
                    if (it.isNotBlank()) {
                        lastKnownScore = it
                        overlayView?.text = lastKnownScore
                    }
                }
                restartPollingNow()
                return START_STICKY
            }
            else -> {
                if (!Settings.canDrawOverlays(this)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                intent?.getStringExtra(EXTRA_SPORT_SLUG)?.let { activeSportSlug = it }
                selectedMatchKey = intent?.getStringExtra(EXTRA_MATCH_KEY).orEmpty()
                intent?.getStringExtra(EXTRA_SCORE_TEXT)?.let {
                    if (it.isNotBlank()) lastKnownScore = it
                }
                startForeground(NOTIF_ID, buildServiceNotification())
                showOrUpdateOverlay(lastKnownScore)
                restartPollingNow()
            }
        }
        return START_STICKY
    }

    private fun restartPollingNow() {
        handler.removeCallbacks(pollRunnable)
        handler.post(pollRunnable)
    }

    private fun stopPolling() {
        handler.removeCallbacks(pollRunnable)
    }

    private fun fetchCompactScore(sportSlug: String, matchKey: String): String? {
        val url = "https://sportscore.com/api/widget/matches/?sport=$sportSlug&limit=20"
        val request = Request.Builder().url(url).build()
        return try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val raw = response.body?.string() ?: return null
                extractMatchScore(raw, matchKey)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun looksLikeTimestamp(value: String): Boolean {
        return (value.contains("T") && value.contains(":")) ||
            value.startsWith("202") ||
            value.contains("+00:00")
    }

    private fun buildMatchTitle(obj: JSONObject): String {
        val home = obj.optJSONObject("home_team")?.optString("name", "")
            ?.ifBlank { obj.optString("home", "") }
            .orEmpty()
        val away = obj.optJSONObject("away_team")?.optString("name", "")
            ?.ifBlank { obj.optString("away", "") }
            .orEmpty()
        val combined = listOf(home.trim(), away.trim())
            .filter { it.isNotEmpty() && it != "null" }
            .joinToString(" vs ")
        return combined.ifBlank { obj.optString("name", "").trim() }
    }

    private fun parseScorePart(obj: JSONObject): String {
        val direct = obj.optString("score", "")
            .ifBlank { obj.optString("result", "") }
            .trim()
        if (direct.isNotEmpty() && direct != "null" && !looksLikeTimestamp(direct)) {
            return direct
        }

        val scoreObj = obj.optJSONObject("score")
        if (scoreObj != null) {
            val home = scoreObj.opt("home")?.toString()?.trim().orEmpty()
            val away = scoreObj.opt("away")?.toString()?.trim().orEmpty()
            if (home.isNotEmpty() && away.isNotEmpty() && home != "null" && away != "null") {
                return "$home-$away"
            }
        }
        return ""
    }

    private fun parseClockPart(obj: JSONObject): String {
        val candidates = listOf(
            obj.optString("minute", ""),
            obj.optString("overs", ""),
            obj.optString("clock", ""),
            obj.optString("status", "")
        )
        for (raw in candidates) {
            val cleaned = raw.trim()
            if (cleaned.isNotEmpty() && cleaned != "null" && !looksLikeTimestamp(cleaned)) {
                return cleaned
            }
        }
        return ""
    }

    private fun extractMatchScore(rawJson: String, matchKey: String): String? {
        val root = JSONObject(rawJson)
        val matches: JSONArray = root.optJSONArray("matches")
            ?: root.optJSONArray("data")
            ?: return null

        for (i in 0 until matches.length()) {
            val item = matches.optJSONObject(i) ?: continue
            val title = buildMatchTitle(item)
            val idStr = item.opt("id")?.toString().orEmpty()
            val matchesFilter = matchKey.isBlank() ||
                (title.isNotEmpty() && title.equals(matchKey, ignoreCase = true)) ||
                (idStr.isNotEmpty() && idStr == matchKey)

            if (!matchesFilter) continue

            val scorePart = parseScorePart(item)
            val clockPart = parseClockPart(item)
            val combined = listOf(scorePart, clockPart)
                .filter { it.isNotEmpty() }
                .joinToString(" ")
            if (combined.isNotBlank()) {
                return combined
            }
        }
        return null
    }

    private fun showOrUpdateOverlay(scoreText: String) {
        if (overlayView != null) {
            overlayView?.text = scoreText
            return
        }

        val tv = TextView(this).apply {
            text = scoreText
            textSize = 10f
            setTextColor(Color.argb(115, 167, 243, 208))
            setPadding(12, 4, 16, 8)
        }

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
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            x = 12
            y = 12
        }

        windowManager.addView(tv, params)
        overlayView = tv
    }

    private fun removeOverlay() {
        overlayView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        overlayView = null
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Corner Score Overlay",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildServiceNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle("Score Overlay Active")
            .setContentText("Auto-updating corner score every 60s")
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        stopPolling()
        removeOverlay()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
