package com.example.androidmannyvision

/**
 * Helpers for Annex B start codes and AVCC length-prefixed NALs (decoder input).
 */
internal object H264AnnexB {

    fun splitNals(data: ByteArray): List<ByteArray> {
        if (data.isEmpty()) return emptyList()
        val starts = mutableListOf<Int>()
        var i = 0
        while (i <= data.size - 3) {
            val sc = startCodeLengthAt(data, i)
            if (sc != null) {
                starts.add(i)
                i += sc
            } else {
                i++
            }
        }
        if (starts.isEmpty()) return listOf(data)
        val out = mutableListOf<ByteArray>()
        for (k in starts.indices) {
            val from = starts[k]
            val to = if (k + 1 < starts.size) starts[k + 1] else data.size
            if (from < to) out.add(data.copyOfRange(from, to))
        }
        return out
    }

    fun nalBodyType(nalWithOptionalStart: ByteArray): Int {
        var off = 0
        val sc = startCodeLengthAt(nalWithOptionalStart, 0)
        if (sc != null) off = sc
        if (off >= nalWithOptionalStart.size) return -1
        return nalWithOptionalStart[off].toInt() and 0x1F
    }

    /** One decoder access unit: each NAL as 4-byte BE length + RBSP (no start code). */
    fun toAvccAccessUnit(nals: List<ByteArray>): ByteArray = packLengthPrefixedAccessUnit(nals, 4)

    private val startCode4 = byteArrayOf(0, 0, 0, 1)

    /**
     * One access unit as Annex-B byte stream: `00 00 00 01` + RBSP for each NAL (no start code in RBSP).
     * Some [android.media.MediaCodec] AVC decoders accept this when `csd-0`/`csd-1` carry SPS/PPS alone.
     */
    fun packAnnexBAccessUnit(nals: List<ByteArray>): ByteArray {
        val bodies = nals.map { stripStartCode(it) }
        var total = 0
        for (b in bodies) total += startCode4.size + b.size
        val out = ByteArray(total)
        var o = 0
        for (b in bodies) {
            System.arraycopy(startCode4, 0, out, o, startCode4.size)
            o += startCode4.size
            System.arraycopy(b, 0, out, o, b.size)
            o += b.size
        }
        return out
    }

    /**
     * Packs NALs with a big-endian length prefix of [lengthBytes] (1–4) per NAL, as required by
     * `video/avc` when the stream’s avcC declares that `lengthSizeMinusOne`.
     */
    fun packLengthPrefixedAccessUnit(nals: List<ByteArray>, lengthBytes: Int): ByteArray {
        require(lengthBytes in 1..4)
        val bodies = nals.map { stripStartCode(it) }
        val maxNal = when (lengthBytes) {
            1 -> 255
            2 -> 65535
            3 -> 0xFFFFFF
            else -> Int.MAX_VALUE / 4
        }
        for (b in bodies) {
            require(b.size <= maxNal) { "NAL size ${b.size} exceeds $lengthBytes-byte length field" }
        }
        var total = 0
        for (b in bodies) total += lengthBytes + b.size
        val out = ByteArray(total)
        var o = 0
        for (b in bodies) {
            val n = b.size
            when (lengthBytes) {
                1 -> out[o++] = n.toByte()
                2 -> {
                    out[o++] = (n shr 8).toByte()
                    out[o++] = n.toByte()
                }
                3 -> {
                    out[o++] = (n shr 16).toByte()
                    out[o++] = (n shr 8).toByte()
                    out[o++] = n.toByte()
                }
                else -> {
                    out[o++] = (n ushr 24).toByte()
                    out[o++] = (n ushr 16).toByte()
                    out[o++] = (n ushr 8).toByte()
                    out[o++] = n.toByte()
                }
            }
            System.arraycopy(b, 0, out, o, n)
            o += n
        }
        return out
    }

    fun stripStartCode(nal: ByteArray): ByteArray {
        val sc = startCodeLengthAt(nal, 0) ?: return nal
        return nal.copyOfRange(sc, nal.size)
    }

