package com.example.androidmannyvision

import java.io.ByteArrayOutputStream

/**
 * Many Android hardware H.264 decoders ignore [MediaFormat] color keys and infer matrix from SPS VUI. VideoToolbox
 * often emits VUI with missing or **unspecified** `matrix_coefficients` (value 2), which pushes decoders toward
 * BT.601 and a green/gray cast on HD screen capture.
 *
 * We **always** replace everything from `vui_parameters_present_flag` through the end of the RBSP with a minimal
 * VUI that states BT.709 primaries, transfer, matrix, and video (limited) range — whether VUI was absent or present.
 */
internal object H264SpsVuiPatcher {

    /**
     * @param spsRbsp NAL payload only (no start code), as in avcC / csd-0 (may contain emulation prevention).
     * @return new stuffed RBSP, or `null` if the SPS layout is unsupported (e.g. scaling lists).
     */
    fun rewriteSpsWithBt709Vui(spsRbsp: ByteArray, videoFullRange: Boolean = false): ByteArray? {
        if (spsRbsp.isEmpty()) return null
        if ((spsRbsp[0].toInt() and 0x1F) != 7) return null
        val unstuffed = unstuffed(spsRbsp)
        return try {
            val br = BitReader(unstuffed, 8)
            val chromaFormatIdc = advanceThroughCropReturnChroma(br)
            val vuiFlagBitIndex = br.pos
            if (br.u(1) == 1) {
                skipVuiParameters(br, chromaFormatIdc)
            }
            skipRbspTrailingBits(br, unstuffed.size)
            val w = BitWriter()
            w.appendBitsFrom(unstuffed, 8, vuiFlagBitIndex)
            w.writeBit(1) // vui_parameters_present_flag = 1
            writeMinimalVui709(w, videoFullRange)
            w.writeRbspTrailingBits()
            withEmulationPrevention(w.toByteArray())
        } catch (_: Exception) {
            null
        }
    }

    /** @deprecated use [rewriteSpsWithBt709Vui] */
    fun patchIfMissingVui(spsRbsp: ByteArray): ByteArray? = rewriteSpsWithBt709Vui(spsRbsp)

    private fun advanceThroughCropReturnChroma(br: BitReader): Int {
        val profile = br.u(8)
        br.u(8)
        br.u(8)
        br.ue()
        var chromaFormatIdc = 1
        if (profile in HIGH_PROFILES) {
            chromaFormatIdc = br.ue()
            if (chromaFormatIdc == 3) br.u(1)
            br.ue()
            br.ue()
            br.u(1)
            if (br.u(1) == 1) throw IllegalStateException("scaling lists")
        }
        br.ue()
        when (br.ue()) {
            0 -> br.ue()
            1 -> {
                br.u(1)
                br.se()
                br.se()
                val n = br.ue()
                repeat(n) {
                    br.se()
                    br.se()
                }
            }
        }
        br.ue()
        br.u(1)
        br.ue()
        br.ue()
        val frameMbsOnly = br.u(1)
        if (frameMbsOnly == 0) br.u(1)
        br.u(1)
        if (br.u(1) == 1) {
            br.ue()
            br.ue()
            br.ue()
            br.ue()
        }
        return chromaFormatIdc
    }

    private fun skipVuiParameters(br: BitReader, chromaFormatIdc: Int) {
        if (br.u(1) == 1) {
            val idc = br.u(8)
            if (idc == 255) {
                br.u(16)
                br.u(16)
            }
        }
        if (br.u(1) == 1) {
            br.u(1)
        }
        if (br.u(1) == 1) {
            br.u(3)
            br.u(1)
            if (br.u(1) == 1) {
                br.u(8)
                br.u(8)
                br.u(8)
            }
        }
        if (br.u(1) == 1) {
            if (chromaFormatIdc == 1 || chromaFormatIdc == 2) {
                br.ue()
                br.ue()
            }
            if (chromaFormatIdc == 3) {
                br.ue()
                br.ue()
            }
        }
        if (br.u(1) == 1) {
            br.u(32)
            br.u(32)
            br.u(1)
        }
        val nalHrd = br.u(1)
        val vclHrd = br.u(1)
        if (nalHrd == 1 || vclHrd == 1) {
            if (nalHrd == 1) skipHrdParameters(br)
            if (vclHrd == 1) skipHrdParameters(br)
            br.u(1)
        }
        br.u(1)
        if (br.u(1) == 1) {
            br.u(1)
            br.ue()
            br.ue()
            br.ue()
            br.ue()
            br.ue()
            br.ue()
        }
    }

