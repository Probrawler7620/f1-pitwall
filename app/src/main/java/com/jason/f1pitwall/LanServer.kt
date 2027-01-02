package com.jason.f1pitwall

import android.content.res.AssetManager
import android.util.Base64
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** Serves the dashboard on port 8080 and streams every UDP packet to it over a WebSocket. */
class LanServer(private val assets: AssetManager) {
    private val clients = CopyOnWriteArrayList<ArrayBlockingQueue<ByteArray>>()
    private var server: ServerSocket? = null

    init {
        thread {
            try {
                val s = ServerSocket(8080).also { server = it }
                while (true) { val c = s.accept(); thread { serve(c) } }
            } catch (_: Exception) {}
        }
    }

    fun send(packet: ByteArray) { clients.forEach { it.offer(packet) } }
    fun close() { server?.close() }

    private fun serve(socket: Socket) {
        val queue = ArrayBlockingQueue<ByteArray>(600)
        try {
            socket.use {
                val input = it.getInputStream().bufferedReader()
                val path = input.readLine()?.split(" ")?.getOrNull(1) ?: return
                val headers = generateSequence { input.readLine()?.takeIf { line -> line.isNotEmpty() } }.toList()
                val out = it.getOutputStream()
                val key = headers.firstOrNull { h -> h.startsWith("Sec-WebSocket-Key:", true) }?.substringAfter(":")?.trim()
                if (key == null) {
                    val name = if (path.startsWith("/tracks.json")) "tracks.json" else if (Regex("/logos/[a-z]+\\.png").matches(path)) path.drop(1) else "index.html"
                    val type = if (name == "index.html") "text/html; charset=utf-8" else if (name.endsWith(".png")) "image/png" else "application/json"
                    val body = try { assets.open(name).readBytes() } catch (_: Exception) { ByteArray(0) }
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    out.write(body)
                    return
                }
                val digest = MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
                out.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${Base64.encodeToString(digest, Base64.NO_WRAP)}\r\n\r\n".toByteArray())
                socket.tcpNoDelay = true
                clients.add(queue)
                while (true) {
                    val p = queue.take()
                    val head = if (p.size < 126) byteArrayOf(0x82.toByte(), p.size.toByte())
                        else byteArrayOf(0x82.toByte(), 126, (p.size shr 8).toByte(), p.size.toByte())
                    out.write(head + p)
                }
            }
        } catch (_: Exception) {
        } finally {
            clients.remove(queue)
        }
    }
}
