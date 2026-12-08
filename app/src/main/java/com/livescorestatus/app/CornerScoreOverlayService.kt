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
    private var lastKnownScore: String = "Live"

    private val handler = Handler(Looper.getMainLooper())
    private val httpClient = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()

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
        val url = "https://sportscore.com/api/widget/matches/?sport=$sportSlug&limit=30"
        return try {
            val req = Request.Builder().url(url).header("Accept", "application/json").build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null
                else extractMatchScore(resp.body?.string().orEmpty(), matchKey)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun looksLikeTimestamp(value: String): Boolean {
        return (value.contains("T") && value.contains(":")) || value.startsWith("202") || value.contains("+00:00")
    }

    private fun extractMatchScore(rawJson: String, matchKey: String): String? {
        if (rawJson.isBlank()) return null
        val trimmed = rawJson.trim()
        val root = if (trimmed.startsWith("[")) JSONObject().put("matches", JSONArray(trimmed)) else JSONObject(trimmed)
        val arr = root.optJSONArray("matches") ?: root.optJSONArray("data") ?: return null

        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val idVal = obj.opt("id")?.toString()?.trim().orEmpty()
            val nameVal = obj.optString("name", "").trim()
            if (matchKey.isNotBlank() && matchKey != idVal && matchKey != nameVal) continue

            val scoreObj = obj.optJSONObject("score")
            val directScore = obj.optString("score", "").ifBlank { obj.optString("result", "") }.trim()
            val scoreText = when {
                directScore.isNotEmpty() && directScore != "null" && !looksLikeTimestamp(directScore) -> directScore
                scoreObj != null -> {
                    val h = scoreObj.opt("home")?.toString()?.trim().orEmpty()
                    val a = scoreObj.opt("away")?.toString()?.trim().orEmpty()
                    if (h.isNotEmpty() && a.isNotEmpty() && h != "null" && a != "null") "$h-$a" else ""
                }
                else -> ""
            }
            val clock = listOf(obj.optString("minute", ""), obj.optString("overs", ""), obj.optString("status", ""))
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && it != "null" && !looksLikeTimestamp(it) }
                .orEmpty()

            val joined = listOf(scoreText, clock).filter { it.isNotEmpty() }.joinToString(" ")
            if (joined.isNotBlank()) return joined
        }
        return null
    }
        private fun loadMatchesForSelectedSport() {
        val sportAtRequest = selectedSport
        statusText.text = "Sport: ${sportAtRequest.label} | Loading..."
        Thread {
            val url = "https://sportscore.com/api/widget/matches/?sport=${sportAtRequest.slug}&limit=30"
            val parsed = try {
                val req = Request.Builder().url(url).header("Accept", "application/json").build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) emptyList()
                    else parseMatches(resp.body?.string().orEmpty())
                }
            } catch (_: Exception) {
                emptyList()
            }
            mainHandler.post {
                if (selectedSport != sportAtRequest) return@post
                matchList.clear()
                matchList.addAll(parsed)
                if (selectedMatch == null && matchList.isNotEmpty()) {
                    selectedMatch = matchList.firstOrNull { it.tag == "LIVE" } ?: matchList.first()
                }
                renderMatchList()
                refreshUi()
            }
        }.start()
    }

    private fun looksLikeTimestamp(value: String): Boolean {
        return (value.contains("T") && value.contains(":")) || value.startsWith("202") || value.contains("+00:00")
    }

    private fun findMatchArray(root: JSONObject): JSONArray? {
        for (key in listOf("matches", "data", "events", "results", "items")) {
            val arr = root.optJSONArray(key)
            if (arr != null && arr.length() > 0) return arr
        }
        val names = root.names() ?: return null
        for (i in 0 until names.length()) {
            val arr = root.optJSONArray(names.optString(i))
            if (arr != null && arr.length() > 0) return arr
        }
        return null
    }

    private fun extractTeamName(obj: JSONObject, objKey: String, strKey: String): String {
        val subObj = obj.optJSONObject(objKey)
        if (subObj != null) {
            val n = subObj.optString("name", "").ifBlank { subObj.optString("short_name", "") }.ifBlank { subObj.optString("title", "") }.trim()
            if (n.isNotEmpty() && n != "null") return n
        }
        val direct = obj.optString(strKey, "").trim()
        return if (direct.isNotEmpty() && direct != "null") direct else ""
    }

    private fun detectStatusTag(obj: JSONObject): String {
        val raw = listOf(
            obj.optString("status", ""),
            obj.optString("state", ""),
            obj.optString("match_status", ""),
            obj.optString("minute", "")
        ).joinToString(" ").lowercase()

        return when {
            raw.contains("live") || raw.contains("inprogress") || raw.contains("in_progress") || raw.contains("1st") || raw.contains("2nd") || raw.contains("ht") -> "LIVE"
            raw.contains("finished") || raw.contains("ended") || raw.contains("ft") || raw.contains("completed") -> "FT"
            else -> "UPCOMING"
        }
    }

    private fun parseMatches(rawJson: String): List<MatchOption> {
        if (rawJson.isBlank()) return emptyList()
        val trimmed = rawJson.trim()
        val arr: JSONArray = if (trimmed.startsWith("[")) JSONArray(trimmed)
        else findMatchArray(JSONObject(trimmed)) ?: return emptyList()

        val out = mutableListOf<MatchOption>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val home = extractTeamName(obj, "home_team", "home").ifEmpty { extractTeamName(obj, "team1", "team_1") }
            val away = extractTeamName(obj, "away_team", "away").ifEmpty { extractTeamName(obj, "team2", "team_2") }
            val title = listOf(home, away).filter { it.isNotEmpty() }.joinToString(" vs ")
                .ifBlank { obj.optString("name", "").ifBlank { obj.optString("title", "") }.trim() }
            if (title.isBlank()) continue

            val scoreObj = obj.optJSONObject("score")
            val directScore = obj.optString("score", "").ifBlank { obj.optString("result", "") }.trim()
            val scoreRaw = when {
                directScore.isNotEmpty() && directScore != "null" && !looksLikeTimestamp(directScore) -> directScore
                scoreObj != null -> {
                    val h = scoreObj.opt("home")?.toString()?.trim().orEmpty()
                    val a = scoreObj.opt("away")?.toString()?.trim().orEmpty()
                    if (h.isNotEmpty() && a.isNotEmpty() && h != "null" && a != "null") "$h-$a" else ""
                }
                else -> ""
            }
            val minOrOver = listOf(obj.optString("minute", ""), obj.optString("overs", ""))
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && it != "null" && !looksLikeTimestamp(it) }
                .orEmpty()
            val scoreText = listOf(scoreRaw, minOrOver).filter { it.isNotEmpty() }.joinToString(" ")
            val tag = detectStatusTag(obj)
            val idVal = obj.opt("id")?.toString()?.trim().orEmpty()
            val key = if (idVal.isNotEmpty() && idVal != "null") idVal else title
            out.add(MatchOption(key = key, title = title, tag = tag, scoreText = scoreText))
        }
        return out.sortedBy { if (it.tag == "LIVE") 0 else if (it.tag == "FT") 1 else 2 }
    }
        private fun renderMatchList() {
        matchListContainer.removeAllViews()
        if (matchList.isEmpty()) {
            matchListContainer.addView(TextView(this).apply {
                text = "No matches returned right now. Tap 'Refresh Matches'."
                textSize = 13f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, 6, 0, 12)
            })
            return
        }

        for (match in matchList) {
            val isPicked = selectedMatch?.key == match.key
            val detail = if (match.scoreText.isNotBlank()) match.scoreText else "No score"
            matchListContainer.addView(TextView(this).apply {
                text = "[${match.tag}] ${match.title} — $detail"
                textSize = 14f
                setTextColor(
                    when {
                        isPicked -> Color.parseColor("#A7F3D0")
                        match.tag == "LIVE" -> Color.parseColor("#FDE68A")
                        else -> Color.WHITE
                    }
                )
                setBackgroundColor(if (isPicked) Color.parseColor("#1E293B") else Color.parseColor("#111827"))
                setPadding(28, 20, 28, 20)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 12 }
                setOnClickListener {
                    selectedMatch = match
                    renderMatchList()
                    refreshUi()
                    sendOverlayIntent(CornerScoreOverlayService.ACTION_UPDATE)
                }
            })
        }
    }

    private fun makeActionButton(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 15f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#1E293B"))
            setPadding(32, 24, 32, 24)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 18 }
            setOnClickListener { onClick() }
        }
    }

    private fun refreshUi() {
        for ((sport, btn) in sportButtons) {
            val active = sport == selectedSport
            btn.setBackgroundColor(if (active) Color.parseColor("#1E293B") else Color.parseColor("#111827"))
            btn.setTextColor(if (active) Color.parseColor("#A7F3D0") else Color.parseColor("#94A3B8"))
        }
        val permLabel = if (Settings.canDrawOverlays(this)) "Granted" else "Needed"
        val picked = selectedMatch
        val summary = if (picked != null) {
            "[${picked.tag}] ${picked.title} (${picked.scoreText.ifBlank { "No score" }})"
        } else {
            "None"
        }
        statusText.text = "Sport: ${selectedSport.label} | Overlay: $permLabel\nSelected: $summary"
    }

    private fun sendOverlayIntent(actionName: String) {
        val intent = Intent(this, CornerScoreOverlayService::class.java).apply {
            action = actionName
            putExtra(CornerScoreOverlayService.EXTRA_SPORT_SLUG, selectedSport.slug)
            putExtra(CornerScoreOverlayService.EXTRA_MATCH_KEY, selectedMatch?.key ?: "")
            putExtra(CornerScoreOverlayService.EXTRA_SCORE_TEXT, selectedMatch?.overlayValue ?: "")
        }
        if (actionName == CornerScoreOverlayService.ACTION_START) {
            ContextCompat.startForegroundService(this, intent)
        } else {
            startService(intent)
        }
    }
}
