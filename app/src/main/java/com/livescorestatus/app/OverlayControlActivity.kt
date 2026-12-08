package com.livescorestatus.app

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class OverlayControlActivity : AppCompatActivity() {

    enum class TrackedSport(val label: String, val slug: String, val sampleScore: String) {
        CRICKET("Cricket", "cricket", "184/4 (18.2)"),
        FOOTBALL("Football", "football", "2-1 67'"),
        TENNIS("Tennis", "tennis", "6-4 3-5")
    }

    private var selectedSport = TrackedSport.FOOTBALL
    private val scores = mutableMapOf(
        TrackedSport.CRICKET to TrackedSport.CRICKET.sampleScore,
        TrackedSport.FOOTBALL to TrackedSport.FOOTBALL.sampleScore,
        TrackedSport.TENNIS to TrackedSport.TENNIS.sampleScore
    )

    private lateinit var statusText: TextView
    private lateinit var sportButtons: Map<TrackedSport, TextView>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildScreen())
        refreshUi()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    private fun buildScreen(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0F14"))
            setPadding(48, 64, 48, 48)
        }

        val title = TextView(this).apply {
            text = "Live Score Status"
            textSize = 22f
            setTextColor(Color.WHITE)
        }
        root.addView(title)

        val subtitle = TextView(this).apply {
            text = "Discreet bottom-right corner status"
            textSize = 13f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 8, 0, 28)
        }
        root.addView(subtitle)

        val sportRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 28)
        }

        val btnMap = mutableMapOf<TrackedSport, TextView>()
        for (sport in TrackedSport.entries) {
            val btn = TextView(this).apply {
                text = sport.label
                textSize = 14f
                setPadding(28, 16, 28, 16)
                setOnClickListener {
                    selectedSport = sport
                    refreshUi()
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

        statusText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 0, 0, 28)
        }
        root.addView(statusText)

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

        return root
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
        val currentScore = scores[selectedSport] ?: ""
        statusText.text = "Sport: ${selectedSport.label} | Overlay: $permLabel\nFallback: $currentScore"
    }

    private fun sendOverlayIntent(actionName: String) {
        val intent = Intent(this, CornerScoreOverlayService::class.java).apply {
            action = actionName
            putExtra(CornerScoreOverlayService.EXTRA_SPORT_SLUG, selectedSport.slug)
            putExtra(CornerScoreOverlayService.EXTRA_SCORE_TEXT, scores[selectedSport])
        }
        if (actionName == CornerScoreOverlayService.ACTION_START) {
            ContextCompat.startForegroundService(this, intent)
        } else {
            startService(intent)
        }
    }
}