    private fun skipHrdParameters(br: BitReader) {
        val cpbCntMinus1 = br.ue()
        br.u(4)
        br.u(4)
        repeat(cpbCntMinus1 + 1) {
            br.ue()
            br.ue()
            br.u(1)
        }
        br.u(5)
        br.u(5)
        br.u(5)
        br.u(5)
    }

    /** Consumes `rbsp_trailing_bits` and any padding bits up to the RBSP byte length. */
    private fun skipRbspTrailingBits(br: BitReader, rbspByteLen: Int) {
        val endBit = rbspByteLen * 8
        if (br.pos >= endBit) return
        br.readBit() // rbsp_stop_one_bit (should be 1)
        while (br.pos < endBit && br.pos % 8 != 0) {
            br.readBit()
        }
        while (br.pos < endBit) {
            br.readBit()
        }
    }

    private fun writeMinimalVui709(w: BitWriter, videoFullRange: Boolean) {
        w.writeBit(0)
        w.writeBit(0)
        w.writeBit(1)
        w.u(3, 5)
        w.writeBit(if (videoFullRange) 1 else 0) // video_full_range_flag
        w.writeBit(1)
        w.u(8, 1)
        w.u(8, 1)
        w.u(8, 1)
        w.writeBit(0)
        w.writeBit(0)
        w.writeBit(0)
        w.writeBit(0)
        w.writeBit(0)
        w.writeBit(0)
    }

    private fun unstuffed(data: ByteArray): ByteArray {
        if (data.size < 3) return data
        val out = ByteArrayOutputStream(data.size)
        var i = 0
        while (i < data.size) {
            if (i + 2 < data.size &&
                data[i] == 0.toByte() &&
                data[i + 1] == 0.toByte() &&
                data[i + 2] == 3.toByte()
            ) {
                out.write(data[i].toInt())
                out.write(data[i + 1].toInt())
                i += 3
            } else {
                out.write(data[i].toInt())
                i++
            }
        }
        return out.toByteArray()
    }

    private fun withEmulationPrevention(rbsp: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(rbsp.size + 16)
        var z = 0
        for (b in rbsp) {
            val ub = b.toInt() and 0xFF
            if (z >= 2 && ub <= 3) {
                out.write(3)
            }
            out.write(ub)
            z = if (ub == 0) z + 1 else 0
        }
        return out.toByteArray()
    }

    private val HIGH_PROFILES =
        setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134)

    private class BitReader(private val data: ByteArray, start: Int) {
        var pos = start

        fun u(n: Int): Int {
            var v = 0
            repeat(n) {
                v = (v shl 1) or readBit()
            }
            return v
        }

        fun readBit(): Int {
            val bi = pos / 8
            val bo = 7 - (pos % 8)
            pos++
            if (bi >= data.size) return 0
            return (data[bi].toInt() shr bo) and 1
        }

        fun ue(): Int {
            var z = 0
            while (readBit() == 0) z++
            var code = 0
            repeat(z) {
                code = (code shl 1) or readBit()
            }
            return (1 shl z) - 1 + code
        }

        fun se(): Int {
            val codeNum = ue()
            val k = (codeNum + 1) / 2
            return if (codeNum % 2 == 0) -k else k
        }
    }

    private class BitWriter {
        private val buf = ByteArrayOutputStream(256)
        private var cur = 0
        private var nCur = 0

        fun writeBit(b: Int) {
            cur = (cur shl 1) or (b and 1)
            nCur++
            if (nCur == 8) {
                buf.write(cur)
                cur = 0
                nCur = 0
            }
        }

        fun u(n: Int, v: Int) {
            for (i in n - 1 downTo 0) {
                writeBit((v shr i) and 1)
            }
        }

        fun appendBitsFrom(data: ByteArray, fromBit: Int, toBitExclusive: Int) {
            for (b in fromBit until toBitExclusive) {
                val bi = b / 8
                val bo = 7 - (b % 8)
                if (bi >= data.size) break
                val bit = (data[bi].toInt() shr bo) and 1
                writeBit(bit)
            }
        }

        fun writeRbspTrailingBits() {
            writeBit(1)
            while (nCur != 0) {
                writeBit(0)
            }
        }

        fun toByteArray(): ByteArray {
            val tail = if (nCur == 0) {
                byteArrayOf()
            } else {
                byteArrayOf(((cur shl (8 - nCur)) and 0xFF).toByte())
            }
            val head = buf.toByteArray()
            return head + tail
        }
    }
}
