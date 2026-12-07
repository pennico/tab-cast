// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.ui

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.slider.Slider
import dk.pennico.tabcast.R
import dk.pennico.tabcast.cast.CastManager
import dk.pennico.tabcast.cast.Conn
import dk.pennico.tabcast.cast.Play
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Remote control for what's on the TV. Also reachable from the notification. */
class RemoteActivity : AppCompatActivity() {
    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var error: TextView
    private lateinit var retry: MaterialButton
    private lateinit var seek: Slider
    private lateinit var times: TextView
    private lateinit var volume: Slider
    private lateinit var play: android.widget.ImageButton
    private var dragging = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 0.6: title and status sit in the look's LCD panel.
        title = text("", 20f, true, dk.pennico.tabcast.look.Look.LCD_INK).apply { gravity = Gravity.CENTER }
        status = text("", 14f, false, dk.pennico.tabcast.look.Look.LCD_DIM).apply { gravity = Gravity.CENTER }
        error = text("", 14f, false, dk.pennico.tabcast.look.Look.WARN)
        retry = button("Try again through the tablet (relay)", outlined = true) {
            lifecycleScope.launch { CastManager.retryViaRelay()?.takeIf { it != CastManager.STOPPED }?.let { info("Couldn't cast", it) } }
        }
        seek = Slider(this).apply {
            valueFrom = 0f; valueTo = 1f; value = 0f
            setLabelFormatter { fmtTime(it.toDouble()) }
            lcdSlider(this)
            addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
                override fun onStartTrackingTouch(s: Slider) { dragging = true }
                override fun onStopTrackingTouch(s: Slider) { dragging = false; CastManager.seekTo(s.value.toDouble()) }
            })
        }
        times = text("0:00 / 0:00", 14f, false, dk.pennico.tabcast.look.Look.LCD_INK).apply { gravity = Gravity.CENTER }
        volume = Slider(this).apply {
            valueFrom = 0f; valueTo = 100f; stepSize = 1f
            isTickVisible = false
            addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
                override fun onStartTrackingTouch(s: Slider) {}
                override fun onStopTrackingTouch(s: Slider) { CastManager.setVolume(s.value / 100.0) }
            })
        }
        play = roundIconButton(R.drawable.ic_play, "Play/pause", 72) { CastManager.togglePlay() }
        val lcdBox = column(12) {
            background = dk.pennico.tabcast.look.Look.lcd(context)
            addView(title, matchWrap())
            addView(status, matchWrap())
            addView(seek, matchWrap())
            addView(times, matchWrap())
        }
        val root = column(24) {
            addView(lcdBox, matchWrap())
            addView(error)
            addView(retry, wrap())
            addView(row {
                gravity = Gravity.CENTER
                setPadding(0, dp(16), 0, dp(8))
                fun gap(v: View) = addView(v, (v.layoutParams as android.widget.LinearLayout.LayoutParams).apply { marginStart = dp(8); marginEnd = dp(8) })
                gap(roundButton("−30", "Back 30 seconds", 48) { CastManager.seekBy(-30.0) })
                gap(roundButton("−10", "Back 10 seconds", 56) { CastManager.seekBy(-10.0) })
                gap(play)
                gap(roundButton("+10", "Forward 10 seconds", 56) { CastManager.seekBy(10.0) })
                gap(roundButton("+30", "Forward 30 seconds", 48) { CastManager.seekBy(30.0) })
            }, matchWrap())
            addView(header("TV volume (the tablet's volume keys work too)"))
            addView(volume, matchWrap())
            addView(row {
                gravity = Gravity.CENTER
                addView(button("Stop") { CastManager.stop(); finish() }, wrap().apply { marginEnd = dp(12) })
                addView(button("Disconnect", outlined = true) { CastManager.disconnect(); finish() })
            }, matchWrap())
        }
        setContentView(scroll(root))
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                CastManager.state.collect { s ->
                    title.text = s.title ?: "Nothing on the TV"
                    status.text = buildString {
                        append(s.device?.label ?: "No TV")
                        append(" · ")
                        append(when (s.conn) {
                            Conn.CONNECTING -> "connecting…"; Conn.RECONNECTING -> "reconnecting…"; Conn.FAILED -> "can't reach the TV"
                            Conn.IDLE -> "not connected"; Conn.CONNECTED -> when (s.playback) {
                                Play.PLAYING -> "playing"; Play.PAUSED -> "paused"; Play.BUFFERING -> "loading…"; Play.IDLE -> "idle"
                            }
                        })
                        if (s.relayed) append(" · through the tablet (${CastManager.relay.bytesServed.get() / 1_048_576} MB)")
                        s.quality?.let { append("\nQuality: ").append(it) }
                    }
                    error.text = s.error ?: ""
                    error.visibility = if (s.error != null) View.VISIBLE else View.GONE
                    retry.visibility = if (s.error != null && !s.relayed && s.media != null) View.VISIBLE else View.GONE
                    val d = s.duration.takeIf { it > 0 && it < 1e7 }
                    seek.isEnabled = d != null
                    if (d != null) {
                        if (seek.valueTo != d.toFloat()) seek.valueTo = d.toFloat()
                        if (!dragging) seek.value = s.time.toFloat().coerceIn(0f, d.toFloat())
                    }
                    times.text = if (d != null) "${fmtTime(s.time)} / ${fmtTime(d)}" else if (s.active) "live / unknown length · ${fmtTime(s.time)}" else ""
                    // Slider has stepSize 1: a value that isn't a whole step throws when drawn.
                    if (!volume.isPressed) volume.value = (s.volume * 100).roundToInt().coerceIn(0, 100).toFloat()
                    volume.isEnabled = s.canVolume
                    play.setImageResource(if (s.playback == Play.PLAYING) R.drawable.ic_pause else R.drawable.ic_play)
                }
            }
        }
    }
}

/** 0.6: a slider drawn like the LCD's progress line (dark fill, light track, dark knob). */
private fun lcdSlider(s: Slider) {
    val L = dk.pennico.tabcast.look.Look
    s.trackActiveTintList = android.content.res.ColorStateList.valueOf(L.LCD_FILL_BOTTOM)
    s.trackInactiveTintList = android.content.res.ColorStateList.valueOf(0x99FFFFFF.toInt())
    s.thumbTintList = android.content.res.ColorStateList.valueOf(L.LCD_INK)
    s.haloTintList = android.content.res.ColorStateList.valueOf(0x331F2118)
    s.isTickVisible = false
}
