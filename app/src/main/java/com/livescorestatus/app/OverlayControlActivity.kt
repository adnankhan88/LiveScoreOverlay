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
import java.util.Locale
import java.util.concurrent.TimeUnit

class OverlayControlActivity : AppCompatActivity() {

    enum class TrackedSport(val label: String, val sportId: Int) {
        FOOTBALL("Football", 1),
        TENNIS("Tennis", 2)
    }

    enum class MatchBucket { LIVE, UPCOMING }

    data class MatchOption(
        val key: String,
        val title: String,
        val bucket: MatchBucket,
        val detailText: String,
        val startEpochMs: Long
    ) {
        val isLive: Boolean get() = bucket == MatchBucket.LIVE
        val badge: String get() = if (isLive) "LIVE" else "UPCOMING"
        val overlayValue: String get() = if (detailText.isNotBlank()) detailText else badge
    }

    private val rapidApiHost = "sportscore1.p.rapidapi.com"
    private val rapidApiKey = "YOUR_RAPIDAPI_KEY"
    private val rapidApiBaseUrl = "https://$rapidApiHost"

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
            text = "Live in-progress feed • Tap to select"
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
        return scroll
    }
        private fun loadMatches() {
        val sportAtRequest = selectedSport
        statusText.text = "Sport: ${sportAtRequest.label} | Loading live events..."

        Thread {
            val cacheBuster = System.currentTimeMillis()
            val url = "$rapidApiBaseUrl/${sportAtRequest.sportId}/events/live?_t=$cacheBuster"
            var httpCode = -1
            var fetchSucceeded = false

            val liveEvents = try {
                val req = Request.Builder()
                    .url(url)
                    .cacheControl(CacheControl.FORCE_NETWORK)
                    .header("Accept", "application/json")
                    .header("Cache-Control", "no-cache, no-store, must-revalidate")
                    .header("Pragma", "no-cache")
                    .header("x-rapidapi-host", rapidApiHost)
                    .header("x-rapidapi-key", rapidApiKey)
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    httpCode = resp.code
                    val bodyStr = resp.body?.string().orEmpty()
                    Log.d("LiveScoreStatus", "Sport=${sportAtRequest.label} HTTP=$httpCode bytes=${bodyStr.length}")
                    if (resp.isSuccessful && httpCode != 429 && bodyStr.isNotBlank()) {
                        fetchSucceeded = true
                        parseLiveEvents(bodyStr)
                    } else {
                        Log.w("LiveScoreStatus", "HTTP $httpCode for ${sportAtRequest.label}")
                        emptyList()
                    }
                }
            } catch (ex: Exception) {
                Log.e("LiveScoreStatus", "Fetch failed ${sportAtRequest.label}: ${ex.message}", ex)
                emptyList()
            }

            mainHandler.post {
                if (selectedSport != sportAtRequest) return@post

                if (fetchSucceeded) {
                    liveMatches.clear()
                    liveMatches.addAll(liveEvents)
                    upcomingMatches.clear()

                    val existingPick = selectedMatch?.let { cur -> liveEvents.find { it.key == cur.key } }
                    selectedMatch = existingPick ?: liveEvents.firstOrNull() ?: lastKnownGoodMatch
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

    private fun findEventsArray(root: JSONObject): JSONArray? {
        for (key in listOf("events", "data", "matches", "results", "items")) {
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

    private fun extractTeamName(obj: JSONObject, vararg keys: String): String {
        for (key in keys) {
            val subObj = obj.optJSONObject(key)
            if (subObj != null) {
                val name = subObj.optString("name", "")
                    .ifBlank { subObj.optString("short_name", "") }
                    .ifBlank { subObj.optString("title", "") }
                    .trim()
                if (name.isNotEmpty() && !name.equals("null", ignoreCase = true)) return name
            }
            val direct = obj.optString(key, "").trim()
            if (direct.isNotEmpty() && !direct.equals("null", ignoreCase = true)) return direct
        }
        return ""
    }
        private fun safeIntOrZero(value: Any?): Int {
        if (value == null || value == JSONObject.NULL) return 0
        val str = value.toString().trim()
        if (str.isEmpty() || str.equals("null", ignoreCase = true)) return 0
        return str.toIntOrNull() ?: str.toDoubleOrNull()?.toInt() ?: 0
    }

    private fun computeElapsedMinute(obj: JSONObject): String {
        val timeDetails = obj.optJSONObject("time_details")
        val rawStart = timeDetails?.opt("currentPeriodStartTimestamp") ?: obj.opt("currentPeriodStartTimestamp")
        val startSecOrMs = when (rawStart) {
            null, JSONObject.NULL -> 0L
            is Number -> rawStart.toLong()
            else -> rawStart.toString().trim().toLongOrNull() ?: 0L
        }
        if (startSecOrMs <= 0L) return ""

        val periodStartMs = if (startSecOrMs < 10_000_000_000L) startSecOrMs * 1000L else startSecOrMs
        val elapsedRawMinutes = ((System.currentTimeMillis() - periodStartMs) / 60_000L).coerceAtLeast(0L)

        val statusMore = obj.optString("status_more", "").lowercase(Locale.US).trim()
        val isSecondHalf = statusMore.contains("2nd half") || statusMore.contains("second half") || statusMore == "2h"
        val baseOffset = if (isSecondHalf) 45L else 0L
        val totalMinute = (baseOffset + elapsedRawMinutes).coerceAtMost(130L)
        return "$totalMinute'"
    }

    private fun formatLiveScoreLine(obj: JSONObject): String {
        val homeTeam = extractTeamName(obj, "home_team", "home", "team1").ifBlank { "HOME" }
        val awayTeam = extractTeamName(obj, "away_team", "away", "team2").ifBlank { "AWAY" }

        val homeScoreObj = obj.optJSONObject("home_score")
        val awayScoreObj = obj.optJSONObject("away_score")

        val homeGoals = safeIntOrZero(homeScoreObj?.opt("current") ?: obj.opt("home_score"))
        val awayGoals = safeIntOrZero(awayScoreObj?.opt("current") ?: obj.opt("away_score"))

        val minuteLabel = computeElapsedMinute(obj)
        val scorePart = "$homeTeam $homeGoals - $awayGoals $awayTeam"
        return if (minuteLabel.isNotBlank()) "$scorePart • $minuteLabel" else scorePart
    }

    private fun parseLiveEvents(rawJson: String): List<MatchOption> {
        if (rawJson.isBlank()) return emptyList()
        val trimmed = rawJson.trim()
        val arr: JSONArray = if (trimmed.startsWith("[")) JSONArray(trimmed)
        else findEventsArray(JSONObject(trimmed)) ?: return emptyList()

        val parsed = mutableListOf<MatchOption>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val statusVal = obj.optString("status", "").lowercase(Locale.US).trim()
            if (statusVal != "inprogress") continue

            val idRaw = obj.opt("id")?.toString()?.trim().orEmpty()
            val homeTeam = extractTeamName(obj, "home_team", "home", "team1")
            val awayTeam = extractTeamName(obj, "away_team", "away", "team2")
            val title = listOf(homeTeam, awayTeam).filter { it.isNotEmpty() }.joinToString(" vs ")
                .ifBlank { obj.optString("name", "").trim() }
            if (title.isBlank()) continue

            val eventKey = if (idRaw.isNotEmpty() && !idRaw.equals("null", ignoreCase = true)) {
                idRaw
            } else {
                "$title-$i"
            }

            val timeDetails = obj.optJSONObject("time_details")
            val rawTs = timeDetails?.opt("currentPeriodStartTimestamp")
            val startEpochMs = when (rawTs) {
                null, JSONObject.NULL -> 0L
                is Number -> if (rawTs.toLong() < 10_000_000_000L) rawTs.toLong() * 1000L else rawTs.toLong()
                else -> {
                    val num = rawTs.toString().trim().toLongOrNull() ?: 0L
                    if (num in 1L..9_999_999_999L) num * 1000L else num
                }
            }

            parsed.add(
                MatchOption(
                    key = eventKey,
                    title = title,
                    bucket = MatchBucket.LIVE,
                    detailText = formatLiveScoreLine(obj),
                    startEpochMs = startEpochMs
                )
            )
        }
        return parsed.distinctBy { it.key }.sortedByDescending { it.startEpochMs }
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
        matchListContainer.addView(TextView(this).apply {
            text = "Upcoming matches are not shown in the live feed."
            textSize = 13f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(4, 2, 0, 10)
        })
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
        statusText.text = "Sport: ${selectedSport.label} | Live: ${liveMatches.size} | Overlay: $permLabel\nSelected: $summary"
    }

    private fun sendOverlayIntent(actionName: String) {
        val intent = Intent(this, CornerScoreOverlayService::class.java).apply {
            action = actionName
            putExtra(CornerScoreOverlayService.EXTRA_SPORT_SLUG, selectedSport.name.lowercase(Locale.US))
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
