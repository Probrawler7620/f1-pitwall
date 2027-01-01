package com.jason.f1pitwall

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.webrtc.*
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/** Direct phone-to-browser data channels; the relay only carries the handshake. */
class Peers(context: Context, private val reply: (String, String) -> Unit) {
    private val factory: PeerConnectionFactory
    private val connections = ConcurrentHashMap<String, PeerConnection>()
    private val channels = ConcurrentHashMap<String, DataChannel>()
    private val main = Handler(Looper.getMainLooper())

    init {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext).createInitializationOptions())
        factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
    }

    fun offer(vid: String, sdp: String) = main.post {
        connections.remove(vid)?.close()
        var sent = false
        var pc: PeerConnection? = null
        val answer = Runnable {
            val local = pc?.localDescription
            if (!sent && local != null) { sent = true; reply(vid, local.description) }
        }
        val ice = listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
        pc = factory.createPeerConnection(PeerConnection.RTCConfiguration(ice), object : PeerConnection.Observer {
            override fun onDataChannel(channel: DataChannel) { channels[vid] = channel }
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) main.post(answer)
            }
            override fun onSignalingChange(state: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceCandidate(candidate: IceCandidate) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
            override fun onAddStream(stream: MediaStream) {}
            override fun onRemoveStream(stream: MediaStream) {}
            override fun onRenegotiationNeeded() {}
        }) ?: return@post
        connections[vid] = pc!!
        val observer = object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) { pc?.setLocalDescription(this, description) }
            override fun onSetSuccess() {
                if (pc?.signalingState() == PeerConnection.SignalingState.HAVE_REMOTE_OFFER) pc?.createAnswer(this, MediaConstraints())
                else main.postDelayed(answer, 1500)
            }
            override fun onCreateFailure(error: String) {}
            override fun onSetFailure(error: String) {}
        }
        pc!!.setRemoteDescription(observer, SessionDescription(SessionDescription.Type.OFFER, sdp))
    }

    fun send(packet: ByteArray) {
        for (c in channels.values) {
            try {
                // drop rather than queue, so the screen never falls behind
                if (c.state() == DataChannel.State.OPEN && c.bufferedAmount() < 32_000) c.send(DataChannel.Buffer(ByteBuffer.wrap(packet), true))
            } catch (_: Exception) {}
        }
    }

    fun open() = channels.values.count { try { it.state() == DataChannel.State.OPEN } catch (_: Exception) { false } }

    fun close() = main.post {
        channels.clear()
        connections.values.forEach { it.close() }
        connections.clear()
    }
}
