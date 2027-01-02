package com.jason.f1pitwall

import android.app.*
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString.Companion.toByteString
import okio.ByteString
import java.io.ByteArrayOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject
import java.util.zip.DeflaterOutputStream
import javax.crypto.spec.SecretKeySpec
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class RelayService : Service() {
    companion object { @Volatile var status = "Stopped" }

    private val client = OkHttpClient.Builder().pingInterval(10, TimeUnit.SECONDS).build()
    @Volatile private var running = false
    @Volatile private var ws: WebSocket? = null
    @Volatile private var online = false
    private var socket: DatagramSocket? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int {
        val channel = NotificationChannel("relay", "Relay", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        startForeground(1, Notification.Builder(this, "relay")
            .setContentTitle("F1 telemetry relay running")
            .setSmallIcon(android.R.drawable.stat_sys_upload).build())
        if (running) return START_NOT_STICKY
        running = true

        @Suppress("DEPRECATION")
        wifiLock = getSystemService(WifiManager::class.java)
            .createWifiLock(if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF, "f1:wifi").apply { acquire() }
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "f1:cpu").apply { acquire() }

        val prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        val topic = "f1pw/" + prefs.getString("id", "")
        val secret = SecretKeySpec(prefs.getString("key", "")!!.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), "AES")

        lan = LanServer(assets)
        peers = Peers(this) { vid, sdp -> ws?.send(mqtt(0x30, text("$topic/answer/$vid") + seal(sdp.toByteArray(), secret))) }
        onOffer = { text64 ->
            try {
                val data = android.util.Base64.decode(text64, android.util.Base64.DEFAULT)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, data, 0, 12))
                val json = JSONObject(String(cipher.doFinal(data, 12, data.size - 12)))
                peers.offer(json.getString("vid"), json.getString("sdp"))
            } catch (_: Exception) {}
        }
        offerTopic = "$topic/offer"
        askTopic = "$topic/ask"
        val keys = prefs.getString("ai", "")!!.split(',', ' ').filter { it.isNotBlank() }
        onAsk = { text64 ->
            thread {
                try {
                    val data = android.util.Base64.decode(text64, android.util.Base64.DEFAULT)
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, data, 0, 12))
                    val answer = engine(keys, cipher.doFinal(data, 12, data.size - 12))
                    ws?.send(mqtt(0x30, text("$topic/reply") + seal(answer.toByteArray(), secret)))
                } catch (_: Exception) {}
            }
        }
        ws = client.newWebSocket(Request.Builder().url("wss://broker.emqx.io:8084/mqtt").header("Sec-WebSocket-Protocol", "mqtt").build(), listener)
        thread {
            try {
                val request = Request.Builder().url("wss://broker.emqx.io:8084/mqtt")
                    .header("Sec-WebSocket-Protocol", "mqtt").build()
                val udp = DatagramSocket(20777).also { socket = it }
                val buffer = ByteArray(4096)
                val sent = HashMap<Int, Long>()
                var count = 0L
                var retryAt = 0L
                while (running) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    udp.receive(packet)
                    val copy = buffer.copyOf(packet.length)
                    lan.send(copy)
                    peers.send(copy)
                    if (packet.length < 30) continue
                    val now = System.currentTimeMillis()
                    if (ws == null && now >= retryAt) {
                        retryAt = now + 3000
                        ws = client.newWebSocket(request, listener)
                    }
                    status = "UDP packets: ${++count}\nInternet: ${if (online) "connected" else "offline"}\nDirect viewers: ${peers.open()}"
                    val s = ws ?: continue
                    if (!online || s.queueSize() > 256_000 || peers.open() > 0) continue
                    // 60 Hz for motion and car telemetry, 10 Hz for the rest (per car for history and tyre sets); events always
                    val type = buffer[6].toInt()
                    val slot = type * 100 + if (type == 11 || type == 12) buffer[29].toInt() else 0
                    if (type != 3 && now - (sent[slot] ?: 0L) < (if (type == 0 || type == 2 || type == 6 || type == 16) 100 else 500)) continue
                    sent[slot] = now
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.ENCRYPT_MODE, secret)
                    val data = cipher.iv + cipher.doFinal(deflate(buffer, packet.length))
                    s.send(mqtt(0x30, text(topic) + data))
                }
            } catch (e: Exception) {
                if (running) status = "Error: ${e.message}"
            }
        }
        status = "Waiting for F1 25"
        return START_NOT_STICKY
    }

    private lateinit var lan: LanServer
    private lateinit var peers: Peers
    private var onOffer: (ByteArray) -> Unit = {}
    private var offerTopic = ""
    private var askTopic = ""
    private var onAsk: (ByteArray) -> Unit = {}
    private var turn = 0
    private fun engine(keys: List<String>, body: ByteArray): String {
        if (keys.isEmpty()) return "Add the strategist API key in the phone app, then tap Stop and Start."
        var error = "No connection to the strategist."
        repeat(keys.size) {
            try {
                val request = Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent")
                    .header("x-goog-api-key", keys[turn++ % keys.size])
                    .post(body.toRequestBody("application/json".toMediaType())).build()
                client.newCall(request).execute().use { response ->
                    val json = JSONObject(response.body!!.string())
                    if (response.isSuccessful) {
                        val parts = json.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
                        return (0 until parts.length()).joinToString("") { i -> parts.getJSONObject(i).optString("text") }
                    }
                    error = "Request refused: " + response.code
                }
            } catch (_: Exception) {}
        }
        return error
    }
    private fun seal(data: ByteArray, secret: SecretKeySpec): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret)
        return cipher.iv + cipher.doFinal(data)
    }
    // one MQTT PUBLISH (QoS 0) per WebSocket frame
    private fun published(m: ByteArray) {
        var i = 1
        while (m[i].toInt() and 0x80 != 0) i++
        i++
        val n = ((m[i].toInt() and 0xff) shl 8) or (m[i + 1].toInt() and 0xff)
        val name = String(m, i + 2, n)
        val body = m.copyOfRange(i + 2 + n, m.size)
        if (name == offerTopic) onOffer(body) else if (name == askTopic) onAsk(body)
    }
    private fun deflate(data: ByteArray, length: Int): ByteArray {
        val out = ByteArrayOutputStream()
        DeflaterOutputStream(out).use { it.write(data, 0, length) }
        return out.toByteArray()
    }
    private fun text(v: String) = byteArrayOf(0, v.length.toByte()) + v.toByteArray()

    private fun mqtt(type: Int, body: ByteArray): ByteString {
        val out = ByteArrayOutputStream()
        out.write(type)
        var n = body.size
        do { out.write(n % 128 or if (n > 127) 128 else 0); n /= 128 } while (n > 0)
        out.write(body)
        return out.toByteArray().toByteString()
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            // MQTT 3.1.1 CONNECT, clean session, no keepalive
            val id = "f1pw" + System.nanoTime().toString(36)
            webSocket.send(mqtt(0x10, text("MQTT") + byteArrayOf(4, 2, 0, 0) + text(id)))
        }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) { if (bytes[0] == 0x20.toByte()) {
                online = true
                webSocket.send(mqtt(0x82, byteArrayOf(0, 1) + text(offerTopic) + byteArrayOf(0)))
                webSocket.send(mqtt(0x82, byteArrayOf(0, 2) + text(askTopic) + byteArrayOf(0)))
            } else if ((bytes[0].toInt() and 0xf0) == 0x30) published(bytes.toByteArray()) }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null); drop(webSocket) }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = drop(webSocket)
    }
    private fun drop(s: WebSocket) { if (ws === s) { online = false; ws = null } }

    override fun onDestroy() {
        running = false
        lan.close()
        peers.close()
        socket?.close()
        ws?.cancel()
        wifiLock?.release()
        wakeLock?.release()
        status = "Stopped"
    }
}
