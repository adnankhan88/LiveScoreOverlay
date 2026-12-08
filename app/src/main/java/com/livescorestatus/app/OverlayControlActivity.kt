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

    enum class TrackedSport(val label: String, val slug: String, val sampleScore: String) {
        CRICKET("Cricket", "cricket", "184/4 (18.2)"),
        FOOTBALL("Football", "football", "2-1 67'"),
        TENNIS("Tennis", "tennis", "6-4 3-5")
    }

    data class MatchOption(
        val key: String,
        val title: String,
        val scorePreview: String
    )

    private var selectedSport = TrackedSport.FOOTBALL
    private var selectedMatch: MatchOption? = null
    private val matchList = mutableListOf<MatchOption>()

    private val scores = mutableMapOf(
        TrackedSport.CRICKET to TrackedSport.CRICKET.sampleScore,
        TrackedSport.FOOTBALL to TrackedSport.FOOTBALL.sampleScore,
        TrackedSport.TENNIS to TrackedSport.TENNIS.sampleScore
    )

    private lateinit var statusText: TextView
    private lateinit var matchListContainer: LinearLayout
    private lateinit var sportButtons: Map<TrackedSport, TextView>

    private val mainHandler = Handler(Looper.getMainLooper())
    private val httpClient = OkHttpClient.Builder()
        .callTimeout(10, TimeUnit.SECONDS)
        .build()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildScreen())
        refreshUi()
        loadMatchesForSelectedSport()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    private fun buildScreen(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0F14"))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 64)
        }
        scroll.addView(root)

        val title = TextView(this).apply {
            text = "Live Score Status"
            textSize = 22f
            setTextColor(Color.WHITE)
        }
        root.addView(title)

        val subtitle = TextView(this).apply {
            text = "Pick sport & match for discreet bottom-right score"
            textSize = 13f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 8, 0, 24)
        }
        root.addView(subtitle)

        val sportRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 20)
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
                    loadMatchesForSelectedSport()
                    sendOverlayIntent(CornerScoreOverlayService.ACTION_UPDATE)
                }
            }
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 12
            }
            sportRow.addView(btn, lp)
            btnMap[sport] = btn
        }
        sportButtons = btnMap
        root.addView(sportRow)

        val loadMatchesBtn = makeActionButton("Load Matches List") {
            loadMatchesForSelectedSport()
        }
        root.addView(loadMatchesBtn)

        statusText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 4, 0, 18)
        }
        root.addView(statusText)

        val listHeading = TextView(this).apply {
            text = "Tap a match below to select:"
            textSize = 14f
            setTextColor(Color.parseColor("#A7F3D0"))
            setPadding(0, 0, 0, 12)
        }
        root.addView(listHeading)

        matchListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, 24)
        }
        root.addView(matchListContainer)

        val permBtn = makeActionButton("Allow Overlay Permission") {
            if (!Settings.canDrawOverlays(this)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            }
            refreshUi()
        }
        root.addView(permBtn)

        val startBtn = makeActionButton("Start Corner Overlay") {
            if (!Settings.canDrawOverlays(this)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            } else {
                sendOverlayIntent(CornerScoreOverlayService.ACTION_START)
            }
            refreshUi()
        }
        root.addView(startBtn)

        val stopBtn = makeActionButton("Stop Overlay") {
            sendOverlayIntent(CornerScoreOverlayService.ACTION_STOP)
            refreshUi()
        }
        root.addView(stopBtn)

        return scroll
    }

    private fun loadMatchesForSelectedSport() {
        val sportAtRequest = selectedSport
        statusText.text = "Sport: ${sportAtRequest.label} | Loading matches..."

        Thread {
            val url = "https://sportscore.com/api/widget/matches/?sport=${sportAtRequest.slug}&limit=20"
            val parsed = try {
                val req = Request.Builder().url(url).build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) emptyList()
                    else parseMatches(resp.body?.string().orEmpty(), sportAtRequest.sampleScore)
                }
            } catch (_: Exception) {
                emptyList()
            }

            mainHandler.post {
                if (selectedSport != sportAtRequest) return@post
                matchList.clear()
                matchList.addAll(parsed)
                renderMatchList()
                refreshUi()
            }
        }.start()
    }

    private fun looksLikeTimestamp(value: String): Boolean {
        return (value.contains("T") && value.contains(":")) ||
            value.startsWith("202") ||
            value.contains("+00:00")
    }

    private fun parseMatches(rawJson: String, fallbackScore: String): List<MatchOption> {
        if (rawJson.isBlank()) return emptyList()
        val root = JSONObject(rawJson)
        val arr: JSONArray = root.optJSONArray("matches")
            ?: root.optJSONArray("data")
            ?: return emptyList()

        val out = mutableListOf<MatchOption>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val home = obj.optJSONObject("home_team")?.optString("name", "")
                ?.ifBlank { obj.optString("home", "") }
                .orEmpty()
            val away = obj.optJSONObject("away_team")?.optString("name", "")
                ?.ifBlank { obj.optString("away", "") }
                .orEmpty()
            val title = listOf(home.trim(), away.trim())
                .filter { it.isNotEmpty() && it != "null" }
                .joinToString(" vs ")
                .ifBlank { obj.optString("name", "").trim() }

            if (title.isBlank()) continue

            val scoreObj = obj.optJSONObject("score")
            val directScore = obj.optString("score", "")
                .ifBlank { obj.optString("result", "") }
                .trim()
            val scoreText = when {
                directScore.isNotEmpty() && directScore != "null" && !looksLikeTimestamp(directScore) -> directScore
                scoreObj != null -> {
                    val h = scoreObj.opt("home")?.toString()?.trim().orEmpty()
                    val a = scoreObj.opt("away")?.toString()?.trim().orEmpty()
                    if (h.isNotEmpty() && a.isNotEmpty() && h != "null" && a != "null") "$h-$a" else fallbackScore
                }
                else -> fallbackScore
            }

            val idVal = obj.opt("id")?.toString()?.trim().orEmpty()
            val key = if (idVal.isNotEmpty() && idVal != "null") idVal else title
            out.add(MatchOption(key = key, title = title, scorePreview = scoreText))
        }
        return out
    }

    private fun renderMatchList() {
        matchListContainer.removeAllViews()
        if (matchList.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "No matches returned right now. Tap 'Load Matches List' to retry."
                textSize = 13f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, 6, 0, 12)
            }
            matchListContainer.addView(emptyTv)
            return
        }

        for (match in matchList) {
            val isPicked = selectedMatch?.key == match.key
            val row = TextView(this).apply {
                text = "${match.title}  (${match.scorePreview})"
                textSize = 14f
                setTextColor(if (isPicked) Color.parseColor("#A7F3D0") else Color.WHITE)
                setBackgroundColor(if (isPicked) Color.parseColor("#1E293B") else Color.parseColor("#111827"))
                setPadding(28, 20, 28, 20)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = 12
                }
                layoutParams = lp
                setOnClickListener {
                    selectedMatch = match
                    scores[selectedSport] = match.scorePreview
                    renderMatchList()
                    refreshUi()
                    sendOverlayIntent(CornerScoreOverlayService.ACTION_UPDATE)
                }
            }
            matchListContainer.addView(row)
        }
    }

    private fun makeActionButton(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 15f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#1E293B"))
            setPadding(32, 24, 32, 24)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 18
            }
            layoutParams = lp
            setOnClickListener { onClick() }
        }
    }

    private fun refreshUi() {
        for ((sport, btn) in sportButtons) {
            val active = sport == selectedSport
            btn.setBackgroundColor(
                if (active) Color.parseColor("#1E293B") else Color.parseColor("#111827")
            )
            btn.setTextColor(
                if (active) Color.parseColor("#A7F3D0") else Color.parseColor("#94A3B8")
            )
        }

        val canDraw = Settings.canDrawOverlays(this)
        val permLabel = if (canDraw) "Granted" else "Needed"
        val pickedLabel = selectedMatch?.title ?: "First match"
        val currentScore = selectedMatch?.scorePreview ?: (scores[selectedSport] ?: "")
        statusText.text = "Sport: ${selectedSport.label} | Overlay: $permLabel\nMatch: $pickedLabel | Score: $currentScore"
    }

    private fun sendOverlayIntent(actionName: String) {
        val intent = Intent(this, CornerScoreOverlayService::class.java).apply {
            action = actionName
            putExtra(CornerScoreOverlayService.EXTRA_SPORT_SLUG, selectedSport.slug)
            putExtra(CornerScoreOverlayService.EXTRA_MATCH_KEY, selectedMatch?.key ?: "")
            putExtra(CornerScoreOverlayService.EXTRA_SCORE_TEXT, selectedMatch?.scorePreview ?: scores[selectedSport])
        }
        if (actionName == CornerScoreOverlayService.ACTION_START) {
            ContextCompat.startForegroundService(this, intent)
        } else {
            startService(intent)
        }
    }
}
