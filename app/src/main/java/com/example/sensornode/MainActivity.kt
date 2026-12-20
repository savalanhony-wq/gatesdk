package com.example.sensornode

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var addresses: TextView
    private lateinit var status: TextView
    private lateinit var user: EditText
    private lateinit var pass: EditText
    private lateinit var port: EditText
    private lateinit var regen: Button
    private lateinit var toggle: Button
    private val switches = HashMap<String, Switch>()
    private var pendingStart = false
    private val ui = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable { override fun run() { render(); ui.postDelayed(this, 1000) } }

    private fun label(t: String, size: Float = 13f) = TextView(this).apply { text = t; textSize = size; setPadding(0, 24, 0, 4) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 24, 40, 40) }

        col.addView(TextView(this).apply { text = "Sensor Node"; textSize = 24f })
        status = TextView(this).apply { textSize = 15f; setPadding(0, 8, 0, 8) }
        col.addView(status)

        col.addView(label("Open this address in a browser on the same Wi-Fi"))
        addresses = TextView(this).apply { textSize = 17f; setTextIsSelectable(true) }
        col.addView(addresses)

        col.addView(label("Username"))
        user = EditText(this).apply { setSingleLine(); setText(Cfg.user(this@MainActivity)) }
        col.addView(user)

        col.addView(label("Password (minimum 6 characters)"))
        pass = EditText(this).apply {
            setSingleLine(); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setText(Cfg.password(this@MainActivity))
        }
        col.addView(pass)
        regen = Button(this).apply { text = "New random password"; setOnClickListener { pass.setText(Cfg.regenerate(this@MainActivity)) } }
        col.addView(regen)

        col.addView(label("Port"))
        port = EditText(this).apply { setSingleLine(); inputType = InputType.TYPE_CLASS_NUMBER; setText(Cfg.port(this@MainActivity).toString()) }
        col.addView(port)

        col.addView(label("Services the web page may use", 15f))
        val names = mapOf(Svc.SENSORS to "Sensors (all Android sensors)", Svc.LOCATION to "Location (GPS)",
            Svc.TORCH to "Flashlight control", Svc.VIBRATE to "Vibration control")
        for ((key, title) in names) {
            val sw = Switch(this).apply {
                text = title; textSize = 15f; setPadding(0, 12, 0, 12)
                isChecked = Cfg.service(this@MainActivity, key)
                setOnCheckedChangeListener { _, on ->
                    Cfg.setService(this@MainActivity, key, on)
                    if (on && key == Svc.LOCATION) requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 2)
                }
            }
            switches[key] = sw; col.addView(sw)
        }
        col.addView(TextView(this).apply {
            textSize = 12f
            text = "Changes to the switches apply immediately. Turn Location on BEFORE starting the server so it keeps working with the screen off."
        })

        toggle = Button(this).apply { setOnClickListener { onToggle() } }
        col.addView(toggle)

        val scroll = ScrollView(this).apply { addView(col) }
        setContentView(FrameLayout(this).apply { fitsSystemWindows = true; addView(scroll) })
    }

    override fun onResume() { super.onResume(); ui.post(refresh) }
    override fun onPause() { super.onPause(); ui.removeCallbacks(refresh) }

    private fun onToggle() {
        if (NodeState.running) { stopService(Intent(this, HubService::class.java)); return }
        val u = user.text.toString().trim()
        val p = pass.text.toString()
        val pt = port.text.toString().toIntOrNull()
        when {
            u.isEmpty() || u.contains(':') -> return toast("Username must not be empty or contain ':'")
            p.length < 6 -> return toast("Password must be at least 6 characters")
            pt == null || pt !in 1024..65535 -> return toast("Port must be between 1024 and 65535")
        }
        Cfg.setUser(this, u); Cfg.setPassword(this, p); Cfg.setPort(this, pt!!)

        val need = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS
        if (Cfg.service(this, Svc.SENSORS)) {
            if (Build.VERSION.SDK_INT >= 29) need += Manifest.permission.ACTIVITY_RECOGNITION
            need += Manifest.permission.BODY_SENSORS
        }
        if (Cfg.service(this, Svc.LOCATION)) need += Manifest.permission.ACCESS_FINE_LOCATION
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startNode() else { pendingStart = true; requestPermissions(missing.toTypedArray(), 1) }
    }

    // Start even if something was denied: only the features that need that permission will be unavailable.
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1 && pendingStart) { pendingStart = false; startNode() }
    }

    private fun startNode() {
        startForegroundService(Intent(this, HubService::class.java).setAction(HubService.ACTION_START))
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_LONG).show()

    private fun render() {
        val running = NodeState.running
        toggle.text = if (running) "Stop server" else "Start server"
        status.text = NodeState.status + if (running) " · ${NodeState.clients} browser(s) connected" else ""
        val ips = Net.ipv4()
        val p = if (running) Cfg.port(this) else (port.text.toString().toIntOrNull() ?: Cfg.port(this))
        addresses.text = if (ips.isEmpty()) "No network address. Connect to Wi-Fi or turn on the hotspot."
                         else ips.joinToString("\n") { "http://$it:$p" }
        for (v in listOf(user, pass, port)) v.isEnabled = !running
        regen.isEnabled = !running
    }
}
