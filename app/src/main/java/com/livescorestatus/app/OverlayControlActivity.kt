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

    enum class MatchBucket { LIVE, UPCOMING, FINISHED }

    data class MatchOption(
        val key: String,
        val title: String,
        val bucket: MatchBucket,
        val detailText: String,
        val startEpochMs: Long
    ) {
        val isLive: Boolean get() = bucket == MatchBucket.LIVE
        val badge: String
            get() = when (bucket) {
                MatchBucket.LIVE -> "LIVE"
                MatchBucket.UPCOMING -> "UPCOMING"
                MatchBucket.FINISHED -> "FT"
            }
        val overlayValue: String get() = if (detailText.isNotBlank()) detailText else badge
    }

    private var selectedSport = TrackedSport.FOOTBALL
    private var selectedMatch: MatchOption? = null
    private var lastKnownGoodMatch: MatchOption? = null
    private val liveMatches = mutableListOf<MatchOption>()
    private val upcomingMatches = mutableListOf<MatchOption>()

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
            setPadding(44, 60, 44, 64)
        }
        scroll.addView(root)

        root.addView(TextView(this).apply {
            text = "Live Score Status"
            textSize = 22f
            setTextColor(Color.WHITE)
        })
        root.addView(TextView(this).apply {
            text = "Live Active & Upcoming matches • Tap to select"
            textSize = 13f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 6, 0, 20)
        })

        val sportRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 16)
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
            textSize = 13f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 2, 0, 14)
        }
        root.addView(statusText)

        matchListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, 18)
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
        root.addView(TextView(this).apply {
            text = "Powered by SportScore"
            textSize = 12f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, 4, 0, 0)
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
        statusText.text = "Sport: ${sportAtRequest.label} (UTC $utcDate) | Loading..."

        Thread {
            val cacheBuster = System.currentTimeMillis()
            val url = "https://sportscore.com/api/widget/matches/?sport=${sportAtRequest.slug}&limit=100&_t=$cacheBuster"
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
                        Log.w("LiveScoreStatus", "HTTP $httpCode for ${sportAtRequest.slug}")
                        emptyList()
                    }
                }
            } catch (ex: Exception) {
                Log.e("LiveScoreStatus", "Fetch failed ${sportAtRequest.slug}: ${ex.message}", ex)
                emptyList()
            }

            val liveSorted = allParsed
                .filter { it.bucket == MatchBucket.LIVE }
                .sortedByDescending { it.startEpochMs }

            val upcomingSorted = allParsed
                .filter { it.bucket == MatchBucket.UPCOMING }
                .sortedBy { if (it.startEpochMs > 0L) it.startEpochMs else Long.MAX_VALUE }

            Log.d("LiveScoreStatus", "Sport=${sportAtRequest.slug} live=${liveSorted.size} upcoming=${upcomingSorted.size}")

            mainHandler.post {
                if (selectedSport != sportAtRequest) return@post

                if (fetchSucceeded) {
                    liveMatches.clear()
                    liveMatches.addAll(liveSorted)
                    upcomingMatches.clear()
                    upcomingMatches.addAll(upcomingSorted)

                    val combined = liveSorted + upcomingSorted
                    val existingPick = selectedMatch?.let { cur -> combined.find { it.key == cur.key } }
                    selectedMatch = existingPick ?: liveSorted.firstOrNull() ?: upcomingSorted.firstOrNull() ?: lastKnownGoodMatch
                    if (selectedMatch != null) {
                        lastKnownGoodMatch = selectedMatch
                        sendOverlayIntent(CornerScoreOverlayService.ACTION_UPDATE)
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

    private fun formatKickoffLabel(startEpochMs: Long): String {
        if (startEpochMs <= 0L) return "Upcoming"
        val sdf = SimpleDateFormat("dd MMM, HH:mm", Locale.getDefault())
        return sdf.format(Date(startEpochMs))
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
        private fun classifyBucket(obj: JSONObject, sport: TrackedSport, startEpochMs: Long): MatchBucket {
        if (obj.has("matchEnded") && obj.optBoolean("matchEnded", false)) return MatchBucket.FINISHED
        if (obj.has("match_ended") && obj.optBoolean("match_ended", false)) return MatchBucket.FINISHED

        val statusStr = listOf(
            obj.optString("status", ""),
            obj.optString("status_text", ""),
            obj.optString("state", ""),
            obj.optString("match_status", ""),
            obj.optString("period", "")
        ).joinToString(" ").lowercase(Locale.US).trim()

        val finishedTokens = listOf(
            "finished", "ended", "ft", "full time", "full-time", "completed",
            "cancelled", "canceled", "postponed", "retired", "walkover", "awarded"
        )
        if (finishedTokens.any { token -> Regex("\\b${Regex.escape(token)}\\b").containsMatchIn(statusStr) }) {
            return MatchBucket.FINISHED
        }

        val upcomingTokens = listOf("not started", "ns", "scheduled", "upcoming", "fixture", "pre-match")
        val hasUpcomingToken = upcomingTokens.any { token -> Regex("\\b${Regex.escape(token)}\\b").containsMatchIn(statusStr) }

        val minStr = listOf(obj.optString("live_minute", ""), obj.optString("minute", ""))
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.equals("null", ignoreCase = true) && !looksLikeTimestamp(it) }
            .orEmpty()

        val footballLiveTokens = listOf("1h", "ht", "2h", "et", "pen", "live", "active", "inprogress", "in_progress", "in play", "half", "started")
        val generalLiveTokens = listOf("live", "active", "inprogress", "in_progress", "in play", "1st", "2nd", "set", "innings", "started")
        val tokensToCheck = if (sport == TrackedSport.FOOTBALL) footballLiveTokens else generalLiveTokens

        val cricketStarted = sport == TrackedSport.CRICKET && obj.has("matchStarted") && obj.optBoolean("matchStarted", false)
        val hasLiveFlag = minStr.isNotEmpty() ||
            cricketStarted ||
            obj.optBoolean("is_live", false) ||
            obj.optBoolean("live", false) ||
            obj.optBoolean("active", false) ||
            tokensToCheck.any { token -> Regex("\\b${Regex.escape(token)}\\b").containsMatchIn(statusStr) }

        if (hasLiveFlag) return MatchBucket.LIVE
        if (hasUpcomingToken || (startEpochMs > System.currentTimeMillis() && statusStr.isEmpty())) {
            return MatchBucket.UPCOMING
        }
        return MatchBucket.FINISHED
    }

    private fun safeIntOrZero(value: Any?): Int {
        if (value == null || value == JSONObject.NULL) return 0
        val str = value.toString().trim()
        if (str.isEmpty() || str.equals("null", ignoreCase = true)) return 0
        return str.toIntOrNull() ?: 0
    }

    private fun formatLiveDetail(obj: JSONObject, sport: TrackedSport, startEpochMs: Long): String {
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
            obj.optString("overs", ""),
            obj.optString("status_text", "")
        ).map { it.trim() }
            .firstOrNull {
                it.isNotEmpty() &&
                    !it.equals("null", ignoreCase = true) &&
                    !it.equals("finished", ignoreCase = true) &&
                    !it.equals("not started", ignoreCase = true) &&
                    !looksLikeTimestamp(it)
            }
            .orEmpty()

        return if (clockOrOver.isNotEmpty()) "$scoreCore • $clockOrOver" else "$scoreCore • ${formatKickoffLabel(startEpochMs)}"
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

            val startEpochMs = parseStartEpochMs(obj)
            val bucket = classifyBucket(obj, sport, startEpochMs)
            if (bucket == MatchBucket.FINISHED) continue

            val detailText = if (bucket == MatchBucket.LIVE) {
                formatLiveDetail(obj, sport, startEpochMs)
            } else {
                formatKickoffLabel(startEpochMs)
            }

            val idVal = obj.opt("id")?.toString()?.trim().orEmpty()
            val key = if (idVal.isNotEmpty() && !idVal.equals("null", ignoreCase = true)) idVal else "$title-$i"

            out.add(
                MatchOption(
                    key = key,
                    title = title,
                    bucket = bucket,
                    detailText = detailText,
                    startEpochMs = startEpochMs
                )
            )
        }
        return out
    }
        private fun addSectionHeader(title: String, accentHex: String) {
        matchListContainer.addView(TextView(this).apply {
            text = title
            textSize = 13f
            setTextColor(Color.parseColor(accentHex))
            setPadding(0, 12, 0, 8)
        })
    }

    private fun addMatchCard(match: MatchOption) {
        val isPicked = selectedMatch?.key == match.key
        matchListContainer.addView(TextView(this).apply {
            text = "[${match.badge}] ${match.title}\n${match.detailText}"
            textSize = 14f
            setTextColor(
                when {
                    isPicked -> Color.parseColor("#A7F3D0")
                    match.isLive -> Color.parseColor("#FDE68A")
                    else -> Color.WHITE
                }
            )
            setBackgroundColor(if (isPicked) Color.parseColor("#1E293B") else Color.parseColor("#111827"))
            setPadding(28, 18, 28, 18)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 10 }
            setOnClickListener {
                selectedMatch = match
                lastKnownGoodMatch = match
                renderMatchList()
                refreshUi()
                sendOverlayIntent(CornerScoreOverlayService.ACTION_UPDATE)
            }
        })
    }

    private fun renderMatchList() {
        matchListContainer.removeAllViews()

        addSectionHeader("LIVE ACTIVE MATCHES (${liveMatches.size})", "#FDE68A")
        if (liveMatches.isEmpty()) {
            matchListContainer.addView(TextView(this).apply {
                text = "No live active matches right now."
                textSize = 13f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(4, 2, 0, 10)
            })
        } else {
            for (match in liveMatches) addMatchCard(match)
        }

        addSectionHeader("UPCOMING MATCHES (${upcomingMatches.size})", "#93C5FD")
        if (upcomingMatches.isEmpty()) {
            matchListContainer.addView(TextView(this).apply {
                text = "No upcoming matches in current feed."
                textSize = 13f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(4, 2, 0, 10)
            })
        } else {
            for (match in upcomingMatches) addMatchCard(match)
        }
    }

    private fun makeActionButton(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 15f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#1E293B"))
            setPadding(32, 22, 32, 22)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 14 }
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
            "[${picked.badge}] ${picked.title} (${picked.detailText})"
        } else {
            "None"
        }
        statusText.text = "Sport: ${selectedSport.label} | Live: ${liveMatches.size} | Upcoming: ${upcomingMatches.size} | Overlay: $permLabel\nSelected: $summary"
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
