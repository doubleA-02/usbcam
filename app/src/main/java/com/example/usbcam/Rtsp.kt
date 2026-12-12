package com.example.usbcam

import java.io.ByteArrayOutputStream
import java.io.BufferedInputStream
import java.net.Socket
import java.util.concurrent.TimeUnit

/** Splits an H.264 access unit into RTP packets (RFC 6184, packetization-mode 1). */
class RtpPacketizer(private val ssrc: Int = 0x55AA1234) {
    private var seq = 0

    /** Returns repeated [u16 length][rtp packet]. */
    fun packetize(annexB: ByteArray, pts90: Long): ByteArray {
        val out = ByteArrayOutputStream(annexB.size + annexB.size / 40 + 64)
        val ts = (pts90 and 0xFFFFFFFFL).toInt()
        val nals = nalRanges(annexB).filter { (annexB[it.first].toInt() and 0x1F) != 9 } // drop AUD
        for ((i, r) in nals.withIndex()) {
            val s = r.first
            val e = r.second
            val lastNal = i == nals.size - 1
            if (e - s <= MAX_PAYLOAD) {
                packet(out, ts, lastNal, null, annexB, s, e - s)
            } else {
                val hdr = annexB[s].toInt()
                val type = hdr and 0x1F
                val indicator = (hdr and 0x60) or 28
                var pos = s + 1
                var first = true
                while (pos < e) {
                    val chunk = minOf(MAX_PAYLOAD - 2, e - pos)
                    val end = pos + chunk == e
                    val fuHeader = (if (first) 0x80 else 0) or (if (end) 0x40 else 0) or type
                    packet(out, ts, lastNal && end, byteArrayOf(indicator.toByte(), fuHeader.toByte()), annexB, pos, chunk)
                    pos += chunk
                    first = false
                }
            }
        }
        return out.toByteArray()
    }

    private fun packet(
        out: ByteArrayOutputStream, ts: Int, marker: Boolean,
        prefix: ByteArray?, data: ByteArray, off: Int, len: Int
    ) {
        val total = 12 + (prefix?.size ?: 0) + len
        out.write(total shr 8)
        out.write(total and 0xFF)
        out.write(0x80)
        out.write((if (marker) 0x80 else 0) or 96)
        out.write((seq shr 8) and 0xFF)
        out.write(seq and 0xFF)
        seq = (seq + 1) and 0xFFFF
        out.write(ts ushr 24); out.write(ts ushr 16); out.write(ts ushr 8); out.write(ts)
        out.write(ssrc ushr 24); out.write(ssrc ushr 16); out.write(ssrc ushr 8); out.write(ssrc)
        if (prefix != null) out.write(prefix)
        out.write(data, off, len)
    }

    companion object {
        private const val MAX_PAYLOAD = 1200

        /** (start, endExclusive) of every NAL unit in an Annex-B buffer, start codes removed. */
        fun nalRanges(d: ByteArray): List<Pair<Int, Int>> {
            val starts = ArrayList<Int>() // index of first NAL byte
            val codeAt = ArrayList<Int>() // index where the start code begins
            var i = 0
            while (i + 2 < d.size) {
                if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) {
                    codeAt.add(i); starts.add(i + 3); i += 3
                } else i++
            }
            val res = ArrayList<Pair<Int, Int>>()
            for (k in starts.indices) {
                var end = if (k + 1 < starts.size) codeAt[k + 1] else d.size
                while (end > starts[k] && d[end - 1].toInt() == 0) end--
                if (end > starts[k]) res.add(Pair(starts[k], end))
            }
            return res
        }

        fun nalSlices(d: ByteArray): List<ByteArray> = nalRanges(d).map { d.copyOfRange(it.first, it.second) }
    }
}

/** Tiny RTSP server: one H.264 video stream, RTP carried over the RTSP TCP connection. */
object RtspServer {

    private fun b64(b: ByteArray): String {
        val t = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val sb = StringBuilder()
        var i = 0
        while (i < b.size) {
            val b0 = b[i].toInt() and 0xFF
            val b1 = if (i + 1 < b.size) b[i + 1].toInt() and 0xFF else 0
            val b2 = if (i + 2 < b.size) b[i + 2].toInt() and 0xFF else 0
            sb.append(t[b0 shr 2])
            sb.append(t[((b0 and 3) shl 4) or (b1 shr 4)])
            sb.append(if (i + 1 < b.size) t[((b1 and 15) shl 2) or (b2 shr 6)] else '=')
            sb.append(if (i + 2 < b.size) t[b2 and 63] else '=')
            i += 3
        }
        return sb.toString()
    }

    private fun sdp(): String? {
        val sps = Hub.sps ?: return null
        val pps = Hub.pps ?: return null
        if (sps.size < 4) return null
        val profile = String.format(
            "%02X%02X%02X", sps[1].toInt() and 0xFF, sps[2].toInt() and 0xFF, sps[3].toInt() and 0xFF
        )
        return "v=0\r\no=- 0 0 IN IP4 127.0.0.1\r\ns=USB Cam\r\nc=IN IP4 0.0.0.0\r\nt=0 0\r\na=control:*\r\n" +
            "m=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\n" +
            "a=fmtp:96 packetization-mode=1;profile-level-id=$profile;" +
            "sprop-parameter-sets=${b64(sps)},${b64(pps)}\r\na=control:streamid=0\r\n"
    }

