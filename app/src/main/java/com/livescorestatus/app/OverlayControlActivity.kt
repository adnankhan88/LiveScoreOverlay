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

    enum class TrackedSport(val label: String, val baseUrl: String, val isFootball: Boolean, val isCricket: Boolean) {
        FOOTBALL(
            "Football",
            "https://site.api.espn.com/apis/site/v2/sports/soccer/all/scoreboard",
            isFootball = true,
            isCricket = false
        ),
        CRICKET(
            "Cricket",
            "https://site.api.espn.com/apis/site/v2/sports/cricket/score",
            isFootball = false,
            isCricket = true
        ),
        TENNIS(
            "Tennis",
            "https://site.api.espn.com/apis/site/v2/sports/tennis/scoreboard",
            isFootball = false,
            isCricket = false
        )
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

    private var isScreenActive = false
    private val autoRefreshRunnable = object : Runnable {
        override fun run() {
            if (!isScreenActive) return
            loadMatches(silentAuto = true)
            mainHandler.postDelayed(this, 10_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildScreen())
        refreshUi()
        loadMatches(silentAuto = false)
    }

    override fun onResume() {
        super.onResume()
        isScreenActive = true
        refreshUi()
        mainHandler.removeCallbacks(autoRefreshRunnable)
        mainHandler.postDelayed(autoRefreshRunnable, 10_000L)
    }

    override fun onPause() {
        super.onPause()
        isScreenActive = false
        mainHandler.removeCallbacks(autoRefreshRunnable)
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
            text = "Auto-updates every 10s • Tap to select"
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
                    loadMatches(silentAuto = false)
                }
            }
            sportRow.addView(btn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 12 })
            btnMap[sport] = btn
        }
        sportButtons = btnMap
        root.addView(sportRow)

        root.addView(makeActionButton("Refresh Matches") { loadMatches(silentAuto = false) })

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
        private fun loadMatches(silentAuto: Boolean) {
        val sportAtRequest = selectedSport
        if (!silentAuto) {
            statusText.text = "Sport: ${sportAtRequest.label} | Syncing live feed..."
        }

        Thread {
            val ts = System.currentTimeMillis()
            val sep = if (sportAtRequest.baseUrl.contains("?")) "&" else "?"
            val url = "${sportAtRequest.baseUrl}${sep}_t=$ts"
            var httpCode = -1
            var fetchSucceeded = false

            val parsed = try {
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
                    Log.d("LiveScoreStatus", "ESPN ${sportAtRequest.label} HTTP=$httpCode bytes=${bodyStr.length}")
                    if (resp.isSuccessful && httpCode != 429 && bodyStr.isNotBlank()) {
                        fetchSucceeded = true
                        parseEspnEvents(bodyStr, sportAtRequest)
                    } else {
                        emptyList()
                    }
                }
            } catch (ex: Exception) {
                Log.e("LiveScoreStatus", "ESPN fetch error ${sportAtRequest.label}: ${ex.message}", ex)
                emptyList()
            }

            val liveSorted = parsed
                .filter { it.bucket == MatchBucket.LIVE }
                .sortedByDescending { it.startEpochMs }

            val upcomingSorted = parsed
                .filter { it.bucket == MatchBucket.UPCOMING }
                .sortedBy { if (it.startEpochMs > 0L) it.startEpochMs else Long.MAX_VALUE }

            mainHandler.post {
                if (selectedSport != sportAtRequest) return@post

                if (fetchSucceeded) {
                    liveMatches.clear()
                    liveMatches.addAll(liveSorted)
                    upcomingMatches.clear()
                    upcomingMatches.addAll(upcomingSorted)

                    val combined = liveSorted + upcomingSorted
                    val prevKey = selectedMatch?.key
                    val matchedExisting = prevKey?.let { key -> combined.find { it.key == key } }

                    selectedMatch = when {
                        matchedExisting != null -> matchedExisting
                        liveSorted.isNotEmpty() -> liveSorted.first()
                        upcomingSorted.isNotEmpty() -> upcomingSorted.first()
                        else -> lastKnownGoodMatch
                    }

                    if (selectedMatch != null) {
                        lastKnownGoodMatch = selectedMatch
                        sendOverlayIntent(CornerScoreOverlayService.ACTION_UPDATE)
                    }
                } else if (selectedMatch == null && lastKnownGoodMatch != null) {
                    selectedMatch = lastKnownGoodMatch
                }

                renderMatchList()
                refreshUi()
            }
        }.start()
    }

    private fun parseIsoToEpochMs(rawDate: String): Long {
        if (rawDate.isBlank()) return 0L
        for (pattern in listOf("yyyy-MM-dd'T'HH:mm:ss'Z'", "yyyy-MM-dd'T'HH:mmX", "yyyy-MM-dd'T'HH:mm:ssX")) {
            try {
                val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                sdf.parse(rawDate.trim())?.let { return it.time }
            } catch (_: Exception) {
            }
        }
        return 0L
    }

    private fun collectEventsArrays(root: JSONObject): List<JSONArray> {
        val arrays = mutableListOf<JSONArray>()
        root.optJSONArray("events")?.let { if (it.length() > 0) arrays.add(it) }

        val leagues = root.optJSONArray("leagues")
        if (leagues != null) {
            for (i in 0 until leagues.length()) {
                leagues.optJSONObject(i)?.optJSONArray("events")?.let { if (it.length() > 0) arrays.add(it) }
            }
        }
        val sports = root.optJSONArray("sports")
        if (sports != null) {
            for (i in 0 until sports.length()) {
                val spObj = sports.optJSONObject(i) ?: continue
                spObj.optJSONArray("events")?.let { if (it.length() > 0) arrays.add(it) }
                val spLeagues = spObj.optJSONArray("leagues") ?: continue
                for (j in 0 until spLeagues.length()) {
                    spLeagues.optJSONObject(j)?.optJSONArray("events")?.let { if (it.length() > 0) arrays.add(it) }
                }
            }
        }
        return arrays
    }
        private fun formatClock(rawClock: String, sport: TrackedSport): String {
        val clean = rawClock.trim()
        if (clean.isEmpty() || clean.equals("null", ignoreCase = true) || clean == "0:00" || clean == "0.0") {
            return ""
        }
        return when {
            sport.isFootball && !clean.endsWith("'") -> "$clean'"
            sport.isCricket && !clean.endsWith(" ov") -> "$clean ov"
            else -> clean
        }
    }

    private fun formatStartTime(epochMs: Long): String {
        if (epochMs <= 0L) return "Upcoming"
        val sdf = SimpleDateFormat("dd MMM, HH:mm", Locale.getDefault())
        return sdf.format(Date(epochMs))
    }

    private fun parseEspnEvents(rawJson: String, sport: TrackedSport): List<MatchOption> {
        if (rawJson.isBlank()) return emptyList()
        val root = JSONObject(rawJson.trim())
        val eventArrays = collectEventsArrays(root)
        val out = mutableListOf<MatchOption>()

        for (arr in eventArrays) {
            for (i in 0 until arr.length()) {
                val ev = arr.optJSONObject(i) ?: continue
                val statusObj = ev.optJSONObject("status")
                val state = statusObj?.optJSONObject("type")?.optString("state", "")?.lowercase(Locale.US)?.trim().orEmpty()
                if (state != "in" && state != "pre") continue

                val bucket = if (state == "in") MatchBucket.LIVE else MatchBucket.UPCOMING
                val id = ev.optString("id", "").trim().ifBlank { "$state-$i" }
                val startEpochMs = parseIsoToEpochMs(ev.optString("date", ""))

                val competitions = ev.optJSONArray("competitions")
                val comp0 = competitions?.optJSONObject(0)
                val competitors = comp0?.optJSONArray("competitors") ?: ev.optJSONArray("competitors")

                val c0 = competitors?.optJSONObject(0)
                val c1 = competitors?.optJSONObject(1)

                val abbr0 = c0?.optJSONObject("team")?.optString("abbreviation", "")
                    ?.ifBlank { c0.optJSONObject("athlete")?.optString("shortName", "") ?: "" }
                    ?.trim().orEmpty().ifBlank { "T1" }
                val abbr1 = c1?.optJSONObject("team")?.optString("abbreviation", "")
                    ?.ifBlank { c1.optJSONObject("athlete")?.optString("shortName", "") ?: "" }
                    ?.trim().orEmpty().ifBlank { "T2" }

                val title = "$abbr0 vs $abbr1"
                val score0 = c0?.opt("score")?.toString()?.trim().orEmpty().ifBlank { "0" }
                val score1 = c1?.opt("score")?.toString()?.trim().orEmpty().ifBlank { "0" }

                val compStatusClock = comp0?.optJSONObject("status")?.optString("displayClock", "").orEmpty()
                val evStatusClock = statusObj?.optString("displayClock", "").orEmpty()
                val clockLabel = formatClock(compStatusClock.ifBlank { evStatusClock }, sport)

                val detailText = if (bucket == MatchBucket.LIVE) {
                    val baseScore = if (sport.isCricket) "$abbr0 $score0 • $abbr1 $score1" else "$abbr0 $score0 - $score1 $abbr1"
                    if (clockLabel.isNotBlank()) "$baseScore • $clockLabel" else baseScore
                } else {
                    formatStartTime(startEpochMs)
                }

                out.add(
                    MatchOption(
                        key = id,
                        title = title,
                        bucket = bucket,
                        detailText = detailText,
                        startEpochMs = startEpochMs
                    )
                )
            }
        }
        return out.distinctBy { it.key }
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
                text = "No live matches right now (auto-checking every 10s)."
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
