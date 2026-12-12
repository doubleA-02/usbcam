package com.example.usbcam

import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList

/** One connected viewer. rtp=false: MPEG-TS bytes (OBS, vMix, panel). rtp=true: RTSP client. */
class StreamClient(val socket: Socket, val rtp: Boolean = false) {
    val queue = ArrayBlockingQueue<ByteArray>(if (rtp) 300 else 240)
    @Volatile var needKey = true
    @Volatile var channel = 0
}

/** Fans encoded video out to every connected client. */
object Hub {
    val clients = CopyOnWriteArrayList<StreamClient>()
    @Volatile var requestKey: (() -> Unit)? = null
    @Volatile var sps: ByteArray? = null
    @Volatile var pps: ByteArray? = null

    fun hasRtp(): Boolean = clients.any { it.rtp }

    fun publish(data: ByteArray, key: Boolean) = fanOut(data, key, false)
    fun publishRtp(data: ByteArray, key: Boolean) = fanOut(data, key, true)

    private fun fanOut(data: ByteArray, key: Boolean, rtp: Boolean) {
        for (c in clients) {
            if (c.rtp != rtp) continue
            if (c.needKey) {
                if (!key) continue
                c.needKey = false
            }
            if (!c.queue.offer(data)) { // viewer too slow: drop backlog, resume at next key frame
                c.queue.clear()
                c.needKey = true
                requestKey?.invoke()
            }
        }
    }

    /** Remember SPS/PPS from the encoder's config buffer (needed for RTSP DESCRIBE). */
    fun setConfig(annexB: ByteArray) {
        for (nal in RtpPacketizer.nalSlices(annexB)) {
            if (nal.isEmpty()) continue
            when (nal[0].toInt() and 0x1F) {
                7 -> sps = nal
                8 -> pps = nal
            }
        }
    }

    fun closeAll() {
        for (c in clients) {
            try { c.socket.close() } catch (_: Exception) {}
        }
        clients.clear()
    }
}
