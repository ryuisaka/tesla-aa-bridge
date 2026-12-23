package com.teslaaa.media

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AnnexBParserTest {
    @Test
    fun `extracts SPS PPS and IDR across mixed 3-byte and 4-byte start codes`() {
        val sps = byteArrayOf(0x67, 0x42, 0xC0.toByte(), 0x1F)
        val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val aud = byteArrayOf(0x09, 0xF0.toByte())
        val idr = byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte(), 0x00, 0x10)

        val stream = byteArrayOf(0, 0, 0, 1) + aud +
            byteArrayOf(0, 0, 1) + sps +
            byteArrayOf(0, 0, 0, 1) + pps +
            byteArrayOf(0, 0, 1) + idr

        val nals = AnnexBParser.extractNalUnits(stream)
        assertEquals(4, nals.size)
        assertEquals(AnnexBParser.NAL_AUD, nals[0].type)
        assertEquals(AnnexBParser.NAL_SPS, nals[1].type)
        assertEquals(AnnexBParser.NAL_PPS, nals[2].type)
        assertEquals(AnnexBParser.NAL_IDR, nals[3].type)

        val au = AnnexBParser.parseAccessUnit(stream)
        assertNotNull(au.sps)
        assertNotNull(au.pps)
        assertTrue(au.sps!!.contentEquals(sps))
        assertTrue(au.pps!!.contentEquals(pps))
        assertEquals(1, au.vclNals.size)
        assertTrue(au.vclNals[0].contentEquals(idr))
        assertTrue(au.isKeyFrame)
    }

    @Test
    fun `parses standalone non-IDR P-frame without SPS or PPS`() {
        val pSlice = byteArrayOf(0x41, 0x9A.toByte(), 0x22, 0x33)
        val stream = byteArrayOf(0, 0, 0, 1) + pSlice + byteArrayOf(0, 0)

        val au = AnnexBParser.parseAccessUnit(stream)
        assertNull(au.sps)
        assertNull(au.pps)
        assertEquals(1, au.vclNals.size)
        assertTrue(au.vclNals[0].contentEquals(pSlice))
        assertFalse(au.isKeyFrame)
    }

    @Test
    fun `handles standalone SPS and PPS packets`() {
        val sps = byteArrayOf(0x67, 0x42, 0xE0.toByte(), 0x1E)
        val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x38, 0x80.toByte())
        val stream = byteArrayOf(0, 0, 0, 1) + sps + byteArrayOf(0, 0, 0, 1) + pps

        val au = AnnexBParser.parseAccessUnit(stream)
        assertTrue(au.sps!!.contentEquals(sps))
        assertTrue(au.pps!!.contentEquals(pps))
        assertTrue(au.vclNals.isEmpty())
        assertFalse(au.isKeyFrame)
    }
}
