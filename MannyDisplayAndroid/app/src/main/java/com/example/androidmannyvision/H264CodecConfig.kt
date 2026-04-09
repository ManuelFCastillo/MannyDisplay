package com.example.androidmannyvision

/**
 * Finds SPS (NAL type 7) and PPS (NAL type 8) in common packings. Tries, in order,
 * AVCDecoderConfigurationRecord (avcC), 4-byte BE length + RBSP, then Annex B.
 * First successful hit per NAL type wins (avcC preferred over mis-parsed Annex B).
 */
internal object H264CodecConfig {

    private val start4 = byteArrayOf(0, 0, 0, 1)

    /**
     * ISO/IEC 14496-15 `AVCDecoderConfigurationRecord`: low 2 bits of byte index 4 are
     * `lengthSizeMinusOne` → NAL length field is 1–4 bytes in **sample data** (must match
     * [android.media.MediaCodec] input buffers for `video/avc`).
     */
    fun avcNalLengthSizeBytesFromDecoderConfig(payload: ByteArray): Int? {
        if (payload.size < 5) return null
        if (payload[0] != 1.toByte()) return null
        return (payload[4].toInt() and 0x03) + 1
    }

    fun extractSpsPpsFromPayload(payload: ByteArray): List<Pair<Int, ByteArray>> {
        if (payload.isEmpty()) return emptyList()
        val merged = LinkedHashMap<Int, ByteArray>()

        fun addPairs(pairs: List<Pair<Int, ByteArray>>) {
            for ((t, nal) in pairs) {
                if ((t == 7 || t == 8) && !merged.containsKey(t)) {
                    merged[t] = nal
                }
            }
        }

        addPairs(parseAvcDecoderConfigurationRecord(payload))
        addPairs(parseLengthPrefixedNals(payload))
        addPairs(parseAnnexB(payload))

        val out = mutableListOf<Pair<Int, ByteArray>>()
        merged[7]?.let { out.add(7 to it) }
        merged[8]?.let { out.add(8 to it) }
        return out
    }

    private fun parseAnnexB(payload: ByteArray): List<Pair<Int, ByteArray>> {
        val out = mutableListOf<Pair<Int, ByteArray>>()
        for (nal in H264AnnexB.splitNals(payload)) {
            val body = H264AnnexB.stripStartCode(nal)
            if (body.isEmpty()) continue
            val t = body[0].toInt() and 0x1F
            if (t == 7 || t == 8) {
                out.add(t to ensureStartCodePrefix(nal, body))
            }
        }
        return out
    }

    private fun parseAvcDecoderConfigurationRecord(payload: ByteArray): List<Pair<Int, ByteArray>> {
        if (payload.size < 7) return emptyList()
        if (payload[0] != 1.toByte()) return emptyList()
        val out = mutableListOf<Pair<Int, ByteArray>>()
        var off = 5
        if (off >= payload.size) return emptyList()
        val numSps = payload[off].toInt() and 0x1F
        off++
        repeat(numSps) {
            if (off + 2 > payload.size) return emptyList()
            val len = (payload[off].toInt() and 0xFF) shl 8 or (payload[off + 1].toInt() and 0xFF)
            off += 2
            if (len <= 0 || off + len > payload.size) return emptyList()
            val rbsp = payload.copyOfRange(off, off + len)
            off += len
            if (rbsp.isEmpty()) return out
            val t = rbsp[0].toInt() and 0x1F
            if (t == 7) out.add(7 to rbspWithStartCode(rbsp))
        }
        if (off >= payload.size) return out
        val numPps = payload[off].toInt() and 0xFF
        off++
        repeat(numPps) {
            if (off + 2 > payload.size) return out
            val len = (payload[off].toInt() and 0xFF) shl 8 or (payload[off + 1].toInt() and 0xFF)
            off += 2
            if (len <= 0 || off + len > payload.size) return out
            val rbsp = payload.copyOfRange(off, off + len)
            off += len
            if (rbsp.isEmpty()) return out
            val t = rbsp[0].toInt() and 0x1F
            if (t == 8) out.add(8 to rbspWithStartCode(rbsp))
        }
        return out
    }

    private fun parseLengthPrefixedNals(payload: ByteArray): List<Pair<Int, ByteArray>> {
        val out = mutableListOf<Pair<Int, ByteArray>>()
        var off = 0
        while (off + 4 <= payload.size) {
            val n = PacketParser.readBe32(payload, off)
            off += 4
            if (n <= 0 || off + n > payload.size) break
            val rbsp = payload.copyOfRange(off, off + n)
            off += n
            if (rbsp.isEmpty()) continue
            val t = rbsp[0].toInt() and 0x1F
            if (t == 7 || t == 8) out.add(t to rbspWithStartCode(rbsp))
        }
        return out
    }

    private fun ensureStartCodePrefix(nal: ByteArray, body: ByteArray): ByteArray {
        return if (nal.size > body.size) nal else rbspWithStartCode(body)
    }

    private fun rbspWithStartCode(rbsp: ByteArray): ByteArray {
        val out = ByteArray(start4.size + rbsp.size)
        System.arraycopy(start4, 0, out, 0, start4.size)
        System.arraycopy(rbsp, 0, out, start4.size, rbsp.size)
        return out
    }
}