    /**
     * True if [data] begins with an H.264 Annex-B start code (`00 00 01` or `00 00 00 01`).
     * Needed so we do not mistake a 4-byte start code for a 4-byte AVCC length (e.g. `00 00 00 01` → length 1).
     */
    fun hasLeadingAnnexBStartCode(data: ByteArray): Boolean {
        if (data.size < 3) return false
        if (data[0] != 0.toByte() || data[1] != 0.toByte()) return false
        if (data[2] == 1.toByte()) return true
        return data.size >= 4 && data[2] == 0.toByte() && data[3] == 1.toByte()
    }

    /**
     * True if [data] plausibly starts with one AVCC NAL length (4-byte BE) + RBSP, not Annex-B.
     */
    fun looksLikeFourByteLengthAvcc(data: ByteArray): Boolean =
        looksLikeLengthPrefixedAvcc(data, 4)

    /**
     * True if [data] starts with a plausible big-endian NAL length of [lengthBytes] (1–4), not Annex-B.
     */
    fun looksLikeLengthPrefixedAvcc(data: ByteArray, lengthBytes: Int): Boolean {
        if (lengthBytes !in 1..4) return false
        if (hasLeadingAnnexBStartCode(data)) return false
        if (data.size < lengthBytes + 1) return false
        val n = readBeN(data, 0, lengthBytes) ?: return false
        return n > 0 && lengthBytes + n <= data.size
    }

    private fun readBeN(data: ByteArray, off: Int, lengthBytes: Int): Int? {
        if (off + lengthBytes > data.size) return null
        return when (lengthBytes) {
            1 -> data[off].toInt() and 0xFF
            2 -> (data[off].toInt() and 0xFF) shl 8 or (data[off + 1].toInt() and 0xFF)
            3 -> (data[off].toInt() and 0xFF) shl 16 or
                (data[off + 1].toInt() and 0xFF) shl 8 or
                (data[off + 2].toInt() and 0xFF)
            4 -> PacketParser.readBe32(data, off)
            else -> null
        }
    }

    /**
     * Split an AVCC-style buffer (repeated big-endian length + RBSP) into one [ByteArray] per NAL.
     */
    fun splitAvccLengthPrefixed(data: ByteArray, lengthBytes: Int): List<ByteArray> {
        require(lengthBytes in 1..4)
        val out = mutableListOf<ByteArray>()
        var off = 0
        while (off + lengthBytes <= data.size) {
            val n = readBeN(data, off, lengthBytes) ?: break
            off += lengthBytes
            if (n <= 0 || off + n > data.size) break
            out.add(data.copyOfRange(off, off + n))
            off += n
        }
        return out
    }

    /**
     * Split an AVCC-style buffer (repeated 4-byte big-endian length + RBSP) into one [ByteArray] per NAL
     * (RBSP including NAL header byte, no start code).
     */
    fun splitAvccLengthPrefixedFourByte(data: ByteArray): List<ByteArray> =
        splitAvccLengthPrefixed(data, 4)

    /** Drop SPS (7) and PPS (8); parameter sets come from MediaFormat csd only. */
    fun filterOutSpsPpsNals(nals: List<ByteArray>): List<ByteArray> {
        return nals.filter {
            val t = nalBodyType(it)
            t != 7 && t != 8
        }
    }

    /** True if any NAL is an IDR slice (type 5). */
    fun accessUnitContainsIdr(nals: List<ByteArray>): Boolean =
        nals.any { nalBodyType(it) == 5 }

    /** True if any NAL is a VCL type (1–5 per H.264 Table 7-1). */
    fun accessUnitHasVclNal(nals: List<ByteArray>): Boolean =
        nals.any {
            val t = nalBodyType(it)
            t in 1..5
        }

    private fun startCodeLengthAt(data: ByteArray, i: Int): Int? {
        if (i + 3 > data.size) return null
        if (data[i] != 0.toByte() || data[i + 1] != 0.toByte()) return null
        return when {
            i + 3 <= data.size && data[i + 2] == 1.toByte() -> 3
            i + 4 <= data.size && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> 4
            else -> null
        }
    }
}
