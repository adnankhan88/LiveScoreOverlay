package com.livescorestatus.app

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

enum class TrackedSport(val label: String, val defaultScore: String) {
    CRICKET("Cricket", "120/1 14.2"),
    FOOTBALL("Football", "2-1 67'"),
    TENNIS("Tennis", "6-4 3-2 30-15")
}

class OverlayControlActivity : AppCompatActivity() {

    private var selectedSport = TrackedSport.CRICKET
    private val scores = mutableMapOf(
        TrackedSport.CRICKET to TrackedSport.CRICKET.defaultScore,
        TrackedSport.FOOTBALL to TrackedSport.FOOTBALL.defaultScore,
        TrackedSport.TENNIS to TrackedSport.TENNIS.defaultScore
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#090D0B"))
            setPadding(32, 64, 32, 32)
        }

        val titleTv = TextView(this).apply {
            text = "Corner Score Overlay"
            textSize = 22f
            setTextColor(Color.parseColor("#10B981"))
        }

        val infoTv = TextView(this).apply {
            text = "Active: ${selectedSport.label} -> ${scores[selectedSport]}"
            textSize = 14f
            setTextColor(Color.parseColor("#A7F3D0"))
            setPadding(0, 12, 0, 24)
        }

        fun refreshInfo() {
            infoTv.text = "Active: ${selectedSport.label} -> ${scores[selectedSport]}"
            if (Settings.canDrawOverlays(this)) {
                sendOverlayIntent(CornerScoreOverlayService.ACTION_UPDATE)
            }
        }

        val cricketBtn = Button(this).apply {
            text = "Cricket (120/1 14.2)"
            setOnClickListener {
                selectedSport = TrackedSport.CRICKET
                refreshInfo()
            }
        }

        val footballBtn = Button(this).apply {
            text = "Football (2-1 67')"
            setOnClickListener {
                selectedSport = TrackedSport.FOOTBALL
                refreshInfo()
            }
        }

        val tennisBtn = Button(this).apply {
            text = "Tennis (6-4 3-2 30-15)"
            setOnClickListener {
                selectedSport = TrackedSport.TENNIS
                refreshInfo()
            }
        }

        val startBtn = Button(this).apply {
            text = "Enable Permission & Start Overlay"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@OverlayControlActivity)) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                } else {
                    sendOverlayIntent(CornerScoreOverlayService.ACTION_START)
                }
            }
        }

        val stopBtn = Button(this).apply {
            text = "Stop Overlay"
            setOnClickListener {
                val stopIntent = Intent(this@OverlayControlActivity, CornerScoreOverlayService::class.java).apply {
                    action = CornerScoreOverlayService.ACTION_STOP
                }
                startService(stopIntent)
            }
        }

        root.addView(titleTv)
        root.addView(infoTv)
        root.addView(cricketBtn)
        root.addView(footballBtn)
        root.addView(tennisBtn)
        root.addView(startBtn)
        root.addView(stopBtn)
        setContentView(root)
    }

        private fun sendOverlayIntent(actionName: String) {
        val slug = when (selectedSport) {
            TrackedSport.CRICKET -> "cricket"
            TrackedSport.FOOTBALL -> "football"
            TrackedSport.TENNIS -> "tennis"
        }
        val intent = Intent(this, CornerScoreOverlayService::class.java).apply {
            action = actionName
            putExtra(CornerScoreOverlayService.EXTRA_SPORT_SLUG, slug)
            putExtra(CornerScoreOverlayService.EXTRA_SCORE_TEXT, scores[selectedSport])
        }
        if (actionName == CornerScoreOverlayService.ACTION_START) {
            ContextCompat.startForegroundService(this, intent)
        } else {
            startService(intent)
        }
        }
        
