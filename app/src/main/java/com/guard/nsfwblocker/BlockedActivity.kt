package com.guard.nsfwblocker

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class BlockedActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_NEEDS_CAPTURE = "needs_capture"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_blocked)

        pauseLingeringMedia()

        val needsCapture = intent.getBooleanExtra(EXTRA_NEEDS_CAPTURE, false)
        val titleView = findViewById<TextView>(R.id.tvBlockTitle)
        val msgView = findViewById<TextView>(R.id.tvBlockMessage)
        val btnCaptureNow = findViewById<Button>(R.id.btnEnableCaptureNow)

        val reason = intent.getStringExtra("reason")
            ?: "این برنامه در حال حاضر توسط سپر هوشمند مسدود شده است."
        msgView.text = reason

        if (needsCapture) {
            titleView.text = "برنامه مسدود است 🔒"
            btnCaptureNow.visibility = View.VISIBLE
            btnCaptureNow.setOnClickListener {
                GuardAccessibilityService.instance?.resetForegroundTracking()
                val intent = Intent(this, MainActivity::class.java).apply {
                    putExtra(MainActivity.EXTRA_AUTO_CAPTURE, true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                startActivity(intent)
                finish()
            }
        } else {
            titleView.text = "دسترسی مسدود شد 🔒"
            btnCaptureNow.visibility = View.GONE
        }

        findViewById<Button>(R.id.btnGoHome).setOnClickListener {
            pauseLingeringMedia()
            GuardAccessibilityService.instance?.resetForegroundTracking()
            val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            startActivity(homeIntent)
            finish()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        GuardAccessibilityService.instance?.resetForegroundTracking()
    }

    private fun pauseLingeringMedia() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .build()
            am.requestAudioFocus(req)
        } catch (_: Throwable) {
        }
    }
}
