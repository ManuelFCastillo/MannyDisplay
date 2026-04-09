package com.example.androidmannyvision

/**
 * Reads luma sizes from an H.264 SPS NAL (progressive, common profiles).
 * - **Coded** size: full macroblock grid (for [MediaFormat] on most devices).
 * - **Cropped** size: display rectangle after frame_crop (fallback if coded init fails).
 */
internal object H264SpsReader {

    /** Coded picture size (picW × picH). */
    fun decodedLumaSizeFromSpsNal(nalWithOptionalStart: ByteArray): Pair<Int, Int>? =
        spsLumaSizes(nalWithOptionalStart)?.first

    /** Cropped display size, or null if no crop or parse failed. */
    fun croppedLumaSizeFromSpsNal(nalWithOptionalStart: ByteArray): Pair<Int, Int>? =
        spsLumaSizes(nalWithOptionalStart)?.second

    /** Coded size and optional cropped size from one parse. */
    fun spsLumaSizes(nalWithOptionalStart: ByteArray): Pair<Pair<Int, Int>, Pair<Int, Int>?>? {
        val rbsp = unstuffed(H264AnnexB.stripStartCode(nalWithOptionalStart))
        if (rbsp.size < 4) return null
        if ((rbsp[0].toInt() and 0x1F) != 7) return null
        return parseSps(rbsp, startBit = 8)
    }

    private fun unstuffed(data: ByteArray): ByteArray {
        if (data.size < 3) return data
        val out = java.io.ByteArrayOutputStream(data.size)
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

    private fun parseSps(rbsp: ByteArray, startBit: Int): Pair<Pair<Int, Int>, Pair<Int, Int>?>? {
        return try {
            val br = BitReader(rbsp, startBit)
            val profile = br.u(8)
            br.u(8)
            br.u(8)
            br.ue()
            var chroma = 1
            if (profile in HIGH_PROFILES) {
                chroma = br.ue()
                if (chroma == 3) br.u(1)
                br.ue()
                br.ue()
                br.u(1)
                if (br.u(1) == 1) {
                    return null
                }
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
            val picWm1 = br.ue()
            val picHm1 = br.ue()
            val widthMbs = picWm1 + 1
            val heightMapUnits = picHm1 + 1
            val frameMbsOnly = br.u(1)
            if (frameMbsOnly == 0) br.u(1)
            br.u(1)
            val crop = br.u(1)
            var cl = 0
            var cr = 0
            var ct = 0
            var cb = 0
            if (crop == 1) {
                cl = br.ue()
                cr = br.ue()
                ct = br.ue()
                cb = br.ue()
            }
            val subW = if (chroma == 1 || chroma == 2) 2 else 1
            val subH = if (chroma == 1) 2 else 1
            val picW = widthMbs * 16
            val picH = if (frameMbsOnly == 1) {
                heightMapUnits * 16
            } else {
                heightMapUnits * 2 * 16
            }
            if (picW !in 16..8192 || picH !in 16..8192) return null
            val coded = Pair(picW, picH)
            val cropped = if (crop == 1) {
                val cw = picW - (cl + cr) * subW
                val ch = picH - (ct + cb) * subH
                if (cw in 16..8192 && ch in 16..8192) Pair(cw, ch) else null
            } else {
                null
            }
            Pair(coded, cropped)
        } catch (_: Exception) {
            null
        }
    }

    private val HIGH_PROFILES = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134)

    private class BitReader(private val data: ByteArray, start: Int) {
        private var pos = start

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
}
