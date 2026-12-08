package com.livescorestatus.app

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

class OverlayControlActivity : AppCompatActivity() {

    enum class TrackedSport(val label: String, val slug: String) {
        CRICKET("Cricket", "cricket"),
        FOOTBALL("Football", "football"),
        TENNIS("Tennis", "tennis")
    }

    data class MatchOption(
        val key: String,
        val title: String,
        val isLive: Boolean,
        val scoreText: String,
        val startEpochMs: Long
    ) {
        val badge: String get() = if (isLive) "LIVE" else "MATCH"
        val overlayValue: String get() = if (scoreText.isNotBlank()) scoreText else badge
    }

    private var selectedSport = TrackedSport.FOOTBALL
    private var selectedMatch: MatchOption? = null
    private var lastKnownGoodMatch: MatchOption? = null
    private val matchList = mutableListOf<MatchOption>()
    private var lastFetchedCount = 0

    private lateinit var statusText: TextView
    private lateinit var matchListContainer: LinearLayout
    private lateinit var sportButtons: Map<TrackedSport, TextView>
    private val mainHandler = Handler(Looper.getMainLooper())
    private val httpClient = OkHttpClient.Builder()
        .callTimeout(10, TimeUnit.SECONDS)
        .cache(null)
        .build()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildScreen())
        refreshUi()
        loadMatches()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    private fun buildScreen(): View {
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#0B0F14")) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 64)
        }
        scroll.addView(root)

        root.addView(TextView(this).apply {
            text = "Live Score Status"
            textSize = 22f
            setTextColor(Color.WHITE)
        })
        root.addView(TextView(this).apply {
            text = "Tap any live match -> Start Corner Overlay"
            textSize = 13f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 8, 0, 22)
        })

        val sportRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 18)
        }
        val btnMap = mutableMapOf<TrackedSport, TextView>()
        for (sport in TrackedSport.entries) {
            val btn = TextView(this).apply {
                text = sport.label
                textSize = 14f
                setPadding(24, 16, 24, 16)
                setOnClickListener {
                    selectedSport = sport
                    selectedMatch = null
                    refreshUi()
                    loadMatches()
                }
            }
            sportRow.addView(btn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 12 })
            btnMap[sport] = btn
        }
        sportButtons = btnMap
        root.addView(sportRow)

        root.addView(makeActionButton("Refresh Matches") { loadMatches() })

        statusText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 4, 0, 16)
        }
        root.addView(statusText)

        matchListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, 20)
        }
        root.addView(matchListContainer)

        root.addView(makeActionButton("Allow Overlay Permission") {
            if (!Settings.canDrawOverlays(this)) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
            refreshUi()
        })
        root.addView(makeActionButton("Start Corner Overlay") {
            if (!Settings.canDrawOverlays(this)) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } else {
                sendOverlayIntent(CornerScoreOverlayService.ACTION_START)
            }
            refreshUi()
        })
        root.addView(makeActionButton("Stop Overlay") {
            sendOverlayIntent(CornerScoreOverlayService.ACTION_STOP)
            refreshUi()
        })
        return scroll
    }

    private fun currentUtcDateIso(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return sdf.format(Date())
    }
        private fun loadMatches() {
        val sportAtRequest = selectedSport
        val utcDate = currentUtcDateIso()
        statusText.text = "Sport: ${sportAtRequest.label} (UTC $utcDate) | Loading live matches..."

        Thread {
            val cacheBuster = System.currentTimeMillis()
            val url = "https://sportscore.com/api/widget/matches/?sport=${sportAtRequest.slug}&limit=50&_t=$cacheBuster"
            var httpCode = -1
            var fetchSucceeded = false

            val allParsed = try {
                val req = Request.Builder()
                    .url(url)
                    .cacheControl(CacheControl.FORCE_NETWORK)
                    .header("Accept", "application/json")
                    .header("Cache-Control", "no-cache, no-store, must-revalidate")
                    .header("Pragma", "no-cache")
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    httpCode = resp.code
                    val bodyStr = resp.body?.string().orEmpty()
                    Log.d("LiveScoreStatus", "Sport=${sportAtRequest.slug} UTC=$utcDate HTTP=$httpCode bytes=${bodyStr.length}")
                    if (resp.isSuccessful && httpCode != 429 && bodyStr.isNotBlank()) {
                        fetchSucceeded = true
                        parseMatches(bodyStr, sportAtRequest)
                    } else {
                        Log.w("LiveScoreStatus", "Unsuccessful or rate-limited response: HTTP $httpCode")
                        emptyList()
                    }
                }
            } catch (ex: Exception) {
                Log.e("LiveScoreStatus", "Network error fetching ${sportAtRequest.slug}: ${ex.message}", ex)
                emptyList()
            }

            val liveSorted = allParsed
                .filter { it.isLive }
                .sortedByDescending { it.startEpochMs }

            Log.d("LiveScoreStatus", "Sport=${sportAtRequest.slug} totalParsed=${allParsed.size} liveFiltered=${liveSorted.size}")

            mainHandler.post {
                if (selectedSport != sportAtRequest) return@post

                if (fetchSucceeded) {
                    lastFetchedCount = allParsed.size
                    matchList.clear()
                    matchList.addAll(liveSorted)

                    if (liveSorted.isNotEmpty()) {
                        val existingPick = selectedMatch?.let { current -> liveSorted.find { it.key == current.key } }
                        selectedMatch = existingPick ?: liveSorted.first()
                        lastKnownGoodMatch = selectedMatch
                        sendOverlayIntent(CornerScoreOverlayService.ACTION_UPDATE)
                    } else {
                        selectedMatch = lastKnownGoodMatch
                    }
                } else {
                    if (selectedMatch == null && lastKnownGoodMatch != null) {
                        selectedMatch = lastKnownGoodMatch
                    }
                    val note = if (httpCode == 429) "Rate limited (429) — keeping last score" else "Fetch error ($httpCode) — keeping last score"
                    statusText.text = "Sport: ${sportAtRequest.label} | $note"
                }

                renderMatchList()
                refreshUi()
            }
        }.start()
    }

    private fun looksLikeTimestamp(value: String): Boolean {
        return (value.contains("T") && value.contains(":")) || value.startsWith("202") || value.contains("+00:00")
    }

    private fun parseStartEpochMs(obj: JSONObject): Long {
        val candidates = listOf(
            obj.opt("start_timestamp"),
            obj.opt("timestamp"),
            obj.opt("start_time"),
            obj.opt("time"),
            obj.opt("date")
        )
        for (raw in candidates) {
            if (raw == null || raw == JSONObject.NULL) continue
            val str = raw.toString().trim()
            if (str.isEmpty() || str.equals("null", ignoreCase = true)) continue
            str.toLongOrNull()?.let { num ->
                return if (num < 10_000_000_000L) num * 1000L else num
            }
            for (pattern in listOf("yyyy-MM-dd'T'HH:mm:ssXXX", "yyyy-MM-dd'T'HH:mm:ss'Z'", "yyyy-MM-dd HH:mm:ss")) {
                try {
                    val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("UTC")
                    }
                    sdf.parse(str)?.let { return it.time }
                } catch (_: Exception) {
                }
            }
        }
        return 0L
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
            val n = subObj.optString("name", "")
                .ifBlank { subObj.optString("short_name", "") }
                .ifBlank { subObj.optString("title", "") }
                .trim()
            if (n.isNotEmpty() && !n.equals("null", ignoreCase = true)) return n
        }
        val direct = obj.optString(strKey, "").trim()
        return if (direct.isNotEmpty() && !direct.equals("null", ignoreCase = true)) direct else ""
    }
        private fun isMatchLive(obj: JSONObject, sport: TrackedSport): Boolean {
        if (obj.has("matchEnded") && obj.optBoolean("matchEnded", false)) return false
        if (obj.has("match_ended") && obj.optBoolean("match_ended", false)) return false

        val statusStr = listOf(
            obj.optString("status", ""),
            obj.optString("status_text", ""),
            obj.optString("state", ""),
            obj.optString("match_status", ""),
            obj.optString("period", "")
        ).joinToString(" ").lowercase(Locale.US).trim()

        val finishedOrUpcomingTokens = listOf(
            "finished", "ended", "ft", "full time", "full-time", "completed",
            "cancelled", "canceled", "postponed", "not started", "ns", "scheduled", "upcoming"
        )
        if (finishedOrUpcomingTokens.any { token -> Regex("\\b${Regex.escape(token)}\\b").containsMatchIn(statusStr) }) {
            return false
        }

        if (sport == TrackedSport.CRICKET && obj.has("matchStarted")) {
            return obj.optBoolean("matchStarted", false)
        }

        val minStr = listOf(obj.optString("live_minute", ""), obj.optString("minute", ""))
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.equals("null", ignoreCase = true) && !looksLikeTimestamp(it) }
            .orEmpty()

        val footballLiveTokens = listOf("1h", "ht", "2h", "et", "pen", "live", "active", "inprogress", "in_progress", "in play", "half", "started")
        val generalLiveTokens = listOf("live", "active", "inprogress", "in_progress", "in play", "1st", "2nd", "set", "innings", "started")
        val tokensToCheck = if (sport == TrackedSport.FOOTBALL) footballLiveTokens else generalLiveTokens

        return minStr.isNotEmpty() ||
            obj.optBoolean("is_live", false) ||
            obj.optBoolean("live", false) ||
            obj.optBoolean("active", false) ||
            tokensToCheck.any { token -> Regex("\\b${Regex.escape(token)}\\b").containsMatchIn(statusStr) }
    }

    private fun safeIntOrZero(value: Any?): Int {
        if (value == null || value == JSONObject.NULL) return 0
        val str = value.toString().trim()
        if (str.isEmpty() || str.equals("null", ignoreCase = true)) return 0
        return str.toIntOrNull() ?: 0
    }

    private fun formatScoreText(obj: JSONObject, sport: TrackedSport): String {
        val hasHomeKey = obj.has("home_score") && !obj.isNull("home_score")
        val hasAwayKey = obj.has("away_score") && !obj.isNull("away_score")
        val scoreObj = obj.optJSONObject("score")
        val directScore = obj.optString("score", "").ifBlank { obj.optString("result", "") }.trim()

        val scoreCore = when {
            hasHomeKey || hasAwayKey -> {
                val h = safeIntOrZero(obj.opt("home_score"))
                val a = safeIntOrZero(obj.opt("away_score"))
                "$h-$a"
            }
            directScore.isNotEmpty() && !directScore.equals("null", ignoreCase = true) && !looksLikeTimestamp(directScore) -> {
                directScore
            }
            scoreObj != null -> {
                val h = safeIntOrZero(scoreObj.opt("home"))
                val a = safeIntOrZero(scoreObj.opt("away"))
                "$h-$a"
            }
            sport == TrackedSport.CRICKET -> {
                val runs = safeIntOrZero(obj.opt("runs"))
                val wickets = safeIntOrZero(obj.opt("wickets"))
                "$runs/$wickets"
            }
            else -> "0-0"
        }

        val clockOrOver = listOf(
            obj.optString("live_minute", ""),
            obj.optString("minute", ""),
            obj.optString("overs", "")
        ).map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.equals("null", ignoreCase = true) && !looksLikeTimestamp(it) }
            .orEmpty()

        return if (clockOrOver.isNotEmpty()) "$scoreCore $clockOrOver" else scoreCore
    }

    private fun parseMatches(rawJson: String, sport: TrackedSport): List<MatchOption> {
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

            val live = isMatchLive(obj, sport)
            val scoreText = formatScoreText(obj, sport)
            val startEpochMs = parseStartEpochMs(obj)
            val idVal = obj.opt("id")?.toString()?.trim().orEmpty()
            val key = if (idVal.isNotEmpty() && !idVal.equals("null", ignoreCase = true)) idVal else title

            out.add(
                MatchOption(
                    key = key,
                    title = title,
                    isLive = live,
                    scoreText = scoreText,
                    startEpochMs = startEpochMs
                )
            )
        }
        return out
    }
        private fun renderMatchList() {
        matchListContainer.removeAllViews()
        if (matchList.isEmpty()) {
            matchListContainer.addView(TextView(this).apply {
                text = "0 live matches right now (checked $lastFetchedCount total). Tap 'Refresh Matches'."
                textSize = 13f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, 6, 0, 12)
            })
            return
        }

        for (match in matchList) {
            val isPicked = selectedMatch?.key == match.key
            val detail = if (match.scoreText.isNotBlank()) match.scoreText else match.badge
            matchListContainer.addView(TextView(this).apply {
                text = "[${match.badge}] ${match.title} — $detail"
                textSize = 14f
                setTextColor(
                    when {
                        isPicked -> Color.parseColor("#A7F3D0")
                        match.isLive -> Color.parseColor("#FDE68A")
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
                    lastKnownGoodMatch = match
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
            "[${picked.badge}] ${picked.title} (${picked.scoreText.ifBlank { picked.badge }})"
        } else {
            "None"
        }
        statusText.text = "Sport: ${selectedSport.label} | Live: ${matchList.size} | Overlay: $permLabel\nSelected: $summary"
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
