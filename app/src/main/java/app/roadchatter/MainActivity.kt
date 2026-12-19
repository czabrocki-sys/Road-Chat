package app.roadchatter

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/** One screen, built in code (no XML, no AndroidX) to keep the APK tiny. */
class MainActivity : Activity() {

    private var channel = 19 // CB channel 19, naturally
    private lateinit var channelText: TextView
    private lateinit var statusText: TextView
    private lateinit var powerButton: Button
    private lateinit var pttButton: Button

    private val ui = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            render()
            ui.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        ui.post(ticker)
    }

    override fun onPause() {
        ui.removeCallbacks(ticker)
        Radio.setTalking(false) // never leave the mic open when the screen goes away
        super.onPause()
    }

    // ---- UI ---------------------------------------------------------------

    private fun buildUi() {
        val pad = dp(20)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111418"))
            setPadding(pad, pad * 2, pad, pad)
        }

        root.addView(label("ROADCHATTER", 14f, "#8A94A3", Gravity.CENTER))

        val channelRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val minus = squareButton("-") { changeChannel(-1) }
        val plus = squareButton("+") { changeChannel(+1) }
        channelText = label("CH 19", 44f, "#FFFFFF", Gravity.CENTER)
        channelRow.addView(minus, LinearLayout.LayoutParams(dp(72), dp(72)))
        channelRow.addView(channelText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        channelRow.addView(plus, LinearLayout.LayoutParams(dp(72), dp(72)))
        root.addView(channelRow, matchWrap(top = dp(16)))

        powerButton = Button(this).apply {
            textSize = 18f
            setTextColor(Color.WHITE)
            setOnClickListener { togglePower() }
        }
        root.addView(powerButton, matchWrap(top = dp(16)))

        statusText = label("", 18f, "#8A94A3", Gravity.CENTER)
        root.addView(statusText, matchWrap(top = dp(16)))

        pttButton = Button(this).apply {
            textSize = 28f
            setTextColor(Color.WHITE)
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> Radio.setTalking(true)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        Radio.setTalking(false)
                        v.performClick()
                    }
                }
                true
            }
        }
        root.addView(
            pttButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(20) }
        )

        setContentView(root)
        render()
    }

    private fun render() {
        channelText.text = "CH $channel"
        statusText.text = Radio.statusLine()

        powerButton.text = if (Radio.running) "GO OFF AIR" else "GO ON AIR"
        powerButton.background = pill(if (Radio.running) "#3A3F47" else "#1F8A4C")

        pttButton.isEnabled = Radio.running
        pttButton.text = if (Radio.isTalking()) "TALKING..." else "HOLD TO TALK"
        pttButton.background = pill(
            when {
                !Radio.running -> "#2A2E35"
                Radio.isTalking() -> "#D93636"
                Radio.isReceiving() -> "#2B6CB0"
                else -> "#B02A2A"
            },
            radius = 28
        )

        if (Radio.running) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // ---- actions ----------------------------------------------------------

    private fun changeChannel(delta: Int) {
        channel = ((channel - 1 + delta + 40) % 40) + 1
        if (Radio.running) Radio.start(this, channel) // retune
        render()
    }

    private fun togglePower() {
        if (Radio.running) {
            Radio.stop()
            stopService(Intent(this, KeepAliveService::class.java))
        } else if (missingPermissions().isEmpty()) {
            goOnAir()
        } else {
            requestPermissions(allPermissions().toTypedArray(), 1)
        }
        render()
    }

    private fun goOnAir() {
        startForegroundService(Intent(this, KeepAliveService::class.java))
        Radio.start(this, channel)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (missingPermissions().isEmpty()) {
            goOnAir()
        } else {
            Toast.makeText(
                this, "RoadChatter needs mic and Nearby permissions to work", Toast.LENGTH_LONG
            ).show()
        }
        render()
    }

    // ---- permissions ------------------------------------------------------

    private fun allPermissions(): List<String> {
        val p = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT <= 32) p += Manifest.permission.ACCESS_FINE_LOCATION
        if (Build.VERSION.SDK_INT >= 31) {
            p += Manifest.permission.BLUETOOTH_ADVERTISE
            p += Manifest.permission.BLUETOOTH_CONNECT
            p += Manifest.permission.BLUETOOTH_SCAN
        }
        if (Build.VERSION.SDK_INT >= 33) {
            p += Manifest.permission.NEARBY_WIFI_DEVICES
            p += Manifest.permission.POST_NOTIFICATIONS
        }
        return p
    }

    /** Everything we asked for except the notification permission, which is optional. */
    private fun missingPermissions(): List<String> =
        allPermissions().filter {
            it != Manifest.permission.POST_NOTIFICATIONS &&
                checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }

    // ---- small view helpers -----------------------------------------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(text: String, size: Float, color: String, gravity: Int) =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(Color.parseColor(color))
            this.gravity = gravity
        }

    private fun squareButton(text: String, onClick: () -> Unit) =
        Button(this).apply {
            this.text = text
            textSize = 28f
            setTextColor(Color.WHITE)
            background = pill("#2A2E35")
            setOnClickListener { onClick() }
        }

    private fun pill(color: String, radius: Int = 16) =
        GradientDrawable().apply {
            setColor(Color.parseColor(color))
            cornerRadius = dp(radius).toFloat()
        }

    private fun matchWrap(top: Int = 0) =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = top }
}
