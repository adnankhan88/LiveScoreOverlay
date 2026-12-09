package com.livescorestatus.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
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

    enum class TrackedSport(
        val label: String,
        val slug: String,
        val isFootball: Boolean,
        val isCricket: Boolean,
        val isTennis: Boolean
    ) {
        FOOTBALL("Football", "football", isFootball = true, isCricket = false, isTennis = false),
        CRICKET("Cricket", "cricket", isFootball = false, isCricket = true, isTennis = false),
        TENNIS("Tennis", "tennis", isFootball = false, isCricket = false, isTennis = true)
    }

    enum class MatchBucket { LIVE, UPCOMING }

    data class MatchOption(
        val key: String,
        val title: String,
        val bucket: MatchBucket,
        val detailText: String,
        val startEpochMs: Long,
        val apiUrl: String
    ) {
        val isLive: Boolean get() = bucket == MatchBucket.LIVE
        val badge: String get() = if (isLive) "LIVE" else "UPCOMING"
        val overlayValue: String get() = if (detailText.isNotBlank()) detailText else badge
    }

    private var selectedSport = TrackedSport.FOOTBALL
    private var selectedMatch: MatchOption? = null
    private var lastKnownGoodMatch: MatchOption? = null
    private var lastSyncLabel: String = "Not synced yet"
    private val liveMatches = mutableListOf<MatchOption>()
    private val upcomingMatches = mutableListOf<MatchOption>()

    private lateinit var statusText: TextView
    private lateinit var matchListContainer: LinearLayout
    private lateinit var sportButtons: Map<TrackedSport, TextView>
    private val mainHandler = Handler(Looper.getMainLooper())
    private val httpClient = OkHttpClient.Builder()
        .callTimeout(12, TimeUnit.SECONDS)
        .cache(null)
        .build()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildScreen())
        requestNotificationPermissionIfNeeded()
        promptIgnoreBatteryOptimizationOnce()
        refreshUi()
        loadMatches()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 201)
            }
        }
    }

    private fun promptIgnoreBatteryOptimizationOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val prefs = getSharedPreferences(CornerScoreOverlayService.PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(CornerScoreOverlayService.KEY_BATTERY_PROMPTED, false)) return

        prefs.edit().putBoolean(CornerScoreOverlayService.KEY_BATTERY_PROMPTED, true).apply()
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            }
        } catch (ex: Exception) {
            Log.w("LiveScoreStatus", "Battery opt prompt skipped: ${ex.message}")
        }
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
            text = "Service polls every 10s in background • Tap match to lock"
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
        private fun buildUrlsForSport(sport: TrackedSport): List<String> {
        val ts = System.currentTimeMillis()
        return when (sport) {
            TrackedSport.FOOTBALL -> listOf(
                "https://site.api.espn.com/apis/site/v2/sports/soccer/all/scoreboard?limit=200&_t=$ts"
            )
            TrackedSport.CRICKET -> buildList {
                val cricKey = CornerScoreOverlayService.CRICAPI_KEY.trim()
                if (cricKey.isNotEmpty() && cricKey != "YOUR_CRICAPI_KEY") {
                    add("https://api.cricapi.com/v1/currentMatches?apikey=$cricKey&offset=0")
                }
                add("https://site.api.espn.com/apis/site/v2/sports/cricket/scoreboard?limit=200&_t=$ts")
                add("https://site.api.espn.com/apis/site/v2/sports/cricket/score?_t=$ts")
            }
            TrackedSport.TENNIS -> listOf(
                "https://site.api.espn.com/apis/site/v2/sports/tennis/atp/scoreboard?limit=200&_t=$ts",
                "https://site.api.espn.com/apis/site/v2/sports/tennis/wta/scoreboard?limit=200&_t=$ts",
                "https://site.api.espn.com/apis/site/v2/sports/tennis/scoreboard?limit=200&_t=$ts"
            )
        }
    }

    private fun loadMatches() {
        val sportAtRequest = selectedSport
        statusText.text = "Sport: ${sportAtRequest.label} | Syncing..."

        Thread {
            val urls = buildUrlsForSport(sportAtRequest)
            val merged = mutableListOf<MatchOption>()
            var anySuccess = false
            var lastCode = -1

            for (url in urls) {
                try {
                    val req = Request.Builder()
                        .url(url)
                        .cacheControl(CacheControl.FORCE_NETWORK)
                        .header("Accept", "application/json")
                        .build()

                    httpClient.newCall(req).execute().use { resp ->
                        lastCode = resp.code
                        val body = resp.body?.string().orEmpty()
                        if (resp.isSuccessful && resp.code != 429 && body.isNotBlank()) {
                            anySuccess = true
                            merged.addAll(parseEspnPayload(body, sportAtRequest, url))
                        }
                    }
                } catch (ex: Exception) {
                    Log.e("LiveScoreStatus", "Fetch error: ${ex.message}", ex)
                }
            }

            val deduped = merged.groupBy { it.key }.map { (_, grp) ->
                grp.firstOrNull { it.bucket == MatchBucket.LIVE } ?: grp.first()
            }
            val liveSorted = deduped.filter { it.bucket == MatchBucket.LIVE }.sortedByDescending { it.startEpochMs }
            val upcomingSorted = deduped.filter { it.bucket == MatchBucket.UPCOMING }
                .sortedBy { if (it.startEpochMs > 0L) it.startEpochMs else Long.MAX_VALUE }
            val nowClock = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

            mainHandler.post {
                if (selectedSport != sportAtRequest) return@post
                if (anySuccess) {
                    lastSyncLabel = nowClock
                    liveMatches.clear()
                    liveMatches.addAll(liveSorted)
                    upcomingMatches.clear()
                    upcomingMatches.addAll(upcomingSorted)

                    val combined = liveSorted + upcomingSorted
                    val existing = selectedMatch?.key?.let { k -> combined.find { it.key == k } }
                    selectedMatch = existing ?: liveSorted.firstOrNull() ?: upcomingSorted.firstOrNull() ?: lastKnownGoodMatch
                    if (selectedMatch != null) {
                        lastKnownGoodMatch = selectedMatch
                        persistMatchAndNotifyService(selectedMatch!!, actionOnlyUpdate = true)
                    }
                } else {
                    if (selectedMatch == null && lastKnownGoodMatch != null) selectedMatch = lastKnownGoodMatch
                    lastSyncLabel = "Err $lastCode @ $nowClock"
                }
                renderMatchList()
                refreshUi()
            }
        }.start()
    }

    private fun parseCricApiPayload(rawJson: String, sourceUrl: String): List<MatchOption> {
        val root = JSONObject(rawJson.trim())
        val dataArr = root.optJSONArray("data") ?: return emptyList()
        val out = mutableListOf<MatchOption>()

        for (i in 0 until dataArr.length()) {
            val mObj = dataArr.optJSONObject(i) ?: continue
            val ended = mObj.optBoolean("matchEnded", false)
            if (ended) continue

            val started = mObj.optBoolean("matchStarted", false)
            val statusStr = mObj.optString("status", "").trim()
            val statusLower = statusStr.lowercase(Locale.US)
            val isUpcoming = !started ||
                statusLower.contains("not started") ||
                statusLower.contains("scheduled") ||
                statusLower.contains("upcoming") ||
                statusLower.contains("match starts")

            val bucket = if (isUpcoming) MatchBucket.UPCOMING else MatchBucket.LIVE
            val id = mObj.optString("id", "").trim().ifBlank { "cricapi-$i" }
            val title = mObj.optString("name", "").trim().ifBlank {
                val teams = mObj.optJSONArray("teams")
                val t0 = teams?.optString(0)?.trim().orEmpty().ifBlank { "T1" }
                val t1 = teams?.optString(1)?.trim().orEmpty().ifBlank { "T2" }
                "$t0 vs$t1"
            }

            val startMs = parseIsoToEpochMs(mObj.optString("dateTimeGMT", "").ifBlank { mObj.optString("date", "") })
            val detailText = if (bucket == MatchBucket.LIVE) {
                val scoreArr = mObj.optJSONArray("score")
                val innList = mutableListOf<String>()
                if (scoreArr != null) {
                    for (s in 0 until scoreArr.length()) {
                        val sObj = scoreArr.optJSONObject(s) ?: continue
                        val r = sObj.opt("r")?.toString()?.trim().orEmpty()
                        val w = sObj.opt("w")?.toString()?.trim().orEmpty()
                        val o = sObj.opt("o")?.toString()?.trim().orEmpty()
                        if (r.isNotEmpty() || w.isNotEmpty()) {
                            val rw = if (w.isNotEmpty()) "$r/$w" else r
                            innList.add(if (o.isNotEmpty()) "$rw ($o)" else rw)
                        }
                    }
                }
                val base = if (innList.isNotEmpty()) innList.takeLast(2).joinToString(" • ") else "LIVE"
                if (statusStr.isNotEmpty() && !base.contains(statusStr, ignoreCase = true)) "$base • $statusStr" else base
            } else {
                formatStartTime(startMs)
            }

            out.add(
                MatchOption(
                    key = id,
                    title = title,
                    bucket = bucket,
                    detailText = detailText,
                    startEpochMs = startMs,
                    apiUrl = sourceUrl
                )
            )
        }
        return out
    }
        private fun parseIsoToEpochMs(rawDate: String): Long {
        if (rawDate.isBlank()) return 0L
        for (p in listOf("yyyy-MM-dd'T'HH:mm:ss'Z'", "yyyy-MM-dd'T'HH:mmX", "yyyy-MM-dd'T'HH:mm:ssX")) {
            try {
                SimpleDateFormat(p, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
                    .parse(rawDate.trim())?.let { return it.time }
            } catch (_: Exception) {
            }
        }
        return 0L
    }

    private fun formatStartTime(epochMs: Long): String {
        if (epochMs <= 0L) return "Upcoming"
        return SimpleDateFormat("dd MMM, HH:mm", Locale.getDefault()).format(Date(epochMs))
    }

    private fun extractName(comp: JSONObject?, fallback: String): String {
        if (comp == null) return fallback
        val athlete = comp.optJSONObject("athlete")
        val team = comp.optJSONObject("team")
        return listOf(
            athlete?.optString("shortName", ""),
            athlete?.optString("displayName", ""),
            team?.optString("abbreviation", ""),
            team?.optString("shortDisplayName", "")
        ).firstOrNull { !it.isNullOrBlank() && !it.equals("null", ignoreCase = true) }?.trim().orEmpty().ifBlank { fallback }
    }

    private fun parseEspnPayload(rawJson: String, sport: TrackedSport, sourceUrl: String): List<MatchOption> {
        val trimmed = rawJson.trim()
        if (sport.isCricket && trimmed.startsWith("{")) {
            val maybeObj = JSONObject(trimmed)
            if (maybeObj.optJSONArray("data") != null && maybeObj.optJSONArray("events") == null) {
                return parseCricApiPayload(trimmed, sourceUrl)
            }
        }

        val root = JSONObject(trimmed)
        val baseEvents = root.optJSONArray("events") ?: root.optJSONArray("scores") ?: JSONArray()
        val items = mutableListOf<Triple<String, JSONObject, Long>>()

        for (i in 0 until baseEvents.length()) {
            val ev = baseEvents.optJSONObject(i) ?: continue
            val evId = ev.optString("id", "").trim().ifBlank { "${sport.name}-$i" }
            val startMs = parseIsoToEpochMs(ev.optString("date", ""))
            val groupings = ev.optJSONArray("groupings")

            if (sport.isTennis && groupings != null && groupings.length() > 0) {
                for (g in 0 until groupings.length()) {
                    val grpComps = groupings.optJSONObject(g)?.optJSONArray("competitions") ?: continue
                    for (k in 0 until grpComps.length()) {
                        val cObj = grpComps.optJSONObject(k) ?: continue
                        val cId = cObj.optString("id", "").trim().ifBlank { "$evId-$g-$k" }
                        val cDate = parseIsoToEpochMs(cObj.optString("date", "")).let { if (it > 0L) it else startMs }
                        items.add(Triple(cId, cObj, cDate))
                    }
                }
            } else {
                val comp0 = ev.optJSONArray("competitions")?.optJSONObject(0) ?: ev
                items.add(Triple(evId, comp0, startMs))
            }
        }

        val out = mutableListOf<MatchOption>()
        for ((key, compObj, startMs) in items) {
            val stObj = compObj.optJSONObject("status")
            val stType = stObj?.optJSONObject("type")
            val rawState = stType?.optString("state", "")
                ?.ifBlank { stObj.optString("state", "") ?: "" }?.lowercase(Locale.US)?.trim().orEmpty()

            val bucket = when {
                rawState == "in" || rawState == "live" || rawState == "inprogress" -> MatchBucket.LIVE
                rawState == "pre" || rawState == "scheduled" || rawState == "upcoming" -> MatchBucket.UPCOMING
                else -> continue
            }

            val competitors = compObj.optJSONArray("competitors")
            val c0 = competitors?.optJSONObject(0)
            val c1 = competitors?.optJSONObject(1)
            val p0 = extractName(c0, "T1")
            val p1 = extractName(c1, "T2")
            val s0 = c0?.opt("score")?.toString()?.trim().orEmpty().ifBlank { "0" }
            val s1 = c1?.opt("score")?.toString()?.trim().orEmpty().ifBlank { "0" }

            val clock = stObj?.optString("displayClock", "").orEmpty().trim()
            val detail = stType?.optString("detail", "")
                ?.ifBlank { stType.optString("shortDetail", "") ?: "" }?.trim().orEmpty()

            val detailText = if (bucket == MatchBucket.LIVE) {
                val scoreLine = when {
                    sport.isCricket -> "$p0 $s0 • $p1 $s1"
                    sport.isTennis -> "$p0 vs $p1 ($s0 - $s1)"
                    else -> "$p0 $s0 - $s1 $p1"
                }
                val extra = when {
                    clock.isNotEmpty() && clock != "0:00" -> if (sport.isFootball && !clock.endsWith("'")) "$clock'" else clock
                    detail.isNotEmpty() -> detail
                    else -> ""
                }
                if (extra.isNotEmpty()) "$scoreLine • $extra" else scoreLine
            } else {
                formatStartTime(startMs)
            }

            out.add(
                MatchOption(
                    key = key,
                    title = "$p0 vs $p1",
                    bucket = bucket,
                    detailText = detailText,
                    startEpochMs = startMs,
                    apiUrl = sourceUrl
                )
            )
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
                persistMatchAndNotifyService(match, actionOnlyUpdate = true)
            }
        })
    }

    private fun renderMatchList() {
        matchListContainer.removeAllViews()

        addSectionHeader("LIVE ACTIVE MATCHES (${liveMatches.size})", "#FDE68A")
        if (liveMatches.isEmpty()) {
            matchListContainer.addView(TextView(this).apply {
                text = "No live matches right now."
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
        statusText.text = "Sport: ${selectedSport.label} | Sync: $lastSyncLabel | Live: ${liveMatches.size} | Up: ${upcomingMatches.size} | Overlay: $permLabel\nSelected: $summary"
    }

    private fun persistMatchAndNotifyService(match: MatchOption?, actionOnlyUpdate: Boolean) {
        val prefs = getSharedPreferences(CornerScoreOverlayService.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(CornerScoreOverlayService.KEY_SPORT_SLUG, selectedSport.slug)
            .putString(CornerScoreOverlayService.KEY_MATCH_ID, match?.key ?: "")
            .putString(CornerScoreOverlayService.KEY_SCORE_TEXT, match?.overlayValue ?: "LIVE")
            .putString(CornerScoreOverlayService.KEY_API_URL, match?.apiUrl ?: "")
            .apply()

        val intent = Intent(this, CornerScoreOverlayService::class.java).apply {
            action = if (actionOnlyUpdate) CornerScoreOverlayService.ACTION_UPDATE else CornerScoreOverlayService.ACTION_START
            putExtra(CornerScoreOverlayService.EXTRA_SPORT_SLUG, selectedSport.slug)
            putExtra(CornerScoreOverlayService.EXTRA_MATCH_KEY, match?.key ?: "")
            putExtra(CornerScoreOverlayService.EXTRA_SCORE_TEXT, match?.overlayValue ?: "LIVE")
            putExtra(CornerScoreOverlayService.EXTRA_API_URL, match?.apiUrl ?: "")
        }
        if (actionOnlyUpdate) {
            startService(intent)
        } else {
            ContextCompat.startForegroundService(this, intent)
        }
    }

    private fun sendOverlayIntent(actionName: String) {
        if (actionName == CornerScoreOverlayService.ACTION_STOP) {
            val stopIntent = Intent(this, CornerScoreOverlayService::class.java).apply {
                action = CornerScoreOverlayService.ACTION_STOP
            }
            startService(stopIntent)
            return
        }
        val useStart = actionName == CornerScoreOverlayService.ACTION_START
        persistMatchAndNotifyService(selectedMatch ?: lastKnownGoodMatch, actionOnlyUpdate = !useStart)
    }
}
