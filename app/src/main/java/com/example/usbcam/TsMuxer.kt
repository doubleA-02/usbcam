package com.example.usbcam

import java.io.ByteArrayOutputStream

/**
 * Minimal MPEG-TS muxer for a single H.264 (Annex-B) video stream.
 * Gives every frame a real timestamp so OBS/ffmpeg play it in real time at any fps.
 */
class TsMuxer {
    private val pmtPid = 0x1000
    private val videoPid = 0x100
    private val cc = HashMap<Int, Int>()
    private var framesSincePsi = 1000

    /** Returns TS packets for one H.264 access unit (SPS/PPS may be included for key frames). */
    fun mux(annexB: ByteArray, ptsUs: Long, key: Boolean): ByteArray {
        val out = ByteArrayOutputStream(annexB.size + annexB.size / 40 + 1024)

        if (key || framesSincePsi >= 15) {
            packetize(0, psi(pat()), null, false, out)
            packetize(pmtPid, psi(pmt()), null, false, out)
            framesSincePsi = 0
        }
        framesSincePsi++

        val pts90 = ptsUs * 9 / 100 + 90000          // +1 s so PCR can lead the PTS
        val pcr = pts90 - 9000                          // PCR 100 ms ahead of the PTS

        // Access-unit delimiter + frame data
        val aud = byteArrayOf(0, 0, 0, 1, 0x09, 0xF0.toByte())
        val es = ByteArray(aud.size + annexB.size)
        System.arraycopy(aud, 0, es, 0, aud.size)
        System.arraycopy(annexB, 0, es, aud.size, annexB.size)

        // PES header: start code, stream id 0xE0, length 0 (unbounded), PTS only
        val pes = ByteArray(14 + es.size)
        pes[0] = 0; pes[1] = 0; pes[2] = 1; pes[3] = 0xE0.toByte()
        pes[4] = 0; pes[5] = 0
        pes[6] = 0x84.toByte()                          // '10', data alignment
        pes[7] = 0x80.toByte()                          // PTS present
        pes[8] = 5                                      // header data length
        pes[9] = (0x21 or (((pts90 shr 30) and 7).toInt() shl 1)).toByte()
        pes[10] = ((pts90 shr 22) and 0xFF).toByte()
        pes[11] = ((((pts90 shr 15) and 0x7F).toInt() shl 1) or 1).toByte()
        pes[12] = ((pts90 shr 7) and 0xFF).toByte()
        pes[13] = ((((pts90 and 0x7F).toInt()) shl 1) or 1).toByte()
        System.arraycopy(es, 0, pes, 14, es.size)

        packetize(videoPid, pes, pcr, key, out)
        return out.toByteArray()
    }

    private fun pat(): ByteArray {
        val body = byteArrayOf(
            0x00, 0xB0.toByte(), 0x0D, 0x00, 0x01, 0xC1.toByte(), 0x00, 0x00,
            0x00, 0x01, (0xE0 or (pmtPid shr 8)).toByte(), (pmtPid and 0xFF).toByte()
        )
        return withCrc(body)
    }

    private fun pmt(): ByteArray {
        val body = byteArrayOf(
            0x02, 0xB0.toByte(), 0x12, 0x00, 0x01, 0xC1.toByte(), 0x00, 0x00,
            (0xE0 or (videoPid shr 8)).toByte(), (videoPid and 0xFF).toByte(),
            0xF0.toByte(), 0x00,
            0x1B, (0xE0 or (videoPid shr 8)).toByte(), (videoPid and 0xFF).toByte(),
            0xF0.toByte(), 0x00
        )
        return withCrc(body)
    }

    private fun psi(section: ByteArray): ByteArray {
        val r = ByteArray(section.size + 1) // pointer_field = 0
        System.arraycopy(section, 0, r, 1, section.size)
        return r
    }

    private fun withCrc(body: ByteArray): ByteArray {
        var crc = -1 // 0xFFFFFFFF
        for (b in body) {
            crc = crc xor ((b.toInt() and 0xFF) shl 24)
            repeat(8) {
                crc = if (crc < 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1
            }
        }
        val r = ByteArray(body.size + 4)
        System.arraycopy(body, 0, r, 0, body.size)
        r[body.size] = (crc ushr 24).toByte()
        r[body.size + 1] = (crc ushr 16).toByte()
        r[body.size + 2] = (crc ushr 8).toByte()
        r[body.size + 3] = crc.toByte()
        return r
    }

    private fun packetize(pid: Int, payload: ByteArray, pcr: Long?, rai: Boolean, out: ByteArrayOutputStream) {
        var off = 0
        var first = true
        while (off < payload.size) {
            val pkt = ByteArray(188) { 0xFF.toByte() }
            val remaining = payload.size - off
            val wantPcr = first && pcr != null
            var adaptTotal = if (wantPcr) 8 else 0
            val n = minOf(remaining, 184 - adaptTotal)
            if (n < 184 - adaptTotal) adaptTotal = 184 - n // stuff with adaptation field

            val counter = cc[pid] ?: 0
            cc[pid] = (counter + 1) and 0x0F
            val afc = if (adaptTotal > 0) 3 else 1

            pkt[0] = 0x47
            pkt[1] = ((if (first) 0x40 else 0) or (pid shr 8)).toByte()
            pkt[2] = (pid and 0xFF).toByte()
            pkt[3] = ((afc shl 4) or counter).toByte()

            if (adaptTotal > 0) {
                pkt[4] = (adaptTotal - 1).toByte()
                if (adaptTotal > 1) {
                    var flags = 0
                    if (first && rai) flags = flags or 0x40
                    if (wantPcr) flags = flags or 0x10
                    pkt[5] = flags.toByte()
                    if (wantPcr) {
                        val base = pcr!! and 0x1FFFFFFFFL
                        pkt[6] = (base shr 25).toByte()
                        pkt[7] = (base shr 17).toByte()
                        pkt[8] = (base shr 9).toByte()
                        pkt[9] = (base shr 1).toByte()
                        pkt[10] = (((base and 1L).toInt() shl 7) or 0x7E).toByte()
                        pkt[11] = 0
                    }
                }
            }
            System.arraycopy(payload, off, pkt, 4 + adaptTotal, n)
            out.write(pkt)
            off += n
            first = false
        }
    }
}
