package app.roadchatter

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** One screen, built in code (no XML, no AndroidX) to keep the APK tiny. */
class MainActivity : Activity() {

    private var channel = 19 // CB channel 19, naturally
    private var roomMode = false

    private lateinit var publicBtn: Button
    private lateinit var roomBtn: Button
    private lateinit var channelRow: LinearLayout
    private lateinit var roomBox: LinearLayout
    private lateinit var channelText: TextView
    private lateinit var statusText: TextView
    private lateinit var micText: TextView
    private lateinit var powerButton: Button
    private lateinit var pttButton: Button
    private lateinit var lockButton: Button
    private lateinit var nameInput: EditText
    private lateinit var roomInput: EditText
    private lateinit var passInput: EditText
    private lateinit var deviceHeader: TextView
    private lateinit var deviceList: LinearLayout
    private var lastDeviceKey = ""

    private val prefs by lazy { getSharedPreferences("roadchatter", Context.MODE_PRIVATE) }

    private val ui = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            render()
            ui.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        )
        channel = prefs.getInt("channel", 19)
        roomMode = prefs.getBoolean("roomMode", false)
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        ui.post(ticker)
    }

    override fun onPause() {
        ui.removeCallbacks(ticker)
        // Release hold-to-talk when the screen goes away, but keep a deliberately locked mic live.
        if (!Radio.micLocked) Radio.setTalking(false)
        saveSettings()
        super.onPause()
    }

    // ---- UI ---------------------------------------------------------------

    private fun buildUi() {
        val pad = dp(20)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111418"))
            setPadding(pad, pad + dp(8), pad, pad)
            isFocusableInTouchMode = true // keeps the text boxes from grabbing focus on launch
        }

        root.addView(label("ROADCHATTER", 14f, "#8A94A3", Gravity.CENTER))

        // Public channel / private room switch
        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        publicBtn = modeButton("PUBLIC CHANNEL") { setMode(false) }
        roomBtn = modeButton("PRIVATE ROOM") { setMode(true) }
        modeRow.addView(publicBtn, LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(6) })
        modeRow.addView(roomBtn, LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(6) })
        root.addView(modeRow, matchWrap(top = dp(8)))

        // Public: channel picker
        channelRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val minus = squareButton("-") { changeChannel(-1) }
        val plus = squareButton("+") { changeChannel(+1) }
        channelText = label("CH $channel", 40f, "#FFFFFF", Gravity.CENTER)
        channelRow.addView(minus, LinearLayout.LayoutParams(dp(56), dp(56)))
        channelRow.addView(channelText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        channelRow.addView(plus, LinearLayout.LayoutParams(dp(56), dp(56)))
        root.addView(channelRow, matchWrap(top = dp(6)))

        // Private: room name + password
        roomBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        roomInput = textBox("Room name", prefs.getString("room", "") ?: "", 24).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_NEXT
        }
        passInput = textBox("Room password (4+ characters)", prefs.getString("pass", "") ?: "", 32).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_DONE
            setOnEditorActionListener { v, _, _ ->
                hideKeyboard(v)
                v.clearFocus()
                true
            }
        }
        roomBox.addView(roomInput, matchWrap())
        roomBox.addView(passInput, matchWrap(top = dp(8)))
        roomBox.addView(
            label("Everyone in your group types the same name and password.", 13f, "#6B7480", Gravity.START),
            matchWrap(top = dp(6))
        )
        root.addView(roomBox, matchWrap(top = dp(8)))

        nameInput = textBox("Your name (shown to others)", prefs.getString("name", "") ?: "", 20).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            imeOptions = EditorInfo.IME_ACTION_DONE
            setOnEditorActionListener { v, _, _ ->
                applyName()
                hideKeyboard(v)
                v.clearFocus()
                true
            }
        }
        root.addView(nameInput, matchWrap(top = dp(8)))

        powerButton = Button(this).apply {
            textSize = 18f
            setTextColor(Color.WHITE)
            setOnClickListener { togglePower() }
        }
        root.addView(powerButton, matchWrap(top = dp(8)))

        statusText = label("", 17f, "#8A94A3", Gravity.CENTER)
        root.addView(statusText, matchWrap(top = dp(6)))

        micText = label("", 20f, "#8A94A3", Gravity.CENTER).apply {
            setTypeface(typeface, Typeface.BOLD)
        }
        root.addView(micText, matchWrap(top = dp(2)))

        deviceHeader = label("", 13f, "#8A94A3", Gravity.START)
        root.addView(deviceHeader, matchWrap(top = dp(8)))

        deviceList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            addView(deviceList)
            background = pill("#181C22")
            setPadding(dp(14), dp(6), dp(14), dp(6))
        }
        root.addView(
            scroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                .apply { topMargin = dp(6) }
        )

        pttButton = Button(this).apply {
            textSize = 26f
            setTextColor(Color.WHITE)
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    // A touch while the mic is locked releases the lock.
                    MotionEvent.ACTION_DOWN ->
                        if (Radio.micLocked) Radio.setMicLock(false) else Radio.setTalking(true)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (!Radio.micLocked) Radio.setTalking(false)
                        v.performClick()
                    }
                }
                true
            }
        }
        root.addView(
            pttButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.5f)
                .apply { topMargin = dp(12) }
        )

        lockButton = Button(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            setOnClickListener { Radio.setMicLock(!Radio.micLocked) }
        }
        root.addView(lockButton, matchWrap(top = dp(8)))

        setContentView(root)
        render()
    }

    private fun render() {
        channelText.text = "CH $channel"
        statusText.text = Radio.statusLine()

        // Mode switch and room fields can only change while off air, so a group is never half-changed.
        val off = !Radio.running
        publicBtn.background = pill(if (!roomMode) "#2B6CB0" else "#2A2E35")
        roomBtn.background = pill(if (roomMode) "#2B6CB0" else "#2A2E35")
        publicBtn.isEnabled = off
        roomBtn.isEnabled = off
        publicBtn.alpha = if (off) 1f else 0.6f
        roomBtn.alpha = if (off) 1f else 0.6f
        channelRow.visibility = if (roomMode) View.GONE else View.VISIBLE
        roomBox.visibility = if (roomMode) View.VISIBLE else View.GONE
        roomInput.isEnabled = off
        passInput.isEnabled = off
        roomInput.alpha = if (off) 1f else 0.6f
        passInput.alpha = if (off) 1f else 0.6f

        powerButton.text = if (Radio.running) "GO OFF AIR" else "GO ON AIR"
        powerButton.background = pill(if (Radio.running) "#3A3F47" else "#1F8A4C")

        val talkers = Radio.talkers()
        micText.text = if (talkers.isEmpty()) "Channel quiet" else "ON THE MIC: " + talkers.joinToString(", ")
        micText.setTextColor(Color.parseColor(if (talkers.isEmpty()) "#6B7480" else "#E5484D"))

        lockButton.isEnabled = Radio.running
        lockButton.text = if (Radio.micLocked) "MIC LOCKED ON - TAP TO RELEASE" else "LOCK MIC ON"
        lockButton.background = pill(if (Radio.micLocked) "#D93636" else "#2A2E35")

        pttButton.isEnabled = Radio.running
        pttButton.text = when {
            Radio.micLocked -> "MIC LIVE\n(tap to mute)"
            Radio.isTalking() -> "TALKING..."
            else -> "HOLD TO TALK"
        }
        pttButton.background = pill(
            when {
                !Radio.running -> "#2A2E35"
                Radio.isTalking() -> "#D93636"
                Radio.isReceiving() -> "#2B6CB0"
                else -> "#B02A2A"
            },
            radius = 28
        )

        renderDevices()

        if (Radio.running) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /** Rebuilds the list only when something about it actually changed. */
    private fun renderDevices() {
        val devs = if (Radio.running) Radio.devices() else emptyList()
        val roomLabel = roomInput.text.toString().trim()
        val key = "${Radio.running}:$roomMode:$channel:$roomLabel:" +
            devs.joinToString(",") { "${it.id}/${it.name}/${it.state}/${it.talking}/${it.quality}" }
        if (key == lastDeviceKey) return
        lastDeviceKey = key

        val where = if (roomMode) "ROOM ${roomLabel.uppercase()}" else "CHANNEL $channel"
        deviceHeader.text = if (Radio.running) {
            "$where: ${devs.count { it.connected }} connected, ${devs.size} total"
        } else {
            "NEARBY DEVICES"
        }

        deviceList.removeAllViews()
        if (devs.isEmpty()) {
            val hint = when {
                !Radio.running -> "Go on air to see who's around."
                roomMode -> "Waiting for people in this room..."
                else -> "Searching for other phones on this channel..."
            }
            deviceList.addView(label(hint, 15f, "#6B7480", Gravity.START))
        }
        for (d in devs) {
            val (color, tag) = when {
                d.talking -> "#E5484D" to "talking"
                d.state == DEV_DENIED -> "#E0A030" to "password mismatch"
                d.state == DEV_RELAY -> "#5AA9FF" to "via relay"
                d.state == DEV_DIRECT -> "#2EB872" to when (d.quality) {
                    1 -> "connected, link LOW"
                    2 -> "connected, link MEDIUM"
                    3 -> "connected, link HIGH"
                    else -> "connected"
                }
                else -> "#8A94A3" to "in range"
            }
            deviceList.addView(
                TextView(this).apply {
                    text = "\u25CF  ${d.name}  -  $tag"
                    textSize = 17f
                    setTextColor(Color.parseColor(color))
                    setPadding(0, dp(6), 0, dp(6))
                }
            )
        }
    }

    // ---- actions ----------------------------------------------------------

    private fun currentName(): String = nameInput.text.toString().trim().ifBlank { "Driver" }

    private fun saveSettings() {
        prefs.edit()
            .putString("name", nameInput.text.toString().trim())
            .putString("room", roomInput.text.toString().trim())
            .putString("pass", passInput.text.toString())
            .putInt("channel", channel)
            .putBoolean("roomMode", roomMode)
            .apply()
    }

    private fun startRadio() {
        Radio.start(
            this, currentName(), channel,
            if (roomMode) roomInput.text.toString() else null,
            if (roomMode) passInput.text.toString() else null
        )
    }

    /** Saves the name and, if already on air, rejoins so others see the new name. */
    private fun applyName() {
        saveSettings()
        if (Radio.running) startRadio()
    }

    private fun setMode(room: Boolean) {
        if (Radio.running) return
        roomMode = room
        saveSettings()
        render()
    }

    private fun changeChannel(delta: Int) {
        channel = ((channel - 1 + delta + 40) % 40) + 1
        saveSettings()
        if (Radio.running && !roomMode) startRadio() // retune
        render()
    }

    private fun roomIsValid(): Boolean {
        if (roomInput.text.toString().isBlank()) {
            Toast.makeText(this, "Enter a room name first", Toast.LENGTH_SHORT).show()
            return false
        }
        if (passInput.text.length < 4) {
            Toast.makeText(this, "The room password needs at least 4 characters", Toast.LENGTH_SHORT).show()
            return false
        }
        return true
    }

    private fun togglePower() {
        hideKeyboard(nameInput)
        nameInput.clearFocus()
        roomInput.clearFocus()
        passInput.clearFocus()
        saveSettings()
        if (Radio.running) {
            Radio.stop()
            stopService(Intent(this, KeepAliveService::class.java))
        } else if (roomMode && !roomIsValid()) {
            return
        } else if (missingPermissions().isEmpty()) {
            goOnAir()
        } else {
            requestPermissions(allPermissions().toTypedArray(), 1)
        }
        render()
    }

    private fun goOnAir() {
        startForegroundService(Intent(this, KeepAliveService::class.java))
        startRadio()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (missingPermissions().isEmpty()) {
            goOnAir()
        } else {
            Toast.makeText(
                this,
                "RoadChatter needs mic, location and Nearby permissions to work",
                Toast.LENGTH_LONG
            ).show()
        }
        render()
    }

    // ---- permissions ------------------------------------------------------

    private fun allPermissions(): List<String> {
        val p = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            // Bluetooth scanning only returns results with location granted, on every Android version.
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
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

    private fun hideKeyboard(v: View) {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(v.windowToken, 0)
    }

    private fun label(text: String, size: Float, color: String, gravity: Int) =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(Color.parseColor(color))
            this.gravity = gravity
        }

    private fun textBox(hintText: String, value: String, maxLen: Int) =
        EditText(this).apply {
            setText(value)
            hint = hintText
            setHintTextColor(Color.parseColor("#6B7480"))
            setTextColor(Color.WHITE)
            textSize = 17f
            filters = arrayOf(InputFilter.LengthFilter(maxLen))
            background = pill("#2A2E35")
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }

    private fun modeButton(text: String, onClick: () -> Unit) =
        Button(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(Color.WHITE)
            setOnClickListener { onClick() }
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
