package com.ashnob.gtun

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ArrayAdapter
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var store: Store
    private lateinit var statusView: TextView
    private lateinit var subView: TextView
    private lateinit var connectBtn: Button
    private lateinit var quotaBar: ProgressBar
    private lateinit var quotaText: TextView
    private lateinit var statsText: TextView
    private lateinit var relayStatusText: TextView
    private lateinit var logView: TextView
    private lateinit var relaysBox: LinearLayout
    private lateinit var keyField: EditText
    private lateinit var keyLockBtn: Button
    private lateinit var sniSpinner: Spinner
    private val relayFields = mutableListOf<EditText>()

    private val green = Color.parseColor("#16A34A")
    private val dark = Color.parseColor("#111111")
    private val gray = Color.parseColor("#666666")

    private val listener: () -> Unit = { runOnUiThread { refresh() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        setContentView(buildUi())
        loadSettings()
        refresh()
    }

    override fun onResume() { super.onResume(); GtState.addListener(listener); refresh() }
    override fun onPause() { GtState.removeListener(listener); super.onPause() }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(Color.WHITE); cornerRadius = dp(16).toFloat()
            setStroke(dp(1), Color.parseColor("#E5E7EB"))
        }
        setPadding(dp(18), dp(18), dp(18), dp(18))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) }
    }

    private fun text(s: String, size: Float, color: Int = dark, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun field(hint: String, password: Boolean = false) = EditText(this).apply {
        this.hint = hint
        textSize = 13f
        setTextColor(dark)
        inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#F9FAFB")); cornerRadius = dp(10).toFloat()
            setStroke(dp(1), Color.parseColor("#E5E7EB"))
        }
        setPadding(dp(12), dp(10), dp(12), dp(10))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(22))
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val logo = text("g", 24f, green, true).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.WHITE); cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#E5E7EB"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        }
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
            addView(text("gtun", 26f, dark, true))
            addView(text("v0.1.8 · emergency proxy", 12f, gray))
        }
        header.addView(logo); header.addView(titles)
        root.addView(header)

        // Relay profile card
        val profile = card()
        profile.addView(text("Relay profile", 16f, dark, true))
        profile.addView(text("Google Apps Script relay URL(s) and key. Add more relays to spread the daily quota.", 12f, gray))
        relaysBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        profile.addView(relaysBox)
        val addRelay = text("+ Add relay", 14f, green, true).apply {
            setPadding(0, dp(12), 0, dp(4))
            setOnClickListener { addRelayField("") }
        }
        profile.addView(addRelay)
        keyField = field("Key", password = true)
        keyLockBtn = smallBtn("Lock")
        keyLockBtn.setOnClickListener {
            if (keyField.isEnabled) {
                if (keyField.text.toString().trim().isEmpty()) { fail("Key is empty - paste the key first"); return@setOnClickListener }
                setLocked(keyField, keyLockBtn, true); saveSettings()
                Toast.makeText(this, "Key locked", Toast.LENGTH_SHORT).show()
            } else {
                AlertDialog.Builder(this).setTitle("Unlock key?")
                    .setMessage("The key field will become editable.")
                    .setPositiveButton("Unlock") { _, _ -> setLocked(keyField, keyLockBtn, false) }
                    .setNegativeButton("Cancel", null).show()
            }
        }
        profile.addView(rowOf(keyField, keyLockBtn))
        profile.addView(text("SNI", 14f, dark, true).apply { setPadding(0, dp(14), 0, 0) })
        profile.addView(text("Google name shown to the network. Applies on next Connect.", 12f, gray))
        sniSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                SniOptions.HOSTS.map { SniOptions.label(it) }
            )
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F9FAFB")); cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#E5E7EB"))
            }
            setPopupBackgroundDrawable(GradientDrawable().apply {
                setColor(Color.WHITE); cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#E5E7EB"))
            })
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                    val chosen = SniOptions.HOSTS[position]
                    if (chosen != store.sni) {
                        store.sni = chosen
                        Toast.makeText(this@MainActivity, "SNI: $chosen (applies on next Connect)", Toast.LENGTH_SHORT).show()
                    }
                }
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            }
        }
        profile.addView(sniSpinner)
        root.addView(profile)

        // Status card
        val status = card()
        statusView = text("Ready", 32f, dark, true)
        status.addView(statusView)
        subView = text("gtun profile · Local proxy · SOCKS5\n127.0.0.1:1080", 13f, gray).apply { setLineSpacing(0f, 1.4f) }
        status.addView(subView)
        connectBtn = Button(this).apply {
            text = "Connect"
            textSize = 16f
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = GradientDrawable().apply { setColor(green); cornerRadius = dp(28).toFloat() }
            layoutParams = LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(16) }
            setOnClickListener { toggle() }
        }
        status.addView(connectBtn)
        logView = text("", 13f, Color.parseColor("#DC2626"), true).apply { setPadding(0, dp(10), 0, 0) }
        status.addView(logView)

        val quota = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F0FDF4")); cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.parseColor("#DCFCE7"))
            }
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) }
        }
        quota.addView(text("Relay quota", 15f, Color.parseColor("#166534"), true))
        quota.addView(text("Calls used today on this phone.", 12f, gray))
        quotaBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 20000
            layoutParams = LinearLayout.LayoutParams(-1, dp(10)).apply { topMargin = dp(14); bottomMargin = dp(10) }
        }
        quota.addView(quotaBar)
        quotaText = text("Normal · 0%", 13f, dark, true)
        quota.addView(quotaText)
        statsText = text("Latency: — · Connections: 0", 12f, gray).apply { setPadding(0, dp(6), 0, 0) }
        quota.addView(statsText)
        relayStatusText = text("", 12f, gray).apply { setPadding(0, dp(6), 0, 0) }
        quota.addView(relayStatusText)
        status.addView(quota)
        root.addView(status)

        // Mode card (proxy only)
        val mode = card()
        mode.addView(text("Connection mode", 16f, dark, true))
        val proxyBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F0FDF4")); cornerRadius = dp(14).toFloat()
                setStroke(dp(2), green)
            }
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        }
        proxyBox.addView(text("Proxy", 16f, Color.parseColor("#166534"), true))
        proxyBox.addView(text("SOCKS5 · 127.0.0.1:1080\nPoint v2rayNG (or any SOCKS client) at this address.", 12f, gray))
        mode.addView(proxyBox)
        root.addView(mode)

        return ScrollView(this).apply { addView(root) }
    }

    private fun smallBtn(label: String) = Button(this).apply {
        text = label; textSize = 12f; isAllCaps = false
        setTextColor(Color.parseColor("#166534"))
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#F0FDF4")); cornerRadius = dp(10).toFloat()
            setStroke(dp(1), Color.parseColor("#BBF7D0"))
        }
        layoutParams = LinearLayout.LayoutParams(-2, dp(44)).apply { topMargin = dp(8); marginStart = dp(6) }
        setPadding(dp(10), 0, dp(10), 0)
    }

    private fun rowOf(f: EditText, vararg btns: Button): LinearLayout {
        f.layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { topMargin = dp(8) }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(f); btns.forEach { addView(it) }
        }
    }

    private fun setLocked(f: EditText, btn: Button, locked: Boolean) {
        f.isEnabled = !locked
        f.isFocusable = !locked
        f.isFocusableInTouchMode = !locked
        if (locked) f.clearFocus()
        btn.text = if (locked) "Unlock" else "Lock"
    }

    private fun addRelayField(value: String) {
        val f = field("https://script.google.com/macros/s/…/exec")
        f.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { refresh() }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        f.setText(value)
        val lockBtn = smallBtn("Lock")
        val delBtn = smallBtn("Delete").apply { setTextColor(Color.parseColor("#DC2626")) }
        val row = rowOf(f, lockBtn, delBtn)
        lockBtn.setOnClickListener {
            if (f.isEnabled) {
                val v = f.text.toString().trim()
                if (v.isEmpty() || !v.startsWith("https://") || v.contains("…")) {
                    fail("Relay URL looks incomplete - paste the full https://.../exec URL first")
                    return@setOnClickListener
                }
                setLocked(f, lockBtn, true); saveSettings(); refresh()
                Toast.makeText(this, "Relay locked", Toast.LENGTH_SHORT).show()
            } else {
                AlertDialog.Builder(this).setTitle("Unlock relay?")
                    .setMessage("This relay field will become editable.")
                    .setPositiveButton("Unlock") { _, _ -> setLocked(f, lockBtn, false) }
                    .setNegativeButton("Cancel", null).show()
            }
        }
        delBtn.setOnClickListener {
            AlertDialog.Builder(this).setTitle("Delete relay?")
                .setMessage("This relay will be removed from the profile.")
                .setPositiveButton("Delete") { _, _ ->
                    relaysBox.removeView(row)
                    relayFields.remove(f)
                    if (relayFields.isEmpty()) addRelayField("")
                    saveSettings(); refresh()
                }
                .setNegativeButton("Cancel", null).show()
        }
        relayFields.add(f)
        relaysBox.addView(row)
        // Saved relays start locked so an accidental touch cannot change a character.
        if (value.isNotEmpty()) setLocked(f, lockBtn, true)
    }

    private fun loadSettings() {
        val relays = store.relays
        if (relays.isEmpty()) addRelayField("") else relays.forEach { addRelayField(it) }
        sniSpinner.setSelection(SniOptions.HOSTS.indexOf(store.sni).coerceAtLeast(0))
        keyField.setText(store.key)
        if (store.key.isNotEmpty()) setLocked(keyField, keyLockBtn, true)
    }

    private fun saveSettings() {
        store.relays = relayFields.map { it.text.toString().trim() }.filter { it.isNotEmpty() }
        store.key = keyField.text.toString().trim()
    }

    private fun fail(msg: String) {
        GtState.status = GtStatus.ERROR
        GtState.message = msg
        refresh()
        logView.text = msg
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private fun toggle() {
        try {
            if (GtState.status == GtStatus.CONNECTED || GtState.status == GtStatus.CONNECTING) {
                logView.text = "Stopping..."
                GtService.stop(this)
                return
            }
            val relays = relayFields.map { it.text.toString().trim() }.filter { it.isNotEmpty() }
            val key = keyField.text.toString().trim()
            if (relays.isEmpty()) { fail("Relay URL is empty - paste the Apps Script /exec URL in the first field"); return }
            if (relays.any { !it.startsWith("https://") || it.contains("…") }) { fail("Relay URL looks incomplete - paste the full https://.../exec URL"); return }
            if (key.isEmpty()) { fail("Key is empty - paste the key in the second field"); return }
            saveSettings()
            logView.setTextColor(gray)
            logView.text = "Starting proxy..."
            GtState.status = GtStatus.CONNECTING
            GtState.message = ""
            refresh()
            GtService.start(this)
        } catch (e: Exception) {
            fail("Could not start: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun refresh() {
        if (!::statusView.isInitialized) return
        when (GtState.status) {
            GtStatus.READY -> {
                statusView.text = "Ready"; statusView.setTextColor(dark)
                subView.text = "gtun profile · Local proxy · SOCKS5\n127.0.0.1:1080"
                connectBtn.text = "Connect"
            }
            GtStatus.CONNECTING -> {
                statusView.text = "Connecting…"; statusView.setTextColor(dark)
                subView.text = "Testing the tunnel with a real fetch…"
                connectBtn.text = "Stop"
            }
            GtStatus.CONNECTED -> {
                statusView.text = "Connected"; statusView.setTextColor(green)
                val lat = if (GtState.latencyMs >= 0) " · test ${GtState.latencyMs} ms" else ""
                subView.text = "SOCKS5 127.0.0.1:1080$lat"
                connectBtn.text = "Disconnect"
            }
            GtStatus.ERROR -> {
                statusView.text = "Error"; statusView.setTextColor(Color.parseColor("#DC2626"))
                subView.text = GtState.message.ifEmpty { "Something went wrong" }
                if (::logView.isInitialized) { logView.setTextColor(Color.parseColor("#DC2626")); logView.text = subView.text }
                connectBtn.text = "Connect"
            }
        }
        val calls = store.callsToday()
        val relayCount = relayFields.count { it.text.toString().trim().isNotEmpty() }
            .takeIf { it > 0 } ?: store.relays.size
        val cap = QuotaPolicy.dailyCap(relayCount)
        quotaBar.max = cap
        quotaBar.progress = minOf(calls, cap)
        val pct = QuotaPolicy.percent(calls, relayCount)
        val level = when { pct < 50 -> "Normal"; pct < 85 -> "High"; else -> "Critical" }
        quotaText.text = "$level · $pct%   ·   ${"%,d".format(calls)} / ${"%,d".format(cap)} calls"
        val avg = if (GtState.avgRtMs >= 0) "${GtState.avgRtMs} ms" else "—"
        statsText.text = "Avg round trip: $avg · Connections: ${GtState.connections} · Session calls: ${GtState.callsSession} · ${GtState.callsPerMin()} calls/min"
        if (::relayStatusText.isInitialized) {
            relayStatusText.text = GtState.relayStatus.joinToString("\n")
            relayStatusText.visibility = if (GtState.relayStatus.isEmpty()) View.GONE else View.VISIBLE
        }
    }
}
