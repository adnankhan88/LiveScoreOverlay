package com.livescorestatus.app

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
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
        val scoreText: String
    ) {
        val badge: String get() = if (isLive) "LIVE" else "MATCH"
        val overlayValue: String get() = if (scoreText.isNotBlank()) scoreText else badge
    }

    private var selectedSport = TrackedSport.FOOTBALL
    private var selectedMatch: MatchOption? = null
    private val matchList = mutableListOf<MatchOption>()

    private lateinit var statusText: TextView
    private lateinit var matchListContainer: LinearLayout
    private lateinit var sportButtons: Map<TrackedSport, TextView>
    private val mainHandler = Handler(Looper.getMainLooper())
    private val httpClient = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()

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
            text = "Tap any match -> Start Corner Overlay"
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
        private fun loadMatches() {
        val sportAtRequest = selectedSport
        statusText.text = "Sport: ${sportAtRequest.label} | Loading matches..."
        Thread {
            val url = "https://sportscore.com/api/widget/matches/?sport=${sportAtRequest.slug}&limit=50"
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
                if (selectedMatch != null && matchList.none { it.key == selectedMatch?.key }) {
                    selectedMatch = null
                }
                if (selectedMatch == null && matchList.isNotEmpty()) {
                    selectedMatch = matchList.first()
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

    private fun isMatchLive(obj: JSONObject): Boolean {
        if (obj.optBoolean("is_live", false) || obj.optBoolean("live", false) || obj.optBoolean("active", false)) {
            return true
        }
        val statusStr = listOf(
            obj.optString("status", ""),
            obj.optString("state", ""),
            obj.optString("match_status", ""),
            obj.optString("period", "")
        ).joinToString(" ").lowercase().trim()

        if (statusStr.contains("finished") || statusStr.contains("ended") || statusStr.contains("ft") ||
            statusStr.contains("full time") || statusStr.contains("completed")
        ) {
            return false
        }

        val minStr = listOf(obj.optString("live_minute", ""), obj.optString("minute", ""))
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && it != "null" && !looksLikeTimestamp(it) }
            .orEmpty()

        return minStr.isNotEmpty() ||
            statusStr.contains("active") ||
            statusStr.contains("live") ||
            statusStr.contains("started") ||
            statusStr.contains("inprogress") ||
            statusStr.contains("in_progress") ||
            statusStr.contains("in play") ||
            statusStr.contains("1st") ||
            statusStr.contains("2nd") ||
            statusStr.contains("ht") ||
            statusStr.contains("half") ||
            statusStr.contains("set") ||
            statusStr.contains("innings")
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

            val homeScore = obj.opt("home_score")?.toString()?.trim().orEmpty()
            val awayScore = obj.opt("away_score")?.toString()?.trim().orEmpty()
            val hasHomeAwayScore = homeScore.isNotEmpty() && awayScore.isNotEmpty() && homeScore != "null" && awayScore != "null"

            val scoreObj = obj.optJSONObject("score")
            val directScore = obj.optString("score", "").ifBlank { obj.optString("result", "") }.trim()
            val scoreRaw = when {
                hasHomeAwayScore -> "$homeScore-$awayScore"
                directScore.isNotEmpty() && directScore != "null" && !looksLikeTimestamp(directScore) -> directScore
                scoreObj != null -> {
                    val h = scoreObj.opt("home")?.toString()?.trim().orEmpty()
                    val a = scoreObj.opt("away")?.toString()?.trim().orEmpty()
                    if (h.isNotEmpty() && a.isNotEmpty() && h != "null" && a != "null") "$h-$a" else ""
                }
                else -> ""
            }
            val minOrOver = listOf(obj.optString("live_minute", ""), obj.optString("minute", ""), obj.optString("overs", ""))
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && it != "null" && !looksLikeTimestamp(it) }
                .orEmpty()
            val scoreText = listOf(scoreRaw, minOrOver).filter { it.isNotEmpty() }.joinToString(" ")
            val idVal = obj.opt("id")?.toString()?.trim().orEmpty()
            val key = if (idVal.isNotEmpty() && idVal != "null") idVal else title
            out.add(MatchOption(key = key, title = title, isLive = isMatchLive(obj), scoreText = scoreText))
        }
        return out.sortedByDescending { it.isLive }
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