    private fun frame(blob: ByteArray, channel: Int): ByteArray {
        val out = ByteArrayOutputStream(blob.size + 64)
        var p = 0
        while (p + 2 <= blob.size) {
            val len = ((blob[p].toInt() and 0xFF) shl 8) or (blob[p + 1].toInt() and 0xFF)
            p += 2
            out.write(0x24); out.write(channel); out.write(len shr 8); out.write(len and 0xFF)
            out.write(blob, p, len)
            p += len
        }
        return out.toByteArray()
    }

    fun serve(socket: Socket) {
        var client: StreamClient? = null
        val writeLock = Any()
        val session = String.format("%08X", System.nanoTime() and 0xFFFFFFFFL)
        try {
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream())
            val out = socket.getOutputStream()

            fun send(text: String) = synchronized(writeLock) {
                out.write(text.toByteArray(Charsets.UTF_8)); out.flush()
            }

            while (true) {
                val first = input.read()
                if (first < 0) break
                if (first == 0x24) { // '$' interleaved frame from client (RTCP): ignore
                    input.read()
                    var len = (input.read() shl 8) or input.read()
                    while (len > 0) {
                        val n = input.skip(len.toLong()).toInt()
                        if (n <= 0) { if (input.read() < 0) return; len-- } else len -= n
                    }
                    continue
                }
                val sb = StringBuilder()
                sb.append(first.toChar())
                while (!sb.endsWith("\r\n\r\n")) {
                    val b = input.read()
                    if (b < 0) return
                    sb.append(b.toChar())
                    if (sb.length > 16384) return
                }
                val lines = sb.toString().split("\r\n")
                val reqLine = lines[0].split(" ")
                val method = reqLine[0]
                val url = reqLine.getOrNull(1) ?: ""
                val headers = HashMap<String, String>()
                for (l in lines.drop(1)) {
                    val k = l.indexOf(':')
                    if (k > 0) headers[l.substring(0, k).trim().lowercase()] = l.substring(k + 1).trim()
                }
                val clen = headers["content-length"]?.toIntOrNull() ?: 0
                for (n in 0 until clen) input.read() // discard body
                val cseq = headers["cseq"] ?: "0"
                val head = "RTSP/1.0 %s\r\nCSeq: $cseq\r\n"

                when (method) {
                    "OPTIONS" -> send(
                        String.format(head, "200 OK") +
                            "Public: OPTIONS, DESCRIBE, SETUP, PLAY, PAUSE, TEARDOWN, GET_PARAMETER, SET_PARAMETER\r\n\r\n"
                    )
                    "DESCRIBE" -> {
                        val body = sdp()
                        if (body == null) {
                            send(String.format(head, "404 Not Found") + "\r\n")
                        } else {
                            val base = if (url.endsWith("/")) url else "$url/"
                            val bytes = body.toByteArray(Charsets.UTF_8)
                            send(
                                String.format(head, "200 OK") + "Content-Base: $base\r\n" +
                                    "Content-Type: application/sdp\r\nContent-Length: ${bytes.size}\r\n\r\n" + body
                            )
                        }
                    }
                    "SETUP" -> {
                        val transport = headers["transport"] ?: ""
                        if (!transport.contains("RTP/AVP/TCP")) {
                            // Only TCP works through the USB cable; tells the client to retry with TCP.
                            send(String.format(head, "461 Unsupported Transport") + "\r\n")
                        } else {
                            val m = Regex("interleaved=(\\d+)(?:-(\\d+))?").find(transport)
                            val ch = m?.groupValues?.get(1)?.toIntOrNull() ?: 0
                            val c = StreamClient(socket, true)
                            c.channel = ch
                            client = c
                            send(
                                String.format(head, "200 OK") + "Session: $session;timeout=60\r\n" +
                                    "Transport: RTP/AVP/TCP;unicast;interleaved=$ch-${ch + 1}\r\n\r\n"
                            )
                        }
                    }
                    "PLAY" -> {
                        val c = client
                        if (c == null) {
                            send(String.format(head, "454 Session Not Found") + "\r\n")
                        } else {
                            send(String.format(head, "200 OK") + "Session: $session\r\nRange: npt=0.000-\r\n\r\n")
                            if (!Hub.clients.contains(c)) {
                                Hub.clients.add(c)
                                Hub.requestKey?.invoke()
                                Thread {
                                    try {
                                        while (!socket.isClosed) {
                                            val blob = c.queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                                            val framed = frame(blob, c.channel)
                                            synchronized(writeLock) { out.write(framed); out.flush() }
                                        }
                                    } catch (_: Exception) {
                                        try { socket.close() } catch (_: Exception) {}
                                    }
                                }.apply { isDaemon = true }.start()
                            }
                        }
                    }
                    "TEARDOWN" -> {
                        send(String.format(head, "200 OK") + "Session: $session\r\n\r\n")
                        return
                    }
                    "PAUSE", "GET_PARAMETER", "SET_PARAMETER" ->
                        send(String.format(head, "200 OK") + "Session: $session\r\n\r\n")
                    else -> send(String.format(head, "501 Not Implemented") + "\r\n")
                }
            }
        } catch (_: Exception) {
        } finally {
            client?.let { Hub.clients.remove(it) }
            try { socket.close() } catch (_: Exception) {}
        }
    }
}
