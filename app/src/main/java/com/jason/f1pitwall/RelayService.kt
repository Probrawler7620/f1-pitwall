package com.jason.f1pitwall

import android.app.*
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.*
import okhttp3.*
import okio.ByteString.Companion.toByteString
import okio.ByteString
import java.io.ByteArrayOutputStream
import javax.crypto.Cipher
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
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "f1:wifi").apply { acquire() }
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "f1:cpu").apply { acquire() }

        val prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        val topic = "f1pw/" + prefs.getString("id", "")
        val secret = SecretKeySpec(prefs.getString("key", "")!!.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), "AES")

        lan = LanServer(assets)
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
                    lan.send(buffer.copyOf(packet.length))
                    if (packet.length < 30) continue
                    val now = System.currentTimeMillis()
                    if (ws == null && now >= retryAt) {
                        retryAt = now + 3000
                        ws = client.newWebSocket(request, listener)
                    }
                    status = "UDP packets: ${++count}\nInternet: ${if (online) "connected" else "offline"}"
                    val s = ws ?: continue
                    if (!online || s.queueSize() > 256_000) continue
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
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) { if (bytes[0] == 0x20.toByte()) online = true }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null); drop(webSocket) }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = drop(webSocket)
    }
    private fun drop(s: WebSocket) { if (ws === s) { online = false; ws = null } }

    override fun onDestroy() {
        running = false
        lan.close()
        socket?.close()
        ws?.cancel()
        wifiLock?.release()
        wakeLock?.release()
        status = "Stopped"
    }
}
