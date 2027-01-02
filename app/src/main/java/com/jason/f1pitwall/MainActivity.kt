package com.jason.f1pitwall

import android.app.Activity
import android.content.Intent
import android.os.*
import android.widget.*
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom

class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private val tick = object : Runnable {
        override fun run() { status.text = RelayService.status; ui.postDelayed(this, 500) }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        if (!prefs.contains("id")) prefs.edit().putString("id", random()).putString("key", random()).apply()
        val ai = EditText(this).apply {
            hint = "Strategist API keys (comma separated)"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.getString("ai", ""))
        }
        val link = BuildConfig.DASH_URL + "#" + prefs.getString("id", "") + "." + prefs.getString("key", "")
        val ip = NetworkInterface.getNetworkInterfaces().toList().filter { it.name.startsWith("wlan") }
            .flatMap { it.inetAddresses.toList() }.firstOrNull { it is Inet4Address }?.hostAddress ?: "connect to Wi-Fi"
        status = TextView(this)
        val info = TextView(this).apply {
            textSize = 18f
            text = "In F1 25: UDP On, IP $ip, port 20777, format 2026, 60 Hz\n\nLaptop on the same Wi-Fi: http://$ip:8080"
        }
        fun button(label: String, action: () -> Unit) = Button(this).apply { text = label; setOnClickListener { action() } }
        val start = button("Start") { prefs.edit().putString("ai", ai.text.toString().trim()).apply(); startForegroundService(Intent(this, RelayService::class.java)) }
        val stop = button("Stop") { stopService(Intent(this, RelayService::class.java)) }
        val share = button("Share pit wall link") {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link), "Share"))
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setPadding(48, 48, 48, 48)
            listOf(info, ai, start, stop, share, status).forEach { addView(it) }
        })
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
    }
    private fun random() = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    override fun onResume() { super.onResume(); ui.post(tick) }
    override fun onPause() { super.onPause(); ui.removeCallbacks(tick) }
}
