package com.example.androidmannyvision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class H264AnnexBTest {

    @Test
    fun splitAvccLengthPrefixedFourByte_twoNals() {
        val n1 = byteArrayOf(0x67, 0x01, 0x02) // SPS-ish
        val n2 = byteArrayOf(0x65, 0xAA.toByte()) // IDR-ish
        val raw = ByteArray(4 + n1.size + 4 + n2.size)
        var o = 0
        raw[o++] = 0
        raw[o++] = 0
        raw[o++] = 0
        raw[o++] = n1.size.toByte()
        System.arraycopy(n1, 0, raw, o, n1.size)
        o += n1.size
        raw[o++] = 0
        raw[o++] = 0
        raw[o++] = 0
        raw[o++] = n2.size.toByte()
        System.arraycopy(n2, 0, raw, o, n2.size)
        val nals = H264AnnexB.splitAvccLengthPrefixedFourByte(raw)
        assertEquals(2, nals.size)
        assertTrue(nals[0].contentEquals(n1))
        assertTrue(nals[1].contentEquals(n2))
    }

    @Test
    fun filterOutSpsPpsNals_removesSevenAndEight() {
        val sps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x01)
        val pps = byteArrayOf(0x00, 0x00, 0x01, 0x68, 0x01)
        val idr = byteArrayOf(0x00, 0x00, 0x01, 0x65, 0x02)
        val filtered = H264AnnexB.filterOutSpsPpsNals(listOf(sps, pps, idr))
        assertEquals(1, filtered.size)
        assertTrue(H264AnnexB.accessUnitContainsIdr(filtered))
        assertTrue(H264AnnexB.accessUnitHasVclNal(filtered))
    }

    @Test
    fun accessUnitContainsIdr_falseForSliceNonIdr() {
        val slice = byteArrayOf(0x41, 0x00) // type 1
        assertFalse(H264AnnexB.accessUnitContainsIdr(listOf(slice)))
        assertTrue(H264AnnexB.accessUnitHasVclNal(listOf(slice)))
    }

    /** Regression: 4-byte Annex-B start code is big-endian length 1 — must not parse as AVCC. */
    @Test
    fun fourByteAnnexBStart_mustNotLookLikeAvcc() {
        val singleNalAu = byteArrayOf(0, 0, 0, 1, 0x65, 9, 8, 7, 6, 5)
        assertTrue(H264AnnexB.hasLeadingAnnexBStartCode(singleNalAu))
        assertFalse(H264AnnexB.looksLikeFourByteLengthAvcc(singleNalAu))
    }

    @Test
    fun threeByteAnnexBStart_mustNotLookLikeAvcc() {
        val au = byteArrayOf(0, 0, 1, 0x41, 1, 2, 3)
        assertTrue(H264AnnexB.hasLeadingAnnexBStartCode(au))
        assertFalse(H264AnnexB.looksLikeFourByteLengthAvcc(au))
    }
}
